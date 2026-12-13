/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.amnezia.awg.Application
import org.amnezia.awg.account.store.TunnelOwnershipStore
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.model.ObservableTunnel
import org.amnezia.awg.model.TunnelManager

/**
 * The one tunnel the RouteVPN screens manage, stored like any other tunnel (FileConfigStore) under
 * the name [NAME], so Always-on VPN, boot restore and the Quick Settings tile keep working with
 * the last config even offline.
 *
 * Ownership: versions up to 1.0.8 also had the classic tunnel list, so a tunnel
 * named [NAME] counts as the RouteVPN tunnel only if these screens created it
 * ([TunnelOwnershipStore]). A tunnel the user imported under that name is never adopted: like every
 * other old tunnel it is deleted ([LegacyTunnelCleanup] at start, or [save] if it is still there).
 *
 * [save] and [delete] hold [lock], which [LegacyTunnelCleanup] also holds while it deletes, so the
 * two never act on the same tunnel at once.
 *
 * Every state change goes through [TunnelManager] (vpn-lifecycle rules): it runs the engine on
 * Dispatchers.IO and records the running set and the last used tunnel. Call these from a
 * coroutine (lifecycleScope, viewModelScope or applicationScope); they suspend, never block.
 * Asking for VPN consent (`GoBackend.VpnService.prepare`) is the caller's job and must happen
 * before [up].
 */
object RouteTunnel {
    /** Tunnel name; valid for `Tunnel.isNameInvalid` (letters, at most 15 characters). */
    const val NAME = RouteTunnelNames.NAME

    private const val TAG = "AmneziaWG/RouteTunnel"

    /** Serialises [save], [delete] and [LegacyTunnelCleanup]. Not reentrant. */
    internal val lock = Mutex()

    private val defaultManager: TunnelManager
        get() = Application.getTunnelManager()

    private val defaultOwnership: TunnelOwnershipStore
        get() = Application.getAccount().tunnelOwnership

    /**
     * The RouteVPN tunnel, or null if these screens have not created one (signed out, never
     * connected, or the tunnel named [NAME] is the user's own).
     */
    suspend fun find(
        manager: TunnelManager = defaultManager,
        ownership: TunnelOwnershipStore = defaultOwnership,
    ): ObservableTunnel? {
        val tunnel = manager.getTunnels()[NAME] ?: return null
        return if (ownership.isOwned()) tunnel else null
    }

    /**
     * Stores [config] as the RouteVPN tunnel: creates the tunnel the first time, otherwise replaces
     * its config. If the tunnel is up, the engine switches to the new config at once. An old tunnel
     * the user imported under [NAME] (not owned) is deleted first, as [LegacyTunnelCleanup] does.
     */
    suspend fun save(
        config: Config,
        manager: TunnelManager = defaultManager,
        ownership: TunnelOwnershipStore = defaultOwnership,
    ): ObservableTunnel = lock.withLock {
        val tunnels = manager.getTunnels()
        val existing = tunnels[NAME]
        if (existing != null && ownership.isOwned()) {
            manager.setTunnelConfig(existing, config)
            return@withLock existing
        }
        if (existing != null) {
            manager.delete(existing)
            Log.i(TAG, "Deleted an old imported tunnel that used the RouteVPN name")
        }
        // Marked before it exists: a failed create leaves a mark without a tunnel, which is harmless.
        ownership.setOwned(true)
        manager.create(NAME, config)
    }

    /** Brings the tunnel up. Throws `BackendException` (map it with `ErrorMessages`). */
    suspend fun up(tunnel: ObservableTunnel, manager: TunnelManager = defaultManager): Tunnel.State =
        manager.setTunnelState(tunnel, Tunnel.State.UP)

    /** Brings the RouteVPN tunnel down if it is up. Returns false if that failed (logged). */
    suspend fun down(
        manager: TunnelManager = defaultManager,
        ownership: TunnelOwnershipStore = defaultOwnership,
    ): Boolean {
        return try {
            val tunnel = find(manager, ownership) ?: return true
            if (tunnel.state != Tunnel.State.UP) return true
            manager.setTunnelState(tunnel, Tunnel.State.DOWN)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "Could not bring the tunnel down: ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * Sign-out: brings the RouteVPN tunnel down and deletes it with its stored config, then deletes
     * every other tunnel whose config holds [devicePrivateKey] (a copy the user renamed or
     * duplicated in the classic list of older versions; normally [LegacyTunnelCleanup] has already
     * removed those at start), and forgets the ownership mark. Never throws.
     */
    suspend fun delete(
        devicePrivateKey: Key?,
        manager: TunnelManager = defaultManager,
        ownership: TunnelOwnershipStore = defaultOwnership,
    ): Unit = lock.withLock {
        down(manager, ownership)
        var ownedLeft = false
        try {
            find(manager, ownership)?.let { tunnel ->
                try {
                    manager.delete(tunnel)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    ownedLeft = true
                    Log.e(TAG, "Could not delete the tunnel: ${e.javaClass.simpleName}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            ownedLeft = true
            Log.e(TAG, "Could not look up the tunnel: ${e.javaClass.simpleName}")
        }
        if (devicePrivateKey != null) deleteCopies(devicePrivateKey, manager)
        if (!ownedLeft) {
            try {
                ownership.setOwned(false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Could not clear the tunnel mark: ${e.javaClass.simpleName}")
            }
        }
    }

    /** True while the RouteVPN tunnel is up (connected or still waiting for the handshake). */
    suspend fun isUp(manager: TunnelManager = defaultManager): Boolean = find(manager)?.state == Tunnel.State.UP

    private suspend fun deleteCopies(devicePrivateKey: Key, manager: TunnelManager) {
        val tunnels = try {
            manager.getTunnels().toList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "Could not list tunnels: ${e.javaClass.simpleName}")
            return
        }
        for (tunnel in tunnels) {
            try {
                if (tunnel.getConfigAsync().`interface`.keyPair.privateKey == devicePrivateKey) {
                    manager.delete(tunnel)
                    Log.i(TAG, "Deleted a copy of the RouteVPN tunnel")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // An unreadable config is not ours to judge; leave that tunnel alone.
                Log.w(TAG, "Could not check a tunnel: ${e.javaClass.simpleName}")
            }
        }
    }
}
