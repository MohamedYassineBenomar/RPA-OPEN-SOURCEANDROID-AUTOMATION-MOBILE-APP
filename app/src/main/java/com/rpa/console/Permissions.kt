package com.rpa.console

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast

/**
 * The permissions a script needs, and the shortest way to the page that grants each one. Starting
 * the console or a script checks them first and, when one is missing, opens its page instead.
 */
object Permissions {
    fun overlayMissing(context: Context): Boolean = !Settings.canDrawOverlays(context)

    /** Scripts cannot click: Touch control is off, or on but not running. */
    @Suppress("UNUSED_PARAMETER")
    fun touchMissing(context: Context): Boolean = !TouchService.isWorking

    /** Touch control's switch is on, but Android is not running it: it must be switched off and on. */
    fun touchBroken(context: Context): Boolean = !TouchService.isWorking && TouchService.isSwitchedOn(context)

    /**
     * True when everything a script needs is in place (or Touch control is switching itself back on,
     * see [AutoTouch]). Otherwise explains what is missing, opens the page that grants it, and returns false. [needOverlay] is false where the console is already
     * on screen (and so has the overlay permission).
     */
    fun ensure(context: Context, needOverlay: Boolean): Boolean {
        if (needOverlay && overlayMissing(context)) {
            Toast.makeText(context, R.string.need_overlay_open, Toast.LENGTH_LONG).show()
            openOverlaySettings(context)
            return false
        }
        // Where the app may switch it back on by itself, it will be working in a moment.
        if (touchMissing(context) && !AutoTouch.turnOn(context, byUser = true)) {
            val text = if (touchBroken(context)) context.getString(R.string.need_touch_broken)
            else context.getString(R.string.need_touch_open) +
                if (Build.VERSION.SDK_INT >= 33) "\n" + context.getString(R.string.need_touch_restricted) else ""
            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
            openTouchSettings(context)
            return false
        }
        return true
    }

    /** "Display over other apps", on RPA Console's own entry. */
    fun openOverlaySettings(context: Context) = open(
        context,
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")),
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
    )

    /** The Touch control switch: its own page on Android 13 and later, the accessibility list before. */
    fun openTouchSettings(context: Context) {
        val component = ComponentName(context, TouchService::class.java).flattenToString()
        val pages = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= 33) {
            // The service's own page with its switch (Settings.ACTION_ACCESSIBILITY_DETAILS_SETTINGS,
            // not in the public SDK on every version, hence the literal).
            pages.add(Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").putExtra(Intent.EXTRA_COMPONENT_NAME, component))
        }
        pages.add(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        open(context, *pages.toTypedArray())
    }

    /** RPA Console's App info page (where Android 13+ hides "Allow restricted settings"). */
    fun openAppInfo(context: Context) = open(
        context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
    )

    /** Opens the first of [intents] the phone has; the general settings screen if none. */
    private fun open(context: Context, vararg intents: Intent) {
        for (intent in listOf(*intents) + Intent(Settings.ACTION_SETTINGS)) {
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: ActivityNotFoundException) {
                // try the next one
            } catch (e: SecurityException) {
                // try the next one
            }
        }
        Toast.makeText(context, "Could not open the settings", Toast.LENGTH_LONG).show()
    }
}
