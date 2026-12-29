/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

import org.amnezia.awg.account.TEST_PUBLIC_KEY
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.NetworkProfileDto
import java.time.Instant

/** Sample values for the network profile tests (TEST-NET addresses, throw-away keys). */
object NetworkProfileTestData {
    const val DEVICE = "6f1c3b0e-0000-4000-8000-000000000001"
    const val OTHER_DEVICE = "6f1c3b0e-0000-4000-8000-000000000002"
    const val ETAG = "\"5d41402abc4b2a76b9719d911017c592\""
    const val EXPIRES = "2027-01-11T00:00:00Z"

    /** "Now" for the wall clock: before [EXPIRES]. */
    val NOW: Long = Instant.parse("2026-12-21T00:00:00Z").toEpochMilli()
    val EXPIRES_MILLIS: Long = Instant.parse(EXPIRES).toEpochMilli()

    /** A secret-looking obfuscation value, to check it never shows in toString. */
    const val H1_VALUE = "1418453081"
    const val I1_VALUE = "<b 0xf6ab3267fa><c><t><r 10>"

    fun obfuscationJson(h1: String = H1_VALUE) =
        """[{"key":"Jc","value":"4"},{"key":"Jmin","value":"40"},{"key":"Jmax","value":"70"},{"key":"S1","value":"52"},""" +
            """{"key":"S2","value":"88"},{"key":"H1","value":"$h1"},{"key":"H2","value":"2063118270"},""" +
            """{"key":"H3","value":"947662530"},{"key":"H4","value":"1730015821"},{"key":"I1","value":"$I1_VALUE"}]"""

    fun serverJson(
        region: String = "sg",
        country: String = "SG",
        city: String = "Singapore",
        endpoint: String = "sg-1.vpn.example.net:51820",
        key: String = TEST_PUBLIC_KEY,
        obfuscation: String = obfuscationJson(),
        rank: String? = null,
    ) = """{"region_code":"$region","country_code":"$country","city":"$city","endpoint":"$endpoint",""" +
        """"server_public_key":"$key","obfuscation":$obfuscation${rank?.let { ",\"auto_rank\":$it" }.orEmpty()}}"""

    fun profileJson(
        deviceId: String = DEVICE,
        expiresAt: String = EXPIRES,
        servers: List<String> = listOf(serverJson(), serverJson(endpoint = "203.0.113.2:51820")),
        address: String = "10.200.0.2/32",
    ) = """{"device_id":"$deviceId","address":"$address","address_v6":null,"dns":["1.1.1.1","1.0.0.1"],""" +
        """"mtu":1280,"persistent_keepalive":25,"allowed_ips":["0.0.0.0/0","::/0"],"expires_at":"$expiresAt",""" +
        """"servers":${servers.joinToString(",", "[", "]")}}"""

    fun dto(json: String): NetworkProfileDto = ApiClientFactory.json.decodeFromString(NetworkProfileDto.serializer(), json)

    fun profile(deviceId: String = DEVICE, expiresAt: String = EXPIRES): NetworkProfile =
        requireNotNull(NetworkProfileParser.parse(dto(profileJson(deviceId, expiresAt))))

    fun entry(deviceId: String = DEVICE, expiresAt: String = EXPIRES, etag: String? = ETAG, elapsed: Long = 0) =
        CachedNetworkProfile(profile(deviceId, expiresAt), etag, NOW, elapsed)
}
