package com.rpa.console

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.LinearLayout

/**
 * A bar of the console that moves the whole console when dragged. A tap still reaches the button
 * under the finger; once the finger moves further than a tap would, the bar takes over and drags.
 */
class DragBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    interface Listener {
        fun onDragStart()

        /** [dx], [dy]: how far the finger is from where it went down, in screen pixels. */
        fun onDrag(dx: Int, dy: Int)

        fun onDragEnd()
    }

    var listener: Listener? = null
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    private fun startIfMoved(e: MotionEvent): Boolean {
        if (!dragging && (Math.abs(e.rawX - downX) > slop || Math.abs(e.rawY - downY) > slop)) {
            dragging = true
            listener?.onDragStart()
        }
        return dragging
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX
                downY = e.rawY
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> return startIfMoved(e)
        }
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // A press on an empty part of the bar.
                downX = e.rawX
                downY = e.rawY
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> if (startIfMoved(e)) {
                listener?.onDrag((e.rawX - downX).toInt(), (e.rawY - downY).toInt())
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                listener?.onDragEnd()
            }
        }
        return true
    }
}
