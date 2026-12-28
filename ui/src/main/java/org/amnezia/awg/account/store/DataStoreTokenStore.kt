/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.store

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import org.amnezia.awg.account.session.StoredSession
import org.amnezia.awg.account.session.TokenStore

/**
 * Keeps the [StoredSession] as one sealed value in a DataStore. The value is JSON, sealed by
 * [box], then Base64. A value that is lost for good (other scheme, lost Keystore key, corruption) is
 * deleted and reported as "no session"; one that only cannot be read now stays, and [load] throws
 * [SecretUnavailableException] ([SealedValues]).
 */
class DataStoreTokenStore(
    private val dataStore: DataStore<Preferences>,
    box: SecretBox,
    private val json: Json,
    crypto: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
    sleep: suspend (Long) -> Unit = { delay(it) },
) : TokenStore {
    private val values = SealedValues(dataStore, box, crypto, sleep)

    override suspend fun load(): StoredSession? {
        val stored = values.read(KEY) { json.decodeFromString(StoredSession.serializer(), it.decodeToString()) }
        return when (stored) {
            SealedValues.Stored.None -> null
            is SealedValues.Stored.Value -> stored.value
            is SealedValues.Stored.Gone -> {
                log("Stored session is lost; signing out", stored.cause)
                clear()
                null
            }
        }
    }

    override suspend fun save(session: StoredSession) =
        values.write(KEY, json.encodeToString(StoredSession.serializer(), session).encodeToByteArray())

    override suspend fun clear() {
        dataStore.edit { it.remove(KEY) }
    }

    private companion object {
        val KEY = stringPreferencesKey("session")
    }
}
