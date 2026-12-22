package com.rpa.console

import android.content.Context

/** The app's few persistent choices. */
object AppSettings {
    private const val PREFS = "settings"
    private const val KEY_CAPTURE_MS = "capture_ms"

    /** One screen read takes about this long in Macrorify on a typical phone. */
    const val MACRORIFY_CAPTURE_MS = 25L

    /** Milliseconds each live screen read should take; 0 means no pacing. */
    fun captureMs(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_CAPTURE_MS, MACRORIFY_CAPTURE_MS)

    fun setCaptureMs(context: Context, ms: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_CAPTURE_MS, ms).apply()
    }

    // Screen recording: off, one video per script run, or one video for the whole console session.
    const val RECORD_OFF = 0
    const val RECORD_RUNS = 1
    const val RECORD_SESSION = 2
    private const val KEY_RECORD = "record_mode"

    fun recordMode(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_RECORD, RECORD_OFF)

    fun setRecordMode(context: Context, mode: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_RECORD, mode).apply()
    }

    // While a script runs, the user's touches on the screen are ignored (all but the floating icon).
    private const val KEY_TOUCH_LOCK = "touch_lock"

    fun touchLock(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_TOUCH_LOCK, true)

    fun setTouchLock(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_TOUCH_LOCK, on).apply()
    }

    // While a script runs, Wait is pressed on Android's "isn't responding" message (see NotRespondingWatch).
    private const val KEY_PRESS_WAIT = "press_wait"

    fun pressWait(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PRESS_WAIT, true)

    fun setPressWait(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_PRESS_WAIT, on).apply()
    }

    // Touch control is switched back on by itself when Android switches it off (see AutoTouch).
    private const val KEY_BLOCK_NOTIFICATIONS = "block_notifications"

    /** Do Not Disturb while a script runs (see NotificationBlock). Off unless the user switches it on. */
    fun blockNotifications(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_BLOCK_NOTIFICATIONS, false)

    fun setBlockNotifications(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_BLOCK_NOTIFICATIONS, on).apply()
    }

    private const val KEY_NOTIFICATION_TEXT = "notification_text"

    /** Notifications keep showing what they say while the console is open (see NotificationText). */
    fun showNotificationText(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_NOTIFICATION_TEXT, true)

    fun setShowNotificationText(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_NOTIFICATION_TEXT, on).apply()
    }

    private const val KEY_AUTO_TOUCH = "auto_touch"

    fun autoTouch(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_TOUCH, true)

    fun setAutoTouch(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_TOUCH, on).apply()
    }

    // RPA Console's key is paired with this phone's wireless debugging (see WirelessSetup).
    private const val KEY_ADB_PAIRED = "adb_paired"

    fun adbPaired(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ADB_PAIRED, false)

    fun setAdbPaired(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ADB_PAIRED, on).apply()
    }

    // The order of projects, scripts and versions in the console's projects list.
    private const val KEY_NEWEST_FIRST = "picker_newest_first"

    fun newestFirst(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_NEWEST_FIRST, true)

    fun setNewestFirst(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_NEWEST_FIRST, on).apply()
    }

    // What a recording makes: a video, or screenshots at a chosen interval.
    const val FORMAT_VIDEO = 0
    const val FORMAT_SHOTS = 1
    private const val KEY_FORMAT = "record_format"
    private const val KEY_SHOT_MS = "shot_interval_ms"
    const val DEFAULT_SHOT_MS = 5_000L
    const val MIN_SHOT_MS = 500L
    const val MAX_SHOT_MS = 3_600_000L

    /** The intervals offered as buttons; any other one can be typed. */
    val SHOT_PRESETS_MS = longArrayOf(1_000L, 5_000L, 10_000L, 30_000L)

    fun recordFormat(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_FORMAT, FORMAT_VIDEO)

    fun setRecordFormat(context: Context, format: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_FORMAT, format).apply()
    }

    /** Milliseconds between two screenshots. */
    fun shotIntervalMs(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_SHOT_MS, DEFAULT_SHOT_MS)
            .coerceIn(MIN_SHOT_MS, MAX_SHOT_MS)

    fun setShotIntervalMs(context: Context, ms: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_SHOT_MS, ms.coerceIn(MIN_SHOT_MS, MAX_SHOT_MS)).apply()
    }

    /** An interval as people say it: "0.5 s", "5 s", "2 min", "1 min 30 s". */
    fun intervalLabel(ms: Long): String {
        if (ms < 60_000L) {
            val text = if (ms % 1000L == 0L) (ms / 1000L).toString()
            else String.format(java.util.Locale.US, "%.1f", ms / 1000.0).removeSuffix(".0")
            return "$text s"
        }
        val minutes = ms / 60_000L
        val seconds = (ms % 60_000L) / 1000L
        return if (seconds == 0L) "$minutes min" else "$minutes min $seconds s"
    }

    /**
     * Seconds typed by the user ("2", "0.5", "1,5", "10 s") as milliseconds, or null when it is not
     * a number from 0.5 to 3600.
     */
    fun parseInterval(text: String): Long? {
        val number = text.trim().lowercase(java.util.Locale.US).removeSuffix("s").trim().replace(',', '.')
        val seconds = number.toDoubleOrNull() ?: return null
        if (seconds.isNaN() || seconds.isInfinite()) return null
        val ms = Math.round(seconds * 1000.0)
        return if (ms in MIN_SHOT_MS..MAX_SHOT_MS) ms else null
    }
}
