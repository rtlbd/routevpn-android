/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteTunnelNamesTest {
    // Same rule as org.amnezia.awg.backend.Tunnel.NAME_PATTERN.
    private val validName = Regex("[a-zA-Z0-9_=+.-]{1,15}")

    @Test
    fun userTunnelGetsTheFirstFreeName() {
        assertEquals("RouteVPN-old", RouteTunnelNames.nameForUserTunnel { false })
        val taken = setOf("RouteVPN-old", "RouteVPN-old2")
        assertEquals("RouteVPN-old3", RouteTunnelNames.nameForUserTunnel { it in taken })
    }

    @Test
    fun noNameWhenAllAreTaken() {
        assertNull(RouteTunnelNames.nameForUserTunnel { true })
    }

    @Test
    fun everyNameIsAValidTunnelName() {
        assertTrue(validName.matches(RouteTunnelNames.NAME))
        val names = mutableListOf<String>()
        RouteTunnelNames.nameForUserTunnel { names += it; true }
        assertEquals(99, names.size)
        assertTrue(names.all { validName.matches(it) && it != RouteTunnelNames.NAME })
    }
}
