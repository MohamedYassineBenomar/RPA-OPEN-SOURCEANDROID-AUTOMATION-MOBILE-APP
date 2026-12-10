package com.rpa.console

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What the one-time setup ([SetupService]) did, step by step, kept in the app's files so that it can
 * be read on the main screen (and copied) on a phone where nobody can read the system log.
 */
object SetupLog {
    private const val LOG_FILE = "setup.log"
    private const val STATUS_FILE = "setup.status"
    private const val MAX_LINES = 300
    private val lock = Any()

    /** Adds [line] to the log (and the system log). */
    fun add(context: Context, line: String) {
        Log.i(WirelessSetup.TAG, line)
        synchronized(lock) {
            try {
                val file = File(context.filesDir, LOG_FILE)
                val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                val lines = (if (file.isFile) file.readLines() else emptyList()).takeLast(MAX_LINES - 1) +
                    "$time  ${line.replace("\n", " ")}"
                file.writeText(lines.joinToString("\n", postfix = "\n"))
            } catch (e: Exception) {
                Log.w(WirelessSetup.TAG, "cannot write the setup log", e)
            }
        }
    }

    /** Remembers what the setup notification says now, for the main screen. */
    fun setStatus(context: Context, text: String) {
        add(context, "status: $text")
        synchronized(lock) {
            try {
                File(context.filesDir, STATUS_FILE).writeText(text)
            } catch (e: Exception) {
                // the notification still shows it
            }
        }
    }

    fun status(context: Context): String? = synchronized(lock) {
        File(context.filesDir, STATUS_FILE).takeIf { it.isFile }?.readText()?.takeIf { it.isNotBlank() }
    }

    fun text(context: Context): String = synchronized(lock) {
        File(context.filesDir, LOG_FILE).takeIf { it.isFile }?.readText().orEmpty()
    }

    fun isEmpty(context: Context): Boolean = !File(context.filesDir, LOG_FILE).isFile
}
