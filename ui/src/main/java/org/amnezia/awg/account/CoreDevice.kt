/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

/**
 * This phone as a device of the signed-in account: the Core's device id and the public key it was
 * registered with. Not secret (no private key), but account data: sign-out and a new sign-in
 * forget it (see [CoreDeviceStore.earlierKey] for what may stay).
 */
data class CoreDevice(val id: String, val publicKey: String)

/**
 * Where [CoreDevice] is kept (the account DataStore in the app, memory in tests), with the marker
 * "this sign-in still has to be prepared" (`AccountRepository.prepare`) and the public key of a
 * registration whose answer has not arrived.
 */
interface CoreDeviceStore {
    suspend fun get(): CoreDevice?

    /** Stores the device; its registration is over ([registeringKey] is cleared in the same write). */
    suspend fun set(device: CoreDevice)

    /**
     * Forgets the device, the prepare marker and [registeringKey], and sets [earlierKey] (null clears
     * it), in one write.
     */
    suspend fun clear(earlierKey: String? = null)

    /**
     * The public key this phone was registered with in an earlier session, if its device may still be
     * on the Core (the session ended without sign-out, or sign-out could not remove it), until the
     * next one has looked for that device ([set] clears it). The account it belongs to may be
     * another one now, so it is only compared with the devices the Core lists, never sent.
     */
    suspend fun earlierKey(): String?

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
