/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.pages

import org.amnezia.awg.account.api.ApiResult
import java.util.Locale

/** What the page screen shows. */
sealed interface PageScreen {
    data object Loading : PageScreen

    /** No copy on the phone and none could be loaded. */
    data class Failed(val result: ApiResult<*>) : PageScreen

    data class Rows(val rows: List<PageRow>) : PageScreen

    companion object {
        /**
         * @param failure the last failed load, null while one runs; only counts without [content].
         * @param open positions of the open questions (FAQ).
         * @param support true with a support link: the FAQ then ends with a line that leads there.
         */
        fun of(page: AppPage, content: PageContent?, failure: ApiResult<*>?, open: Set<Int>, support: Boolean, locale: Locale): PageScreen = when {
            content != null -> Rows(rows(page, content, open, support, locale))
            failure != null -> Failed(failure)
            else -> Loading
        }

        private fun rows(page: AppPage, content: PageContent, open: Set<Int>, support: Boolean, locale: Locale): List<PageRow> = buildList {
            val faq = page == AppPage.FAQ
            if (!faq && content.updatedAt != null) add(PageRow.Updated(content.updatedAt))
            val last = content.sections.lastIndex
            content.sections.forEachIndexed { index, section ->
                val title = section.title.get(locale).orEmpty()
                val text = section.text.get(locale).orEmpty()
                val edge = PageRow.Edge(first = index == 0, last = index == last)
                add(if (faq) PageRow.Question(index, title, text, index in open, edge) else PageRow.Section(index, title, text, edge))
            }
            if (faq && support) add(PageRow.Support)
        }
    }
}

/** One row of the page's list; sections and questions together look like one card ([Edge]). */
sealed interface PageRow {
    /** Whether the row is the top or the bottom of the card. */
    data class Edge(val first: Boolean, val last: Boolean)

    /** "Last updated", [at] in epoch seconds. */
    data class Updated(val at: Long) : PageRow

    data class Section(val index: Int, val title: String, val text: String, val edge: Edge) : PageRow

    data class Question(val index: Int, val title: String, val text: String, val open: Boolean, val edge: Edge) : PageRow

    data object Support : PageRow
}
