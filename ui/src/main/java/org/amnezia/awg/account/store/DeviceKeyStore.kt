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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.crypto.KeyPair

/**
 * This device's WireGuard key pair for RouteVPN. The private key is created once on the phone,
 * sealed by [box] (Keystore AES-GCM on Android 6.0+) and kept in the account DataStore. It is never
 * sent to the server or logged: only [KeyPair.getPublicKey] goes into `POST /vpn/config`.
 *
 * If the stored key cannot be opened any more (lost Keystore key, corruption), a new pair is made;
 * the next `/vpn/config` call registers the new public key and the server replaces the old peer.
 */
class DeviceKeyStore(
    private val dataStore: DataStore<Preferences>,
    private val box: SecretBox,
    private val crypto: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val mutex = Mutex()

    /** The stored key pair, or a new one (stored before it is returned). */
    suspend fun getOrCreate(): KeyPair = mutex.withLock {
        load() ?: withContext(crypto) { KeyPair() }.also { save(it) }
    }

    /** The stored key pair, or null if there is none (or it cannot be opened). Never creates one. */
    suspend fun current(): KeyPair? = mutex.withLock { load() }

    /** Base64 public key of [getOrCreate], as `POST /vpn/config` expects it. */
    suspend fun publicKey(): String = getOrCreate().publicKey.toBase64()

    /** Forgets the key pair (sign-out, account deletion). */
    suspend fun clear() = mutex.withLock {
        dataStore.edit { it.remove(KEY) }
        Unit
    }

    private suspend fun load(): KeyPair? {
        val encoded = dataStore.data.first()[KEY] ?: return null
        return withContext(crypto) {
            try {
                val sealed = requireNotNull(encoded.decodeBase64()) { "not Base64" }.toByteArray()
                KeyPair(Key.fromBytes(box.open(sealed)))
            } catch (e: Exception) {
                log("Stored device key is unreadable; creating a new one", e)
                null
            }
        }
    }

    private suspend fun save(pair: KeyPair) {
        val encoded = withContext(crypto) { box.seal(pair.privateKey.bytes).toByteString().base64() }
        dataStore.edit { it[KEY] = encoded }
    }

    private companion object {
        val KEY = stringPreferencesKey("device_private_key")
    }
}
