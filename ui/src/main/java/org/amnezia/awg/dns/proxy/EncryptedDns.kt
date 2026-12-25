/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

import kotlinx.serialization.Serializable

/** How queries reach a DNS server. */
enum class DnsProtocol { PLAIN, DOT, DOH }

/**
 * A DNS server reached over TLS: [DnsProtocol.DOT] (RFC 7858) or [DnsProtocol.DOH] (RFC 8484).
 *
 * @param host the server's name (or IPv4 address), checked against its certificate.
 * @param path the DoH path with its query, such as `/dns-query`; empty for DoT. May hold the user's
 *   own id at a DNS service: never log it.
 * @param ips known IPv4 addresses of [host]; empty means [host] is looked up when needed.
 */
@Serializable
data class EncryptedDns(
    val protocol: DnsProtocol,
    val host: String,
    val port: Int,
    val path: String = "",
    val ips: List<String> = emptyList(),
)

/**
 * The engine's side of the DNS proxy: queries that apps sent to the tunnel's own DNS address
 * ([DnsProxy.ADDRESS]), one packet each. A packet is the asking socket (4 bytes IPv4 address, 2
 * bytes port, network order), which an answer repeats unchanged, then the DNS message.
 */
interface DnsPacketChannel {
    /** Waits for the next packet and returns its length in [buffer]. Throws `IOException` when closed. */
    fun receive(buffer: ByteArray): Int

    /** Sends one packet. Thread-safe. Throws `IOException` if it cannot be sent. */
    fun send(packet: ByteArray)
}
