/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

/**
 * This phone as a device of the signed-in account: the Core's device id and the public key it was
 * registered with. Not secret (no private key), but account data: sign-out and a new sign-in
 * forget it.
 */
data class CoreDevice(val id: String, val publicKey: String)

/**
 * Where [CoreDevice] is kept (the account DataStore in the app, memory in tests), with the marker
 * "this sign-in still has to be prepared" (`AccountRepository.prepare`).
 */
interface CoreDeviceStore {
    suspend fun get(): CoreDevice?

    suspend fun set(device: CoreDevice)

    /** Forgets the device and the prepare marker, in one write. */
    suspend fun clear()

    /** The account whose sign-in still has to be prepared, or null (never prepare then). */
    suspend fun prepareAccount(): String?

    /** Sets the marker for the account just signed in; null clears it. */
    suspend fun setPrepareAccount(accountId: String?)
}

/** This phone's WireGuard key pair, as the repository needs it (see `DeviceKeyStore`). */
interface DeviceKeys {
    /** The stored pair, or null if there is none. Never creates one. */
    suspend fun current(): org.amnezia.awg.crypto.KeyPair?

    /** A new pair, stored in place of the old one (each device registration needs a new key). */
    suspend fun replace(): org.amnezia.awg.crypto.KeyPair
}
