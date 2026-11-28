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
}
