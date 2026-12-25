/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import org.amnezia.awg.crypto.KeyPair
import org.amnezia.awg.dns.proxy.DnsProxy
import org.amnezia.awg.splittunnel.SplitTunnelRules
import org.amnezia.awg.splittunnel.TunnelApps
import org.amnezia.awg.vpn.RouteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsRulesTest {
    // Documentation addresses and throw-away keys only (tunnel-testing rules).
    private val config = RouteConfig.build(
        """
        [Interface]
        Address = 10.8.0.5/32
        DNS = 192.0.2.53, 192.0.2.54, corp.example
        MTU = 1280
        Jc = 4

        [Peer]
        PublicKey = vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg=
        Endpoint = 192.0.2.1:51820
        AllowedIPs = 0.0.0.0/0
        """.trimIndent(),
        KeyPair().privateKey,
    )

    @Test
    fun acceptsPublicIpv4Addresses() {
        for (address in listOf("1.1.1.1", "9.9.9.9", "94.140.14.14", "172.15.0.1", "172.32.0.1", "223.5.5.5")) {
            assertEquals(address, DnsAddressCheck.OK, DnsRules.check(address))
        }
        for (address in DnsPreset.entries.flatMap { it.servers }) assertEquals(DnsAddressCheck.OK, DnsRules.check(address))
    }

    @Test
    fun refusesWhatTheEngineOrTheTunnelCannotUse() {
        val bad = listOf(
            "", "1.1.1", "1.1.1.", "1.1.1.1.1", "256.1.1.1", "01.1.1.1", "1.1.1.1 ", "a.b.c.d", "2606:4700::1111",
            "0.0.0.0", "127.0.0.1", "224.0.0.1", "255.255.255.255", "9999999999.1.1.1",
        )
        for (address in bad) assertEquals(address, DnsAddressCheck.INVALID, DnsRules.check(address))
    }

    @Test
    fun namesHomeNetworkAddresses() {
        for (address in listOf("192.168.0.1", "10.0.0.1", "172.16.0.1", "172.31.255.1", "169.254.1.1")) {
            assertEquals(address, DnsAddressCheck.LOCAL_NETWORK, DnsRules.check(address))
        }
    }

    @Test
    fun replacesOnlyTheDnsLine() {
        val changed = DnsRules.apply(config, listOf("1.1.1.3", "1.0.0.3"))
        assertEquals(listOf("1.1.1.3", "1.0.0.3"), DnsRules.of(changed))
        // Putting the old line back gives the same config: nothing else was touched.
        assertEquals(config.toAwgQuickString(), DnsRules.apply(changed, DnsRules.of(config)).toAwgQuickString())
    }

    @Test
    fun keepsTheSameConfigWhenNothingChanges() = assertSame(config, DnsRules.apply(config, DnsRules.of(config)))

    @Test
    fun noEntriesMeansNoLine() = assertTrue(DnsRules.of(DnsRules.apply(config, emptyList())).isEmpty())

    @Test
    fun replacesEveryDnsLineOfTheInterfaceOnly() {
        val text = "[Interface]\ndns=1.1.1.1\nDNS = 8.8.8.8 # x\n[Peer]\nDNS = kept"
        assertEquals("[Interface]\nDNS = 9.9.9.9\n[Peer]\nDNS = kept\n", DnsRules.apply(text, listOf("9.9.9.9")))
    }

    @Test
    fun encryptedDnsTakesRouteVpnIntoAnIncludeList() {
        val own = "io.example.own"
        val browser = TunnelApps.Included(listOf("com.example.browser"))
        val included = SplitTunnelRules.apply(config, browser)
        assertSame(included, DnsRules.withOwnApp(included, own))
        val encrypted = DnsRules.withOwnApp(DnsRules.apply(included, listOf(DnsProxy.ADDRESS)), own)
        assertEquals(TunnelApps.Included(listOf("com.example.browser", own)), SplitTunnelRules.appsOf(encrypted))
        assertSame(encrypted, DnsRules.withOwnApp(encrypted, own))
        // Back to plain DNS: RouteVPN's own traffic goes past the tunnel again, as before.
        val plain = DnsRules.withOwnApp(DnsRules.apply(encrypted, DnsRules.of(config)), own)
        assertEquals(browser, SplitTunnelRules.appsOf(plain))
        // Every other config already carries RouteVPN's traffic.
        val all = DnsRules.apply(config, listOf(DnsProxy.ADDRESS))
        assertSame(all, DnsRules.withOwnApp(all, own))
        val excluded = SplitTunnelRules.apply(all, TunnelApps.Excluded(listOf("com.example.bank")))
        assertSame(excluded, DnsRules.withOwnApp(excluded, own))
        // The chosen app was removed: like any emptied include list, every app uses the VPN.
        val left = SplitTunnelRules.withoutMissingApps(encrypted, own) { it == own }
        assertEquals(TunnelApps.All, SplitTunnelRules.appsOf(left))
    }
}
