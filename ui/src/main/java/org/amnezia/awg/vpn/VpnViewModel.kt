/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.BuildConfig
import org.amnezia.awg.account.store.SelectedLocationStore
import org.amnezia.awg.appinfo.AppBanner

/** The controller and the gateway it works through, made and closed together ([VpnControllerHost]). */
private class VpnScreenParts(scope: CoroutineScope) {
    private val account = Application.getAccount()
    val gateway = RouteTunnelGateway(Application.getTunnelManager(), account.tunnelOwnership)

    val controller = VpnController(
        account = RepositoryVpnAccountSource(
            account.repository, account.appInfoRepository::appConfig, account.connectPreparer::run,
        ),
        keys = DeviceKeySource { account.deviceKeys.getOrCreate() },
        tunnel = gateway,
        locationPreference = StoreLocationPreference(account.selectedLocation),
        scope = scope,
        versionCode = BuildConfig.VERSION_CODE,
        memory = VpnSessionMemory.process,
        now = SystemClock::elapsedRealtime,
        appInfo = account.appInfoRepository.appInfo,
        splitTunnel = account.splitTunnel.source,
        dns = account.dns.applier,
        localSwitch = ProfileLocalSwitchSource(
            account.networkProfiles, account.deviceKeys, refused = { account.networkProfileRefresher?.onConnectRefused() },
        ),
        handshakes = gateway,
        network = SystemNetworkPresence(Application.get()),
        wallClock = System::currentTimeMillis,
        // Outcome categories, counts and times only (no region, key, endpoint or config).
        log = { message -> Log.i("AmneziaWG/VpnController", message) },
    )
}

/**
 * VPN home screen state holder. Thin: it shows the process's [VpnController] (wired to the app's
 * account layer and the RouteVPN tunnel in [VpnScreenParts]) and keeps it across configuration
 * changes. The controller outlives it while a connect runs ([VpnControllerHost]). Holds no Context
 * or View.
 *
 * Only create it when `Application.getAccount().isAvailable` (the repository throws otherwise).
 */
class VpnViewModel : ViewModel() {
    private val account = Application.getAccount()
    private val parts = host.acquire()
    private val controller = parts.controller

    val state: StateFlow<VpnUiState> = controller.state
    val effects: Flow<VpnEffect> = controller.effects

    /** Download and upload while connected, null otherwise. Reads the engine only while collected. */
    val traffic: Flow<Traffic?> = TrafficFeed(parts.gateway::trafficTotals, SystemClock::elapsedRealtime)
        .of(controller.state.map { it.look == VpnLook.ON })

    private val homeBanner = HomeBanner(
        banner = account.appInfoRepository.appInfo.map { it.homeBanner },
        closed = account.appInfoStore.closedHomeBanner,
        saveClosed = account.appInfoStore::setClosedHomeBanner,
        now = System::currentTimeMillis,
        log = { message, e -> Log.w(TAG_BANNER, message, e) },
    )

    /** The offer or news to show below the plan, null for none. */
    val banner: Flow<AppBanner?> = homeBanner.shown

    /** In the application scope: leaving the screen right after the tap must not lose it. */
    fun closeBanner(banner: AppBanner) {
        Application.getCoroutineScope().launch { homeBanner.close(banner) }
    }

    fun onVisible() {
        controller.onVisible()
        // So that a new or removed banner shows up when the user comes back to a screen that is
        // still alive. At most one call per AppInfoRepository.TTL_MILLIS, shared with the version check.
        viewModelScope.launch { account.appInfoRepository.refresh() }
        // Tunnel down and an old order of the servers for Auto: read it again, for the next connect.
        account.networkProfileRefresher?.onVisible()
    }

    fun onHidden() = controller.onHidden()

    fun retryLoad() = controller.retryLoad()

    /** Call only after VPN consent was granted. */
    fun connect() = controller.connect()

    fun disconnect() = controller.disconnect()

    fun onConsentDenied() = controller.onConsentDenied()

    fun selectLocation(code: String) = controller.selectLocation(code)

    override fun onCleared() {
        host.release(parts)
    }

    private companion object {
        val host = VpnControllerHost(
            parent = Application.getCoroutineScope(),
            controllerOf = VpnScreenParts::controller,
            close = { it.gateway.close() },
            create = ::VpnScreenParts,
        )

        const val TAG_BANNER = "AmneziaWG/HomeBanner"
    }
}

/** [LocationPreference] stored in the account DataStore (cleared on sign-out). */
private class StoreLocationPreference(private val store: SelectedLocationStore) : LocationPreference {
    override suspend fun get(): String = store.get()

    override suspend fun set(code: String) = store.set(code)

    override suspend fun recent(): List<String> = store.recent()
}
