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
 * `GET /vpn/servers`, and the last [RECENT_MAX] regions picked (newest first). Not secrets; kept in
 * the account DataStore so sign-out clears them.
 */
class SelectedLocationStore(private val dataStore: DataStore<Preferences>) {
    /** The chosen location, [AUTO] until the user picks a region. */
    val selected: Flow<String> = dataStore.data.map { RegionCode.normalize(it[KEY]) }.distinctUntilChanged()

    suspend fun get(): String = selected.first()

    /** Stores [code]: [AUTO] (any case) or a region code, kept lower-case. A region also goes to the front of [recent]. */
    suspend fun set(code: String) {
        val value = RegionCode.normalize(code)
        dataStore.edit { prefs ->
            prefs.remove(KEY)
            if (value != AUTO) {
                prefs[KEY] = value
                prefs[RECENT_KEY] = pushRecent(readRecent(prefs[RECENT_KEY]), value).joinToString(",")
            }
        }
    }

    /** Regions picked before, newest first, at most [RECENT_MAX]. */
    suspend fun recent(): List<String> = readRecent(dataStore.data.first()[RECENT_KEY])

    suspend fun clear() {
        dataStore.edit {
            it.remove(KEY)
            it.remove(RECENT_KEY)
        }
    }

    companion object {
        const val AUTO = RegionCode.AUTO

        const val RECENT_MAX = 3

        private val KEY = stringPreferencesKey("selected_location")
        private val RECENT_KEY = stringPreferencesKey("recent_locations")

        /** [recent] after picking the region [code], newest first. */
        fun pushRecent(recent: List<String>, code: String): List<String> =
            (listOf(code) + recent.filter { it != code }).take(RECENT_MAX)

        private fun readRecent(value: String?): List<String> = value.orEmpty().split(',')
            .map { RegionCode.normalize(it) }
            .filter { it != AUTO }
            .distinct()
            .take(RECENT_MAX)
    }
}
