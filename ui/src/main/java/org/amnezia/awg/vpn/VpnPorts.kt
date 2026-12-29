/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.flow.StateFlow
import org.amnezia.awg.account.AccountRepository
import org.amnezia.awg.account.RegionCode
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.api.VpnConfigDto
import org.amnezia.awg.account.network.NetworkProfile
import org.amnezia.awg.account.network.ProfileRefreshResult
import org.amnezia.awg.account.store.SelectedLocationStore
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.Key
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

    /**
     * Has the Core set this phone up in the background so that the first connect is quick
     * (`ConnectPreparer`): decides itself whether there is anything to do and reports nothing.
     */
    suspend fun prepare() = Unit

    /** The plan [subscription] answered last for this account (stored), or null. No network. */
    suspend fun cachedSubscription(): SubscriptionDto? = null

    /** The regions [locations] answered last for this account (stored), or null. No network. */
    suspend fun cachedLocations(): List<LocationDto>? = null

    /** The server of the config the tunnel was given last (stored), or null. No network. */
    suspend fun lastServer(): ServerDto? = null

    /** Stores the server of the config just given to the tunnel. */
    suspend fun rememberServer(server: ServerDto?) = Unit
}

/**
 * [VpnAccountSource] backed by the real [AccountRepository]. Plain Kotlin.
 *
 * @param appConfig the version check's call: `AppInfoRepository::appConfig`, the single owner of
 *   `GET /app/config` (shared call, stored links). Required, so no caller falls back to the raw
 *   `AccountRepository.appConfig` by accident.
 * @param prepare `ConnectPreparer::run`.
 */
class RepositoryVpnAccountSource(
    private val repository: AccountRepository,
    private val appConfig: suspend () -> ApiResult<AppConfigDto>,
    private val prepare: suspend () -> Unit = {},
) : VpnAccountSource {
    override val session: StateFlow<SessionState>
        get() = repository.state

    override suspend fun restoreSession() = repository.restoreIfNeeded()

    override suspend fun subscription() = repository.subscription()

    override suspend fun locations() = repository.locations()

    override suspend fun vpnConfig(location: String) = repository.vpnConfig(location)

    override suspend fun appConfig() = appConfig.invoke()

    override suspend fun prepare() = prepare.invoke()

    override suspend fun cachedSubscription() = repository.cachedSubscription()

    override suspend fun cachedLocations() = repository.cachedLocations()

    override suspend fun lastServer() = repository.lastServer()

    override suspend fun rememberServer(server: ServerDto?) = repository.rememberServer(server)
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

/**
 * DNS: every config on its way to the tunnel passes through here, which puts the user's choice
 * (Settings > DNS) in place of the servers RouteVPN sent and remembers those. Like split tunnelling
 * the result is saved with the tunnel. The app's source is `DnsApplier`.
 */
fun interface DnsSource {
    suspend fun apply(config: Config): Config

    /** The servers RouteVPN sent last, for [restore]; null if none were recorded. */
    suspend fun sent(): List<String>? = null

    /**
     * For a saved config that is put back: [sent] is what [DnsSource.sent] gave while it was in use.
     * It gets the choice of now, which may be newer than the config.
     */
    suspend fun restore(config: Config, sent: List<String>?): Config = config

    companion object {
        /** The servers RouteVPN sent. */
        val DEFAULT = DnsSource { it }
    }
}

/** The remembered server location: AUTO or a region code. */
interface LocationPreference {
    suspend fun get(): String

    /** Stores [code]; a region also goes to the front of [recent]. */
    suspend fun set(code: String)

    /** Regions picked before, newest first, at most [RECENT_MAX]. */
    suspend fun recent(): List<String> = emptyList()

    companion object {
        const val RECENT_MAX = SelectedLocationStore.RECENT_MAX

        /** [recent] after picking [code]: AUTO leaves it as it is (same rule as the store). */
        fun pushRecent(recent: List<String>, code: String): List<String> =
            if (code == RegionCode.AUTO) recent else SelectedLocationStore.pushRecent(recent, code)
    }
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

    /**
     * The user switched the tunnel off outside the VPN screen (Quick Settings tile): counts up each
     * time. Not for this app's own [down], a config being replaced or a reconnect.
     */
    val switchedOff: StateFlow<Int>

    /**
     * The stored config of the RouteVPN tunnel, or null if there is no tunnel. Throws if there is one
     * whose config cannot be read. Holds the private key: never log it.
     */
    suspend fun savedConfig(): Config?

    /** Creates the tunnel or replaces its config; applied at once if the tunnel is up. */
    suspend fun save(config: Config)

    /** Brings the tunnel up. VPN consent must already be granted. Throws on failure. */
    suspend fun up()

    /** Brings the tunnel down if it is up. Returns false if that failed. Never throws. */
    suspend fun down(): Boolean

    /**
     * Ends a connect whose server never answered: [down], then [config] is the stored config again,
     * or there is no tunnel at all if it is null. Never creates a tunnel. Returns false, with nothing
     * changed, if the tunnel could not be brought down. If [config] cannot be stored the tunnel is
     * deleted; throws if that fails too.
     */
    suspend fun putBack(config: Config?): Boolean
}

/**
 * What the local connect and region switch (ADR-0048 Phase 4) read: the device's fleet network profile and
 * its key. The app's source is `ProfileLocalSwitchSource` (`NetworkProfileRepository` and
 * `DeviceKeyStore`). None of these may throw except for cancellation; a failure reads as "off".
 */
interface LocalSwitchSource {
    /** `features.local_switching`, or a stored profile for this device. False if unreadable. */
    suspend fun enabled(): Boolean

    /** The usable profile for this device now (before its `expires_at`), for a chosen region. */
    suspend fun profile(): NetworkProfile?

    /** [profile] for AUTO: never makes or waits for a request. */
    suspend fun profileForAuto(): NetworkProfile?

    /** The forced refresh after every server of a region failed (`RefreshReason.SWITCH_FAILED`). */
    suspend fun refreshAfterFailedSwitch(): ProfileRefreshResult

    /**
     * The servers stayed silent and the Core refused the connect too: one ordinary refresh, so that
     * the next connect does not try the same servers again if the account has no profile any more.
     * Returns at once; the refresh goes on without the VPN screen and its controller.
     */
    fun refreshAfterRefusal()

    /** The key pair this device is registered with, or null. Never creates one. */
    suspend fun deviceKey(): KeyPair?

    companion object {
        /** No local switching: every connect goes through the Core. */
        val OFF: LocalSwitchSource = object : LocalSwitchSource {
            override suspend fun enabled() = false

            override suspend fun profile(): NetworkProfile? = null

            override suspend fun profileForAuto(): NetworkProfile? = null

            override suspend fun refreshAfterFailedSwitch() = ProfileRefreshResult.NO_DEVICE

            override fun refreshAfterRefusal() = Unit

            override suspend fun deviceKey(): KeyPair? = null
        }
    }
}

/**
 * Whether the phone has a network the tunnel could use, read before a connect with AUTO tries the
 * fleet's servers. The app's source is [SystemNetworkPresence].
 */
fun interface NetworkPresence {
    /**
     * True if there is a network with internet access other than the VPN; it need not be validated.
     * May throw: that counts as a network.
     */
    suspend fun hasNetwork(): Boolean

    companion object {
        val ALWAYS = NetworkPresence { true }
    }
}

/**
 * Handshakes of the running RouteVPN tunnel, per peer: how the local switch tells that a server
 * answered. The app's probe is `RouteTunnelGateway` (the engine's statistics, as its own
 * handshake check reads them).
 */
fun interface HandshakeProbe {
    /**
     * Wall-clock time (epoch milliseconds) of the latest handshake with [peer] on the running
     * RouteVPN tunnel; 0 if there was none, the tunnel is down or the engine cannot say. Never
     * throws (except cancellation).
     */
    suspend fun latestHandshakeMillis(peer: Key): Long

    companion object {
        /** Never sees a handshake. */
        val NONE = HandshakeProbe { 0L }
    }
}
