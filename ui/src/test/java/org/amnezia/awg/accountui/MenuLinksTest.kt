/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import org.amnezia.awg.appinfo.AppInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuLinksTest {
    @Test
    fun nothingSetHidesEveryLinkAndTheHelpSection() {
        val links = MenuLinks.of(AppInfo.EMPTY)
        assertEquals(MenuLinks(renew = false, faq = false, support = false, privacy = false, terms = false), links)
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
        assertEquals(MenuLinks(renew = true, faq = true, support = true, privacy = true, terms = true), all)
        assertTrue(all.helpSection)

        val termsOnly = MenuLinks.of(AppInfo(termsUrl = "https://example.com/terms"))
        assertEquals(MenuLinks(renew = false, faq = false, support = false, privacy = false, terms = true), termsOnly)
        assertFalse(termsOnly.helpSection)
    }

    @Test
    fun helpSectionShowsWithFaqOrSupport() {
        assertTrue(MenuLinks.of(AppInfo(faqUrl = "https://example.com/faq")).helpSection)
        assertTrue(MenuLinks.of(AppInfo(supportUrl = "https://example.com/support")).helpSection)
        // The website link belongs to the About screen, not the menu.
        assertFalse(MenuLinks.of(AppInfo(websiteUrl = "https://example.com/")).helpSection)
    }
}
