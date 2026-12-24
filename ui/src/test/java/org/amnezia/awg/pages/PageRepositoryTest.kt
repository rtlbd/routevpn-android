/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.pages

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.appinfo.LocalText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class PageRepositoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val dataStore: DataStore<Preferences> by lazy { dataStore(folder.root.resolve("app_pages.preferences_pb")) }
    private val store by lazy { PageStore(dataStore) }
    private var versions = mapOf(AppPage.FAQ to 1L)
    private val fetched = mutableListOf<AppPage>()
    private var answer: suspend (AppPage) -> ApiResult<JsonElement> = { ApiResult.Success(PageParser.json(it, content(versions[it] ?: 1))) }

    @After
    fun stop() = scope.cancel()

    private fun dataStore(file: File) =
        PreferenceDataStoreFactory.create(corruptionHandler = PageStore.corruptionHandler(), scope = scope) { file }

    private fun content(version: Long) =
        PageContent(version, 1_797_760_800L, listOf(PageSection(LocalText("Title $version", null), LocalText("Text", "লেখা"))))

    private val repository by lazy {
        PageRepository(
            fetch = {
                fetched += it
                answer(it)
            },
            versions = { versions },
            store = store,
        )
    }

    @Test
    fun fetchesOnceAndThenOnlyWhenTheVersionChanges() = runBlocking {
        assertNull(repository.page(AppPage.FAQ).first())
        assertNull(repository.refresh(AppPage.FAQ))
        assertEquals(content(1), repository.page(AppPage.FAQ).first())
        assertNull(repository.refresh(AppPage.FAQ))
        assertEquals(1, fetched.size)

        versions = mapOf(AppPage.FAQ to 2L)
        assertNull(repository.refresh(AppPage.FAQ))
        assertEquals(content(2), repository.page(AppPage.FAQ).first())
        assertEquals(2, fetched.size)
        assertNull(repository.page(AppPage.TERMS).first())
    }

    @Test
    fun aVersionThatIsNotKnownKeepsTheStoredCopy() = runBlocking {
        repository.refresh(AppPage.FAQ)
        versions = emptyMap()
        assertNull(repository.refresh(AppPage.FAQ))
        assertEquals(1, fetched.size)
    }

    @Test
    fun aFailureIsReportedAndKeepsTheStoredCopy() = runBlocking {
        val offline = ApiResult.NetworkError(IOException("offline"))
        answer = { offline }
        assertEquals(offline, repository.refresh(AppPage.FAQ))
        assertNull(store.get(AppPage.FAQ))

        store.save(AppPage.FAQ, content(1))
        versions = mapOf(AppPage.FAQ to 2L)
        assertEquals(offline, repository.refresh(AppPage.FAQ))
        assertEquals(content(1), store.get(AppPage.FAQ))
    }

    @Test
    fun anAnswerThatCannotBeShownIsAFailure() = runBlocking {
        answer = { ApiResult.Success(PageParser.json(AppPage.TERMS, content(1))) }
        assertTrue(repository.refresh(AppPage.FAQ) is ApiResult.UnexpectedResponse)
        answer = { throw IllegalStateException("boom") }
        assertTrue(repository.refresh(AppPage.FAQ) is ApiResult.UnexpectedResponse)
        assertNull(store.get(AppPage.FAQ))
    }

    @Test
    fun callersAtTheSameTimeShareOneCall() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        answer = {
            gate.await()
            ApiResult.Success(PageParser.json(it, content(1)))
        }
        val callers = (1..3).map { async(start = CoroutineStart.UNDISPATCHED) { repository.refresh(AppPage.FAQ) } }
        gate.complete(Unit)
        assertEquals(listOf(null, null, null), callers.awaitAll())
        assertEquals(1, fetched.size)
    }

    @Test
    fun aStoredValueThatCannotBeReadCountsAsNone() = runBlocking {
        for (value in listOf("not json", "{}", PageParser.json(AppPage.TERMS, content(1)).toString())) {
            dataStore.edit { it[PageStore.key(AppPage.FAQ)] = value }
            assertNull(store.get(AppPage.FAQ))
        }
    }

    @Test
    fun aDamagedFileIsReplaced() = runBlocking {
        val file = folder.root.resolve("damaged.preferences_pb").apply { writeBytes(byteArrayOf(1, 2, 3, -1, -1)) }
        val damaged = PageStore(dataStore(file))
        assertNull(damaged.get(AppPage.FAQ))
        damaged.save(AppPage.FAQ, content(3))
        assertEquals(content(3), damaged.get(AppPage.FAQ))
    }
}
