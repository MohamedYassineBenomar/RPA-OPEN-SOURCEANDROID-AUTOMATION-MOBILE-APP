package com.rpa.console

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log

/**
 * Switches Touch control back on by itself, with no settings page and no warning to confirm.
 *
 * Phones such as Xiaomi's close apps completely (swiping them away in Recent apps, battery saver),
 * and Android then switches the app's accessibility service off. Switching it on again normally
 * means the settings page and its warning, many times a day. Writing the setting directly needs
 * the "write secure settings" permission, which no screen on the phone can give: it is given once,
 * from a computer, with [command]. It stays until the app is uninstalled (updates keep it).
 *
 * Everything here runs on the main thread.
 */
object AutoTouch {
    const val PERMISSION = "android.permission.WRITE_SECURE_SETTINGS"

    /** Between two attempts started by the app itself, and by the user (Run, the status line). */
    private const val GAP_MS = 4000L
    private const val USER_GAP_MS = 1500L

    /** How long an attempt is counted as under way: Android starts the service within about a second. */
    private const val WAIT_MS = 5000L

    /** Attempts in a row that did not bring it back, after which only the user's actions try again. */
    private const val MAX_ATTEMPTS = 3

    /** Between switching the service off and on again, so that Android sees both changes. */
    private const val OFF_ON_MS = 400L

    private const val TAG = "RpaAutoTouch"

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var lastAt = -WAIT_MS
    private var attempts = 0

    /** The one-time command that gives the permission, run on a computer with USB debugging on. */
    fun command(context: Context) = "adb shell pm grant ${context.packageName} $PERMISSION"

    /** True when the permission has been given (see [command]). */
    fun permitted(context: Context): Boolean =
        context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** True when Touch control is switched back on by itself: permitted, and not turned off on the main screen. */
    fun active(context: Context): Boolean = AppSettings.autoTouch(context) && permitted(context)

    /** True while an attempt is under way, so Touch control should be back in a moment. */
    fun underWay(context: Context): Boolean =
        !TouchService.isWorking && active(context) && SystemClock.uptimeMillis() - lastAt < WAIT_MS

    /** Touch control works: a later stop gets fresh attempts. Called by [TouchService]. */
    fun worked() {
        attempts = 0
    }

    /**
     * Brings Touch control back when it is not working: switches it on, or off and on again when
     * Android keeps the switch on but stopped running the service. Returns true when Touch control is
     * on its way, so it should work within about a second: the setting was just changed, an attempt
     * is under way, or Android is starting the service right now. [byUser]: a user action (Run, the
     * status line), which tries again sooner and also after attempts that did not help.
     */
    fun turnOn(context: Context, byUser: Boolean = false): Boolean {
        if (TouchService.isWorking || !active(context)) return false
        // Switched on and only just stopped (or the app just started): Android is starting it.
        if (!TouchService.showsAsStopped(context)) return true
        val since = SystemClock.uptimeMillis() - lastAt
        if (since < (if (byUser) USER_GAP_MS else GAP_MS)) return since < WAIT_MS
        if (!byUser && attempts >= MAX_ATTEMPTS) return false
        val app = context.applicationContext
        val resolver = app.contentResolver
        val pkg = app.packageName
        val cls = TouchService::class.java.name
        return try {
            val now = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            val on = servicesWith(now, pkg, cls, true)
            if (TouchService.isSwitchedOn(app)) {
                // On but not running: Android starts it again only when the switch changes.
                Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, servicesWith(now, pkg, cls, false))
                main.postDelayed({ write(app, on) }, OFF_ON_MS)
            } else {
                write(app, on)
            }
            lastAt = SystemClock.uptimeMillis()
            attempts++
            Log.i(TAG, "switching Touch control back on (attempt $attempts)")
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "cannot write the accessibility setting", e)
            false
        }
    }

    private fun write(context: Context, services: String) {
        if (TouchService.isWorking) return
        try {
            val resolver = context.contentResolver
            Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, services)
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        } catch (e: SecurityException) {
            Log.w(TAG, "cannot write the accessibility setting", e)
        }
    }

    /**
     * The accessibility setting [current] (services separated by ':') with the service [cls] of
     * [pkg] in it ([on]) or not, other services kept as they were, in their order.
     */
    fun servicesWith(current: String?, pkg: String, cls: String, on: Boolean): String {
        val short = if (cls.startsWith("$pkg.")) "$pkg/" + cls.removePrefix(pkg) else null
        val full = "$pkg/$cls"
        val others = (current ?: "").split(':').map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(full, ignoreCase = true) && !it.equals(short, ignoreCase = true) }
        return (if (on) others + full else others).joinToString(":")
    }
}
