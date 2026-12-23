/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import org.amnezia.awg.Application
import org.amnezia.awg.BuildConfig
import org.amnezia.awg.account.store.SelectedLocationStore

/**
 * VPN home screen state holder. Thin: it wires [VpnController] to the app's account layer and
 * the RouteVPN tunnel, and keeps it across configuration changes. Holds no Context or View.
 *
 * Only create it when `Application.getAccount().isAvailable` (the repository throws otherwise).
 */
class VpnViewModel : ViewModel() {
    private val account = Application.getAccount()
    private val gateway = RouteTunnelGateway(Application.getTunnelManager())

    private val controller = VpnController(
        account = RepositoryVpnAccountSource(account.repository, account.appInfoRepository::appConfig),
        keys = DeviceKeySource { account.deviceKeys.getOrCreate() },
        tunnel = gateway,
        locationPreference = StoreLocationPreference(account.selectedLocation),
        scope = viewModelScope,
        versionCode = BuildConfig.VERSION_CODE,
        memory = VpnSessionMemory.process,
        now = SystemClock::elapsedRealtime,
        appInfo = account.appInfoRepository.appInfo,
        splitTunnel = account.splitTunnel.source,
        dns = account.dns.applier,
        localSwitch = ProfileLocalSwitchSource(account.networkProfiles, account.deviceKeys),
        handshakes = gateway,
        wallClock = System::currentTimeMillis,
        // Outcome categories, counts and times only (no region, key, endpoint or config).
        log = { message -> Log.i(TAG, message) },
    )

    val state: StateFlow<VpnUiState> = controller.state
    val effects: Flow<VpnEffect> = controller.effects

    /** Download and upload while connected, null otherwise. Reads the engine only while collected. */
    val traffic: Flow<Traffic?> = TrafficFeed(gateway::trafficTotals, SystemClock::elapsedRealtime)
        .of(controller.state.map { it.look == VpnLook.ON })

    fun onVisible() = controller.onVisible()

    fun retryLoad() = controller.retryLoad()

    /** Call only after VPN consent was granted. */
    fun connect() = controller.connect()

    fun disconnect() = controller.disconnect()

    fun onConsentDenied() = controller.onConsentDenied()

    fun selectLocation(code: String) = controller.selectLocation(code)

    override fun onCleared() {
        gateway.close()
    }

    private companion object {
        const val TAG = "AmneziaWG/VpnController"
    }
}

/** [LocationPreference] stored in the account DataStore (cleared on sign-out). */
private class StoreLocationPreference(private val store: SelectedLocationStore) : LocationPreference {
    override suspend fun get(): String = store.get()

    override suspend fun set(code: String) = store.set(code)

    override suspend fun recent(): List<String> = store.recent()
}
