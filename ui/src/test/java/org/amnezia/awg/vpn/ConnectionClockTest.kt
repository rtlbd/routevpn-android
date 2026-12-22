/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.network.TunnelLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionClockTest {
    private val memory = VpnSessionMemory()
    private var now = 1_000L
    private var changes = 0
    private val clock = ConnectionClock(memory, { now }) { changes++ }

    @Test
    fun startsAtTheFirstHandshakeAndStopsWhenDown() {
        clock.onLink(TunnelLink.DOWN)
        assertNull(memory.connectedSince)
        clock.onLink(TunnelLink.CONNECTING)
        now = 2_000
        clock.onLink(TunnelLink.CONNECTED)
        assertEquals(2_000L, memory.connectedSince)
        // Between handshakes: the same connection.
        now = 9_000
        clock.onLink(TunnelLink.CONNECTING)
        clock.onLink(TunnelLink.CONNECTED)
        assertEquals(2_000L, memory.connectedSince)
        clock.onLink(TunnelLink.DOWN)
        assertNull(memory.connectedSince)
    }

    @Test
    fun keepsATimeTheVpnScreenAlreadySet() {
        memory.connectedSince = 500L
        clock.onLink(TunnelLink.CONNECTED)
        assertEquals(500L, memory.connectedSince)
    }

    @Test
    fun reportsEveryChangeButNotTheFirstState() {
        clock.onLink(TunnelLink.DOWN)
        assertEquals(0, changes)
        clock.onLink(TunnelLink.CONNECTING)
        clock.onLink(TunnelLink.CONNECTED)
        clock.onLink(TunnelLink.CONNECTED)
        clock.onLink(TunnelLink.DOWN)
        assertEquals(3, changes)
    }
}
