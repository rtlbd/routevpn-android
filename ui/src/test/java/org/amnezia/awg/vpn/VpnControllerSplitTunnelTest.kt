/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.VpnConfigDto
import org.amnezia.awg.splittunnel.TunnelApps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The VPN screen's connect passes the split-tunnelling setting into the saved config. */
class VpnControllerSplitTunnelTest {
    @Test
    fun withoutSplitTunnellingTheConfigListsNoApps() = vpnTest {
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        val saved = tunnel.saved!!.`interface`
        assertTrue(saved.excludedApplications.isEmpty())
        assertTrue(saved.includedApplications.isEmpty())
        assertEquals(1, tunnelAppsReads)
    }

    @Test
    fun excludedAppsEndUpInTheSavedConfig() = vpnTest {
        tunnelApps = { TunnelApps.Excluded(listOf("com.example.bank", "com.example.tv")) }
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        val saved = tunnel.saved!!
        assertEquals(setOf("com.example.bank", "com.example.tv"), saved.`interface`.excludedApplications)
        assertTrue(saved.`interface`.includedApplications.isEmpty())
        // The device key is still added exactly once.
        assertEquals(keyPair.privateKey, saved.`interface`.keyPair.privateKey)
        assertEquals(1, tunnel.ups)
    }

    @Test
    fun includedAppsEndUpInTheSavedConfig() = vpnTest {
        tunnelApps = { TunnelApps.Included(listOf("com.example.browser")) }
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        val saved = tunnel.saved!!.`interface`
        assertEquals(setOf("com.example.browser"), saved.includedApplications)
        assertTrue(saved.excludedApplications.isEmpty())
    }

    @Test
    fun serverPerAppLinesNeverReachTheTunnel() = vpnTest {
        val withServerLines = SERVER_CONFIG.replace(
            "MTU = 1280",
            "MTU = 1280\nIncludedApplications = com.example.server\nexcludedapplications=com.example.other",
        )
        account.vpnConfig = { ApiResult.Success(VpnConfigDto(ServerDto("sg", "SG", "City"), withServerLines)) }
        tunnelApps = { TunnelApps.Excluded(listOf("com.example.bank")) }
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        val saved = tunnel.saved!!.`interface`
        assertEquals(setOf("com.example.bank"), saved.excludedApplications)
        assertTrue(saved.includedApplications.isEmpty())
    }

    @Test
    fun theSettingIsReadAgainAtEveryConnect() = vpnTest {
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        tunnelApps = { TunnelApps.Excluded(listOf("com.example.bank")) }
        // A new location while connected fetches and applies a new config.
        controller.selectLocation("de")
        until { !it.working && tunnel.saves == 2 }
        assertEquals(2, tunnelAppsReads)
        assertEquals(setOf("com.example.bank"), tunnel.saved!!.`interface`.excludedApplications)
    }

    @Test
    fun anUnreadableSettingNeverStopsAConnect() = vpnTest {
        tunnelApps = { throw IllegalStateException("settings unreadable") }
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        settle()
        val saved = tunnel.saved!!.`interface`
        assertTrue(saved.excludedApplications.isEmpty())
        assertTrue(saved.includedApplications.isEmpty())
        assertEquals(1, tunnel.ups)
        assertTrue(notices.isEmpty())
    }
}
