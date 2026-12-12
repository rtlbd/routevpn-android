/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.util.Log
import org.amnezia.awg.Application
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.config.Config
import org.amnezia.awg.model.ObservableTunnel
import org.amnezia.awg.model.TunnelManager

/**
 * The one tunnel the RouteVPN screens manage, stored like any other tunnel (FileConfigStore) under
 * the name [NAME], so Always-on VPN, boot restore and the Quick Settings tile keep working with
 * the last config even offline.
 *
 * Every state change goes through [TunnelManager] (vpn-lifecycle rules): it runs the engine on
 * Dispatchers.IO and records the running set and the last used tunnel. Call these from a
 * coroutine (lifecycleScope, viewModelScope or applicationScope); they suspend, never block.
 * Asking for VPN consent (`GoBackend.VpnService.prepare`) is the caller's job and must happen
 * before [up].
 */
object RouteTunnel {
    /** Tunnel name; valid for `Tunnel.isNameInvalid` (letters, at most 15 characters). */
    const val NAME = "RouteVPN"

    private const val TAG = "AmneziaWG/RouteTunnel"

    private val defaultManager: TunnelManager
        get() = Application.getTunnelManager()

    /** The RouteVPN tunnel, or null if none has been created (signed out, or never connected). */
    suspend fun find(manager: TunnelManager = defaultManager): ObservableTunnel? = manager.getTunnels()[NAME]

    /**
     * Stores [config] as the RouteVPN tunnel: creates the tunnel the first time, otherwise replaces
     * its config. If the tunnel is up, the engine switches to the new config at once.
     */
    suspend fun save(config: Config, manager: TunnelManager = defaultManager): ObservableTunnel {
        val existing = find(manager) ?: return manager.create(NAME, config)
        manager.setTunnelConfig(existing, config)
        return existing
    }

    /** Brings the tunnel up. Throws `BackendException` (map it with `ErrorMessages`). */
    suspend fun up(tunnel: ObservableTunnel, manager: TunnelManager = defaultManager): Tunnel.State =
        manager.setTunnelState(tunnel, Tunnel.State.UP)

    /** Brings the RouteVPN tunnel down if it is up. Returns false if that failed (logged). */
    suspend fun down(manager: TunnelManager = defaultManager): Boolean {
        val tunnel = find(manager) ?: return true
        if (tunnel.state != Tunnel.State.UP) return true
        return try {
            manager.setTunnelState(tunnel, Tunnel.State.DOWN)
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Could not bring the tunnel down: ${e.javaClass.simpleName}")
            false
        }
    }

    /** Brings the tunnel down and deletes it with its stored config (sign-out). Never throws. */
    suspend fun delete(manager: TunnelManager = defaultManager) {
        down(manager)
        val tunnel = find(manager) ?: return
        try {
            manager.delete(tunnel)
        } catch (e: Throwable) {
            Log.e(TAG, "Could not delete the tunnel: ${e.javaClass.simpleName}")
        }
    }

    /** True while the RouteVPN tunnel is up (connected or still waiting for the handshake). */
    suspend fun isUp(manager: TunnelManager = defaultManager): Boolean = find(manager)?.state == Tunnel.State.UP
}
