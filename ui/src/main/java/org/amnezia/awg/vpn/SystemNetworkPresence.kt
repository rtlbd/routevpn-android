/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.getSystemService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [NetworkPresence] from the system: some connected network other than a VPN offers internet access.
 *
 * It looks at every network, not at `ConnectivityManager.getActiveNetwork()`: while the RouteVPN
 * tunnel is up the active network is the tunnel itself, also without anything below it, and with
 * Always-on lockdown and the tunnel down there is none for the app, although the tunnel could be
 * started. The network need not be validated: where Google's check is blocked it never is.
 * Needs `ACCESS_NETWORK_STATE` (in the manifest).
 */
class SystemNetworkPresence(context: Context) : NetworkPresence {
    private val appContext = context.applicationContext

    @Suppress("DEPRECATION") // allNetworks: the only synchronous way to see the networks below a VPN.
    override suspend fun hasNetwork(): Boolean = withContext(Dispatchers.IO) {
        val manager = appContext.getSystemService<ConnectivityManager>() ?: return@withContext true
        manager.allNetworks.any { network ->
            val capabilities = manager.getNetworkCapabilities(network)
            capabilities != null &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
    }
}
