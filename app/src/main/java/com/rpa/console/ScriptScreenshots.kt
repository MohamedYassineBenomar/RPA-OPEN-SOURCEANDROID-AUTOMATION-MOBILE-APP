package com.rpa.console

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/**
 * Screenshots a script takes with `screenshot()`, saved in the gallery under
 * Pictures/RPA Console/Screenshots. The script only waits while its pixels are copied; the
 * picture is encoded and written on a thread of its own.
 */
object ScriptScreenshots {
    private const val TAG = "RpaScreenshot"

    /** Where the pictures go, under Pictures. */
    const val FOLDER = ScreenRecorder.FOLDER + "/Screenshots"

    /** Pictures waiting to be written at once: a script taking them faster waits (each holds a copy of the screen). */
    private const val IN_FLIGHT = 2

    private val room = Semaphore(IN_FLIGHT)
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "rpa-script-shots").apply { isDaemon = true } }

    /**
     * The file name for [name]: characters files cannot have become "_", and it ends in .png
     * unless it already ends in .png, .jpg or .jpeg. No name: "Screenshot" and the time.
     */
    fun fileName(name: String?, now: Long = System.currentTimeMillis()): String {
        var base = (name ?: "").replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.').trim()
        if (base.length > 100) base = base.take(100).trim()
        if (base.isEmpty()) base = "Screenshot " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss.SSS", Locale.US).format(Date(now))
        val lower = base.lowercase(Locale.ROOT)
        return if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")) base else "$base.png"
    }

    /** Waits until a picture may be taken (see [IN_FLIGHT]); each call is followed by [save] or [cancel]. */
    @Throws(InterruptedException::class)
    fun begin() = room.acquire()

    /** The picture will not be saved after all. */
    fun cancel() = room.release()

    /**
     * Writes [pixels] ([w] x [h], 0xAARRGGBB) into [spot] in the background; [onFailed] gets the
     * reason when that fails. Called after [begin]; once it returns, the writer gives the place back.
     */
    fun save(context: Context, spot: Gallery.Spot, pixels: IntArray, w: Int, h: Int, onFailed: (String) -> Unit) {
        val app = context.applicationContext
        try {
            writer.execute {
                var picture: Bitmap? = null
                try {
                    picture = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
                    Gallery.write(app, spot, picture)
                } catch (e: Throwable) {
                    Log.w(TAG, "could not save ${spot.name}", e)
                    Gallery.discard(app, spot)
                    onFailed(e.message ?: e.javaClass.simpleName)
                } finally {
                    picture?.recycle()
                    room.release()
                }
            }
        } catch (e: RuntimeException) {
            // Not handed over: the caller still holds its place in [room].
            Gallery.discard(app, spot)
            throw e
        }
    }
}
