/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.store

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first

/**
 * Remembers that the tunnel named "RouteVPN" in the shared tunnel list was created by the RouteVPN
 * screens, so a tunnel the user imported under that name in the classic list (removed; older
 * versions only) is never adopted or overwritten, and `LegacyTunnelCleanup` deletes it. Not a secret; kept in the account DataStore and cleared
 * on sign-out together with the tunnel.
 */
class TunnelOwnershipStore(private val dataStore: DataStore<Preferences>) {
    suspend fun isOwned(): Boolean = dataStore.data.first()[KEY] == true

    suspend fun setOwned(owned: Boolean) {
        dataStore.edit { prefs ->
            if (owned) prefs[KEY] = true else prefs.remove(KEY)
        }
    }

    private companion object {
        val KEY = booleanPreferencesKey("route_tunnel_owned")
    }
}
