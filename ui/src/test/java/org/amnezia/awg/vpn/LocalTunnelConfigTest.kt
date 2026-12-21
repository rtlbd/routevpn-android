/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.network.NetworkProfileParser
import org.amnezia.awg.account.network.ObfuscationParam
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.crypto.KeyPair
import org.amnezia.awg.splittunnel.TunnelApps
import org.amnezia.awg.vpn.LocalSwitchTestData.FLEET_ADDRESS
import org.amnezia.awg.vpn.LocalSwitchTestData.obfuscation
import org.amnezia.awg.vpn.LocalSwitchTestData.profile
import org.amnezia.awg.vpn.LocalSwitchTestData.server
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LocalTunnelConfigTest {
    private val keyPair = KeyPair()

    @Test
    fun buildsTheServersConfigWithTheProfileAndTheDeviceKey() {
        val sg = server("sg", "203.0.113.2", obfuscation = obfuscation(5, 1_518_453_080L))
        val config = LocalTunnelConfig.build(profile(listOf(sg)), sg, keyPair.privateKey, TunnelApps.Excluded(listOf("com.example.bank")))
        val iface = config.`interface`
        assertEquals(keyPair.privateKey, iface.keyPair.privateKey)
        assertEquals(listOf(FLEET_ADDRESS), iface.addresses.map { it.toString() })
        assertEquals(listOf("1.1.1.1", "1.0.0.1"), iface.dnsServers.map { it.hostAddress })
        assertEquals(1280, iface.mtu.get())
        assertEquals(setOf("com.example.bank"), iface.excludedApplications)
        val lines = config.toAwgQuickString().lines()
        for (param in sg.obfuscation) assertTrue("${param.key} is on the interface", "${param.key} = ${param.value}" in lines)
        val peer = config.peers.single()
        assertEquals(Key.fromBase64(sg.serverPublicKey), peer.publicKey)
        assertEquals("203.0.113.2", peer.endpoint.get().host)
        assertEquals(51820, peer.endpoint.get().port)
        assertEquals(setOf("0.0.0.0/0", "0:0:0:0:0:0:0:0/0"), peer.allowedIps.map { it.toString() }.toSet())
        assertEquals(25, peer.persistentKeepalive.get().toInt())
        assertFalse("fleet peers have no preshared key", peer.preSharedKey.isPresent)
    }

    @Test
    fun eachServerUsesItsOwnObfuscation() {
        val a = server("sg", "203.0.113.1", obfuscation = obfuscation(4, 1_000L))
        val b = server("sg", "203.0.113.2", obfuscation = obfuscation(9, 2_000L))
        val textA = LocalTunnelConfig.text(profile(listOf(a, b)), a)
        val textB = LocalTunnelConfig.text(profile(listOf(a, b)), b)
        assertTrue("Jc = 4" in textA.lines() && "H1 = 1001" in textA.lines())
        assertTrue("Jc = 9" in textB.lines() && "H1 = 2001" in textB.lines())
        assertFalse("PrivateKey" in textA)
        assertFalse("PresharedKey" in textA)
    }

    @Test
    fun theEngineParserAcceptsEveryParameterTheCoreCanSend() {
        val values = mapOf(
            "HeaderProtectionKey" to KeyPair().publicKey.toBase64(),
            "I1" to "<b 0xf6ab3267fa><c><t><r 10>", "I2" to "<r 20>", "I3" to "<t>", "I4" to "<c>", "I5" to "<r 5>",
            "H1" to "100-200", "H2" to "300-400", "H3" to "500", "H4" to "600",
            "RandomTrailers" to "true", "DisableCookies" to "false",
        )
        val all = NetworkProfileParser.ENGINE_PARAMS.map { key -> ObfuscationParam(key, values[key] ?: "1") }
        val sg = server("sg", "sg-1.vpn.example.net", obfuscation = all)
        val config = LocalTunnelConfig.build(profile(listOf(sg)), sg, keyPair.privateKey)
        val lines = config.toAwgQuickString().lines()
        for (param in all) assertTrue("${param.key} survives the parser", "${param.key} = ${param.value}" in lines)
    }

    @Test
    fun aKeyTheEngineDoesNotKnowMakesTheServerUnusable() {
        assertUnusable(listOf(ObfuscationParam("Zq", "1")))
        // Known to the parser, but not an obfuscation parameter: never accepted from the profile.
        assertUnusable(listOf(ObfuscationParam("PrivateKey", KeyPair().privateKey.toBase64())))
        assertUnusable(listOf(ObfuscationParam("ExcludedApplications", "com.example.other")))
        assertUnusable(listOf(ObfuscationParam("Jc", "4"), ObfuscationParam("Jc", "5")))
    }

    @Test
    fun valuesThatCouldAddLinesAreRefused() {
        assertUnusable(listOf(ObfuscationParam("Jc", "4\n[Peer]")))
        assertUnusable(listOf(ObfuscationParam("I1", "<r 10># comment")))
        assertUnusable(listOf(ObfuscationParam("Jc", " ")))
        val bad = server("sg", "203.0.113.1").copy(endpoint = "203.0.113.1:51820\nPresharedKey = x")
        assertUnusable(bad)
        // A value the parser rejects (not a number).
        assertUnusable(listOf(ObfuscationParam("Jc", "many")))
    }

    private fun assertUnusable(params: List<ObfuscationParam>) = assertUnusable(server("sg", "203.0.113.1", obfuscation = params))

    private fun assertUnusable(server: org.amnezia.awg.account.network.NetworkServer) {
        try {
            LocalTunnelConfig.build(profile(listOf(server)), server, keyPair.privateKey)
            fail("expected UnusableServerException")
        } catch (e: UnusableServerException) {
            // The message never carries a value.
            server.obfuscation.forEach { assertFalse(e.message!!.contains(it.value) && it.value.length > 2) }
        }
    }
}
