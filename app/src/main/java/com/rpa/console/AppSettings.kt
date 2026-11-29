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
}
