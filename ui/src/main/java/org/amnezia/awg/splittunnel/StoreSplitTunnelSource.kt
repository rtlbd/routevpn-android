/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.amnezia.awg.vpn.SplitTunnelSource

/**
 * [SplitTunnelSource] of the app: the stored setting ([SplitTunnelStore]) resolved by
 * [SplitTunnelRules.resolve] against the installed apps, without [ownPackage] (RouteVPN itself).
 * The PackageManager lookups run on [io]. Plain Kotlin.
 */
class StoreSplitTunnelSource(
    private val store: SplitTunnelStore,
    private val installedApps: InstalledApps,
    private val ownPackage: String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : SplitTunnelSource {
    override suspend fun tunnelApps(): TunnelApps {
        val setting = store.get()
        if (!setting.enabled) return TunnelApps.All
        return withContext(io) { SplitTunnelRules.resolve(setting, installedApps::isInstalled, ownPackage) }
    }
}
