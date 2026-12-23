/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.store.AccountSnapshot
import org.amnezia.awg.account.store.AccountSnapshotStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AccountSnapshotStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun stop() = scope.cancel()

    private val dataStore by lazy {
        PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("account_snapshot.preferences_pb") }
    }

    private val full = AccountSnapshot(
        accountId = "u1",
        subscription = SubscriptionDto(true, "Monthly", "2027-01-11T00:00:00Z", 3, 1),
        subscriptionAtMillis = 1_800_000_000_000L,
        locations = listOf(LocationDto("sg", "SG", listOf("Singapore"), load = "medium"), LocationDto("us-east", "US")),
        lastServer = ServerDto("sg", "SG", "Singapore"),
    )

    @Test
    fun roundTrip() = runBlocking {
        val store = AccountSnapshotStore(dataStore)
        assertNull(store.get())
        store.update("u1") { full }
        assertEquals(full, store.get())
        store.clear()
        assertNull(store.get())
    }

    @Test
    fun updatesKeepTheOtherFields() = runBlocking {
        val store = AccountSnapshotStore(dataStore)
        store.update("u1") { full }
        store.update("u1") { it.copy(lastServer = ServerDto("de", "DE", "Frankfurt")) }
        val read = store.get()!!
        assertEquals(full.subscription, read.subscription)
        assertEquals(full.locations, read.locations)
        assertEquals("de", read.lastServer?.regionCode)
    }

    @Test
    fun anotherAccountStartsFromAnEmptySnapshot() = runBlocking {
        val store = AccountSnapshotStore(dataStore)
        store.update("u1") { full }
        store.update("u2") { it.copy(lastServer = ServerDto("de", "DE")) }
        val read = store.get()!!
        assertEquals("u2", read.accountId)
        assertNull(read.subscription)
        assertNull(read.locations)
    }

    @Test
    fun anUnreadableOrUnknownValueReadsAsNone() = runBlocking {
        val logs = mutableListOf<String>()
        val store = AccountSnapshotStore(dataStore) { message, _ -> logs += message }
        dataStore.edit { it[AccountSnapshotStore.KEY] = "not json" }
        assertNull(store.get())
        dataStore.edit { it[AccountSnapshotStore.KEY] = """{"v":99,"account":"u1"}""" }
        assertNull(store.get())
        assertTrue(logs.isNotEmpty())
        // A write replaces it.
        store.update("u1") { full }
        assertEquals(full, store.get())
    }

    @Test
    fun noSecretsAreWritten() = runBlocking {
        val store = AccountSnapshotStore(dataStore)
        store.update("u1") { full }
        val text = folder.root.resolve("account_snapshot.preferences_pb").readText(Charsets.ISO_8859_1)
        assertFalse(text.contains("PrivateKey"))
        assertFalse(text.contains("token"))
        assertTrue(text.contains("Monthly"))
    }
}
