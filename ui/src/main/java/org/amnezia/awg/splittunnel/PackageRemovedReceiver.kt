/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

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
 * and the next connect (VPN screen, tile, Always-on, network-change reconnect) cannot fail on it.
 * Two instances of this class are used:
 *
 * - **In the manifest**, for `android.intent.action.PACKAGE_FULLY_REMOVED` (uninstalled with its
 *   data): drops the app from both lists and from the saved config
 *   ([SplitTunnelMaintenance.onPackageRemoved]). Manifest-declared because it must also run while
 *   RouteVPN is not running; this action is on the list of implicit broadcasts exempt from the
 *   API 26 limits. Declared `exported="false"`: the sender is the system, which delivers to
 *   unexported receivers, so no other app can reach this receiver at all (the action is also a
 *   protected broadcast only the system may send).
 * - **Registered at run time** ([register], once per process from the start-up cleanup), for
 *   `PACKAGE_REMOVED`: also archived apps (Android 15) and apps uninstalled with their data kept,
 *   for which the system sends no `PACKAGE_FULLY_REMOVED`. A manifest receiver cannot get this
 *   action on API 26+, and none is needed: after a process start configs are read through
 *   `InstalledAppsConfigStore`, which leaves such apps out. Only the saved config changes
 *   ([SplitTunnelMaintenance.onPackageUnavailable]); the lists keep the app for when it is back.
 *   Registered `RECEIVER_NOT_EXPORTED` (below API 33 `ContextCompat` guards it with RouteVPN's
 *   signature-level `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`); the system still delivers it.
 *
 * Neither reconnects the tunnel: the change is saved without an engine call. Both check the action
 * and ignore updates (`EXTRA_REPLACING`) and malformed package names. On API 30+ the system only
 * reports packages RouteVPN can see; the `<queries>` entry for launcher apps covers every app the
 * split-tunnelling screen offers.
 *
 * The work runs on the application scope (never synchronously in [onReceive]); the broadcast is
 * held open with [goAsync] for at most [BROADCAST_BUDGET_MILLIS]. Logs no package names.
 */
class PackageRemovedReceiver : BroadcastReceiver() {
    @OptIn(DelicateCoroutinesApi::class) // CoroutineStart.ATOMIC, see below.
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_PACKAGE_FULLY_REMOVED && action != Intent.ACTION_PACKAGE_REMOVED) return
        if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
        val data = intent.data ?: return
        if (data.scheme != "package") return
        val packageName = data.schemeSpecificPart ?: return
        if (!SplitTunnelRules.isValidPackageName(packageName)) return
        val fullyRemoved = action == Intent.ACTION_PACKAGE_FULLY_REMOVED

        val pending = goAsync()
        val scope = applicationScope
        val work = scope.launch {
            try {
                val maintenance = Application.getAccount().splitTunnel.maintenance
                if (fullyRemoved) maintenance.onPackageRemoved(packageName) else maintenance.onPackageUnavailable()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Could not handle a removed app: ${e.javaClass.simpleName}")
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
         * Listens for `PACKAGE_REMOVED` for as long as the process lives (archived apps, apps
         * uninstalled with their data kept). Call once per process ([SplitTunnelContainer.watchRemovedApps]).
         */
        fun register(context: Context) {
            val filter = IntentFilter(Intent.ACTION_PACKAGE_REMOVED).apply { addDataScheme("package") }
            ContextCompat.registerReceiver(context.applicationContext, PackageRemovedReceiver(), filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }
}
