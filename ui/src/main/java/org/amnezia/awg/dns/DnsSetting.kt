/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import kotlinx.serialization.Serializable
import org.amnezia.awg.dns.proxy.DnsProtocol
import org.amnezia.awg.dns.proxy.EncryptedDns

/** The blocking services of the DNS screen. [servers] answer plain DNS, DoT and DoH as [host]. */
enum class DnsPreset(val servers: List<String>, private val host: String) {
    /** AdGuard DNS: ads and trackers. */
    BLOCK_ADS(listOf("94.140.14.14", "94.140.15.15"), "dns.adguard-dns.com"),

    /** Cloudflare 1.1.1.1 for Families: malware and adult sites. */
    FAMILY(listOf("1.1.1.3", "1.0.0.3"), "family.cloudflare-dns.com"),
    ;

    fun upstream(encryption: DnsProtocol): DnsUpstream = when (encryption) {
        DnsProtocol.PLAIN -> DnsUpstream.Plain(servers)
        DnsProtocol.DOT -> DnsUpstream.Encrypted(EncryptedDns(encryption, host, DnsAddress.DOT_PORT, ips = servers))
        DnsProtocol.DOH -> DnsUpstream.Encrypted(EncryptedDns(encryption, host, DnsAddress.DOH_PORT, DnsAddress.DOH_PATH, servers))
    }
}

/**
 * A server the user added. The addresses are checked and in the form [DnsAddress] gives them: one or
 * two IPv4 addresses for [DnsProtocol.PLAIN], a host name for DoT, an https URL for DoH.
 */
@Serializable
data class CustomDns(val id: String, val name: String, val protocol: DnsProtocol, val addresses: List<String>) {
    /** Null if the stored addresses cannot be used. */
    val upstream: DnsUpstream?
        get() = when (protocol) {
            DnsProtocol.PLAIN -> addresses.takeIf { list -> list.isNotEmpty() && list.all { DnsRules.check(it) == DnsAddressCheck.OK } }
                ?.let { DnsUpstream.Plain(it) }
            else -> addresses.singleOrNull()?.let { DnsAddress.server(protocol, it) }?.let { DnsUpstream.Encrypted(it) }
        }
}

/** What answers the tunnel's DNS queries. */
sealed interface DnsUpstream {
    /** The servers RouteVPN sends with the connection. */
    data object Server : DnsUpstream

    /** These IPv4 servers, asked by Android itself. */
    data class Plain(val servers: List<String>) : DnsUpstream

    /** One server over TLS, asked by the app (`proxy/DnsProxy`). */
    data class Encrypted(val server: EncryptedDns) : DnsUpstream
}

/**
 * The stored choice (Settings > DNS).
 *
 * @param selected a [DnsPreset] name, the id of one of [custom], or null for RouteVPN's own servers.
 * @param encryption how the presets are asked; a custom server has its own protocol.
 */
data class DnsSetting(
    val selected: String? = null,
    val encryption: DnsProtocol = DnsProtocol.DOH,
    val custom: List<CustomDns> = emptyList(),
) {
    val preset: DnsPreset?
        get() = DnsPreset.entries.firstOrNull { it.name == selected }

    val selectedCustom: CustomDns?
        get() = custom.firstOrNull { it.id == selected }

    val upstream: DnsUpstream
        get() = preset?.upstream(encryption) ?: selectedCustom?.upstream ?: DnsUpstream.Server

    /** With [server] added, or changed if its id is known. */
    fun with(server: CustomDns): DnsSetting =
        if (custom.any { it.id == server.id }) copy(custom = custom.map { if (it.id == server.id) server else it })
        else copy(custom = custom + server)

    /** Without the server [id]; back to RouteVPN's own if it was in use. */
    fun without(id: String): DnsSetting = copy(selected = selected.takeIf { it != id }, custom = custom.filter { it.id != id })
}
