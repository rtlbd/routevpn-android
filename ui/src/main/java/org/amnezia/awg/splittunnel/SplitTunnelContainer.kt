/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.amnezia.awg.vpn.RouteTunnel
import org.amnezia.awg.vpn.SplitTunnelSource
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Split tunnelling, wired by hand (routevpn-architecture: manual DI). One per process, created by
 * `AccountContainer` and reached as `Application.getAccount().splitTunnel`; usable in every build
 * (it needs no API).
 *
 * The split-tunnelling screen (`SplitTunnelViewModel`) uses [store], [applier], [catalog] and
 * [iconLoader]; the Settings row shows [summary]; the VPN screen reads [source] at every connect;
 * the receivers and the start-up cleanup use [maintenance] ([watchRemovedApps]).
 *
 * @param settings the app's `settings` DataStore (`Application.getPreferencesDataStore()`).
 * @param scope the application scope: applies outlive the screen that started them.
 */
class SplitTunnelContainer(
    context: Context,
    settings: DataStore<Preferences>,
    scope: CoroutineScope,
) {
    private val appContext: Context = context.applicationContext
    private val ownPackage: String = context.packageName
    private val watching = AtomicBoolean(false)

    /** The user's choice; kept after sign-out. */
    val store = SplitTunnelStore(settings, ::log)

    /** Installed-app checks through PackageManager (blocking: call them off the main thread). */
    val installedApps: InstalledApps = PackageManagerInstalledApps(context)

    /** What the next config carries, for `VpnController` (RouteVPN's own package is never listed). */
    val source: SplitTunnelSource = StoreSplitTunnelSource(store, installedApps, ownPackage)

    /** Stores the screen's changes and applies them to the saved RouteVPN tunnel (`RouteTunnel.setApps`). */
    val applier = SplitTunnelApplier(
        scope = scope,
        store = store,
        source = source,
        target = SplitTunnelTarget { apps -> RouteTunnel.setApps(apps) },
        log = ::log,
    )

    /** Removed apps: [PackageRemovedReceiver] and the start-up cleanup (no reconnect for a removal). */
    val maintenance = SplitTunnelMaintenance(
        store = store,
        installedApps = installedApps,
        savedApps = SavedTunnelApps { isInstalled -> RouteTunnel.dropMissingApps(isInstalled) },
        applier = applier,
        log = ::log,
    )

    /** The apps the split-tunnelling screen offers (launcher apps; system apps on request). */
    val catalog: AppCatalog = PackageManagerAppCatalog(context)

    /** App icons of [sizePx] for the screen; its ViewModel keeps one, so rotation keeps the cache. */
    fun iconLoader(sizePx: Int): AppIconLoader = AppIconLoader(appContext, sizePx)

    /**
     * Once per process (the start-up cleanup calls it): listens for apps removed while RouteVPN
     * runs, archived ones and ones uninstalled with their data kept included
     * ([PackageRemovedReceiver.register]).
     */
    fun watchRemovedApps() {
        if (watching.compareAndSet(false, true)) PackageRemovedReceiver.register(appContext)
    }

    /** The Settings row's summary ("Off", "2 apps bypass VPN"), following the stored setting. */
    val summary: Flow<SplitTunnelSummary> = SplitTunnelSummaries.of(store.setting) { setting ->
        withContext(Dispatchers.IO) { SplitTunnelRules.resolve(setting, installedApps::isInstalled, ownPackage) }
    }

    companion object {
        private const val TAG = "AmneziaWG/SplitTunnel"

        /**
         * Messages are fixed text and counts; the throwable's class says what failed. Never package
         * names or configs.
         */
        internal fun log(message: String, throwable: Throwable?) {
            if (throwable == null) Log.i(TAG, message) else Log.w(TAG, "$message: ${throwable.javaClass.simpleName}")
        }
    }
}
