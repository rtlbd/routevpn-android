/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

/**
 * This phone as a device of the signed-in account: the Core's device id and the public key it was
 * registered with. Not secret (no private key), but account data: sign-out and a new sign-in
 * forget it (see [CoreDeviceStore.earlierKeys] for what may stay).
 */
data class CoreDevice(val id: String, val publicKey: String)

/**
 * Where [CoreDevice] is kept (the account DataStore in the app, memory in tests), with the marker
 * "this sign-in still has to be prepared" (`AccountRepository.prepare`) and the public key of a
 * registration whose answer has not arrived.
 */
interface CoreDeviceStore {
    suspend fun get(): CoreDevice?

    /**
     * Stores the device; its registration is over ([registeringKey] is cleared in the same write), and
     * its key is no earlier one (any more). The other [earlierKeys] stay.
     */
    suspend fun set(device: CoreDevice)

    /**
     * Forgets the device, the prepare marker and [registeringKey], in one write. [leftKey], the key of a
     * device that may still be on the Core, becomes the newest of the [earlierKeys]; the others stay.
     */
    suspend fun clear(leftKey: String? = null)

    /**
     * The public keys this phone was registered with in earlier sessions whose devices may still be on
     * the Core (the session ended without sign-out, or sign-out could not remove the device): newest
     * first, at most [MAX_EARLIER_KEYS], the oldest is dropped. They may belong to several accounts, so
     * they are only compared with the devices the Core lists, never sent or logged, and a key that the
     * signed-in account does not have stays. It goes when its device is used again ([set]) or is gone
     * from the Core ([forgetEarlierKey]).
     */
    suspend fun earlierKeys(): List<String>

    suspend fun forgetEarlierKey(publicKey: String)

    /** The account whose sign-in still has to be prepared, or null (never prepare then). */
    suspend fun prepareAccount(): String?

    /** Sets the marker for the account just signed in; null clears it. */
    suspend fun setPrepareAccount(accountId: String?)

    /**
     * The public key of a `POST /devices` that was sent and has no definite answer yet, or null:
     * the Core may hold a device with it (answer lost, app killed).
     */
    suspend fun registeringKey(): String?

    suspend fun setRegisteringKey(publicKey: String?)

    companion object {
        const val MAX_EARLIER_KEYS = 5

        /** [CoreDeviceStore.earlierKeys] with [key] as the newest. */
        fun withNewest(key: String, keys: List<String>): List<String> =
            (listOf(key) + keys).distinct().take(MAX_EARLIER_KEYS)
    }
}

/**
 * This phone's WireGuard key pair, as the repository needs it (see `DeviceKeyStore`). Both calls throw
 * `SecretUnavailableException`, with nothing changed, while the key store does not work.
 */
interface DeviceKeys {
    /** The stored pair, or null if there is none. Never creates one. */
    suspend fun current(): org.amnezia.awg.crypto.KeyPair?

    /** A new pair, stored in place of the old one (each device registration needs a new key). */
    suspend fun replace(): org.amnezia.awg.crypto.KeyPair
}
