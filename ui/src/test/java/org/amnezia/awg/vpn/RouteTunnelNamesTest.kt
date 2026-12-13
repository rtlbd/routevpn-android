/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.junit.Assert.assertTrue
import org.junit.Test

class RouteTunnelNamesTest {
    // Same rule as org.amnezia.awg.backend.Tunnel.NAME_PATTERN.
    private val validName = Regex("[a-zA-Z0-9_=+.-]{1,15}")

    @Test
    fun nameIsAValidTunnelName() {
        assertTrue(validName.matches(RouteTunnelNames.NAME))
    }
}
