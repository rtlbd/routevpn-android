/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.config.BadConfigException
import org.amnezia.awg.crypto.KeyPair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RouteConfigTest {
    // Documentation addresses and throw-away keys only (tunnel-testing rules).
    private val serverConfig = """
        [Interface]
        Address = 10.8.0.5/32, fd00::5/128
        DNS = 192.0.2.53
        MTU = 1280
        Jc = 4
        Jmin = 40
        Jmax = 70
        H1 = 1
        H2 = 2
        H3 = 3
        H4 = 4

        [Peer]
        PublicKey = vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg=
        Endpoint = 192.0.2.1:51820
        AllowedIPs = 0.0.0.0/0, ::/0
        PersistentKeepalive = 25
    """.trimIndent()

    @Test
    fun addsThePrivateKeyToTheInterface() {
        val text = RouteConfig.withPrivateKey(serverConfig, "KEY")
        val lines = text.lines()
        assertEquals("[Interface]", lines[0])
        assertEquals("PrivateKey = KEY", lines[1])
        assertEquals(1, lines.count { it.startsWith("PrivateKey") })
    }

    @Test
    fun dropsAPrivateKeySentByTheServer() {
        val text = RouteConfig.withPrivateKey(serverConfig.replace("MTU = 1280", "privatekey=SERVER\r\nMTU = 1280"), "KEY")
        assertFalse(text.contains("SERVER"))
        assertFalse(text.contains('\r'))
        assertEquals(1, text.lines().count { it.startsWith("PrivateKey", ignoreCase = true) })
    }

    @Test
    fun buildsAConfigTheEngineAccepts() {
        val keys = KeyPair()
        val config = RouteConfig.build(serverConfig, keys.privateKey)
        assertEquals(keys.publicKey, config.`interface`.keyPair.publicKey)
        assertEquals(4, config.`interface`.junkPacketCount.get())
        assertEquals(1, config.peers.size)
        assertTrue(config.peers[0].allowedIps.size == 2)
    }

    @Test
    fun brokenServerConfigIsABadConfigException() {
        val keys = KeyPair()
        for (broken in listOf("", "[Peer]\nPublicKey = x", serverConfig.replace("Jmin = 40", "Jmin = banana"))) {
            try {
                RouteConfig.build(broken, keys.privateKey)
                fail("accepted: $broken")
            } catch (expected: BadConfigException) {
            }
        }
    }
}
