/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.network.NetworkServer
import java.security.MessageDigest
import java.util.Locale

/**
 * The order in which a local connect (ADR-0048 Phase 4) tries the fleet's servers.
 *
 * **Auto** ([auto]): the Core's order for this phone, servers that were silent lately last.
 *
 * **One region** ([rank]): rendezvous hashing. Each server gets the score SHA-256(device id, server public key) and the
 * servers are tried from the highest score down. The same device always prefers the same server
 * (as long as it is in the profile), different devices spread over the region's servers, and
 * removing one server does not change the order of the others.
 *
 * Pure functions, no I/O, no randomness. Plain Kotlin, JVM-tested.
 */
object ServerOrder {
    /**
     * The servers of [servers] that have a [NetworkServer.autoRank], by rank; the [silent] ones come
     * after all others, by rank among themselves.
     */
    fun auto(servers: List<NetworkServer>, silent: (NetworkServer) -> Boolean): List<NetworkServer> =
        servers.filter { it.autoRank != null }.sortedBy { it.autoRank }.partition { !silent(it) }.let { (first, last) -> first + last }

    /**
     * Every server of [servers], each once, in the order to try them for [deviceId] (the Core
     * device id, compared case-insensitively). Ties (the same public key twice) keep a stable
     * order by endpoint.
     */
    fun rank(deviceId: String, servers: List<NetworkServer>): List<NetworkServer> {
        val device = deviceId.trim().lowercase(Locale.ROOT)
        return servers
            .map { server -> server to score(device, server.serverPublicKey) }
            .sortedWith { a, b ->
                val byScore = compareUnsigned(b.second, a.second)
                if (byScore != 0) byScore else a.first.endpoint.compareTo(b.first.endpoint)
            }
            .map { it.first }
    }

    /** SHA-256 of the device id and the key, with a separator neither can contain. */
    internal fun score(device: String, serverPublicKey: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest("$device\n$serverPublicKey".toByteArray(Charsets.UTF_8))

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val diff = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }
}
