package com.rpa.console

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Looks after Android's "isn't responding" message while a script runs, and closes other windows the
 * phone puts over the app ("Less than 10% of battery remaining", see [PhonePopup]).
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
 * Other windows of the phone are noticed by their looks, which costs next to nothing: once a second
 * and right before each of the script's touches. The script's touches are held, the button that only
 * closes the window is pressed (never the one that does something), and the script goes on. What the
 * window said is read afterwards, for the log: reading takes long while a game keeps the phone busy.
 * For the same reason this has a thread of its own, which never waits for a reading.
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
    private val sender: TouchSender,
    /** Press Wait on the message; otherwise it is left for the user to answer. */
    private val pressWait: Boolean,
    /** Close other windows the phone puts over the app; otherwise they are left alone. */
    private val closePopups: Boolean,
    /** Adds a line to the console's log. Called on this watch's thread. */
    private val log: (String) -> Unit,
) {
    private val app = context.applicationContext
    private val thread = HandlerThread("rpa-watch", Process.THREAD_PRIORITY_BACKGROUND)
    private lateinit var handler: Handler

    /** Closes the phone's own sheets. Used only when [closePopups] is set. */
    private val sheetThread = HandlerThread("rpa-sheet")
    private lateinit var sheetHandler: Handler
    private val lock = Object()

    private val phrases: List<String>
    private val waits: List<String>

    // Guarded by [lock].
    private var running = false
    private var showing = false

    /** Touches are held because of another window of the phone, which is read before it is closed. */
    private var popup = false

    /** Touches are held because of the phone's own sheet, which is closed by its looks. */
    private var sheetUp = false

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
    private var unread = 0

    /** A window being closed: where its button is, and what was done about it. */
    private class Closing {
        var x = -1
        var y = -1
        var presses = 0
        var pressAt = 0L
        var back = false

        /** The window as it was when its button was first pressed, to be read once it is closed. */
        var shot: Bitmap? = null
        var shotAt = 0L
    }

    // Only on this watch's thread.
    private var popupTold = false
    private var byWords = Closing()

    /** Only on the sheets' thread. */
    private var byLooks = Closing()

    private val popupsClosed = AtomicInteger()

    /** Whether the phone's sheet is closed before its words are read (not once Wait is not to be pressed). */
    @Volatile private var closeAtOnce = pressWait

    /** The window on screen could not be closed (or too many came): it is left to the user. */
    @Volatile private var popupLeft = false
    @Volatile private var popupLeftIsSheet = false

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
        if (closePopups) {
            sheetThread.start()
            sheetHandler = Handler(sheetThread.looper)
            sheetHandler.postDelayed(sheetTick, TICK_MS)
        }
    }

    /** The script has ended: touches waiting for the message are let go. Main thread. */
    fun stop() {
        synchronized(lock) {
            if (!running) return
            running = false
            showing = false
            popup = false
            sheetUp = false
            lock.notifyAll()
        }
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
        if (closePopups) {
            sheetHandler.removeCallbacksAndMessages(null)
            sheetThread.quitSafely()
        }
    }

    /** Shortly after Wait was pressed: has the message gone? */
    private val afterPress = Runnable { if (isRunning()) look("after pressing Wait") }

    /** Another window of the phone is up, or was a moment ago: what now? */
    private val popupLook = Runnable {
        if (!isRunning() || !isPopup()) return@Runnable
        // The script waits for this: not at the leisurely pace of the rest (see popupForget).
        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
        look("a window of the phone is over the app")
    }

    /** Once a second: has the phone put its sheet over the app? */
    private val sheetTick: Runnable = object : Runnable {
        override fun run() {
            if (!isRunning()) return
            try {
                if (sheetNow() == null) {
                    if (popupLeftIsSheet) popupLeft = false
                } else if (!popupLeft) {
                    hold()
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "sheet check failed", e)
            }
            sheetHandler.postDelayed(this, TICK_MS)
        }
    }

    /** The phone's sheet is up, or was a moment ago: what now? */
    private val sheetLook = Runnable {
        if (!isRunning()) return@Runnable
        try {
            closeSheet()
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not close the window", e)
            letGo()
        }
    }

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

    private fun isPopup(): Boolean = synchronized(lock) { popup }

    private fun isSheetUp(): Boolean = synchronized(lock) { sheetUp }

    /** The phone's own sheet, if one is on screen right now. Any thread. */
    private fun sheetNow(): PhonePopup.Sheet? =
        capturer.withPixels { pixels, w, h -> PhonePopup.findSheet(pixels, w, h) }?.takeIf { it.harmless }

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
     * Before a script's touch: waits while the message, or another window of the phone, is up, so that
     * the touch cannot land on its buttons. Script thread.
     */
    @Throws(InterruptedException::class)
    fun awaitClear() {
        val until = SystemClock.uptimeMillis() + HOLD_MAX_MS
        if (!isShowing() && !isPopup() && !isSheetUp() && !holdForSheet() && wentDim()) {
            settle()
            // Now that it has faded in, the phone's sheet is known by its looks: nothing to read.
            if (!holdForSheet()) lookNow()
        }
        do {
            synchronized(lock) {
                if ((showing || popup || sheetUp) && running) Log.i(TAG, "a script touch waits for the message to go")
                while ((showing || popup || sheetUp) && running) {
                    val left = until - SystemClock.uptimeMillis()
                    if (left <= 0) return
                    lock.wait(Math.min(left, 250L))
                }
                if (!running) return
            }
            // Let go by a look at a picture from just before the window came up? Then it goes on.
        } while (holdForSheet())
    }

    /** Holds touches from now on if the phone's own sheet is on screen; false when it is not. Any thread. */
    private fun holdForSheet(): Boolean = closePopups && !popupLeft && sheetNow() != null && hold()

    /** The phone's own sheet is on screen: holds touches and has it closed. False when the script has ended. */
    private fun hold(): Boolean {
        synchronized(lock) {
            if (!running) return false
            // "Isn't responding" was read on it: touches are held already, and it has its own rules.
            if (showing) return true
            if (closeAtOnce) {
                // Already being closed?
                if (!sheetUp) {
                    sheetUp = true
                    sheetHandler.post(sheetLook)
                }
            } else if (!popup) {
                popup = true
                handler.post(popupLook)
            }
        }
        return true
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
        if (isPopup()) {
            look("a window of the phone is over the app")
            return
        }
        if (isSheetUp()) return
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
        val sheet = if (closePopups) PhonePopup.findSheet({ x, y -> shot.getPixel(x, y) }, shot.width, shot.height) else null
        if (sheet != null && sheet.harmless && closeAtOnce && !popupTold && !popupLeft && !isShowing()) {
            // Closed first; its words are read afterwards.
            shot.recycle()
            hold()
            return
        }
        val read = readWords(shot)
        if (read == null) {
            // Without its words nothing can be done about a window that has to be read first.
            if (++unread >= MAX_UNREAD && isPopup()) leavePopup(sheet != null, app.getString(R.string.popup_gave_up))
            return
        }
        unread = 0
        val blocks = read.first
        val lines = read.second
        val found = StuckMessage.find(blocks, lines, phrases, waits, screenH)
        // For finding out why a message was not recognised (off unless asked for with
        // "adb shell setprop log.tag.RpaWatch DEBUG"): what was read from the screen.
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, (if (found == null) "no message in: " else "message in: ") + lines.joinToString(" / ") { it.text }.take(1500))
        }
        if (found == null) {
            if (isShowing()) gone()
            if (closePopups) dealWithPopup(sheet, lines, screenH)
            return
        }
        // This message has its own rules, below.
        popupForget()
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

    /**
     * The text in [shot], as blocks and as lines, or null when it could not be read. [shot] is not to be
     * used afterwards.
     */
    private fun readWords(shot: Bitmap): Pair<List<StuckMessage.Text>, List<StuckMessage.Text>>? {
        val read = try {
            ocr.recognize(shot, 0, 0, READ_SIDE.toDouble() / Math.max(shot.width, shot.height))
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not read the screen", e)
            null
        }
        // A reading that did not come back may still be at work on the picture: then it is left alone.
        if (read == null) return null
        shot.recycle()
        val blocks = ArrayList<StuckMessage.Text>(read.size)
        val lines = ArrayList<StuckMessage.Text>()
        for (b in read) {
            blocks.add(StuckMessage.Text(b.text, b.x, b.y, b.w, b.h))
            for (l in b.lines) {
                lines.add(StuckMessage.Text(l.text, l.x, l.y, l.w, l.h, l.words.map { StuckMessage.Text(it.text, it.x, it.y, it.w, it.h) }))
            }
        }
        return Pair(blocks, lines)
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
        val sent = tap(service, found.x, found.y)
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

    private fun tap(service: TouchService, x: Int, y: Int): Boolean {
        val path = Path()
        path.moveTo(x.toFloat(), y.toFloat())
        path.lineTo(x.toFloat(), y.toFloat())
        return try {
            sender.send(service, path, PRESS_MS, x, y)
        } catch (e: InterruptedException) {
            false
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not press the button", e)
            false
        }
    }

    // ----- other windows of the phone ---------------------------------------------------------------

    /**
     * Closes the phone's own sheet by its looks alone: the grey button changes nothing whatever the
     * sheet says. (On "isn't responding" it is Wait, which is to be pressed as well.) Runs again and
     * again until the sheet has gone. Sheets' thread.
     */
    private fun closeSheet() {
        val c = byLooks
        val sheet = sheetNow()
        if (sheet == null) {
            // It has gone (or was gone before anything was done about it).
            if (c.presses > 0) Log.i(TAG, "the window of the phone has gone")
            letGo()
            if (c.presses > 0) handler.post { tellSheet(c, null) }
            return
        }
        val x = sheet.button.x
        val y = sheet.button.y
        // It may still be sliding in: the button is pressed once it stands still.
        if (!near(c.x, c.y, x, y)) {
            c.x = x
            c.y = y
            sheetHandler.postDelayed(sheetLook, POPUP_STILL_MS)
            return
        }
        if (c.pressAt == 0L || SystemClock.uptimeMillis() - c.pressAt >= POPUP_PRESS_GAP_MS) {
            if (c.shot == null) {
                c.shot = capturer.snapshot()
                c.shotAt = SystemClock.uptimeMillis()
            }
            val problem = pressOn(c)
            if (problem != null) {
                popupLeftIsSheet = true
                popupLeft = true
                letGo()
                handler.post { tellSheet(c, problem) }
                return
            }
        }
        sheetHandler.postDelayed(sheetLook, POPUP_LOOK_MS)
    }

    /** Nothing more is done about the sheet: the script's touches go on. Sheets' thread. */
    private fun letGo() {
        byLooks = Closing()
        synchronized(lock) {
            sheetUp = false
            lock.notifyAll()
        }
    }

    /**
     * Tells the log about a sheet that was closed, or left to the user because of [problem]. The
     * script goes on meanwhile. This watch's thread.
     */
    private fun tellSheet(c: Closing, problem: String?) {
        if (!isRunning()) return
        val shot = c.shot
        val screenH = shot?.height ?: 0
        val sheet = shot?.let { s -> PhonePopup.findSheet({ px, py -> s.getPixel(px, py) }, s.width, s.height) }
        val read = shot?.let { readWords(it) }
        if (read != null && StuckMessage.find(read.first, read.second, phrases, waits, screenH) != null) {
            // It was "isn't responding", and the grey button was Wait.
            log(app.getString(R.string.stuck_seen, touchesBefore(c.shotAt)))
            if (c.presses > 0) {
                presses++
                log(app.getString(R.string.stuck_pressed, presses))
            }
            // From now on that message is left to the user: the words have to be read first.
            if (presses >= MAX_PRESSES) closeAtOnce = false
            log(problem ?: app.getString(R.string.stuck_gone))
            return
        }
        if (problem == null) popupsClosed.incrementAndGet()
        val said = if (read != null && sheet != null) PhonePopup.describe(read.second, sheet.button, screenH) else Pair("", "")
        Log.i(TAG, "it said \"${said.first}\"; pressed \"${said.second}\" at ${c.x},${c.y}, ${c.presses} times")
        log(if (said.first.isEmpty()) app.getString(R.string.popup_seen_unread) else app.getString(R.string.popup_seen, said.first))
        if (c.presses > 0) {
            log(if (said.second.isEmpty()) app.getString(R.string.popup_pressed_unread) else app.getString(R.string.popup_pressed, said.second))
        }
        log(problem ?: app.getString(R.string.popup_gone))
    }

    /**
     * Presses the window's button, or Back when the button does not take it. Returns null, or why
     * nothing more is done about the window. (A press that did nothing is seen by looking.)
     */
    private fun pressOn(c: Closing): String? {
        val service = TouchService.instance ?: return app.getString(R.string.popup_no_touch_control)
        if (popupsClosed.get() >= MAX_POPUPS) return app.getString(R.string.popup_too_many, MAX_POPUPS)
        if (c.presses < MAX_POPUP_PRESSES) {
            c.presses++
            Log.i(TAG, "pressing the window's button at ${c.x},${c.y}")
            tap(service, c.x, c.y)
        } else if (!c.back) {
            // The button does not take the press: Back closes such a window too.
            c.back = true
            Log.i(TAG, "pressing Back on the window")
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        } else {
            return app.getString(R.string.popup_gave_up)
        }
        c.pressAt = SystemClock.uptimeMillis()
        return null
    }

    /**
     * Closes a window of the phone whose words have to be read first, if one is on screen: [sheet] is
     * the phone's own sheet in the picture just read, [lines] the picture's text.
     */
    private fun dealWithPopup(sheet: PhonePopup.Sheet?, lines: List<StuckMessage.Text>, screenH: Int) {
        val x: Int
        val y: Int
        val title: String
        val label: String
        val words = if (sheet == null) PhonePopup.findByWords(lines, screenH) else null
        if (sheet != null) {
            val said = PhonePopup.describe(lines, sheet.button, screenH)
            title = said.first
            label = said.second
            x = sheet.button.x
            y = sheet.button.y
        } else if (words != null) {
            title = words.title
            label = words.label
            x = words.x
            y = words.y
        } else {
            popupLeft = false
            popupGone()
            return
        }
        // A blue button on its own may do something: only when its label says that it does not.
        if (sheet != null && !sheet.harmless && !PhonePopup.isHarmless(label)) {
            popupGone()
            return
        }
        if (popupLeft) {
            // Left to the user: no touch may go on waiting for it.
            popupForget()
            return
        }
        synchronized(lock) {
            if (!running) return
            popup = true
        }
        if (!popupTold) {
            popupTold = true
            Log.i(TAG, "a window of the phone is over the app: \"$title\", button \"$label\" at $x,$y")
            log(if (title.isEmpty()) app.getString(R.string.popup_seen_unread) else app.getString(R.string.popup_seen, title))
        }
        val now = SystemClock.uptimeMillis()
        val c = byWords
        if (c.pressAt != 0L && now - c.pressAt < POPUP_PRESS_GAP_MS) {
            lookSoon()
            return
        }
        // It may still be sliding in: the button is pressed once it stands still.
        val sameNow = if (sheet != null && sheet.harmless) {
            sheetNow()?.button?.let { near(it.x, it.y, x, y) } ?: false
        } else {
            near(c.x, c.y, x, y)
        }
        c.x = x
        c.y = y
        if (!sameNow) {
            lookSoon()
            return
        }
        val first = c.presses == 0
        val problem = pressOn(c)
        if (problem != null) {
            leavePopup(sheet != null, problem)
            return
        }
        if (first) log(if (label.isEmpty()) app.getString(R.string.popup_pressed_unread) else app.getString(R.string.popup_pressed, label))
        lookSoon()
    }

    private fun near(x: Int, y: Int, toX: Int, toY: Int) = Math.abs(x - toX) <= NEAR && Math.abs(y - toY) <= NEAR

    private fun lookSoon() {
        handler.removeCallbacks(popupLook)
        handler.postDelayed(popupLook, POPUP_LOOK_MS)
    }

    /** The window has gone: the script's touches go on. */
    private fun popupGone() {
        if (popupTold) {
            if (byWords.presses > 0) popupsClosed.incrementAndGet()
            Log.i(TAG, "the window of the phone has gone")
            log(app.getString(R.string.popup_gone))
        }
        popupForget()
    }

    /** The window stays: it is the user's to answer, and the script goes on as it can. */
    private fun leavePopup(isSheet: Boolean, why: String) {
        log(why)
        popupLeftIsSheet = isSheet
        popupLeft = true
        popupForget()
    }

    private fun popupForget() {
        popupTold = false
        byWords = Closing()
        handler.removeCallbacks(popupLook)
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        synchronized(lock) {
            if (!popup) return
            popup = false
            lock.notifyAll()
        }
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

        /** How soon a window of the phone is looked at again after a press, or while it moves. */
        const val POPUP_LOOK_MS = 250L

        /** The phone's sheet stands still when it is at the same place after this long. */
        const val POPUP_STILL_MS = 150L

        /** Its button is pressed again only this long after the last press: it takes a moment to go. */
        const val POPUP_PRESS_GAP_MS = 1200L
        const val MAX_POPUP_PRESSES = 3

        /** So many are closed in one run; after that they are left to the user. */
        const val MAX_POPUPS = 40

        /** Two places closer than this (in pixels) are the same button. */
        const val NEAR = 8

        /** The screen's text could not be read this many times in a row. */
        const val MAX_UNREAD = 3

        const val ENGLISH_PHRASE = "isntresponding"
        const val ENGLISH_WAIT = "wait"
    }
}
