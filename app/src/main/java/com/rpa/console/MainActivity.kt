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
    private lateinit var formatButtons: List<Button>
    private lateinit var lockOn: Button
    private lateinit var lockOff: Button
    private lateinit var lockText: TextView
    private lateinit var waitOn: Button
    private lateinit var waitOff: Button
    private lateinit var waitText: TextView
    private lateinit var blockOn: Button
    private lateinit var blockOff: Button
    private lateinit var blockText: TextView
    private lateinit var blockAccessText: TextView
    private lateinit var blockAccessButton: Button
    private lateinit var noteTextOn: Button
    private lateinit var noteTextOff: Button
    private lateinit var noteText: TextView
    private lateinit var autoButtons: View
    private lateinit var autoOn: Button
    private lateinit var autoOff: Button
    private lateinit var autoText: TextView
    private lateinit var autoCopy: Button
    private lateinit var autoSetup: Button
    private lateinit var setupStatus: TextView
    private lateinit var setupLog: Button
    private lateinit var shotBox: View
    private lateinit var shotButtons: List<Button>
    private lateinit var shotOther: Button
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
        lockOn = findViewById(R.id.touchLockOnButton)
        lockOff = findViewById(R.id.touchLockOffButton)
        lockText = findViewById(R.id.touchLockText)
        lockOn.setOnClickListener {
            AppSettings.setTouchLock(this, true)
            refresh()
        }
        lockOff.setOnClickListener {
            AppSettings.setTouchLock(this, false)
            refresh()
        }
        waitOn = findViewById(R.id.pressWaitOnButton)
        waitOff = findViewById(R.id.pressWaitOffButton)
        waitText = findViewById(R.id.pressWaitText)
        waitOn.setOnClickListener {
            AppSettings.setPressWait(this, true)
            refresh()
        }
        waitOff.setOnClickListener {
            AppSettings.setPressWait(this, false)
            refresh()
        }
        blockOn = findViewById(R.id.blockNotifyOnButton)
        blockOff = findViewById(R.id.blockNotifyOffButton)
        blockText = findViewById(R.id.blockNotifyText)
        blockAccessText = findViewById(R.id.blockNotifyAccessText)
        blockAccessButton = findViewById(R.id.blockNotifyAccessButton)
        blockOn.setOnClickListener {
            AppSettings.setBlockNotifications(this, true)
            refresh()
            // Without the access it cannot work: straight to the page that gives it.
            if (!NotificationBlock.hasAccess(this)) openDndAccess()
        }
        blockOff.setOnClickListener {
            AppSettings.setBlockNotifications(this, false)
            refresh()
        }
        blockAccessButton.setOnClickListener { openDndAccess() }
        noteTextOn = findViewById(R.id.noteTextOnButton)
        noteTextOff = findViewById(R.id.noteTextOffButton)
        noteText = findViewById(R.id.noteTextText)
        noteTextOn.setOnClickListener {
            AppSettings.setShowNotificationText(this, true)
            refresh()
        }
        noteTextOff.setOnClickListener {
            AppSettings.setShowNotificationText(this, false)
            refresh()
        }
        // Earlier Android versions do not hide what notifications say.
        if (!NotificationText.hiddenByAndroid) findViewById<View>(R.id.noteTextCard).visibility = View.GONE
        autoButtons = findViewById(R.id.autoTouchButtons)
        autoOn = findViewById(R.id.autoTouchOnButton)
        autoOff = findViewById(R.id.autoTouchOffButton)
        autoText = findViewById(R.id.autoTouchText)
        autoCopy = findViewById(R.id.autoTouchCopyButton)
        autoSetup = findViewById(R.id.autoTouchSetupButton)
        autoSetup.setOnClickListener { WirelessSetup.start(this) }
        setupStatus = findViewById(R.id.autoTouchSetupStatus)
        setupLog = findViewById(R.id.autoTouchSetupLogButton)
        setupLog.setOnClickListener { showSetupLog() }
        autoOn.setOnClickListener {
            AppSettings.setAutoTouch(this, true)
            AutoTouch.turnOn(this, byUser = true)
            refresh()
        }
        autoOff.setOnClickListener {
            AppSettings.setAutoTouch(this, false)
            refresh()
        }
        autoCopy.setOnClickListener {
            getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("adb", AutoTouch.command(this)))
            Toast.makeText(this, R.string.auto_touch_copied, Toast.LENGTH_SHORT).show()
        }
        // Video or screenshots, in AppSettings.FORMAT_* order.
        formatButtons = listOf(R.id.recordVideoButton, R.id.recordShotsButton).map { findViewById(it) }
        formatButtons.forEachIndexed { format, button ->
            button.setOnClickListener {
                AppSettings.setRecordFormat(this, format)
                refresh()
            }
        }
        shotBox = findViewById(R.id.shotIntervalBox)
        shotButtons = listOf(R.id.shot1Button, R.id.shot5Button, R.id.shot10Button, R.id.shot30Button).map { findViewById(it) }
        shotButtons.forEachIndexed { i, button ->
            val ms = AppSettings.SHOT_PRESETS_MS[i]
            button.text = AppSettings.intervalLabel(ms)
            button.setOnClickListener {
                AppSettings.setShotIntervalMs(this, ms)
                refresh()
            }
        }
        shotOther = findViewById(R.id.shotOtherButton)
        shotOther.setOnClickListener { askShotInterval() }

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
        // (At once: the screen may only just be coming to the front, too early for a moving scroll.)
        if (received != null) findViewById<android.widget.ScrollView>(R.id.mainScroll).let { it.post { it.scrollTo(0, 0) } }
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
    private val touchListener = Runnable {
        AutoTouch.turnOn(this)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        // A run cut short (the app was closed) may have left Do Not Disturb on.
        NotificationBlock.restoreLeftover(this)
        NotificationText.restoreLeftover(this)
        TouchService.addListener(touchListener)
        // The phone may have switched Touch control off while the app was closed: back on by itself.
        AutoTouch.turnOn(this)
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

    /** Android's page where the user gives apps Do Not Disturb access. */
    private fun openDndAccess() {
        Toast.makeText(this, R.string.block_access_toast, Toast.LENGTH_LONG).show()
        open(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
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
        val locked = AppSettings.touchLock(this)
        lockOn.setBackgroundResource(if (locked) R.drawable.btn_selected else R.drawable.btn_secondary)
        lockOff.setBackgroundResource(if (locked) R.drawable.btn_secondary else R.drawable.btn_selected)
        lockText.setText(if (locked) R.string.touch_lock_on_text else R.string.touch_lock_off_text)
        val pressWait = AppSettings.pressWait(this)
        waitOn.setBackgroundResource(if (pressWait) R.drawable.btn_selected else R.drawable.btn_secondary)
        waitOff.setBackgroundResource(if (pressWait) R.drawable.btn_secondary else R.drawable.btn_selected)
        waitText.setText(if (pressWait) R.string.press_wait_on_text else R.string.press_wait_off_text)
        val block = AppSettings.blockNotifications(this)
        val dndAccess = NotificationBlock.hasAccess(this)
        blockOn.setBackgroundResource(if (block) R.drawable.btn_selected else R.drawable.btn_secondary)
        blockOff.setBackgroundResource(if (block) R.drawable.btn_secondary else R.drawable.btn_selected)
        blockText.setText(if (block) R.string.block_on_text else R.string.block_off_text)
        blockAccessText.visibility = if (block && !dndAccess) View.VISIBLE else View.GONE
        blockAccessButton.visibility = if (block && !dndAccess) View.VISIBLE else View.GONE

        val permitted = AutoTouch.permitted(this)
        val showText = AppSettings.showNotificationText(this)
        noteTextOn.setBackgroundResource(if (showText) R.drawable.btn_selected else R.drawable.btn_secondary)
        noteTextOff.setBackgroundResource(if (showText) R.drawable.btn_secondary else R.drawable.btn_selected)
        noteText.setText(
            if (!showText) R.string.note_text_off_text else if (permitted) R.string.note_text_on_text else R.string.note_text_setup_text
        )
        noteText.setTextColor(getColor(if (showText && !permitted) R.color.amber else R.color.text_dim))

        val auto = AppSettings.autoTouch(this)
        autoButtons.visibility = if (permitted) View.VISIBLE else View.GONE
        autoCopy.visibility = if (permitted) View.GONE else View.VISIBLE
        autoSetup.visibility = if (permitted || !WirelessSetup.supported) View.GONE else View.VISIBLE
        val lastSetup = if (permitted) null else SetupLog.status(this)
        setupStatus.visibility = if (lastSetup != null) View.VISIBLE else View.GONE
        setupStatus.text = lastSetup?.let { getString(R.string.setup_last_status, it) }
        setupLog.visibility = if (SetupLog.isEmpty(this)) View.GONE else View.VISIBLE
        autoOn.setBackgroundResource(if (auto) R.drawable.btn_selected else R.drawable.btn_secondary)
        autoOff.setBackgroundResource(if (auto) R.drawable.btn_secondary else R.drawable.btn_selected)
        autoText.text = when {
            !permitted -> getString(R.string.auto_touch_setup_text, AutoTouch.command(this))
            auto -> getString(R.string.auto_touch_on_text)
            else -> getString(R.string.auto_touch_off_text)
        }

        val shots = AppSettings.recordFormat(this) == AppSettings.FORMAT_SHOTS
        formatButtons.forEachIndexed { format, button ->
            val chosen = format == (if (shots) AppSettings.FORMAT_SHOTS else AppSettings.FORMAT_VIDEO)
            button.setBackgroundResource(if (chosen) R.drawable.btn_selected else R.drawable.btn_secondary)
        }
        shotBox.visibility = if (shots) View.VISIBLE else View.GONE
        val every = AppSettings.shotIntervalMs(this)
        shotButtons.forEachIndexed { i, button ->
            button.setBackgroundResource(if (AppSettings.SHOT_PRESETS_MS[i] == every) R.drawable.btn_selected else R.drawable.btn_secondary)
        }
        val custom = AppSettings.SHOT_PRESETS_MS.none { it == every }
        shotOther.text = if (custom) AppSettings.intervalLabel(every) else getString(R.string.shot_other)
        shotOther.setBackgroundResource(if (custom) R.drawable.btn_selected else R.drawable.btn_secondary)
        val everyLabel = AppSettings.intervalLabel(every)
        recordText.text = when (recordMode) {
            AppSettings.RECORD_RUNS -> if (shots) getString(R.string.record_runs_shots_text, everyLabel) else getString(R.string.record_runs_text)
            AppSettings.RECORD_SESSION -> if (shots) getString(R.string.record_session_shots_text, everyLabel) else getString(R.string.record_session_text)
            else -> getString(R.string.record_off_text)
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
        ConsoleStarter.request(this)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (ConsoleStarter.onResult(this, requestCode, resultCode, data)) {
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

    /** Lets the user type any time between screenshots, in seconds. */
    private fun askShotInterval() {
        val ui = Views(this)
        val current = AppSettings.shotIntervalMs(this)
        val input = ui.input(getString(R.string.shot_other_hint), AppSettings.intervalLabel(current).removeSuffix(" s").takeIf { current < 60_000L } ?: (current / 1000L).toString())
        input.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        input.setSelection(input.text.length)
        val dialog = ui.dialog()
            .setTitle(R.string.shot_other_title)
            .setView(ui.dialogBody(ui.label(getString(R.string.shot_other_hint)), input))
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        // Checked before closing, so a mistyped value can be corrected in place.
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val ms = AppSettings.parseInterval(input.text.toString())
            if (ms == null) {
                input.error = getString(R.string.shot_other_error)
            } else {
                AppSettings.setShotIntervalMs(this, ms)
                dialog.dismiss()
                refresh()
            }
        }
    }

    /** What the one-time setup did, to read or copy (and send) on a phone without a computer. */
    private fun showSetupLog() {
        val text = SetupLog.text(this).ifBlank { "-" }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val view = TextView(this).apply {
            this.text = text
            id = R.id.setupLogText
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(view) }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.setup_log_title)
            .setView(scroll)
            .setPositiveButton(R.string.setup_log_copy) { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("setup log", text))
                Toast.makeText(this, R.string.setup_log_copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.setup_log_close, null)
            .show()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == WirelessSetup.REQUEST_NOTIFY && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            WirelessSetup.start(this)
        }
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
