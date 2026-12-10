package com.rpa.console

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import com.rpa.console.adb.AdbKey
import com.rpa.console.adb.AdbPairing
import com.rpa.console.adb.AdbPorts
import com.rpa.console.adb.AdbShell
import com.rpa.console.adb.Cancellable
import com.rpa.console.adb.WrongPairingCode
import java.io.File
import java.io.IOException

/**
 * Runs the one-time setup of [WirelessSetup] from a notification: the user types the pairing code
 * (and, only when it cannot be found, a port) in the notification's reply field; RPA Console pairs,
 * connects to wireless debugging on 127.0.0.1 and gives itself the permission.
 *
 * A foreground service, so that it keeps watching for the ports while the user is in Settings.
 */
@RequiresApi(Build.VERSION_CODES.S)
class SetupService : Service() {
    private enum class Ask { CODE, PAIRING_PORT, CONNECT_PORT }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var ports: AdbPorts
    private lateinit var manager: NotificationManager

    private var ask = Ask.CODE
    private var working = false
    private var paired = false
    private var finished = false

    /** The code typed while the pairing port is asked for. */
    private var pendingCode = ""
    private var status = ""

    /** Pops the notification up again: something new is asked or went wrong. */
    private var alert = true

    /** Wireless debugging was off before the setup: it is switched off again when done. */
    private var wirelessWasOff = true

    private val idleStop = Runnable { finishSetup(null) }

    /** Counts the attempts: what an attempt reports after a newer one started (or it timed out) is dropped. */
    private var attempts = 0

    /** What the running attempt is doing, for the time-out message. */
    @Volatile
    private var step = ""

    /** The connection the running attempt waits on, broken off when it takes too long. */
    @Volatile
    private var running: Cancellable? = null

    private var lastShown = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.setup_channel), NotificationManager.IMPORTANCE_HIGH)
        )
        wirelessWasOff = Settings.Global.getInt(contentResolver, ADB_WIFI, 0) == 0
        paired = AppSettings.adbPaired(this)
        status = steps()
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            Log.w(TAG, "cannot show the setup notification", e)
        }
        ports = AdbPorts(this)
        ports.log = { log(it) }
        ports.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_REPLY -> onReply(RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString().orEmpty(), retry = false)
            ACTION_RETRY -> onReply("", retry = true)
            ACTION_CANCEL -> {
                finishSetup(null)
                return START_NOT_STICKY
            }
            else -> if (!working) {
                finished = false
                ask = Ask.CODE
                log("setup started: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}, " +
                    "developer options ${if (WirelessSetup.developerOptionsOn(this)) "on" else "off"}, " +
                    "wireless debugging ${if (Settings.Global.getInt(contentResolver, ADB_WIFI, 0) == 1) "on" else "off"}, " +
                    "paired before: $paired")
                setStatus(steps(), alert = true)
                log("waiting for the pairing code")
            }
        }
        main.removeCallbacks(idleStop)
        main.postDelayed(idleStop, IDLE_MS)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(idleStop)
        if (::ports.isInitialized) ports.stop()
        super.onDestroy()
    }

    private fun steps() = getString(if (WirelessSetup.developerOptionsOn(this)) R.string.setup_steps else R.string.setup_enable_developer)

    private fun onReply(text: String, retry: Boolean) {
        if (working || finished) {
            show() // a reply must always update the notification, or it keeps spinning
            return
        }
        val numbers = Regex("\\d+").findAll(text).map { it.value }.toList()
        val mode = ask
        var code = ""
        var port: Int? = null
        when (mode) {
            Ask.CODE -> {
                code = numbers.firstOrNull { it.length == 6 }.orEmpty()
                port = numbers.firstOrNull { it.length in 2..5 }?.toInt()
                if (code.isEmpty() && !(retry && paired)) {
                    log("typed \"${text.take(40)}\": no 6-digit code in it")
                    setStatus(getString(R.string.setup_need_code), alert = true)
                    return
                }
            }
            Ask.PAIRING_PORT, Ask.CONNECT_PORT -> {
                port = numbers.lastOrNull { it.length in 2..5 }?.toInt()
                if (port == null) {
                    log("typed \"${text.take(40)}\": no port in it")
                    setStatus(getString(if (mode == Ask.PAIRING_PORT) R.string.setup_ask_pairing_port else R.string.setup_ask_connect_port), alert = true)
                    return
                }
                if (mode == Ask.PAIRING_PORT) code = pendingCode
            }
        }
        log(
            when {
                retry -> "try again"
                mode == Ask.CODE -> "code typed" + (port?.let { " with port $it" } ?: "")
                else -> "port $port typed"
            }
        )
        working = true
        val attempt = ++attempts
        step = getString(R.string.setup_step_start)
        setStatus(getString(R.string.setup_working), alert = false)
        main.postDelayed({ timeOut(attempt) }, WORK_LIMIT_MS)
        Thread({
            val wake = try {
                getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rpa:setup").apply { acquire(WORK_LIMIT_MS) }
            } catch (e: Exception) {
                null
            }
            try {
                work(attempt, mode, code, port)
            } catch (t: Throwable) {
                log("the setup broke: $t")
                fail(attempt, getString(R.string.setup_failed, t.toString()))
            } finally {
                running = null
                try {
                    wake?.release()
                } catch (e: Exception) {
                    // released by its timeout
                }
            }
        }, "rpa-setup").start()
    }

    /** The attempt still runs after [WORK_LIMIT_MS]: break it off and say where it was. */
    private fun timeOut(attempt: Int) {
        if (!working || attempt != attempts) return
        log("no answer for ${WORK_LIMIT_MS / 1000} s while ${step}: breaking off")
        attempts++ // what the attempt still reports is out of date
        running?.cancel()
        working = false
        ask = Ask.CODE
        setStatus(getString(R.string.setup_timeout, step), alert = true)
    }

    /** Runs on a background thread: pair (unless done before), connect, grant, check. */
    private fun work(attempt: Int, mode: Ask, code: String, typedPort: Int?) {
        val key = AdbKey.load(File(filesDir, "adb/key"))
        val name = "rpa-console@" + Build.MODEL.replace(' ', '-')
        if (code.length == 6) {
            val candidates = if (typedPort != null) listOf(typedPort) else {
                waitFor({ ports.pairingPort }, 5000)
                ports.pairingPorts()
            }
            if (candidates.isEmpty()) {
                askFor(attempt, Ask.PAIRING_PORT, getString(R.string.setup_ask_pairing_port), code)
                return
            }
            var lastError: Exception? = null
            var done = false
            for (p in candidates) {
                step = getString(R.string.setup_step_pairing, p)
                log("pairing on port $p")
                update(attempt, getString(R.string.setup_pairing_on, p))
                try {
                    AdbPairing(p, code, key, name).also { running = it }.pair()
                    done = true
                    break
                } catch (e: WrongPairingCode) {
                    log("the phone did not take the code")
                    fail(attempt, getString(R.string.setup_wrong_code))
                    return
                } catch (e: Exception) {
                    log("pairing on port $p failed: $e")
                    lastError = e
                }
            }
            if (!done) {
                fail(attempt, getString(R.string.setup_no_pairing, lastError?.message ?: lastError?.javaClass?.simpleName ?: "?"))
                return
            }
            log("paired")
            AppSettings.setAdbPaired(this, true)
            main.post { paired = true }
        }
        val candidates = if (mode == Ask.CONNECT_PORT && typedPort != null) listOf(typedPort) else {
            waitFor({ ports.connectPort.takeIf { it > 0 } ?: propertyPort() }, 8000)
            (ports.connectPorts() + listOf(propertyPort()).filter { it > 0 }).distinct()
        }
        if (candidates.isEmpty()) {
            askFor(attempt, Ask.CONNECT_PORT, getString(R.string.setup_ask_connect_port), "")
            return
        }
        var out: String? = null
        var lastError: Exception? = null
        for (c in candidates) {
            step = getString(R.string.setup_step_connecting, c)
            log("connecting on port $c")
            update(attempt, getString(R.string.setup_connecting_on, c))
            try {
                out = AdbShell(c, key).also { running = it }.run(GRANT.format(packageName))
                break
            } catch (e: Exception) {
                log("connecting on port $c failed: $e")
                lastError = e
            }
        }
        if (out == null) {
            fail(attempt, getString(R.string.setup_no_connect, lastError?.message ?: lastError?.javaClass?.simpleName ?: "?"))
            return
        }
        if (!AutoTouch.permitted(this)) {
            log("grant refused: ${out.trim().take(300)}")
            val xiaomi = out.contains("SecurityException") || out.contains("GRANT_RUNTIME_PERMISSIONS")
            fail(attempt, if (xiaomi) getString(R.string.setup_refused_xiaomi) else getString(R.string.setup_refused, out.trim().take(200)))
            return
        }
        log("permission given")
        // Whatever happened meanwhile (even a time-out), the permission is there: say so.
        main.post {
            attempts++
            working = false
            AutoTouch.turnOn(this, byUser = true)
            if (wirelessWasOff) {
                // Now allowed: wireless debugging is not needed any more.
                try {
                    Settings.Global.putInt(contentResolver, ADB_WIFI, 0)
                    log("wireless debugging switched off again")
                } catch (e: SecurityException) {
                    // leave it on
                }
            }
            finishSetup(getString(if (wirelessWasOff) R.string.setup_done_off else R.string.setup_done))
        }
    }

    private fun log(line: String) = SetupLog.add(this, line)

    /** Shows [text] while [attempt] is still the current one. */
    private fun update(attempt: Int, text: String) = main.post {
        if (attempt == attempts) setStatus(text, alert = false)
    }

    private fun fail(attempt: Int, text: String) = main.post {
        if (attempt != attempts) return@post
        working = false
        ask = Ask.CODE
        setStatus(text, alert = true)
    }

    private fun askFor(attempt: Int, what: Ask, text: String, code: String) {
        log(if (what == Ask.CONNECT_PORT) "asks for the debugging port" else "asks for the pairing port")
        main.post {
            if (attempt != attempts) return@post
            working = false
            ask = what
            pendingCode = code
            setStatus(text, alert = true)
        }
    }

    private fun setStatus(text: String, alert: Boolean) {
        SetupLog.setStatus(this, text)
        status = text
        this.alert = alert
        show()
    }

    /** Updates the notification, at most every [MIN_UPDATE_MS]: Android drops updates that come too fast. */
    private fun show() {
        main.removeCallbacks(showNow)
        val wait = lastShown + MIN_UPDATE_MS - SystemClock.uptimeMillis()
        if (wait > 0) main.postDelayed(showNow, wait) else showNow.run()
    }

    private val showNow = Runnable {
        lastShown = SystemClock.uptimeMillis()
        try {
            manager.notify(NOTIFICATION_ID, notification())
        } catch (e: Exception) {
            Log.w(TAG, "cannot update the setup notification", e)
        }
    }

    /** Ends the setup: with [text], a last notification that can be swiped away; without, none. */
    private fun finishSetup(text: String?) {
        finished = true
        main.removeCallbacks(idleStop)
        if (::ports.isInitialized) ports.stop()
        if (text != null) {
            SetupLog.setStatus(this, text)
            stopForeground(STOP_FOREGROUND_DETACH)
            status = text
            alert = true
            show()
        } else {
            log("setup closed")
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    private fun notification(): Notification {
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), immutable)
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.setup_title))
            .setContentText(status)
            .setStyle(Notification.BigTextStyle().bigText(status))
            .setContentIntent(open)
            .setOnlyAlertOnce(!alert)
            .setOngoing(!finished)
            .setAutoCancel(finished)
        if (finished) {
            b.setTimeoutAfter(DONE_SHOWN_MS)
            return b.build()
        }
        if (!working) {
            // The reply field: needs a mutable PendingIntent, filled in with what was typed.
            val reply = PendingIntent.getService(
                this, 1, Intent(this, SetupService::class.java).setAction(ACTION_REPLY),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val code = ask == Ask.CODE
            val input = RemoteInput.Builder(KEY_REPLY)
                .setLabel(getString(if (code) R.string.setup_code_label else R.string.setup_port_label))
                .build()
            b.addAction(
                Notification.Action.Builder(null, getString(if (code) R.string.setup_enter_code else R.string.setup_enter_port), reply)
                    .addRemoteInput(input)
                    .build()
            )
            if (code && paired) {
                val retry = PendingIntent.getService(this, 2, Intent(this, SetupService::class.java).setAction(ACTION_RETRY), immutable)
                b.addAction(Notification.Action.Builder(null, getString(R.string.setup_try_again), retry).build())
            } else {
                val settings = PendingIntent.getActivity(this, 3, WirelessSetup.developerOptionsIntent(this), immutable)
                b.addAction(Notification.Action.Builder(null, getString(R.string.setup_open_settings), settings).build())
            }
        }
        val cancel = PendingIntent.getService(this, 4, Intent(this, SetupService::class.java).setAction(ACTION_CANCEL), immutable)
        b.addAction(Notification.Action.Builder(null, getString(R.string.setup_cancel), cancel).build())
        return b.build()
    }

    private fun waitFor(value: () -> Int, ms: Long): Int {
        val end = System.currentTimeMillis() + ms
        while (true) {
            val v = value()
            if (v > 0 || System.currentTimeMillis() >= end) return v
            Thread.sleep(200)
        }
    }

    /** The debugging port as adbd sets it, where Android lets apps read it. */
    private fun propertyPort(): Int = try {
        val p = Runtime.getRuntime().exec(arrayOf("getprop", "service.adb.tls.port"))
        p.inputStream.bufferedReader().readText().trim().toIntOrNull() ?: 0
    } catch (e: IOException) {
        0
    }

    companion object {
        const val ACTION_START = "com.rpa.console.setup.START"
        private const val ACTION_REPLY = "com.rpa.console.setup.REPLY"
        private const val ACTION_RETRY = "com.rpa.console.setup.RETRY"
        private const val ACTION_CANCEL = "com.rpa.console.setup.CANCEL"
        private const val KEY_REPLY = "reply"
        private const val CHANNEL = "rpa_setup"
        private const val NOTIFICATION_ID = 7
        private const val ADB_WIFI = "adb_wifi_enabled"
        private const val TAG = WirelessSetup.TAG
        private const val GRANT = "pm grant %s ${AutoTouch.PERMISSION}"
        private const val IDLE_MS = 15 * 60 * 1000L
        private const val DONE_SHOWN_MS = 10 * 60 * 1000L
        private const val WORK_LIMIT_MS = 45_000L
        private const val MIN_UPDATE_MS = 350L
    }
}
