/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom

/**
 * Finds the addresses of the encrypted DNS server itself. Only its own name is ever asked in plain
 * DNS, and never through the system resolver: with the VPN on, that asks the tunnel's DNS server,
 * which is this proxy, and would wait for itself.
 *
 * A wrong answer cannot do more than break DNS: the server still has to prove its name with TLS.
 */
internal class DnsBootstrap(
    private val server: EncryptedDns,
    private val servers: suspend () -> List<String>,
    private val tuning: DnsProxyTuning,
) {
    private class Found(val addresses: List<InetAddress>, val seconds: Long)

    private val fixed = server.ips.mapNotNull(::ipv4).ifEmpty { listOfNotNull(ipv4(server.host)) }
        .map { InetAddress.getByAddress(server.host, it) }
    private val lookup = Mutex()
    private val lock = Any()
    private var found: Found? = null
    private var foundAt = 0L
    private var generation = 0

    /** The server's addresses, never empty. Blocks: call on an IO thread. */
    @Throws(IOException::class)
    suspend fun addresses(): List<InetAddress> {
        if (fixed.isNotEmpty()) return fixed
        return lookup.withLock {
            val asked = synchronized(lock) {
                val age = tuning.clock() - foundAt
                found?.takeIf { age in 0 until it.seconds * 1000 }?.let { return@withLock it.addresses }
                generation
            }
            val result = ask()
            synchronized(lock) {
                if (asked == generation) {
                    found = result
                    foundAt = tuning.clock()
                }
            }
            result.addresses
        }
    }

    /** The network changed: another one may give other addresses. Never blocks. */
    fun forget() = synchronized(lock) {
        generation++
        found = null
    }

    private suspend fun ask(): Found {
        val usable = servers().filter { it != DnsProxy.ADDRESS }.mapNotNull(::ipv4)
        for (address in usable.ifEmpty { FALLBACK.mapNotNull(::ipv4) }.take(MAX_SERVERS)) {
            try {
                askServer(InetAddress.getByAddress(address))?.let { return it }
            } catch (_: IOException) {
                // The next server may answer.
            }
        }
        throw UnknownHostException("DNS server")
    }

    private fun askServer(dns: InetAddress): Found? {
        val query = addressQuery(random.nextInt(0x10000), server.host)?.let(DnsQuery::parse) ?: return null
        DatagramSocket().use { socket ->
            // Connected: the system drops packets from any other address or port.
            socket.connect(dns, tuning.bootstrapPort)
            socket.send(DatagramPacket(query.message, query.message.size))
            val deadline = System.nanoTime() + tuning.bootstrapMillis * 1_000_000
            val packet = DatagramPacket(ByteArray(MAX_PACKET), MAX_PACKET)
            while (true) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) throw SocketTimeoutException()
                socket.soTimeout = left.toInt()
                packet.length = MAX_PACKET
                socket.receive(packet)
                val answer = packet.data.copyOf(packet.length)
                if (query.isAnsweredBy(answer) && answer.u16(0) == query.message.u16(0)) return read(answer)
            }
        }
    }

    /** The A records of the server's name, or of the name its CNAMEs lead to. */
    private fun read(answer: ByteArray): Found? {
        if (answer.rcode != RCODE_OK) return null
        val records = answer.records(answer.questionEnd())?.filter { it.section == 1 } ?: return null
        var name = answer.readName(DNS_HEADER) ?: return null
        var seconds = MAX_SECONDS
        repeat(MAX_CNAMES) {
            val own = records.filter { answer.readName(it.ownerAt) == name }
            val addresses = own.filter { it.type == TYPE_A && it.dataLength == 4 }
            val cname = own.firstOrNull { it.type == TYPE_CNAME }
            for (record in addresses + listOfNotNull(cname)) seconds = minOf(seconds, answer.ttl(record.ttlAt))
            if (addresses.isNotEmpty()) {
                return Found(
                    addresses.map { InetAddress.getByAddress(server.host, answer.copyOfRange(it.dataAt, it.dataAt + 4)) },
                    seconds.coerceAtLeast(MIN_SECONDS),
                )
            }
            name = cname?.let { answer.readName(it.dataAt) } ?: return null
        }
        return null
    }

    private companion object {
        val FALLBACK = listOf("1.1.1.1", "9.9.9.9")
        const val MAX_SERVERS = 4
        const val MAX_CNAMES = 8
        const val MAX_PACKET = 1500
        const val MIN_SECONDS = 300L
        const val MAX_SECONDS = 3600L
        val random = SecureRandom()

        /** The bytes of an IPv4 address; null for anything else (`InetAddress` would look names up). */
        fun ipv4(text: String): ByteArray? {
            val octets = text.split('.').map { it.toIntOrNull()?.takeIf { octet -> octet in 0..255 } ?: return null }
            return if (octets.size == 4) ByteArray(4) { octets[it].toByte() } else null
        }
    }
}
