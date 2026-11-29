package com.rpa.console

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records the screen into a video in the phone's gallery (Movies/RPA Console).
 *
 * Android lets an app turn one screen-sharing grant into only one mirror of the screen, and the
 * console's mirror is what scripts read pixels from. So instead of a second mirror, every frame the
 * mirror delivers is also drawn into the video encoder. On Android 10 and later the frame is drawn
 * straight from the graphics memory it is already in, without copying it, so scripts keep their
 * speed while recording. Frames are drawn on the screen mirror's own thread.
 */
class ScreenRecorder(private val context: Context) {
    private val lock = Object()
    private var recorder: MediaRecorder? = null
    private var surface: Surface? = null
    private var output: ParcelFileDescriptor? = null
    private var itemUri: Uri? = null
    private var legacyFile: File? = null
    private var displayName = ""
    private var videoW = 0
    private var videoH = 0
    private var frames = 0
    private var lastDraw = 0L
    private var copyBitmap: Bitmap? = null
    private var copyScratch: ByteBuffer? = null
    private var hardwareFailed = false
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    @Volatile
    var recording = false
        private set

    /** Starts a new video of a [screenW] × [screenH] screen. Returns null, or why it could not start. */
    fun start(screenW: Int, screenH: Int): String? {
        synchronized(lock) {
            if (recording) return null
            if (screenW <= 0 || screenH <= 0) return "the screen size is not known yet"
            val size = videoSize(screenW, screenH)
            displayName = "RPA Console " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date()) + ".mp4"
            try {
                val fd = openOutput()
                output = fd
                val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
                recorder = r
                r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                r.setVideoSize(size.first, size.second)
                r.setVideoFrameRate(30)
                r.setVideoEncodingBitRate(Math.max(2_000_000, size.first * size.second * 4))
                r.setOutputFile(fd.fileDescriptor)
                r.setOnErrorListener { _, what, extra -> Log.w(TAG, "recorder error $what/$extra") }
                r.prepare()
                r.start()
                surface = r.surface
                videoW = size.first
                videoH = size.second
                frames = 0
                lastDraw = 0
                recording = true
                return null
            } catch (e: Exception) {
                Log.w(TAG, "could not start recording", e)
                try {
                    recorder?.release()
                } catch (_: RuntimeException) {
                }
                recorder = null
                closeOutput()
                discard()
                return e.message ?: e.javaClass.simpleName
            }
        }
    }

    /** Ends the video. Returns where it was saved, or null when nothing was recorded. */
    fun stop(): String? {
        val r: MediaRecorder
        synchronized(lock) {
            if (!recording) return null
            recording = false
            r = recorder ?: return null
            recorder = null
            surface = null // no frame is drawn from here on
        }
        var ok = frames > 0
        try {
            r.stop()
        } catch (e: RuntimeException) {
            Log.w(TAG, "recording had no usable frames", e)
            ok = false
        }
        r.release()
        closeOutput()
        return if (ok) publish() else {
            discard()
            null
        }
    }

    /**
     * Draws [image], the newest frame of the screen mirror, into the video. Frames come faster than a
     * video needs; skipped ones are made up for by [later], which redraws the newest frame after the
     * given delay so the video always ends on what the screen last showed.
     */
    fun onFrame(image: Image, later: (Long) -> Unit) {
        synchronized(lock) {
            val s = surface ?: return
            val gap = if (hardwareFailed || Build.VERSION.SDK_INT < 29) SLOW_FRAME_MS else FRAME_MS
            val now = SystemClock.uptimeMillis()
            val since = now - lastDraw
            if (since < gap) {
                later(gap - since)
                return
            }
            lastDraw = now
            try {
                draw(s, image)
                frames++
            } catch (e: Exception) {
                Log.w(TAG, "could not record a frame", e)
            }
        }
    }

    private fun draw(s: Surface, image: Image) {
        val src = Rect(0, 0, image.width, image.height)
        val dst = fit(image.width, image.height)
        var hardware: HardwareBuffer? = null
        var bitmap: Bitmap? = null
        if (Build.VERSION.SDK_INT >= 29 && !hardwareFailed) {
            try {
                hardware = image.hardwareBuffer
                bitmap = hardware?.let { Bitmap.wrapHardwareBuffer(it, ColorSpace.get(ColorSpace.Named.SRGB)) }
            } catch (e: RuntimeException) {
                bitmap = null
            }
            if (bitmap == null) {
                // This phone cannot share the frame with the encoder: copy frames from now on.
                hardwareFailed = true
                hardware?.close()
                hardware = null
            }
        }
        val frame = bitmap ?: copied(image)
        val canvas = s.lockHardwareCanvas()
        try {
            canvas.drawColor(Color.BLACK)
            canvas.drawBitmap(frame, src, dst, paint)
        } finally {
            s.unlockCanvasAndPost(canvas)
            hardware?.close()
        }
    }

    /** The frame copied into an ordinary bitmap (Android 8 and 9, or when sharing it fails). */
    private fun copied(image: Image): Bitmap {
        val plane = image.planes[0]
        val stride = plane.rowStride / plane.pixelStride
        var b = copyBitmap
        if (b == null || b.width != stride || b.height != image.height) {
            b = Bitmap.createBitmap(stride, image.height, Bitmap.Config.ARGB_8888)
            copyBitmap = b
        }
        val needed = b.byteCount
        val buffer = plane.buffer.duplicate()
        buffer.rewind()
        if (buffer.remaining() >= needed) {
            b.copyPixelsFromBuffer(buffer)
        } else {
            // The last row of the frame can be shorter than the others: pad it.
            var scratch = copyScratch
            if (scratch == null || scratch.capacity() < needed) {
                scratch = ByteBuffer.allocateDirect(needed)
                copyScratch = scratch
            }
            scratch.clear()
            scratch.put(buffer)
            while (scratch.position() < needed) scratch.put(0)
            scratch.flip()
            b.copyPixelsFromBuffer(scratch)
        }
        return b
    }

    /** Where a [w] × [h] frame goes in the video: as large as fits, centred, shape kept. */
    private fun fit(w: Int, h: Int): Rect {
        val scale = Math.min(videoW.toFloat() / w, videoH.toFloat() / h)
        val dw = (w * scale).toInt()
        val dh = (h * scale).toInt()
        val left = (videoW - dw) / 2
        val top = (videoH - dh) / 2
        return Rect(left, top, left + dw, top + dh)
    }

    // ----- the video file ---------------------------------------------------------------------------

    private fun openOutput(): ParcelFileDescriptor {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + FOLDER)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IllegalStateException("the gallery refused a new video")
            itemUri = uri
            return context.contentResolver.openFileDescriptor(uri, "w") ?: throw IllegalStateException("cannot write the video")
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) throw IllegalStateException("cannot create $dir (storage permission?)")
        val file = File(dir, displayName)
        legacyFile = file
        return ParcelFileDescriptor.open(
            file, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY,
        )
    }

    private fun closeOutput() {
        try {
            output?.close()
        } catch (_: Exception) {
        }
        output = null
    }

    /** Makes the finished video visible in the gallery. */
    private fun publish(): String {
        itemUri?.let { uri ->
            try {
                context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            } catch (e: RuntimeException) {
                Log.w(TAG, "could not publish $uri", e)
            }
        }
        legacyFile?.let { MediaScannerConnection.scanFile(context, arrayOf(it.absolutePath), arrayOf("video/mp4"), null) }
        itemUri = null
        legacyFile = null
        return "Movies/$FOLDER/$displayName"
    }

    private fun discard() {
        itemUri?.let {
            try {
                context.contentResolver.delete(it, null, null)
            } catch (_: RuntimeException) {
            }
        }
        legacyFile?.delete()
        itemUri = null
        legacyFile = null
    }

    companion object {
        private const val TAG = "RpaRecorder"
        const val FOLDER = "RPA Console"
        private const val FRAME_MS = 33L // about 30 frames a second
        private const val SLOW_FRAME_MS = 100L // when every frame has to be copied

        /**
         * The video's size: the screen's shape, at most 1920 × 1088 (what phone encoders all accept),
         * in multiples of 16.
         */
        fun videoSize(w: Int, h: Int): Pair<Int, Int> {
            val long = Math.max(w, h)
            val short = Math.min(w, h)
            val scale = Math.min(1f, Math.min(1920f / long, 1088f / short))
            fun round16(v: Float) = Math.max(16, (v / 16).toInt() * 16)
            return Pair(round16(w * scale), round16(h * scale))
        }
    }
}
