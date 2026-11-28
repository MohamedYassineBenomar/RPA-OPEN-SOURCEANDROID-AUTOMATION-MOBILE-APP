package com.rpa.console

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

/**
 * The app's only screen: shows which permissions are in place and starts or stops the floating
 * console. Everything else happens in the console itself.
 */
class MainActivity : Activity() {
    private lateinit var overlayState: TextView
    private lateinit var touchState: TextView
    private lateinit var notifyState: TextView
    private lateinit var overlayButton: Button
    private lateinit var touchButton: Button
    private lateinit var notifyButton: Button
    private lateinit var touchHint: TextView
    private lateinit var playButton: Button
    private lateinit var playHint: TextView
    private lateinit var speedCompat: Button
    private lateinit var speedMax: Button
    private lateinit var speedText: TextView
    private lateinit var importCard: View
    private lateinit var importText: TextView
    private val main = Handler(Looper.getMainLooper())

    /** Text another app shared with us, waiting for the user to accept it as the script. */
    private var received: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        importCard = findViewById(R.id.importCard)
        importText = findViewById(R.id.importText)
        findViewById<Button>(R.id.importLoadButton).setOnClickListener {
            received?.let {
                ConsoleService.loadScript(this, it)
                Toast.makeText(this, R.string.import_loaded, Toast.LENGTH_LONG).show()
            }
            received = null
            refresh()
        }
        findViewById<Button>(R.id.importDiscardButton).setOnClickListener {
            received = null
            refresh()
        }
        received = savedInstanceState?.getString(STATE_RECEIVED)
        if (savedInstanceState == null) takeSharedText(intent)
        overlayState = findViewById(R.id.overlayState)
        touchState = findViewById(R.id.touchState)
        notifyState = findViewById(R.id.notifyState)
        overlayButton = findViewById(R.id.overlayButton)
        touchButton = findViewById(R.id.touchButton)
        notifyButton = findViewById(R.id.notifyButton)
        touchHint = findViewById(R.id.touchHint)
        playButton = findViewById(R.id.playButton)
        playHint = findViewById(R.id.playHint)

        overlayButton.setOnClickListener {
            open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        touchButton.setOnClickListener { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        findViewById<Button>(R.id.appInfoButton).setOnClickListener {
            open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        notifyButton.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFY)
        }
        playButton.setOnClickListener { onPlay() }
        speedCompat = findViewById(R.id.speedCompatButton)
        speedMax = findViewById(R.id.speedMaxButton)
        speedText = findViewById(R.id.speedText)
        speedCompat.setOnClickListener {
            AppSettings.setCaptureMs(this, AppSettings.MACRORIFY_CAPTURE_MS)
            refresh()
        }
        speedMax.setOnClickListener {
            AppSettings.setCaptureMs(this, 0)
            refresh()
        }

        if (Build.VERSION.SDK_INT < 33) findViewById<View>(R.id.notifyCard).visibility = View.GONE
        // Sideloaded apps only hit the "restricted setting" wall on Android 13 and later.
        if (Build.VERSION.SDK_INT < 33) touchHint.visibility = View.GONE
        findViewById<TextView>(R.id.versionText).text = try {
            "v" + packageManager.getPackageInfo(packageName, 0).versionName + " · open source · works offline"
        } catch (e: PackageManager.NameNotFoundException) {
            ""
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeSharedText(intent)
        refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Large scripts would not fit in saved state; the share can simply be repeated.
        received?.takeIf { it.length < 100_000 }?.let { outState.putString(STATE_RECEIVED, it) }
    }

    /** Picks up text sent with "Share" or a text file opened with this app. */
    private fun takeSharedText(intent: Intent?) {
        if (intent == null) return
        val text: String? = try {
            when (intent.action) {
                Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                    ?: readText(
                        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                        else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
                    )
                Intent.ACTION_VIEW -> readText(intent.data)
                else -> return
            }
        } catch (e: Exception) {
            null
        }
        if (text.isNullOrBlank()) {
            Toast.makeText(this, R.string.import_failed, Toast.LENGTH_LONG).show()
        } else {
            received = text
        }
    }

    private fun readText(uri: Uri?): String? {
        if (uri == null) return null
        contentResolver.openInputStream(uri)?.use { input ->
            val bytes = input.readBytes()
            if (bytes.size > MAX_IMPORT_BYTES) return null
            return String(bytes, Charsets.UTF_8)
        }
        return null
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (e2: ActivityNotFoundException) {
                Toast.makeText(this, "Could not open system settings", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setState(view: TextView, on: Boolean) {
        view.setText(if (on) R.string.granted else R.string.not_granted)
        view.setTextColor(getColor(if (on) R.color.green else R.color.amber))
    }

    private fun refresh() {
        val overlay = Settings.canDrawOverlays(this)
        val touch = TouchService.isEnabled(this)
        val notify = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        setState(overlayState, overlay)
        setState(touchState, touch)
        setState(notifyState, notify)
        overlayButton.visibility = if (overlay) View.GONE else View.VISIBLE
        notifyButton.visibility = if (notify) View.GONE else View.VISIBLE
        if (Build.VERSION.SDK_INT >= 33) touchHint.visibility = if (touch) View.GONE else View.VISIBLE

        val shared = received
        importCard.visibility = if (shared == null) View.GONE else View.VISIBLE
        if (shared != null) {
            importText.text = "${shared.length} characters\n" + shared.take(300).replace('\n', ' ')
        }

        val paced = AppSettings.captureMs(this) > 0
        speedCompat.setBackgroundResource(if (paced) R.drawable.btn_selected else R.drawable.btn_secondary)
        speedMax.setBackgroundResource(if (paced) R.drawable.btn_secondary else R.drawable.btn_selected)
        speedText.setText(if (paced) R.string.speed_compat_text else R.string.speed_max_text)

        val running = ConsoleService.isRunning
        playButton.setText(if (running) R.string.stop else R.string.play)
        playButton.setBackgroundResource(if (running) R.drawable.btn_danger else R.drawable.btn_primary)
        playHint.setText(if (running) R.string.running_hint else R.string.play_hint)
    }

    private fun onPlay() {
        if (ConsoleService.isRunning) {
            startService(ConsoleService.exitIntent(this))
            main.postDelayed({ refresh() }, 400)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.need_overlay, Toast.LENGTH_LONG).show()
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        // On Android 14+ ask for the whole screen directly instead of offering "a single app".
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_CAPTURE)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "This device does not support screen sharing", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, R.string.capture_denied, Toast.LENGTH_LONG).show()
            return
        }
        startForegroundService(ConsoleService.startIntent(this, resultCode, data))
        Toast.makeText(
            this,
            if (TouchService.isEnabled(this)) R.string.console_started else R.string.touch_off_warning,
            Toast.LENGTH_LONG,
        ).show()
        main.postDelayed({ refresh() }, 600)
        if (TouchService.isEnabled(this)) moveTaskToBack(true)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    private companion object {
        const val REQUEST_CAPTURE = 1
        const val REQUEST_NOTIFY = 2
        const val STATE_RECEIVED = "received"
        const val MAX_IMPORT_BYTES = 2 * 1024 * 1024
    }
}
