/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import org.amnezia.awg.dns.proxy.DnsProxy
import org.amnezia.awg.vpn.RouteTunnel

/** The DNS setting, wired by hand; one per process (`Application.getAccount().dns`). */
class DnsContainer(settings: DataStore<Preferences>, scope: CoroutineScope) {
    val store = DnsStore(settings, ::log)

    /** Answers the tunnel's queries while the user's choice is an encrypted server. */
    val proxy = DnsProxy(
        scope = scope,
        openChannel = EngineDnsChannel::open,
        bootstrapServers = { store.serverDns().orEmpty().filter { DnsRules.isIpv4(it) } },
        log = ::log,
    )
    val applier = DnsApplier(scope, store, DnsTarget { RouteTunnel.setDns(it) }, proxy::use, log = ::log)

    private companion object {
        const val TAG = "AmneziaWG/Dns"

        fun log(message: String, throwable: Throwable?) {
            if (throwable == null) Log.i(TAG, message) else Log.w(TAG, "$message: ${throwable.javaClass.simpleName}")
        }
    }
}
