/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.network.TunnelLink

/**
 * Process-wide: follows the RouteVPN tunnel whoever started it (the VPN screen, the Quick Settings
 * tile, Always-on VPN, restore at boot) and keeps [VpnSessionMemory.connectedSince]: set at the
 * first CONNECTED, cleared when the tunnel goes down. Before, only a VPN screen that was open when
 * the tunnel connected started the clock, so a tunnel started by the tile or at boot showed no
 * connection time. The tunnel runs in the app's process, so the memory lives exactly as long.
 *
 * [onTunnelChange] runs on every change of the tunnel's state (the app drops the API's pooled
 * connections then: they were opened on the network the tunnel just replaced). Plain Kotlin; the
 * app feeds it `RouteTunnelLink.flow` from `Application`.
 *
 * @param now monotonic clock (SystemClock.elapsedRealtime), as the VPN screen reads it.
 */
class ConnectionClock(
    private val memory: VpnSessionMemory,
    private val now: () -> Long,
    private val onTunnelChange: () -> Unit = {},
) {
    private var last: TunnelLink? = null

    fun onLink(link: TunnelLink) {
        when (link) {
            TunnelLink.DOWN -> memory.connectedSince = null
            TunnelLink.CONNECTING -> Unit
            TunnelLink.CONNECTED -> if (memory.connectedSince == null) memory.connectedSince = now()
        }
        val previous = last
        last = link
        if (previous != null && previous != link) onTunnelChange()
    }
}
