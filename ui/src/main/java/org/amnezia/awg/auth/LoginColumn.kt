/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/**
 * The login screen's column, with exactly three children: what is at the top (the notice), the form
 * (logo to "Sign up"), and what is at the bottom (the banner and the version).
 *
 * The form sits a little above the middle and stays there when a notice or a banner appears; it
 * moves only when it would touch one ([formTop]). When the three do not fit, they follow each other
 * and the ScrollView around this (with `fillViewport`) scrolls.
 */
class LoginColumn @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val any = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var height = paddingTop + paddingBottom
        for (i in 0 until childCount) {
            measureChild(getChildAt(i), widthMeasureSpec, any)
            height += getChildAt(i).measuredHeight
        }
        setMeasuredDimension(
            getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(maxOf(height, suggestedMinimumHeight), heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val (header, form, footer) = Triple(getChildAt(0), getChildAt(1), getChildAt(2))
        val room = bottom - top - paddingTop - paddingBottom
        val formTop = paddingTop + formTop(room, header.measuredHeight, form.measuredHeight, footer.measuredHeight)
        place(header, paddingTop)
        place(form, formTop)
        place(footer, maxOf(formTop + form.measuredHeight, paddingTop + room - footer.measuredHeight))
    }

    private fun place(child: View, top: Int) =
        child.layout(paddingLeft, top, paddingLeft + child.measuredWidth, top + child.measuredHeight)

    // A margin would be ignored: the children use padding.
    override fun generateLayoutParams(attrs: AttributeSet): LayoutParams = LayoutParams(context, attrs)

    companion object {
        /** Share of the free height above the form. */
        private const val ABOVE = 0.44f

        /** Where the form starts in [room]: at its resting place, clear of [header] and [footer]. */
        internal fun formTop(room: Int, header: Int, form: Int, footer: Int): Int {
            val resting = ((room - form) * ABOVE).toInt()
            return maxOf(header, minOf(resting, room - form - footer))
        }
    }
}
