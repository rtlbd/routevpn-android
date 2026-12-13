/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SplitTunnelStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()
    private val logged = mutableListOf<String>()

    @After
    fun stop() = scopes.forEach { it.cancel() }

    /** The app keeps this in its `settings` DataStore, next to UserKnobs' keys. */
    private fun file(): File = folder.root.resolve("settings.preferences_pb")

    private fun dataStore(): DataStore<Preferences> {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob()).also { scopes += it }
        return PreferenceDataStoreFactory.create(scope = scope) { file() }
    }

    private fun store(dataStore: DataStore<Preferences> = dataStore()) =
        SplitTunnelStore(dataStore) { message, _ -> synchronized(logged) { logged += message } }

    @Test
    fun offByDefault() = runBlocking {
        assertEquals(SplitTunnelSetting.DEFAULT, store().get())
        assertFalse(SplitTunnelSetting.DEFAULT.enabled)
        assertEquals(SplitTunnelMode.EXCLUDE, SplitTunnelSetting.DEFAULT.mode)
    }

    @Test
    fun everyPartIsStoredAndEachModeKeepsItsOwnList() = runBlocking {
        val store = store()
        store.setEnabled(true)
        store.setPackages(SplitTunnelMode.EXCLUDE, setOf("com.example.bank", "com.example.tv"))
        store.setMode(SplitTunnelMode.INCLUDE)
        store.setSelected(SplitTunnelMode.INCLUDE, "com.example.browser", true)
        store.setSelected(SplitTunnelMode.EXCLUDE, "com.example.tv", false)
        val expected = SplitTunnelSetting(
            enabled = true,
            mode = SplitTunnelMode.INCLUDE,
            excluded = setOf("com.example.bank"),
            included = setOf("com.example.browser"),
        )
        assertEquals(expected, store.get())
        assertEquals(setOf("com.example.browser"), store.get().selected)
        // Switching back keeps the include list for later.
        store.setMode(SplitTunnelMode.EXCLUDE)
        assertEquals(expected.copy(mode = SplitTunnelMode.EXCLUDE), store.get())
    }

    @Test
    fun updateIsOneReadModifyWrite() = runBlocking {
        val store = store()
        val result = store.update { it.copy(enabled = true).withPackages(SplitTunnelMode.EXCLUDE, setOf("com.example.bank")) }
        assertEquals(result, store.get())
        assertTrue(result.enabled)
    }

    @Test
    fun malformedNamesAreNeverStoredOrRead() = runBlocking {
        val dataStore = dataStore()
        val store = store(dataStore)
        store.setPackages(SplitTunnelMode.EXCLUDE, setOf("com.example.bank", "bad name", "x,y"))
        assertEquals(setOf("com.example.bank"), store.get().excluded)
        // A damaged value on disk is filtered on every read too.
        dataStore.edit { it[stringSetPreferencesKey("routevpn_split_tunnel_included")] = setOf("ok.app", "#comment") }
        assertEquals(setOf("ok.app"), store.get().included)
        dataStore.edit { it[stringPreferencesKey("routevpn_split_tunnel_mode")] = "garbage" }
        assertEquals(SplitTunnelMode.EXCLUDE, store.get().mode)
    }

    @Test
    fun removedPackagesLeaveBothLists() = runBlocking {
        val store = store()
        store.update {
            SplitTunnelSetting(true, SplitTunnelMode.EXCLUDE, setOf("com.example.gone", "com.example.bank"), setOf("com.example.gone"))
        }
        assertTrue(store.removePackages(listOf("com.example.gone")))
        assertEquals(setOf("com.example.bank"), store.get().excluded)
        assertTrue(store.get().included.isEmpty())
        assertFalse(store.removePackages(listOf("com.example.gone")))
        assertFalse(store.removePackages(emptyList()))
    }

    @Test
    fun besideOtherSettingsAndKeptWhenOff() = runBlocking {
        val dataStore = dataStore()
        val running = stringSetPreferencesKey("enabled_configs")
        dataStore.edit { it[running] = setOf("RouteVPN") }
        val store = store(dataStore)
        store.setEnabled(true)
        store.setPackages(SplitTunnelMode.EXCLUDE, setOf("com.example.bank"))
        // Other settings in the same file are untouched, and vice versa.
        assertEquals(setOf("RouteVPN"), dataStore.data.first()[running])
        dataStore.edit { it.remove(running) }
        assertEquals(setOf("com.example.bank"), store.get().excluded)
        // Turning it off keeps the lists for next time.
        store.setEnabled(false)
        assertEquals(setOf("com.example.bank"), store.get().excluded)
        assertFalse(store.get().enabled)
    }

    @Test
    fun anUnreadableFileReadsAsOff() = runBlocking {
        file().writeBytes(byteArrayOf(0x7f, 0x00, 0x13, 0x37))
        assertEquals(SplitTunnelSetting.DEFAULT, store().get())
        assertEquals(1, logged.size)
    }
}
