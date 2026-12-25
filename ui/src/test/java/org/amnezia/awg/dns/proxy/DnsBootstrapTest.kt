/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

import kotlinx.coroutines.runBlocking
import org.amnezia.awg.dns.proxy.UdpServer.Companion.message
import org.amnezia.awg.dns.proxy.UdpServer.Companion.reply
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.UnknownHostException

class DnsBootstrapTest {
    private var now = 1_000_000L

    private fun bootstrap(port: Int, host: String = "dns.test", ips: List<String> = emptyList(), servers: List<String> = listOf("127.0.0.1")) =
        DnsBootstrap(
            EncryptedDns(DnsProtocol.DOT, host, 853, ips = ips),
            { servers },
            DnsProxyTuning(bootstrapPort = port, bootstrapMillis = 300, clock = { now }),
        )

    private fun DnsBootstrap.ask(): List<String?> = runBlocking { addresses().map { it.hostAddress } }

    @Test
    fun knownAddressesNeedNoLookup() {
        UdpServer { }.use { dns ->
            assertEquals(listOf("192.0.2.1", "192.0.2.2"), bootstrap(dns.port, ips = listOf("192.0.2.1", "192.0.2.2")).ask())
            assertEquals(listOf("192.0.2.9"), bootstrap(dns.port, host = "192.0.2.9").ask())
            assertEquals(0, dns.queries.size)
        }
    }

    @Test
    fun followsCnamesAndRemembersTheAnswer() {
        UdpServer { packet ->
            val records = listOf(
                Dns.a("Edge.dns.test", "192.0.2.7", ttl = 1),
                Dns.cname("dns.test", "EDGE.dns.test"),
                Dns.a("unrelated.test", "192.0.2.66"),
            )
            reply(packet, Dns.answer(packet.message, records))
        }.use { dns ->
            val bootstrap = bootstrap(dns.port, servers = listOf(DnsProxy.ADDRESS, "not-an-address", "127.0.0.1"))
            assertEquals(listOf("192.0.2.7"), bootstrap.ask())
            assertArrayEquals(Dns.name("dns.test"), dns.queries.single().copyOfRange(12, 22))
            now += 299_000
            bootstrap.ask()
            assertEquals("kept for five minutes at least", 1, dns.queries.size)
            now += 1_000
            bootstrap.ask()
            assertEquals(2, dns.queries.size)
            bootstrap.forget()
            bootstrap.ask()
            assertEquals(3, dns.queries.size)
        }
    }

    @Test
    fun repliesThatDoNotMatchAreIgnored() {
        UdpServer { packet ->
            val query = packet.message
            val fake = listOf(Dns.a("dns.test", "192.0.2.66"))
            // From another port.
            DatagramSocket().use { it.reply(packet, Dns.answer(query, fake)) }
            // Another id, another question, not an answer, cut.
            reply(packet, Dns.answer(query.copyOf().apply { setU16(0, u16(0) xor 1) }, fake))
            reply(packet, Dns.answer(Dns.query("evil.test", id = query.u16(0)), listOf(Dns.a("evil.test", "192.0.2.66"))))
            reply(packet, query)
            send(DatagramPacket(ByteArray(5), 5, packet.address, packet.port))
            reply(packet, Dns.answer(query, listOf(Dns.a("dns.test", "192.0.2.1"))))
        }.use { dns -> assertEquals(listOf("192.0.2.1"), bootstrap(dns.port).ask()) }
    }

    @Test
    fun cnameLoopsAndEmptyAnswersEnd() {
        UdpServer { packet ->
            reply(packet, Dns.answer(packet.message, listOf(Dns.cname("dns.test", "b.test"), Dns.cname("b.test", "dns.test"))))
        }.use { dns -> assertThrows(UnknownHostException::class.java) { bootstrap(dns.port).ask() } }
        UdpServer { packet -> reply(packet, Dns.answer(packet.message, rcode = RCODE_NXDOMAIN)) }
            .use { dns -> assertThrows(UnknownHostException::class.java) { bootstrap(dns.port).ask() } }
    }

    @Test
    fun theNextServerIsAskedWhenOneIsSilent() {
        var asked = 0
        UdpServer { packet ->
            if (++asked == 2) reply(packet, Dns.answer(packet.message, listOf(Dns.a("dns.test", "192.0.2.1"))))
        }.use { dns ->
            assertEquals(listOf("192.0.2.1"), bootstrap(dns.port, servers = listOf("127.0.0.1", "127.0.0.1")).ask())
        }
    }
}
