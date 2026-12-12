/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.store

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import org.amnezia.awg.account.CoreDevice
import org.amnezia.awg.account.CoreDeviceStore

/** [CoreDeviceStore] in the account DataStore. */
class DataStoreCoreDeviceStore(private val dataStore: DataStore<Preferences>) : CoreDeviceStore {
    override suspend fun get(): CoreDevice? {
        val prefs = dataStore.data.first()
        val id = prefs[ID] ?: return null
        val key = prefs[PUBLIC_KEY] ?: return null
        return CoreDevice(id, key)
    }

    override suspend fun set(device: CoreDevice) {
        dataStore.edit {
            it[ID] = device.id
            it[PUBLIC_KEY] = device.publicKey
        }
    }

    override suspend fun clear() {
        dataStore.edit {
            it.remove(ID)
            it.remove(PUBLIC_KEY)
        }
    }

    private companion object {
        val ID = stringPreferencesKey("core_device_id")
        val PUBLIC_KEY = stringPreferencesKey("core_device_public_key")
    }
}
