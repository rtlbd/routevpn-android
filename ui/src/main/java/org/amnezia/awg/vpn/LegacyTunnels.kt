/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

/** Which tunnels the app keeps after the classic tunnel screens were removed. Plain Kotlin, JVM-tested. */
object LegacyTunnels {
    /**
     * The tunnels to delete among [names] (every tunnel in the list): all of them except the
     * RouteVPN tunnel ([RouteTunnelNames.NAME]), and that one only while [routeTunnelOwned] says
     * the RouteVPN screens created it. A tunnel the user imported under that name is not owned
     * and goes too. Keeps the order of [names].
     */
    fun namesToDelete(names: Iterable<String>, routeTunnelOwned: Boolean): List<String> =
        names.filter { !(routeTunnelOwned && it == RouteTunnelNames.NAME) }.distinct()
}
