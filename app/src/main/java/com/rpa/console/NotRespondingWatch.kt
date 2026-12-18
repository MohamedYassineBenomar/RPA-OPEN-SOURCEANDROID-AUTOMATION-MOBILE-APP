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
 *  - the message is noticed, by reading the screen's picture: right before a script's touch when
 *    the screen has just gone dim all over (Android darkens everything behind the message), when
 *    the screen stands still, and now and then after a touch;
 *  - the script's touches are held while the message is up;
 *  - Wait is pressed, when that is switched on;
 *  - the log says which touch the app did not answer.
 *
 * Nothing here looks into or talks to the app under the script, and the touch service is not asked
 * for anything new: the message is found in the screen's picture, which the script reads anyway.
 * (Having Android report its own windows to the touch service would notice it too, but that
 * changes which window Android takes for the active one for other accessibility tools.)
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

    // How light the screen was at a few points before the script's last touch. Only on the script's thread.
    private val gridXs = IntArray(POINTS)
    private val gridYs = IntArray(POINTS)
    private var gridW = 0
    private var gridH = 0
    private var lightBefore = IntArray(POINTS)
    private var lightNow = IntArray(POINTS)
    private var haveLight = false
    private var lookAgain = false

    /** Counts the times the screen was read for a waiting touch. Guarded by [lock]. */
    private var answers = 0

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
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }

    /** Shortly after Wait was pressed: has the message gone? */
    private val afterPress = Runnable { if (isRunning()) look("after pressing Wait") }

    /** A script's touch is waiting to hear whether the message has come up. */
    private val beforeTouch = Runnable {
        if (!isRunning()) return@Runnable
        // The script waits for this: not at the leisurely pace of the rest.
        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
        try {
            look("the screen went dim before a touch")
        } finally {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            synchronized(lock) {
                answers++
                lock.notifyAll()
            }
        }
    }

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
     * The script's touches in the half minute before [seenAt], when the picture with the message
     * was taken, newest first: the message is about one of them (Android shows it 5 seconds or
     * more after the touch that got no answer). Touches sent while that picture was being read are
     * not among them.
     */
    private fun touchesBefore(seenAt: Long): String {
        val parts = ArrayList<String>()
        synchronized(touches) {
            var n = touchCount - 1
            while (n >= 0 && n > touchCount - 1 - RECENT && parts.size < TOLD) {
                val i = n % RECENT
                val age = seenAt - touches[i]
                if (age < 0) {
                    n--
                    continue
                }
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
        if (!isShowing() && wentDim()) {
            settle()
            lookNow()
        }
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

    /**
     * Has the screen gone dim all over since the script's last touch? Then the message may have come
     * up in between, and the screen is read before this touch goes out. A dim screen that was not
     * the message is read once more at the next touch: the message may still have been fading in.
     * Costs a few dozen pixel reads per touch. Script thread.
     */
    private fun wentDim(): Boolean {
        val w = capturer.width
        val h = capturer.height
        if (w <= 0 || h <= 0) return false
        if (w != gridW || h != gridH) {
            gridW = w
            gridH = h
            haveLight = false
            for (i in 0 until POINTS) {
                gridXs[i] = (w.toLong() * (2 * (i % COLUMNS) + 1) / (2 * COLUMNS)).toInt()
                gridYs[i] = (h.toLong() * (2 * (i / COLUMNS) + 1) / (2 * (POINTS / COLUMNS))).toInt()
            }
        }
        if (!capturer.lightAt(gridXs, gridYs, POINTS, lightNow)) return false
        val dim = haveLight && StuckMessage.dimmed(lightBefore, lightNow, POINTS)
        val again = lookAgain
        lookAgain = dim
        val t = lightBefore
        lightBefore = lightNow
        lightNow = t
        haveLight = true
        return dim || again
    }

    /**
     * The screen has just gone dim and may still be getting darker (the message fades in): waits
     * until it no longer does, so that what is read next is the finished picture. Script thread.
     */
    @Throws(InterruptedException::class)
    private fun settle() {
        val until = SystemClock.uptimeMillis() + SETTLE_MAX_MS
        while (SystemClock.uptimeMillis() < until) {
            Thread.sleep(SETTLE_STEP_MS)
            if (!capturer.lightAt(gridXs, gridYs, POINTS, lightNow)) return
            var was = 0
            var now = 0
            for (i in 0 until POINTS) {
                was += lightBefore[i]
                now += lightNow[i]
            }
            val t = lightBefore
            lightBefore = lightNow
            lightNow = t
            // Still clearly darker than a moment ago?
            if (now * 100 >= was * 98) return
        }
    }

    /** Has the screen read now, and waits a moment for the answer. Script thread. */
    @Throws(InterruptedException::class)
    private fun lookNow() {
        synchronized(lock) {
            if (!running) return
            val before = answers
            handler.post(beforeTouch)
            val until = SystemClock.uptimeMillis() + LOOK_WAIT_MS
            while (running && answers == before) {
                val left = until - SystemClock.uptimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
            // Not read in time (the phone is busy): a reading that has not begun is not needed later.
            if (answers == before) handler.removeCallbacks(beforeTouch)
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
        }
        // A reading that did not come back may still be at work on the picture: then it is left alone.
        if (read == null) return
        shot.recycle()
        val blocks = ArrayList<StuckMessage.Text>(read.size)
        val lines = ArrayList<StuckMessage.Text>()
        for (b in read) {
            blocks.add(StuckMessage.Text(b.text, b.x, b.y, b.w, b.h))
            for (l in b.lines) {
                lines.add(StuckMessage.Text(l.text, l.x, l.y, l.w, l.h, l.words.map { StuckMessage.Text(it.text, it.x, it.y, it.w, it.h) }))
            }
        }
        val found = StuckMessage.find(blocks, lines, phrases, waits, screenH)
        // For finding out why a message was not recognised (off unless asked for with
        // "adb shell setprop log.tag.RpaWatch DEBUG"): what was read from the screen.
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, (if (found == null) "no message in: " else "message in: ") + lines.joinToString(" / ") { it.text }.take(1500))
        }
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
        handler.postDelayed(afterPress, AFTER_PRESS_MS)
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
        const val NET_EVERY_MS = 10_000L

        /** ...for this long after a touch: the message comes within half a minute of the touch it is about. */
        const val NET_AFTER_TOUCH_MS = 45_000L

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

        /** How light the screen is, is looked at in this many points ([COLUMNS] to a row) before a touch. */
        const val POINTS = 96
        const val COLUMNS = 6

        /** A script touch waits at most this long to hear whether a screen that went dim shows the message. */
        const val LOOK_WAIT_MS = 5000L

        /** A screen that is going dim is looked at again this often, for at most this long, until it has settled. */
        const val SETTLE_STEP_MS = 100L
        const val SETTLE_MAX_MS = 600L

        /** The log names the script's touches of this long before the message: at most [TOLD] of the last [RECENT]. */
        const val RECENT_MS = 30_000L
        const val RECENT = 12
        const val TOLD = 4

        const val ENGLISH_PHRASE = "isntresponding"
        const val ENGLISH_WAIT = "wait"
    }
}
