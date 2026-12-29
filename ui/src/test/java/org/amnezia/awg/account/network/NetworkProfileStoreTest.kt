/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.amnezia.awg.account.network.NetworkProfileTestData.ETAG
import org.amnezia.awg.account.network.NetworkProfileTestData.entry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NetworkProfileStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val logged = mutableListOf<String>()

    @After
    fun stop() = scope.cancel()

    private fun file(): File = folder.root.resolve("network_profile.preferences_pb")

    /** Built as AccountContainer builds it: with [NetworkProfileStore.corruptionHandler]. */
    private fun dataStore(): DataStore<Preferences> = PreferenceDataStoreFactory.create(
        corruptionHandler = NetworkProfileStore.corruptionHandler { message, _ -> synchronized(logged) { logged += message } },
        scope = scope,
    ) { file() }

    private fun store(dataStore: DataStore<Preferences> = dataStore()) =
        NetworkProfileStore(dataStore) { message, _ -> synchronized(logged) { logged += message } }

    @Test
    fun emptyUntilSaved() = runBlocking {
        assertNull(store().get())
    }

    @Test
    fun savedEntryReadsBackTheSame() = runBlocking {
        val store = store()
        val saved = entry(elapsed = 1234)
        store.save(saved)
        assertEquals(saved, store.get())
        assertEquals(ETAG, store.get()?.etag)
        assertEquals(1234L, store.get()?.fetchedAtElapsedMillis)
        assertTrue("one versioned value", file().readBytes().decodeToString().contains("\"v\":1"))
    }

    @Test
    fun refreshLimitsSurviveClearAndAReopen() = runBlocking {
        val dataStore = dataStore()
        val store = store(dataStore)
        assertNull(store.limits())
        val limits = RefreshLimits(1_000L, 50L, 9_000L, listOf(900L, 1_000L), lastWasNotAvailable = true)
        store.save(entry())
        store.saveLimits(limits)
        store.clear() // a 404 or sign-out
        assertNull(store.get())
        assertEquals(limits, store.limits())
        assertFalse("no profile data in the limits", file().readBytes().decodeToString().contains("10.200.0.2"))
    }

    @Test
    fun clearRemovesIt() = runBlocking {
        val store = store()
        store.save(entry())
        store.clear()
        assertNull(store.get())
    }

    @Test
    fun anInvalidEtagIsNotKept() = runBlocking {
        val store = store()
        store.save(entry(etag = "no quotes"))
        assertNull(store.get()?.etag)
        assertTrue(NetworkProfileStore.isEtag("W/\"abc\""))
        assertFalse(NetworkProfileStore.isEtag("\"a b\""))
    }

    @Test
    fun anUnreadableOrUnknownVersionValueReadsAsNone() = runBlocking {
        val dataStore = dataStore()
        val store = store(dataStore)
        dataStore.edit { it[NetworkProfileStore.KEY] = "{not json" }
        assertNull(store.get())
        dataStore.edit { it[NetworkProfileStore.KEY] = """{"v":2,"profile":{}}""" }
        assertNull(store.get())
        // A stored profile that no longer passes the checks never comes back.
        dataStore.edit { it[NetworkProfileStore.KEY] = """{"v":1,"profile":{"device_id":"d","address":"x"}}""" }
        assertNull(store.get())
        assertTrue(logged.any { it.contains("unreadable") })
        // Still writable afterwards.
        store.save(entry())
        assertEquals(entry(), store.get())
    }

    @Test
    fun aDamagedFileIsReplaced() = runBlocking {
        file().writeBytes(byteArrayOf(0x7f, 0x01, 0x02, 0x03))
        val store = store()
        assertNull(store.get())
        store.save(entry())
        assertEquals(entry(), store.get())
        assertTrue(logged.any { it.contains("damaged") })
    }

    @Test
    fun theAutoOrderReadsBackTheSame() = runBlocking {
        val store = store()
        val saved = entry()
        val ranked = saved.copy(profile = saved.profile.copy(servers = saved.profile.servers.mapIndexed { i, s -> s.copy(autoRank = 2 - i) }), ownRanks = true, ranksAtElapsedMillis = 77L)
        store.save(ranked)
        assertEquals(ranked, store.get())
        // Kept from an earlier answer: a server without a rank is allowed here.
        val partial = saved.copy(profile = saved.profile.copy(servers = saved.profile.servers.mapIndexed { i, s -> s.copy(autoRank = if (i == 0) 1 else null) }), ranksAtElapsedMillis = 78L)
        store.save(partial)
        assertEquals(partial, store.get())
    }

    @Test
    fun aProfileOfAnAppVersionWithoutTheAutoOrderIsFetchedAgainInFull() = runBlocking {
        val dataStore = dataStore()
        val store = store(dataStore)
        dataStore.edit {
            it[NetworkProfileStore.KEY] = """{"v":1,"etag":"\"abc\"","fetched_at":5,"fetched_elapsed":6,"profile":${NetworkProfileTestData.profileJson()}}"""
        }
        val read = requireNotNull(store.get())
        assertEquals(2, read.profile.servers.size)
        assertEquals(6L, read.fetchedAtElapsedMillis)
        assertNull("a 304 would keep the profile without the order", read.etag)
    }
}
