/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

/** Which DNS servers the tunnel uses (Settings > DNS). [servers] is null when the user or the server decides. */
enum class DnsMode(val servers: List<String>?) {
    /** The servers RouteVPN sends with the connection. */
    DEFAULT(null),

    /** AdGuard DNS: ads and trackers. */
    BLOCK_ADS(listOf("94.140.14.14", "94.140.15.15")),

    /** Cloudflare 1.1.1.1 for Families: malware and adult sites. */
    FAMILY(listOf("1.1.1.3", "1.0.0.3")),

    /** The user's own ([DnsSetting.custom]). */
    CUSTOM(null),
}

/** The stored choice. [custom] (one or two IPv4 addresses) is kept while another [mode] is used. */
data class DnsSetting(val mode: DnsMode = DnsMode.DEFAULT, val custom: List<String> = emptyList()) {
    /** The servers to put in the config, or null for the ones RouteVPN sent. */
    val servers: List<String>?
        get() = if (mode == DnsMode.CUSTOM) custom.takeIf { it.isNotEmpty() } else mode.servers
}
