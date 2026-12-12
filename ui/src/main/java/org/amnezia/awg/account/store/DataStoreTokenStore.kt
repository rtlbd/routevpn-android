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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.amnezia.awg.account.session.StoredSession
import org.amnezia.awg.account.session.TokenStore

/**
 * Keeps the [StoredSession] as one sealed value in a DataStore. The value is JSON, sealed by
 * [box], then Base64. Anything that cannot be read back (other scheme, lost Keystore key,
 * corruption) is deleted and reported as "no session".
 */
class DataStoreTokenStore(
    private val dataStore: DataStore<Preferences>,
    private val box: SecretBox,
    private val json: Json,
    private val crypto: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : TokenStore {
    override suspend fun load(): StoredSession? {
        val encoded = dataStore.data.first()[KEY] ?: return null
        val session = withContext(crypto) {
            try {
                val sealed = requireNotNull(encoded.decodeBase64()) { "not Base64" }.toByteArray()
                json.decodeFromString(StoredSession.serializer(), box.open(sealed).decodeToString())
            } catch (e: Exception) {
                log("Stored session is unreadable; signing out", e)
                null
            }
        }
        if (session == null) clear()
        return session
    }

    override suspend fun save(session: StoredSession) {
        val encoded = withContext(crypto) {
            box.seal(json.encodeToString(StoredSession.serializer(), session).encodeToByteArray())
                .toByteString().base64()
        }
        dataStore.edit { it[KEY] = encoded }
    }

    override suspend fun clear() {
        dataStore.edit { it.remove(KEY) }
    }

    private companion object {
        val KEY = stringPreferencesKey("session")
    }
}
