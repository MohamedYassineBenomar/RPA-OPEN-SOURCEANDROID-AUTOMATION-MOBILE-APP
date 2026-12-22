package com.rpa.console

import android.content.Context
import android.graphics.Bitmap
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
 * Mirrors the screen and answers pixel queries from the newest frame.
 *
 * The screen is mirrored into an [ImageReader]. Frames are taken from it only when something reads
 * the screen: a read takes the newest frame Android has drawn, so it is never stale, and frames
 * nobody looks at cost the app nothing (no wake-up, no copy). Only while a video is recorded is every
 * frame taken as it comes, to be drawn into the video. Pixels are read straight out of the frame's
 * buffer without copying it.
 *
 * While nothing needs the screen (no script running, nothing being recorded) the mirror is paused:
 * Android then stops drawing the screen a second time for it, which saves battery.
 */
class ScreenCapturer(
    private val context: Context,
    private val projection: MediaProjection,
    private val onEnded: () -> Unit,
    /** Makes the screen draw a new frame (the mirror only gets frames when something changes). */
    private val nudge: () -> Unit,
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

    /** True while Android draws the screen into the reader; false while the mirror is paused. */
    private var mirroring = true

    /** True while every frame is taken as it arrives (to record it); otherwise frames are taken when read. */
    private var streaming = false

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

    private val frameListener = ImageReader.OnImageAvailableListener { onFrame(it) }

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
        if (streaming) r.setOnImageAvailableListener(frameListener, handler)
        return r
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): Point {
        val p = Point()
        displayManager.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
        return p
    }

    /** While streaming: a new frame has arrived. Runs on this mirror's thread. */
    private fun onFrame(r: ImageReader) {
        val img: Image
        synchronized(lock) {
            if (released || r !== reader || !streaming) return
            img = take(r) ?: return
        }
        record(img)
    }

    /** Swaps in the newest frame the reader holds, if there is one newer than [latest]. [lock] held. */
    private fun take(r: ImageReader): Image? {
        val img = try {
            r.acquireLatestImage()
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not acquire frame", e)
            null
        } ?: return null
        latest?.close()
        latest = img
        if (bufIsLatest) buf = null
        lock.notifyAll()
        return img
    }

    /** Before a read: the newest frame, unless frames are already taken as they come. [lock] held. */
    private fun refresh() {
        if (streaming || !mirroring) return
        take(reader ?: return)
    }

    /** Drops frames left in the reader, so none from before a pause is read after it. [lock] held. */
    private fun drain() {
        try {
            reader?.acquireLatestImage()?.close()
        } catch (_: RuntimeException) {
        }
    }

    /** Set while the screen is being recorded: every new frame is also handed to it. */
    @Volatile
    var recorder: ScreenRecorder? = null
    private var redrawPosted = false

    /** Runs on this mirror's thread, which is also the only one that closes frames while streaming. */
    private fun record(img: Image) {
        val rec = recorder ?: return
        if (!rec.recording) return
        rec.onFrame(img) { delay ->
            // A frame was skipped to keep about 30 per second: draw the newest one a little later.
            if (!redrawPosted) {
                redrawPosted = true
                handler.postDelayed({
                    redrawPosted = false
                    val newest = synchronized(lock) { if (released || !streaming) null else latest }
                    if (newest != null) record(newest)
                }, delay)
            }
        }
    }

    /**
     * Takes every frame as it arrives ([on], while a video is recorded) or only when the screen is
     * read (the default, which costs nothing between reads).
     */
    fun setStreaming(on: Boolean) {
        synchronized(lock) {
            if (released || streaming == on) return
            streaming = on
            reader?.setOnImageAvailableListener(if (on) frameListener else null, handler)
            if (on) take(reader ?: return)
        }
    }

    /**
     * Pauses the mirror while nothing needs the screen, and resumes it. Resuming takes about one frame,
     * and the first read waits for it.
     */
    fun setMirroring(on: Boolean) {
        synchronized(lock) {
            if (released || mirroring == on) return
            mirroring = on
            if (on) {
                drain()
                try {
                    display?.surface = reader?.surface
                } catch (e: RuntimeException) {
                    Log.w(TAG, "could not resume the screen mirror", e)
                }
            } else {
                try {
                    display?.surface = null
                } catch (e: RuntimeException) {
                    Log.w(TAG, "could not pause the screen mirror", e)
                }
                latest?.close()
                latest = null
                buf = null
                bufIsLatest = false
                cacheValid = false
                drain()
            }
            Log.i(TAG, if (on) "mirror resumed" else "mirror paused")
        }
        // Something on screen has to change for Android to draw a first frame into the mirror.
        if (on) nudge()
    }

    /**
     * Runs [use] with the newest frame, for a screenshot. The frame is only valid during the call,
     * which holds up screen reads, so [use] should only copy it. Null when there is no frame yet.
     */
    fun <T> withLatest(use: (Image) -> T): T? {
        synchronized(lock) {
            if (released) return null
            refresh()
            val img = latest ?: return null
            return use(img)
        }
    }

    /**
     * Tells two frames apart: the time stamp of the newest frame, or 0 when there is none. It stays
     * the same for as long as nothing on the screen changes.
     */
    fun frameStamp(): Long {
        synchronized(lock) {
            if (released) return 0
            refresh()
            return latest?.timestamp ?: 0
        }
    }

    /**
     * How light the live screen is at [count] points (never the Cache.screen() snapshot): 0 (black)
     * to 255 (white) into [out]. False when there is no frame.
     */
    fun lightAt(xs: IntArray, ys: IntArray, count: Int, out: IntArray): Boolean {
        synchronized(lock) {
            if (released) return false
            refresh()
            val img = latest ?: return false
            return try {
                val plane = img.planes[0]
                val b = plane.buffer
                val rs = plane.rowStride
                val ps = plane.pixelStride
                val limit = b.limit() - 3
                for (i in 0 until count) {
                    val x = xs[i]
                    val y = ys[i]
                    val o = y * rs + x * ps
                    if (x < 0 || y < 0 || x >= img.width || y >= img.height || o >= limit) {
                        out[i] = 0
                        continue
                    }
                    // Stored as R,G,B,A bytes.
                    val r = b.get(o).toInt() and 0xFF
                    val g = b.get(o + 1).toInt() and 0xFF
                    val bl = b.get(o + 2).toInt() and 0xFF
                    out[i] = (r * 299 + g * 587 + bl * 114) / 1000
                }
                true
            } catch (e: RuntimeException) {
                Log.w(TAG, "could not read the frame", e)
                false
            }
        }
    }

    /**
     * Runs [use] on the live screen's picture (never the Cache.screen() snapshot), given the colour at
     * any point of it, its width and its height. Null when there is no frame. The picture is only
     * valid during the call, which holds up other reads.
     */
    fun <T> withPixels(use: (PhonePopup.Pixels, Int, Int) -> T?): T? {
        synchronized(lock) {
            if (released) return null
            refresh()
            val img = latest ?: return null
            return try {
                val plane = img.planes[0]
                val b = plane.buffer
                val rs = plane.rowStride
                val ps = plane.pixelStride
                // Stored as R,G,B,A bytes.
                use({ x, y ->
                    val o = y * rs + x * ps
                    ((b.get(o).toInt() and 0xFF) shl 16) or ((b.get(o + 1).toInt() and 0xFF) shl 8) or (b.get(o + 2).toInt() and 0xFF)
                }, img.width, img.height)
            } catch (e: RuntimeException) {
                Log.w(TAG, "could not look at the frame", e)
                null
            }
        }
    }

    /**
     * A copy of the live screen as a picture of its own (never the Cache.screen() snapshot), or null
     * when there is no frame. The caller recycles it.
     */
    fun snapshot(): Bitmap? {
        synchronized(lock) {
            if (released) return null
            refresh()
            val img = latest ?: return null
            return try {
                val plane = img.planes[0]
                val stride = plane.rowStride / plane.pixelStride
                val src = plane.buffer.duplicate()
                src.rewind()
                // Rows can be padded; the last one may stop at the last pixel.
                val padded = Bitmap.createBitmap(stride, img.height, Bitmap.Config.ARGB_8888)
                if (src.remaining() >= padded.byteCount) {
                    padded.copyPixelsFromBuffer(src)
                } else {
                    val whole = ByteBuffer.allocate(padded.byteCount)
                    whole.put(src)
                    whole.rewind()
                    padded.copyPixelsFromBuffer(whole)
                }
                if (stride == img.width) padded else Bitmap.createBitmap(padded, 0, 0, img.width, img.height).also { padded.recycle() }
            } catch (e: RuntimeException) {
                Log.w(TAG, "could not copy the frame", e)
                null
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "no memory to copy the frame")
                null
            }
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
                if (mirroring) display?.surface = r.surface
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
        refresh()
        if (buf != null && bufIsLatest && !cacheEnabled) return true
        var img = latest
        if (img == null) {
            // Nothing has been drawn into the mirror yet (just started, resumed or rotated).
            if (!mirroring) return false
            val start = System.currentTimeMillis()
            val deadline = start + FIRST_FRAME_TIMEOUT_MS
            var nudged = false
            while (latest == null && !released && mirroring) {
                val now = System.currentTimeMillis()
                val left = deadline - now
                if (left <= 0) return false
                if (!nudged && now - start >= NUDGE_AFTER_MS) {
                    nudged = true
                    nudge()
                }
                try {
                    // While streaming the frame listener wakes this up; otherwise look again shortly.
                    lock.wait(if (streaming) left else Math.min(left, POLL_MS))
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
                refresh()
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

        /** While waiting for a first frame without the frame listener: how often to look. */
        const val POLL_MS = 4L

        /** A first frame that has not come after this long is asked for by changing the screen. */
        const val NUDGE_AFTER_MS = 120L
        const val OPAQUE = 0xFF shl 24
    }
}
