/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.amnezia.awg.pages.AppPage
import org.amnezia.awg.account.api.StoredApiHosts
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppInfoStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val logged = mutableListOf<String>()

    @After
    fun stop() = scope.cancel()

    private fun file(): File = folder.root.resolve("app_info.preferences_pb")

    private fun log(message: String) = synchronized(logged) { logged += message }

    /** Built as AccountContainer builds it: with [AppInfoStore.corruptionHandler]. */
    private fun dataStore(file: File = file()): DataStore<Preferences> = PreferenceDataStoreFactory.create(
        corruptionHandler = AppInfoStore.corruptionHandler { message, _ -> log(message) },
        scope = scope,
    ) { file }

    private fun store(dataStore: DataStore<Preferences> = dataStore()) =
        AppInfoStore(dataStore) { message, _ -> log(message) }

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private val links = json(
        """{"renew":"https://example.com/renew","support":"https://example.com/support","faq":"https://example.com/faq",
           "privacy":"https://example.com/privacy","terms":"https://example.com/terms","website":"https://example.com/"}""",
    )
    private val about = json("""{"tagline":{"en":"Fast, private internet","bn":"দ্রুত ও নিরাপদ ইন্টারনেট"},"company":"Route Technologies"}""")
    private val full = AppInfoParser.parse(links, about)

    @Test
    fun emptyUntilTheCoreSendsSomething() = runBlocking {
        assertEquals(AppInfo.EMPTY, store().get())
    }

    @Test
    fun anAnswerWithBlocksIsStored() = runBlocking {
        val store = store()
        store.update(links, about)
        assertEquals(full, store.get())
        assertEquals("https://example.com/terms", store.get().termsUrl)
        assertTrue("written as one versioned value", file().readBytes().decodeToString().contains("\"v\":1"))
    }

    @Test
    fun aSentBlockReplacesTheStoredOneFieldByField() = runBlocking {
        val store = store()
        store.update(links, about)
        store.update(json("""{"renew":null,"support":"https://example.com/help","faq":"http://example.com/faq"}"""), null)
        val info = store.get()
        assertEquals(null, info.renewUrl)
        assertEquals("https://example.com/help", info.supportUrl)
        assertEquals("an invalid value becomes null", null, info.faqUrl)
        assertEquals("missing from the sent block: null", null, info.privacyUrl)
        assertEquals("about was not sent: kept", full.taglineBn, info.taglineBn)
        assertEquals(full.company, info.company)

        store.update(null, json("""{"tagline":{"en":"New tagline"},"company":null}"""))
        assertEquals(AppInfo(supportUrl = "https://example.com/help", taglineEn = "New tagline"), store.get())
    }

    @Test
    fun anAnswerWithoutBlocksKeepsTheStoredCopy() = runBlocking {
        val store = store()
        store.update(links, about)
        store.update(null, null)
        assertEquals(full, store.get())
        // Malformed blocks (not objects) count as not sent.
        store.update(JsonPrimitive("https://example.com/"), json("[]"))
        assertEquals(full, store.get())
    }

    @Test
    fun everyReadChecksTheValuesAgain() = runBlocking {
        val dataStore = dataStore()
        dataStore.edit {
            it[AppInfoStore.KEY] =
                """{"v":1,"links":{"renew":"http://example.com/renew","support":"https://example.com/support",""" +
                """"privacy":"https://user@example.com/"},"about":{"tagline":{"en":"two\nlines","bn":"নিরাপদ"},""" +
                """"company":"${"x".repeat(101)}"}}"""
        }
        assertEquals(AppInfo(supportUrl = "https://example.com/support", taglineBn = "নিরাপদ"), store(dataStore).get())
    }

    @Test
    fun unknownVersionOrDamagedValueReadsAsEmpty() = runBlocking {
        val dataStore = dataStore()
        val store = store(dataStore)
        dataStore.edit { it[AppInfoStore.KEY] = """{"v":2,"links":{"renew":"https://example.com/renew"}}""" }
        assertEquals(AppInfo.EMPTY, store.get())
        dataStore.edit { it[AppInfoStore.KEY] = "not json" }
        assertEquals(AppInfo.EMPTY, store.get())
        dataStore.edit { it[AppInfoStore.KEY] = "[1,2]" }
        assertEquals(AppInfo.EMPTY, store.get())
        // The next answer with blocks replaces the damaged value.
        store.update(links, null)
        assertEquals(full.copy(taglineEn = null, taglineBn = null, company = null), store.get())
        assertTrue(logged.isNotEmpty())
        assertFalse("logs carry no values", logged.any { it.contains("example.com") })
    }

    @Test
    fun aCorruptFileReadsAsEmptyAndIsReplacedOnTheNextAnswer() = runBlocking {
        file().writeBytes(byteArrayOf(0x7f, 0x01, 0x02, 0x03))
        val store = store()
        assertEquals(AppInfo.EMPTY, store.get())
        // Without the handler every update would throw CorruptionException from now on.
        store.update(links, about)
        assertEquals(full, store.get())
        store.update(json("""{"renew":"https://example.com/new-renew"}"""), null)
        assertEquals("later answers are stored too", "https://example.com/new-renew", store.get().renewUrl)
        assertTrue(file().readBytes().decodeToString().contains("new-renew"))
        assertTrue(logged.any { it.contains("damaged") })
        assertFalse("logs carry no values", logged.any { it.contains("example.com") })
    }

    @Test
    fun saveChecksTheValues() = runBlocking {
        val store = store()
        store.save(full.copy(renewUrl = "http://example.com/renew", company = "  Route  "))
        assertEquals(full.copy(renewUrl = null, company = "Route"), store.get())
    }

    @Test
    fun theFlowEmitsChanges() = runBlocking {
        val store = store()
        assertEquals(AppInfo.EMPTY, store.appInfo.first())
        val changed = async { withTimeout(5_000) { store.appInfo.first { it.renewUrl != null } } }
        store.update(links, about)
        assertEquals(full, changed.await())
    }

    @Test
    fun theLoginBlockIsStoredKeptAndRemoved() = runBlocking {
        val store = store()
        val login = json("""{"notice":{"text":{"en":"Outage","bn":null},"url":null,"ends_at":"2027-03-21T18:00:00Z"},"banner":null}""")
        store.update(links, about, login)
        assertEquals(full.copy(login = LoginInfoParser.parse(login)), store.get())
        assertEquals("Outage", store.get().login.notice?.text?.en)

        // An older Core, or one that could not read its record: kept.
        store.update(links, about)
        store.update(links, about, JsonNull)
        assertEquals("Outage", store.get().login.notice?.text?.en)

        store.update(null, null, json("""{"notice":null,"banner":null}"""))
        assertEquals(full, store.get())
    }

    @Test
    fun aValueStoredBeforeTheLoginBlockIsRead() = runBlocking {
        val dataStore = dataStore()
        dataStore.edit { it[AppInfoStore.KEY] = """{"v":1,"links":$links,"about":$about}""" }
        assertEquals(full, store(dataStore).get())
    }

    @Test
    fun theHomeBannerIsStoredKeptReplacedAndRemoved() = runBlocking {
        val store = store()
        fun home(title: String) = json("""{"banner":{"style":"offer","icon":"moon","country_code":null,"title":{"en":"$title","bn":null},"text":null,"url":null,"ends_at":null}}""")
        store.update(links, about, null, home("Eid offer"))
        assertEquals(full.copy(homeBanner = LoginInfoParser.parseHome(home("Eid offer"))), store.get())

        // An older Core, or one that could not read its record: kept. The login screen's is another one.
        store.update(links, about)
        store.update(links, about, json("""{"notice":null,"banner":null}"""), JsonNull)
        assertEquals("Eid offer", store.get().homeBanner?.title?.en)

        store.update(null, null, null, home("New year"))
        assertEquals("New year", store.get().homeBanner?.title?.en)
        store.save(store.get())
        assertEquals("New year", store.get().homeBanner?.title?.en)

        store.update(null, null, null, home(" "))
        assertEquals("a bad banner counts as none", full, store.get())
        store.update(null, null, null, home("Eid offer"))
        store.update(null, null, null, json("""{"banner":null}"""))
        assertEquals(full, store.get())
    }

    @Test
    fun pageVersionsAreStoredKeptReplacedAndRemoved() = runBlocking {
        val store = store()
        store.update(links, about, pages = json("""{"faq":4,"privacy":null,"terms":2}"""))
        val pages = mapOf(AppPage.FAQ to 4L, AppPage.TERMS to 2L)
        assertEquals(full.copy(pages = pages), store.get())
        store.save(store.get())
        store.update(links, about, pages = JsonNull)
        assertEquals("not available now: kept", pages, store.get().pages)
        store.update(links, about, pages = json("""{"faq":5}"""))
        assertEquals(mapOf(AppPage.FAQ to 5L), store.get().pages)
        store.update(links, about, pages = json("{}"))
        assertEquals("a Core without pages", full, store.get())
    }

    @Test
    fun onlyTheLastClosedBannerIsRemembered() = runBlocking {
        val store = store()
        assertEquals(null, store.closedHomeBanner.first())
        store.setClosedHomeBanner("first")
        store.setClosedHomeBanner("second")
        store.update(links, about)
        assertEquals("second", store.closedHomeBanner.first())
        assertEquals("closing changes nothing else", full, store.get())
        assertFalse(file().readBytes().decodeToString().contains("first"))
    }

    @Test
    fun theLocalSwitchingFlagIsStoredWithItsTimeBesideTheInfo() = runBlocking {
        val store = store()
        assertNull(store.localSwitching.first())
        store.update(json("""{"renew":"https://example.com/renew"}"""), null)
        val before = store.get()
        store.setLocalSwitching(StoredFlag(true, 5L))
        assertEquals(StoredFlag(true, 5L), store.localSwitching.first())
        store.setLocalSwitching(StoredFlag(false, 6L))
        assertEquals(StoredFlag(false, 6L), store.localSwitching.first())
        assertEquals(before, store.get())
    }

    @Test
    fun theApiDomainsAreKeptApartFromTheTexts() = runBlocking {
        val store = store()
        assertEquals(StoredApiHosts(), store.apiHosts())
        val hosts = StoredApiHosts(listOf("a.example.com", "b.example.com"), "https://b.example.com/", 5L)
        store.setApiHosts { hosts }
        store.update(json("""{"renew":"https://example.com/renew"}"""), null)
        assertEquals(hosts, store.apiHosts())
        store.setApiHosts { hosts.copy(used = null, usedSince = 0) }
        assertEquals(hosts.copy(used = null, usedSince = 0), store.apiHosts())
    }
}
