/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class LoginInfoParserTest {
    private val end = 1_805_652_000L // 2027-03-21T18:00:00Z

    private fun parse(notice: String = "null", banner: String = "null") =
        LoginInfoParser.parse(Json.parseToJsonElement("""{"notice":$notice,"banner":$banner}"""))

    private fun notice(text: String = """{"en":"Outage","bn":null}""", url: String = "null", ends: String = "null") =
        parse(notice = """{"text":$text,"url":$url,"ends_at":$ends}""").notice

    private fun banner(style: String = "offer", icon: String = "null", country: String = "null", title: String = """{"en":"Eid offer","bn":"ঈদ অফার"}""",
                       text: String = """{"en":null,"bn":null}""", ends: String = "null") =
        parse(banner = """{"style":"$style","icon":$icon,"country_code":$country,"title":$title,"text":$text,"url":null,"ends_at":$ends}""").banner

    @Test
    fun readsWhatTheCoreSends() {
        val info = parse(
            notice = """{"text":{"en":"Maintenance tonight, 2–3 AM","bn":"আজ রাত ২টা–৩টা মেইনটেন্যান্স"},"url":null,"ends_at":"2027-03-21T18:00:00Z"}""",
            banner = """{"style":"news","icon":"flag","country_code":"JP","title":{"en":"Japan is live","bn":null},
                "text":{"en":"New server location","bn":null},"url":"https://example.com/jp","ends_at":null}""",
        )
        assertEquals(LoginNotice(LocalText("Maintenance tonight, 2–3 AM", "আজ রাত ২টা–৩টা মেইনটেন্যান্স"), null, end), info.notice)
        assertEquals(
            LoginBanner(LoginBanner.Style.NEWS, LoginBanner.Icon.FLAG, "JP", LocalText("Japan is live", null),
                LocalText("New server location", null), "https://example.com/jp", null),
            info.banner,
        )
        assertEquals("the stored shape reads back", info, LoginInfoParser.parse(LoginInfoParser.json(info)))
        assertEquals(LoginInfo.EMPTY, LoginInfoParser.parse(LoginInfoParser.json(LoginInfo.EMPTY)))
    }

    @Test
    fun nothingWithoutABlock() {
        for (value in listOf("null", "5", "[]", "{}", """{"notice":"x","banner":[]}""")) {
            assertEquals(value, LoginInfo.EMPTY, LoginInfoParser.parse(Json.parseToJsonElement(value)))
        }
        assertEquals(LoginInfo.EMPTY, LoginInfoParser.parse(null))
    }

    @Test
    fun aTextThatBreaksARuleIsNotShown() {
        assertNull(notice(text = """{"en":" ","bn":null}"""))
        assertNull(notice(text = """{"en":"a\u202eb","bn":null}"""))
        assertNull(notice(text = """{"en":"${"a".repeat(61)}","bn":null}"""))
        assertEquals(LocalText(null, "ক".repeat(60)), notice(text = """{"en":"one\ntwo","bn":"${"ক".repeat(60)}"}""")?.text)
        assertNull(banner(title = """{"en":"${"a".repeat(31)}","bn":null}"""))
        assertNull("no title", banner(title = """{"en":null,"bn":null}""", text = """{"en":"20% off","bn":null}"""))
        assertNull(banner(text = """{"en":"${"a".repeat(61)}","bn":null}""")?.text)
    }

    @Test
    fun onlyHttpsLinksOpen() {
        assertEquals("https://example.com/", notice(url = "\"https://example.com/\"")?.url)
        for (url in listOf("http://example.com/", "javascript:alert(1)", "intent://x", "https://a:b@example.com/")) {
            val shown = notice(url = "\"$url\"")
            assertNotNull("the notice itself stays", shown)
            assertNull(url, shown?.url)
        }
    }

    @Test
    fun aStyleOrIconFromANewerCoreIsShownPlainly() {
        assertEquals(LoginBanner.Style.NEWS, banner(style = "sale")?.style)
        assertNull(banner(icon = "\"rocket\"")?.icon)
        val noCountry = banner(icon = "\"flag\"")
        assertNotNull(noCountry)
        assertNull(noCountry?.icon)
        assertEquals("JP", banner(icon = "\"flag\"", country = "\"jp\"")?.countryCode)
        assertNull("only with the flag", banner(icon = "\"moon\"", country = "\"JP\"")?.countryCode)
    }

    @Test
    fun anEndThatCannotBeReadHidesIt() {
        assertEquals(end, notice(ends = "\"2027-03-22T00:00:00+06:00\"")?.endsAt)
        for (value in listOf("\"tonight\"", "\"\"", "5", "{}")) assertNull(value, notice(ends = value))
        assertNull(banner(ends = "\"2027-13-01T00:00:00Z\""))
    }

    @Test
    fun endsAtItsTime() {
        val info = LoginInfo(notice(ends = "\"2027-03-21T18:00:00Z\""), banner())
        assertNotNull(info.at(end * 1000 - 1).notice)
        assertNull(info.at(end * 1000).notice)
        assertNotNull("no end", info.at(Long.MAX_VALUE).banner)
    }

    @Test
    fun theOtherLanguageWhenItsOwnIsNotSet() {
        val bengali = Locale("bn", "BD")
        assertEquals("ক", LocalText("a", "ক").get(bengali))
        assertEquals("a", LocalText("a", "ক").get(Locale.ENGLISH))
        assertEquals("a", LocalText("a", "ক").get(Locale.FRENCH))
        assertEquals("a", LocalText("a", null).get(bengali))
        assertEquals("ক", LocalText(null, "ক").get(Locale.ENGLISH))
    }

    @Test
    fun neverLogged() {
        val text = AppInfo(login = parse(notice = """{"text":{"en":"Outage"}}""")).toString()
        assertEquals("AppInfo(set=[notice])", text)
        assertFalse(parse(notice = """{"text":{"en":"Outage"}}""").toString().contains("Outage"))
    }
}
