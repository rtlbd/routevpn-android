/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.amnezia.awg.dns.proxy.DnsProtocol
import org.amnezia.awg.dns.proxy.EncryptedDns

/** What a typed DNS address is: usable (in the form to store), or why not. */
sealed interface TypedAddress {
    data class Ok(val address: String) : TypedAddress
    data object Invalid : TypedAddress
    data object LocalNetwork : TypedAddress
}

/**
 * Reads the DNS addresses users type or paste, as DNS services write them: `dns.example.net` or
 * `tls://dns.example.net` for DoT, `https://dns.example.net/dns-query` (also without `https://` or
 * the path) for DoH, an IPv4 address for plain DNS. Plain Kotlin, JVM-tested.
 */
object DnsAddress {
    const val DOT_PORT = 853
    const val DOH_PORT = 443
    const val DOH_PATH = "/dns-query"
    private const val MAX_LENGTH = 500
    private val LABEL = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

    fun read(protocol: DnsProtocol, typed: String): TypedAddress {
        // Bengali and other digits count as the ones servers know.
        val text = typed.trim().map { Character.digit(it, 10).let { digit -> if (digit >= 0) '0' + digit else it } }.joinToString("")
        if (text.length > MAX_LENGTH) return TypedAddress.Invalid
        val address = when (protocol) {
            DnsProtocol.PLAIN -> ofIp(text, text)
            DnsProtocol.DOT -> {
                val host = text.lowercase().removePrefix("tls://").removeSuffix("/").removeSuffix(".")
                ofHost(host, host)
            }
            DnsProtocol.DOH -> {
                val url = dohUrl(text) ?: return TypedAddress.Invalid
                ofHost(url.host, url.toString())
            }
        }
        // The full form may be longer than what was typed; it is read again from the store.
        return if (address is TypedAddress.Ok && address.address.length > MAX_LENGTH) TypedAddress.Invalid else address
    }

    /** The server a stored DoT host or DoH URL stands for; null if it cannot be used. */
    fun server(protocol: DnsProtocol, address: String): EncryptedDns? {
        if (read(protocol, address) !is TypedAddress.Ok) return null
        return when (protocol) {
            DnsProtocol.PLAIN -> null
            DnsProtocol.DOT -> EncryptedDns(protocol, address, DOT_PORT)
            DnsProtocol.DOH -> dohUrl(address)?.let { url ->
                EncryptedDns(protocol, url.host, url.port, url.encodedPath + url.encodedQuery?.let { "?$it" }.orEmpty())
            }
        }
    }

    /** The part to show in a list: no path, which may hold the user's id at the service. */
    fun host(protocol: DnsProtocol, address: String): String =
        if (protocol == DnsProtocol.DOH) address.toHttpUrlOrNull()?.host ?: address else address

    private fun dohUrl(text: String): HttpUrl? {
        val plain = text.removeSuffix("{?dns}")
        val url = (if ("://" in plain) plain else "https://$plain").toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return null
        return if (url.encodedPath == "/") url.newBuilder().encodedPath(DOH_PATH).build() else url
    }

    private fun ofHost(host: String, stored: String): TypedAddress {
        if (host.isNotEmpty() && host.all { it.isDigit() || it == '.' }) return ofIp(host, stored)
        val labels = host.split('.')
        val valid = host.length <= 253 && labels.size > 1 && labels.all(LABEL::matches)
        return if (valid) TypedAddress.Ok(stored) else TypedAddress.Invalid
    }

    private fun ofIp(ip: String, stored: String): TypedAddress = when (DnsRules.check(ip)) {
        DnsAddressCheck.OK -> TypedAddress.Ok(stored)
        DnsAddressCheck.INVALID -> TypedAddress.Invalid
        DnsAddressCheck.LOCAL_NETWORK -> TypedAddress.LocalNetwork
    }
}
