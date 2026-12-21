/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

import androidx.databinding.Observable
import androidx.databinding.ObservableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import org.amnezia.awg.BR
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.model.ObservableTunnel
import org.amnezia.awg.model.TunnelManager
import org.amnezia.awg.vpn.RouteTunnelNames

/**
 * The state of the tunnel named "RouteVPN" as a [Flow] of [TunnelLink], for
 * [NetworkProfileRefresher]. Read-only: it follows the same data-binding properties (`state`,
 * `connectionStatus`) as `vpn/RouteTunnelGateway` and never calls the engine. The tunnel list is
 * watched too, so a tunnel created (first connect) or deleted (sign-out) later is picked up. It
 * goes by name only: a tunnel of that name that RouteVPN did not create is deleted at start
 * (`vpn/LegacyTunnelCleanup`), and a refresh it might trigger is harmless.
 *
 * Collects on the main thread (the tunnel list is not thread-safe).
 */
object RouteTunnelLink {
    fun flow(manager: TunnelManager): Flow<TunnelLink> = callbackFlow {
        val tunnels = manager.getTunnels()
        var observed: ObservableTunnel? = null

        fun publish() {
            val tunnel = observed
            trySend(
                when {
                    tunnel == null || tunnel.state != Tunnel.State.UP -> TunnelLink.DOWN
                    tunnel.connectionStatus == ObservableTunnel.ConnectionStatus.CONNECTED -> TunnelLink.CONNECTED
                    else -> TunnelLink.CONNECTING
                },
            )
        }

        val tunnelCallback = object : Observable.OnPropertyChangedCallback() {
            override fun onPropertyChanged(sender: Observable?, propertyId: Int) {
                if (propertyId == BR.state || propertyId == BR.connectionStatus || propertyId == BR._all) publish()
            }
        }

        fun bind() {
            val tunnel = tunnels[RouteTunnelNames.NAME]
            if (tunnel !== observed) {
                observed?.removeOnPropertyChangedCallback(tunnelCallback)
                tunnel?.addOnPropertyChangedCallback(tunnelCallback)
                observed = tunnel
            }
            publish()
        }

        val listCallback = object : ObservableList.OnListChangedCallback<ObservableList<ObservableTunnel>>() {
            override fun onChanged(sender: ObservableList<ObservableTunnel>?) = bind()
            override fun onItemRangeChanged(sender: ObservableList<ObservableTunnel>?, positionStart: Int, itemCount: Int) = bind()
            override fun onItemRangeInserted(sender: ObservableList<ObservableTunnel>?, positionStart: Int, itemCount: Int) = bind()
            override fun onItemRangeMoved(sender: ObservableList<ObservableTunnel>?, fromPosition: Int, toPosition: Int, itemCount: Int) = bind()
            override fun onItemRangeRemoved(sender: ObservableList<ObservableTunnel>?, positionStart: Int, itemCount: Int) = bind()
        }

        tunnels.addOnListChangedCallback(listCallback)
        bind()
        awaitClose {
            tunnels.removeOnListChangedCallback(listCallback)
            observed?.removeOnPropertyChangedCallback(tunnelCallback)
            observed = null
        }
    }.flowOn(Dispatchers.Main.immediate).distinctUntilChanged()
}
