package com.rpa.console

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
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
 * The app's home screen: shows which permissions are in place, starts or stops the floating
 * console, and leads to the projects where scripts are kept.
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
    private lateinit var recordButtons: List<Button>
    private lateinit var recordText: TextView
    private lateinit var importCard: View
    private lateinit var importText: TextView
    private lateinit var projectsText: TextView
    private val main = Handler(Looper.getMainLooper())

    /** Text another app shared with us, waiting for the user to accept it as the script. */
    private var received: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        importCard = findViewById(R.id.importCard)
        importText = findViewById(R.id.importText)
        findViewById<Button>(R.id.importLoadButton).setOnClickListener {
            val text = received ?: return@setOnClickListener
            val load = {
                ConsoleService.loadScript(this, text)
                Toast.makeText(this, R.string.import_loaded, Toast.LENGTH_LONG).show()
                received = null
                refresh()
            }
            // Do not silently replace work in the console that is not saved in a project.
            val unsaved = ConsoleService.unsavedLabel(this)
            if (unsaved == null || ScriptStore.load(this) == text) {
                load()
            } else {
                Views(this).dialog()
                    .setTitle(R.string.replace_unsaved_q)
                    .setMessage(getString(R.string.replace_unsaved_import, unsaved))
                    .setPositiveButton(R.string.yes_continue) { _, _ -> load() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
        findViewById<Button>(R.id.importSaveButton).setOnClickListener {
            val text = received ?: return@setOnClickListener
            SaveScriptDialog.show(this, text) {
                received = null
                refresh()
            }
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

        overlayButton.setOnClickListener { Permissions.openOverlaySettings(this) }
        touchButton.setOnClickListener { Permissions.openTouchSettings(this) }
        findViewById<Button>(R.id.appInfoButton).setOnClickListener { Permissions.openAppInfo(this) }
        notifyButton.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFY)
        }
        playButton.setOnClickListener { onPlay() }
        projectsText = findViewById(R.id.projectsText)
        findViewById<Button>(R.id.projectsButton).setOnClickListener { LibraryActivity.open(this) }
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
        recordText = findViewById(R.id.recordText)
        recordButtons = listOf(R.id.recordOffButton, R.id.recordRunsButton, R.id.recordSessionButton).map { findViewById(it) }
        recordButtons.forEachIndexed { mode, button -> button.setOnClickListener { chooseRecording(mode) } }

        if (Build.VERSION.SDK_INT < 33) findViewById<View>(R.id.notifyCard).visibility = View.GONE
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
        // A shared script's card is at the top: bring it into view if the screen was scrolled down.
        if (received != null) findViewById<android.widget.ScrollView>(R.id.mainScroll).smoothScrollTo(0, 0)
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

    /** Touch control can start or stop while this screen is shown (from its settings page, or Android). */
    private val touchListener = Runnable { refresh() }

    override fun onResume() {
        super.onResume()
        TouchService.addListener(touchListener)
        refresh()
    }

    override fun onPause() {
        TouchService.removeListener(touchListener)
        super.onPause()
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
        val touch = !TouchService.showsAsStopped(this)
        val touchBroken = !touch && TouchService.isSwitchedOn(this)
        val notify = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        setState(overlayState, overlay)
        setState(touchState, touch)
        if (touchBroken) touchState.setText(R.string.touch_not_working)
        setState(notifyState, notify)
        overlayButton.visibility = if (overlay) View.GONE else View.VISIBLE
        notifyButton.visibility = if (notify) View.GONE else View.VISIBLE
        // Sideloaded apps only hit the "restricted setting" wall on Android 13 and later.
        touchHint.setText(if (touchBroken) R.string.touch_broken_hint else R.string.step_touch_hint)
        touchHint.visibility = if (!touch && (touchBroken || Build.VERSION.SDK_INT >= 33)) View.VISIBLE else View.GONE

        val shared = received
        importCard.visibility = if (shared == null) View.GONE else View.VISIBLE
        if (shared != null) {
            importText.text = "${shared.length} characters\n" + shared.take(300).replace('\n', ' ')
        }

        val projects = Library.get(this).projects()
        val scripts = projects.sumOf { it.scripts.size }
        projectsText.text = if (projects.isEmpty()) getString(R.string.projects_card_empty)
        else resources.getQuantityString(R.plurals.projects, projects.size, projects.size) + " · " +
            resources.getQuantityString(R.plurals.scripts, scripts, scripts)

        val recordMode = AppSettings.recordMode(this)
        recordButtons.forEachIndexed { mode, button ->
            button.setBackgroundResource(if (mode == recordMode) R.drawable.btn_selected else R.drawable.btn_secondary)
        }
        recordText.setText(
            when (recordMode) {
                AppSettings.RECORD_RUNS -> R.string.record_runs_text
                AppSettings.RECORD_SESSION -> R.string.record_session_text
                else -> R.string.record_off_text
            }
        )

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
        ConsoleStarter.request(this)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (ConsoleStarter.onResult(this, requestCode, resultCode, data, getString(R.string.console_started))) {
            main.postDelayed({ refresh() }, 600)
        }
    }

    /** Picks a recording mode; Android 8 and 9 also need storage access to save videos. */
    private fun chooseRecording(mode: Int) {
        if (mode != AppSettings.RECORD_OFF && Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingRecordMode = mode
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQUEST_STORAGE)
            return
        }
        AppSettings.setRecordMode(this, mode)
        refresh()
    }

    private var pendingRecordMode = AppSettings.RECORD_OFF

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_STORAGE) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                AppSettings.setRecordMode(this, pendingRecordMode)
            } else {
                Toast.makeText(this, R.string.record_needs_storage, Toast.LENGTH_LONG).show()
            }
        }
        refresh()
    }

    private companion object {
        const val REQUEST_NOTIFY = 2
        const val REQUEST_STORAGE = 3
        const val STATE_RECEIVED = "received"
        const val MAX_IMPORT_BYTES = 2 * 1024 * 1024
    }
}
