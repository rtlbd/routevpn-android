/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.network.NetworkProfile
import org.amnezia.awg.account.network.NetworkServer
import org.amnezia.awg.account.network.ObfuscationParam
import org.amnezia.awg.crypto.KeyPair

/** Fleet profiles for the local switch tests: TEST-NET addresses, throw-away keys, sample values. */
object LocalSwitchTestData {
    const val DEVICE = "6f1c3b0e-0000-4000-8000-000000000001"
    const val FLEET_ADDRESS = "10.200.0.7/32"

    /** Sample obfuscation; [jc] and [h] differ per server so a mix-up shows. */
    fun obfuscation(jc: Int = 4, h: Long = 1_418_453_080L) = listOf(
        ObfuscationParam("Jc", "$jc"),
        ObfuscationParam("Jmin", "40"),
        ObfuscationParam("Jmax", "70"),
        ObfuscationParam("S1", "52"),
        ObfuscationParam("S2", "88"),
        ObfuscationParam("H1", "${h + 1}"),
        ObfuscationParam("H2", "${h + 2}"),
        ObfuscationParam("H3", "${h + 3}"),
        ObfuscationParam("H4", "${h + 4}"),
        ObfuscationParam("I1", "<b 0xf6ab3267fa><c><t><r 10>"),
    )

    fun server(
        region: String,
        host: String,
        key: String = KeyPair().publicKey.toBase64(),
        obfuscation: List<ObfuscationParam> = obfuscation(),
        country: String = region.take(2).uppercase(),
        port: Int = 51820,
        rank: Int? = null,
    ) = NetworkServer(region, country, "City", "$host:$port", host, port, key, obfuscation, rank)

    /** Two Singapore servers, one in India and one in Germany, each with its own parameters. */
    fun servers() = listOf(
        server("sg", "203.0.113.1", obfuscation = obfuscation(4, 1_418_453_080L)),
        server("sg", "203.0.113.2", obfuscation = obfuscation(5, 1_518_453_080L)),
        server("in", "203.0.113.3", obfuscation = obfuscation(6, 1_618_453_080L)),
        server("de", "203.0.113.4", obfuscation = obfuscation(7, 1_718_453_080L)),
    )

    fun profile(
        servers: List<NetworkServer> = servers(),
        expiresAtMillis: Long = Long.MAX_VALUE,
        deviceId: String = DEVICE,
    ) = NetworkProfile(
        deviceId = deviceId,
        address = FLEET_ADDRESS,
        addressV6 = null,
        dns = listOf("1.1.1.1", "1.0.0.1"),
        mtu = 1280,
        persistentKeepalive = 25,
        allowedIps = listOf("0.0.0.0/0", "::/0"),
        expiresAtMillis = expiresAtMillis,
        servers = servers,
    )
}
