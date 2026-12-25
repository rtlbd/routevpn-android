/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import org.amnezia.awg.R

/** A word of a sentence that opens something. */
class TextLink(val label: String, val onClick: () -> Unit)

/** Shows [sentence] with each of [links] as a link of its own (each label must be in it). */
fun TextView.setTextWithLinks(sentence: String, links: List<TextLink>) {
    val text = SpannableString(sentence)
    val color = ContextCompat.getColor(context, R.color.routevpn_link)
    for (link in links) {
        val start = sentence.indexOf(link.label)
        if (start < 0) continue
        val span = object : ClickableSpan() {
            override fun onClick(widget: View) = link.onClick()

            override fun updateDrawState(paint: TextPaint) {
                paint.color = color
                paint.isFakeBoldText = true
            }
        }
        text.setSpan(span, start, start + link.label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    this.text = text
    movementMethod = LinkMovementMethod.getInstance()
    ViewCompat.enableAccessibleClickableSpanSupport(this)
}

/** Shows [sentence] with [label] drawn as a link; for a line that opens one thing wherever it is tapped. */
fun TextView.setTextWithLinkLook(sentence: String, label: String) {
    val text = SpannableString(sentence)
    val start = sentence.indexOf(label)
    if (start >= 0) {
        val end = start + label.length
        text.setSpan(ForegroundColorSpan(ContextCompat.getColor(context, R.color.routevpn_link)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    this.text = text
}
