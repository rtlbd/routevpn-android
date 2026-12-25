/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.dns.DnsRules
import org.junit.Assert.assertEquals
import org.junit.Test

class VpnControllerDnsTest {
    @Test
    fun theChosenDnsEndsUpInTheSavedConfig() = vpnTest {
        dns = DnsSource { DnsRules.apply(it, listOf("9.9.9.9")) }
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        assertEquals(listOf("9.9.9.9"), DnsRules.of(tunnel.saved!!))
        assertEquals(keyPair.privateKey, tunnel.saved!!.`interface`.keyPair.privateKey)
    }

    @Test
    fun anUnreadableSettingNeverStopsAConnect() = vpnTest {
        dns = DnsSource { throw IllegalStateException("settings unreadable") }
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        assertEquals(1, tunnel.ups)
    }
}
