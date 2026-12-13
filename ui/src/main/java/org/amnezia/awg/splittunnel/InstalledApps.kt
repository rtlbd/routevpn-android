/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build

/** What split tunnelling needs to know about other apps. Both calls may block: off the main thread. */
fun interface InstalledApps {
    /**
     * True if the app is installed and visible to RouteVPN now: exactly what
     * `VpnService.Builder.addDisallowedApplication`/`addAllowedApplication` need (they throw
     * `NameNotFoundException` otherwise). Decides what goes into a tunnel config.
     */
    fun isInstalled(packageName: String): Boolean

    /**
     * True only if the app is gone for good (uninstalled, no data kept). Decides what is pruned
     * from the stored lists, so it errs towards "not removed": an app whose data was kept, or
     * that is briefly unavailable, stays in the user's choice.
     */
    fun isRemoved(packageName: String): Boolean = !isInstalled(packageName)
}

/**
 * [InstalledApps] through [PackageManager]. On API 30+ only packages RouteVPN can see count; the
 * manifest's `<queries>` entry for launcher activities makes every app the split-tunnelling screen
 * lists visible. Never throws: an error counts as "not installed" (the app is left out of the
 * config, so more traffic uses the VPN, not less) and as "not removed" (it stays in the list).
 */
class PackageManagerInstalledApps(context: Context) : InstalledApps {
    private val packageManager: PackageManager = context.applicationContext.packageManager

    override fun isInstalled(packageName: String): Boolean = try {
        applicationInfo(packageName, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    } catch (e: RuntimeException) {
        false
    }

    override fun isRemoved(packageName: String): Boolean = try {
        applicationInfo(packageName, matchUninstalled())
        false
    } catch (e: PackageManager.NameNotFoundException) {
        true
    } catch (e: RuntimeException) {
        false
    }

    private fun applicationInfo(packageName: String, flags: Int): ApplicationInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getApplicationInfo(packageName, flags)
        }

    /** Also finds apps uninstalled with their data kept (same bit as GET_UNINSTALLED_PACKAGES). */
    private fun matchUninstalled(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            PackageManager.MATCH_UNINSTALLED_PACKAGES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_UNINSTALLED_PACKAGES
        }
}
