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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.appinfo.AppInfo
import org.amnezia.awg.config.BadConfigException
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.splittunnel.TunnelApps
import java.io.IOException

/**
 * What outlives one VPN screen inside the process: the server of the last config and when the
 * tunnel connected. Not persisted (no secrets either way).
 */
class VpnSessionMemory {
    @Volatile
    var server: ServerDto? = null

    @Volatile
    var connectedSince: Long? = null

    companion object {
        /** The instance the app uses. */
        val process = VpnSessionMemory()
    }
}

/**
 * Logic of the VPN home screen, in plain Kotlin (JVM-tested; `VpnViewModel` only wires it up).
 *
 * Connect flow: the account layer registers the phone if needed and asks the Core for a
 * connection in the selected location (`POST /vpn/connect`, then `GET /vpn/connections/{id}`
 * until the server confirmed it) -> the phone's own private key and the split-tunnelling apps
 * ([SplitTunnelSource]) are added and the text parsed by the engine's parser ([RouteConfig]) ->
 * the single "RouteVPN" tunnel is created or updated -> brought up. VPN consent is asked by the
 * screen before [connect]. Saving and starting the tunnel are not cancellable halfway, so the
 * engine and `TunnelManager` never disagree; Cancel waits for them and then brings the tunnel down.
 *
 * All work runs in [scope] (the ViewModel's, on the main thread); the gateway and the account
 * layer move blocking work off it themselves.
 *
 * @param now monotonic clock for [VpnUiState.connectedSince] (SystemClock.elapsedRealtime on Android).
 * @param appInfo the stored links and texts (`AppInfoRepository.appInfo`), shown as
 *   [VpnUiState.appInfo] (the Renew link). The version check refreshes them.
 * @param splitTunnel which apps use the tunnel, read at every connect (after the Core answered,
 *   just before the config is built) and passed to [buildConfig]. If it cannot be read, every app
 *   uses the VPN: split tunnelling never makes a connect fail.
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
    private var loadJob: Job? = null
    private var connectJob: Job? = null
    private var lastLoadAt: Long? = null
    private var pendingConnect = false

    /** True once the tunnel was seen down or a connect started here: the next CONNECTED starts the clock. */
    private var timeNextConnect = false

    /**
     * The screen became visible. The first call restores the session, reads the remembered
     * location, loads subscription and locations and checks the app version; later calls refresh
     * the tunnel state and reload (at most every [RELOAD_INTERVAL_MILLIS]).
     */
    fun onVisible() {
        if (!started) {
            started = true
            scope.launch { tunnel.status.filterNotNull().collect(::onTunnelStatus) }
            scope.launch {
                // The store reports its own read errors as EMPTY; anything else only loses the links.
                appInfo.catch { }.collect { info -> _state.update { it.copy(appInfo = info) } }
            }
            scope.launch { firstStart() }
            return
        }
        if (!ready || sessionEnded) return
        scope.launch { refreshTunnel() }
        val last = lastLoadAt
        if (last == null || now() - last >= RELOAD_INTERVAL_MILLIS) load()
    }

    /** Retry after a failed load. */
    fun retryLoad() {
        if (ready && !sessionEnded) load()
    }

    /** The user tapped CONNECT (consent already granted) or Retry on a connect error. */
    fun connect() {
        if (sessionEnded || connectJob?.isActive == true || !_state.value.canConnect) return
        if (!ready) {
            pendingConnect = true
            return
        }
        connectJob = scope.launch { runConnect() }
    }

    /** The user tapped CANCEL or DISCONNECT: stop a running connect, then bring the tunnel down. */
    fun disconnect() {
        pendingConnect = false
        val job = connectJob
        job?.cancel()
        scope.launch {
            job?.join()
            if (!withContext(NonCancellable) { tunnel.down() }) notice(VpnNotice.DisconnectFailed)
        }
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
        _state.update { it.copy(selected = value) }
        scope.launch {
            try {
                locationPreference.set(value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Only the remembered choice is lost; the screen keeps working.
            }
        }
        val running = connectJob?.takeIf { it.isActive }
        if (ready && !sessionEnded && (running != null || _state.value.tunnel != TunnelStatus.DOWN)) {
            running?.cancel()
            connectJob = scope.launch {
                running?.join()
                runConnect()
            }
        }
    }

    private suspend fun firstStart() {
        try {
            account.restoreSession()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The session manager treats an unreadable session as signed out; state says so.
        }
        val selected = try {
            LocationOption.normalize(locationPreference.get())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LocationOption.AUTO_CODE
        }
        _state.update { it.copy(selected = selected) }
        ready = true
        scope.launch {
            account.session.collect { if (it is SessionState.SignedOut) onSignedOut() }
        }
        if (account.session.value is SessionState.SignedOut) return
        scope.launch { refreshTunnel() }
        load()
        scope.launch { checkAppVersion() }
        if (pendingConnect) {
            pendingConnect = false
            connect()
        }
    }

    private fun load() {
        loadJob?.cancel()
        loadJob = scope.launch { runLoad() }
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
            _state.update { it.copy(locations = LocationOption.options(locations.value)) }
        }
        val failure = subscription.takeIf { it !is ApiResult.Success } ?: locations.takeIf { it !is ApiResult.Success }
        val signedOut = isSignedOut()
        if (failure != null && ConnectErrorRouting.route(failure, true, signedOut) == ConnectRoute.SESSION_ENDED) {
            _state.update { it.copy(loading = false) }
            onSignedOut()
            return
        }
        _state.update { it.copy(loading = false, loadError = failure?.let { f -> ConnectErrorRouting.shown(f, signedOut) }) }
        if (failure == null) lastLoadAt = now()
        if (subscription is ApiResult.Success) applySubscription(subscription.value)
    }

    private suspend fun applySubscription(dto: SubscriptionDto) {
        val access = SubscriptionAccess.of(dto)
        _state.update { it.copy(access = access, subscription = dto) }
        if (access == SubscriptionAccess.ACTIVE) return
        // The plan ended while the tunnel runs (e.g. started by Always-on): stop it and say why.
        val running = connectJob?.takeIf { it.isActive }
        if (running == null && (tunnel.status.value ?: TunnelStatus.DOWN) == TunnelStatus.DOWN) return
        running?.cancel()
        running?.join()
        withContext(NonCancellable) { tunnel.down() }
        notice(VpnNotice.SubscriptionEnded)
    }

    private suspend fun checkAppVersion() {
        val result = safely { account.appConfig() }
        if (result is ApiResult.Success && UpdatePolicy.isUpdateRequired(result.value, versionCode)) {
            effect(VpnEffect.UpdateRequired(result.value.updateUrl))
        }
    }

    private suspend fun runConnect() {
        _state.update { it.copy(working = true) }
        timeNextConnect = true
        try {
            val country = _state.value.selected
            when (val result = safely { account.vpnConfig(country) }) {
                is ApiResult.Success -> {
                    // The key the phone was registered with (the account layer may have just made it).
                    val pair = keys.getOrCreate()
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
                    startTunnel(config, result.value.server)
                }
                else -> onConnectFailure(result, country)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Device key store or another local failure; never crash the screen.
            notice(VpnNotice.Engine(e))
        } finally {
            _state.update { it.copy(working = false) }
        }
    }

    /**
     * Saves and starts the tunnel. Not cancellable: Cancel waits for it, then brings it down.
     * Does nothing once the session has ended (log out or account deletion while the connect was
     * in flight): sign-out deletes the tunnel and the device key, and must not find a new one.
     */
    private suspend fun startTunnel(config: Config, server: ServerDto) = withContext(NonCancellable) {
        try {
            if (sessionEnded || isSignedOut()) return@withContext
            tunnel.save(config)
            memory.server = server
            _state.update { it.copy(server = server) }
            if (sessionEnded || isSignedOut()) return@withContext
            tunnel.up()
        } catch (e: Exception) {
            notice(VpnNotice.Engine(e))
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
                _state.update { it.copy(access = access) }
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
            ConnectRoute.RETRY -> if (result is ApiResult.NetworkError && useSavedConfig()) return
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
        if (sessionEnded || isSignedOut()) return@withContext false
        try {
            if (!tunnel.hasSavedConfig()) return@withContext false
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
            TunnelStatus.CONNECTED -> if (timeNextConnect) {
                if (memory.connectedSince == null) memory.connectedSince = now()
                timeNextConnect = false
            }
        }
        _state.update { it.copy(tunnel = status, connectedSince = memory.connectedSince) }
    }

    private fun isSignedOut() = account.session.value is SessionState.SignedOut

    /**
     * The session ended (refresh token rejected, log out or account deletion elsewhere): stop a
     * connect that has not reached the engine yet and open login. A running VPN is left alone
     * (product rule); sign-out brings it down itself.
     */
    private fun onSignedOut() {
        if (sessionEnded) return
        sessionEnded = true
        pendingConnect = false
        connectJob?.cancel()
        effect(VpnEffect.SessionEnded)
    }

    private fun notice(notice: VpnNotice) = effect(VpnEffect.Notice(notice))

    private fun effect(effect: VpnEffect) {
        _effects.trySend(effect)
    }

    companion object {
        /** Coming back to the screen reloads subscription and locations at most this often. */
        const val RELOAD_INTERVAL_MILLIS = 30_000L
    }
}
