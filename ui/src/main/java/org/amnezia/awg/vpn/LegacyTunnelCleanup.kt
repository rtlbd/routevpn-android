/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.amnezia.awg.Application
import org.amnezia.awg.account.store.TunnelOwnershipStore
import org.amnezia.awg.model.TunnelManager

/**
 * Deletes the tunnels left over from the removed classic screens (QR code or file imports in
 * earlier versions): every tunnel except the RouteVPN-owned "RouteVPN" tunnel ([LegacyTunnels]).
 * Runs once per process start, after [TunnelManager] has loaded the tunnels (and restored the
 * running ones); a tunnel that is up is brought down by [TunnelManager.delete] before its config
 * is removed. Tunnels left running by the removed kernel-module mode are brought down first by
 * [KernelTunnelShutdown] (GoBackend cannot see them). Holds [RouteTunnel.lock] while it deletes,
 * so it never interleaves with [RouteTunnel.save] or sign-out. If the last used tunnel (the one
 * the Quick Settings tile toggles) was deleted, the RouteVPN tunnel becomes the last used one.
 *
 * The tunnel list is read on the main thread (it is not thread-safe); every engine and file call
 * runs on Dispatchers.IO inside [TunnelManager]. Logs only counts and exception class names, never
 * tunnel names, configs or keys. If ownership cannot be read nothing is deleted, so the RouteVPN
 * tunnel is never removed by mistake.
 */
object LegacyTunnelCleanup {
    private const val TAG = "AmneziaWG/LegacyTunnelCleanup"

    /**
     * Starts the cleanup in [scope] (the application scope). Afterwards, once the old tunnels are
     * gone, split tunnelling starts listening for removed apps for the rest of the process
     * (`SplitTunnelContainer.watchRemovedApps`), drops apps uninstalled while RouteVPN could not
     * listen and brings the saved RouteVPN config in line with its setting
     * (`SplitTunnelMaintenance.cleanUp`), and the same for the DNS setting (`DnsApplier.reconcile`).
     */
    fun start(scope: CoroutineScope): Job = scope.launch {
        try {
            KernelTunnelShutdown.run(Application.get())
            val manager = Application.getTunnelManager()
            manager.getTunnels() // Wait for the tunnels before touching the account layer.
            run(manager, Application.getAccount().tunnelOwnership)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "Cleanup failed: ${e.javaClass.simpleName}")
        }
        try {
            val splitTunnel = Application.getAccount().splitTunnel
            splitTunnel.watchRemovedApps()
            splitTunnel.maintenance.cleanUp()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "Split tunnelling cleanup failed: ${e.javaClass.simpleName}")
        }
        // Handles its own errors.
        Application.getAccount().dns.applier.reconcile()
    }

    /** Deletes the leftover tunnels. Returns how many were deleted. */
    suspend fun run(manager: TunnelManager, ownership: TunnelOwnershipStore): Int =
        RouteTunnel.lock.withLock { runLocked(manager, ownership) }

    private suspend fun runLocked(manager: TunnelManager, ownership: TunnelOwnershipStore): Int {
        val tunnels = manager.getTunnels()
        val ownedAtStart = try {
            ownership.isOwned()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Could not read the tunnel mark, keeping every tunnel: ${e.javaClass.simpleName}")
            return 0
        }
        val snapshot = withContext(Dispatchers.Main.immediate) { tunnels.map { it.name to it } }
        val doomed = LegacyTunnels.namesToDelete(snapshot.map { it.first }, ownedAtStart).toSet()
        if (doomed.isEmpty()) return 0

        var deleted = 0
        var failed = 0
        for ((name, tunnel) in snapshot) {
            if (name !in doomed) continue
            try {
                val stillListed = withContext(Dispatchers.Main.immediate) { tunnels[tunnel.name] === tunnel }
                if (!stillListed) continue // Deleted meanwhile (sign-out or save ran before the lock).
                // A RouteVPN tunnel created before this took the lock (connect right after start) stays.
                if (tunnel.name == RouteTunnelNames.NAME && ownership.isOwned()) continue
                manager.delete(tunnel)
                deleted++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                failed++
                Log.w(TAG, "Could not delete a tunnel: ${e.javaClass.simpleName}")
            }
        }
        if (deleted > 0) {
            try {
                // The tile toggles the last used tunnel; if that was deleted, point it at RouteVPN.
                val owned = ownership.isOwned()
                withContext(Dispatchers.Main.immediate) {
                    val route = tunnels[RouteTunnelNames.NAME]
                    if (owned && route != null && manager.lastUsedTunnel == null)
                        manager.lastUsedTunnel = route
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Could not set the last used tunnel: ${e.javaClass.simpleName}")
            }
            try {
                // Forget deleted tunnels in the running set (restore and Always-on read it).
                manager.saveState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Could not save the running set: ${e.javaClass.simpleName}")
            }
        }
        Log.i(TAG, "Removed $deleted old tunnel(s)" + if (failed > 0) ", $failed failed" else "")
        return deleted
    }
}
