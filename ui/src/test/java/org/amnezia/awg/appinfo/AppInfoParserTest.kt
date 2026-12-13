/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** The shared `/app/config` `links`/`about` rules (the Core's `Normalize`; link vectors in [LinkRuleTest]). */
class AppInfoParserTest {
    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private val full = AppInfo(
        renewUrl = "https://example.com/renew",
        supportUrl = "https://example.com/support",
        faqUrl = "https://example.com/faq",
        privacyUrl = "https://example.com/privacy",
        termsUrl = "https://example.com/terms",
        websiteUrl = "https://example.com/",
        taglineEn = "Fast, private internet",
        taglineBn = "দ্রুত ও নিরাপদ ইন্টারনেট",
        company = "Route Technologies",
    )

    // Links

    @Test
    fun httpsLinksAreKeptTrimmed() {
        assertEquals("https://example.com/renew", AppInfoParser.link("https://example.com/renew"))
        assertEquals("https://example.com/a?b=c#d", AppInfoParser.link("  https://example.com/a?b=c#d \t"))
        assertEquals("https://192.0.2.1:8443/x", AppInfoParser.link("https://192.0.2.1:8443/x"))
        assertEquals("an @ in the path is not user info", "https://example.com/u/@name", AppInfoParser.link("https://example.com/u/@name"))
    }

    @Test
    fun emptyLinksAreUnset() {
        assertNull(AppInfoParser.link(null))
        assertNull(AppInfoParser.link(""))
        assertNull(AppInfoParser.link("   "))
    }

    @Test
    fun onlyHttpsIsAccepted() {
        assertNull(AppInfoParser.link("http://example.com/renew"))
        assertNull(AppInfoParser.link("ftp://example.com/file"))
        assertNull(AppInfoParser.link("javascript:alert(1)"))
        assertNull(AppInfoParser.link("intent://example.com#Intent;scheme=https;end"))
        assertNull(AppInfoParser.link("example.com/renew"))
        assertNull(AppInfoParser.link("//example.com/renew"))
    }

    @Test
    fun linksNeedAHostAndThePlainForm() {
        assertNull(AppInfoParser.link("https://"))
        assertNull(AppInfoParser.link("https:///path"))
        assertNull("no authority", AppInfoParser.link("https:example.com"))
        assertNull(AppInfoParser.link("https:\\\\example.com"))
        assertNull(AppInfoParser.link("https://example.com\\@evil.example"))
        assertNull(AppInfoParser.link("https://exa mple.com/"))
        assertNull(AppInfoParser.link("https://example.com/a b"))
        assertNull(AppInfoParser.link("https://example.com/\u0000"))
        assertNull(AppInfoParser.link("https://example.com/\uD800"))
    }

    @Test
    fun userInfoIsRefused() {
        assertNull(AppInfoParser.link("https://user@example.com/"))
        assertNull(AppInfoParser.link("https://user:secret@example.com/"))
        assertNull(AppInfoParser.link("https://:secret@example.com/"))
        assertNull(AppInfoParser.link("https://@example.com/"))
    }

    @Test
    fun linksAreCappedAt2048Bytes() {
        val base = "https://example.com/"
        val exact = base + "a".repeat(AppInfoParser.MAX_URL_BYTES - base.length)
        assertEquals(exact, AppInfoParser.link(exact))
        assertNull(AppInfoParser.link(exact + "a"))
        // A Bengali path is sent percent-encoded ("ব" is %E0%A6%AC): 2048 bytes is the cap.
        val encoded = base + "%E0%A6%AC".repeat(225) + "a".repeat(3)
        assertEquals(2048, encoded.length)
        assertEquals(encoded, AppInfoParser.link(encoded))
        assertNull(AppInfoParser.link(encoded + "a"))
        // Trimmed before counting.
        assertEquals(exact, AppInfoParser.link("  $exact  "))
    }

    @Test
    fun linksAreJudgedAsTheCoreJudgesThem() {
        // The cases a review of the old OkHttp-based check named; LinkRuleTest has all the Core's vectors.
        assertNull("not printable ASCII (Core: percent-encode it)", AppInfoParser.link("https://example.com/বাংলা"))
        assertNull("upper-case scheme", AppInfoParser.link("HTTPS://example.com/"))
        assertNull("bad percent escape", AppInfoParser.link("https://example.com/%zz"))
        assertNull("backslash", AppInfoParser.link("https://example.com/a\\b"))
        assertNull("port out of range", AppInfoParser.link("https://example.com:65536/"))
        assertNull("empty label", AppInfoParser.link("https://a..example.com/"))
        assertEquals("https://example.com/%E0%A6%AC", AppInfoParser.link("https://example.com/%E0%A6%AC"))
    }

    @Test
    fun trimmingIsGosStringsTrimSpace() {
        // U+0085 (next line) and U+00A0 are Unicode white space: trimmed, as the Core does.
        assertEquals("https://example.com/", AppInfoParser.link("\u0085https://example.com/\u00A0"))
        assertEquals("Fast", AppInfoParser.tagline("\u3000Fast\u0085"))
        assertEquals("দ্রুত ও নিরাপদ", AppInfoParser.tagline("\tদ্রুত ও নিরাপদ\u00a0"))
        // U+001C to U+001F are not white space to the Core: kept, then refused as control characters.
        assertNull(AppInfoParser.link("https://example.com/\u001F"))
        assertNull(AppInfoParser.tagline("Fast\u001F"))
        assertNull(AppInfoParser.company("\u001CRoute"))
    }

    // Texts

    @Test
    fun textsAreTrimmedAndEmptyMeansUnset() {
        assertEquals("Route Technologies", AppInfoParser.company("  Route Technologies \n"))
        assertNull(AppInfoParser.company(""))
        assertNull(AppInfoParser.tagline(" \t "))
        assertNull(AppInfoParser.tagline(null))
    }

    @Test
    fun bengaliWithJoinersIsAccepted() {
        // র‍্যাব: RA + ZWJ + virama + YA (ya-phala needs the joiner); ক্‌ষ: explicit virama with ZWNJ.
        val withZwj = "র‍্যাব"
        val withZwnj = "ক্‌ষ"
        assertEquals(withZwj, AppInfoParser.tagline(withZwj))
        assertEquals(withZwnj, AppInfoParser.tagline(withZwnj))
        assertEquals("$withZwnj টেকনোলজিস", AppInfoParser.company("$withZwnj টেকনোলজিস"))
    }

    @Test
    fun taglinesAreCappedAt160CodePoints() {
        val zwj = "র‍্যাব" // 6 code points
        val exact = "ক".repeat(AppInfoParser.MAX_TAGLINE_CODE_POINTS - 6) + zwj
        assertEquals(160, exact.codePointCount(0, exact.length))
        assertEquals(exact, AppInfoParser.tagline(exact))
        assertNull("refused, not truncated", AppInfoParser.tagline(exact + "ক"))
        // Code points, not UTF-16 units: 160 emoji are 320 chars.
        val emoji = "😀".repeat(160)
        assertEquals(emoji, AppInfoParser.tagline(emoji))
        assertNull(AppInfoParser.tagline(emoji + "😀"))
    }

    @Test
    fun companyIsCappedAt100CodePoints() {
        val exact = "ট".repeat(AppInfoParser.MAX_COMPANY_CODE_POINTS)
        assertEquals(exact, AppInfoParser.company(exact))
        assertNull(AppInfoParser.company(exact + "ট"))
        // The same text is fine as a tagline (160).
        assertEquals(exact + "ট", AppInfoParser.tagline(exact + "ট"))
    }

    @Test
    fun lineBreaksAndControlCharactersAreRefused() {
        listOf(
            "line\nbreak", "line\rbreak", "line break", "line break", "next\u0085line",
            "tab\there", "nul\u0000", "bell\u0007", "del\u007F",
            "bidi ‮override", "isolate ⁦x⁩", "bom﻿", "soft­hyphen", "zero​width",
            "lone \uD800 surrogate", "lone \uDC00 low",
        ).forEach { text ->
            assertNull("refused: ${text.map { it.code.toString(16) }}", AppInfoParser.tagline(text))
            assertNull(AppInfoParser.company(text))
        }
    }

    @Test
    fun textCasesSharedWithTheCore() {
        // From the Core's TestCheckText: an escape sequence, a C1 control and a direction mark
        // are refused; ordinary punctuation and emoji are fine.
        listOf("\u001B[31mred", "c1 \u009B control", "mark\u200Ehere").forEach { text ->
            assertNull("refused: ${text.map { it.code.toString(16) }}", AppInfoParser.tagline(text))
            assertNull(AppInfoParser.company(text))
        }
        val punctuation = "\uD83D\uDD12 Private \u2014 \u201Cquoted\u201D \u2013 \u00B11"
        assertEquals(punctuation, AppInfoParser.tagline(punctuation))
        assertEquals(punctuation, AppInfoParser.company(punctuation))
        // Surrounding spaces are trimmed first, so they do not count towards the limit.
        val exact = "a".repeat(160)
        assertEquals(exact, AppInfoParser.tagline("   $exact   "))
    }

    // Blocks

    @Test
    fun fullBlocksParse() {
        val info = AppInfoParser.parse(
            json(
                """{"renew":"https://example.com/renew","support":"https://example.com/support","faq":"https://example.com/faq",
                   "privacy":"https://example.com/privacy","terms":"https://example.com/terms","website":"https://example.com/"}""",
            ),
            json("""{"tagline":{"en":"Fast, private internet","bn":"দ্রুত ও নিরাপদ ইন্টারনেট"},"company":"Route Technologies"}"""),
        )
        assertEquals(full, info)
        assertEquals(AppLink.entries, info.links)
    }

    @Test
    fun oneInvalidFieldDoesNotFailTheOthers() {
        val info = AppInfoParser.parse(
            json(
                """{"renew":"http://example.com/renew","support":"https://example.com/support","faq":5,
                   "privacy":null,"website":{"url":"https://example.com/"},"extra":"https://example.com/x"}""",
            ),
            json("""{"tagline":{"en":"two\nlines","bn":"দ্রুত ও নিরাপদ"},"company":"${"x".repeat(101)}"}"""),
        )
        assertEquals(AppInfo(supportUrl = "https://example.com/support", taglineBn = "দ্রুত ও নিরাপদ"), info)
        assertEquals(listOf(AppLink.SUPPORT), info.links)
    }

    @Test
    fun aTaglineThatIsNotAnObjectLeavesBothUnset() {
        val info = AppInfoParser.parse(null, json("""{"tagline":"Fast","company":"Route Technologies"}"""))
        assertEquals(AppInfo(company = "Route Technologies"), info)
    }

    @Test
    fun blocksThatAreNotObjectsCountAsNotSent() {
        listOf<JsonElement?>(null, JsonNull, JsonPrimitive("https://example.com/"), JsonArray(emptyList())).forEach { block ->
            assertFalse(AppInfoParser.isBlock(block))
            assertEquals(AppInfo.EMPTY, AppInfoParser.parse(block, block))
            assertEquals("kept", full, AppInfoParser.merge(full, block, block))
        }
        assertTrue(AppInfoParser.isBlock(json("{}")))
    }

    @Test
    fun aSentBlockReplacesItsFieldsAndAMissingOneKeepsThem() {
        val links = json("""{"renew":"https://example.com/new-renew","support":null}""")
        val merged = AppInfoParser.merge(full, links, null)
        assertEquals("https://example.com/new-renew", merged.renewUrl)
        assertNull("null in the answer becomes null", merged.supportUrl)
        assertNull("missing from a sent block becomes null", merged.faqUrl)
        assertEquals("about not sent: kept", full.taglineBn, merged.taglineBn)
        assertEquals(full.company, merged.company)

        val aboutOnly = AppInfoParser.merge(full, null, json("""{"tagline":{"en":null,"bn":null},"company":null}"""))
        assertEquals(full.renewUrl, aboutOnly.renewUrl)
        assertNull(aboutOnly.taglineEn)
        assertNull(aboutOnly.company)
    }

    @Test
    fun wireShapeRoundTrips() {
        val links = AppInfoParser.linksJson(AppInfo(renewUrl = "https://example.com/renew"))
        assertEquals(AppLink.entries.map { it.key }.toSet(), links.keys)
        assertEquals(full, AppInfoParser.parse(AppInfoParser.linksJson(full), AppInfoParser.aboutJson(full)))
    }

    @Test
    fun validatedChecksEveryFieldAgain() {
        val loose = full.copy(renewUrl = "http://example.com/renew", taglineEn = "a\nb", company = "  Route  ")
        assertEquals(full.copy(renewUrl = null, taglineEn = null, company = "Route"), AppInfoParser.validated(loose))
    }

    // AppInfo

    @Test
    fun taglineForLocale() {
        val bengali = Locale("bn", "BD")
        assertEquals(full.taglineBn, full.tagline(bengali))
        assertEquals(full.taglineEn, full.tagline(Locale.ENGLISH))
        assertEquals("Bengali falls back to English", full.taglineEn, full.copy(taglineBn = null).tagline(bengali))
        assertNull("other languages never get Bengali", full.copy(taglineEn = null).tagline(Locale.ENGLISH))
        assertEquals(full.taglineEn, full.tagline(Locale.GERMAN))
        assertNull(AppInfo.EMPTY.tagline(bengali))
    }

    @Test
    fun urlByLink() {
        assertEquals(full.privacyUrl, full.url(AppLink.PRIVACY))
        assertEquals(full.websiteUrl, full.url(AppLink.WEBSITE))
        assertNull(AppInfo.EMPTY.url(AppLink.RENEW))
        assertTrue(AppInfo.EMPTY.links.isEmpty())
    }

    @Test
    fun toStringNamesFieldsWithoutValues() {
        val text = full.toString()
        assertFalse(text.contains("example.com"))
        assertFalse(text.contains("Route Technologies"))
        assertTrue(text.contains("renewUrl"))
        assertEquals("AppInfo(set=[])", AppInfo.EMPTY.toString())
    }
}
