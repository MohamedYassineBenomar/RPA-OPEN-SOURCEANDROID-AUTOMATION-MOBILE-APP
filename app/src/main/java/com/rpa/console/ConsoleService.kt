package com.rpa.console

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import com.rpa.engine.Interp
import com.rpa.engine.ScriptError
import com.rpa.engine.StopSignal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The foreground service behind the floating console. It owns the screen mirror, the floating
 * windows and the thread that runs the script, and lives until the user closes the console or
 * Android ends the screen sharing.
 */
class ConsoleService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var capturer: ScreenCapturer? = null
    private var ui: FloatingUi? = null
    private var overlays: OverlayManager? = null
    private val ocr = OcrEngine()
    private val recorder = ScreenRecorder(this)
    private val shooter = ScreenShooter(this, { capturer }) { problem ->
        main.post { emit(getString(R.string.shot_save_failed, problem)) }
    }

    /** Recording the screen, as a video or as screenshots. */
    private val recording get() = recorder.recording || shooter.active
    private var scriptRunningNow = false

    private var interp: Interp? = null
    private var watch: NotRespondingWatch? = null
    private var scriptThread: Thread? = null
    private var stopRequested = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SCRIPT -> {
                stopScript()
                return START_NOT_STICKY
            }
            ACTION_EXIT -> {
                exit()
                return START_NOT_STICKY
            }
        }
        if (projection != null) return START_NOT_STICKY
        // A run cut short earlier (the app was closed) may have left Do Not Disturb on.
        NotificationBlock.restoreLeftover(this)
        NotificationText.restoreLeftover(this)

        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        try {
            // Must happen before the projection is obtained, and promptly after the service starts.
            startInForeground()
            if (data == null) throw IllegalStateException("no screen-sharing grant")
            if (!Settings.canDrawOverlays(this)) throw IllegalStateException(getString(R.string.need_overlay))
            val manager = getSystemService(MediaProjectionManager::class.java)
            NotificationText.sharingStarts()
            val p = manager.getMediaProjection(code, data) ?: throw IllegalStateException("screen sharing was refused")
            projection = p
            val c = ScreenCapturer(this, p, { main.post { onCaptureEnded() } }) { main.post { ui?.nudgeScreen() } }
            c.start()
            NotificationText.sharingStarted()
            c.recorder = recorder
            capturer = c
        } catch (e: Exception) {
            Log.e(TAG, "could not start", e)
            Toast.makeText(this, "RPA Console could not start: ${e.message}", Toast.LENGTH_LONG).show()
            shutdown()
            return START_NOT_STICKY
        }
        overlays = OverlayManager(this)
        ui = FloatingUi(this).also { it.show() }
        isRunning = true
        instance = this
        // Nothing needs the screen yet: the mirror rests until a script runs or a recording starts.
        updateMirror()
        if (AppSettings.recordMode(this) == AppSettings.RECORD_SESSION) {
            // Give the mirror a moment to deliver its first frame.
            main.postDelayed({ startRecording() }, 600)
        }
        if (TouchService.showsAsStopped(this)) {
            ui?.appendLog(getString(if (AutoTouch.underWay(this)) R.string.auto_touch_log else R.string.touch_start_note))
        }
        pendingNote?.let { ui?.note(it) }
        pendingNote = null
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        val notification = buildNotification(false)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(scriptRunning: Boolean): Notification {
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), immutable)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ConsoleService::class.java).setAction(ACTION_STOP_SCRIPT), immutable
        )
        val exit = PendingIntent.getService(
            this, 2, Intent(this, ConsoleService::class.java).setAction(ACTION_EXIT), immutable
        )
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(
                getString(if (scriptRunning) R.string.notif_text_running else R.string.notif_text_idle) +
                    when {
                        recorder.recording -> " · " + getString(R.string.notif_recording)
                        shooter.active -> " · " + getString(R.string.notif_shots)
                        else -> ""
                    }
            )
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (scriptRunning) {
            b.addAction(Notification.Action.Builder(null, getString(R.string.notif_stop_script), stop).build())
        }
        b.addAction(Notification.Action.Builder(null, getString(R.string.notif_exit), exit).build())
        return b.build()
    }

    // ----- screen recording ---------------------------------------------------------------------------

    private val stopRunRecording = Runnable { stopRecording() }

    /** Starts recording the screen into a video or screenshots, if not already. Main thread. */
    private fun startRecording() {
        val c = capturer ?: return
        main.removeCallbacks(stopRunRecording)
        if (recording) return
        if (AppSettings.recordFormat(this) == AppSettings.FORMAT_SHOTS) {
            val every = AppSettings.shotIntervalMs(this)
            val problem = shooter.start(every)
            if (problem == null) {
                emit("● " + getString(R.string.shots_started, AppSettings.intervalLabel(every)))
            } else {
                emit(getString(R.string.shots_failed, problem))
            }
        } else {
            val problem = recorder.start(c.width, c.height)
            if (problem == null) {
                emit("● " + getString(R.string.recording_started))
            } else {
                emit(getString(R.string.recording_failed, problem))
            }
        }
        updateMirror()
        updateNotification(scriptRunningNow)
    }

    /** Ends the recording and saves it to the gallery. Main thread. */
    private fun stopRecording() {
        main.removeCallbacks(stopRunRecording)
        if (!recording) return
        shooter.stop()?.let { (count, where) ->
            emit("■ " + resources.getQuantityString(R.plurals.shots_saved, count, count, where))
        }
        recorder.stop()?.let { saved ->
            emit("■ " + getString(R.string.recording_saved, saved))
        }
        updateMirror()
        updateNotification(scriptRunningNow)
    }

    /**
     * The screen mirror works only while something needs it: a running script, a video (which takes
     * every frame as it comes) or screenshots. The rest of the time Android does not draw the screen
     * a second time for it, which saves battery.
     */
    private fun updateMirror() {
        val c = capturer ?: return
        c.setStreaming(recorder.recording)
        c.setMirroring(scriptRunningNow || recording)
    }

    private fun updateNotification(scriptRunning: Boolean) {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(scriptRunning))
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not update notification", e)
        }
    }

    // ----- running scripts --------------------------------------------------------------------------

    /**
     * Compiles and starts [source] on its own thread. [label] names the project script it came from,
     * for the log. Called on the main thread.
     */
    fun runScript(source: String, label: String? = null) {
        val c = capturer ?: return
        val o = overlays ?: return
        val screen = ui ?: return
        if (scriptThread?.isAlive == true) return

        val icon = object : FloatingIcon {
            override fun covers(x: Int, y: Int): Boolean = ui?.bubbleCovers(x, y) ?: false
            override fun setAside(aside: Boolean) {
                ui?.setBubbleAside(aside)
            }

            override fun afterSettle(then: () -> Unit) {
                val u = ui
                if (u == null) then() else u.afterSettle(then)
            }

            override val touchLocked: Boolean get() = ui?.touchLocked ?: false

            override fun openLock(): Boolean = ui?.openLock() ?: false

            override fun lockTouchDone() {
                ui?.lockTouchDone()
            }

            override fun lockCaught(x: Int, y: Int, since: Long): Boolean = ui?.lockCaught(x, y, since) ?: false
        }
        val sender = TouchSender(icon)
        val stuck = NotRespondingWatch(
            this, c, ocr, sender, AppSettings.pressWait(this), AppSettings.blockNotifications(this),
        ) { line -> emit(line) }
        val host = AndroidHost(this, c, o, ocr, sender, AppSettings.captureMs(this), stuck) { line -> emit(line) }
        val rt = Interp(host)
        interp = rt
        watch?.stop()
        watch = stuck
        stuck.start()
        stopRequested = false
        emit(if (label == null) "▶ Run" else "▶ Run $label")
        if (AppSettings.blockNotifications(this)) {
            emit(getString(when (NotificationBlock.begin(this)) {
                NotificationBlock.Start.BLOCKED -> R.string.block_on_log
                NotificationBlock.Start.NO_ACCESS -> R.string.block_no_access_log
                NotificationBlock.Start.FAILED -> R.string.block_failed_log
            }))
        }
        Log.i(TAG, "running a script of ${source.length} characters")
        screen.onScriptStarting()
        scriptRunningNow = true
        updateMirror()
        // A script that reads text gets the text reader loaded while it starts (it is slow to load).
        if (READS_TEXT.containsMatchIn(source)) ocr.warmUp()
        updateNotification(true)

        val t = Thread(null, {
            var error: String? = null
            var finished = false
            try {
                val program = rt.compile(source)
                // Fold the console away and give the screen a moment to redraw before the script
                // looks at it or touches it.
                val folded = CountDownLatch(1)
                main.post {
                    ui?.onScriptStarted()
                    // Recording each run starts once the console is out of the way.
                    if (AppSettings.recordMode(this) == AppSettings.RECORD_RUNS) startRecording()
                    folded.countDown()
                }
                folded.await(2, TimeUnit.SECONDS)
                Thread.sleep(SETTLE_MS)
                finished = rt.run(program)
            } catch (e: ScriptError) {
                error = e.describe()
            } catch (e: StopSignal) {
                // stopped while still starting up
            } catch (e: InterruptedException) {
                // stopped while the console was folding away
            } catch (e: Throwable) {
                Log.e(TAG, "script thread failed", e)
                error = "Internal error: $e"
            }
            val result = error
            val done = finished
            main.post { onScriptEnded(rt, done, result) }
        }, "rpa-script", SCRIPT_STACK_BYTES)
        scriptThread = t
        t.start()
    }

    /** Script output goes to the console log, and to logcat (tag RpaScript) for `adb logcat` users. */
    private fun emit(line: String) {
        Log.i(SCRIPT_TAG, line)
        ui?.appendLog(line)
    }

    private fun onScriptEnded(rt: Interp, finished: Boolean, error: String?) {
        if (interp === rt) {
            interp = null
            scriptThread = null
            watch?.stop()
            watch = null
        }
        overlays?.removeAll()
        ui?.setBubbleAside(false)
        val message = when {
            error != null -> "✗ $error"
            finished -> "✓ " + (rt.stopMessage ?: "Script finished")
            else -> "■ " + (rt.stopMessage ?: "Script stopped")
        }
        emit(message)
        // (Not if another script has started meanwhile.)
        if (interp == null && NotificationBlock.end(this)) emit(getString(R.string.block_off_log))
        ui?.onScriptEnded(message, error != null)
        scriptRunningNow = false
        updateMirror()
        updateNotification(false)
        // A run's recording ends a moment after the script, to show how it left the screen.
        if (AppSettings.recordMode(this) == AppSettings.RECORD_RUNS && recording) {
            main.postDelayed(stopRunRecording, 800)
        }
    }

    fun stopScript() {
        val rt = interp ?: return
        stopRequested = true
        rt.stop()
        // Wakes the script if it is sleeping, waiting for a touch to finish, or reading text.
        scriptThread?.interrupt()
    }

    /** Opens Android's file picker for the console; the console steps aside until it closes. */
    fun pickTextFile(purpose: String, projectId: String, scriptId: String?, version: Int) {
        ui?.hideForPicker()
        try {
            startActivity(FilePickActivity.intent(this, purpose, projectId, scriptId, version))
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not open the file picker", e)
            ui?.onFileImported(Library.Imported(getString(R.string.no_file_picker), null))
        }
    }

    fun onBubbleLongPress() {
        if (interp != null) stopScript()
    }

    // ----- shutting down ----------------------------------------------------------------------------

    private fun onCaptureEnded() {
        if (capturer == null) return
        Toast.makeText(this, "Screen sharing ended — RPA Console closed", Toast.LENGTH_LONG).show()
        exit()
    }

    /** Stops everything and removes the floating windows. */
    fun exit() {
        shutdown()
    }

    private fun shutdown() {
        // The video is finished before the screen mirror it is drawn from goes away.
        stopRecording()
        capturer?.recorder = null
        isRunning = false
        if (instance === this) instance = null
        stopScript()
        watch?.stop()
        watch = null
        // The script's thread may still be finishing: Do Not Disturb is put back now all the same.
        NotificationBlock.end(this)
        NotificationText.end(this)
        ui?.destroy()
        ui = null
        overlays?.removeAll()
        overlays = null
        capturer?.release()
        capturer = null
        try {
            projection?.stop()
        } catch (_: RuntimeException) {
        }
        projection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ui?.onScreenChanged()
    }

    override fun onDestroy() {
        if (isRunning || projection != null) shutdown()
        ocr.close()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RpaConsole"
        private const val SCRIPT_TAG = "RpaScript"
        private const val CHANNEL = "console"
        private const val NOTIFICATION_ID = 1
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DATA = "data"
        const val ACTION_STOP_SCRIPT = "com.rpa.console.STOP_SCRIPT"
        const val ACTION_EXIT = "com.rpa.console.EXIT"

        /** Deeply recursive scripts need more room than a default thread stack. */
        private const val SCRIPT_STACK_BYTES = 16L * 1024 * 1024
        private const val SETTLE_MS = 250L

        /** Script text that reads text from the screen (Region.readAsString / readAsNumber / read). */
        private val READS_TEXT = Regex("""\b(readAsString|readAsNumber|readPlain)\b|\.read\s*\(""")

        /** True while the floating console is on screen. */
        @Volatile
        var isRunning = false
            private set

        @Volatile
        private var instance: ConsoleService? = null

        /** Puts [text] into the console's editor; when the console is not running it is just saved. */
        fun loadScript(context: Context, text: String) {
            val service = instance
            if (service?.ui != null) {
                service.ui?.setScript(text)
            } else {
                ScriptStore.save(context, text)
                Library.setLoaded(context, null)
            }
        }

        /** Brings the console back after its file picker closed; [result] is null when cancelled. */
        /** A file picked with "Import a .txt file": the console asks for its project. */
        fun filePicked(context: Context, picked: Library.Picked) {
            val ui = instance?.ui
            if (ui != null) {
                ui.onFilePicked(picked)
            } else {
                Toast.makeText(context, context.getString(R.string.import_no_console, picked.name), Toast.LENGTH_LONG).show()
            }
        }

        fun fileImported(context: Context, result: Library.Imported?) {
            val service = instance
            if (service?.ui != null) {
                service.ui?.onFileImported(result)
            } else if (result != null) {
                Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
            }
        }

        @Volatile
        private var pendingNote: String? = null

        /**
         * Shows [text] on the console's status line and in its log, not as a pop-up. When the console
         * is not on screen yet, it is shown when the console starts. Main thread.
         */
        fun note(text: String) {
            val ui = instance?.ui
            if (ui != null) ui.note(text) else pendingNote = text
        }

        /** Forgets a note kept for a console start that did not happen. */
        fun dropNote() {
            pendingNote = null
        }

        /** Puts a saved version of a project script into the console's editor. */
        fun loadFromLibrary(context: Context, version: Library.Loaded, code: String) {
            val service = instance
            if (service?.ui != null) {
                service.ui?.loadVersion(version, code)
            } else {
                ScriptStore.save(context, code)
                Library.setLoaded(context, version)
            }
        }

        /**
         * Describes the console's script when it has changes not saved in a project (so they would be
         * lost by loading another one), or returns null when there is nothing to lose.
         */
        fun unsavedLabel(context: Context): String? {
            instance?.ui?.flushDraft()
            val draft = ScriptStore.load(context)
            if (draft.isBlank()) return null
            val lib = Library.get(context)
            val loaded = Library.loaded(context) ?: return context.getString(R.string.unsaved_script)
            if (lib.code(loaded.ref, loaded.version) == draft) return null
            return Library.label(lib, loaded) ?: context.getString(R.string.unsaved_script)
        }

        fun startIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, ConsoleService::class.java).putExtra(EXTRA_CODE, resultCode).putExtra(EXTRA_DATA, data)

        fun exitIntent(context: Context): Intent =
            Intent(context, ConsoleService::class.java).setAction(ACTION_EXIT)
    }
}
