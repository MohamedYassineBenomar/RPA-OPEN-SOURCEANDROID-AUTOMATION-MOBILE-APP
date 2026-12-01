package com.rpa.console

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Takes a screenshot at a fixed interval into the phone's gallery: each recording gets its own
 * folder in Pictures/RPA Console. Screenshots come from the screen mirror scripts already read, so
 * scripts keep running normally; copying a frame takes a few milliseconds and saving it happens on
 * this class's own thread.
 */
class ScreenShooter(
    private val context: Context,
    private val frames: () -> ScreenCapturer?,
    private val onProblem: (String) -> Unit,
) {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var intervalMs = AppSettings.DEFAULT_SHOT_MS
    private var nextAt = 0L
    private var folder = ""
    private var legacyDir: File? = null
    private var copy: Bitmap? = null
    private var scratch: ByteBuffer? = null
    private var frameW = 0
    private var frameH = 0
    private var problemTold = false

    /** Screenshots saved since [start]. Written on the shooting thread. */
    @Volatile
    private var count = 0

    @Volatile
    var active = false
        private set

    /** Starts taking a screenshot every [interval] ms, the first one right away. Returns null, or why not. */
    fun start(interval: Long): String? {
        if (active) return null
        folder = "RPA Console " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date())
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION")
            val dir = File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), ScreenRecorder.FOLDER), folder)
            if (!dir.isDirectory && !dir.mkdirs()) return "cannot create $dir (storage permission?)"
            legacyDir = dir
        }
        intervalMs = interval.coerceIn(AppSettings.MIN_SHOT_MS, AppSettings.MAX_SHOT_MS)
        count = 0
        problemTold = false
        val t = HandlerThread("rpa-shots").apply { start() }
        val h = Handler(t.looper)
        thread = t
        handler = h
        active = true
        // The first one a moment later, once the console has folded away.
        nextAt = SystemClock.uptimeMillis() + FIRST_SHOT_MS
        h.postAtTime(tick, nextAt)
        return null
    }

    /**
     * Stops taking screenshots, after the one being saved. Returns how many were saved and where,
     * or null when there were none.
     */
    fun stop(): Pair<Int, String>? {
        if (!active) return null
        active = false
        handler?.removeCallbacks(tick)
        thread?.let {
            it.quitSafely()
            try {
                it.join(2500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        thread = null
        handler = null
        copy = null
        scratch = null
        legacyDir = null
        val n = count
        return if (n > 0) Pair(n, "Pictures/${ScreenRecorder.FOLDER}/$folder") else null
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            shoot()
            // A steady rhythm: a slow save does not push the next screenshots later.
            val now = SystemClock.uptimeMillis()
            nextAt += intervalMs
            if (nextAt <= now) nextAt = now + intervalMs - (now - nextAt) % intervalMs
            if (active) handler?.postAtTime(this, nextAt)
        }
    }

    private fun shoot() {
        val capturer = frames() ?: return
        val frame = capturer.withLatest { copyFrame(it) } ?: return
        val picture = if (frame.width != frameW || frame.height != frameH) Bitmap.createBitmap(frame, 0, 0, frameW, frameH) else frame
        val name = String.format(Locale.US, "%04d %s.jpg", count + 1, SimpleDateFormat("HH.mm.ss", Locale.US).format(Date()))
        try {
            save(picture, name)
            count++
        } catch (e: Exception) {
            Log.w(TAG, "could not save $name", e)
            if (!problemTold) {
                problemTold = true
                onProblem(e.message ?: e.javaClass.simpleName)
            }
        } finally {
            if (picture !== frame) picture.recycle()
        }
    }

    /** Copies [image] into a reused bitmap (as wide as the frame's rows, which can be padded). */
    private fun copyFrame(image: Image): Bitmap {
        val plane = image.planes[0]
        val stride = plane.rowStride / plane.pixelStride
        var b = copy
        if (b == null || b.width != stride || b.height != image.height) {
            b = Bitmap.createBitmap(stride, image.height, Bitmap.Config.ARGB_8888)
            copy = b
        }
        frameW = image.width
        frameH = image.height
        val needed = b.byteCount
        val buffer = plane.buffer.duplicate()
        buffer.rewind()
        if (buffer.remaining() >= needed) {
            b.copyPixelsFromBuffer(buffer)
        } else {
            // The last row of the frame can be shorter than the others: pad it.
            var s = scratch
            if (s == null || s.capacity() < needed) {
                s = ByteBuffer.allocateDirect(needed)
                scratch = s
            }
            s.clear()
            s.put(buffer)
            while (s.position() < needed) s.put(0)
            s.flip()
            b.copyPixelsFromBuffer(s)
        }
        return b
    }

    private fun save(picture: Bitmap, name: String) {
        val dir = legacyDir
        if (dir != null) {
            val file = File(dir, name)
            file.outputStream().use { if (!picture.compress(Bitmap.CompressFormat.JPEG, QUALITY, it)) throw IllegalStateException("could not encode") }
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
            return
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + ScreenRecorder.FOLDER + "/" + folder)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IllegalStateException("the gallery refused a new picture")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("cannot write the picture")
            out.use { if (!picture.compress(Bitmap.CompressFormat.JPEG, QUALITY, it)) throw IllegalStateException("could not encode") }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: RuntimeException) {
            }
            throw e
        }
    }

    companion object {
        private const val TAG = "RpaShooter"
        private const val QUALITY = 90
        private const val FIRST_SHOT_MS = 300L
    }
}
