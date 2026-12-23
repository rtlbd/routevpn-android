/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.store

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SelectedLocationStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun stop() = scope.cancel()

    private val dataStore by lazy {
        PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("account.preferences_pb") }
    }

    @Test
    fun regionsGoToTheFrontOfRecentAndAutoIsNotRemembered() = runBlocking {
        val store = SelectedLocationStore(dataStore)
        assertEquals(emptyList<String>(), store.recent())
        store.set("SG")
        store.set("de")
        store.set("auto")
        store.set("us-east")
        store.set("sg")
        assertEquals("sg", store.get())
        assertEquals(listOf("sg", "us-east", "de"), store.recent())
        store.set("bd-dhaka")
        assertEquals(listOf("bd-dhaka", "sg", "us-east"), store.recent())
    }

    @Test
    fun clearForgetsBoth() = runBlocking {
        val store = SelectedLocationStore(dataStore)
        store.set("sg")
        store.clear()
        assertEquals(SelectedLocationStore.AUTO, store.get())
        assertEquals(emptyList<String>(), store.recent())
    }

    @Test
    fun badStoredValuesAreDropped() = runBlocking {
        dataStore.edit { it[stringPreferencesKey("recent_locations")] = "sg,,AUTO,de;x,SG,fi,in" }
        assertEquals(listOf("sg", "fi", "in"), SelectedLocationStore(dataStore).recent())
    }
}
