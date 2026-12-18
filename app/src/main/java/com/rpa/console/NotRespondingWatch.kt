package com.rpa.console

import android.content.Context
import android.content.res.Resources
import android.graphics.Path
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.Locale

/**
 * Looks after Android's "isn't responding" message while a script runs.
 *
 * Android shows that message when the app on screen has not answered a touch for five seconds. It
 * offers Wait and a button that closes the app. A script that runs unattended cannot answer it, and
 * a script tap that lands on the closing button ends the app. So for as long as a script runs:
 *  - the message is noticed: Android reports its own windows to the touch service, and the screen
 *    is also read now and then in case that report does not come;
 *  - the script's touches are held while the message is up;
 *  - Wait is pressed, when that is switched on;
 *  - the log says which touch the app did not answer.
 *
 * Nothing here looks into or talks to the app under the script. The message is found by reading
 * the screen's picture, which the script reads anyway.
 */
class NotRespondingWatch(
    context: Context,
    private val capturer: ScreenCapturer,
    private val ocr: OcrEngine,
    /** Press Wait on the message; otherwise it is left for the user to answer. */
    private val pressWait: Boolean,
    /** Adds a line to the console's log. Called on this watch's thread. */
    private val log: (String) -> Unit,
) {
    private val app = context.applicationContext
    private val thread = HandlerThread("rpa-watch", Process.THREAD_PRIORITY_BACKGROUND)
    private lateinit var handler: Handler
    private val lock = Object()

    private val phrases: List<String>
    private val waits: List<String>

    // Guarded by [lock].
    private var running = false
    private var showing = false

    // Only on this watch's thread.
    private var shownAt = 0L
    private var lastStamp = 0L
    private var stillTicks = 0
    private var lookedStamp = -1L
    private var lastLookAt = 0L
    private var lastPressAt = 0L
    private var presses = 0
    private var gaveUp = false
    private var toldNoButton = false

    // The script's latest touches, in a ring: written by the script thread, read here. Guarded by [touches].
    private val touches = LongArray(RECENT)
    private val touchXs = IntArray(RECENT)
    private val touchYs = IntArray(RECENT)
    private val touchSwipes = BooleanArray(RECENT)
    private var touchCount = 0

    /** When the script last touched the screen (uptime), or 0. */
    @Volatile private var touchAt = 0L

    init {
        val titles = systemTexts("anr_application_process", "anr_activity_application", "anr_activity_process", "anr_process")
        phrases = (titles.map { StuckMessage.phrase(it) } + ENGLISH_PHRASE).filter { it.isNotEmpty() }.distinct()
        waits = (systemTexts("aerr_wait", "wait").map { StuckMessage.letters(it) } + ENGLISH_WAIT).filter { it.isNotEmpty() }.distinct()
    }

    /** The texts Android itself uses for the message, in the phone's language. */
    private fun systemTexts(vararg names: String): List<String> {
        val res = Resources.getSystem()
        val found = ArrayList<String>()
        for (name in names) {
            try {
                val id = res.getIdentifier(name, "string", "android")
                if (id != 0) found.add(res.getString(id))
            } catch (e: RuntimeException) {
                // not on this phone
            }
        }
        return found
    }

    /** A script starts. Main thread. */
    fun start() {
        synchronized(lock) {
            if (running) return
            running = true
        }
        thread.start()
        handler = Handler(thread.looper)
        TouchService.onSystemWindow = hint
        handler.postDelayed(tick, TICK_MS)
    }

    /** The script has ended: touches waiting for the message are let go. Main thread. */
    fun stop() {
        synchronized(lock) {
            if (!running) return
            running = false
            showing = false
            lock.notifyAll()
        }
        if (TouchService.onSystemWindow === hint) TouchService.onSystemWindow = null
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }

    /** One of Android's own windows has opened: it may be the message. Any thread. */
    private val hint = Runnable {
        if (isRunning()) {
            // The message's window is reported while it is still fading in.
            handler.removeCallbacks(hinted)
            for (after in HINT_LOOKS_MS) handler.postDelayed(hinted, after)
        }
    }

    private val hinted = Runnable { if (isRunning()) look("a system window") }

    private fun isRunning(): Boolean = synchronized(lock) { running }

    private fun isShowing(): Boolean = synchronized(lock) { showing }

    /** The script has just sent a touch. Script thread. */
    fun touched(x: Int, y: Int, swipe: Boolean) {
        val now = SystemClock.uptimeMillis()
        synchronized(touches) {
            val i = touchCount % RECENT
            touches[i] = now
            touchXs[i] = x
            touchYs[i] = y
            touchSwipes[i] = swipe
            touchCount++
        }
        touchAt = now
    }

    /**
     * The script's touches in the half minute before [now], newest first: the message is about one
     * of them (Android shows it 5 seconds or more after the touch that got no answer).
     */
    private fun touchesBefore(now: Long): String {
        val parts = ArrayList<String>()
        synchronized(touches) {
            var n = touchCount - 1
            while (n >= 0 && n > touchCount - 1 - RECENT && parts.size < TOLD) {
                val i = n % RECENT
                val age = now - touches[i]
                if (age > RECENT_MS) break
                parts.add(
                    app.getString(
                        R.string.stuck_touch,
                        app.getString(if (touchSwipes[i]) R.string.stuck_swipe else R.string.stuck_tap),
                        touchXs[i], touchYs[i], String.format(Locale.US, "%.1f", age / 1000.0),
                    )
                )
                n--
            }
        }
        return if (parts.isEmpty()) app.getString(R.string.stuck_no_touch) else app.getString(R.string.stuck_touches, parts.joinToString(", "))
    }

    /**
     * Before a script's touch: waits while the message is up, so that the touch cannot land on its
     * buttons. Script thread.
     */
    @Throws(InterruptedException::class)
    fun awaitClear() {
        synchronized(lock) {
            if (!showing || !running) return
            Log.i(TAG, "a script touch waits for the message to go")
            val until = SystemClock.uptimeMillis() + HOLD_MAX_MS
            while (showing && running) {
                val left = until - SystemClock.uptimeMillis()
                if (left <= 0) break
                lock.wait(Math.min(left, 250L))
            }
        }
    }

    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (!isRunning()) return
            try {
                step()
            } catch (e: RuntimeException) {
                Log.w(TAG, "watch step failed", e)
            }
            if (isRunning()) handler.postDelayed(this, TICK_MS)
        }
    }

    /** Once a second: decides whether the screen is worth reading now. */
    private fun step() {
        val now = SystemClock.uptimeMillis()
        if (isShowing()) {
            // Closely at first (Wait is about to be pressed), then now and then until it is answered.
            if (now - lastLookAt >= (if (now - shownAt < SHOWN_CLOSELY_MS) TICK_MS - 100 else SHOWN_EVERY_MS)) look("the message is up")
            return
        }
        val stamp = capturer.frameStamp()
        if (stamp != 0L && stamp == lastStamp) stillTicks++ else stillTicks = 0
        lastStamp = stamp
        // The message stops the screen from changing (the app under it has stopped): a screen that
        // stands still is read once. And now and then after a touch, in case the app still draws.
        val still = stillTicks >= STILL_TICKS && stamp != lookedStamp
        val net = now - lastLookAt >= NET_EVERY_MS && touchAt != 0L && now - touchAt < NET_AFTER_TOUCH_MS
        if (still) look("the screen stands still") else if (net) look("a while after a touch")
    }

    /** Reads the screen and deals with the message if it is there. [why] is for the phone's log. */
    private fun look(why: String) {
        val now = SystemClock.uptimeMillis()
        Log.i(TAG, "reading the screen: $why")
        lastLookAt = now
        lookedStamp = capturer.frameStamp()
        val shot = capturer.snapshot() ?: return
        val screenH = shot.height
        val read = try {
            ocr.recognize(shot, 0, 0, READ_SIDE.toDouble() / Math.max(shot.width, shot.height))
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not read the screen", e)
            null
        } finally {
            shot.recycle()
        }
        if (read == null) return
        val blocks = ArrayList<StuckMessage.Text>(read.size)
        val lines = ArrayList<StuckMessage.Text>()
        for (b in read) {
            blocks.add(StuckMessage.Text(b.text, b.x, b.y, b.w, b.h))
            for (l in b.lines) {
                lines.add(StuckMessage.Text(l.text, l.x, l.y, l.w, l.h, l.words.map { StuckMessage.Text(it.text, it.x, it.y, it.w, it.h) }))
            }
        }
        val found = StuckMessage.find(blocks, lines, phrases, waits, screenH)
        if (found == null) {
            if (isShowing()) gone()
            return
        }
        if (!isShowing()) appeared(now)
        if (!isShowing() || !pressWait || gaveUp) return
        // Android ignores the buttons for the message's first second.
        if (now - shownAt < BUTTONS_READY_MS || now - lastPressAt < PRESS_GAP_MS) return
        if (presses >= MAX_PRESSES) {
            gaveUp = true
            log(app.getString(R.string.stuck_gave_up, presses))
            return
        }
        press(found)
    }

    private fun appeared(now: Long) {
        synchronized(lock) {
            if (!running) return
            showing = true
        }
        shownAt = now
        toldNoButton = false
        Log.i(TAG, "the not-responding message is on screen")
        log(app.getString(R.string.stuck_seen, touchesBefore(now)))
        if (!pressWait) log(app.getString(R.string.stuck_left_to_user))
    }

    private fun press(found: StuckMessage.Found) {
        val service = TouchService.instance
        if (service == null) {
            if (!toldNoButton) {
                toldNoButton = true
                log(app.getString(R.string.stuck_no_touch_control))
            }
            return
        }
        val path = Path()
        path.moveTo(found.x.toFloat(), found.y.toFloat())
        path.lineTo(found.x.toFloat(), found.y.toFloat())
        val sent = try {
            service.perform(path, PRESS_MS)
        } catch (e: InterruptedException) {
            return
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not press Wait", e)
            false
        }
        lastPressAt = SystemClock.uptimeMillis()
        if (!sent) return
        presses++
        Log.i(TAG, "pressed Wait at ${found.x},${found.y}")
        log(app.getString(R.string.stuck_pressed, presses))
        // See soon whether the message has gone.
        handler.postDelayed(hinted, AFTER_PRESS_MS)
    }

    private fun gone() {
        synchronized(lock) {
            showing = false
            lock.notifyAll()
        }
        Log.i(TAG, "the not-responding message has gone")
        log(app.getString(R.string.stuck_gone))
    }

    private companion object {
        const val TAG = "RpaWatch"

        const val TICK_MS = 1000L

        /** A screen that has not changed for this many ticks is read (once). */
        const val STILL_TICKS = 3

        /** While the script touches the screen, it is read at least this often... */
        const val NET_EVERY_MS = 15_000L

        /** ...for this long after a touch: the message comes within half a minute of the touch it is about. */
        const val NET_AFTER_TOUCH_MS = 45_000L

        /** After Android reports one of its windows: when to read the screen. */
        val HINT_LOOKS_MS = longArrayOf(400L, 1300L, 2600L)

        /** The screen is read at this size (its longer side): enough for the message's letters. */
        const val READ_SIDE = 1600

        /** While the message is up, the screen is read every second for this long, then every [SHOWN_EVERY_MS]. */
        const val SHOWN_CLOSELY_MS = 8000L
        const val SHOWN_EVERY_MS = 3000L

        const val BUTTONS_READY_MS = 1200L
        const val PRESS_GAP_MS = 2500L
        const val PRESS_MS = 60L
        const val AFTER_PRESS_MS = 900L

        /** Wait is pressed this many times in one run; an app that still does not answer is left to the user. */
        const val MAX_PRESSES = 10

        /** A script touch waits at most this long for the message to go. */
        const val HOLD_MAX_MS = 180_000L

        /** The log names the script's touches of this long before the message: at most [TOLD] of the last [RECENT]. */
        const val RECENT_MS = 30_000L
        const val RECENT = 8
        const val TOLD = 4

        const val ENGLISH_PHRASE = "isntresponding"
        const val ENGLISH_WAIT = "wait"
    }
}
