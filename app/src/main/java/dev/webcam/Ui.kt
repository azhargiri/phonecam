package dev.webcam

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.widget.Button

/** Colors and shapes shared by the settings sheet and the on-screen overlay. */
object Ui {
    val LABEL = 0xFF9AA4B2.toInt()
    val VALUE = 0xFFFFFFFF.toInt()
    val ACCENT = 0xFF7CC4FF.toInt()
    val GOOD = 0xFF6FD98C.toInt()
    val WARN = 0xFFFFB4A2.toInt()
    val CARD = 0xFF2A303A.toInt()
    val SHEET = 0xFF171B21.toInt()
    val OVERLAY = 0x99000000.toInt()

    fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    fun oval(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }
}

/** A soft rounded row. Text written as "Name: value" shows the name dimmed and the value bold. */
class SettingButton(context: Context) : Button(context) {
    init {
        val density = context.resources.displayMetrics.density
        isAllCaps = false
        stateListAnimator = null
        textSize = 15f
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        minHeight = (52 * density).toInt()
        minimumHeight = (52 * density).toInt()
        setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
        background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), Ui.rounded(Ui.CARD, (14 * density).toInt()), null)
    }

    override fun setText(text: CharSequence?, type: BufferType?) {
        val s = text?.toString().orEmpty()
        val split = s.indexOf(": ")
        if (split < 0) {
            super.setText(text, type)
            return
        }
        val value = s.substring(split + 2)
        val color = when (value) {
            "Running" -> Ui.GOOD
            "Stopped" -> Ui.WARN
            else -> Ui.VALUE
        }
        val styled = SpannableString(s).apply {
            setSpan(ForegroundColorSpan(Ui.LABEL), 0, split + 1, 0)
            setSpan(ForegroundColorSpan(color), split + 2, s.length, 0)
            setSpan(StyleSpan(Typeface.BOLD), split + 2, s.length, 0)
        }
        super.setText(styled, BufferType.SPANNABLE)
    }
}
