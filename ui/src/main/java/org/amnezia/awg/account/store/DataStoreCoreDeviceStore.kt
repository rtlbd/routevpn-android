/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.store

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.amnezia.awg.account.CoreDevice
import org.amnezia.awg.account.CoreDeviceStore
import java.io.IOException

/** [CoreDeviceStore] in the account DataStore. */
class DataStoreCoreDeviceStore(private val dataStore: DataStore<Preferences>) : CoreDeviceStore {
    /**
     * This phone's Core device id (null when not registered), emitting on every change:
     * registration, re-registration with a new key, removal, sign-out. Used by the network
     * profile (`account/network`), which belongs to one device id.
     */
    val deviceId: Flow<String?> = dataStore.data
        .map<Preferences, String?> { prefs -> prefs[ID]?.takeIf { prefs[PUBLIC_KEY] != null } }
        .catch { e -> if (e is IOException) emit(null) else throw e }
        .distinctUntilChanged()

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
            it.remove(REGISTERING_KEY)
            it.setEarlierKeys(it.earlierKeys() - device.publicKey)
        }
    }

    override suspend fun clear(leftKey: String?) {
        dataStore.edit {
            it.remove(ID)
            it.remove(PUBLIC_KEY)
            it.remove(PREPARE_ACCOUNT)
            it.remove(REGISTERING_KEY)
            if (leftKey != null) it.setEarlierKeys(CoreDeviceStore.withNewest(leftKey, it.earlierKeys()))
        }
    }

    override suspend fun earlierKeys(): List<String> = dataStore.data.first().earlierKeys()

    override suspend fun forgetEarlierKey(publicKey: String) {
        dataStore.edit { it.setEarlierKeys(it.earlierKeys() - publicKey) }
    }

    /** One string, because a string set has no order; a Base64 key has no comma. */
    private fun Preferences.earlierKeys(): List<String> = this[EARLIER_KEYS]?.split(',').orEmpty()

    private fun MutablePreferences.setEarlierKeys(keys: List<String>) {
        if (keys.isEmpty()) remove(EARLIER_KEYS) else this[EARLIER_KEYS] = keys.joinToString(",")
    }

    override suspend fun registeringKey(): String? = dataStore.data.first()[REGISTERING_KEY]

    override suspend fun setRegisteringKey(publicKey: String?) {
        dataStore.edit { if (publicKey == null) it.remove(REGISTERING_KEY) else it[REGISTERING_KEY] = publicKey }
    }

    override suspend fun prepareAccount(): String? = dataStore.data.first()[PREPARE_ACCOUNT]

    override suspend fun setPrepareAccount(accountId: String?) {
        dataStore.edit { if (accountId == null) it.remove(PREPARE_ACCOUNT) else it[PREPARE_ACCOUNT] = accountId }
    }

    private companion object {
        val ID = stringPreferencesKey("core_device_id")
        val PUBLIC_KEY = stringPreferencesKey("core_device_public_key")
        val PREPARE_ACCOUNT = stringPreferencesKey("prepare_account")
        val REGISTERING_KEY = stringPreferencesKey("registering_public_key")
        val EARLIER_KEYS = stringPreferencesKey("earlier_public_keys")
    }
}
