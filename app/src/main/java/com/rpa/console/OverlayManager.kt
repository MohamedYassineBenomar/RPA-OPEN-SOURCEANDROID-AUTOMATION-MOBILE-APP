package com.rpa.console

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Html
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.rpa.engine.Overlay
import com.rpa.engine.OverlaySpec
import java.util.concurrent.atomic.AtomicBoolean

/** Draws what scripts put on screen: `OnScreenText` labels and `Region.highlight()` outlines. */
class OverlayManager(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    // Touched on the main thread only.
    private val views = ArrayList<View>()
    private val highlights = ArrayList<View>()

    /**
     * Since Android 12 a touch is not allowed to pass through another app's opaque overlay, so
     * see-through (non-clickable) overlays are drawn slightly translucent.
     */
    private val passThroughAlpha: Float = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch
    } else 1f

    fun newOverlay(): Overlay = TextOverlay()

    private fun baseParams(w: Int, h: Int, x: Int, y: Int, touchable: Boolean): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val lp = WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT,
        )
        // Script coordinates are absolute screen pixels, so lay out against the whole display,
        // ignoring status bar, navigation bar and cutouts.
        lp.gravity = Gravity.TOP or Gravity.LEFT
        lp.x = x
        lp.y = y
        if (Build.VERSION.SDK_INT >= 30) {
            lp.fitInsetsTypes = 0
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (!touchable) lp.alpha = passThroughAlpha
        return lp
    }

    private inner class TextOverlay : Overlay {
        private val clicked = AtomicBoolean(false)
        @Volatile private var pending: OverlaySpec? = null
        private var view: TextView? = null
        private var removed = false

        /** What the label shows now (main thread): an update that changes nothing is skipped. */
        private var shown: OverlaySpec? = null

        override fun apply(spec: OverlaySpec) {
            pending = spec
            main.post { applyPending() }
        }

        private fun applyPending() {
            val spec = pending ?: return
            pending = null
            if (removed) return
            val old = shown
            if (spec == old) return
            try {
                var v = view
                val touchable = spec.clickable && !spec.hidden
                val fresh = v == null
                if (v == null) {
                    v = TextView(context)
                    v.includeFontPadding = false
                    val pad = (3 * density).toInt()
                    v.setPadding(pad, pad, pad, pad)
                    v.gravity = Gravity.CENTER
                    v.setOnClickListener { clicked.set(true) }
                    view = v
                }
                // Only what changed is set: a label updated in a loop then costs next to nothing.
                v.isClickable = touchable
                if (old == null || spec.text != old.text) {
                    v.text = if (spec.text.indexOf('<') >= 0 && spec.text.indexOf('>') > 0) {
                        Html.fromHtml(spec.text, Html.FROM_HTML_MODE_COMPACT)
                    } else spec.text
                }
                if (old == null || spec.textSizeDp != old.textSizeDp) v.setTextSize(TypedValue.COMPLEX_UNIT_DIP, spec.textSizeDp)
                if (old == null || spec.textColor != old.textColor) v.setTextColor(spec.textColor)
                if (old == null || spec.backgroundColor != old.backgroundColor) v.setBackgroundColor(spec.backgroundColor)
                v.visibility = if (spec.hidden) View.INVISIBLE else View.VISIBLE
                val placed = old != null && old.x == spec.x && old.y == spec.y && old.w == spec.w && old.h == spec.h &&
                    (old.clickable && !old.hidden) == touchable
                if (fresh || !placed) {
                    val lp = baseParams(
                        if (spec.w < 0) WindowManager.LayoutParams.WRAP_CONTENT else spec.w,
                        if (spec.h < 0) WindowManager.LayoutParams.WRAP_CONTENT else spec.h,
                        spec.x, spec.y, touchable,
                    )
                    if (fresh) {
                        wm.addView(v, lp)
                        views.add(v)
                    } else {
                        wm.updateViewLayout(v, lp)
                    }
                }
                shown = spec
            } catch (e: RuntimeException) {
                Log.w(TAG, "could not show on-screen text", e)
            }
        }

        override fun remove() {
            main.post {
                removed = true
                view?.let { detach(it) }
                view = null
            }
        }

        override fun takeClick(): Boolean = clicked.getAndSet(false)
    }

    private fun detach(v: View) {
        views.remove(v)
        highlights.remove(v)
        try {
            wm.removeViewImmediate(v)
        } catch (_: RuntimeException) {
        }
    }

    fun highlight(x: Int, y: Int, w: Int, h: Int, argb: Int, strokeWidth: Int) {
        main.post {
            try {
                val stroke = Math.max(1, strokeWidth)
                val v = OutlineView(context, argb, stroke.toFloat())
                val lp = baseParams(w + 2 * stroke, h + 2 * stroke, x - stroke, y - stroke, false)
                wm.addView(v, lp)
                views.add(v)
                highlights.add(v)
            } catch (e: RuntimeException) {
                Log.w(TAG, "could not draw highlight", e)
            }
        }
    }

    fun highlightOff() {
        main.post { for (v in ArrayList(highlights)) detach(v) }
    }

    /** Removes everything scripts have drawn. */
    fun removeAll() {
        main.post { for (v in ArrayList(views)) detach(v) }
    }

    private class OutlineView(context: Context, color: Int, private val stroke: Float) : View(context) {
        private val paint = Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            this.color = color
        }

        override fun onDraw(canvas: Canvas) {
            val half = stroke / 2
            canvas.drawRect(half, half, width - half, height - half, paint)
        }
    }

    private companion object {
        const val TAG = "RpaOverlay"
    }
}
