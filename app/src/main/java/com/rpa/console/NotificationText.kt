package com.rpa.console

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log

/**
 * Keeps what notifications say readable while the console is open.
 *
 * From Android 15 on, the phone hides the text of other apps' notifications ("You have a new
 * message") for as long as an app shares the whole screen, and the console shares it from its start
 * to its end, to be ready for a script. Whether to hide them is decided once, when the sharing
 * starts: not if the phone's developer option "Disable screen share protections" is on. So that
 * option is switched on just before the console's sharing starts and put back a few seconds later:
 * sharing started by any other app stays protected.
 *
 * The change is noted on disk first: if the app is closed in those seconds, the option is put back
 * the next time the app or Touch control starts. Needs [AutoTouch.PERMISSION]. Main thread.
 */
object NotificationText {
    private const val TAG = "RpaNoteText"
    private const val PREFS = "notification_text"
    private const val KEY_CHANGED = "changed"

    /** Settings.Global.DISABLE_SCREEN_SHARE_PROTECTIONS_FOR_APPS_AND_NOTIFICATIONS (not in the SDK). */
    private const val SETTING = "disable_screen_share_protections_for_apps_and_notifications"

    /** The user has this long to answer Android's question whether the screen may be shared. */
    private const val PROMPT_MS = 120_000L

    /** Android learns of a changed setting a moment after it is written. */
    private const val TAKEN_IN_MS = 700L

    /** Android decides on the notifications right after the sharing starts; a busy phone takes a while. */
    private const val DECIDED_MS = 8_000L

    /** Does this Android hide what notifications say while the screen is shared? */
    val hiddenByAndroid: Boolean get() = Build.VERSION.SDK_INT >= 35

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var app: Context? = null
    private val putBackLater = Runnable { app?.let { putBack(it) } }

    /** True while this process has the option on (a note on disk without it is left over). */
    private var changedHere = false
    private var changedAt = 0L

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun isOn(context: Context) = Settings.Global.getInt(context.contentResolver, SETTING, 0) != 0

    /** The console is about to ask for the screen, or has just been given it. */
    fun beforeSharing(context: Context) {
        if (!hiddenByAndroid || !AppSettings.showNotificationText(context) || !AutoTouch.permitted(context)) return
        app = context.applicationContext
        try {
            // On without a note of ours: the user's own choice, which stays.
            if (!isOn(context) || (!changedHere && prefs(context).getBoolean(KEY_CHANGED, false))) {
                prefs(context).edit().putBoolean(KEY_CHANGED, true).commit()
                Settings.Global.putInt(context.contentResolver, SETTING, 1)
                changedHere = true
                changedAt = SystemClock.uptimeMillis()
                Log.i(TAG, "notifications are to stay readable")
            }
            if (changedHere) putBackIn(PROMPT_MS)
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not keep notifications readable", e)
            putBack(context)
        }
    }

    /** Right before the sharing starts: gives Android the moment it needs, if the change is that new. */
    fun sharingStarts() {
        if (!changedHere) return
        val left = changedAt + TAKEN_IN_MS - SystemClock.uptimeMillis()
        if (left > 0) SystemClock.sleep(left)
    }

    /** The sharing has started: the option goes back once Android has decided. */
    fun sharingStarted() {
        if (changedHere) putBackIn(DECIDED_MS)
    }

    /** Nothing is shared after all, or no longer. */
    fun end(context: Context) {
        if (changedHere) putBack(context)
    }

    /** Puts the option back if the app was closed before it could. Cheap: called whenever the app starts. */
    fun restoreLeftover(context: Context) {
        if (!changedHere && prefs(context).getBoolean(KEY_CHANGED, false)) putBack(context)
    }

    private fun putBackIn(ms: Long) {
        main.removeCallbacks(putBackLater)
        main.postDelayed(putBackLater, ms)
    }

    private fun putBack(context: Context) {
        main.removeCallbacks(putBackLater)
        changedHere = false
        try {
            if (isOn(context)) Settings.Global.putInt(context.contentResolver, SETTING, 0)
            prefs(context).edit().putBoolean(KEY_CHANGED, false).commit()
            Log.i(TAG, "the phone's own setting is back")
        } catch (e: RuntimeException) {
            // The permission was taken away: the note stays for when it is given again.
            Log.w(TAG, "could not put the phone's setting back", e)
        }
    }
}
