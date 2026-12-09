package com.rpa.console

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast

/**
 * The one-time setup that lets Touch control switch itself back on ([AutoTouch]), done on the phone
 * itself, without a computer: RPA Console pairs with Android's wireless debugging (Android 11+, here
 * 12+) like `adb pair` does, then runs `pm grant … WRITE_SECURE_SETTINGS` on itself through it.
 *
 * The user switches on wireless debugging, opens "Pair device with pairing code" and types the code
 * shown into RPA Console's notification ([SetupService]). A notification, because Android 12 and
 * later hide other apps' floating windows over the Settings app, and the pairing window closes as
 * soon as Settings is left.
 */
object WirelessSetup {
    /** Pairing from the phone itself needs Android 12 (see [com.rpa.console.adb.AdbPairing]). */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    const val REQUEST_NOTIFY = 7

    /** Starts the setup notification and opens Developer options. */
    fun start(activity: Activity) {
        if (!supported) return
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(activity, R.string.setup_needs_notifications, Toast.LENGTH_LONG).show()
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFY)
            return
        }
        if (!activity.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            Toast.makeText(activity, R.string.setup_needs_notifications, Toast.LENGTH_LONG).show()
            Permissions.openAppInfo(activity)
            return
        }
        try {
            activity.startForegroundService(Intent(activity, SetupService::class.java).setAction(SetupService.ACTION_START))
        } catch (e: Exception) {
            Log.w(TAG, "cannot start the setup", e)
            Toast.makeText(activity, activity.getString(R.string.setup_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(activity, R.string.setup_started, Toast.LENGTH_LONG).show()
        openDeveloperOptions(activity)
    }

    fun developerOptionsOn(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

    /**
     * Developer options, scrolled to Wireless debugging; About phone when they are not switched on yet.
     * In a fresh Settings task: otherwise Android may just bring back the settings page left open
     * last (such as the Touch control switch) instead.
     */
    fun developerOptionsIntent(context: Context): Intent =
        if (developerOptionsOn(context)) {
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
        } else {
            Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

    fun openDeveloperOptions(context: Context) {
        try {
            context.startActivity(developerOptionsIntent(context))
        } catch (e: Exception) {
            Log.w(TAG, "no Developer options screen", e)
            try {
                // The settings home, not whatever settings page was left open last.
                context.startActivity(
                    Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                )
            } catch (e2: Exception) {
                Log.w(TAG, "cannot open the settings", e2)
            }
        }
    }

    const val TAG = "RpaSetup"
}
