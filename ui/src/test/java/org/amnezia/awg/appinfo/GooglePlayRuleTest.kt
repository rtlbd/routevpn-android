/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.amnezia.awg.about.AboutContent
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.mock.MockBackendInterceptor
import org.amnezia.awg.accountui.MenuLinks
import org.amnezia.awg.pages.AppPage
import org.amnezia.awg.pages.PageParser
import org.amnezia.awg.pages.PageTarget
import org.amnezia.awg.ui.AppUpdateCheck
import org.amnezia.awg.vpn.VpnUiState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Locale
import kotlinx.serialization.json.Json

/** The Google Play build shows nothing that leads to a purchase, whatever the Core sends. */
class GooglePlayRuleTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun stop() = scope.cancel()

    /** Every link set to its own address, in every place the Core can put one. */
    private val config = AppConfigDto(
        minVersionCode = 9,
        latestVersionCode = 9,
        updateUrl = "https://example.com/app.apk",
        links = Json.parseToJsonElement(AppLink.entries.joinToString(",", "{", "}") { "\"${it.key}\":\"https://example.com/${it.key}\"" }),
        about = Json.parseToJsonElement("""{"tagline":{"en":"Tagline","bn":null},"company":"Company"}"""),
        login = Json.parseToJsonElement(
            """{"notice":{"text":{"en":"Notice","bn":null},"url":"https://example.com/notice","ends_at":null},
                "banner":{"style":"offer","icon":"tag","title":{"en":"Offer","bn":null},"text":null,"url":"https://example.com/offer","ends_at":null}}""",
        ),
        home = Json.parseToJsonElement(MockBackendInterceptor.SAMPLE_HOME),
        pages = Json.parseToJsonElement("""{"faq":4,"privacy":null,"terms":null}"""),
    )

    private fun repository(googlePlay: Boolean) = AppInfoRepository(
        fetch = { ApiResult.Success(config) },
        store = AppInfoStore(PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("$googlePlay.preferences_pb") }),
        rule = if (googlePlay) GooglePlayRule else null,
    )

    /** Every link in [info], found in the JSON of all its blocks, so that a new field cannot be forgotten here. */
    private fun links(info: AppInfo): List<String> {
        val json = listOf(
            AppInfoParser.linksJson(info), AppInfoParser.aboutJson(info), LoginInfoParser.json(info.login),
            LoginInfoParser.homeJson(info.homeBanner), PageParser.versionsJson(info.pages),
        ).joinToString()
        return Regex("https?://[^\"]*").findAll(json).map { it.value }.toList()
    }

    @Test
    fun onlyTheSupportLinkGetsThrough() = runBlocking {
        val repository = repository(googlePlay = true)
        repository.refresh()
        assertEquals(listOf("https://example.com/support"), links(repository.get()))
        assertEquals(listOf("https://example.com/support"), links(repository.appInfo.first()))
        // The rest stays: texts, banners and the written pages.
        val info = repository.get()
        assertEquals("Tagline", info.taglineEn)
        assertEquals("Notice", info.login.notice?.text?.en)
        assertEquals("Offer", info.login.banner?.title?.en)
        assertEquals("Eid offer", info.homeBanner?.title?.en)
    }

    @Test
    fun whatTheScreensMakeOfIt() = runBlocking {
        val repository = repository(googlePlay = true)
        repository.refresh()
        val info = repository.get()
        assertEquals(
            MenuLinks(renew = false, faq = PageTarget.InApp(AppPage.FAQ), support = true, privacy = null, terms = null),
            MenuLinks.of(info),
        )
        assertNull(VpnUiState(appInfo = info).renewUrl)
        assertNull(AboutContent.of(info, Locale.ENGLISH, "Company").websiteUrl)
    }

    @Test
    fun updatesComeFromPlay() = runBlocking {
        val repository = repository(googlePlay = true)
        val answer = (repository.appConfig() as ApiResult.Success).value
        assertEquals("https://play.google.com/store/apps/details?id=io.routedns.awg", answer.updateUrl)
        assertEquals(9, answer.minVersionCode)
        assertTrue(listOf(answer.links, answer.login, answer.home).all { it == null })
        assertEquals(GooglePlayRule.STORE_URL, AppUpdateCheck.check(repository::appConfig, versionCode = 1)?.updateUrl)
    }

    @Test
    fun otherBuildsGetWhatTheCoreSent() = runBlocking {
        val repository = repository(googlePlay = false)
        assertEquals(ApiResult.Success(config), repository.appConfig())
        // The six links, the notice and the two banners.
        assertEquals(9, links(repository.get()).size)
    }
}
