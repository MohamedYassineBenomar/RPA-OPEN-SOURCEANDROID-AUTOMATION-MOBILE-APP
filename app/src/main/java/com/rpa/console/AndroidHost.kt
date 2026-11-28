package com.rpa.console

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.widget.Toast
import com.rpa.engine.OcrBlock
import com.rpa.engine.Overlay
import com.rpa.engine.ScriptError
import com.rpa.engine.ScriptHost
import com.rpa.engine.StopSignal

/** Connects the script engine to the real phone: screen pixels, touches, overlays, text recognition. */
class AndroidHost(
    private val context: Context,
    private val capturer: ScreenCapturer,
    private val overlays: OverlayManager,
    private val ocr: OcrEngine,
    private val logSink: (String) -> Unit,
) : ScriptHost {
    private val main = Handler(Looper.getMainLooper())
    private var warnedCancelled = false

    override fun screenWidth(): Int = capturer.width
    override fun screenHeight(): Int = capturer.height

    override fun readPixels(xs: IntArray, ys: IntArray, count: Int, out: IntArray): Boolean =
        capturer.readPixels(xs, ys, count, out)

    override fun readRect(x: Int, y: Int, w: Int, h: Int, out: IntArray): Boolean =
        capturer.readRect(x, y, w, h, out)

    override fun setScreenCache(enabled: Boolean) = capturer.setCache(enabled)

    private fun touch(): TouchService = TouchService.instance ?: throw ScriptError(
        "Clicks and swipes need Touch control. Open the RPA Console app and switch on " +
            "\"Touch control\" in the accessibility settings, then run the script again."
    )

    private fun clampX(x: Int): Float = x.coerceIn(0, Math.max(0, capturer.width - 1)).toFloat()
    private fun clampY(y: Int): Float = y.coerceIn(0, Math.max(0, capturer.height - 1)).toFloat()

    private fun send(path: Path, durationMs: Long) {
        val service = touch()
        val delivered = try {
            service.perform(path, durationMs)
        } catch (e: InterruptedException) {
            throw StopSignal()
        } catch (e: RuntimeException) {
            throw ScriptError("The touch could not be sent: ${e.message ?: e.javaClass.simpleName}")
        }
        if (!delivered && !warnedCancelled) {
            warnedCancelled = true
            logSink("Note: a touch was cancelled by the system (this happens when the screen is touched at the same moment).")
        }
    }

    override fun tap(x: Int, y: Int, holdMs: Long) {
        val px = clampX(x)
        val py = clampY(y)
        val path = Path()
        path.moveTo(px, py)
        path.lineTo(px, py)
        send(path, holdMs)
    }

    override fun swipe(xs: IntArray, ys: IntArray, count: Int, durationMs: Long) {
        if (count <= 0) return
        val path = Path()
        path.moveTo(clampX(xs[0]), clampY(ys[0]))
        for (i in 1 until count) path.lineTo(clampX(xs[i]), clampY(ys[i]))
        if (count == 1) path.lineTo(clampX(xs[0]), clampY(ys[0]))
        send(path, durationMs)
    }

    override fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            throw StopSignal()
        }
    }

    override fun recognizeText(x: Int, y: Int, w: Int, h: Int, scale: Double): List<OcrBlock>? {
        val sw = capturer.width
        val sh = capturer.height
        val left = x.coerceIn(0, sw)
        val top = y.coerceIn(0, sh)
        val right = (x + w).coerceIn(0, sw)
        val bottom = (y + h).coerceIn(0, sh)
        val rw = right - left
        val rh = bottom - top
        if (rw < 4 || rh < 4) return null
        val pixels = IntArray(rw * rh)
        if (!capturer.readRect(left, top, rw, rh, pixels)) return null
        val bitmap = Bitmap.createBitmap(pixels, rw, rh, Bitmap.Config.ARGB_8888)
        return try {
            ocr.recognize(bitmap, left, top, scale)
        } catch (e: StopSignal) {
            throw e
        } catch (e: RuntimeException) {
            Log.w(TAG, "text recognition failed", e)
            null
        }
    }

    override fun log(text: String) = logSink(text)

    override fun toast(text: String) {
        main.post { Toast.makeText(context.applicationContext, text, Toast.LENGTH_SHORT).show() }
    }

    override fun vibrate(ms: Long) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= 31) {
                context.getSystemService(VibratorManager::class.java).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(ms.coerceIn(1, 5000), VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: RuntimeException) {
            Log.w(TAG, "vibrate failed", e)
        }
    }

    override fun beep() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 200)
            main.postDelayed({ tone.release() }, 600)
        } catch (e: RuntimeException) {
            Log.w(TAG, "beep failed", e)
        }
    }

    override fun newOverlay(): Overlay = overlays.newOverlay()

    override fun highlight(x: Int, y: Int, w: Int, h: Int, argb: Int, strokeWidth: Int) =
        overlays.highlight(x, y, w, h, argb, strokeWidth)

    override fun highlightOff() = overlays.highlightOff()

    override fun clipboardGet(): String? = try {
        val cm = context.getSystemService(ClipboardManager::class.java)
        val clip = cm.primaryClip
        if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(context)?.toString() else null
    } catch (e: RuntimeException) {
        null
    }

    override fun clipboardSet(text: String) {
        main.post {
            try {
                context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("RPA Console", text))
            } catch (e: RuntimeException) {
                Log.w(TAG, "clipboard set failed", e)
            }
        }
    }

    private companion object {
        const val TAG = "RpaHost"
    }
}
