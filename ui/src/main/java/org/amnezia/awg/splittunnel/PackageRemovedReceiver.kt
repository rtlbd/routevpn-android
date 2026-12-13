/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.amnezia.awg.Application
import org.amnezia.awg.util.applicationScope

/**
 * Removed apps for split tunnelling, so the saved RouteVPN config never names an app that is gone
 * and the next connect (VPN screen, tile, Always-on, network-change reconnect) cannot fail on it,
 * and apps that come back, so a chosen app is not left out of it for good. Two instances of this
 * class are used:
 *
 * - **In the manifest**, for `android.intent.action.PACKAGE_FULLY_REMOVED` (uninstalled with its
 *   data): drops the app from both lists and from the saved config
 *   ([SplitTunnelMaintenance.onPackageRemoved]). Manifest-declared because it must also run while
 *   RouteVPN is not running; this action is on the list of implicit broadcasts exempt from the
 *   API 26 limits. Declared `exported="false"`: the sender is the system, which delivers to
 *   unexported receivers, so no other app can reach this receiver at all (the action is also a
 *   protected broadcast only the system may send).
 * - **Registered at run time** ([register], once per process from the start-up cleanup):
 *   - `PACKAGE_REMOVED` (also archived apps on Android 15 and apps uninstalled with their data
 *     kept, for which the system sends no `PACKAGE_FULLY_REMOVED`) and
 *     `EXTERNAL_APPLICATIONS_UNAVAILABLE` (apps on storage that went away): only the saved config
 *     changes ([SplitTunnelMaintenance.onPackageUnavailable]); the lists keep the app for when it
 *     is back.
 *   - `PACKAGE_ADDED` (unarchived, reinstalled, updated) and `EXTERNAL_APPLICATIONS_AVAILABLE`:
 *     if the setting uses the app, the setting is applied again
 *     ([SplitTunnelMaintenance.onPackagesAvailable]), so the saved config names it again.
 *   A manifest receiver cannot get these actions on API 26+, and none is needed: after a process
 *   start configs are read through `InstalledAppsConfigStore`, which leaves missing apps out, and
 *   the start-up cleanup applies the setting once. Registered `RECEIVER_NOT_EXPORTED` (below API 33
 *   `ContextCompat` guards it with RouteVPN's signature-level
 *   `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`); the system still delivers them, and all four are
 *   protected broadcasts.
 *
 * A removal never reconnects the tunnel: the change is saved without an engine call. An app that
 * is back reconnects an up tunnel once, and only if the saved config had left it out. Updates
 * (`EXTRA_REPLACING` on a removal, except an archive) and malformed package names are ignored.
 * On API 30+ the system only reports packages RouteVPN can see; the `<queries>` entry for launcher
 * apps covers every app the split-tunnelling screen offers.
 *
 * The work runs on the application scope (never synchronously in [onReceive]); the broadcast is
 * held open with [goAsync] for at most [BROADCAST_BUDGET_MILLIS]. Logs no package names.
 */
class PackageRemovedReceiver : BroadcastReceiver() {
    @OptIn(DelicateCoroutinesApi::class) // CoroutineStart.ATOMIC, see below.
    override fun onReceive(context: Context, intent: Intent) {
        val task: suspend (SplitTunnelMaintenance) -> Unit = when (intent.action) {
            Intent.ACTION_PACKAGE_FULLY_REMOVED -> {
                if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
                val packageName = packageOf(intent) ?: return
                { it.onPackageRemoved(packageName) }
            }
            Intent.ACTION_PACKAGE_REMOVED -> {
                // An update (EXTRA_REPLACING) keeps the app; an archive (Android 15) sends
                // EXTRA_REPLACING too, but the app is gone until it is unarchived. EXTRA_ARCHIVAL
                // is a constant string; older versions never send it.
                @SuppressLint("InlinedApi")
                val archived = intent.getBooleanExtra(Intent.EXTRA_ARCHIVAL, false)
                if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false) && !archived) return
                packageOf(intent) ?: return
                { it.onPackageUnavailable() }
            }
            Intent.ACTION_EXTERNAL_APPLICATIONS_UNAVAILABLE -> { { it.onPackageUnavailable() } }
            // With or without EXTRA_REPLACING: unarchiving and reinstalling an app whose data was
            // kept are sent as replacing.
            Intent.ACTION_PACKAGE_ADDED -> {
                val packageName = packageOf(intent) ?: return
                { it.onPackagesAvailable(listOf(packageName)) }
            }
            Intent.ACTION_EXTERNAL_APPLICATIONS_AVAILABLE -> {
                val packageNames = intent.getStringArrayExtra(Intent.EXTRA_CHANGED_PACKAGE_LIST)
                    ?.filter(SplitTunnelRules::isValidPackageName)
                    .orEmpty()
                if (packageNames.isEmpty()) return
                { it.onPackagesAvailable(packageNames) }
            }
            else -> return
        }

        val pending = goAsync()
        val scope = applicationScope
        val work = scope.launch {
            try {
                task(Application.getAccount().splitTunnel.maintenance)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Could not handle an app change: ${e.javaClass.simpleName}")
            }
        }
        // ATOMIC: runs (and finishes the broadcast) even if the scope is cancelled before it starts.
        scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                withTimeoutOrNull(BROADCAST_BUDGET_MILLIS) { work.join() }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AmneziaWG/PackageRemovedReceiver"

        /** Below the 10 s a receiver should take, even with `goAsync`. */
        private const val BROADCAST_BUDGET_MILLIS = 9_000L

        /**
         * Listens for as long as the process lives: `PACKAGE_REMOVED` (archived apps, apps
         * uninstalled with their data kept), `PACKAGE_ADDED` (apps that are back) and apps on
         * storage that goes away or comes back. Call once per process
         * ([SplitTunnelContainer.watchRemovedApps]).
         */
        fun register(context: Context) {
            val appContext = context.applicationContext
            val packages = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addDataScheme("package")
            }
            // These two carry a package list (EXTRA_CHANGED_PACKAGE_LIST), no package: URI.
            val storage = IntentFilter().apply {
                addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_AVAILABLE)
                addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_UNAVAILABLE)
            }
            ContextCompat.registerReceiver(appContext, PackageRemovedReceiver(), packages, ContextCompat.RECEIVER_NOT_EXPORTED)
            ContextCompat.registerReceiver(appContext, PackageRemovedReceiver(), storage, ContextCompat.RECEIVER_NOT_EXPORTED)
        }

        /** The valid package name in [intent]'s `package:` URI, or null. */
        private fun packageOf(intent: Intent): String? {
            val data = intent.data ?: return null
            if (data.scheme != "package") return null
            return data.schemeSpecificPart?.takeIf(SplitTunnelRules::isValidPackageName)
        }
    }
}
