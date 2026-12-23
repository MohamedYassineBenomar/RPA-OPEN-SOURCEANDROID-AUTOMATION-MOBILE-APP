package com.rpa.console

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.Layout
import android.text.Spanned
import android.text.TextPaint
import android.text.TextWatcher
import android.text.style.CharacterStyle
import android.text.style.UpdateAppearance
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The two floating windows: the draggable `>_` icon, and the console it opens and closes
 * (script editor, log, projects picker, Run/Stop/Save). Everything here runs on the main thread
 * except [appendLog].
 */
class FloatingUi(private val service: ConsoleService) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val themed = ContextThemeWrapper(service, R.style.ConsoleTheme)
    private val prefs = service.getSharedPreferences("console", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val density = service.resources.displayMetrics.density

    private lateinit var bubble: TextView
    private lateinit var bubbleLp: WindowManager.LayoutParams
    @Volatile private var bubbleAdded = false
    @Volatile private var bubbleX = 0
    @Volatile private var bubbleY = 0
    @Volatile private var bubbleAside = false

    // While the console is open the icon parks just below it, so it never covers the text.
    private var docked = false
    private var homeX = 0
    private var homeY = 0
    private val bubbleSize = dp(52)

    private var root: ConsoleRootLayout? = null
    private var consoleLp: WindowManager.LayoutParams? = null
    private var consoleShown = false
    private lateinit var editor: EditText
    private lateinit var logScroll: ScrollView
    private lateinit var logText: TextView
    private lateinit var status: TextView
    private lateinit var btnRun: TextView
    private lateinit var btnStop: TextView
    private lateinit var btnLock: View
    private lateinit var btnClear: TextView
    private lateinit var btnTab: TextView
    private lateinit var btnLibrary: TextView
    private lateinit var scriptTitle: TextView
    private lateinit var libraryScroll: ScrollView
    private lateinit var libraryList: LinearLayout

    // The search bar over the script: what was found, which match is shown, and how they are marked.
    private lateinit var findBar: View
    private lateinit var findInput: EditText
    private lateinit var findCount: TextView
    private var findShown = false
    private var found = IntArray(0)
    private var foundQuery = ""
    private var current = -1
    private var currentMark: FindMark? = null
    private val marks = ArrayList<FindMark>()
    /** The script changed since [found] was worked out, so its offsets may be out of date. */
    private var foundStale = false
    private var lastFindEnter = 0L

    private enum class Tab { SCRIPT, LOG, LIBRARY }

    private var running = false
    private var failed = false
    private var tab = Tab.SCRIPT
    private val showingLog: Boolean get() = tab == Tab.LOG

    // The library version in the editor (null: a script not saved in any project), and its code as saved.
    private var loaded: Library.Loaded? = null
    private var loadedCode: String? = null
    private var loadedLabel: String? = null
    private var edited = false

    // Where the projects picker is: all projects, one project's scripts, or one script's versions.
    private var pickProject: String? = null
    private var pickScript: String? = null

    /** A text file picked with "Import a .txt file", waiting for the user to choose its project. */
    private var importing: Library.Picked? = null

    /** The projects list's order: newest first, or oldest first (the small button at its top). */
    private var newestFirst = AppSettings.newestFirst(service)
    private var discardArmed: String? = null
    private var hiddenForPicker = false
    private var discardArmedAt = 0L
    private var startedAt = 0L
    private var idleStatus: CharSequence = service.getString(R.string.status_ready)
    private val touchListener = Runnable { onTouchChanged() }
    /** Whether the log was told Touch control stopped, so it is also told when it is back. */
    private var touchLossLogged = false
    private var idleStatusIsError = false
    private var cleared: String? = null
    private var exitArmedAt = 0L
    private var foldedForRun = false
    private var foldedAt = 0L

    private val log = StringBuilder()
    private val pendingLog = StringBuilder()
    private var flushPosted = false
    private var logDirty = true

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    @Suppress("DEPRECATION")
    private fun screenSize(): Point {
        val p = Point()
        service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
        return p
    }

    // ----- floating icon --------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (bubbleAdded) return
        bubble = TextView(themed).apply {
            text = ">_"
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            contentDescription = service.getString(R.string.app_name)
        }
        val size = screenSize()
        // Positioned in absolute screen pixels (like script coordinates), so the service always
        // knows exactly which pixels the icon covers.
        bubbleLp = WindowManager.LayoutParams(
            bubbleSize, bubbleSize, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = prefs.getInt(KEY_BUBBLE_X, size.x - bubbleSize - dp(10))
            y = prefs.getInt(KEY_BUBBLE_Y, (size.y * 0.13f).toInt())
            if (Build.VERSION.SDK_INT >= 30) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        clampBubble(size)
        bubble.setOnTouchListener(BubbleTouch())
        wm.addView(bubble, bubbleLp)
        bubbleAdded = true
        AutoTouch.turnOn(service)
        touchLossLogged = noTouch() // the service logs a note about it at start
        TouchService.addListener(touchListener)
        styleBubble()
    }

    /** Touch control started or stopped working: the icon turns orange, or back, at once. */
    private fun onTouchChanged() {
        // Switched off (e.g. by the phone): back on by itself where the app may do that.
        val coming = !TouchService.isWorking && AutoTouch.turnOn(service)
        if (noTouch()) {
            if (!touchLossLogged) {
                touchLossLogged = true
                appendLog(service.getString(if (coming) R.string.auto_touch_log else R.string.touch_lost_log))
            }
        } else if (TouchService.isWorking && touchLossLogged) {
            touchLossLogged = false
            appendLog(service.getString(R.string.touch_back_log))
        }
        styleBubble()
        refreshStatus()
        if (runWhenTouchBack && TouchService.isWorking) {
            runWhenTouchBack = false
            main.removeCallbacks(runWithoutTouch)
            onRun()
        }
    }

    /** Run was pressed while Touch control was switching itself back on: run once it works. */
    private var runWhenTouchBack = false

    /** It did not come back in time: what Run does without Touch control (its settings page). */
    private val runWithoutTouch = Runnable {
        if (runWhenTouchBack) {
            runWhenTouchBack = false
            runChecked()
        }
    }

    /** Scripts could not click: Touch control is off, or stopped (see [TouchService.showsAsStopped]). */
    private fun noTouch() = TouchService.showsAsStopped(service)

    // ----- touch lock -------------------------------------------------------------------------------

    /** A clear window over the whole screen that catches the user's touches while a script runs. */
    @Volatile
    private var lock: View? = null
    private var lockAside = false
    private var lastPulse = 0L

    // The last touch-down the lock caught: where and when (uptime ms). Written on the main thread.
    @Volatile private var caughtX = -1
    @Volatile private var caughtY = -1
    @Volatile private var caughtAt = 0L

    // A script's touches pass the lock while it is out of the way (see [openLock]).
    /** Script touches under way. */
    private val scriptTouches = AtomicInteger(0)

    /** True while the lock is out of the way and Android has stopped routing touches to it. */
    @Volatile private var lockOpen = false

    /** Main thread: script touches waiting for the lock to get out of the way. */
    private val openWaiters = ArrayList<CountDownLatch>()
    private var lockSettling = false

    /** A script is running: touches are locked right now, or could be. */
    private var lockable = false

    /** True while the touch lock is on. Any thread. */
    val touchLocked: Boolean get() = lock != null

    /**
     * Ignores the user's touches on the screen while a script runs, so nothing can disturb it. Only
     * the icon (tap: console, hold: stop) and the console, when opened, stay usable: they are on top.
     */
    private fun lockTouches() {
        if (lock != null || !AppSettings.touchLock(service)) return
        val v = View(service)
        v.setOnTouchListener(LockTouch())
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Never focusable: the game keeps its focus, and so does not pause.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            title = "RPA Console touch lock"
            if (Build.VERSION.SDK_INT >= 30) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        try {
            wm.addView(v, lp)
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not lock touches", e)
            return
        }
        lock = v
        lockAside = false
        lockOpen = false
        lockSettling = false
        caughtAt = 0L
        // Windows added later are on top: put the console (if open) and the icon back above the lock.
        val r = root
        val clp = consoleLp
        if (consoleShown && r != null && clp != null) {
            try {
                wm.removeViewImmediate(r)
                wm.addView(r, clp)
            } catch (e: RuntimeException) {
                Log.w(TAG, "could not raise the console", e)
            }
        }
        raiseBubble()
        Log.i(TAG, "touches locked")
    }

    /** What the console's lock button shows: locked right now, or, with no script running, for the next run. */
    private fun showsLocked() = if (lockable) lock != null else AppSettings.touchLock(service)

    /** The console's lock button: at once, also in the middle of a run, and for the runs after it. */
    private fun switchTouchLock() {
        val on = !showsLocked()
        AppSettings.setTouchLock(service, on)
        if (lockable) {
            if (on) lockTouches() else unlockTouches()
        }
        refreshLockButton()
        val locked = showsLocked()
        notice(
            when {
                on && !locked -> R.string.lock_failed_status
                !locked -> R.string.lock_off_status
                lockable -> R.string.lock_on_status
                else -> R.string.lock_on_later_status
            },
            if (locked) R.color.gold else R.color.text,
        )
    }

    private fun refreshLockButton() {
        if (root == null) return
        val locked = showsLocked()
        btnLock.isSelected = locked
        btnLock.contentDescription = service.getString(if (locked) R.string.lock_button_on else R.string.lock_button_off)
    }

    private fun unlockTouches() {
        val v = lock ?: return
        lock = null
        lockOpen = false
        lockAside = false
        lockSettling = false
        main.removeCallbacks(closeLock)
        releaseOpenWaiters()
        try {
            wm.removeViewImmediate(v)
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not remove the touch lock", e)
        }
        Log.i(TAG, "touches unlocked")
    }

    /**
     * Lets a script's touch through the lock. Script thread; returns once the touch can pass, and
     * true when it had to wait for that. Each call is paired with [lockTouchDone].
     *
     * The lock steps aside (hidden, so Android routes touches past it), which Android takes a few
     * display frames to apply. While the script keeps touching, it stays aside: only the first touch
     * of a quick series waits, and the lock returns [LOCK_RETURN_MS] after the last one.
     */
    fun openLock(): Boolean {
        scriptTouches.incrementAndGet()
        if (lockOpen) return false
        val ready = CountDownLatch(1)
        main.post { openLockNow(ready) }
        ready.await(LOCK_OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return true
    }

    /** The script's touch is over: the lock comes back soon, unless another touch follows. Any thread. */
    fun lockTouchDone() {
        if (scriptTouches.decrementAndGet() <= 0) {
            main.removeCallbacks(closeLock)
            main.postDelayed(closeLock, LOCK_RETURN_MS)
        }
    }

    private fun openLockNow(ready: CountDownLatch) {
        main.removeCallbacks(closeLock)
        val v = lock
        if (v == null || lockOpen) {
            ready.countDown()
            return
        }
        openWaiters.add(ready)
        if (lockSettling) return
        lockSettling = true
        lockAside = true
        v.visibility = View.INVISIBLE
        afterSettle {
            // A lock that went away meanwhile has already let its waiting touches go.
            if (lock !== v) return@afterSettle
            lockSettling = false
            if (lockAside) lockOpen = true
            releaseOpenWaiters()
        }
    }

    private fun releaseOpenWaiters() {
        for (w in openWaiters) w.countDown()
        openWaiters.clear()
    }

    /** Puts the lock back once the script has stopped touching for a moment. Main thread. */
    private val closeLock = Runnable {
        // First mark it closed, then look for a touch that started meanwhile (it may have seen it open).
        lockOpen = false
        if (scriptTouches.get() > 0) {
            if (lockAside && !lockSettling) lockOpen = true
            return@Runnable
        }
        val v = lock ?: return@Runnable
        lockAside = false
        v.visibility = View.VISIBLE
    }

    /**
     * Runs [then] once Android routes touches past a window that was just hidden or moved: that
     * reaches the input system a couple of display frames later (sooner on a faster display).
     * Main thread.
     */
    fun afterSettle(then: () -> Unit) {
        val start = SystemClock.uptimeMillis()
        val choreographer = Choreographer.getInstance()
        choreographer.postFrameCallback(object : Choreographer.FrameCallback {
            private var frames = 0
            override fun doFrame(frameTimeNanos: Long) {
                frames++
                val waited = SystemClock.uptimeMillis() - start
                if (waited < SETTLE_MAX_MS && (frames < SETTLE_FRAMES || waited < SETTLE_MIN_MS)) {
                    choreographer.postFrameCallback(this)
                } else {
                    then()
                }
            }
        })
    }

    /** Makes the screen draw a new frame (the screen mirror needs one when it resumes). Main thread. */
    fun nudgeScreen() {
        if (!bubbleAdded || bubbleAside) return
        // A tiny change of the icon makes Android draw the screen again; it is put back a frame later.
        bubble.alpha = 0.99f
        bubble.postOnAnimation { bubble.postOnAnimation { bubble.alpha = 1f } }
    }

    /** True when the lock caught a touch-down near ([x], [y]) since [since]: a script touch it should not have. */
    fun lockCaught(x: Int, y: Int, since: Long): Boolean =
        caughtAt >= since && Math.abs(caughtX - x) <= 3 && Math.abs(caughtY - y) <= 3

    private inner class LockTouch : View.OnTouchListener {
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                caughtX = e.rawX.toInt()
                caughtY = e.rawY.toInt()
                caughtAt = SystemClock.uptimeMillis()
                if (!lockAside) {
                    // The user touched the screen: nothing happens, and the icon shows where to go.
                    Log.i(TAG, "touch blocked at ${caughtX},${caughtY}")
                    pulseBubble()
                }
            }
            return true // swallowed: it never reaches the app underneath
        }
    }

    /** A short shrink of the icon and a tick: "touches are locked, use me". At most every 0.6 s. */
    private fun pulseBubble() {
        if (!bubbleAdded || bubbleAside) return
        val now = SystemClock.uptimeMillis()
        if (now - lastPulse < 600) return
        lastPulse = now
        bubble.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        bubble.animate().cancel()
        bubble.animate().scaleX(0.8f).scaleY(0.8f).setDuration(110).withEndAction {
            bubble.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
        }.start()
    }

    private fun systemDimen(name: String): Int {
        @SuppressLint("DiscouragedApi", "InternalInsetResource")
        val id = service.resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) service.resources.getDimensionPixelSize(id) else 0
    }

    /** Keeps the icon on screen and clear of the status and navigation bars, which would cover it. */
    private fun clampBubble(size: Point) {
        val landscape = size.x > size.y
        val top = systemDimen("status_bar_height")
        val bottom = if (landscape) 0 else systemDimen("navigation_bar_height")
        val side = if (landscape) systemDimen("navigation_bar_height") else 0
        bubbleLp.x = bubbleLp.x.coerceIn(side, Math.max(side, size.x - bubbleSize - side))
        bubbleLp.y = bubbleLp.y.coerceIn(top, Math.max(top, size.y - bubbleSize - bottom))
        bubbleX = bubbleLp.x
        bubbleY = bubbleLp.y
    }

    /** True when the icon covers this screen pixel. Safe to call from the script thread. */
    fun bubbleCovers(x: Int, y: Int): Boolean =
        bubbleAdded && !bubbleAside && x >= bubbleX && x < bubbleX + bubbleSize && y >= bubbleY && y < bubbleY + bubbleSize

    /**
     * Takes the icon off screen for a moment so a script's touch can reach what is underneath it,
     * instead of landing on the icon and toggling the console.
     */
    fun setBubbleAside(aside: Boolean) {
        if (!bubbleAdded) return
        bubbleAside = aside
        bubble.visibility = if (aside) View.INVISIBLE else View.VISIBLE
    }

    private fun styleBubble() {
        if (!bubbleAdded) return
        // A running script usually means nobody is touching the phone: keep the screen from
        // timing out (and, on recent Android versions, from ending the screen sharing with it).
        val keepOn = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val flags = if (running) bubbleLp.flags or keepOn else bubbleLp.flags and keepOn.inv()
        if (flags != bubbleLp.flags) {
            bubbleLp.flags = flags
            updateBubble()
        }
        // Orange while scripts could not click: before Run is pressed, not at the first click.
        val noTouch = !running && noTouch()
        bubble.setBackgroundResource(
            when {
                running -> R.drawable.bubble_running
                noTouch -> R.drawable.bubble_warning
                failed -> R.drawable.bubble_error
                else -> R.drawable.bubble_idle
            }
        )
        bubble.setTextColor(
            service.getColor(
                when {
                    running -> R.color.green
                    noTouch -> R.color.amber
                    failed -> R.color.red
                    else -> R.color.text
                }
            )
        )
        bubble.contentDescription = service.getString(if (noTouch) R.string.bubble_no_touch_description else R.string.app_name)
    }

    /** Tap toggles the console, drag moves the icon, a long press stops the running script. */
    private inner class BubbleTouch : View.OnTouchListener {
        private val slop = ViewConfiguration.get(service).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false
        private var longFired = false
        private val longPress = Runnable {
            if (!moved) {
                longFired = true
                bubble.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                service.onBubbleLongPress()
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = bubbleLp.x
                    startY = bubbleLp.y
                    moved = false
                    longFired = false
                    main.postDelayed(longPress, LONG_PRESS_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                        moved = true
                        main.removeCallbacks(longPress)
                    }
                    if (moved) {
                        bubbleLp.x = startX + dx.toInt()
                        bubbleLp.y = startY + dy.toInt()
                        clampBubble(screenSize())
                        updateBubble()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    if (moved) {
                        // A position chosen while the console is open is only for as long as it is open.
                        if (!docked) {
                            prefs.edit().putInt(KEY_BUBBLE_X, bubbleLp.x).putInt(KEY_BUBBLE_Y, bubbleLp.y).apply()
                        }
                    } else if (!longFired) {
                        // Posted, because opening the console re-adds this very view.
                        main.post { toggleConsole() }
                    }
                }
                MotionEvent.ACTION_CANCEL -> main.removeCallbacks(longPress)
            }
            return true
        }
    }

    private fun updateBubble() {
        try {
            wm.updateViewLayout(bubble, bubbleLp)
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not move the icon", e)
        }
    }

    // ----- console window ---------------------------------------------------------------------------

    fun toggleConsole() {
        if (consoleShown) hideConsole() else showConsole()
    }

    private fun consoleFlags(): Int {
        // The log is read-only, so while it is showing the window does not take keyboard focus and
        // the app underneath keeps running normally. The editor needs focus for typing and pasting.
        var flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        if (showingLog) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        return flags
    }

    private fun consoleParams(): WindowManager.LayoutParams {
        val size = screenSize()
        val landscape = size.x > size.y
        val margin = dp(8)
        val w = if (landscape) (size.x * 0.62f).toInt() else size.x - 2 * margin
        val h = if (landscape) (size.y * 0.74f).toInt() else (size.y * 0.46f).toInt()
        return WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, consoleFlags(), PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            // Where the user last dragged it (kept apart for portrait and landscape), else centred at the top.
            x = prefs.getInt(consoleKey("x", landscape), (size.x - w) / 2)
            y = prefs.getInt(consoleKey("y", landscape), margin)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
        }.also { clampConsole(it, size) }
    }

    private fun consoleKey(axis: String, landscape: Boolean) = "console_$axis" + if (landscape) "_land" else ""

    /** Keeps the whole console on screen, below the status bar. */
    private fun clampConsole(lp: WindowManager.LayoutParams, size: Point) {
        val landscape = size.x > size.y
        val top = systemDimen("status_bar_height")
        val bottom = if (landscape) 0 else systemDimen("navigation_bar_height")
        lp.x = lp.x.coerceIn(0, Math.max(0, size.x - lp.width))
        // The window's y counts from below the status bar.
        lp.y = lp.y.coerceIn(0, Math.max(0, size.y - top - bottom - lp.height))
    }

    // Dragging the console by its bars.
    private var dragStartX = 0
    private var dragStartY = 0

    private val consoleDrag = object : DragBar.Listener {
        override fun onDragStart() {
            val lp = consoleLp ?: return
            dragStartX = lp.x
            dragStartY = lp.y
        }

        override fun onDrag(dx: Int, dy: Int) {
            val lp = consoleLp ?: return
            if (!consoleShown) return
            lp.x = dragStartX + dx
            lp.y = dragStartY + dy
            clampConsole(lp, screenSize())
            try {
                wm.updateViewLayout(root, lp)
            } catch (e: RuntimeException) {
                Log.w(TAG, "could not move the console", e)
            }
        }

        override fun onDragEnd() {
            val lp = consoleLp ?: return
            val size = screenSize()
            val landscape = size.x > size.y
            prefs.edit().putInt(consoleKey("x", landscape), lp.x).putInt(consoleKey("y", landscape), lp.y).apply()
            dockBubble()
        }
    }

    // Layout.BREAK_STRATEGY_SIMPLE is the same value as the newer LineBreaker constant, on all versions.
    @SuppressLint("WrongConstant", "InflateParams")
    private fun ensureConsole(): ConsoleRootLayout {
        root?.let { return it }
        val v = LayoutInflater.from(themed).inflate(R.layout.console, null) as ConsoleRootLayout
        // Posted, so the window is not removed while it is still handling the key event.
        v.onBack = { main.post { if (findShown) closeFind(true) else hideConsole() } }
        editor = v.findViewById(R.id.editor)
        logScroll = v.findViewById(R.id.logScroll)
        logText = v.findViewById(R.id.logText)
        status = v.findViewById(R.id.status)
        btnRun = v.findViewById(R.id.btnRun)
        btnStop = v.findViewById(R.id.btnStop)
        btnLock = v.findViewById(R.id.btnLock)
        btnClear = v.findViewById(R.id.btnClear)
        btnTab = v.findViewById(R.id.btnTab)
        btnLibrary = v.findViewById(R.id.btnLibrary)
        v.findViewById<DragBar>(R.id.consoleBar).listener = consoleDrag
        v.findViewById<DragBar>(R.id.scriptBar).listener = consoleDrag
        scriptTitle = v.findViewById(R.id.scriptTitle)
        libraryScroll = v.findViewById(R.id.libraryScroll)
        libraryList = v.findViewById(R.id.libraryList)

        // Scripts are often one very long line; plain greedy wrapping keeps editing responsive.
        editor.setHorizontallyScrolling(false)
        editor.breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
        editor.hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        editor.typeface = Typeface.MONOSPACE
        // The editor uses the "visible password" input type only to switch off auto-correct. Since
        // Android 15 the system hides password fields from screen sharing, which would black out
        // the whole console in the capture, so say explicitly that a script is not a secret.
        if (Build.VERSION.SDK_INT >= 35) {
            v.setContentSensitivity(View.CONTENT_SENSITIVITY_NOT_SENSITIVE)
            editor.setContentSensitivity(View.CONTENT_SENSITIVITY_NOT_SENSITIVE)
            v.findViewById<View>(R.id.findInput).setContentSensitivity(View.CONTENT_SENSITIVITY_NOT_SENSITIVE)
        }
        editor.setText(ScriptStore.load(service))
        Library.get(service) // runs the one-time migration first, which may set what is loaded
        loaded = Library.loaded(service)
        reloadLoaded()
        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                main.removeCallbacks(saveLater)
                main.postDelayed(saveLater, 1200)
                refreshEdited()
                if (findShown) {
                    // Find again once the typing pauses, without moving away from where it happens.
                    foundStale = true
                    main.removeCallbacks(refindLater)
                    main.postDelayed(refindLater, 400)
                }
            }
        })
        setUpFind(v)

        btnRun.setOnClickListener { onRun() }
        btnStop.setOnClickListener { service.stopScript() }
        // Already when the finger comes down: a touch the script sends before it is lifted makes Android
        // cancel the press, and there would be no click.
        btnStop.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN && running) service.stopScript()
            false
        }
        btnLock.setOnClickListener { switchTouchLock() }
        // During a run when the finger comes down, for the same reason. Posted, because locking puts
        // this very window back on top.
        btnLock.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN && running) main.post { switchTouchLock() }
            running
        }
        v.findViewById<View>(R.id.btnPaste).setOnClickListener { onPaste(true) }
        btnClear.setOnClickListener { onClear() }
        btnTab.setOnClickListener { setTab(if (tab == Tab.LOG) Tab.SCRIPT else Tab.LOG) }
        status.setOnClickListener {
            if (!running && noTouch()) {
                if (AutoTouch.turnOn(service, byUser = true)) {
                    // It switches itself back on: the icon and this line change once it works.
                    appendLog(service.getString(R.string.auto_touch_log))
                } else {
                    // The warning on the status line: straight to the Touch control switch.
                    Permissions.ensure(service, needOverlay = false)
                    hideConsole()
                }
            } else {
                setTab(Tab.LOG)
            }
        }
        btnLibrary.setOnClickListener { setTab(if (tab == Tab.LIBRARY) Tab.SCRIPT else Tab.LIBRARY) }
        scriptTitle.setOnClickListener {
            // Straight to the versions of the script in the editor.
            loaded?.let {
                pickProject = it.ref.projectId
                pickScript = it.ref.scriptId
            }
            setTab(Tab.LIBRARY)
        }
        v.findViewById<View>(R.id.btnSave).setOnClickListener { onSave() }
        v.findViewById<View>(R.id.btnTop).setOnClickListener { jumpTo(false) }
        v.findViewById<View>(R.id.btnBottom).setOnClickListener { jumpTo(true) }
        v.findViewById<View>(R.id.btnFind).setOnClickListener { openFind() }
        v.findViewById<View>(R.id.btnHide).visibility = View.GONE
        v.findViewById<View>(R.id.btnExit).setOnClickListener {
            val now = SystemClock.uptimeMillis()
            if (now - exitArmedAt < 3500) {
                service.exit()
            } else {
                exitArmedAt = now
                showStatus("Tap ✕ again to close RPA Console completely", true)
                main.postDelayed({ refreshStatus() }, 3500)
            }
        }
        root = v
        return v
    }

    private val saveLater = Runnable { saveScript() }

    // ----- find in the script ---------------------------------------------------------------------

    /** Marks a match in the script. Drawn only: it is not copied with the text and changes no layout. */
    private class FindMark(private val back: Int, private val fore: Int) : CharacterStyle(), UpdateAppearance {
        override fun updateDrawState(tp: TextPaint) {
            tp.bgColor = back
            if (fore != 0) tp.color = fore
        }
    }

    private val findLater = Runnable { runFind(findFrom(), scroll = true) }
    private val refindLater = Runnable { if (findShown) runFind(editor.selectionStart, scroll = false) }

    private fun setUpFind(v: View) {
        findBar = v.findViewById(R.id.findBar)
        findInput = v.findViewById(R.id.findInput)
        findCount = v.findViewById(R.id.findCount)
        findInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!findShown) return
                main.removeCallbacks(findLater)
                main.postDelayed(findLater, 150)
            }
        })
        findInput.setOnEditorActionListener { _, actionId, event ->
            // The keyboard's search key, or Enter (which comes as a press and a release).
            val enter = event == null || actionId != EditorInfo.IME_NULL ||
                event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (enter && (event == null || event.action == KeyEvent.ACTION_DOWN)) {
                // Some keyboards pass on one press twice, as the search action and as the Enter key
                // itself: count it once.
                val now = SystemClock.uptimeMillis()
                if (now - lastFindEnter > ENTER_REPEAT_MS) stepFind(1)
                lastFindEnter = now
            }
            enter
        }
        v.findViewById<View>(R.id.findPrev).setOnClickListener { stepFind(-1) }
        v.findViewById<View>(R.id.findNext).setOnClickListener { stepFind(1) }
        v.findViewById<View>(R.id.findClose).setOnClickListener { closeFind(true) }
    }

    /** Opens the search bar, with the selected words (if short) ready to look for. */
    private fun openFind() {
        if (tab != Tab.SCRIPT) setTab(Tab.SCRIPT)
        val a = Math.min(editor.selectionStart, editor.selectionEnd)
        val b = Math.max(editor.selectionStart, editor.selectionEnd)
        if (a >= 0 && b > a && b - a <= 100) {
            val picked = editor.text.subSequence(a, b).toString()
            if ('\n' !in picked) findInput.setText(picked)
        }
        findShown = true
        findBar.visibility = View.VISIBLE
        findInput.requestFocus()
        findInput.selectAll()
        findInput.post {
            if (findShown) service.getSystemService(InputMethodManager::class.java).showSoftInput(findInput, 0)
        }
        runFind(Math.max(a, 0), scroll = true)
    }

    /** Closes the search bar. The match that was shown stays selected in the script. */
    private fun closeFind(focusEditor: Boolean) {
        if (!findShown) return
        main.removeCallbacks(findLater)
        main.removeCallbacks(refindLater)
        val text = editor.text
        val at = currentMark?.let { text.getSpanStart(it) } ?: -1
        val end = currentMark?.let { text.getSpanEnd(it) } ?: -1
        clearMarks()
        findShown = false
        found = IntArray(0)
        current = -1
        findBar.visibility = View.GONE
        if (focusEditor) {
            hideKeyboard()
            editor.requestFocus()
            if (at >= 0 && end >= at) editor.setSelection(at, end)
        }
    }

    /** Where to look from: the match shown now, else the cursor in the script. */
    private fun findFrom(): Int {
        val at = currentMark?.let { editor.text.getSpanStart(it) } ?: -1
        return if (at >= 0) at else Math.max(editor.selectionStart, 0)
    }

    private fun runFind(from: Int, scroll: Boolean) {
        main.removeCallbacks(findLater)
        main.removeCallbacks(refindLater)
        foundQuery = findInput.text.toString()
        found = ScriptFind.find(editor.text, foundQuery)
        foundStale = false
        current = ScriptFind.nearest(found, from)
        showFound(scroll)
    }

    /** The next (1) or previous (-1) match, going round at either end. */
    private fun stepFind(by: Int) {
        if (!findShown) return
        if (findInput.text.toString() != foundQuery) {
            // Typed just now: start from the nearest match, as the pause after typing would have.
            runFind(findFrom(), scroll = true)
            return
        }
        if (foundStale) runFind(findFrom(), scroll = false)
        if (found.isEmpty()) return
        current = ScriptFind.step(found.size, current, by)
        showFound(scroll = true)
    }

    private fun clearMarks() {
        val text = editor.text
        for (m in marks) text.removeSpan(m)
        marks.clear()
        currentMark = null
    }

    private fun showFound(scroll: Boolean) {
        clearMarks()
        val n = found.size
        if (n == 0) {
            val none = foundQuery.isNotEmpty()
            findCount.text = if (none) service.getString(R.string.find_none) else ""
            findCount.setTextColor(service.getColor(if (none) R.color.red else R.color.text_dim))
            return
        }
        val text = editor.text
        val len = foundQuery.length
        for (i in ScriptFind.window(n, current, MARKED_MATCHES)) {
            val at = found[i]
            if (at + len > text.length) break
            val mark = if (i == current) FindMark(MATCH_BG, MATCH_FG) else FindMark(OTHER_MATCH_BG, 0)
            text.setSpan(mark, at, at + len, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            marks.add(mark)
            if (i == current) currentMark = mark
        }
        findCount.text = service.getString(R.string.find_count, current + 1, n)
        findCount.setTextColor(service.getColor(R.color.text_dim))
        if (scroll) showMatch(found[current], found[current] + len)
    }

    /** Selects the match in the script and scrolls it to a third of the way down the editor. */
    private fun showMatch(at: Int, end: Int, tries: Int = 0) {
        if (end > editor.length()) return
        if (tries == 0) editor.setSelection(at, end)
        editor.post {
            if (!findShown) return@post
            val layout = editor.layout
            if (layout == null || editor.height == 0) {
                if (tries < 5) main.postDelayed({ showMatch(at, end, tries + 1) }, 50)
                return@post
            }
            val pads = editor.totalPaddingTop + editor.totalPaddingBottom
            val most = Math.max(0, layout.height + pads - editor.height)
            val top = layout.getLineTop(layout.getLineForOffset(at))
            editor.scrollTo(0, (top - (editor.height - pads) / 3).coerceIn(0, most))
        }
    }

    private fun saveScript() {
        if (root == null) return
        main.removeCallbacks(saveLater)
        ScriptStore.save(service, editor.text.toString())
    }

    /** Writes the editor to storage now instead of after the usual short delay. */
    fun flushDraft() = saveScript()

    /** Replaces the editor content, e.g. with a script shared to the app from elsewhere. */
    fun setScript(text: String) = setEditor(text, null, text)

    /** Puts a saved version of a library script into the editor. */
    fun loadVersion(version: Library.Loaded, code: String) = setEditor(code, version, code)

    private fun setEditor(text: String, version: Library.Loaded?, versionCode: String?) {
        ScriptStore.save(service, text)
        Library.setLoaded(service, version)
        loaded = version
        loadedCode = if (version != null) versionCode else null
        loadedLabel = version?.let { Library.label(Library.get(service), it) }
        if (root != null) {
            editor.setText(text)
            main.removeCallbacks(saveLater)
            cleared = null
            btnClear.setText(R.string.clear)
            refreshEdited()
        }
        if (tab != Tab.SCRIPT) setTab(Tab.SCRIPT)
    }

    /** Steps aside while Android's file picker is open; [onFileImported] brings the console back. */
    fun hideForPicker() {
        if (consoleShown) {
            hideConsole()
            hiddenForPicker = true
        }
    }

    /**
     * The file picker closed ([result] null = cancelled). What was imported opens in the editor at
     * once; otherwise the console is back on the projects list, saying what happened.
     */
    fun onFileImported(result: Library.Imported?) {
        if (hiddenForPicker || !consoleShown) {
            hiddenForPicker = false
            showConsole() // may open on the log, after a failed run
        }
        if (result != null && result.ref != null && result.version > 0) {
            openImported(result)
            return
        }
        result?.ref?.let {
            pickProject = it.projectId
            pickScript = it.scriptId
        }
        // Back where the user was: the projects list.
        setTab(Tab.LIBRARY)
        if (result != null) tell(result.message, result.ref == null)
    }

    /** "Import a .txt file": the file is read; the projects list now asks which project it goes in. */
    fun onFilePicked(picked: Library.Picked) {
        importing = picked
        if (hiddenForPicker || !consoleShown) {
            hiddenForPicker = false
            showConsole()
        }
        setTab(Tab.LIBRARY)
        tell(service.getString(R.string.import_choose, picked.name), false)
    }

    /** Saves the picked file as a new script in [projectId] and opens it. */
    private fun importInto(projectId: String) {
        val picked = importing ?: return
        importing = null
        openImported(Library.importNewScript(service, Library.get(service), projectId, picked))
    }

    /**
     * Opens what was just imported in the editor, ready to run. Unsaved changes in the editor are
     * never thrown away: then the import is shown in its script's versions instead.
     */
    private fun openImported(result: Library.Imported) {
        val ref = result.ref
        if (ref == null || result.version <= 0) {
            setTab(Tab.LIBRARY)
            tell(result.message, true)
            return
        }
        pickProject = ref.projectId
        pickScript = ref.scriptId
        val read = Library.codeFor(service, Library.get(service), ref, result.version)
        if (read == null) {
            setTab(Tab.LIBRARY)
            tell(result.message, false)
            return
        }
        if (hasUnsaved() && editor.text.toString() != read.text) {
            setTab(Tab.LIBRARY)
            tell(result.message + " · " + service.getString(R.string.import_not_opened), true)
            return
        }
        loadVersion(Library.Loaded(ref, result.version), read.text)
        tell(result.message, false)
    }

    /** Re-reads the loaded version's name and code, which the Projects screens may have changed. */
    private fun reloadLoaded() {
        val l = loaded
        val lib = Library.get(service)
        if (l != null && lib.script(l.ref) == null) {
            // Deleted in the meantime: what is in the editor is now an unsaved script.
            loaded = null
            Library.setLoaded(service, null)
        }
        // What the editor was loaded with is kept: a version linked to a text file may have been
        // refreshed on disk since, and the editor still shows the code it was loaded with.
        val stored = loaded?.let { lib.code(it.ref, it.version) }
        if (stored == null) loadedCode = null else if (loadedCode == null) loadedCode = stored
        loadedLabel = loaded?.let { Library.label(lib, it) }
        refreshEdited()
    }

    /** A version linked to a text file runs what the file holds now, unless the editor was changed. */
    private fun refreshLinked() {
        val l = loaded ?: return
        if (edited) return
        val lib = Library.get(service)
        val v = lib.script(l.ref)?.versions?.firstOrNull { it.number == l.version } ?: return
        if (!v.linked) return
        val read = Library.codeFor(service, lib, l.ref, l.version) ?: return
        if (read.text != editor.text.toString()) setEditor(read.text, l, read.text)
        read.message?.let { appendLog(it) }
    }

    /** Puts the cursor at the very start or end of the script, and shows that part of it. */
    private fun jumpTo(end: Boolean) {
        if (tab != Tab.SCRIPT) setTab(Tab.SCRIPT)
        val at = if (end) editor.length() else 0
        editor.requestFocus()
        editor.setSelection(at)
        editor.post {
            if (end) {
                val layout = editor.layout
                if (layout != null) {
                    val bottom = layout.height + editor.totalPaddingTop + editor.totalPaddingBottom - editor.height
                    editor.scrollTo(0, Math.max(0, bottom))
                }
                editor.bringPointIntoView(at)
            } else {
                editor.scrollTo(0, 0)
            }
        }
    }

    private fun refreshEdited() {
        if (root == null) return
        val text = editor.text.toString()
        val label = loadedLabel
        edited = if (loaded == null) text.isNotBlank() else text != loadedCode
        if (loaded == null || label == null) {
            scriptTitle.setText(R.string.title_unsaved)
            scriptTitle.setTextColor(service.getColor(R.color.text_dim))
        } else {
            scriptTitle.text = if (edited) "$label · ${service.getString(R.string.title_edited)}" else label
            scriptTitle.setTextColor(service.getColor(if (edited) R.color.amber else R.color.text))
        }
    }

    fun showConsole() {
        if (consoleShown) return
        val v = ensureConsole()
        // After a failure, open straight on the log so the reason is the first thing seen.
        if (failed) tab = Tab.LOG
        reloadLoaded()
        val lp = consoleParams()
        try {
            wm.addView(v, lp)
        } catch (e: RuntimeException) {
            Log.e(TAG, "could not open the console", e)
            return
        }
        consoleLp = lp
        consoleShown = true
        raiseBubble()
        dockBubble()
        applyTab()
        refreshButtons()
        refreshStatus()
        if (running) main.post(tick)
    }

    fun hideConsole() {
        if (!consoleShown) return
        val v = root ?: return
        hideKeyboard()
        saveScript()
        try {
            wm.removeViewImmediate(v)
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not close the console", e)
        }
        consoleShown = false
        main.removeCallbacks(tick)
        undockBubble()
    }

    /** Moves the icon to just under the console's bottom-right corner while the console is open. */
    private fun dockBubble() {
        val v = root ?: return
        // Posted: the console's place on screen is known only after its first layout.
        v.post {
            if (!consoleShown || !bubbleAdded || v.width == 0) return@post
            val at = IntArray(2)
            v.getLocationOnScreen(at)
            if (!docked) {
                docked = true
                homeX = bubbleLp.x
                homeY = bubbleLp.y
            }
            val size = screenSize()
            bubbleLp.x = at[0] + v.width - bubbleSize
            bubbleLp.y = at[1] + v.height + dp(6)
            // No room below a console dragged low on the screen: park the icon above it instead.
            val bottomLimit = size.y - (if (size.x > size.y) 0 else systemDimen("navigation_bar_height"))
            if (bubbleLp.y + bubbleSize > bottomLimit) bubbleLp.y = at[1] - bubbleSize - dp(6)
            clampBubble(size)
            updateBubble()
        }
    }

    private fun undockBubble() {
        if (!docked) return
        docked = false
        bubbleLp.x = homeX
        bubbleLp.y = homeY
        if (bubbleAdded) {
            clampBubble(screenSize())
            updateBubble()
        }
    }

    /** Keeps the icon above the console so it can always be tapped to close it. */
    private fun raiseBubble() {
        if (!bubbleAdded) return
        try {
            wm.removeViewImmediate(bubble)
            wm.addView(bubble, bubbleLp)
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not raise the icon", e)
        }
    }

    private fun hideKeyboard() {
        val v = root ?: return
        service.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(v.windowToken, 0)
    }

    private fun setTab(t: Tab) {
        if (root == null) return
        if (tab == t) {
            if (t == Tab.LIBRARY) renderLibrary()
            return
        }
        tab = t
        if (t != Tab.SCRIPT) hideKeyboard()
        applyTab()
    }

    private fun applyTab() {
        if (tab != Tab.SCRIPT) closeFind(false)
        editor.visibility = if (tab == Tab.SCRIPT) View.VISIBLE else View.GONE
        logScroll.visibility = if (tab == Tab.LOG) View.VISIBLE else View.GONE
        libraryScroll.visibility = if (tab == Tab.LIBRARY) View.VISIBLE else View.GONE
        btnTab.setText(if (showingLog) R.string.tab_script else R.string.tab_log)
        btnLibrary.setText(if (tab == Tab.LIBRARY) R.string.tab_editor else R.string.tab_projects)
        if (tab == Tab.LIBRARY) renderLibrary()
        val lp = consoleLp
        if (consoleShown && lp != null && lp.flags != consoleFlags()) {
            lp.flags = consoleFlags()
            try {
                wm.updateViewLayout(root, lp)
            } catch (e: RuntimeException) {
                Log.w(TAG, "could not update the console window", e)
            }
        }
        if (showingLog) {
            logDirty = true
            renderLog()
        }
    }

    private fun refreshButtons() {
        if (root == null) return
        btnRun.isEnabled = !running
        btnRun.alpha = if (running) 0.35f else 1f
        btnStop.isEnabled = running
        btnStop.alpha = if (running) 1f else 0.35f
        refreshLockButton()
    }

    // ----- actions --------------------------------------------------------------------------------

    private fun onRun() {
        if (running || runWhenTouchBack) return
        if (!TouchService.isWorking && AutoTouch.turnOn(service, byUser = true)) {
            // Touch control is switching itself back on: the script runs as soon as it works.
            runWhenTouchBack = true
            appendLog(service.getString(R.string.auto_touch_run_log))
            main.postDelayed(runWithoutTouch, RUN_WAIT_MS)
            return
        }
        runChecked()
    }

    private fun runChecked() {
        if (running) return
        // No script runs without Touch control: open its settings page instead (and make room for it).
        if (!Permissions.ensure(service, needOverlay = false)) {
            appendLog(service.getString(R.string.need_touch_log))
            refreshStatus()
            styleBubble()
            hideConsole()
            return
        }
        refreshLinked()
        val text = editor.text.toString()
        if (text.isBlank()) {
            setIdleStatus(service.getString(R.string.nothing_to_run), true)
            return
        }
        saveScript()
        hideKeyboard()
        val l = loaded
        val label = loadedLabel?.let { if (edited) "$it (${service.getString(R.string.title_edited)})" else it }
        if (l != null) Library.addRecent(service, l.ref)
        service.runScript(text, label)
    }

    private fun onPaste(retry: Boolean) {
        // The clipboard can only be read by the window that has focus, which the log view gives up.
        if (tab != Tab.SCRIPT) setTab(Tab.SCRIPT)
        val text = try {
            val clip = service.getSystemService(ClipboardManager::class.java).primaryClip
            if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(service)?.toString() else null
        } catch (e: RuntimeException) {
            null
        }
        if (text.isNullOrEmpty()) {
            if (retry) {
                main.postDelayed({ if (consoleShown) onPaste(false) }, 300)
            } else {
                setIdleStatus(service.getString(R.string.clipboard_empty), true)
            }
            return
        }
        val a = Math.max(0, editor.selectionStart)
        val b = Math.max(0, editor.selectionEnd)
        editor.text.replace(Math.min(a, b), Math.max(a, b), text)
        setIdleStatus("Pasted ${text.length} characters", false)
    }

    private val forgetCleared = Runnable {
        cleared = null
        if (root != null) btnClear.setText(R.string.clear)
    }

    private fun onClear() {
        val previous = cleared
        main.removeCallbacks(forgetCleared)
        if (previous != null) {
            editor.setText(previous)
            cleared = null
            btnClear.setText(R.string.clear)
        } else if (editor.length() > 0) {
            if (tab != Tab.SCRIPT) setTab(Tab.SCRIPT)
            cleared = editor.text.toString()
            editor.setText("")
            btnClear.setText(R.string.undo)
            main.postDelayed(forgetCleared, 6000)
        }
    }

    // ----- projects ---------------------------------------------------------------------------------

    /** Saves the editor as the next version of its script, or asks where to keep a new script. */
    private fun onSave() {
        reloadLoaded()
        val text = editor.text.toString()
        if (text.isBlank()) {
            tell(service.getString(R.string.editor_empty_save), true)
            return
        }
        val lib = Library.get(service)
        val l = loaded
        if (l == null) {
            pickScript = null
            if (pickProject?.let { lib.project(it) } == null) pickProject = null
            setTab(Tab.LIBRARY)
            tell(service.getString(R.string.choose_where_to_save), false)
            return
        }
        if (!edited) {
            // Saving an unchanged older version would only add a copy of it as the newest.
            tell("No changes to save — this is v${l.version} as saved", false)
            return
        }
        saveScript()
        val r = try {
            lib.saveVersion(l.ref, text)
        } catch (e: Exception) {
            tell("Could not save: ${e.message}", true)
            return
        }
        val v = Library.Loaded(l.ref, r.number)
        Library.setLoaded(service, v)
        loaded = v
        loadedCode = text
        loadedLabel = Library.label(lib, v)
        refreshEdited()
        tell(if (r.created) "Saved as v${r.number}" else "No changes since v${r.number}", false)
        if (tab == Tab.LIBRARY) renderLibrary()
    }

    private fun saveAsNewScript(project: ScriptLibrary.Project, name: String) {
        val text = editor.text.toString()
        if (text.isBlank()) {
            tell(service.getString(R.string.editor_empty_save), true)
            return
        }
        val lib = Library.get(service)
        val s = try {
            lib.createScript(project.id, name, text)
        } catch (e: Exception) {
            tell("Could not save: ${e.message}", true)
            return
        }
        val v = Library.Loaded(s.ref, 1)
        Library.setLoaded(service, v)
        loaded = v
        loadedCode = text
        loadedLabel = Library.label(lib, v)
        refreshEdited()
        pickScript = s.id
        tell("Saved as ${project.name} › ${s.name} v1", false)
        renderLibrary()
    }

    /**
     * True when the editor may be replaced by [newCode]. Unsaved changes are only replaced on a second
     * tap of the same button, so a stray tap never throws work away.
     */
    private fun mayReplaceEditor(key: String, newCode: String): Boolean {
        if (!hasUnsaved() || editor.text.toString() == newCode) return true
        val now = SystemClock.uptimeMillis()
        if (discardArmed == key && now - discardArmedAt < 4000) {
            discardArmed = null
            return true
        }
        discardArmed = key
        discardArmedAt = now
        tell(service.getString(R.string.unsaved_tap_again), true)
        return false
    }

    /** True when the editor holds changes that are not saved in a project. */
    private fun hasUnsaved(): Boolean {
        reloadLoaded()
        // Text just removed with Clear can still be brought back with Undo, so it counts as unsaved.
        val undoable = cleared?.let { it.isNotBlank() && it != loadedCode } ?: false
        return edited || undoable
    }

    private fun openVersion(s: ScriptLibrary.Script, number: Int) {
        val read = Library.codeFor(service, Library.get(service), s.ref, number) ?: return
        val code = read.text
        if (!mayReplaceEditor("open/${s.id}/$number", code)) return
        read.message?.let { appendLog(it) }
        loadVersion(Library.Loaded(s.ref, number), code)
        tell("Opened ${loadedLabel ?: s.name}", false)
    }

    /** Loads a version into the editor and runs it at once. */
    private fun runVersion(s: ScriptLibrary.Script, number: Int) {
        if (running) {
            tell("A script is already running — stop it first", true)
            return
        }
        val read = Library.codeFor(service, Library.get(service), s.ref, number) ?: return
        val code = read.text
        if (!mayReplaceEditor("run/${s.id}/$number", code)) return
        read.message?.let { appendLog(it) }
        loadVersion(Library.Loaded(s.ref, number), code)
        onRun()
    }

    private fun renderLibrary() {
        if (root == null) return
        reloadLoaded()
        libraryList.removeAllViews()
        val lib = Library.get(service)
        val project = pickProject?.let { lib.project(it) }
        if (project == null) pickProject = null
        val script = if (project != null) pickScript?.let { lib.script(ScriptLibrary.Ref(project.id, it)) } else null
        if (script == null) pickScript = null
        val picked = importing
        when {
            picked != null -> renderImportTarget(lib, picked)
            project != null && script != null -> renderVersions(project, script)
            project != null -> renderScripts(project)
            else -> renderProjects(lib)
        }
        libraryScroll.scrollTo(0, 0)
    }

    private fun renderProjects(lib: ScriptLibrary) {
        // Used most: first. The file is picked first, then the project it goes in.
        actionRow(service.getString(R.string.console_import_file)) {
            service.pickTextFile(Library.FILE_IMPORT, "", null, 0)
        }
        val recent = Library.recent(service).mapNotNull { r ->
            val s = lib.script(r) ?: return@mapNotNull null
            val p = lib.project(r.projectId) ?: return@mapNotNull null
            p to s
        }
        if (recent.isNotEmpty()) {
            sectionRow(service.getString(R.string.recent))
            for ((p, s) in recent) {
                val v = s.toPlay ?: continue
                itemRow(s.name, "${p.name} · v${v.number}", loaded?.ref == s.ref, "Run ${s.name}", { runVersion(s, v.number) }) {
                    pickProject = p.id
                    pickScript = s.id
                    renderLibrary()
                }
            }
        }
        sectionRow(service.getString(R.string.all_projects), sort = true)
        val projects = ScriptLibrary.byDate(lib.projects(), newestFirst)
        if (projects.isEmpty()) noteRow(service.getString(R.string.console_projects_empty))
        for (p in projects) {
            val count = service.resources.getQuantityString(R.plurals.scripts, p.scripts.size, p.scripts.size)
            itemRow(p.name, "$count · ${Library.ago(p.updated)}", loaded?.ref?.projectId == p.id, null, null) {
                pickProject = p.id
                pickScript = null
                renderLibrary()
            }
        }
        inputRow(service.getString(R.string.new_project_name), service.getString(R.string.create)) { name ->
            try {
                pickProject = lib.createProject(name).id
                pickScript = null
            } catch (e: Exception) {
                tell("Could not create the project: ${e.message}", true)
            }
            renderLibrary()
        }
    }

    private fun renderScripts(p: ScriptLibrary.Project) {
        headerRow(service.getString(R.string.back_to_projects), p.name, sort = true) {
            pickProject = null
            renderLibrary()
        }
        actionRow(service.getString(R.string.console_new_script_from_file)) {
            service.pickTextFile(Library.FILE_NEW_SCRIPT, p.id, null, 0)
        }
        if (p.scripts.isEmpty()) noteRow(service.getString(R.string.console_scripts_empty))
        for (s in ScriptLibrary.scriptsByDate(p.scripts, newestFirst)) {
            val v = s.toPlay ?: continue
            val versions = service.resources.getQuantityString(R.plurals.versions, s.versions.size, s.versions.size)
            itemRow(s.name, "runs v${v.number} · $versions · ${Library.ago(s.updated)}", loaded?.ref == s.ref, "Run ${s.name}", { runVersion(s, v.number) }) {
                pickScript = s.id
                renderLibrary()
            }
        }
        inputRow(service.getString(R.string.new_script_name), service.getString(R.string.save_here)) { name -> saveAsNewScript(p, name) }
    }

    private fun renderVersions(p: ScriptLibrary.Project, s: ScriptLibrary.Script) {
        headerRow("‹ ${p.name}", s.name, sort = true) {
            pickScript = null
            renderLibrary()
        }
        actionRow(service.getString(R.string.console_new_version_from_file)) {
            service.pickTextFile(Library.FILE_NEW_VERSION, p.id, s.id, 0)
        }
        for (v in ScriptLibrary.versionsByDate(s.versions, newestFirst)) {
            val inEditor = loaded == Library.Loaded(s.ref, v.number)
            val badges = listOfNotNull(
                if (v.number == s.latest?.number) "newest" else null,
                if (s.pinned != 0 && v.number == s.toPlay?.number) "★ Play" else null,
                if (inEditor) "in the editor" else null,
            )
            val title = "v${v.number}" + if (badges.isEmpty()) "" else "  ·  " + badges.joinToString("  ·  ")
            val detail = listOfNotNull(
                if (v.linked) "🔗 ${v.linkName}" else null,
                Library.ago(v.saved).toString(), Library.size(v.length), v.note.ifBlank { null },
            ).joinToString(" · ")
            itemRow(title, detail, inEditor, "Run v${v.number}", { runVersion(s, v.number) }) { openVersion(s, v.number) }
        }
        noteRow("Tap a version to open it in the editor. ▶ runs it. Save in the editor adds a new version.")
    }

    /** "Import a .txt file", second step: which project the picked file goes in. */
    private fun renderImportTarget(lib: ScriptLibrary, picked: Library.Picked) {
        headerRow(service.getString(R.string.import_cancel), service.getString(R.string.import_where, picked.name)) {
            importing = null
            tell(service.getString(R.string.import_cancelled), false)
            renderLibrary()
        }
        val projects = ScriptLibrary.byDate(lib.projects(), newestFirst)
        for (p in projects) {
            val count = service.resources.getQuantityString(R.plurals.scripts, p.scripts.size, p.scripts.size)
            itemRow(p.name, "$count · ${Library.ago(p.updated)}", false, null, null) { importInto(p.id) }
        }
        inputRow(service.getString(R.string.new_project_name), service.getString(R.string.import_create_and_save)) { name ->
            val id = try {
                lib.createProject(name).id
            } catch (e: Exception) {
                tell("Could not create the project: ${e.message}", true)
                return@inputRow
            }
            importInto(id)
        }
        noteRow(service.getString(R.string.import_hint))
    }

    // Rows of the projects picker, built in code: they are few and change with every visit. Rows
    // have fixed heights (section 30 dp, header 44 dp, item 52 dp, action 48 dp, each item, header
    // and action followed by a 1 px line), which keeps the list steady and lets the emulator test
    // find rows by position.

    private fun pickerText(text: CharSequence, sizeSp: Float, color: Int, bold: Boolean = false) = TextView(themed).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(service.getColor(color))
        if (bold) setTypeface(typeface, Typeface.BOLD)
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun divider() = View(themed).apply {
        setBackgroundColor(service.getColor(R.color.border))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
    }

    private fun selectable(v: View) {
        val a = themed.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        v.background = a.getDrawable(0)
        a.recycle()
    }

    private fun sectionRow(text: String, sort: Boolean = false) {
        val title = pickerText(text.uppercase(), 11f, R.color.text_dim, bold = true).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            setPadding(dp(12), 0, dp(12), dp(5))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30))
        }
        if (!sort) {
            libraryList.addView(title)
            return
        }
        val row = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30))
        }
        title.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        row.addView(title)
        row.addView(sortButton().apply {
            gravity = Gravity.BOTTOM or Gravity.END
            setPadding(dp(12), 0, dp(12), dp(5))
        })
        libraryList.addView(row)
    }

    /** The small button that turns the list's order around: newest first, or oldest first. */
    private fun sortButton() = pickerText(
        service.getString(if (newestFirst) R.string.sort_newest else R.string.sort_oldest), 12f, R.color.blue, bold = true,
    ).apply {
        contentDescription = service.getString(if (newestFirst) R.string.sort_newest_desc else R.string.sort_oldest_desc)
        gravity = Gravity.CENTER
        setPadding(dp(12), 0, dp(12), 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
        selectable(this)
        setOnClickListener {
            newestFirst = !newestFirst
            AppSettings.setNewestFirst(service, newestFirst)
            renderLibrary()
        }
    }

    private fun noteRow(text: String) {
        libraryList.addView(pickerText(text, 12f, R.color.text_dim).apply {
            isSingleLine = false
            setPadding(dp(12), dp(8), dp(12), dp(8))
        })
    }

    private fun headerRow(back: String, title: String, sort: Boolean = false, onBack: () -> Unit) {
        val row = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
        }
        row.addView(pickerText(back, 13f, R.color.blue).apply {
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setPadding(dp(12), 0, dp(12), 0)
            selectable(this)
            setOnClickListener { onBack() }
        })
        row.addView(pickerText(title, 14f, R.color.text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(0, 0, dp(if (sort) 4 else 12), 0)
        })
        if (sort) row.addView(sortButton())
        libraryList.addView(row)
        libraryList.addView(divider())
    }

    /** One project, script or version: tap to open it; ▶ (when given) runs it. */
    private fun itemRow(title: String, detail: String, current: Boolean, playLabel: String?, onPlay: (() -> Unit)?, onOpen: () -> Unit) {
        val row = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52))
        }
        val texts = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            selectable(this)
            setOnClickListener { onOpen() }
            addView(pickerText(title, 14f, if (current) R.color.green else R.color.text, bold = current))
            addView(pickerText(detail, 11f, R.color.text_dim))
        }
        row.addView(texts)
        if (onPlay != null) {
            row.addView(TextView(themed).apply {
                text = service.getString(R.string.run)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(service.getColor(R.color.green))
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_play, 0, 0, 0)
                compoundDrawablePadding = dp(2)
                gravity = Gravity.CENTER
                contentDescription = playLabel
                setPadding(dp(12), 0, dp(14), 0)
                minWidth = dp(64)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
                selectable(this)
                setOnClickListener { onPlay() }
            })
        } else {
            row.addView(pickerText("›", 18f, R.color.text_dim).apply { setPadding(dp(8), 0, dp(16), 0) })
        }
        libraryList.addView(row)
        libraryList.addView(divider())
    }

    /** A row that does one thing when tapped, such as adding a version from a text file. */
    private fun actionRow(text: String, onTap: () -> Unit) {
        libraryList.addView(pickerText(text, 13f, R.color.blue).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
            selectable(this)
            setOnClickListener { onTap() }
        })
        libraryList.addView(divider())
    }

    /** A name box with a button, to create a project or save the editor as a new script. */
    private fun inputRow(hint: String, button: String, onSubmit: (String) -> Unit) {
        val row = LinearLayout(themed).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), 0, 0)
        }
        val input = EditText(themed).apply {
            this.hint = hint
            isSingleLine = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(service.getColor(R.color.text))
            setHintTextColor(service.getColor(R.color.text_dim))
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val submit = {
            val name = input.text.toString().trim()
            if (name.isEmpty()) {
                tell("Type a name first", true)
            } else {
                hideKeyboard()
                onSubmit(name)
            }
        }
        input.setOnEditorActionListener { _, _, _ ->
            submit()
            true
        }
        row.addView(input)
        row.addView(TextView(themed).apply {
            text = button
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(service.getColor(R.color.green))
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44))
            selectable(this)
            setOnClickListener { submit() }
        })
        libraryList.addView(row)
    }

    // ----- status line ----------------------------------------------------------------------------

    private val tick = object : Runnable {
        override fun run() {
            if (!running || !consoleShown) return
            if (SystemClock.uptimeMillis() >= noticeUntil) refreshStatus()
            main.postDelayed(this, 1000)
        }
    }

    private fun showStatus(text: CharSequence, error: Boolean) {
        if (root == null) return
        status.text = text
        status.setTextColor(service.getColor(if (error) R.color.red else R.color.text_dim))
    }

    /** Says [text] on the status line for a few seconds, also during a run. */
    private fun notice(text: Int, color: Int) {
        showStatus(service.getString(text), false)
        if (root != null) status.setTextColor(service.getColor(color))
        noticeUntil = SystemClock.uptimeMillis() + NOTICE_MS
        main.removeCallbacks(noticeOver)
        main.postDelayed(noticeOver, NOTICE_MS)
    }

    private var noticeUntil = 0L
    private val noticeOver = Runnable { refreshStatus() }

    private fun refreshStatus() {
        if (running) {
            val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000
            showStatus("${service.getString(R.string.status_running)} ${seconds}s  ·  hold the icon to stop", false)
            if (root != null) status.setTextColor(service.getColor(R.color.green))
        } else if (noTouch()) {
            val broken = Permissions.touchBroken(service)
            showStatus(service.getString(if (broken) R.string.touch_status_broken else R.string.touch_status_off), false)
            if (root != null) status.setTextColor(service.getColor(R.color.amber))
        } else {
            showStatus(idleStatus, idleStatusIsError)
        }
    }

    /**
     * A message about a projects action, on the status line (no pop-ups: they cover the game). While a
     * script runs it also goes to the log, as the status line shows the run until it ends.
     */
    private fun tell(text: CharSequence, error: Boolean) {
        setIdleStatus(text, error)
        if (running) appendLog(text.toString())
    }

    /** A message from the app's screens, e.g. what Play loaded: on the status line and in the log. */
    fun note(text: CharSequence) {
        appendLog(text.toString())
        setIdleStatus(text, false)
    }

    private fun setIdleStatus(text: CharSequence, error: Boolean) {
        idleStatus = text
        idleStatusIsError = error
        if (!running) refreshStatus()
    }

    // ----- called by the service --------------------------------------------------------------------

    fun onScriptStarting() {
        running = true
        failed = false
        startedAt = SystemClock.elapsedRealtime()
        refreshButtons()
        showStatus(service.getString(R.string.status_starting), false)
        styleBubble()
    }

    /**
     * The script parsed and is now running: fold the console away so the script can see and touch
     * the whole screen.
     */
    fun onScriptStarted() {
        if (consoleShown) {
            hideConsole()
            foldedForRun = true
            foldedAt = SystemClock.elapsedRealtime()
        }
        lockable = true
        lockTouches()
        refreshLockButton()
    }

    fun onScriptEnded(message: String, error: Boolean) {
        lockable = false
        unlockTouches()
        // Timed from when the console folded away: how long it was out of sight, whatever the time
        // a large script took to compile before that.
        val now = SystemClock.elapsedRealtime()
        val quick = now - (if (foldedForRun) foldedAt else startedAt) < QUICK_RUN_MS
        Log.i(TAG, "run ended after ${now - startedAt} ms (folded ${if (foldedForRun) now - foldedAt else -1} ms): " +
            "error=$error quick=$quick consoleShown=$consoleShown")
        running = false
        failed = error
        main.removeCallbacks(tick)
        idleStatus = message.lineSequence().first()
        idleStatusIsError = error
        refreshButtons()
        refreshStatus()
        styleBubble()
        if (consoleShown) {
            if (error) setTab(Tab.LOG)
        } else if (error || (foldedForRun && quick)) {
            // Failed, or over almost at once: bring the console back with the result.
            tab = Tab.LOG
            showConsole()
        }
        // Otherwise no pop-up: the icon is back to normal and the status line has the result.
        foldedForRun = false
    }

    fun isRunning() = running

    // ----- log ------------------------------------------------------------------------------------

    /** Adds a line to the log. Safe to call from any thread; screen updates are batched. */
    fun appendLog(line: String) {
        synchronized(pendingLog) {
            if (pendingLog.length > MAX_PENDING) return
            pendingLog.append(line).append('\n')
            if (!flushPosted) {
                flushPosted = true
                main.postDelayed(flush, 150)
            }
        }
    }

    private val flush = Runnable {
        val chunk: String
        synchronized(pendingLog) {
            flushPosted = false
            chunk = pendingLog.toString()
            pendingLog.setLength(0)
        }
        log.append(chunk)
        if (log.length > MAX_LOG) {
            val cut = log.indexOf("\n", log.length - MAX_LOG * 3 / 4)
            log.delete(0, if (cut < 0) log.length - MAX_LOG * 3 / 4 else cut + 1)
        }
        logDirty = true
        renderLog()
    }

    private fun renderLog() {
        if (root == null || !consoleShown || !showingLog || !logDirty) return
        logDirty = false
        logText.text = if (log.isEmpty()) service.getString(R.string.log_empty) else log.toString()
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    fun clearLog() {
        log.setLength(0)
        logDirty = true
        renderLog()
    }

    // ----- lifecycle ------------------------------------------------------------------------------

    /** Re-fits both windows after the screen rotates. */
    fun onScreenChanged() {
        if (bubbleAdded) {
            clampBubble(screenSize())
            updateBubble()
        }
        if (consoleShown) {
            val lp = consoleParams()
            consoleLp = lp
            try {
                wm.updateViewLayout(root, lp)
            } catch (e: RuntimeException) {
                Log.w(TAG, "could not resize the console", e)
            }
            main.postDelayed({ dockBubble() }, 300)
        }
    }

    fun destroy() {
        unlockTouches()
        TouchService.removeListener(touchListener)
        main.removeCallbacksAndMessages(null)
        if (root != null) ScriptStore.save(service, editor.text.toString())
        if (consoleShown) {
            try {
                wm.removeViewImmediate(root)
            } catch (_: RuntimeException) {
            }
            consoleShown = false
        }
        if (bubbleAdded) {
            try {
                wm.removeViewImmediate(bubble)
            } catch (_: RuntimeException) {
            }
            bubbleAdded = false
        }
    }

    private companion object {
        const val TAG = "RpaUi"
        const val KEY_BUBBLE_X = "bubble_x"
        const val KEY_BUBBLE_Y = "bubble_y"
        const val LONG_PRESS_MS = 650L
        const val QUICK_RUN_MS = 2500L

        /** How long Run waits for Touch control to switch itself back on before opening its settings. */
        const val RUN_WAIT_MS = 6000L

        /** The touch lock comes back this long after a script's last touch (a quick series passes at once). */
        const val LOCK_RETURN_MS = 400L

        /** How long the status line says what a button just did. */
        const val NOTICE_MS = 3500L
        const val LOCK_OPEN_TIMEOUT_MS = 500L

        /** How many matches are marked at once, around the one shown (the count covers them all). */
        const val MARKED_MATCHES = 300
        const val MATCH_BG = 0xFFD29922.toInt()
        const val MATCH_FG = 0xFF0D1117.toInt()
        const val OTHER_MATCH_BG = 0x66D29922
        /** One press of the search key or Enter, even when it arrives twice. */
        const val ENTER_REPEAT_MS = 400L

        /** Display frames (and at least / at most this long) for a hidden window to stop catching touches. */
        const val SETTLE_FRAMES = 3
        const val SETTLE_MIN_MS = 20L
        const val SETTLE_MAX_MS = 150L
        const val MAX_LOG = 60_000
        const val MAX_PENDING = 200_000
    }
}
