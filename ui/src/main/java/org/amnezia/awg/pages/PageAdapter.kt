/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.pages

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.LeadingMarginSpan
import android.text.style.TabStopSpan
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import org.amnezia.awg.R
import org.amnezia.awg.databinding.PageItemLineBinding
import org.amnezia.awg.databinding.PageItemQuestionBinding
import org.amnezia.awg.databinding.PageItemSectionBinding
import org.amnezia.awg.ui.setTextWithLinkLook
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.util.Locale

/** The rows of [PageActivity]; the sections of a page are drawn as one card. */
class PageAdapter(
    private val locale: Locale,
    private val onQuestion: (Int) -> Unit,
    private val onSupport: () -> Unit,
) : ListAdapter<PageRow, RecyclerView.ViewHolder>(Diff) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is PageRow.Updated, PageRow.Support -> TYPE_LINE
        is PageRow.Section -> TYPE_SECTION
        is PageRow.Question -> TYPE_QUESTION
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_SECTION -> SectionHolder(PageItemSectionBinding.inflate(inflater, parent, false))
            TYPE_QUESTION -> QuestionHolder(PageItemQuestionBinding.inflate(inflater, parent, false))
            else -> LineHolder(PageItemLineBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is PageRow.Updated -> (holder as LineHolder).bindUpdated(row)
            PageRow.Support -> (holder as LineHolder).bindSupport()
            is PageRow.Section -> (holder as SectionHolder).bind(row)
            is PageRow.Question -> (holder as QuestionHolder).bind(row)
        }
    }

    private inner class LineHolder(private val b: PageItemLineBinding) : RecyclerView.ViewHolder(b.root) {
        private val text = b.pageLineText

        fun bindUpdated(row: PageRow.Updated) {
            val date = DateTimeFormatter.ofPattern("d MMMM yyyy", locale).withDecimalStyle(DecimalStyle.of(locale))
                .format(Instant.ofEpochSecond(row.at).atZone(ZoneId.systemDefault()))
            text.text = text.context.getString(R.string.page_updated, date)
            text.setOnClickListener(null)
            text.isClickable = false
        }

        fun bindSupport() {
            val label = text.context.getString(R.string.page_faq_support_link)
            text.setTextWithLinkLook(text.context.getString(R.string.page_faq_support, label), label)
            text.setOnClickListener { onSupport() }
        }
    }

    private class SectionHolder(private val b: PageItemSectionBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(row: PageRow.Section) {
            b.root.setBackgroundResource(background(row.edge))
            val edge = b.root.resources.getDimensionPixelSize(R.dimen.page_card_padding)
            val gap = b.root.resources.getDimensionPixelSize(R.dimen.page_section_gap)
            val below = b.root.resources.getDimensionPixelSize(R.dimen.page_section_below)
            b.root.updatePadding(top = if (row.edge.first) edge else gap, bottom = below + if (row.edge.last) edge else gap)
            b.pageSectionTitle.text = row.title
            b.pageSectionText.text = format(b.root.context, row.text)
        }
    }

    private inner class QuestionHolder(private val b: PageItemQuestionBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(row: PageRow.Question) {
            b.root.setBackgroundResource(background(row.edge))
            // The touch and keyboard focus highlight in the shape of the card's corners.
            val highlight = MaterialColors.getColor(b.root, androidx.appcompat.R.attr.colorControlHighlight)
            val mask = AppCompatResources.getDrawable(b.root.context, background(row.edge))
            val side = b.pageQuestion.paddingStart
            b.pageQuestion.background = RippleDrawable(ColorStateList.valueOf(highlight), null, mask)
            // A new background brings its own padding.
            b.pageQuestion.setPaddingRelative(side, 0, side, 0)
            b.pageQuestionDivider.isVisible = !row.edge.first
            b.pageQuestionTitle.text = row.title
            b.pageQuestionChevron.rotation = if (row.open) 180f else 0f
            b.pageQuestionAnswer.isVisible = row.open
            b.pageQuestionAnswer.text = if (row.open) format(b.root.context, row.text) else null
            val state = if (row.open) R.string.vpn_location_expanded else R.string.vpn_location_collapsed
            ViewCompat.setStateDescription(b.pageQuestion, b.root.context.getString(state))
            b.pageQuestion.setOnClickListener { onQuestion(row.index) }
        }
    }

    private object Diff : DiffUtil.ItemCallback<PageRow>() {
        override fun areItemsTheSame(old: PageRow, new: PageRow): Boolean = when (old) {
            is PageRow.Updated -> new is PageRow.Updated
            is PageRow.Section -> new is PageRow.Section && new.index == old.index
            is PageRow.Question -> new is PageRow.Question && new.index == old.index
            PageRow.Support -> new is PageRow.Support
        }

        override fun areContentsTheSame(old: PageRow, new: PageRow): Boolean = old == new
    }

    private companion object {
        const val TYPE_LINE = 0
        const val TYPE_SECTION = 1
        const val TYPE_QUESTION = 2

        @DrawableRes
        fun background(edge: PageRow.Edge): Int = when {
            edge.first && edge.last -> R.drawable.split_tunnel_bg_row_single
            edge.first -> R.drawable.split_tunnel_bg_row_first
            edge.last -> R.drawable.split_tunnel_bg_row_last
            else -> R.drawable.split_tunnel_bg_row_middle
        }

        /** Bullets hang to the left of their text; `BulletSpan` draws a barely visible dot before Android 9. */
        fun format(context: Context, text: String): CharSequence {
            val indent = context.resources.getDimensionPixelSize(R.dimen.page_bullet_indent)
            val builder = SpannableStringBuilder()
            PageText.lines(text).forEachIndexed { index, line ->
                if (index > 0) builder.append('\n')
                val start = builder.length
                if (line.bullet) builder.append("•\t")
                builder.append(line.text)
                if (line.bullet) {
                    builder.setSpan(LeadingMarginSpan.Standard(0, indent), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(TabStopSpan.Standard(indent), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            return builder
        }
    }
}
