package com.rpa.console

import android.content.Context

/** Where the console's script text is kept between sessions. */
object ScriptStore {
    private const val PREFS = "console"
    private const val KEY_SCRIPT = "script"

    fun load(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SCRIPT, "") ?: ""

    fun save(context: Context, text: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SCRIPT, text).apply()
    }
}
