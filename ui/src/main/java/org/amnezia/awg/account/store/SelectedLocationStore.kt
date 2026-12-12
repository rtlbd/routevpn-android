/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.store

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.amnezia.awg.account.RegionCode

/**
 * The server location the user chose on the VPN screen: [AUTO] or a Core region code from
 * `GET /vpn/servers`. Not a secret; kept in the account DataStore so sign-out clears it.
 */
class SelectedLocationStore(private val dataStore: DataStore<Preferences>) {
    /** The chosen location, [AUTO] until the user picks a region. */
    val selected: Flow<String> = dataStore.data.map { RegionCode.normalize(it[KEY]) }.distinctUntilChanged()

    suspend fun get(): String = selected.first()

    /** Stores [code]: [AUTO] (any case) or a region code, kept lower-case. */
    suspend fun set(code: String) {
        val value = RegionCode.normalize(code)
        dataStore.edit { prefs ->
            prefs.remove(KEY)
            if (value != AUTO) prefs[KEY] = value
        }
    }

    suspend fun clear() {
        dataStore.edit { it.remove(KEY) }
    }

    companion object {
        const val AUTO = RegionCode.AUTO

        private val KEY = stringPreferencesKey("selected_location")
    }
}
