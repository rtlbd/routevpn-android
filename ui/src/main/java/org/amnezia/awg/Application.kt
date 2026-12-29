/*
 * Copyright © 2017-2023 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.StrictMode
import android.os.StrictMode.ThreadPolicy
import android.os.StrictMode.VmPolicy
import android.os.SystemClock
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import org.amnezia.awg.account.AccountContainer
import org.amnezia.awg.account.network.RouteTunnelLink
import org.amnezia.awg.backend.Backend
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.configStore.FileConfigStore
import org.amnezia.awg.model.TunnelManager
import org.amnezia.awg.splittunnel.InstalledAppsConfigStore
import org.amnezia.awg.util.NetworkState
import org.amnezia.awg.util.NetworkType
import org.amnezia.awg.util.applicationScope
import org.amnezia.awg.vpn.ConnectionClock
import org.amnezia.awg.vpn.LegacyTunnelCleanup
import org.amnezia.awg.vpn.RouteTunnel
import org.amnezia.awg.vpn.VpnSessionMemory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import java.lang.ref.WeakReference
import java.util.Locale

class Application : android.app.Application() {
    private val futureBackend = CompletableDeferred<Backend>()
    private val coroutineScope = CoroutineScope(Job() + Dispatchers.Main.immediate)
    private var backend: Backend? = null
    private lateinit var preferencesDataStore: DataStore<Preferences>
    private lateinit var tunnelManager: TunnelManager
    private lateinit var networkState: NetworkState

    override fun attachBaseContext(context: Context) {
        super.attachBaseContext(context)
        if (BuildConfig.MIN_SDK_VERSION > Build.VERSION.SDK_INT) {
            @Suppress("UnsafeImplicitIntentLaunch")
            val intent = Intent(Intent.ACTION_MAIN)
            intent.addCategory(Intent.CATEGORY_HOME)
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            System.exit(0)
        }
    }

    /**
     * RouteVPN always runs the userspace engine (GoBackend). The kernel-module backend
     * (AwgQuickBackend, root) stays in :tunnel but the app no longer offers it.
     */
    private fun createBackend(): Backend {
        val backend = GoBackend(applicationContext)
        GoBackend.setAlwaysOnCallback { get().applicationScope.launch { get().tunnelManager.restoreState(true) } }
        return backend
    }

    override fun onCreate() {
        Log.i(TAG, USER_AGENT)
        super.onCreate()
        preferencesDataStore = PreferenceDataStoreFactory.create { applicationContext.preferencesDataStoreFile("settings") }
        // The RouteVPN screens are always dark (Theme.RouteVPN); night resources match them.
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        // Saved configs never name an uninstalled app (split tunnelling), so a restore cannot fail on one.
        tunnelManager = TunnelManager(InstalledAppsConfigStore.forApp(applicationContext, FileConfigStore(applicationContext)))
        tunnelManager.onCreate()
        // Tunnels from the removed classic screens (QR/file imports) are deleted once loaded;
        // only the RouteVPN-owned "RouteVPN" tunnel stays.
        LegacyTunnelCleanup.start(coroutineScope)
        // RouteVPN: keeps the fleet network profile fresh (account/network); reads only, never
        // changes the tunnel.
        coroutineScope.launch(Dispatchers.Default) {
            try {
                getAccount().networkProfileRefresher?.start(coroutineScope + Dispatchers.Default)
            } catch (e: Throwable) {
                Log.e(TAG, "Network profile refresh not started: ${e.javaClass.simpleName}")
            }
        }

        // RouteVPN: a tunnel restored below (Always-on, boot) may leave its DNS queries to the app.
        coroutineScope.launch(Dispatchers.Default) {
            try {
                getAccount().dns.applier.start()
            } catch (e: Throwable) {
                Log.e(TAG, "Encrypted DNS not started: ${e.javaClass.simpleName}")
            }
        }

        // RouteVPN: the connection time of the RouteVPN tunnel whoever started it, and fresh API
        // connections whenever the tunnel goes up or down.
        val clock = ConnectionClock(VpnSessionMemory.process, SystemClock::elapsedRealtime) { dropApiConnections() }
        coroutineScope.launch {
            try {
                RouteTunnelLink.flow(tunnelManager).collect(clock::onLink)
            } catch (e: Throwable) {
                Log.e(TAG, "Connection clock stopped: ${e.javaClass.simpleName}")
            }
        }

        // Initialize network state monitor for auto-reconnection
        networkState = NetworkState(applicationContext) { oldType, newType ->
            Log.i(TAG, "NetworkState callback: Network changed: $oldType -> $newType")
            onNetworkChange(oldType, newType)
        }

        coroutineScope.launch(Dispatchers.IO) {
            try {
                backend = createBackend()
                futureBackend.complete(backend!!)
                networkState.bindNetworkListener()
            } catch (e: Throwable) {
                Log.e(TAG, Log.getStackTraceString(e))
            }
        }

        if (BuildConfig.DEBUG) {
            StrictMode.setVmPolicy(VmPolicy.Builder().detectAll().penaltyLog().build())
            StrictMode.setThreadPolicy(ThreadPolicy.Builder().detectAll().penaltyLog().build())
        }
    }

    /** Closes the RouteVPN API's pooled connections (see `AccountContainer.dropApiConnections`). */
    private fun dropApiConnections() {
        try {
            getAccount().dropApiConnections()
        } catch (e: Throwable) {
            Log.w(TAG, "Could not drop API connections: ${e.javaClass.simpleName}")
        }
    }

    override fun onTerminate() {
        networkState.unbindNetworkListener()
        coroutineScope.cancel()
        super.onTerminate()
    }

    /**
     * Called when network changes (e.g., WiFi to Mobile or vice versa).
     * Reconnects active tunnels to ensure VPN connection works on new network.
     */
    private fun onNetworkChange(oldType: NetworkType, newType: NetworkType) {
        Log.i(TAG, "onNetworkChange called: $oldType -> $newType")
        // RouteVPN: connections opened on the previous network would fail the next API request.
        dropApiConnections()
        // RouteVPN: servers that were silent on the previous network may answer on the next one. Also
        // when the network is lost: the next one is not always reported.
        VpnSessionMemory.process.silentServers.forgetAll()

        if (newType == NetworkType.NONE) {
            Log.i(TAG, "Network lost, waiting for new connection...")
            return
        }

        // RouteVPN: refresh the fleet network profile once the new network has settled.
        coroutineScope.launch(Dispatchers.Default) {
            try {
                getAccount().networkProfileRefresher?.onNetworkChange()
            } catch (e: Throwable) {
                Log.e(TAG, "Network profile refresh failed: ${e.javaClass.simpleName}")
            }
        }

        coroutineScope.launch {
            try {
                val activeTunnels = tunnelManager.getTunnels().filter { 
                    it.state == org.amnezia.awg.backend.Tunnel.State.UP 
                }

                if (activeTunnels.isEmpty()) {
                    Log.d(TAG, "No active tunnels, skipping reconnection")
                    return@launch
                }

                Log.i(TAG, "Reconnecting ${activeTunnels.size} tunnel(s) after network change: $oldType -> $newType")

                for (tunnel in activeTunnels) {
                    try {
                        Log.d(TAG, "Reconnecting tunnel: ${tunnel.name}")
                        // Toggle tunnel off and on (500 ms apart) to reconnect; RouteVPN: under
                        // RouteTunnel.lock, never at the same time as a connect or a split-tunnelling apply.
                        RouteTunnel.reconnect(tunnel, 500)
                        Log.i(TAG, "Successfully reconnected tunnel: ${tunnel.name}")
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to reconnect tunnel ${tunnel.name}", e)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error during network change handling", e)
            }
        }
    }

    companion object {
        val USER_AGENT = String.format(Locale.ENGLISH, "AmneziaWG/%s (Android %d; %s; %s; %s %s; %s)", BuildConfig.VERSION_NAME, Build.VERSION.SDK_INT, if (Build.SUPPORTED_ABIS.isNotEmpty()) Build.SUPPORTED_ABIS[0] else "unknown ABI", Build.BOARD, Build.MANUFACTURER, Build.MODEL, Build.FINGERPRINT)
        private const val TAG = "AmneziaWG/Application"
        private lateinit var weakSelf: WeakReference<Application>

        fun get(): Application {
            return weakSelf.get()!!
        }

        suspend fun getBackend() = get().futureBackend.await()

        fun getPreferencesDataStore() = get().preferencesDataStore

        fun getTunnelManager() = get().tunnelManager

        fun getCoroutineScope() = get().coroutineScope

        fun getNetworkState() = get().networkState

        /**
         * RouteVPN account layer, created on first use. That is every process start (boot, Always-on,
         * tile included): LegacyTunnelCleanup reads the tunnel ownership mark from the account DataStore.
         */
        fun getAccount(): AccountContainer = AccountContainer.get(get())
    }

    init {
        weakSelf = WeakReference(this)
    }
}
