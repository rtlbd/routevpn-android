/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.amnezia.awg.account.StoredPlan
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.network.NetworkProfile
import org.amnezia.awg.account.network.NetworkServer
import org.amnezia.awg.account.network.ProfileRefreshResult
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.account.store.SecretUnavailableException
import org.amnezia.awg.appinfo.AppInfo
import org.amnezia.awg.backend.BackendException
import org.amnezia.awg.config.BadConfigException
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.crypto.KeyPair
import org.amnezia.awg.splittunnel.SplitTunnelRules
import org.amnezia.awg.splittunnel.TunnelApps
import java.io.IOException
import java.util.Locale

/**
 * What outlives one VPN screen inside the process: the server of the last config, when the
 * tunnel connected, and the last connects for measuring ([switches]). The tunnel runs in this
 * process, so the memory lives as long as it does; [connectedSince] is kept by [ConnectionClock]
 * whoever started the tunnel. The server is also stored for the account
 * (`VpnAccountSource.rememberServer`), for a tunnel the tile, Always-on or boot restore started
 * from the saved config in a new process. No secrets either way.
 */
class VpnSessionMemory {
    @Volatile
    var server: ServerDto? = null

    @Volatile
    var connectedSince: Long? = null

    /**
     * The tunnel was started here and no handshake was seen since. Kept while there is no controller:
     * the next one learns from the engine whether the server has answered meanwhile.
     */
    var unanswered = false

    /** The last connects and region changes: path, servers tried, times (see `docs/api/core-api.md`). */
    val switches = SwitchHistory()

    /** Servers that stayed silent while another one answered, tried last by AUTO; forgotten on a network change and at sign-out. */
    val silentServers = SilentServers()

    /**
     * Set by sign-out (`SignOutUseCase`, through `RouteSignOutSteps`) before it stops the tunnel,
     * cleared when it is done: a connect or local switch in flight never brings the tunnel up again
     * while the session ends. Setting it also forgets [silentServers].
     */
    @Volatile
    var signingOut = false
        set(value) {
            field = value
            if (value) silentServers.forgetAll()
        }

    companion object {
        /** The instance the app uses. */
        val process = VpnSessionMemory()
    }
}

/**
 * Logic of the VPN home screen, in plain Kotlin (JVM-tested; `VpnViewModel` only wires it up).
 *
 * Connect flow through the Core: the account layer registers the phone if needed and asks the
 * Core for a connection in the selected location (`POST /vpn/connect`, then
 * `GET /vpn/connections/{id}` until the server confirmed it) -> the phone's own private key and
 * the split-tunnelling apps ([SplitTunnelSource]) are added and the text parsed by the engine's
 * parser ([RouteConfig]) -> the single "RouteVPN" tunnel is created or updated -> brought up.
 * VPN consent is asked by the screen before [connect]. Saving and starting the tunnel are not
 * cancellable halfway, so the engine and `TunnelManager` never disagree; Cancel waits for them and
 * then brings the tunnel down.
 *
 * Local connect with AUTO: when [localSwitch] is enabled and its profile holds the Core's order for
 * this phone ([NetworkServer.autoRank]), the connect skips the Core: at most
 * [LocalSwitchPolicy.maxAutoServers] servers are tried in that order ([ServerOrder.auto]: servers
 * that stayed silent within the last hour while another one answered last, see
 * [VpnSessionMemory.silentServers]), each as in the local switch below. If none answers, the config
 * that ran before is put back and the Core is asked at once, without a refresh: it answers with a
 * server or with the real reason (a refusal refreshes the profile afterwards). Without a network
 * ([network]) no server is tried. No request is waited for: without a usable profile
 * ([LocalSwitchSource.profileForAuto]) the Core is asked.
 *
 * Local switch (ADR-0048 Phase 4): for a specific region, when [localSwitch] is
 * enabled and its profile has servers in that region, the connect (from DOWN too) and every
 * region change skip the Core: the region's servers are ordered by [ServerOrder], each one's
 * config is built by [LocalTunnelConfig] (unusable servers are skipped), saved and brought up like
 * a Core config, and each server gets [LocalSwitchPolicy.handshakeTimeoutMillis] after `up` to
 * complete a handshake ([handshakes]; a handshake older than the switch does not count). If none
 * answers, the config that ran before is put back, the profile is refreshed once
 * (`RefreshReason.SWITCH_FAILED`) and, if it still has servers in the region, they are tried once
 * more; then the Core connect above runs unchanged (with `region_code`). No profile, an expired
 * one, no server in the region, the feature off, or no server that builds: the Core at once. The
 * Core path's answer is used as it is (never mixed with the fleet address). Every connect is
 * recorded in [VpnSessionMemory.switches] and logged through [log] as one [SwitchRecord] line.
 *
 * An unverified server (applied, no handshake yet) never outlives its attempt: Disconnect, the end of
 * the plan or of the session, and the tunnel switched off outside this screen
 * ([TunnelGateway.switchedOff]) all stop the attempt, bring the tunnel down and put back the config
 * saved before, or delete the tunnel if there was none ([stopTunnel]). That config is the one that
 * would be saved had there been no attempt; nothing starts it. A VPN whose server answered is left
 * alone when the session ends. The attempt does not depend on the screen: see [VpnControllerHost].
 * Without a visible one it starts nothing any more [UNATTENDED_MILLIS] after the tap: it stops like
 * Disconnect.
 *
 * [VpnUiState.connectedSince]: saving a config on a running tunnel tears the interface down and
 * builds it again (the engine has no in-place peer change), so the tunnel passes through DOWN and
 * the clock starts again at the new server's first CONNECTED, for a local switch and a Core one
 * alike.
 *
 * Offline and at once: the screen first shows the plan, the regions and the last server stored at
 * the previous load ([VpnAccountSource.cachedSubscription] and friends), then loads them from the
 * Core. While something is shown, a failed load stays quiet (no "No internet connection" over a
 * screen that has its data) and is tried again when the screen comes back or the tunnel connects
 * (Always-on lockdown lets the API through only then). A stored plan never stops a connect
 * ([VpnUiState.subscriptionStored]): the Core decides.
 *
 * Prepare at sign-in: when a live answer says that the plan is active and the tunnel is down,
 * [VpnAccountSource.prepare] runs in the background. It changes no state and shows nothing; a
 * connect cancels it and takes over (a registration already sent is shared, never repeated).
 *
 * All work runs in [scope] ([VpnControllerHost]'s, on the main thread); the gateway and the account
 * layer move blocking work off it themselves.
 *
 * @param now monotonic clock for [VpnUiState.connectedSince] (SystemClock.elapsedRealtime on Android).
 * @param appInfo the stored links and texts (`AppInfoRepository.appInfo`), shown as
 *   [VpnUiState.appInfo] (the Renew link). The version check refreshes them.
 * @param splitTunnel which apps use the tunnel, read just before each config is built or applied, and
 *   for a config that is put back. If it cannot be read, every app
 *   uses the VPN: split tunnelling never makes a connect fail.
 * @param network whether the phone has a network at all, read before AUTO tries the servers.
 * @param dns the user's DNS choice, put into every config just before it is saved. If it cannot be
 *   read, the servers RouteVPN sent are used.
 */
class VpnController(
    private val account: VpnAccountSource,
    private val keys: DeviceKeySource,
    private val tunnel: TunnelGateway,
    private val locationPreference: LocationPreference,
    private val scope: CoroutineScope,
    private val versionCode: Int,
    private val memory: VpnSessionMemory = VpnSessionMemory(),
    private val now: () -> Long = System::currentTimeMillis,
    private val buildConfig: (String, Key, TunnelApps) -> Config = RouteConfig::build,
    private val appInfo: Flow<AppInfo> = emptyFlow(),
    private val splitTunnel: SplitTunnelSource = SplitTunnelSource.ALL_APPS,
    private val dns: DnsSource = DnsSource.DEFAULT,
    private val localSwitch: LocalSwitchSource = LocalSwitchSource.OFF,
    private val handshakes: HandshakeProbe = HandshakeProbe.NONE,
    private val network: NetworkPresence = NetworkPresence.ALWAYS,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val localPolicy: LocalSwitchPolicy = LocalSwitchPolicy(),
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow(
        VpnUiState(server = memory.server, connectedSince = memory.connectedSince),
    )
    val state: StateFlow<VpnUiState> = _state.asStateFlow()

    private val _effects = Channel<VpnEffect>(Channel.BUFFERED)

    /** One-shot effects; collect them while the screen is started. */
    val effects: Flow<VpnEffect> = _effects.receiveAsFlow()

    private var started = false
    private var ready = false
    private var sessionEnded = false

    /** The session this controller was made for is over: it does nothing any more. */
    val ended: Boolean
        get() = sessionEnded

    private var startJob: Job? = null
    private var loadJob: Job? = null
    private var connectJob: Job? = null

    /** Stops a connect or the tunnel ([stopThen]); the next connect waits for it. */
    private var stopJob: Job? = null
    private var prepareJob: Job? = null
    private var lastLoadAt: Long? = null

    /** When Connect was tapped before the controller was ready ([now]). */
    private var pendingConnect: Long? = null

    /** The screens between [onVisible] and [onHidden]; two for a moment when one replaces another. */
    private var visibleScreens = 0

    /** When the running connect was asked for ([now]). */
    private var connectTapAt = 0L

    /** The location list holds the Core's regions (stored or loaded), not only AUTO. */
    private var locationsKnown = false

    /** The last load failed: the next CONNECTED loads again. */
    private var lastLoadFailed = false

    /** True once the tunnel was seen down or a connect started here: the next CONNECTED starts the clock. */
    private var timeNextConnect = false

    /** A Core connect that reached the engine and waits for CONNECTED to be recorded. */
    private var pendingRecord: SwitchRecord? = null

    /** When [pendingRecord]'s tap happened ([now]). */
    private var pendingTapAt = 0L

    /** The server of [pendingRecord] (public key). */
    private var pendingPeer: String? = null

    /** The fleet servers that were silent before [pendingRecord]'s connect went to the Core. */
    private var pendingSilent: List<SilentServers.Attempt> = emptyList()

    /**
     * What ran before the local switch, set while the tunnel may run a fleet server that has not
     * answered yet (from applying a server until its handshake, or until the old config is put
     * back). A new location that cancels a switch halfway therefore still knows the config from
     * before the first tap: a later failure, or a connect through the Core (no usable server),
     * puts that back first instead of going through an unverified server. [stopTunnel] puts it back
     * when the attempt is stopped.
     */
    private var switchOrigin: BeforeSwitch? = null

    /**
     * The screen became visible. The first call restores the session, reads the remembered
     * location, loads subscription and locations and checks the app version; later calls refresh
     * the tunnel state and reload (at most every [RELOAD_INTERVAL_MILLIS]).
     */
    fun onVisible() {
        visibleScreens++
        if (!started) {
            started = true
            scope.launch { tunnel.status.filterNotNull().collect(::onTunnelStatus) }
            scope.launch {
                // The store reports its own read errors as EMPTY; anything else only loses the links.
                appInfo.catch { }.collect { info -> _state.update { it.copy(appInfo = info) } }
            }
            // The first value is what happened before this screen.
            scope.launch { tunnel.switchedOff.drop(1).collect { onSwitchedOff() } }
            startJob = scope.launch { firstStart() }
            return
        }
        if (!ready || sessionEnded) return
        scope.launch { refreshTunnel() }
        val last = lastLoadAt
        if (last == null || now() - last >= RELOAD_INTERVAL_MILLIS) load()
    }

    /** The screen of the last [onVisible] is not visible any more. */
    fun onHidden() {
        visibleScreens--
    }

    /**
     * One more screen shows this controller ([VpnControllerHost]): it asks about a required update
     * itself, because an earlier one may have taken that prompt with it.
     */
    fun onScreenOpened() {
        if (ready && !sessionEnded) scope.launch { checkAppVersion() }
    }

    /** Retry after a failed load. */
    fun retryLoad() {
        if (ready && !sessionEnded) load()
    }

    /** The user tapped CONNECT (consent already granted) or Retry on a connect error. */
    fun connect() = connect(now())

    private fun connect(tapAt: Long) {
        if (sessionEnded || connectJob?.isActive == true || !_state.value.canConnect) return
        if (!ready) {
            pendingConnect = tapAt
            return
        }
        val stopping = stopJob
        connectJob = scope.launch {
            stopping?.join()
            runConnect(tapAt)
        }
    }

    /** Returns once no connect or disconnect runs; at once if there is none. */
    suspend fun awaitIdle() {
        while (true) {
            val job = listOfNotNull(connectJob, stopJob, startJob.takeIf { pendingConnect != null }).firstOrNull { it.isActive } ?: return
            job.join()
        }
    }

    /** The user tapped CANCEL or DISCONNECT: stop a running connect, then bring the tunnel down. */
    fun disconnect() {
        pendingConnect = null
        closePendingRecord()
        stopThen { if (!stopTunnel()) notice(VpnNotice.DisconnectFailed) }
    }

    /** The tile switched the tunnel off: Cancel for a connect in progress, which would start it again. */
    private fun onSwitchedOff() {
        if (connectJob?.isActive == true) disconnect()
    }

    /**
     * Called by the running connect before it starts the tunnel. A process frozen in the background may
     * run again hours later: the VPN must not come on then, without a tap.
     */
    private suspend fun stopIfAbandoned() {
        if (visibleScreens <= 0 && now() - connectTapAt > UNATTENDED_MILLIS) {
            log("Connect: stopped, no visible screen and the tap is too old")
            disconnect()
        }
        // Also a Cancel while the engine was busy.
        currentCoroutineContext().ensureActive()
    }

    /** Cancels a running connect; once it has stopped, runs [block]. One at a time, in order. */
    private fun stopThen(block: suspend () -> Unit): Job {
        val previous = stopJob
        val connecting = connectJob
        connecting?.cancel()
        return scope.launch {
            previous?.join()
            connecting?.join()
            block()
        }.also { stopJob = it }
    }

    /**
     * Brings the tunnel down. After an attempt stopped halfway the unverified server must not stay
     * the saved config either (the tile, Always-on and the offline fallback start it): what was saved
     * before is put back. False if the tunnel could not be brought down.
     */
    private suspend fun stopTunnel(): Boolean = withContext(NonCancellable) {
        val origin = switchOrigin
        val down = if (origin == null) tunnel.down() else putBack(origin)
        if (down) {
            switchOrigin = null
            memory.unanswered = false
        }
        down
    }

    /** The tunnel goes down and [origin]'s config is the saved one again. False if it stayed up. */
    private suspend fun putBack(origin: BeforeSwitch): Boolean {
        try {
            if (!tunnel.putBack(configToPutBack(origin))) return false
            setServer(origin.server)
        } catch (e: Exception) {
            log("Local switch: could not delete the tunnel (${e.javaClass.simpleName})")
        }
        return true
    }

    /** The user refused the system VPN dialog. */
    fun onConsentDenied() = notice(VpnNotice.ConsentDenied)

    /**
     * The user picked a location. It is remembered; if the tunnel is up or connecting, a config
     * for the new location is fetched and applied (reconnect).
     */
    fun selectLocation(code: String) {
        val value = LocationOption.normalize(code)
        if (value == _state.value.selected) return
        _state.update { it.copy(selected = value, recent = LocationPreference.pushRecent(it.recent, value)) }
        scope.launch {
            try {
                locationPreference.set(value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Only the remembered choice is lost; the screen keeps working.
            }
        }
        // While the tunnel is being stopped the choice is only remembered.
        if (stopJob?.isActive == true) return
        val running = connectJob?.takeIf { it.isActive }
        if (ready && !sessionEnded && (running != null || _state.value.tunnel != TunnelStatus.DOWN)) {
            val tapAt = now()
            running?.cancel()
            connectJob = scope.launch {
                running?.join()
                runConnect(tapAt)
            }
        }
    }

    private suspend fun firstStart() {
        try {
            account.restoreSession()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The state stays Unknown: the load below tries again.
        }
        val selected = try {
            LocationOption.normalize(locationPreference.get())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LocationOption.AUTO_CODE
        }
        val recent = try {
            locationPreference.recent()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        _state.update { it.copy(selected = selected, recent = recent) }
        ready = true
        scope.launch {
            account.session.collect { if (it is SessionState.SignedOut) onSignedOut() }
        }
        if (account.session.value is SessionState.SignedOut) return
        scope.launch { refreshTunnel() }
        showStored()
        load()
        scope.launch { checkAppVersion() }
        pendingConnect?.let { tapAt ->
            pendingConnect = null
            connect(tapAt)
        }
    }

    private fun load() {
        loadJob?.cancel()
        loadJob = scope.launch { runLoad() }
    }

    /** The copies stored at the last load, shown until the Core answers (no network). */
    private suspend fun showStored() {
        val subscription = readLocal(null) { account.cachedSubscription() }
        val locations = readLocal(null) { account.cachedLocations() }
        val server = if (memory.server == null) readLocal(null) { account.lastServer() } else null
        if (server != null && memory.server == null) memory.server = server
        if (!locations.isNullOrEmpty()) locationsKnown = true
        _state.update { s ->
            val plan = if (s.subscription == null && subscription != null) StoredPlan.asOf(subscription, wallClock()) else null
            s.copy(
                subscription = plan ?: s.subscription,
                access = plan?.let(SubscriptionAccess::of) ?: s.access,
                subscriptionStored = if (plan != null) true else s.subscriptionStored,
                locations = if (!locations.isNullOrEmpty() && s.locations == listOf(LocationOption.AUTO)) {
                    LocationOption.options(locations)
                } else {
                    s.locations
                },
                server = s.server ?: server,
            )
        }
    }

    private suspend fun runLoad() {
        _state.update { it.copy(loading = it.access == SubscriptionAccess.UNKNOWN && it.subscription == null) }
        val (subscription, locations) = coroutineScope {
            val subscription = async { safely { account.subscription() } }
            val locations = async { safely { account.locations() } }
            launch { refreshTunnel() }
            subscription.await() to locations.await()
        }
        if (locations is ApiResult.Success) {
            locationsKnown = true
            _state.update { it.copy(locations = LocationOption.options(locations.value)) }
        }
        val failure = subscription.takeIf { it !is ApiResult.Success } ?: locations.takeIf { it !is ApiResult.Success }
        // The session may have become readable only now (a busy Keystore at the start).
        if (failure != null && _state.value.subscription == null) showStored()
        val signedOut = isSignedOut()
        if (failure != null && ConnectErrorRouting.route(failure, true, signedOut) == ConnectRoute.SESSION_ENDED) {
            _state.update { it.copy(loading = false) }
            onSignedOut()
            return
        }
        // With a plan and regions on screen (stored or from an earlier load), a failed refresh
        // stays quiet: it is tried again later, and the screen keeps what it has.
        val haveSubscription = subscription is ApiResult.Success || _state.value.subscription != null
        val shownFailure = failure?.takeUnless { haveSubscription && locationsKnown }
        _state.update { it.copy(loading = false, loadError = shownFailure?.let { f -> ConnectErrorRouting.shown(f, signedOut) }) }
        lastLoadFailed = failure != null
        if (failure == null) lastLoadAt = now()
        if (subscription is ApiResult.Success) applySubscription(subscription.value)
    }

    private suspend fun applySubscription(dto: SubscriptionDto) {
        val access = SubscriptionAccess.of(dto)
        _state.update { it.copy(access = access, subscription = dto, subscriptionStored = false) }
        if (access == SubscriptionAccess.ACTIVE) {
            prepareInBackground()
            return
        }
        // The plan ended while the tunnel runs (e.g. started by Always-on): stop it and say why.
        val running = connectJob?.takeIf { it.isActive }
        if (running == null && (tunnel.status.value ?: TunnelStatus.DOWN) == TunnelStatus.DOWN) return
        stopThen {
            stopTunnel()
            notice(VpnNotice.SubscriptionEnded)
        }
    }

    private fun prepareInBackground() {
        if (prepareJob?.isActive == true || connectJob?.isActive == true || !mayTouchTunnel()) return
        if (tunnel.status.value != TunnelStatus.DOWN) return
        // A failure counts as nothing prepared: the connect does it.
        prepareJob = scope.launch { readLocal(Unit) { account.prepare() } }
    }

    private suspend fun checkAppVersion() {
        val result = safely { account.appConfig() }
        if (result is ApiResult.Success && UpdatePolicy.isUpdateRequired(result.value, versionCode)) {
            effect(VpnEffect.UpdateRequired(result.value.updateUrl))
        }
    }

    /** [tapAt]: when the user asked ([now]), for [SwitchRecord]. */
    private suspend fun runConnect(tapAt: Long) {
        _state.update { it.copy(working = true) }
        connectTapAt = tapAt
        prepareJob?.cancel()
        timeNextConnect = true
        closePendingRecord()
        try {
            val country = _state.value.selected
            // After a switch cancelled halfway, the state before the first tap.
            val fromDown = switchOrigin?.down ?: ((tunnel.status.value ?: TunnelStatus.DOWN) == TunnelStatus.DOWN)
            val viaCore = when (val local = connectLocally(country, tapAt, fromDown)) {
                LocalOutcome.Done -> return
                is LocalOutcome.UseCore -> local
            }
            // A switch cancelled halfway (or refused by the engine) may have left an unverified server running.
            switchOrigin?.let { origin -> if (!restoreAfterLocalFailure(origin)) return }
            connectThroughCore(country, tapAt, fromDown, viaCore)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Device key store or another local failure; never crash the screen.
            switchOrigin?.let { restoreAfterLocalFailure(it) }
            notice(VpnNotice.Engine(e))
        } finally {
            _state.update { it.copy(working = false) }
        }
    }

    /** `POST /vpn/connect` for [country] (no `region_code` for AUTO), as before local switching. */
    private suspend fun connectThroughCore(country: String, tapAt: Long, fromDown: Boolean, why: LocalOutcome.UseCore) {
        when (val result = safely { account.vpnConfig(country) }) {
            is ApiResult.Success -> {
                // The key the phone was registered with (the account layer may have just made it).
                val pair = try {
                    keys.getOrCreate()
                } catch (e: SecretUnavailableException) {
                    onConnectFailure(ApiResult.UnexpectedResponse(null, e), country)
                    return
                }
                val apps = tunnelApps()
                val config = try {
                    buildConfig(result.value.config, pair.privateKey, apps)
                } catch (e: BadConfigException) {
                    notice(VpnNotice.BadServerConfig)
                    return
                } catch (e: IOException) {
                    notice(VpnNotice.BadServerConfig)
                    return
                }
                stopIfAbandoned()
                val record = SwitchRecord(
                    path = ConnectPath.CORE,
                    coreReason = why.reason,
                    fromDown = fromDown,
                    serversTried = why.tried,
                    timeouts = why.timeouts,
                    refreshed = why.refreshed,
                    tapToUpMillis = null,
                    tapToHandshakeMillis = null,
                )
                // Waits for CONNECTED (onTunnelStatus); set first, the engine may be quick.
                pendingRecord = record
                pendingTapAt = tapAt
                pendingPeer = config.peers.singleOrNull()?.publicKey?.toBase64()
                pendingSilent = why.silent
                val before = memory.unanswered
                memory.unanswered = true
                if (startTunnel(config, result.value.server)) {
                    pendingRecord?.let { pendingRecord = it.copy(tapToUpMillis = now() - tapAt) }
                } else {
                    pendingRecord = null
                    // What ran before runs on; but not if the session ended between saving and starting.
                    if (mayTouchTunnel()) memory.unanswered = before
                }
            }
            else -> {
                // No server answered and the Core refuses: the phone may have no access any more. Then
                // the profile goes, and the next tap gets the Core's reason at once.
                if (why.reason == CoreReason.LOCAL_FAILED && result is ApiResult.Failure) {
                    localSwitch.refreshAfterRefusal()
                }
                onConnectFailure(result, country)
            }
        }
    }

    /** What [connectLocally] ended with. */
    private sealed interface LocalOutcome {
        /** Connected locally, or the session ended: nothing more to do. */
        data object Done : LocalOutcome

        /** Go through the Core; the counts are for [SwitchRecord], [silent] for [SilentServers]. */
        data class UseCore(
            val reason: CoreReason,
            val tried: Int = 0,
            val timeouts: Int = 0,
            val refreshed: Boolean = false,
            val silent: List<SilentServers.Attempt> = emptyList(),
        ) : LocalOutcome
    }

    /** A fleet server with its config, ready to apply. */
    private class Candidate(val server: NetworkServer, val config: Config, val peer: Key)

    /**
     * What ran before a local switch, put back by [restoreAfterLocalFailure] and [stopTunnel].
     * [config] is null if there was no tunnel.
     */
    private class BeforeSwitch(
        val down: Boolean,
        val config: Config?,
        val server: ServerDto?,
        val sentDns: List<String>?,
    )

    /**
     * The local connect or switch to [location], AUTO or a region (see the class comment).
     * Cancellable while it waits for a handshake or the refresh: the config applied last stays until
     * [stopTunnel] or a new location replaces it; applying and restoring are not cancellable halfway.
     */
    private suspend fun connectLocally(location: String, tapAt: Long, fromDown: Boolean): LocalOutcome {
        val auto = location == LocationOption.AUTO_CODE
        if (!readLocal(false) { localSwitch.enabled() }) return LocalOutcome.UseCore(CoreReason.DISABLED)
        if (auto && !hasNetwork()) return LocalOutcome.UseCore(CoreReason.NO_NETWORK)
        val profile = readLocal(null) { if (auto) localSwitch.profileForAuto() else localSwitch.profile() }
            ?: return LocalOutcome.UseCore(CoreReason.NO_PROFILE)
        if (auto && !profile.hasAutoRanks) return LocalOutcome.UseCore(CoreReason.AUTO)
        if (!auto && profile.serversIn(location).isEmpty()) return LocalOutcome.UseCore(CoreReason.NO_SERVER_IN_REGION)
        val pair = readLocal(null) { localSwitch.deviceKey() } ?: return LocalOutcome.UseCore(CoreReason.NO_DEVICE_KEY)
        var candidates = candidates(profile, location, pair)
        if (candidates.isEmpty()) return LocalOutcome.UseCore(CoreReason.NO_USABLE_SERVER)
        val before = switchOrigin ?: try {
            BeforeSwitch(fromDown, tunnel.savedConfig(), memory.server, readLocal(null) { dns.sent() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // It could not be put back, and must not be taken for "there was none".
            log("Local switch: the saved config cannot be read (${e.javaClass.simpleName}); asking the Core")
            return LocalOutcome.UseCore(CoreReason.SAVED_CONFIG_UNREADABLE)
        }
        var tried = 0
        var timeouts = 0
        var unresolved = 0
        var refreshed = false
        // Also for a chosen region: the same server on the same network would be silent for AUTO too.
        val silent = mutableListOf<SilentServers.Attempt>()
        while (true) {
            for ((index, candidate) in candidates.withIndex()) {
                // The network can go away while the servers are tried: the others need no 3 s each.
                if (auto && index > 0 && !hasNetwork()) break
                if (!mayTouchTunnel()) return LocalOutcome.Done
                // Read for every server: the user may change the apps meanwhile.
                val config = withApps(candidate.config, tunnelApps())
                stopIfAbandoned()
                tried++
                val since = wallClock()
                switchOrigin = before
                when (val applied = applyTunnel(config, candidate.server.toServerDto())) {
                    ApplyResult.SessionEnded -> return LocalOutcome.Done
                    is ApplyResult.Failed -> {
                        // The engine tries for about 10 s: one more server, then names do not work here.
                        if (applied.error.isUnresolvedName() && ++unresolved < MAX_UNRESOLVED) {
                            log("Local switch: a server's name could not be looked up")
                            continue
                        }
                        log("Local switch: the engine refused a config (${applied.error.javaClass.simpleName}); asking the Core")
                        // runConnect puts the config from before back ([switchOrigin]), then asks the Core.
                        return LocalOutcome.UseCore(CoreReason.ENGINE_ERROR, tried, timeouts, refreshed, silent)
                    }
                    ApplyResult.Applied -> Unit
                }
                val upAt = now()
                val attempt = memory.silentServers.begin(candidate.server.serverPublicKey)
                if (awaitHandshake(candidate.peer, since)) {
                    memory.silentServers.answered(candidate.server.serverPublicKey, silent, now())
                    val record = SwitchRecord(
                        path = if (refreshed) ConnectPath.LOCAL_AFTER_REFRESH else ConnectPath.LOCAL,
                        coreReason = null,
                        fromDown = fromDown,
                        serversTried = tried,
                        timeouts = timeouts,
                        refreshed = refreshed,
                        tapToUpMillis = upAt - tapAt,
                        tapToHandshakeMillis = now() - tapAt,
                    )
                    switchOrigin = null
                    memory.unanswered = false
                    remember(record)
                    return LocalOutcome.Done
                }
                timeouts++
                silent += attempt
                log("Local switch: no handshake within ${localPolicy.handshakeTimeoutMillis} ms (server ${index + 1} of ${candidates.size})")
            }
            // Every server failed: what ran before carries the refresh and the Core connect.
            if (!restoreAfterLocalFailure(before)) return LocalOutcome.Done
            // AUTO asks the Core at once: it picks a server that works, or says why there is none.
            if (auto || refreshed) break
            refreshed = true
            val result = readLocal(ProfileRefreshResult.FAILED) { localSwitch.refreshAfterFailedSwitch() }
            // Only an answer that says "no profile for you" ends it; a throttled or failed refresh
            // leaves the stored profile, which gets its second round.
            val gone = result == ProfileRefreshResult.NOT_AVAILABLE || result == ProfileRefreshResult.NO_DEVICE ||
                result == ProfileRefreshResult.UNAUTHENTICATED
            val fresh = if (gone) null else readLocal(null) { localSwitch.profile() }
            candidates = fresh?.let { candidates(it, location, pair) }.orEmpty()
            log("Local switch: refresh after $timeouts timeout(s): ${result.name.lowercase(Locale.ROOT)}, ${candidates.size} server(s) to try again")
            if (candidates.isEmpty()) break
        }
        log("Local switch: fell back to the Core after $tried server(s), $timeouts timeout(s)")
        return LocalOutcome.UseCore(CoreReason.LOCAL_FAILED, tried, timeouts, refreshed, silent)
    }

    /** Whether the phone has a network; true when it cannot be read. */
    private suspend fun hasNetwork(): Boolean = readLocal(true) { network.hasNetwork() }

    /**
     * The servers to try for [location] in [ServerOrder] (AUTO: at most
     * [LocalSwitchPolicy.maxAutoServers]), each with its config (for every app; [withApps] comes just
     * before it is applied); servers that do not build are left out.
     */
    private fun candidates(profile: NetworkProfile, location: String, pair: KeyPair): List<Candidate> {
        val auto = location == LocationOption.AUTO_CODE
        val ordered = if (auto) {
            val at = now()
            ServerOrder.auto(profile.servers) { memory.silentServers.isSilent(it.serverPublicKey, at) }
        } else {
            ServerOrder.rank(profile.deviceId, profile.serversIn(location))
        }
        val usable = ordered.asSequence().mapNotNull { server ->
            try {
                val config = LocalTunnelConfig.build(profile, server, pair.privateKey)
                Candidate(server, config, config.peers.single().publicKey)
            } catch (e: Exception) {
                // The message names the check, never a value.
                log("Local switch: skipped a server (${(e as? UnusableServerException)?.message ?: e.javaClass.simpleName})")
                null
            }
        }
        return usable.take(if (auto) localPolicy.maxAutoServers else Int.MAX_VALUE).toList()
    }

    /**
     * Waits until the running tunnel reports a handshake with [peer] at or after [since] (wall
     * clock), for at most [LocalSwitchPolicy.handshakeTimeoutMillis] from now.
     */
    private suspend fun awaitHandshake(peer: Key, since: Long): Boolean {
        val deadline = now() + localPolicy.handshakeTimeoutMillis
        while (true) {
            val at = try {
                handshakes.latestHandshakeMillis(peer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                0L
            }
            if (at > 0L && at >= since) return true
            val left = deadline - now()
            if (left <= 0L) return false
            sleep(minOf(localPolicy.pollIntervalMillis, left))
        }
    }

    /**
     * After every local attempt failed (or before a Core connect that follows a switch cancelled
     * halfway, see [switchOrigin]): puts back what ran before the switch, so the forced
     * refresh and the Core connect do not go into a tunnel whose server never answered (the app's
     * own requests use the VPN). A running tunnel gets its previous config again (one more
     * rebuild); a tunnel that was down goes down and keeps its previous saved config, for the tile,
     * Always-on and the offline fallback. False if the session ended (nothing more may happen).
     */
    private suspend fun restoreAfterLocalFailure(before: BeforeSwitch): Boolean = withContext(NonCancellable) {
        if (!mayTouchTunnel()) return@withContext false
        try {
            val config = if (before.down) null else configToPutBack(before)
            if (config != null) {
                tunnel.save(config)
                tunnel.up()
                setServer(before.server)
            } else if (!putBack(before)) {
                // Saving on a tunnel that is still up would start that config.
                log("Local switch: could not bring the tunnel down; the previous config was not stored again")
            }
        } catch (e: Exception) {
            log("Local switch: could not put the previous config back (${e.javaClass.simpleName})")
            // It ran before. The silent server must be neither running nor saved.
            putBack(before)
        }
        switchOrigin = null
        true
    }

    /** The config from before a switch; the user may have chosen other DNS servers or apps since it began. */
    private suspend fun configToPutBack(before: BeforeSwitch): Config? = before.config?.let { config ->
        val apps = readLocal(null) { splitTunnel.tunnelApps() }
        withApps(readLocal(config) { dns.restore(config, before.sentDns) }, apps ?: SplitTunnelRules.appsOf(config))
    }

    /** [config] for [apps]; as it is if it already is, or cannot be rewritten. */
    private fun withApps(config: Config, apps: TunnelApps): Config = try {
        if (SplitTunnelRules.appsOf(config) == apps) config else SplitTunnelRules.apply(config, apps)
    } catch (e: Exception) {
        config
    }

    private fun Exception.isUnresolvedName() =
        this is BackendException && reason == BackendException.Reason.DNS_RESOLUTION_FAILURE

    /** A local read; a failure counts as [fallback] (the Core path then runs). */
    private suspend fun <T> readLocal(fallback: T, read: suspend () -> T): T = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        fallback
    }

    /**
     * The server of the config just saved: shown, kept for the process and stored for the account
     * (in the background, so a connect never waits for the write).
     */
    private fun setServer(server: ServerDto?) {
        memory.server = server
        _state.update { it.copy(server = server) }
        scope.launch { readLocal(Unit) { account.rememberServer(server) } }
    }

    private fun NetworkServer.toServerDto() = ServerDto(regionCode, countryCode, city.ifEmpty { null })

    private fun remember(record: SwitchRecord) {
        memory.switches.add(record)
        log(record.logLine())
    }

    /** Records a Core connect still waiting for CONNECTED, without a handshake time. */
    private fun closePendingRecord() {
        pendingRecord?.let(::remember)
        pendingRecord = null
    }

    private sealed interface ApplyResult {
        data object Applied : ApplyResult

        data object SessionEnded : ApplyResult

        data class Failed(val error: Exception) : ApplyResult
    }

    /**
     * Saves and starts the tunnel. Not cancellable: Cancel waits for it, then brings it down.
     * Does nothing once the session has ended (log out or account deletion while the connect was
     * in flight): sign-out deletes the tunnel and the device key, and must not find a new one.
     */
    private suspend fun applyTunnel(config: Config, server: ServerDto): ApplyResult = withContext(NonCancellable) {
        try {
            if (!mayTouchTunnel()) return@withContext ApplyResult.SessionEnded
            tunnel.save(withDns(config))
            setServer(server)
            if (!mayTouchTunnel()) return@withContext ApplyResult.SessionEnded
            tunnel.up()
            ApplyResult.Applied
        } catch (e: Exception) {
            ApplyResult.Failed(e)
        }
    }

    /** [applyTunnel] for a Core config: an engine failure is shown. True if the tunnel is up with it. */
    private suspend fun startTunnel(config: Config, server: ServerDto): Boolean =
        when (val result = applyTunnel(config, server)) {
            ApplyResult.Applied -> true
            ApplyResult.SessionEnded -> false
            is ApplyResult.Failed -> {
                notice(VpnNotice.Engine(result.error))
                false
            }
        }

    private suspend fun onConnectFailure(result: ApiResult<*>, country: String) {
        val signedOut = isSignedOut()
        val route = ConnectErrorRouting.route(result, country == LocationOption.AUTO_CODE, signedOut)
        when (route) {
            ConnectRoute.SUBSCRIPTION_REQUIRED -> {
                // The Core does not say whether a plan ended or never existed; the last load does.
                val known = _state.value.subscription
                val access = if (known == null || SubscriptionAccess.of(known.copy(active = false)) == SubscriptionAccess.NONE) {
                    SubscriptionAccess.NONE
                } else {
                    SubscriptionAccess.EXPIRED
                }
                // The Core said so: no longer only the stored copy.
                _state.update { it.copy(access = access, subscriptionStored = false) }
                load()
            }
            ConnectRoute.DEVICE_LIMIT -> {
                effect(VpnEffect.OpenDevicesForLimit)
                return
            }
            ConnectRoute.SESSION_ENDED -> {
                onSignedOut()
                return
            }
            ConnectRoute.RETRY -> if (result is ApiResult.NetworkError) {
                stopIfAbandoned()
                if (useSavedConfig()) return
            }
            ConnectRoute.TRY_AUTO, ConnectRoute.MESSAGE -> Unit
        }
        notice(VpnNotice.Api(ConnectErrorRouting.shown(result, signedOut), ConnectErrorRouting.noticeAction(route)))
    }

    /**
     * The API cannot be reached (offline, or Always-on lockdown blocks it while the tunnel is
     * down): start the last saved config, as Always-on and the tile would. False if there is none
     * or it did not start.
     */
    private suspend fun useSavedConfig(): Boolean = withContext(NonCancellable) {
        if ((tunnel.status.value ?: TunnelStatus.DOWN) != TunnelStatus.DOWN) return@withContext false
        if (!mayTouchTunnel()) return@withContext false
        try {
            if (!tunnel.hasSavedConfig()) return@withContext false
            memory.unanswered = true
            tunnel.up()
            notice(VpnNotice.UsedSavedConfig)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** The split-tunnelling apps for this connect; every app if the setting cannot be read. */
    private suspend fun tunnelApps(): TunnelApps = try {
        splitTunnel.tunnelApps()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TunnelApps.All
    }

    /** [config] with the user's DNS servers; as it is if the setting cannot be read. */
    private suspend fun withDns(config: Config): Config = try {
        dns.apply(config)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        config
    }

    private suspend fun refreshTunnel() {
        try {
            tunnel.refresh()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The gateway keeps its last status; nothing to show.
        }
    }

    /** Runs an account call; an exception the API layer did not map becomes UnexpectedResponse. */
    private suspend fun <T> safely(call: suspend () -> ApiResult<T>): ApiResult<T> = try {
        call()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ApiResult.UnexpectedResponse(null, e)
    }

    private fun onTunnelStatus(status: TunnelStatus) {
        when (status) {
            TunnelStatus.DOWN -> {
                memory.connectedSince = null
                timeNextConnect = true
            }
            TunnelStatus.CONNECTING -> Unit
            TunnelStatus.CONNECTED -> {
                if (timeNextConnect) {
                    if (memory.connectedSince == null) memory.connectedSince = now()
                    timeNextConnect = false
                }
                memory.unanswered = false
                pendingRecord?.let { pending ->
                    pendingRecord = null
                    remember(pending.copy(tapToHandshakeMillis = now() - pendingTapAt))
                    pendingPeer?.let { memory.silentServers.answered(it, pendingSilent, now()) }
                }
                // A load that failed (offline, or Always-on lockdown with the tunnel down) can work now.
                if (lastLoadFailed && ready && !sessionEnded) load()
            }
        }
        _state.update { it.copy(tunnel = status, connectedSince = memory.connectedSince) }
    }

    private fun isSignedOut() = account.session.value is SessionState.SignedOut

    /** False once the session ended or sign-out started ([VpnSessionMemory.signingOut]): no config may be applied then. */
    private fun mayTouchTunnel() = !sessionEnded && !isSignedOut() && !memory.signingOut

    /**
     * The session ended (refresh token rejected, log out or account deletion elsewhere): stop a
     * connect and open login. A running VPN is left alone (product rule; sign-out brings it down
     * itself), but not one started here whose server has not answered, a fleet server or the Core's:
     * login would go into it.
     */
    private fun onSignedOut() {
        if (sessionEnded) return
        sessionEnded = true
        pendingConnect = null
        prepareJob?.cancel()
        stopThen { if (switchOrigin != null || memory.unanswered) stopTunnel() }
        memory.silentServers.forgetAll()
        effect(VpnEffect.SessionEnded)
    }

    private fun notice(notice: VpnNotice) = effect(VpnEffect.Notice(notice))

    private fun effect(effect: VpnEffect) {
        _effects.trySend(effect)
    }

    companion object {
        /** Coming back to the screen reloads subscription and locations at most this often. */
        const val RELOAD_INTERVAL_MILLIS = 30_000L

        /** How long after the tap a connect without a visible screen may still start the tunnel. */
        const val UNATTENDED_MILLIS = 60_000L

        /** A local connect ends when the names of this many servers cannot be looked up. */
        private const val MAX_UNRESOLVED = 2
    }
}
