package com.rpa.console

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Small builders for the screens and dialogs that are made in code, in the app's dark style. */
internal class Views(private val context: Context) {
    private val density = context.resources.displayMetrics.density

    fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    fun text(value: CharSequence, sizeSp: Float = 13f, color: Int = R.color.text_dim, bold: Boolean = false): TextView =
        TextView(context).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(context.getColor(color))
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    fun title(value: CharSequence) = text(value, 22f, R.color.text, bold = true)

    enum class Kind { PRIMARY, SECONDARY, DANGER }

    fun button(label: CharSequence, kind: Kind = Kind.SECONDARY, height: Int = 42, onClick: () -> Unit): Button =
        Button(context).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(if (kind == Kind.SECONDARY) context.getColor(R.color.text) else 0xFFFFFFFF.toInt())
            setBackgroundResource(
                when (kind) {
                    Kind.PRIMARY -> R.drawable.btn_primary
                    Kind.SECONDARY -> R.drawable.btn_secondary
                    Kind.DANGER -> R.drawable.btn_danger
                }
            )
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(16), 0, dp(16), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(height))
            setOnClickListener { onClick() }
        }

    fun row(vararg children: View, gap: Int = 10): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        children.forEachIndexed { i, c ->
            if (i > 0) (c.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )).also { it.marginStart = dp(gap); c.layoutParams = it }
            addView(c)
        }
    }

    fun column(padding: Int = 0): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
    }

    /** A rounded card that can be tapped (and held, if [onLongClick] is given). */
    fun card(onClick: (() -> Unit)?, onLongClick: (() -> Unit)? = null): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.card_bg)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .also { it.bottomMargin = dp(10) }
        if (onClick != null) {
            val a = context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
            foreground = a.getDrawable(0)
            a.recycle()
            setOnClickListener { onClick() }
        }
        if (onLongClick != null) setOnLongClickListener { onLongClick(); true }
    }

    fun space(heightDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(heightDp))
    }

    fun input(hint: String, value: String = "", multiLine: Boolean = false, mono: Boolean = false): EditText =
        EditText(context).apply {
            this.hint = hint
            setText(value)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (mono) 12f else 15f)
            if (mono) typeface = Typeface.MONOSPACE
            inputType = if (multiLine) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            }
            if (multiLine) {
                minLines = 4
                maxLines = 9
                gravity = Gravity.TOP or Gravity.START
                isVerticalScrollBarEnabled = true
            } else {
                isSingleLine = true
            }
        }

    fun dialog(): AlertDialog.Builder = AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)

    /** Wraps dialog content so it scrolls when the keyboard is up. */
    fun dialogBody(vararg children: View): ScrollView = ScrollView(context).apply {
        val col = column().apply { setPadding(dp(22), dp(8), dp(22), 0) }
        for (c in children) col.addView(c)
        addView(col)
    }

    fun label(value: CharSequence): TextView = text(value, 12f).apply { setPadding(0, dp(12), 0, dp(2)) }
}
