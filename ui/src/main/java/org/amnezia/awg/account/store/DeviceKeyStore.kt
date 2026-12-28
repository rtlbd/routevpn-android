/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.store

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.amnezia.awg.account.DeviceKeys
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.crypto.KeyPair

/**
 * This device's WireGuard key pair for RouteVPN. The private key is created once on the phone,
 * sealed by [box] (Keystore AES-GCM on Android 6.0+) and kept in the account DataStore. It is never
 * sent to the server or logged: only [KeyPair.getPublicKey] goes into `POST /devices` and
 * `POST /cards/activate`.
 *
 * The Core accepts a public key only once, ever, so each device registration uses a new pair
 * ([replace]). If the stored key is lost for good (lost Keystore key, corruption), it no longer
 * matches the registered device, and the next connect registers the phone again. If it only cannot be
 * read now, every call throws [SecretUnavailableException] and changes nothing ([SealedValues]).
 */
class DeviceKeyStore(
    private val dataStore: DataStore<Preferences>,
    box: SecretBox,
    private val crypto: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
    sleep: suspend (Long) -> Unit = { delay(it) },
) : DeviceKeys {
    private val mutex = Mutex()
    private val values = SealedValues(dataStore, box, crypto, sleep)

    /** The stored key pair, or a new one (stored before it is returned). */
    suspend fun getOrCreate(): KeyPair = mutex.withLock {
        load() ?: withContext(crypto) { KeyPair() }.also { save(it) }
    }

    /** The stored key pair, or null if there is none (or it is lost). Never creates one. */
    override suspend fun current(): KeyPair? = mutex.withLock { load() }

    /** A new key pair, stored in place of the old one before it is returned. */
    override suspend fun replace(): KeyPair = mutex.withLock {
        withContext(crypto) { KeyPair() }.also { save(it) }
    }

    /**
     * Forgets the key pair (sign-out, account deletion: after the session was cleared), then the
     * Keystore key if nothing else is sealed with it ([SealedValues.forgetKeyIfUnused]).
     */
    suspend fun clear() = mutex.withLock {
        dataStore.edit { it.remove(SealedValues.DEVICE_KEY) }
        values.forgetKeyIfUnused(log)
    }

    private suspend fun load(): KeyPair? = when (val stored = values.read(SealedValues.DEVICE_KEY) { KeyPair(Key.fromBytes(it)) }) {
        SealedValues.Stored.None -> null
        is SealedValues.Stored.Value -> stored.value
        is SealedValues.Stored.Gone -> {
            log("Stored device key is lost", stored.cause)
            null
        }
    }

    private suspend fun save(pair: KeyPair) = values.write(SealedValues.DEVICE_KEY, pair.privateKey.bytes)
}
