/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The saved RouteVPN config as the removed-app handling changes it; the app's is
 * `RouteTunnel.dropMissingApps`.
 */
fun interface SavedTunnelApps {
    /**
     * Leaves the apps [isInstalled] says are gone out of the saved config, without calling the
     * engine (a running tunnel keeps running). Returns true if the config changed; throws if it
     * cannot be read.
     */
    suspend fun dropMissingApps(isInstalled: (String) -> Boolean): Boolean
}

/**
 * Keeps split tunnelling consistent when apps go away, so a connect never fails because a chosen
 * app was uninstalled (the engine would throw `NameNotFoundException` for it). Plain Kotlin,
 * JVM-tested.
 *
 * - [onPackageRemoved]: from [PackageRemovedReceiver] in the manifest (`PACKAGE_FULLY_REMOVED`:
 *   uninstalled with its data, also while RouteVPN is not running). Drops the app from both lists
 *   and from the saved config.
 * - [onPackageUnavailable]: from the [PackageRemovedReceiver] registered while RouteVPN runs
 *   (`PACKAGE_REMOVED`: also archived apps and apps uninstalled with their data kept). Only the saved
 *   config changes; the lists keep the app, so it is used again once it is back.
 * - [onPackagesAvailable]: from the same runtime receiver (`PACKAGE_ADDED`, apps back on mounted
 *   storage): an app the setting uses is back (unarchived, reinstalled after its data was kept), so
 *   the setting is applied again and the saved config names it again.
 * - [cleanUp]: once per process start, after the old tunnels are gone (`LegacyTunnelCleanup`),
 *   for apps removed while RouteVPN could not listen (force-stopped).
 *
 * A removal never reconnects the tunnel: the saved config loses the app through [savedApps]
 * without an engine call (a removed app cannot send traffic, so the running tunnel is fine as it
 * is). Only [cleanUp] and [onPackagesAvailable] let [applier] bring the saved config in line with
 * the setting; that reconnects an up tunnel only when the saved config really differs from the
 * setting: a change the user made that never reached it (an apply that failed or was cut off), or
 * a chosen app that came back after a removal left it out. Without the second, an app the user
 * chose to use the VPN would bypass it after it came back (and one chosen to bypass it would use
 * it) until the next change. None of these throws (except cancellation); they log counts and
 * exception class names only, never package names.
 */
class SplitTunnelMaintenance(
    private val store: SplitTunnelStore,
    private val installedApps: InstalledApps,
    private val savedApps: SavedTunnelApps,
    private val applier: SplitTunnelApplier,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    /** [packageName] was uninstalled with its data. Returns true if the saved config changed. */
    suspend fun onPackageRemoved(packageName: String): Boolean {
        try {
            if (store.removePackages(listOf(packageName))) log("Removed an uninstalled app from split tunnelling", null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not update the split tunnelling lists", e)
        }
        // Also when the lists did not name it: the saved config may still name it.
        return dropMissingApps()
    }

    /**
     * An app was removed in any way (uninstalled, archived, data kept): the saved config stops
     * naming it if it did. Returns true if the saved config changed.
     */
    suspend fun onPackageUnavailable(): Boolean = dropMissingApps()

    /**
     * [packageNames] are installed again or were updated (unarchived, reinstalled after an
     * uninstall that kept their data, back on mounted storage). If the setting uses one of them,
     * it is applied again after the applier's delay ([SplitTunnelApplier.schedule], so a burst of
     * apps reconnects once): a removal may have left the app out of the saved config. The apply
     * changes nothing when the saved config already names it (an ordinary update). Returns true
     * if an apply was scheduled.
     */
    suspend fun onPackagesAvailable(packageNames: Collection<String>): Boolean {
        val used = try {
            val setting = store.get()
            setting.enabled && packageNames.any { it in setting.selected }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not read the split tunnelling setting", e)
            false
        }
        if (used) {
            log("A split tunnelling app is available again; applying the setting", null)
            applier.schedule()
        }
        return used
    }

    /** Drops apps that are gone for good from both lists, then brings the saved config in line. */
    suspend fun cleanUp(): SplitTunnelApplyOutcome? {
        try {
            val setting = store.get()
            val listed = setting.excluded + setting.included
            if (listed.isNotEmpty()) {
                val gone = withContext(io) { listed.filter { installedApps.isRemoved(it) } }
                if (gone.isNotEmpty() && store.removePackages(gone)) {
                    log("Removed ${gone.size} uninstalled app(s) from split tunnelling", null)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not clean the split tunnelling lists", e)
        }
        dropMissingApps()
        return try {
            applier.applyNow()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not apply split tunnelling", e)
            null
        }
    }

    private suspend fun dropMissingApps(): Boolean = try {
        savedApps.dropMissingApps(installedApps::isInstalled).also { changed ->
            if (changed) log("Left removed app(s) out of the saved tunnel config", null)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Could not update the saved tunnel config", e)
        false
    }
}
