/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.Envelope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class AppFeaturesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun stop() = scope.cancel()

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    /** `GET /app/config` as the client parses it. */
    private fun config(data: String): AppConfigDto =
        ApiClientFactory.json.decodeFromString(Envelope.serializer(AppConfigDto.serializer()), """{"data":$data}""").data

    @Test
    fun onlyAJsonTrueTurnsItOn() {
        assertTrue(AppFeatures.localSwitching(json("""{"local_switching":true}""")))
        assertTrue(AppFeatures.localSwitching(json("""{"local_switching":true,"later":1}""")))
        assertFalse(AppFeatures.localSwitching(json("""{"local_switching":false}""")))
        assertFalse(AppFeatures.localSwitching(null))
        assertFalse(AppFeatures.localSwitching(json("null")))
        assertFalse(AppFeatures.localSwitching(json("{}")))
        assertFalse(AppFeatures.localSwitching(json("[true]")))
        assertFalse(AppFeatures.localSwitching(json("""{"local_switching":"true"}""")))
        assertFalse(AppFeatures.localSwitching(json("""{"local_switching":1}""")))
        assertFalse(AppFeatures.localSwitching(json("""{"local_switching":{"on":true}}""")))
    }

    @Test
    fun aMissingOrMalformedBlockNeverFailsTheResponse() {
        val base = """{"platform":"android","min_version_code":3,"latest_version_code":4,"update_url":null,"links":null,"about":null"""
        assertFalse(AppFeatures.localSwitching(config("$base}").features))
        assertTrue(AppFeatures.localSwitching(config("""$base,"features":{"local_switching":true}}""").features))
        val malformed = config("""$base,"features":"yes"}""")
        assertFalse(AppFeatures.localSwitching(malformed.features))
        assertTrue("the version check still works", malformed.minVersionCode == 3)
    }

    @Test
    fun theRepositoryExposesTheFlagOfTheLastAnswer() = runBlocking {
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("app_info.preferences_pb") }
        var answer: ApiResult<AppConfigDto> = ApiResult.Success(AppConfigDto(features = json("""{"local_switching":true}""")))
        var clock = 0L
        val repository = AppInfoRepository(fetch = { answer }, store = AppInfoStore(dataStore), clock = { clock }, ttlMillis = 10)
        assertFalse("false until an answer", repository.localSwitching.first())
        repository.refresh()
        assertTrue(repository.localSwitching.first())

        clock += 100
        answer = ApiResult.NetworkError(IOException("offline"))
        repository.refresh()
        assertTrue("a failure keeps it", repository.localSwitching.first())

        clock += 100
        answer = ApiResult.Success(AppConfigDto())
        repository.refresh()
        assertFalse("an answer without the block turns it off", repository.localSwitching.first())
    }

    /** Each [AppInfoRepository] is a new process over the same file. */
    @Test
    fun theStoredFlagStandsInUntilTheFirstLiveAnswer() = runBlocking {
        val store = AppInfoStore(PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("app_info.preferences_pb") })
        var answer: ApiResult<AppConfigDto> = ApiResult.Success(AppConfigDto(features = json("""{"local_switching":true,"prepare_connect":true}""")))
        val start = 1_800_000_000_000L
        var wall = start
        fun process() = AppInfoRepository(fetch = { answer }, store = store, clock = { 0L }, wallClock = { wall })
        process().refresh()

        // The Core cannot be reached: a new process goes by the stored value.
        answer = ApiResult.NetworkError(IOException("offline"))
        val offline = process()
        assertTrue(offline.localSwitching.first())
        offline.refresh()
        assertTrue("a failure is no answer", offline.localSwitching.first())
        assertFalse("prepare_connect is never taken from storage", offline.prepareConnect())
        assertEquals("a failure does not renew the time", StoredFlag(true, start), store.localSwitching.first())

        // Seven days, not longer, and never from the future.
        wall = start + 7 * 24 * 3_600_000L
        assertTrue(process().localSwitching.first())
        wall += 1
        assertFalse(process().localSwitching.first())
        wall = start - 1
        assertFalse(process().localSwitching.first())

        // A live answer counts whatever the clock says, and an "off" is stored.
        answer = ApiResult.Success(AppConfigDto())
        wall = start + 1_000
        val off = process()
        assertTrue(off.localSwitching.first())
        off.refresh()
        assertFalse(off.localSwitching.first())
        assertEquals(StoredFlag(false, wall), store.localSwitching.first())
        assertFalse(process().localSwitching.first())
    }

    @Test
    fun aLiveOffCountsEvenIfItCannotBeStored() = runBlocking {
        val file = PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("app_info.preferences_pb") }
        AppInfoStore(file).setLocalSwitching(StoredFlag(true, System.currentTimeMillis()))
        val full = object : DataStore<Preferences> by file {
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                throw IOException("disk full")
        }
        val repository = AppInfoRepository(fetch = { ApiResult.Success(AppConfigDto()) }, store = AppInfoStore(full))
        assertTrue(repository.localSwitching.first())
        repository.refresh()
        assertFalse(repository.localSwitching.first())
    }

    @Test
    fun prepareConnectIsItsOwnFlag() {
        assertTrue(AppFeatures.prepareConnect(json("""{"prepare_connect":true}""")))
        assertFalse(AppFeatures.prepareConnect(json("""{"local_switching":true}""")))
        assertFalse(AppFeatures.prepareConnect(json("""{"prepare_connect":"true"}""")))
        assertFalse(AppFeatures.prepareConnect(json("""{"prepare_connect":false}""")))
        assertFalse(AppFeatures.prepareConnect(null))
        assertFalse(AppFeatures.localSwitching(json("""{"prepare_connect":true}""")))
    }
}
