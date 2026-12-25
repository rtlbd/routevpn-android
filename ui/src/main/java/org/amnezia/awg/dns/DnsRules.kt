/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import org.amnezia.awg.config.BadConfigException
import org.amnezia.awg.config.Config
import org.amnezia.awg.dns.proxy.DnsProxy
import org.amnezia.awg.splittunnel.SplitTunnelRules
import org.amnezia.awg.splittunnel.TunnelApps
import java.io.IOException

/** Whether a typed DNS server address can be used. */
enum class DnsAddressCheck {
    OK,

    /** Not a complete IPv4 address, or one no server can have (0.0.0.0, 127.x, multicast). */
    INVALID,

    /** A home or office address: with the VPN on, all traffic goes to the VPN server, not there. */
    LOCAL_NETWORK,
}

/**
 * DNS rules for RouteVPN configs. Plain Kotlin, JVM-tested.
 *
 * The engine passes every `DNS` address of `[Interface]` to `VpnService.Builder.addDnsServer`, which
 * throws for loopback and "any" addresses, so [check] refuses those. RouteVPN tunnels carry IPv4
 * only, so an IPv6 server could never answer and is refused too.
 *
 * The config text holds the private key: never log it.
 */
object DnsRules {
    private const val DNS_KEY = "DNS"
    private val OCTET = Regex("0|[1-9][0-9]{0,2}")

    fun check(address: String): DnsAddressCheck {
        val parts = address.split('.')
        if (parts.size != 4 || parts.any { !OCTET.matches(it) }) return DnsAddressCheck.INVALID
        val octets = parts.map { it.toInt() }
        if (octets.any { it > 255 }) return DnsAddressCheck.INVALID
        val (a, b) = octets
        return when {
            a == 0 || a == 127 || a >= 224 -> DnsAddressCheck.INVALID
            a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254) ->
                DnsAddressCheck.LOCAL_NETWORK
            else -> DnsAddressCheck.OK
        }
    }

    /** True for an address a DNS server can have, home networks included. */
    fun isIpv4(address: String): Boolean = check(address) != DnsAddressCheck.INVALID

    /** What the `DNS` line of [config] holds now: servers, then search domains. */
    fun of(config: Config): List<String> =
        config.`interface`.dnsServers.mapNotNull { it.hostAddress } + config.`interface`.dnsSearchDomains

    /** [config] with [entries] as its only `DNS` line (none if empty); [config] itself if nothing changes. */
    @Throws(BadConfigException::class, IOException::class)
    fun apply(config: Config, entries: List<String>): Config {
        if (of(config) == entries) return config
        return Config.parse(apply(config.toAwgQuickString(), entries).byteInputStream())
    }

    /** True if the app itself answers the queries of a tunnel with [config] (DoT, DoH). */
    fun isEncrypted(config: Config): Boolean = DnsProxy.ADDRESS in of(config)

    /**
     * [config] with RouteVPN itself among the apps that use the VPN while [isEncrypted], and without
     * it otherwise (split tunnelling "only selected apps"; other configs are returned as they are).
     * The app asks the encrypted server for all of them, and that must go through the tunnel too,
     * not past it from the phone's own address (or nowhere, with Android's lockdown).
     */
    @Throws(BadConfigException::class, IOException::class)
    fun withOwnApp(config: Config, ownPackage: String): Config {
        val included = (SplitTunnelRules.appsOf(config) as? TunnelApps.Included)?.packages ?: return config
        if ((ownPackage in included) == isEncrypted(config)) return config
        val packages = if (isEncrypted(config)) (included + ownPackage).sorted() else included - ownPackage
        return SplitTunnelRules.apply(config, if (packages.isEmpty()) TunnelApps.All else TunnelApps.Included(packages))
    }

    /** [configText] with the `DNS` lines of `[Interface]` replaced by one for [entries] (none if empty). */
    internal fun apply(configText: String, entries: List<String>): String {
        val out = StringBuilder()
        var inInterface = false
        for (line in configText.lineSequence()) {
            val content = line.substringBefore('#').trim()
            if (content.startsWith("[")) {
                inInterface = content.equals("[Interface]", ignoreCase = true)
                out.append(line).append('\n')
                if (inInterface && entries.isNotEmpty()) out.append("$DNS_KEY = ${entries.joinToString(", ")}\n")
                continue
            }
            if (inInterface && content.substringBefore('=').trim().equals(DNS_KEY, ignoreCase = true)) continue
            out.append(line).append('\n')
        }
        return out.toString()
    }
}
