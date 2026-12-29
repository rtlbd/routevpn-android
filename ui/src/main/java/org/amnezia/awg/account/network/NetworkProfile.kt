/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

/**
 * This device's fleet network profile (`GET /devices/{id}/network`, ADR-0048): one interface
 * address that works on every fleet server the device is installed on, and those servers, so the
 * app can switch servers by reconfiguring its tunnel without asking the Core. It holds **no
 * private key**: the tunnel adds the device's own (as `vpn/RouteConfig` does for a connection).
 *
 * Build instances with [NetworkProfileParser]: every value has passed its checks (the constructor
 * checks nothing). Endpoints, keys and obfuscation values are sensitive (a censor could use them
 * to find or fingerprint the servers): [toString] never prints them.
 *
 * @property deviceId the Core device id this profile belongs to.
 * @property address the IPv4 interface address with its prefix (`10.200.0.2/32`).
 * @property addressV6 the IPv6 interface address with its prefix, or null (the Core sends none yet).
 * @property dns DNS server addresses (IP literals), never empty.
 * @property mtu the interface MTU, or null for the engine's default (1280).
 * @property persistentKeepalive seconds between keepalives, 0 for none.
 * @property allowedIps the routes (`0.0.0.0/0`, `::/0`), never empty.
 * @property expiresAtMillis end of the subscription (epoch milliseconds): every server removes the
 *   device at this time unless a renewal reaches it, so the profile is not usable after it.
 * @property servers the usable servers in the Core's order (region, country, city, endpoint). It can
 *   be empty, or hold fewer servers than the plan allows (right after the first connect or a key
 *   rotation the others follow within seconds).
 */
data class NetworkProfile(
    val deviceId: String,
    val address: String,
    val addressV6: String?,
    val dns: List<String>,
    val mtu: Int?,
    val persistentKeepalive: Int,
    val allowedIps: List<String>,
    val expiresAtMillis: Long,
    val servers: List<NetworkServer>,
) {
    /** The region codes that have at least one server, in the order of [servers]. */
    val regions: List<String>
        get() = servers.map { it.regionCode }.distinct()

    /** The servers of [regionCode] (lower case, as in `GET /vpn/servers`), in the Core's order. */
    fun serversIn(regionCode: String): List<NetworkServer> = servers.filter { it.regionCode == regionCode }

    /** Whether at least one server has a [NetworkServer.autoRank] (an older Core sends none). */
    val hasAutoRanks: Boolean
        get() = servers.any { it.autoRank != null }

    /**
     * This profile with the Auto order of [earlier] (the stored profile of the same device), matched
     * by server public key, when it has no rank of its own: the Core leaves the ranks out when it
     * cannot tell where the phone is (a request through the VPN). The kept ranks are numbered again
     * from 1; a server [earlier] did not rank stays without one.
     */
    fun withAutoRanksOf(earlier: NetworkProfile): NetworkProfile {
        if (hasAutoRanks || !earlier.hasAutoRanks || !earlier.deviceId.equals(deviceId, ignoreCase = true)) return this
        val order = earlier.servers.filter { it.autoRank != null }.sortedBy { it.autoRank }.map { it.serverPublicKey }.distinct()
        val ranks = servers.indices
            .filter { servers[it].serverPublicKey in order }
            .sortedBy { order.indexOf(servers[it].serverPublicKey) }
            .withIndex().associate { (rank, index) -> index to rank + 1 }
        return copy(servers = servers.mapIndexed { index, server -> server.copy(autoRank = ranks[index]) })
    }

    /** True while [nowMillis] (wall clock) is before [expiresAtMillis]. */
    fun isUsableAt(nowMillis: Long): Boolean = nowMillis < expiresAtMillis

    override fun toString() = "NetworkProfile(servers=${servers.size}, regions=$regions)"
}

/**
 * One fleet server of a [NetworkProfile].
 *
 * @property regionCode the Core's region code, lower case (`sg`, `us-east`).
 * @property countryCode ISO 3166 alpha-2, upper case.
 * @property city display name; may be empty.
 * @property endpoint `host:port` as the tunnel's `Endpoint` line takes it (IPv6 in brackets).
 * @property host the host part of [endpoint] (without brackets).
 * @property port the UDP port of [endpoint], 1 to 65535.
 * @property serverPublicKey the server's public key, standard Base64 of 32 bytes.
 * @property obfuscation the server's AmneziaWG interface parameters in the Core's order, each key
 *   once. They can differ between servers: use exactly these with this server.
 * @property autoRank the place in the Core's order for Auto, from 1 (tried first), each rank once in
 *   a profile (dropped servers leave gaps); null when the Core sent no usable order.
 */
data class NetworkServer(
    val regionCode: String,
    val countryCode: String,
    val city: String,
    val endpoint: String,
    val host: String,
    val port: Int,
    val serverPublicKey: String,
    val obfuscation: List<ObfuscationParam>,
    val autoRank: Int? = null,
) {
    override fun toString() = "NetworkServer(region=$regionCode, obfuscation=${obfuscation.map { it.key }})"
}

/** An AmneziaWG interface parameter (`Jc`, `S1`, `H1`, `I1`, …). The value is never printed. */
data class ObfuscationParam(val key: String, val value: String) {
    override fun toString() = "ObfuscationParam(key=$key)"
}
