/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.InputFilter
import android.text.InputType
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import androidx.core.content.ContextCompat
import com.google.android.material.textfield.TextInputEditText
import org.amnezia.awg.R
import kotlin.math.min

/**
 * A one-time code field drawn as [LENGTH] separate boxes, one digit each.
 *
 * It is still one EditText underneath, so typing, deleting, pasting a whole code, the keyboard's
 * code suggestion, autofill (`emailOTPCode`) and TalkBack (which reads the digits) work as in a
 * plain field, and `TextInputLayout` around it still shows the error text. Only the drawing is
 * custom: the box that takes the next digit is outlined in the accent colour while focused, with
 * a blinking caret; every box is outlined in the error colour while [showError] is set. The caret
 * always stays at the end of the code.
 */
class OtpCodeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextInputEditText(context, attrs) {
    private val density = resources.displayMetrics.density
    private val gap = 8 * density
    private val maxBox = 56 * density
    private val corner = resources.getDimension(R.dimen.routevpn_corner_field)
    private val stroke = 1.5f * density
    private val box = RectF()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.routevpn_surface)
    }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
    }
    private val digit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 24 * resources.displayMetrics.scaledDensity
        typeface = Typeface.DEFAULT_BOLD
        color = ContextCompat.getColor(context, R.color.routevpn_text_primary)
    }
    private val caret = Paint().apply {
        color = ContextCompat.getColor(context, R.color.routevpn_accent)
        strokeWidth = 2 * density
    }
    private val idle = ContextCompat.getColor(context, R.color.routevpn_field_border)
    private val active = ContextCompat.getColor(context, R.color.routevpn_accent)
    private val error = ContextCompat.getColor(context, R.color.routevpn_error)

    private var caretOn = true
    private val blink = object : Runnable {
        override fun run() {
            caretOn = !caretOn
            invalidate()
            postDelayed(this, BLINK_MILLIS)
        }
    }

    /** Outlines every box in the error colour (the code was refused or is incomplete). */
    var showError = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    init {
        inputType = InputType.TYPE_CLASS_NUMBER
        filters = arrayOf(InputFilter.LengthFilter(LENGTH))
        maxLines = 1
        isCursorVisible = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        background = null
        isLongClickable = true
        minimumHeight = (maxBox + 2 * stroke).toInt()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = View.getDefaultSize(suggestedMinimumWidth, widthMeasureSpec)
        val size = boxSize(width)
        setMeasuredDimension(width, (size + 2 * stroke).toInt() + paddingTop + paddingBottom)
    }

    private fun boxSize(width: Int): Float =
        min(maxBox, (width - paddingLeft - paddingRight - gap * (LENGTH - 1)) / LENGTH)

    override fun onDraw(canvas: Canvas) {
        // A single-line EditText scrolls its canvas to keep the (hidden) text in view: undo that.
        canvas.save()
        canvas.translate(scrollX.toFloat(), scrollY.toFloat())
        drawBoxes(canvas)
        canvas.restore()
    }

    private fun drawBoxes(canvas: Canvas) {
        val code = text?.toString().orEmpty()
        val size = boxSize(width)
        val total = size * LENGTH + gap * (LENGTH - 1)
        var left = paddingLeft + (width - paddingLeft - paddingRight - total) / 2
        val top = paddingTop + stroke
        val next = min(code.length, LENGTH - 1)
        val textY = top + size / 2 - (digit.descent() + digit.ascent()) / 2
        for (i in 0 until LENGTH) {
            box.set(left, top, left + size, top + size)
            canvas.drawRoundRect(box, corner, corner, fill)
            outline.color = when {
                showError -> error
                isFocused && i == next -> active
                else -> idle
            }
            canvas.drawRoundRect(box, corner, corner, outline)
            if (i < code.length) {
                canvas.drawText(code, i, i + 1, box.centerX(), textY, digit)
            } else if (isFocused && i == code.length && caretOn) {
                val half = size * 0.22f
                canvas.drawLine(box.centerX(), box.centerY() - half, box.centerX(), box.centerY() + half, caret)
            }
            left += size + gap
        }
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        // Digits are only added or removed at the end, like the boxes show.
        val end = text?.length ?: 0
        if (selStart != end || selEnd != end) setSelection(end) else super.onSelectionChanged(selStart, selEnd)
    }

    override fun onTextChanged(text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int) {
        super.onTextChanged(text, start, lengthBefore, lengthAfter)
        restartBlink()
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        restartBlink()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        restartBlink()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(blink)
        super.onDetachedFromWindow()
    }

    private fun restartBlink() {
        // TextView's constructor sets the text before this class's fields exist.
        @Suppress("SENSELESS_COMPARISON")
        if (blink == null) return
        removeCallbacks(blink)
        caretOn = true
        invalidate()
        if (isFocused && isAttachedToWindow) postDelayed(blink, BLINK_MILLIS)
    }

    companion object {
        /** Digits in a RouteVPN one-time code. */
        const val LENGTH = 6
        private const val BLINK_MILLIS = 500L
    }
}
