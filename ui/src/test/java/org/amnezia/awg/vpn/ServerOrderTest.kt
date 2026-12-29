/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.vpn.LocalSwitchTestData.DEVICE
import org.amnezia.awg.vpn.LocalSwitchTestData.server
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerOrderTest {
    // Fixed throw-away keys derived from text (32 bytes, Base64), so the expected order never
    // changes between runs and no key-like literal sits in the source.
    private fun key(n: Int): String = java.util.Base64.getEncoder().encodeToString(
        java.security.MessageDigest.getInstance("SHA-256").digest("server-order-test-$n".toByteArray()),
    )

    private val servers = (1..4).map { n -> server("sg", "203.0.113.$n", key = key(n)) }

    @Test
    fun theSameDeviceAlwaysGetsTheSameOrder() {
        val first = ServerOrder.rank(DEVICE, servers)
        assertEquals(first, ServerOrder.rank(DEVICE, servers))
        // The Core's order does not matter, nor the case of the device id.
        assertEquals(first, ServerOrder.rank(DEVICE, servers.reversed()))
        assertEquals(first, ServerOrder.rank(DEVICE.uppercase(), servers.shuffled(java.util.Random(7))))
    }

    @Test
    fun everyServerIsTriedOnce() {
        val order = ServerOrder.rank(DEVICE, servers)
        assertEquals(servers.size, order.size)
        assertEquals(servers.toSet(), order.toSet())
        assertEquals(emptyList<Any>(), ServerOrder.rank(DEVICE, emptyList()))
    }

    @Test
    fun devicesSpreadOverTheServers() {
        val firsts = (1..200).map { n ->
            ServerOrder.rank("6f1c3b0e-0000-4000-8000-%012d".format(n), servers).first().host
        }
        // Every server is somebody's first choice, and none takes almost everybody.
        assertEquals(servers.map { it.host }.toSet(), firsts.toSet())
        assertTrue(firsts.groupingBy { it }.eachCount().values.all { it < 100 })
        // Two given devices differ.
        val a = ServerOrder.rank("device-a", servers).map { it.host }
        val b = (1..50).map { ServerOrder.rank("device-$it", servers).map { s -> s.host } }
        assertTrue(b.any { it != a })
    }

    @Test
    fun removingAServerKeepsTheOrderOfTheOthers() {
        val order = ServerOrder.rank(DEVICE, servers)
        val without = ServerOrder.rank(DEVICE, servers - order[1])
        assertEquals(order - order[1], without)
    }

    @Test
    fun scoreIsSha256OfDeviceAndKey() {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest("$DEVICE\nKEY".toByteArray())
        assertTrue(digest.contentEquals(ServerOrder.score(DEVICE, "KEY")))
    }

    @Test
    fun autoFollowsTheRanksWithTheSilentServersLast() {
        val (a, b, c, d) = listOf(9, 2, 5, 3).mapIndexed { i, rank -> LocalSwitchTestData.server("sg", "203.0.113.${20 + i}", rank = rank) }
        val all = listOf(a, b, c, d, LocalSwitchTestData.server("sg", "203.0.113.30"))
        assertEquals("by rank, gaps allowed, without the unranked one", listOf(b, d, c, a), ServerOrder.auto(all) { false })
        assertEquals("silent ones last, by rank", listOf(d, a, b, c), ServerOrder.auto(all) { it == b || it == c })
        assertEquals(listOf(b, d, c, a), ServerOrder.auto(all) { true })
    }
}
