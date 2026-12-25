/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.pages

import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.appinfo.LocalText
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.util.Locale

class PageScreenTest {
    private val bengali = Locale.forLanguageTag("bn")
    private val content = PageContent(
        1, 100L,
        listOf(
            PageSection(LocalText("Q1", "প্র১"), LocalText("A1", "উ১")),
            PageSection(LocalText("Q2", null), LocalText(null, "উ২")),
        ),
    )
    private val offline = ApiResult.NetworkError(IOException("offline"))

    private fun rows(page: AppPage, open: Set<Int> = emptySet(), support: Boolean = true, locale: Locale = bengali) =
        (PageScreen.of(page, content, null, open, support, locale) as PageScreen.Rows).rows

    @Test
    fun faqListsQuestionsAndEndsWithSupport() {
        assertEquals(
            listOf(
                PageRow.Question(0, "প্র১", "উ১", open = true, PageRow.Edge(first = true, last = false)),
                PageRow.Question(1, "Q2", "উ২", open = false, PageRow.Edge(first = false, last = true)),
                PageRow.Support,
            ),
            rows(AppPage.FAQ, open = setOf(0)),
        )
        assertEquals(2, rows(AppPage.FAQ, support = false).size)
    }

    @Test
    fun legalPagesStartWithTheDateAndHaveNoSupportLine() {
        for (page in listOf(AppPage.PRIVACY, AppPage.TERMS)) {
            assertEquals(
                listOf(
                    PageRow.Updated(100L),
                    PageRow.Section(0, "Q1", "A1", PageRow.Edge(first = true, last = false)),
                    PageRow.Section(1, "Q2", "উ২", PageRow.Edge(first = false, last = true)),
                ),
                rows(page, locale = Locale.ENGLISH),
            )
        }
    }

    @Test
    fun aStoredCopyHidesAFailedRefresh() {
        val screen = PageScreen.of(AppPage.FAQ, content, offline, emptySet(), false, bengali)
        assertEquals(PageScreen.Rows(rows(AppPage.FAQ, support = false)), screen)
    }

    @Test
    fun withoutACopyItLoadsOrSaysWhyNot() {
        assertEquals(PageScreen.Loading, PageScreen.of(AppPage.FAQ, null, null, emptySet(), true, bengali))
        assertEquals(PageScreen.Failed(offline), PageScreen.of(AppPage.FAQ, null, offline, emptySet(), true, bengali))
    }
}
