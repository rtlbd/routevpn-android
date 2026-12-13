/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.about

import org.amnezia.awg.appinfo.AppInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class AboutContentTest {
    private val bengali = Locale("bn", "BD")
    private val english = Locale.ENGLISH

    @Test
    fun nothingFromTheServer() {
        val content = AboutContent.of(AppInfo.EMPTY, english, "Route Technologies")
        assertEquals(AboutContent(tagline = null, websiteUrl = null, company = "Route Technologies"), content)
    }

    @Test
    fun taglineFollowsTheAppLanguage() {
        val both = AppInfo(taglineEn = "Fast and private", taglineBn = "দ্রুত ও নিরাপদ")
        assertEquals("দ্রুত ও নিরাপদ", AboutContent.of(both, bengali, "x").tagline)
        assertEquals("Fast and private", AboutContent.of(both, english, "x").tagline)
        // Any other language shows the English tagline, never the Bengali one.
        assertEquals("Fast and private", AboutContent.of(both, Locale.FRENCH, "x").tagline)

        val englishOnly = AppInfo(taglineEn = "Fast and private")
        assertEquals("Fast and private", AboutContent.of(englishOnly, bengali, "x").tagline)

        val bengaliOnly = AppInfo(taglineBn = "দ্রুত ও নিরাপদ")
        assertNull(AboutContent.of(bengaliOnly, english, "x").tagline)
        assertEquals("দ্রুত ও নিরাপদ", AboutContent.of(bengaliOnly, bengali, "x").tagline)
    }

    @Test
    fun websiteAndCompanyFromTheServer() {
        val info = AppInfo(websiteUrl = "https://example.com/", company = "Example Ltd")
        val content = AboutContent.of(info, english, "Route Technologies")
        assertEquals("https://example.com/", content.websiteUrl)
        assertEquals("Example Ltd", content.company)
    }
}
