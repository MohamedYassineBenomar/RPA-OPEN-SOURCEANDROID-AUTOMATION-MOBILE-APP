package com.rpa.console

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Display
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Keeps the most recent screen frame in memory and answers pixel queries from it.
 *
 * The screen is mirrored into an [ImageReader]. A listener always swaps in the newest frame, so a
 * read never sees a stale image and never has to wait for one; pixels are read straight out of the
 * frame's buffer without copying it.
 */
class ScreenCapturer(
    private val context: Context,
    private val projection: MediaProjection,
    private val onEnded: () -> Unit,
) {
    private val thread = HandlerThread("rpa-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val lock = Object()

    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var latest: Image? = null
    private var released = false
    private var densityDpi = 0

    @Volatile var width = 0
        private set
    @Volatile var height = 0
        private set

    // The frame being read: either the live one or the frozen copy used by Cache.screen().
    private var buf: ByteBuffer? = null
    private var rowStride = 0
    private var pixelStride = 4
    private var bufW = 0
    private var bufH = 0
    private var bufIsLatest = false

    private var cacheEnabled = false
    private var cacheValid = false
    private var cacheBuf: ByteBuffer? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            release()
            onEnded()
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) resizeIfNeeded()
        }
    }

    fun start() {
        // Android 14+ requires a callback to be registered before the virtual display is created.
        projection.registerCallback(projectionCallback, handler)
        val size = screenSize()
        densityDpi = context.resources.displayMetrics.densityDpi
        synchronized(lock) {
            width = size.x
            height = size.y
            val r = newReader(size.x, size.y)
            reader = r
            display = projection.createVirtualDisplay(
                "rpa-console", size.x, size.y, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler,
            )
        }
        displayManager.registerDisplayListener(displayListener, handler)
    }

    private fun newReader(w: Int, h: Int): ImageReader {
        // On Android 10+ frames are also made readable by the graphics chip, so a screen recording can
        // use them without copying (see ScreenRecorder). Scripts still read them as before.
        val r = if (Build.VERSION.SDK_INT >= 29) {
            try {
                ImageReader.newInstance(
                    w, h, PixelFormat.RGBA_8888, 3,
                    HardwareBuffer.USAGE_CPU_READ_OFTEN or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
                )
            } catch (e: RuntimeException) {
                ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
            }
        } else {
            ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        }
        r.setOnImageAvailableListener({ onFrame(it) }, handler)
        return r
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): Point {
        val p = Point()
        displayManager.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
        return p
    }

    private fun onFrame(r: ImageReader) {
        val img = try {
            r.acquireLatestImage()
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not acquire frame", e)
            null
        } ?: return
        synchronized(lock) {
            if (released || r !== reader) {
                img.close()
                return
            }
            latest?.close()
            latest = img
            if (bufIsLatest) buf = null
            lock.notifyAll()
        }
        record(img)
    }

    /** Set while the screen is being recorded: every new frame is also handed to it. */
    @Volatile
    var recorder: ScreenRecorder? = null
    private var redrawPosted = false

    /** Runs on this mirror's thread, which is also the only one that closes frames while running. */
    private fun record(img: android.media.Image) {
        val rec = recorder ?: return
        if (!rec.recording) return
        rec.onFrame(img) { delay ->
            // A frame was skipped to keep about 30 per second: draw the newest one a little later.
            if (!redrawPosted) {
                redrawPosted = true
                handler.postDelayed({
                    redrawPosted = false
                    val newest = synchronized(lock) { if (released) null else latest }
                    if (newest != null) record(newest)
                }, delay)
            }
        }
    }

    /**
     * Runs [use] with the newest frame, for a screenshot. The frame is only valid during the call,
     * which holds up screen reads, so [use] should only copy it. Null when there is no frame yet.
     */
    fun <T> withLatest(use: (Image) -> T): T? {
        synchronized(lock) {
            if (released) return null
            val img = latest ?: return null
            return use(img)
        }
    }

    /** Follows screen rotation: the mirror and the reader are resized to the new screen size. */
    private fun resizeIfNeeded() {
        val size = screenSize()
        synchronized(lock) {
            if (released || (size.x == width && size.y == height)) return
            val old = reader
            val r = newReader(size.x, size.y)
            try {
                display?.resize(size.x, size.y, densityDpi)
                display?.surface = r.surface
            } catch (e: RuntimeException) {
                Log.w(TAG, "could not resize the screen mirror", e)
                r.close()
                return
            }
            latest?.close()
            latest = null
            buf = null
            cacheValid = false
            reader = r
            width = size.x
            height = size.y
            old?.close()
        }
    }

    /** Selects the buffer reads should use; call with [lock] held. Returns false if there is no frame. */
    private fun prepare(): Boolean {
        if (released) return false
        if (cacheEnabled && cacheValid) return true
        if (buf != null && bufIsLatest && !cacheEnabled) return true
        var img = latest
        if (img == null) {
            // Nothing has been drawn into the mirror yet (just started, or just rotated).
            val deadline = System.currentTimeMillis() + FIRST_FRAME_TIMEOUT_MS
            while (latest == null && !released) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return false
                try {
                    lock.wait(left)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            img = latest ?: return false
        }
        val plane = img.planes[0]
        val live = plane.buffer.order(ByteOrder.LITTLE_ENDIAN)
        rowStride = plane.rowStride
        pixelStride = plane.pixelStride
        bufW = img.width
        bufH = img.height
        if (cacheEnabled) {
            val src = live.duplicate()
            src.rewind()
            var c = cacheBuf
            if (c == null || c.capacity() < src.remaining()) {
                c = ByteBuffer.allocateDirect(src.remaining())
                cacheBuf = c
            }
            c.clear()
            c.put(src)
            c.order(ByteOrder.LITTLE_ENDIAN)
            buf = c
            bufIsLatest = false
            cacheValid = true
        } else {
            buf = live
            bufIsLatest = true
        }
        return true
    }

    fun readPixels(xs: IntArray, ys: IntArray, count: Int, out: IntArray): Boolean {
        synchronized(lock) {
            if (!prepare()) return false
            val b = buf ?: return false
            val w = bufW
            val h = bufH
            val rs = rowStride
            val ps = pixelStride
            val limit = b.limit() - 4
            for (i in 0 until count) {
                val x = xs[i]
                val y = ys[i]
                if (x < 0 || y < 0 || x >= w || y >= h) {
                    out[i] = 0
                    continue
                }
                val o = y * rs + x * ps
                if (o > limit) {
                    out[i] = 0
                    continue
                }
                // Stored as R,G,B,A bytes; a little-endian int is therefore 0xAABBGGRR.
                val v = b.getInt(o)
                out[i] = OPAQUE or ((v and 0xFF) shl 16) or (v and 0xFF00) or ((v shr 16) and 0xFF)
            }
            return true
        }
    }

    fun readRect(x: Int, y: Int, w: Int, h: Int, out: IntArray): Boolean {
        synchronized(lock) {
            if (!prepare()) return false
            val b = buf ?: return false
            val limit = b.limit() - 4
            var i = 0
            for (yy in y until y + h) {
                val rowOk = yy >= 0 && yy < bufH
                val base = yy * rowStride
                for (xx in x until x + w) {
                    if (!rowOk || xx < 0 || xx >= bufW) {
                        out[i++] = 0
                        continue
                    }
                    val o = base + xx * pixelStride
                    if (o > limit) {
                        out[i++] = 0
                        continue
                    }
                    val v = b.getInt(o)
                    out[i++] = OPAQUE or ((v and 0xFF) shl 16) or (v and 0xFF00) or ((v shr 16) and 0xFF)
                }
            }
            return true
        }
    }

    /** While enabled, reads use one frozen copy of the screen taken at the next read. */
    fun setCache(enabled: Boolean) {
        synchronized(lock) {
            cacheEnabled = enabled
            cacheValid = false
            buf = null
            bufIsLatest = false
            if (!enabled) cacheBuf = null
        }
    }

    fun release() {
        synchronized(lock) {
            if (released) return
            released = true
            buf = null
            cacheBuf = null
            lock.notifyAll()
        }
        try {
            displayManager.unregisterDisplayListener(displayListener)
        } catch (_: RuntimeException) {
        }
        try {
            projection.unregisterCallback(projectionCallback)
        } catch (_: RuntimeException) {
        }
        synchronized(lock) {
            try {
                display?.release()
            } catch (_: RuntimeException) {
            }
            display = null
            latest?.close()
            latest = null
            reader?.close()
            reader = null
        }
        thread.quitSafely()
    }

    private companion object {
        const val TAG = "RpaCapture"
        const val FIRST_FRAME_TIMEOUT_MS = 1500L
        const val OPAQUE = 0xFF shl 24
    }
}
