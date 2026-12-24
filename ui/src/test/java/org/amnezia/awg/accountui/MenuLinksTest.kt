/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import org.amnezia.awg.appinfo.AppInfo
import org.amnezia.awg.pages.AppPage
import org.amnezia.awg.pages.PageTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuLinksTest {
    @Test
    fun nothingSetHidesEveryLinkAndTheHelpSection() {
        val links = MenuLinks.of(AppInfo.EMPTY)
        assertEquals(MenuLinks(renew = false, faq = null, support = false, privacy = null, terms = null), links)
        assertFalse(links.helpSection)
    }

    @Test
    fun eachLinkShowsItsOwnEntry() {
        val all = MenuLinks.of(
            AppInfo(
                renewUrl = "https://example.com/renew",
                supportUrl = "https://example.com/support",
                faqUrl = "https://example.com/faq",
                privacyUrl = "https://example.com/privacy",
                termsUrl = "https://example.com/terms",
                websiteUrl = "https://example.com/",
            ),
        )
        assertEquals(
            MenuLinks(
                renew = true,
                faq = PageTarget.Browser("https://example.com/faq"),
                support = true,
                privacy = PageTarget.Browser("https://example.com/privacy"),
                terms = PageTarget.Browser("https://example.com/terms"),
            ),
            all,
        )
        assertTrue(all.helpSection)

        val termsOnly = MenuLinks.of(AppInfo(termsUrl = "https://example.com/terms"))
        assertEquals(MenuLinks(renew = false, faq = null, support = false, privacy = null, terms = PageTarget.Browser("https://example.com/terms")), termsOnly)
        assertFalse(termsOnly.helpSection)
    }

    @Test
    fun aWrittenPageOpensInTheAppEvenWithoutALink() {
        val info = AppInfo(faqUrl = "https://example.com/faq", pages = mapOf(AppPage.FAQ to 4L, AppPage.TERMS to 2L))
        val links = MenuLinks.of(info)
        assertEquals(PageTarget.InApp(AppPage.FAQ), links.faq)
        assertEquals(PageTarget.InApp(AppPage.TERMS), links.terms)
        assertEquals(null, links.privacy)
        assertTrue(links.helpSection)
    }

    @Test
    fun helpSectionShowsWithFaqOrSupport() {
        assertTrue(MenuLinks.of(AppInfo(faqUrl = "https://example.com/faq")).helpSection)
        assertTrue(MenuLinks.of(AppInfo(supportUrl = "https://example.com/support")).helpSection)
        // The website link belongs to the About screen, not the menu.
        assertFalse(MenuLinks.of(AppInfo(websiteUrl = "https://example.com/")).helpSection)
    }
}
