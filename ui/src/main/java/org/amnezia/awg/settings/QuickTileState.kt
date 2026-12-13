/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.settings

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import org.amnezia.awg.Application

/**
 * Whether the RouteVPN tile is in Quick Settings, kept in the app DataStore so it survives the
 * tile service being unbound and process restarts. Set by [QuickTileService][org.amnezia.awg.QuickTileService]
 * (`onTileAdded`, `onStartListening`, cleared in `onTileRemoved`) and by the add-tile request result
 * in [RouteSettingsActivity]. A tile added before this existed reads as not added until the system
 * reports it (listening, or the request answering "already added").
 */
object QuickTileState {
    private val TILE_ADDED = booleanPreferencesKey("routevpn_quick_tile_added")

    suspend fun isAdded(): Boolean = Application.getPreferencesDataStore().data.first()[TILE_ADDED] ?: false

    suspend fun setAdded(added: Boolean) {
        if (isAdded() == added) return
        Application.getPreferencesDataStore().edit { it[TILE_ADDED] = added }
    }
}
