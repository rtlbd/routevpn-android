/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.flow.StateFlow
import org.amnezia.awg.account.AccountRepository
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.api.VpnConfigDto
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.KeyPair
import org.amnezia.awg.splittunnel.TunnelApps

/*
 * The small interfaces VpnController works through, so its logic stays plain Kotlin and
 * JVM-testable. The Android implementations are in VpnViewModel.kt and RouteTunnelGateway.kt.
 */

/** The account calls the VPN screen needs (a subset of [AccountRepository]). */
interface VpnAccountSource {
    val session: StateFlow<SessionState>

    /** Reads the stored session if this process does not know it yet. */
    suspend fun restoreSession()

    suspend fun subscription(): ApiResult<SubscriptionDto>

    suspend fun locations(): ApiResult<List<LocationDto>>

    /**
     * A config for [location] (AUTO or a region code), without the private key. The account layer
     * registers the phone first if needed; afterwards [DeviceKeySource] holds the matching key.
     */
    suspend fun vpnConfig(location: String): ApiResult<VpnConfigDto>

    /** `GET /app/config`, live (for the version check), from `AppInfoRepository`. */
    suspend fun appConfig(): ApiResult<AppConfigDto>
}

/**
 * [VpnAccountSource] backed by the real [AccountRepository]. Plain Kotlin.
 *
 * @param appConfig the version check's call: `AppInfoRepository::appConfig`, the single owner of
 *   `GET /app/config` (shared call, stored links). Required, so no caller falls back to the raw
 *   `AccountRepository.appConfig` by accident.
 */
class RepositoryVpnAccountSource(
    private val repository: AccountRepository,
    private val appConfig: suspend () -> ApiResult<AppConfigDto>,
) : VpnAccountSource {
    override val session: StateFlow<SessionState>
        get() = repository.state

    override suspend fun restoreSession() = repository.restoreIfNeeded()

    override suspend fun subscription() = repository.subscription()

    override suspend fun locations() = repository.locations()

    override suspend fun vpnConfig(location: String) = repository.vpnConfig(location)

    override suspend fun appConfig() = appConfig.invoke()
}

/** This device's WireGuard key pair (created once, private key sealed at rest; never logged). */
fun interface DeviceKeySource {
    suspend fun getOrCreate(): KeyPair
}

/**
 * Split tunnelling: which apps the next config lets use the tunnel ([TunnelApps]), from the
 * user's setting with uninstalled apps and RouteVPN itself already left out. Read at every connect;
 * the line ends up in the saved tunnel config, so the Quick Settings tile, Always-on VPN and
 * restore after restart follow it too. The app's source is `StoreSplitTunnelSource`.
 */
fun interface SplitTunnelSource {
    /** May read storage and PackageManager; implementations move that off the main thread. */
    suspend fun tunnelApps(): TunnelApps

    companion object {
        /** No split tunnelling: every app uses the VPN. */
        val ALL_APPS = SplitTunnelSource { TunnelApps.All }
    }
}

/** The remembered server location: AUTO or a region code. */
interface LocationPreference {
    suspend fun get(): String

    suspend fun set(code: String)
}

/** What the VPN screen shows about the RouteVPN tunnel. */
enum class TunnelStatus {
    /** No RouteVPN tunnel, or it is down. */
    DOWN,

    /** Up, waiting for the first handshake. */
    CONNECTING,

    /** Up and the server answered (handshake seen). */
    CONNECTED,
}

/**
 * The single "RouteVPN" tunnel, behind an interface so the controller can be tested without the
 * engine. The real one goes through `TunnelManager` (`RouteTunnel`), which runs the engine on
 * Dispatchers.IO and records the running set for Always-on and boot restore.
 */
interface TunnelGateway {
    /** Current status; null until the first [refresh] has looked at the tunnel. */
    val status: StateFlow<TunnelStatus?>

    /** Looks the tunnel up again (it may have been created, deleted or toggled elsewhere). */
    suspend fun refresh()

    /** True if a RouteVPN tunnel with a stored config exists (usable offline). */
    suspend fun hasSavedConfig(): Boolean

    /** Creates the tunnel or replaces its config; applied at once if the tunnel is up. */
    suspend fun save(config: Config)

    /** Brings the tunnel up. VPN consent must already be granted. Throws on failure. */
    suspend fun up()

    /** Brings the tunnel down if it is up. Returns false if that failed. Never throws. */
    suspend fun down(): Boolean
}
