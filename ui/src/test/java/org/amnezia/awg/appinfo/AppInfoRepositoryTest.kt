/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.ui.AppUpdateCheck
import org.amnezia.awg.ui.UpdateRequired
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class AppInfoRepositoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val logged = mutableListOf<String>()
    private val calls = AtomicInteger()
    private var clock = 1_000L

    /** What the next call answers. */
    private var answer: suspend () -> ApiResult<AppConfigDto> = { ApiResult.Success(withBlocks(minVersion = 1)) }

    @After
    fun stop() = scope.cancel()

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private val links = json(
        """{"renew":"https://example.com/renew","support":"https://example.com/support","faq":null,
           "privacy":"https://example.com/privacy","terms":"https://example.com/terms","website":"https://example.com/"}""",
    )
    private val about = json("""{"tagline":{"en":"Fast, private internet","bn":"দ্রুত ও নিরাপদ ইন্টারনেট"},"company":"Route Technologies"}""")

    private fun withBlocks(minVersion: Int, links: JsonElement? = this.links, about: JsonElement? = this.about) =
        AppConfigDto(minVersion, minVersion + 1, "https://example.com/app", links, about)

    private fun store(file: File = folder.root.resolve("app_info.preferences_pb")) =
        AppInfoStore(PreferenceDataStoreFactory.create(scope = scope) { file })

    private fun repository(store: AppInfoStore = store()) = AppInfoRepository(
        fetch = {
            calls.incrementAndGet()
            answer()
        },
        store = store,
        clock = { clock },
        ttlMillis = 60_000,
        log = { message, _ -> synchronized(logged) { logged += message } },
    )

    @Test
    fun theApiDomainsOfEachLiveAnswerAreHandedOn() = runBlocking {
        val api = json("""{"hosts":["a.example.com"]}""")
        val given = mutableListOf<JsonElement?>()
        answer = { ApiResult.Success(withBlocks(minVersion = 1).copy(api = api)) }
        val repository = AppInfoRepository({ answer() }, store(), clock = { clock }, ttlMillis = 60_000, onApiHosts = { given += it })
        repeat(2) { repository.appConfig() }
        assertEquals(listOf<JsonElement?>(api), given)
    }

    @Test
    fun concurrentCallersShareOneCall() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<ApiResult<AppConfigDto>>()
        answer = {
            entered.complete(Unit)
            gate.await()
        }
        val repository = repository()
        val first = async { repository.appConfig() }
        entered.await()
        val others = (1..4).map { async(start = CoroutineStart.UNDISPATCHED) { repository.appConfig() } }
        val live = ApiResult.Success(withBlocks(minVersion = 3))
        gate.complete(live)
        val results = (listOf(first) + others).awaitAll()
        assertEquals(1, calls.get())
        results.forEach { assertSame(live, it) }
    }

    @Test
    fun waitersShareAFailureButLaterCallersTryAgain() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<ApiResult<AppConfigDto>>()
        answer = {
            entered.complete(Unit)
            gate.await()
        }
        val repository = repository()
        val first = async { repository.appConfig() }
        entered.await()
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { repository.appConfig() }
        val offline = ApiResult.NetworkError(IOException("offline"))
        gate.complete(offline)
        assertSame(offline, first.await())
        assertSame(offline, waiter.await())
        assertEquals(1, calls.get())

        answer = { ApiResult.Success(withBlocks(minVersion = 1)) }
        assertTrue("a failure is never reused", repository.appConfig() is ApiResult.Success)
        assertEquals(2, calls.get())
    }

    @Test
    fun aSuccessIsReusedForTheTtl() = runBlocking {
        val repository = repository()
        val first = repository.appConfig()
        clock += 59_999
        assertSame(first, repository.appConfig())
        assertEquals(1, calls.get())
        clock += 1
        answer = { ApiResult.Success(withBlocks(minVersion = 9)) }
        assertEquals(9, (repository.appConfig() as ApiResult.Success).value.minVersionCode)
        assertEquals(2, calls.get())
    }

    @Test
    fun aSuccessReplacesTheStoredLinks() = runBlocking {
        val store = store()
        val repository = repository(store)
        assertEquals(AppInfo.EMPTY, repository.get())
        repository.refresh()
        val info = repository.get()
        assertEquals("https://example.com/renew", info.renewUrl)
        assertNull(info.faqUrl)
        assertEquals("Route Technologies", info.company)
        assertEquals(info, store.get())

        // A later answer with renew null: the stored link goes away.
        clock += 60_000
        answer = { ApiResult.Success(withBlocks(1, links = json("""{"renew":null,"support":"https://example.com/support"}"""))) }
        repository.refresh()
        assertNull(repository.get().renewUrl)
        assertEquals("about kept as sent", "Route Technologies", repository.get().company)
    }

    @Test
    fun anOlderCoreWithoutTheBlocksKeepsTheStoredCopy() = runBlocking {
        val repository = repository()
        repository.refresh()
        val stored = repository.get()
        clock += 60_000
        answer = { ApiResult.Success(AppConfigDto(minVersionCode = 2, latestVersionCode = 2)) }
        assertEquals(2, (repository.appConfig() as ApiResult.Success).value.minVersionCode)
        assertEquals(stored, repository.get())
    }

    @Test
    fun nullBlocksFromACoreThatCannotReadItsRecordKeepTheStoredCopy() = runBlocking {
        // The Core sends "links": null and "about": null when its record cannot be read: "not
        // available now", unlike a null member ("not set"). The version fields still count.
        val repository = repository()
        repository.refresh()
        val stored = repository.get()
        clock += 60_000
        answer = { ApiResult.Success(withBlocks(minVersion = 3, links = JsonNull, about = JsonNull)) }
        assertEquals(3, (repository.appConfig() as ApiResult.Success).value.minVersionCode)
        assertEquals(stored, repository.get())
    }

    @Test
    fun theStoredCopyNeverDecidesAForcedUpdate() = runBlocking {
        val repository = repository()
        answer = { ApiResult.Success(withBlocks(minVersion = 50)) }
        assertEquals(UpdateRequired("https://example.com/app"), AppUpdateCheck.check(repository::appConfig, 10))
        assertTrue(repository.get().renewUrl != null)

        // Offline afterwards: links stay on screen, but there is no update decision without a live answer.
        clock += 60_000
        answer = { ApiResult.NetworkError(IOException("offline")) }
        assertTrue(repository.appConfig() is ApiResult.NetworkError)
        assertNull(AppUpdateCheck.check(repository::appConfig, 10))
        assertTrue(repository.get().renewUrl != null)

        // A live answer with a lower minimum wins over anything earlier.
        answer = { ApiResult.Success(withBlocks(minVersion = 5, links = null, about = null)) }
        assertNull(AppUpdateCheck.check(repository::appConfig, 10))
    }

    @Test
    fun exceptionsBecomeAFailure() = runBlocking {
        answer = { throw IllegalStateException("boom") }
        val result = repository().appConfig()
        assertTrue(result is ApiResult.UnexpectedResponse)
    }

    @Test
    fun aStoreThatCannotBeWrittenStillReturnsTheLiveAnswer() = runBlocking {
        // The DataStore file's parent is a regular file: every write fails with an IOException.
        val blocker = folder.newFile("not-a-directory")
        val repository = repository(store(blocker.resolve("app_info.preferences_pb")))
        val result = repository.appConfig()
        assertEquals(1, (result as ApiResult.Success).value.minVersionCode)
        assertEquals(AppInfo.EMPTY, repository.get())
        assertTrue(logged.contains("Could not store the app info"))
        assertFalse("logs carry no values", logged.any { it.contains("example.com") || it.contains("Route") })
    }
}
