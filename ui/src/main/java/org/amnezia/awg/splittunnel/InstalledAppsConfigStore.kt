/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import android.content.Context
import org.amnezia.awg.config.Config
import org.amnezia.awg.configStore.ConfigStore

/**
 * A [ConfigStore] around the real one (`FileConfigStore`) whose [load] leaves out per-app entries
 * for apps that are no longer installed, and writes that back. Everything else is passed through
 * unchanged.
 *
 * Why: `TunnelManager` reads a tunnel's config from the store the first time it needs it, which at
 * a process start is the forced restore (boot, Always-on VPN) before any RouteVPN code runs. If a
 * chosen app was uninstalled while RouteVPN could not hear about it (force-stopped), the saved
 * config still names it and `GoBackend` would fail with `NameNotFoundException`. Filtering here
 * means a connect never fails for that reason. `RouteTunnel.dropMissingApps` also reads a config
 * through here after an app was removed while RouteVPN runs.
 *
 * Writing the filtered config back (best effort) keeps the file in step with what the engine got:
 * otherwise a removed app that is installed again later would come back into the tunnel with the
 * old line at the next restore, although the setting no longer names it. An app that is only
 * briefly invisible (archived, uninstalled with its data kept, on storage not mounted yet) is put
 * back from the setting when it returns (`PackageRemovedReceiver` on `PACKAGE_ADDED`, or the
 * start-up cleanup's apply); the setting keeps it until it is gone for good. Configs without per-app entries cost no PackageManager call and no write.
 *
 * Runs where `TunnelManager` calls the store: on Dispatchers.IO. Never logs names or configs; if
 * the check itself fails, the config is returned as stored.
 */
class InstalledAppsConfigStore(
    private val delegate: ConfigStore,
    private val installedApps: InstalledApps,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : ConfigStore by delegate {
    override fun load(name: String): Config {
        val config = delegate.load(name)
        val filtered = try {
            SplitTunnelRules.withoutMissingApps(config, isInstalled = installedApps::isInstalled)
        } catch (e: Exception) {
            log("Could not check the apps of a saved tunnel config", e)
            return config
        }
        if (filtered === config) return config
        log("Left uninstalled app(s) out of a saved tunnel config", null)
        try {
            delegate.save(name, filtered)
        } catch (e: Exception) {
            // The filtered config is used anyway; the file is fixed at the next save or load.
            log("Could not write back a saved tunnel config without uninstalled app(s)", e)
        }
        return filtered
    }

    companion object {
        /** [store] wrapped for the app: PackageManager checks, logs under the split-tunnel tag. */
        fun forApp(context: Context, store: ConfigStore): ConfigStore =
            InstalledAppsConfigStore(store, PackageManagerInstalledApps(context), SplitTunnelContainer::log)
    }
}
