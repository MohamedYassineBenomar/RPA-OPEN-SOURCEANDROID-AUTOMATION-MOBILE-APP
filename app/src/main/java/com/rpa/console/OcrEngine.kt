package com.rpa.console

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.rpa.engine.OcrBlock
import com.rpa.engine.OcrLine
import com.rpa.engine.OcrWord
import com.rpa.engine.StopSignal
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Reads text from a piece of the screen with ML Kit's on-device recogniser. The model ships inside
 * the app, so nothing is downloaded and no image leaves the phone.
 */
class OcrEngine {
    private var recognizer: TextRecognizer? = null

    @Synchronized
    private fun client(): TextRecognizer {
        var r = recognizer
        if (r == null) {
            r = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            recognizer = r
        }
        return r
    }

    @Volatile
    private var warmed = false

    /** Loads the model ahead of time so the first read in a script is not slow. Once is enough. */
    fun warmUp() {
        if (warmed) return
        warmed = true
        Thread({
            // It runs while a script starts: the script and the screen come first.
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            } catch (_: RuntimeException) {
            }
            try {
                val blank = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                blank.eraseColor(0xFFFFFFFF.toInt())
                recognize(blank, 0, 0, 1.0, WARM_UP_TIMEOUT_S)
            } catch (t: Throwable) {
                Log.w(TAG, "text recognition warm-up failed", t)
            }
        }, "rpa-ocr-warmup").start()
    }

    /**
     * Recognises text in [bitmap], which shows the screen area starting at ([left], [top]).
     * Returned boxes are in screen coordinates. Returns null when recognition could not run.
     * Must not be called on the main thread.
     */
    fun recognize(
        bitmap: Bitmap, left: Int, top: Int, scale: Double, timeoutSeconds: Long = TIMEOUT_S,
    ): List<OcrBlock>? {
        // The recogniser needs at least 32x32 px and works best with letters 16 px or taller,
        // so small regions are enlarged; the script may ask for more with TParam.scale().
        var factor = if (scale > 0) scale else 1.0
        val shortest = minOf(bitmap.width, bitmap.height)
        if (shortest * factor < MIN_SIDE) factor = MIN_SIDE.toDouble() / shortest
        if (factor > 8.0) factor = 8.0
        val input = if (Math.abs(factor - 1.0) < 0.01) bitmap else Bitmap.createScaledBitmap(
            bitmap,
            Math.max(32, Math.round(bitmap.width * factor).toInt()),
            Math.max(32, Math.round(bitmap.height * factor).toInt()),
            true,
        )
        val sx = bitmap.width.toDouble() / input.width
        val sy = bitmap.height.toDouble() / input.height
        val result = try {
            Tasks.await(client().process(InputImage.fromBitmap(input, 0)), timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            throw StopSignal()
        } catch (e: ExecutionException) {
            Log.w(TAG, "text recognition failed", e.cause)
            return null
        } catch (e: TimeoutException) {
            // The recogniser may still be working on the picture: it is left to the garbage collector.
            Log.w(TAG, "text recognition timed out")
            return null
        }
        // The resized copy is not needed any more (boxes are scaled back with sx and sy).
        if (input !== bitmap) input.recycle()

        fun box(r: Rect?): IntArray {
            if (r == null) return intArrayOf(left, top, bitmap.width, bitmap.height)
            return intArrayOf(
                left + Math.round(r.left * sx).toInt(), top + Math.round(r.top * sy).toInt(),
                Math.round(r.width() * sx).toInt(), Math.round(r.height() * sy).toInt(),
            )
        }

        val blocks = ArrayList<OcrBlock>(result.textBlocks.size)
        for (b in result.textBlocks) {
            val lines = ArrayList<OcrLine>(b.lines.size)
            for (l in b.lines) {
                val words = ArrayList<OcrWord>(l.elements.size)
                for (e in l.elements) {
                    val wb = box(e.boundingBox)
                    words.add(OcrWord(e.text, wb[0], wb[1], wb[2], wb[3]))
                }
                val lb = box(l.boundingBox)
                lines.add(OcrLine(l.text, lb[0], lb[1], lb[2], lb[3], words))
            }
            val bb = box(b.boundingBox)
            blocks.add(OcrBlock(b.text, bb[0], bb[1], bb[2], bb[3], lines))
        }
        return blocks
    }

    @Synchronized
    fun close() {
        recognizer?.close()
        recognizer = null
    }

    private companion object {
        const val TAG = "RpaOcr"
        const val MIN_SIDE = 96
        const val TIMEOUT_S = 20L

        /** The first read loads the model, which can take a while on a slow or busy device. */
        const val WARM_UP_TIMEOUT_S = 120L
    }
}
