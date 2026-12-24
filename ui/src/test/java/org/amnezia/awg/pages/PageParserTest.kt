/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.pages

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.amnezia.awg.appinfo.AppInfo
import org.amnezia.awg.appinfo.LocalText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PageParserTest {
    private fun json(text: String) = Json.parseToJsonElement(text)

    private fun text(value: String?) = if (value == null) "null" else Json.encodeToString(value)

    private fun section(titleEn: String? = "Title", titleBn: String? = null, textEn: String? = "Text", textBn: String? = null) =
        """{"title":{"en":${text(titleEn)},"bn":${text(titleBn)}},"text":{"en":${text(textEn)},"bn":${text(textBn)}}}"""

    private fun page(vararg sections: String, name: String = "faq", version: String = "4", updatedAt: String = "\"2026-12-20T10:00:00Z\"") =
        PageParser.page(AppPage.FAQ, json("""{"page":"$name","version":$version,"updated_at":$updatedAt,"sections":[${sections.joinToString(",")}]}"""))

    @Test
    fun readsAPage() {
        val page = page(section("Q", "প্রশ্ন", "One\n- two", null), section("Only English", null, "x", "এক্স"))
        assertEquals(
            PageContent(
                4, 1_797_760_800L,
                listOf(
                    PageSection(LocalText("Q", "প্রশ্ন"), LocalText("One\n- two", null)),
                    PageSection(LocalText("Only English", null), LocalText("x", "এক্স")),
                ),
            ),
            page,
        )
    }

    @Test
    fun storedShapeReadsBackTheSame() {
        val page = requireNotNull(page(section("Q", "প্রশ্ন", "One\n\n- two", null)))
        assertEquals(page, PageParser.page(AppPage.FAQ, PageParser.json(AppPage.FAQ, page)))
        val undated = page.copy(updatedAt = null)
        assertEquals(undated, PageParser.page(AppPage.FAQ, PageParser.json(AppPage.FAQ, undated)))
    }

    @Test
    fun limitsAreTheCores() {
        assertNotNull(page(section(titleEn = "ক".repeat(120), textEn = "😀".repeat(4000))))
        assertNull(page(section(titleEn = "a".repeat(121))))
        assertNull(page(section(textEn = "a".repeat(4001))))
        assertNotNull(page(*Array(50) { section() }))
        assertNull(page(*Array(51) { section() }))
    }

    @Test
    fun onePartThatBreaksARuleRefusesTheWholePage() {
        val good = section()
        assertNull(page(good, section(titleEn = "two\nlines")))
        assertNull(page(good, section(titleEn = null)))
        assertNull(page(good, section(textEn = null)))
        assertNull(page(good, section(textEn = "bell\u0007")))
        assertNull(page(good, section(textEn = "right to left \u202E")))
        assertNull(page(good, "\"text\""))
        assertNull(page(good, section(titleBn = "x".repeat(121))))
    }

    @Test
    fun aWrongOrEmptyAnswerIsNoPage() {
        assertNull(page())
        assertNull(page(section(), name = "terms"))
        assertNull(page(section(), version = "0"))
        assertNull(page(section(), version = "\"4\""))
        assertNull(page(section(), version = "null"))
        assertNull(PageParser.page(AppPage.FAQ, null))
        assertNull(PageParser.page(AppPage.FAQ, json("[]")))
        assertNull(requireNotNull(page(section(), updatedAt = "null")).updatedAt)
        assertNull(requireNotNull(page(section(), updatedAt = "\"yesterday\"")).updatedAt)
    }

    @Test
    fun windowsLineBreaksBecomeOneLineBreak() {
        assertEquals("a\nb", page(section(textEn = " a\r\nb\n"))?.sections?.single()?.text?.en)
    }

    @Test
    fun versionsOfWrittenPagesOnly() {
        val versions = PageParser.versions(json("""{"faq":4,"privacy":null,"terms":2,"news":9}""") as JsonObject)
        assertEquals(mapOf(AppPage.FAQ to 4L, AppPage.TERMS to 2L), versions)
        assertEquals(emptyMap<AppPage, Long>(), PageParser.versions(json("""{"faq":0,"privacy":-1,"terms":"2"}""") as JsonObject))
        assertEquals(versions, PageParser.versions(PageParser.versionsJson(versions)))
    }

    @Test
    fun bulletsAreLinesThatStartWithADash() {
        assertEquals(
            listOf(
                PageText.Line("Intro", false), PageText.Line("one", true), PageText.Line("", false),
                PageText.Line("-not one", false), PageText.Line("a - b", false),
            ),
            PageText.lines("Intro\n- one\n\n-not one\na - b"),
        )
    }

    @Test
    fun aWrittenPageOpensInTheAppElseItsLinkElseNothing() {
        val info = AppInfo(
            faqUrl = "https://example.com/faq", privacyUrl = "https://example.com/privacy",
            pages = mapOf(AppPage.FAQ to 1L),
        )
        assertEquals(PageTarget.InApp(AppPage.FAQ), PageTarget.of(info, AppPage.FAQ))
        assertEquals(PageTarget.Browser("https://example.com/privacy"), PageTarget.of(info, AppPage.PRIVACY))
        assertNull(PageTarget.of(info, AppPage.TERMS))
    }
}
