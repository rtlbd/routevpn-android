/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.Envelope
import org.junit.After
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
        assertFalse("false until an answer", repository.localSwitching.value)
        repository.refresh()
        assertTrue(repository.localSwitching.value)

        clock += 100
        answer = ApiResult.NetworkError(IOException("offline"))
        repository.refresh()
        assertTrue("a failure keeps it", repository.localSwitching.value)

        clock += 100
        answer = ApiResult.Success(AppConfigDto())
        repository.refresh()
        assertFalse("an answer without the block turns it off", repository.localSwitching.value)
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
