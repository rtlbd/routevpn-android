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
import org.amnezia.awg.account.AccountRepository

/**
 * The server location the user chose on the VPN screen: [AUTO] or an ISO alpha-2 country code
 * from `GET /locations`. Not a secret; kept in the account DataStore so sign-out clears it.
 */
class SelectedLocationStore(private val dataStore: DataStore<Preferences>) {
    /** The chosen location, [AUTO] until the user picks a country. */
    val selected: Flow<String> = dataStore.data.map { it[KEY] ?: AUTO }.distinctUntilChanged()

    suspend fun get(): String = selected.first()

    /** Stores [code]: [AUTO] (any case) or a two-letter country code, kept upper-case. */
    suspend fun set(code: String) {
        val value = normalize(code)
        dataStore.edit { prefs ->
            prefs.remove(KEY)
            if (value != AUTO) prefs[KEY] = value
        }
    }

    suspend fun clear() {
        dataStore.edit { it.remove(KEY) }
    }

    companion object {
        /** Same value as the API's `country: "auto"`. */
        const val AUTO = AccountRepository.COUNTRY_AUTO

        /** [AUTO] for AUTO or anything that is not a two-letter code; otherwise the code upper-cased. */
        fun normalize(code: String): String {
            val trimmed = code.trim()
            return if (trimmed.length == 2 && trimmed.all { it in 'a'..'z' || it in 'A'..'Z' }) trimmed.uppercase() else AUTO
        }

        private val KEY = stringPreferencesKey("selected_location")
    }
}
