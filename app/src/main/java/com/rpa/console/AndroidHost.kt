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
import android.os.SystemClock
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
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Connects the script engine to the real phone: screen pixels, touches, overlays, text recognition. */
class AndroidHost(
    private val context: Context,
    private val capturer: ScreenCapturer,
    private val overlays: OverlayManager,
    private val ocr: OcrEngine,
    private val icon: FloatingIcon,
    /**
     * How long one look at the live screen takes, in milliseconds (0 = as fast as possible).
     * Macrorify spends roughly this long grabbing a screenshot for every Color.get / getAll, and
     * scripts written there count loop iterations as time, so matching it keeps their timing.
     */
    private val captureMs: Long,
    /** Holds touches while Android's "isn't responding" message is up, and notes each touch. */
    private val watch: NotRespondingWatch?,
    private val logSink: (String) -> Unit,
) : ScriptHost {
    private val main = Handler(Looper.getMainLooper())
    private var warnedCancelled = false
    @Volatile private var warnedShot = false
    private var cacheOn = false
    private var cacheFilled = false

    override fun screenWidth(): Int = capturer.width
    override fun screenHeight(): Int = capturer.height

    /** Accounts for the time a screenshot takes; reads from a Cache.screen() snapshot are free. */
    private fun pace() {
        if (cacheOn) {
            if (cacheFilled) return
            cacheFilled = true
        }
        if (captureMs > 0) sleep(captureMs)
    }

    override fun readPixels(xs: IntArray, ys: IntArray, count: Int, out: IntArray): Boolean {
        val ok = capturer.readPixels(xs, ys, count, out)
        pace()
        return ok
    }

    override fun readRect(x: Int, y: Int, w: Int, h: Int, out: IntArray): Boolean {
        val ok = capturer.readRect(x, y, w, h, out)
        pace()
        return ok
    }

    override fun setScreenCache(enabled: Boolean) {
        cacheOn = enabled
        cacheFilled = false
        capturer.setCache(enabled)
    }

    private fun touch(): TouchService = TouchService.instance ?: throw ScriptError(
        "Touch control stopped working, so this click or swipe could not be made. Tap the status " +
            "line (or open the RPA Console app) to switch \"RPA Console touch control\" back on " +
            "(if it shows as on, switch it off and on again), then run the script again."
    )

    private fun clampX(x: Int): Float = x.coerceIn(0, Math.max(0, capturer.width - 1)).toFloat()
    private fun clampY(y: Int): Float = y.coerceIn(0, Math.max(0, capturer.height - 1)).toFloat()

    /** Sends a touch along [path], which starts at ([x], [y]). */
    private fun send(path: Path, durationMs: Long, x: Int, y: Int, swipe: Boolean) {
        // Not onto Android's "isn't responding" message: one of its buttons closes the app.
        try {
            watch?.awaitClear()
        } catch (e: InterruptedException) {
            throw StopSignal()
        }
        val service = touch()
        val underIcon = icon.covers(x, y)
        // The touch lock catches every touch, the script's too: it steps aside for the script's touches.
        val locked = icon.touchLocked
        var lockOpened = false
        val delivered = try {
            // Only when something had to step aside just now may Android not have applied it in time.
            var stepped = false
            if (locked) {
                lockOpened = true
                stepped = icon.openLock()
            }
            if (underIcon) {
                // Take the icon off screen for the touch, so it lands on what is underneath.
                val hidden = CountDownLatch(1)
                main.post {
                    icon.setAside(true)
                    icon.afterSettle { hidden.countDown() }
                }
                hidden.await(1, TimeUnit.SECONDS)
                stepped = true
            }
            val sentAt = SystemClock.uptimeMillis()
            watch?.touched(x, y, swipe)
            var ok = service.perform(path, durationMs)
            if (locked && stepped && caughtByLock(x, y, sentAt)) {
                // Android had not moved the lock aside in time and it caught the touch: send it again.
                Thread.sleep(RESEND_PAUSE_MS)
                ok = service.perform(path, durationMs)
            }
            ok
        } catch (e: InterruptedException) {
            throw StopSignal()
        } catch (e: RuntimeException) {
            throw ScriptError("The touch could not be sent: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            if (underIcon) main.post { icon.setAside(false) }
            if (lockOpened) icon.lockTouchDone()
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
        send(path, holdMs, px.toInt(), py.toInt(), swipe = false)
    }

    override fun swipe(xs: IntArray, ys: IntArray, count: Int, durationMs: Long) {
        if (count <= 0) return
        val path = Path()
        path.moveTo(clampX(xs[0]), clampY(ys[0]))
        for (i in 1 until count) path.lineTo(clampX(xs[i]), clampY(ys[i]))
        if (count == 1) path.lineTo(clampX(xs[0]), clampY(ys[0]))
        // A swipe is caught by whatever window is under its first point.
        send(path, durationMs, clampX(xs[0]).toInt(), clampY(ys[0]).toInt(), swipe = count > 1)
    }

    /** True when the touch lock caught a touch at ([x], [y]) since [since]: the script's own. */
    private fun caughtByLock(x: Int, y: Int, since: Long): Boolean {
        // Let the main thread take in a touch that has just arrived.
        val seen = CountDownLatch(1)
        main.post { seen.countDown() }
        seen.await(200, TimeUnit.MILLISECONDS)
        return icon.lockCaught(x, y, since)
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

    override fun saveScreenshot(x: Int, y: Int, w: Int, h: Int, name: String?): String? {
        val sw = capturer.width
        val sh = capturer.height
        val left = x.coerceIn(0, sw)
        val top = y.coerceIn(0, sh)
        val rw = (x + w).coerceIn(0, sw) - left
        val rh = (y + h).coerceIn(0, sh) - top
        if (rw <= 0 || rh <= 0) throw ScriptError("screenshot: the region ($x, $y, $w, $h) is outside the screen")
        try {
            ScriptScreenshots.begin()
        } catch (e: InterruptedException) {
            throw StopSignal()
        }
        var handedOver = false
        try {
            // What the script sees: the live screen, or its Cache.screen() snapshot.
            val pixels = IntArray(rw * rh)
            if (!capturer.readRect(left, top, rw, rh, pixels)) {
                shotFailed("the screen could not be read")
                return null
            }
            val spot = Gallery.reserve(context, ScriptScreenshots.FOLDER, ScriptScreenshots.fileName(name))
            ScriptScreenshots.save(context, spot, pixels, rw, rh) { problem -> shotFailed("${spot.name}: $problem") }
            handedOver = true
            return "Pictures/${ScriptScreenshots.FOLDER}/${spot.name}"
        } catch (e: IOException) {
            shotFailed(e.message ?: e.javaClass.simpleName)
        } catch (e: OutOfMemoryError) {
            shotFailed("not enough memory")
        } catch (e: RuntimeException) {
            if (e is ScriptError || e is StopSignal) throw e
            shotFailed(e.message ?: e.javaClass.simpleName)
        } finally {
            if (!handedOver) ScriptScreenshots.cancel()
        }
        return null
    }

    /** Tells the log, once per run, that a screenshot was not saved (the script goes on). */
    private fun shotFailed(why: String) {
        Log.w(TAG, "screenshot not saved: $why")
        if (warnedShot) return
        warnedShot = true
        logSink(
            "Note: a screenshot was not saved ($why). On Android 8 and 9, allow storage access for RPA " +
                "Console. Later failures are not reported."
        )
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

        /** Before a touch the lock caught is sent again: time for Android to finish moving it aside. */
        const val RESEND_PAUSE_MS = 40L
    }
}

/** What the script host needs to know about the floating icon, which sits on top of everything. */
interface FloatingIcon {
    /** True when the icon covers this screen pixel. Called on the script thread. */
    fun covers(x: Int, y: Int): Boolean

    /** Hides or restores the icon. Called on the main thread. */
    fun setAside(aside: Boolean)

    /** Runs [then] once Android routes touches past a window just hidden. Main thread. */
    fun afterSettle(then: () -> Unit)

    /** True while the touch lock is on, so a script's touch must take it aside. Any thread. */
    val touchLocked: Boolean

    /**
     * Gets the touch lock out of the way of a script's touch; returns true when it had to wait for
     * that (it was not already out of the way). Script thread; always paired with [lockTouchDone].
     */
    fun openLock(): Boolean

    /** The script's touch is over; the lock comes back shortly unless another one follows. */
    fun lockTouchDone()

    /** True when the touch lock caught a touch starting at ([x], [y]) since [since] (uptime ms). */
    fun lockCaught(x: Int, y: Int, since: Long): Boolean
}
