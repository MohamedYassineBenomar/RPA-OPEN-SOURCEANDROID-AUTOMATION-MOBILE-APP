package com.rpa.console

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Performs the taps and swipes scripts ask for. It requests no window content, and of all events
 * it is told only when one of Android's own windows opens (never anything about other apps): that
 * is how the "isn't responding" message is noticed while a script runs (see [NotRespondingWatch]).
 */
class TouchService : AccessibilityService() {
    override fun onServiceConnected() {
        instance = this
        AutoTouch.worked()
        changed(stopped = false)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Only windows of Android itself are reported (touch_service.xml). What they show is not
        // looked at here: this is just the moment to check the screen for the message.
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val listener = onSystemWindow ?: return
        Log.i(TAG, "system window: ${event.packageName}/${event.className}")
        listener.run()
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        disconnected()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnected()
        super.onDestroy()
    }

    private fun disconnected() {
        if (instance === this) {
            instance = null
            stoppedAt = SystemClock.uptimeMillis()
            changed(stopped = true)
        }
    }

    /**
     * Sends one stroke along [path] lasting [durationMs] and waits until the system has delivered
     * it. Must not be called on the main thread. Returns false when the gesture was refused or
     * cancelled (for example because the user touched the screen at the same time).
     */
    @Throws(InterruptedException::class)
    fun perform(path: Path, durationMs: Long): Boolean {
        val duration = durationMs.coerceIn(1L, GestureDescription.getMaxGestureDuration())
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
            .build()
        val done = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                completed.set(true)
                done.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                done.countDown()
            }
        }, null)
        if (!accepted) return false
        done.await(duration + 2500L, TimeUnit.MILLISECONDS)
        return completed.get()
    }

    companion object {
        /** The connected service, or null while Android is not running it. */
        @Volatile
        var instance: TouchService? = null
            private set

        /** Runs (on the main thread) when one of Android's own windows opens; set while a script runs. */
        @Volatile
        var onSystemWindow: Runnable? = null

        private const val TAG = "RpaTouch"

        /** True when scripts can click and swipe right now: Android is running the service. */
        val isWorking: Boolean get() = instance != null

        private val main by lazy { Handler(Looper.getMainLooper()) }
        private val listeners = CopyOnWriteArrayList<Runnable>()
        private val notify = Runnable { for (l in listeners) l.run() }

        /** How long a stop may last before the screens show it: Android restarts the service at times. */
        private const val SETTLE_MS = 3000L

        /** When the service last stopped; the app's start counts, as Android may not have started it yet. */
        @Volatile
        private var stoppedAt = SystemClock.uptimeMillis()

        init {
            main.postDelayed(notify, SETTLE_MS + 100)
        }

        /**
         * [listener] runs on the main thread each time the service starts or stops working, and again
         * when a stop has lasted long enough to show ([showsAsStopped]).
         */
        fun addListener(listener: Runnable) {
            listeners.addIfAbsent(listener)
        }

        fun removeListener(listener: Runnable) {
            listeners.remove(listener)
        }

        private fun changed(stopped: Boolean) {
            main.removeCallbacks(notify)
            main.post(notify)
            if (stopped) main.postDelayed(notify, SETTLE_MS + 100)
        }

        /**
         * What the screens show (the orange icon, "Not working"): true when scripts cannot click and
         * this is not just Android starting the service again. That is: switched off, or switched on
         * but stopped for more than a moment. Running a script checks [isWorking] instead.
         */
        fun showsAsStopped(context: Context): Boolean {
            if (instance != null) return false
            if (!isSwitchedOn(context)) return true
            return SystemClock.uptimeMillis() - stoppedAt >= SETTLE_MS
        }

        /**
         * True when the switch is on in the accessibility settings. It can be on while the service
         * is not working: Android stops it after a force stop or a crash, and some phones after an
         * update, and keeps showing the switch as on. Only [isWorking] tells whether clicks work.
         */
        fun isSwitchedOn(context: Context): Boolean {
            if (instance != null) return true
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val me = ComponentName(context, TouchService::class.java)
            return enabled.split(':').any {
                ComponentName.unflattenFromString(it) == me
            }
        }
    }
}
