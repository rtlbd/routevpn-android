/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.amnezia.awg.Application
import org.amnezia.awg.BuildConfig
import org.amnezia.awg.account.store.TunnelOwnershipStore
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.dns.DnsRules
import org.amnezia.awg.model.ObservableTunnel
import org.amnezia.awg.model.TunnelManager
import org.amnezia.awg.model.TunnelOperations
import org.amnezia.awg.splittunnel.SplitTunnelRules
import org.amnezia.awg.splittunnel.TunnelApps
import org.amnezia.awg.splittunnel.TunnelAppsUpdate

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
 * [save], [putBack], [setApps], [setDns], [dropMissingApps], [up], [down], [toggle], [reconnect] and [delete] hold
 * [lock], which [LegacyTunnelCleanup] also holds while it deletes, so none of them runs the engine
 * while another one is halfway (`GoBackend.setState` is not synchronised: two transitions at once
 * could leave the tunnel in the wrong state or leak an engine handle). The VPN screen, the Quick
 * Settings tile ([toggle]), the network-change reconnect ([reconnect]), split tunnelling and
 * sign-out all go through here. Only `TunnelManager.restoreState` (Always-on VPN, restore at
 * process start) still calls the engine without [lock].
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

    /** Serialises every engine call of the RouteVPN screens, tile and network reconnect (see above). Not reentrant. */
    internal val lock = Mutex()

    private val _switchedOff = MutableStateFlow(0)

    /**
     * How often [toggle] switched the tunnel off in this process: the user's own "off" outside the
     * VPN screen. [down], the rebuilds of [save] and the gap of [reconnect] do not count.
     */
    val switchedOff: StateFlow<Int> = _switchedOff.asStateFlow()

    private val defaultManager: TunnelOperations
        get() = Application.getTunnelManager()

    private val defaultOwnership: TunnelOwnershipStore
        get() = Application.getAccount().tunnelOwnership

    /**
     * The RouteVPN tunnel, or null if these screens have not created one (signed out, never
     * connected, or the tunnel named [NAME] is the user's own).
     */
    suspend fun find(
        manager: TunnelOperations = defaultManager,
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
        manager: TunnelOperations = defaultManager,
        ownership: TunnelOwnershipStore = defaultOwnership,
    ): ObservableTunnel = lock.withLock {
        val config = finish(config)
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

    /**
     * Split tunnelling: rewrites the saved RouteVPN config so it carries [apps] (built from the
     * saved config with [SplitTunnelRules.apply], on Dispatchers.IO) and stores it through
     * [TunnelManager.setTunnelConfig]. If the tunnel is up, that reconnects it once with the new
     * config (the engine brings it down and up, and back with the old config if the new one fails);
     * if it is down, the config is only saved, for the next connect, the tile and Always-on.
     *
     * Returns what happened; throws if the config cannot be read or the reconnect failed (then
     * the old config stays saved; map the error with `ErrorMessages`).
     */
    suspend fun setApps(
        apps: TunnelApps,
        manager: TunnelOperations = defaultManager,
        ownership: TunnelOwnershipStore = defaultOwnership,
    ): TunnelAppsUpdate = lock.withLock {
        val tunnel = find(manager, ownership) ?: return@withLock TunnelAppsUpdate.NO_TUNNEL
        val current = tunnel.getConfigAsync()
        val updated = withContext(Dispatchers.IO) { finish(SplitTunnelRules.apply(current, apps)) }
        if (SplitTunnelRules.appsOf(updated) == SplitTunnelRules.appsOf(current)) return@withLock TunnelAppsUpdate.UNCHANGED
        val wasUp = tunnel.state == Tunnel.State.UP
        manager.setTunnelConfig(tunnel, updated)
        if (wasUp) TunnelAppsUpdate.RECONNECTED else TunnelAppsUpdate.SAVED
    }

    /**
     * Settings > DNS: saves the config [transform] makes of the saved one (it changes only the `DNS`
     * line, and returns the same object if it has nothing to change), with the same effect and result
     * as [setApps].
     */
    suspend fun setDns(
        transform: suspend (Config) -> Config,
        manager: TunnelOperations = defaultManager,
        ownership: TunnelOwnershipStore = defaultOwnership,
    ): TunnelAppsUpdate = lock.withLock {
        val tunnel = find(manager, ownership) ?: return@withLock TunnelAppsUpdate.NO_TUNNEL
        val current = tunnel.getConfigAsync()
        val updated = withContext(Dispatchers.IO) { finish(transform(current)) }
        if (updated === current) return@withLock TunnelAppsUpdate.UNCHANGED
        val wasUp = tunnel.state == Tunnel.State.UP
        manager.setTunnelConfig(tunnel, updated)
        if (wasUp) TunnelAppsUpdate.RECONNECTED else TunnelAppsUpdate.SAVED
    }

    /** Every config on its way to the engine: encrypted DNS and "only selected apps" fit together. */
    private suspend fun finish(config: Config): Config =
        withContext(Dispatchers.IO) { DnsRules.withOwnApp(config, BuildConfig.APPLICATION_ID) }

    /**
     * Split tunnelling, after an app was removed (uninstalled, archived, or uninstalled with its
     * data kept): if the saved config names an app [isInstalled] says is gone, the config is read
     * again through the app's config store (`InstalledAppsConfigStore`), which leaves such apps out
     * and writes that back. The tile, Always-on VPN and the network-change reconnect then bring the
     * tunnel up without them.
     *
     * Never calls the engine: a running tunnel keeps running as it is (a removed app cannot send
     * traffic), so a removal never causes a reconnect, or a failed one nobody sees. Returns true if
     * the config was read again; throws if it cannot be read.
     */
    suspend fun dropMissingApps(
        isInstalled: (String) -> Boolean,
        manager: TunnelOperations = defaultManager,
        ownership: TunnelOwnershipStore = defaultOwnership,
    ): Boolean = lock.withLock {
        val tunnel = find(manager, ownership) ?: return@withLock false
        val listed = when (val apps = SplitTunnelRules.appsOf(tunnel.getConfigAsync())) {
            TunnelApps.All -> return@withLock false
            is TunnelApps.Excluded -> apps.packages
            is TunnelApps.Included -> apps.packages
        }
        val missing = withContext(Dispatchers.IO) {
            listed.any { name ->
                try {
                    !isInstalled(name)
                } catch (e: Exception) {
                    true
                }
            }
        }
        if (!missing) return@withLock false
        manager.getTunnelConfig(tunnel)
        true
    }

    /** Brings the tunnel up. Throws `BackendException` (map it with `ErrorMessages`). */
    suspend fun up(tunnel: ObservableTunnel, manager: TunnelOperations = defaultManager): Tunnel.State =
        lock.withLock { manager.setTunnelState(tunnel, Tunnel.State.UP) }

    /**
     * The Quick Settings tile (and `TunnelToggleActivity` after VPN consent): turns [tunnel] off if
     * it is up, otherwise on, under [lock]. The direction comes from the state the tile showed when
     * it was tapped, not from the engine after waiting for the lock, so a tap during a
     * split-tunnelling reconnect still means "off". Does nothing if the tunnel was deleted meanwhile
     * ([putBack], sign-out): the engine would start it all the same. Throws like
     * [TunnelManager.setTunnelState].
     */
    suspend fun toggle(tunnel: ObservableTunnel, manager: TunnelOperations = defaultManager): Tunnel.State {
        val target = if (tunnel.state == Tunnel.State.UP) Tunnel.State.DOWN else Tunnel.State.UP
        return lock.withLock {
            if (manager.getTunnels()[tunnel.name] !== tunnel) return@withLock tunnel.state
            // Before the engine call: a connect in progress must not start the tunnel again.
            if (target == Tunnel.State.DOWN) _switchedOff.update { it + 1 }
            if (tunnel.state == target) target else manager.setTunnelState(tunnel, target)
        }
    }

    /**
     * The network-change reconnect (`Application.onNetworkChange`): brings [tunnel] down and,
     * [pauseMillis] later, up again, under [lock]. Does nothing if it is no longer up once the lock
     * is held (the user disconnected meanwhile). Throws like [TunnelManager.setTunnelState].
     */
    suspend fun reconnect(
        tunnel: ObservableTunnel,
        pauseMillis: Long,
        manager: TunnelOperations = defaultManager,
    ): Unit = lock.withLock {
        if (tunnel.state != Tunnel.State.UP) return@withLock
        manager.setTunnelState(tunnel, Tunnel.State.DOWN)
        delay(pauseMillis)
        manager.setTunnelState(tunnel, Tunnel.State.UP)
    }

    /** Brings the RouteVPN tunnel down if it is up. Returns false if that failed (logged). */
    suspend fun down(
        manager: TunnelOperations = defaultManager,
        ownership: TunnelOwnershipStore = defaultOwnership,
    ): Boolean = lock.withLock { downLocked(manager, ownership) }

    /**
     * Ends a connect whose server never answered: brings the tunnel down, then puts [config] (what
     * was saved before) in place of that server's config, or deletes the tunnel when there was none
     * (null), so that the tile, Always-on and the offline fallback cannot start it. In one step under
     * [lock], and never creates a tunnel: sign-out may have deleted it meanwhile. If [config] cannot
     * be stored the tunnel is deleted too: that server must not stay saved, and a failed write may
     * have left half a file. Returns false, with nothing changed, if it could not be brought down;
     * throws if the tunnel cannot be deleted.
     */
    suspend fun putBack(
        config: Config?,
        manager: TunnelOperations = defaultManager,
        ownership: TunnelOwnershipStore = defaultOwnership,
    ): Boolean = lock.withLock {
        if (!downLocked(manager, ownership)) return@withLock false
        val tunnel = find(manager, ownership) ?: return@withLock true
        if (config != null) {
            try {
                manager.setTunnelConfig(tunnel, finish(config))
                return@withLock true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Could not store the previous config, deleting the tunnel: ${e.javaClass.simpleName}")
            }
        }
        manager.delete(tunnel)
        true
    }

    /** [down] for callers that already hold [lock]. */
    private suspend fun downLocked(manager: TunnelOperations, ownership: TunnelOwnershipStore): Boolean {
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
        manager: TunnelOperations = defaultManager,
        ownership: TunnelOwnershipStore = defaultOwnership,
    ): Unit = lock.withLock {
        downLocked(manager, ownership)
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
    suspend fun isUp(manager: TunnelOperations = defaultManager): Boolean = find(manager)?.state == Tunnel.State.UP

    private suspend fun deleteCopies(devicePrivateKey: Key, manager: TunnelOperations) {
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
