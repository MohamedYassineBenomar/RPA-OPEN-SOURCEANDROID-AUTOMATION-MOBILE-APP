package com.rpa.console

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.rpa.console.adb.AdbKey
import com.rpa.console.adb.AdbPairing
import com.rpa.console.adb.AdbPorts
import com.rpa.console.adb.AdbShell
import com.rpa.console.adb.WrongPairingCode
import java.io.File
import java.io.IOException

/**
 * The one-time setup that lets Touch control switch itself back on ([AutoTouch]), done on the phone
 * itself, without a computer: RPA Console pairs with Android's wireless debugging (Android 11+, here
 * 12+) like `adb pair` does, then runs `pm grant … WRITE_SECURE_SETTINGS` on itself through it.
 *
 * A small box floats at the top of the screen over the Settings app: the user switches on wireless
 * debugging, opens "Pair device with pairing code" and types the code shown into the box.
 */
object WirelessSetup {
    /** Pairing from the phone itself needs Android 12 (see [AdbPairing]). */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    private var panel: Panel? = null

    /** Shows the setup box and opens Developer options at Wireless debugging. */
    fun start(context: Context) {
        if (!supported) return
        val app = context.applicationContext
        if (!Settings.canDrawOverlays(app)) {
            Toast.makeText(app, R.string.setup_needs_overlay, Toast.LENGTH_LONG).show()
            Permissions.openOverlaySettings(context)
            return
        }
        (panel ?: Panel(app).also { panel = it }).show()
        openDeveloperOptions(context)
    }

    /** Developer options, scrolled to Wireless debugging; About phone when they are not switched on yet. */
    fun openDeveloperOptions(context: Context) {
        val on = Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        val intent = if (on) {
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
        } else {
            Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
        }
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            try {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e2: Exception) {
                Log.w(TAG, "cannot open the settings", e2)
            }
        }
    }

    private const val TAG = "RpaSetup"
    private const val GRANT = "pm grant %s ${AutoTouch.PERMISSION}"

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    private class Panel(private val context: Context) {
        private val ui = Views(context)
        private val wm = context.getSystemService(WindowManager::class.java)
        private val main = Handler(Looper.getMainLooper())
        private val ports = AdbPorts(context)
        private var shown = false
        private var working = false
        private var paired = false
        private var askingConnectPort = false

        /** Wireless debugging was off before the setup: it is switched off again when done. */
        private var wirelessWasOff = true

        private val status: TextView = ui.text("", 12f, R.color.text).apply { id = R.id.setupStatus }
        private val code: EditText = ui.input(context.getString(R.string.setup_code_hint)).apply {
            id = R.id.setupCode
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(context.getColor(R.color.text))
            setHintTextColor(context.getColor(R.color.text_dim))
            textSize = 20f
            letterSpacing = 0.2f
            layoutParams = LinearLayout.LayoutParams(0, ui.dp(48), 1f)
        }
        private val port: EditText = ui.input(context.getString(R.string.setup_port_hint)).apply {
            id = R.id.setupPort
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(context.getColor(R.color.text))
            setHintTextColor(context.getColor(R.color.text_dim))
            visibility = View.GONE
        }
        private val pair: Button = ui.button(context.getString(R.string.setup_pair), Views.Kind.PRIMARY, 48) { onPair() }
            .apply { id = R.id.setupPair }
        private val root: LinearLayout = ui.column(10).apply {
            setBackgroundResource(R.drawable.card_bg)
            val title = ui.text(context.getString(R.string.setup_title), 14f, R.color.text, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val settings = ui.button(context.getString(R.string.setup_open_settings), height = 36) {
                openDeveloperOptions(context)
            }
            val close = ui.button("✕", height = 36) { dismiss() }.apply { id = R.id.setupClose }
            addView(ui.row(title, settings, close, gap = 6))
            addView(ui.space(6))
            addView(ui.row(code, pair, gap = 8))
            addView(port)
            addView(ui.space(6))
            addView(status)
            // Tapping the box lets it take the keyboard; a tap elsewhere gives it back to Settings.
            setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) setFocusable(false)
                false
            }
        }
        private val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP
            y = ui.dp(28)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            title = "RPA Console setup"
        }

        init {
            val focusOnTouch = View.OnTouchListener { v, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    setFocusable(true)
                    v.requestFocus()
                    main.postDelayed({
                        context.getSystemService(InputMethodManager::class.java).showSoftInput(v, 0)
                    }, 150)
                }
                false
            }
            code.setOnTouchListener(focusOnTouch)
            port.setOnTouchListener(focusOnTouch)
            ports.onChange = { main.post { refresh() } }
        }

        fun show() {
            if (!shown) {
                wirelessWasOff = Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 0
                paired = AppSettings.adbPaired(context)
                try {
                    wm.addView(root, lp)
                    shown = true
                } catch (e: Exception) {
                    Log.w(TAG, "cannot show the setup box", e)
                    return
                }
                ports.start()
            }
            val developer = Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
            setStatus(context.getString(if (developer) R.string.setup_steps else R.string.setup_enable_developer), false)
            refresh()
        }

        fun dismiss() {
            if (!shown) return
            shown = false
            ports.stop()
            hideKeyboard()
            try {
                wm.removeView(root)
            } catch (e: Exception) {
                // already gone
            }
            panel = null
        }

        private fun setFocusable(on: Boolean) {
            val flags = if (on) lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            else lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            if (flags == lp.flags || !shown) return
            if (!on) hideKeyboard()
            lp.flags = flags
            try {
                wm.updateViewLayout(root, lp)
            } catch (e: Exception) {
                // gone
            }
        }

        private fun hideKeyboard() {
            context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
        }

        private fun refresh() {
            pair.isEnabled = !working
            pair.alpha = if (working) 0.5f else 1f
            pair.text = context.getString(if (paired && code.text.isEmpty()) R.string.setup_continue else R.string.setup_pair)
        }

        private fun setStatus(text: String, error: Boolean) {
            status.text = text
            status.setTextColor(context.getColor(if (error) R.color.amber else R.color.text))
        }

        private fun onPair() {
            if (working) return
            val typed = code.text.toString().filter { it.isDigit() }
            val typedPort = port.text.toString().toIntOrNull()
            if (!paired && typed.length != 6) {
                setStatus(context.getString(R.string.setup_need_code), true)
                return
            }
            setFocusable(false)
            working = true
            refresh()
            setStatus(context.getString(R.string.setup_working), false)
            Thread({ work(typed, typedPort) }, "rpa-setup").start()
        }

        /** Runs on a background thread: pair (unless done), connect, grant, check. */
        private fun work(typed: String, typedPort: Int?) {
            val key = try {
                AdbKey.load(File(context.filesDir, "adb/key"))
            } catch (e: Exception) {
                done(context.getString(R.string.setup_failed, e.message ?: e.javaClass.simpleName), error = true)
                return
            }
            val name = "rpa-console@" + Build.MODEL.replace(' ', '-')
            if (typed.length == 6 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val p = if (!askingConnectPort && typedPort != null) typedPort else waitFor({ ports.pairingPort }, 4000)
                if (p <= 0) {
                    askPort(context.getString(R.string.setup_ask_pairing_port), connect = false)
                    return
                }
                try {
                    AdbPairing(p, typed, key, name).pair()
                    paired = true
                    AppSettings.setAdbPaired(context, true)
                    Log.i(TAG, "paired")
                } catch (e: WrongPairingCode) {
                    done(context.getString(R.string.setup_wrong_code), error = true)
                    return
                } catch (e: Exception) {
                    Log.w(TAG, "pairing failed", e)
                    done(context.getString(R.string.setup_no_pairing, e.message ?: e.javaClass.simpleName), error = true)
                    return
                }
                main.post { code.setText("") }
            }
            val c = if (askingConnectPort && typedPort != null) typedPort else waitFor({ ports.connectPort.takeIf { it > 0 } ?: propertyPort() }, 8000)
            if (c <= 0) {
                askPort(context.getString(R.string.setup_ask_connect_port), connect = true)
                return
            }
            val out = try {
                AdbShell(c, key).run(GRANT.format(context.packageName))
            } catch (e: Exception) {
                Log.w(TAG, "connecting failed", e)
                done(context.getString(R.string.setup_no_connect, e.message ?: e.javaClass.simpleName), error = true)
                return
            }
            if (!AutoTouch.permitted(context)) {
                Log.w(TAG, "grant refused: $out")
                val xiaomi = out.contains("SecurityException") || out.contains("GRANT_RUNTIME_PERMISSIONS")
                done(
                    if (xiaomi) context.getString(R.string.setup_refused_xiaomi)
                    else context.getString(R.string.setup_refused, out.trim().take(200)),
                    error = true,
                )
                return
            }
            Log.i(TAG, "permission given")
            main.post {
                AutoTouch.turnOn(context, byUser = true)
                if (wirelessWasOff) {
                    // Now allowed: wireless debugging is not needed any more.
                    try {
                        Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 0)
                    } catch (e: SecurityException) {
                        // leave it on
                    }
                }
            }
            done(context.getString(if (wirelessWasOff) R.string.setup_done_off else R.string.setup_done), error = false, finished = true)
        }

        private fun askPort(text: String, connect: Boolean) {
            Log.i(TAG, if (connect) "asks for the debugging port" else "asks for the pairing port")
            main.post {
                askingConnectPort = connect
                port.setText("")
                port.visibility = View.VISIBLE
                // Ready to type in.
                setFocusable(true)
                port.requestFocus()
                main.postDelayed({ context.getSystemService(InputMethodManager::class.java).showSoftInput(port, 0) }, 150)
            }
            done(text, error = true)
        }

        private fun done(text: String, error: Boolean, finished: Boolean = false) {
            Log.i(TAG, "status: $text")
            main.post {
                working = false
                setStatus(text, error)
                if (finished) {
                    code.visibility = View.GONE
                    port.visibility = View.GONE
                    pair.text = context.getString(R.string.setup_close)
                    pair.setOnClickListener { dismiss() }
                    pair.isEnabled = true
                    pair.alpha = 1f
                    ports.stop()
                } else {
                    refresh()
                }
            }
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
    }
}
