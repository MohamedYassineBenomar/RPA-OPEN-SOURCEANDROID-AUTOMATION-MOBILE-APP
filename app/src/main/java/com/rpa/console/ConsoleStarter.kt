package com.rpa.console

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast

/** Starts the floating console from an activity: asks to share the screen, then starts the service. */
object ConsoleStarter {
    const val REQUEST_CAPTURE = 41

    /** Shows Android's screen-sharing prompt; the answer arrives in the activity's onActivityResult. */
    fun request(activity: Activity): Boolean {
        if (!Settings.canDrawOverlays(activity)) {
            Toast.makeText(activity, R.string.need_overlay, Toast.LENGTH_LONG).show()
            return false
        }
        val manager = activity.getSystemService(MediaProjectionManager::class.java)
        // On Android 14+ ask for the whole screen directly instead of offering "a single app".
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        return try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQUEST_CAPTURE)
            true
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(activity, "This device does not support screen sharing", Toast.LENGTH_LONG).show()
            false
        }
    }

    /**
     * Handles the answer to [request]. Returns false when [requestCode] is not ours. When the console
     * starts, [startedMessage] is shown and the app steps back so the user can open their game.
     */
    fun onResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?, startedMessage: CharSequence): Boolean {
        if (requestCode != REQUEST_CAPTURE) return false
        if (resultCode != Activity.RESULT_OK || data == null) {
            Toast.makeText(activity, R.string.capture_denied, Toast.LENGTH_LONG).show()
            return true
        }
        activity.startForegroundService(ConsoleService.startIntent(activity, resultCode, data))
        val touch = TouchService.isEnabled(activity)
        Toast.makeText(activity, if (touch) startedMessage else activity.getString(R.string.touch_off_warning), Toast.LENGTH_LONG).show()
        if (touch) activity.moveTaskToBack(true)
        return true
    }
}
