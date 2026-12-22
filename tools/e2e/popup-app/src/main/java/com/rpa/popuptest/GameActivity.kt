package com.rpa.popuptest

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/**
 * A picture that never stands still, like a game's, and on request a window over it:
 *
 *     am start -n com.rpa.popuptest/.GameActivity --es popup battery
 *
 * battery: the low battery window of a Xiaomi phone, in its colours and proportions; deaf: the same,
 * but its buttons take no touches; single: one with a single blue button; stock: a plain Android
 * message; own: a window of the game itself. What is touched goes to the log (tag RpaPopupTest).
 *
 *     am start -n com.rpa.popuptest/.GameActivity --es note words
 *
 * posts an ordinary notification that says so.
 */
class GameActivity : Activity() {
    private var dialog: Dialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(Game())
        show(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        show(intent)
    }

    private fun note(what: String) {
        Log.i("RpaPopupTest", what)
    }

    private inner class Game : View(this@GameActivity) {
        private val paint = Paint()

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.rgb(190, 214, 240))
            paint.color = Color.rgb(214, 190, 240)
            canvas.drawRect(0f, height * 0.45f, width.toFloat(), height.toFloat(), paint)
            paint.color = Color.rgb(200, 40, 130)
            canvas.drawCircle(width * ((System.nanoTime() / 1_000_000L % 3000L) / 3000f), height * 0.2f, width * 0.05f, paint)
            // The game's own blue button, as on its pause screen.
            paint.color = Color.rgb(60, 60, 200)
            canvas.drawRoundRect(width * 0.2f, height * 0.62f, width * 0.8f, height * 0.68f, 40f, 40f, paint)
            // Often enough never to stand still; more would only keep a slow emulator from its work.
            postInvalidateDelayed(150)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) note("GAME tap")
            return true
        }
    }

    private fun show(intent: Intent) {
        // Not noted as closed: it only makes room for the next one.
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        dialog = null
        intent.getStringExtra("note")?.let { postNote(it) }
        val kind = intent.getStringExtra("popup") ?: return
        val d = when (kind) {
            "stock" -> AlertDialog.Builder(this)
                .setTitle("Turn on Battery Saver?")
                .setMessage("Battery Saver limits some features to make the battery last longer.")
                .setNegativeButton("No thanks") { _, _ -> note("PRESSED No thanks") }
                .setPositiveButton("Turn on") { _, _ -> note("PRESSED Turn on") }
                .create()
            "own" -> sheet("Round over", "You were second of five.", Color.rgb(209, 64, 143), "Leave", "Play again", true)
            "single" -> sheet("Charging paused", "The phone is too warm.", BLUE, null, "Got it", true)
            else -> sheet(
                "Less than 10% of battery remaining", "Turn on Battery saver to add 3 hours 29 minutes.", BLUE,
                "Got it", "Battery saver", kind != "deaf",
            )
        }
        d.setCanceledOnTouchOutside(false)
        d.setOnDismissListener { note("CLOSED $kind") }
        dialog = d
        d.show()
        note("OPEN $kind")
    }

    private fun postNote(words: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("notes", "Notes", NotificationManager.IMPORTANCE_DEFAULT))
        nm.notify(1, Notification.Builder(this, "notes").setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("Note").setContentText(words).build())
        note("NOTE posted")
    }

    /** A card at the bottom of the screen with one or two buttons, measured on a Redmi Note 15. */
    private fun sheet(title: String, text: String, action: Int, left: String?, right: String, answers: Boolean): Dialog {
        val real = android.graphics.Point().also { @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealSize(it) }
        val w = real.x
        fun part(px: Int) = px * w / 1080
        val card = FrameLayout(this)
        card.background = round(Color.WHITE, part(90))
        card.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) note("CARD tap")
            true
        }
        fun label(s: String, y: Int, size: Int, color: Int) = TextView(this).also {
            it.text = s
            it.setTextColor(color)
            it.setTextSize(TypedValue.COMPLEX_UNIT_PX, part(size).toFloat())
            card.addView(it, FrameLayout.LayoutParams(part(850), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = part(100)
                topMargin = part(y)
            })
        }
        label(title, 400, 48, Color.BLACK)
        label(text, 505, 42, Color.DKGRAY)
        fun button(s: String, x: Int, width: Int, back: Int, fore: Int) = TextView(this).also {
            it.text = s
            it.gravity = Gravity.CENTER
            it.setTextColor(fore)
            it.setTextSize(TypedValue.COMPLEX_UNIT_PX, part(46).toFloat())
            it.background = round(back, part(45))
            if (answers) {
                it.setOnClickListener {
                    note("PRESSED $s")
                    dialog?.dismiss()
                }
            }
            card.addView(it, FrameLayout.LayoutParams(part(width), part(137)).apply {
                leftMargin = part(x)
                topMargin = part(665)
            })
        }
        if (left != null) {
            button(left, 66, 425, Color.rgb(240, 240, 240), Color.BLACK)
            button(right, 524, 425, action, Color.WHITE)
        } else {
            button(right, 66, 883, action, Color.WHITE)
        }
        val d = Dialog(this, android.R.style.Theme_Material_Light_Dialog)
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        d.setContentView(card, ViewGroup.LayoutParams(part(1015), part(868)))
        d.window!!.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(part(1015), part(868))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply {
                dimAmount = 0.3f
                y = part(30)
            }
        }
        return d
    }

    private fun round(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private companion object {
        val BLUE = Color.rgb(52, 130, 255)
    }
}
