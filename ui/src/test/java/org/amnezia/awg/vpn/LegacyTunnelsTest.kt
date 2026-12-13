/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class LegacyTunnelsTest {
    @Test
    fun keepsOnlyTheOwnedRouteTunnel() {
        val names = listOf("home", "RouteVPN", "office", "RouteVPN-old")
        assertEquals(listOf("home", "office", "RouteVPN-old"), LegacyTunnels.namesToDelete(names, routeTunnelOwned = true))
    }

    @Test
    fun anUnownedTunnelNamedRouteVpnIsDeleted() {
        val names = listOf("RouteVPN", "home")
        assertEquals(listOf("RouteVPN", "home"), LegacyTunnels.namesToDelete(names, routeTunnelOwned = false))
    }

    @Test
    fun onlyTheOwnedTunnelMeansNothingToDo() {
        assertEquals(emptyList<String>(), LegacyTunnels.namesToDelete(listOf("RouteVPN"), routeTunnelOwned = true))
    }

    @Test
    fun noTunnelsMeansNothingToDo() {
        assertEquals(emptyList<String>(), LegacyTunnels.namesToDelete(emptyList(), routeTunnelOwned = true))
        assertEquals(emptyList<String>(), LegacyTunnels.namesToDelete(emptyList(), routeTunnelOwned = false))
    }

    @Test
    fun namesAreMatchedExactly() {
        // Tunnel names are case-sensitive files; only the exact name is the RouteVPN tunnel.
        val names = listOf("routevpn", "ROUTEVPN", "RouteVPN2", "RouteVPN")
        assertEquals(listOf("routevpn", "ROUTEVPN", "RouteVPN2"), LegacyTunnels.namesToDelete(names, routeTunnelOwned = true))
    }

    @Test
    fun aRouteTunnelMarkWithoutTheTunnelDeletesTheRest() {
        assertEquals(listOf("home"), LegacyTunnels.namesToDelete(listOf("home"), routeTunnelOwned = true))
    }
}
