/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

import org.amnezia.awg.account.RegionCode
import org.amnezia.awg.account.api.EngineParamDto
import org.amnezia.awg.account.api.NetworkProfileDto
import org.amnezia.awg.account.api.NetworkServerDto
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.crypto.KeyFormatException
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale

/**
 * Checks a network profile from the Core (or read back from storage) and builds a [NetworkProfile].
 * The answer is server-supplied input that later becomes tunnel config lines, so every value is
 * checked before the app uses it (secure-config-storage: never trust a payload).
 *
 * The profile is refused (null) when something the whole tunnel needs is wrong: no device id, an
 * IPv4 address that is not `a.b.c.d/prefix`, no usable DNS server or route, or an `expires_at`
 * that is not RFC 3339. Smaller faults are dropped instead: an invalid IPv6 address becomes null,
 * an invalid DNS server or route is left out, an MTU outside 576 to 9000 means the engine default,
 * an invalid keepalive means none.
 *
 * A **server** is dropped (the others are kept) when its region code is not a Core region code,
 * its country code is not two letters, its endpoint is not `host:port` (domain name, IPv4, or IPv6
 * in brackets; port 1 to 65535), its public key is not Base64 of 32 bytes, or its obfuscation list
 * is not usable: a key the engine does not know ([ENGINE_PARAMS], the Core's list), a key twice,
 * more than [MAX_PARAMS] entries, or a value that is empty, longer than [MAX_PARAM_LENGTH], has
 * characters outside printable ASCII, a `#` (the config parser would cut it there) or white space
 * at either end. A partial parameter set would not complete a handshake, so the server goes. A bad
 * city name becomes empty (it is only shown).
 *
 * The **Auto order** (`auto_rank`) counts only as a whole: a rank below 1, a rank used twice or a
 * server without one means that this answer has no order, and every server is kept without a rank.
 * The check runs before servers are dropped, so a dropped one leaves a gap and nothing more. A
 * stored profile may have servers without a rank ([NetworkProfile.withAutoRanksOf]).
 *
 * Plain Kotlin, JVM-tested.
 */
object NetworkProfileParser {
    /** The AmneziaWG parameters the engine and the Core accept (the Core's `engineParamOrder`). */
    val ENGINE_PARAMS: Set<String> = setOf(
        "Jc", "Jmin", "Jmax", "S1", "S2", "S3", "S4", "H1", "H2", "H3", "H4", "I1", "I2", "I3", "I4", "I5",
        "HeaderProtectionKey", "ContentPaddingAddition",
        "RekeyAfterTime", "RekeyTimeout", "RejectAfterTime", "KeepaliveTimeout", "MaxHandshakeAttempts",
        "RandomTrailers", "DisableCookies",
    )

    const val MAX_PARAMS = 32
    const val MAX_PARAM_LENGTH = 2048
    const val MIN_MTU = 576
    const val MAX_MTU = 9000
    private const val MAX_CITY_CODE_POINTS = 100
    private const val MAX_HOST_LENGTH = 253
    private const val MAX_DEVICE_ID_LENGTH = 64
    private val DEVICE_ID = Regex("^[0-9A-Za-z-]+$")
    private val COUNTRY = Regex("^[A-Za-z]{2}$")
    private val HOST_LABEL = Regex("^[A-Za-z0-9_]([A-Za-z0-9_-]{0,61}[A-Za-z0-9_])?$")

    /**
     * The profile, or null when it cannot be used at all (see the class comment).
     *
     * @param stored [dto] was written by [toDto], where only some servers may have a rank.
     */
    fun parse(dto: NetworkProfileDto, stored: Boolean = false): NetworkProfile? {
        val deviceId = dto.deviceId?.trim()
            ?.takeIf { it.length in 1..MAX_DEVICE_ID_LENGTH && DEVICE_ID.matches(it) } ?: return null
        val address = dto.address?.trim()?.takeIf { isIpv4Cidr(it) } ?: return null
        val dns = dto.dns.orEmpty().map { it.trim() }.filter { isIpv4(it) || isIpv6(it) }.distinct()
        if (dns.isEmpty()) return null
        val allowedIps = dto.allowedIps.orEmpty().map { it.trim() }.filter { isIpv4Cidr(it) || isIpv6Cidr(it) }.distinct()
        if (allowedIps.isEmpty()) return null
        val expiresAt = dto.expiresAt?.let(::parseTime) ?: return null
        val ranked = hasAutoOrder(dto.servers.orEmpty(), someMayBeMissing = stored)
        return NetworkProfile(
            deviceId = deviceId,
            address = address,
            addressV6 = dto.addressV6?.trim()?.takeIf { isIpv6Cidr(it) },
            dns = dns,
            mtu = dto.mtu?.takeIf { it in MIN_MTU..MAX_MTU },
            persistentKeepalive = dto.persistentKeepalive?.takeIf { it in 0..65535 } ?: 0,
            allowedIps = allowedIps,
            expiresAtMillis = expiresAt,
            servers = dto.servers.orEmpty().mapNotNull(::server).map { if (ranked) it else it.copy(autoRank = null) },
        )
    }

    /** Whether the ranks of [servers] are an order: from 1, each once, and none missing unless allowed. */
    private fun hasAutoOrder(servers: List<NetworkServerDto>, someMayBeMissing: Boolean): Boolean {
        val ranks = servers.mapNotNull { it.autoRank }
        if (!someMayBeMissing && ranks.size != servers.size) return false
        return ranks.all { it >= 1 } && ranks.distinct().size == ranks.size
    }

    /** [profile] in the wire shape (for storage; [parse] reads it back). */
    fun toDto(profile: NetworkProfile) = NetworkProfileDto(
        deviceId = profile.deviceId,
        address = profile.address,
        addressV6 = profile.addressV6,
        dns = profile.dns,
        mtu = profile.mtu,
        persistentKeepalive = profile.persistentKeepalive,
        allowedIps = profile.allowedIps,
        expiresAt = Instant.ofEpochMilli(profile.expiresAtMillis).toString(),
        servers = profile.servers.map { server ->
            NetworkServerDto(
                regionCode = server.regionCode,
                countryCode = server.countryCode,
                city = server.city,
                endpoint = server.endpoint,
                serverPublicKey = server.serverPublicKey,
                obfuscation = server.obfuscation.map { EngineParamDto(it.key, it.value) },
                autoRank = server.autoRank,
            )
        },
    )

    /** The server, or null when it must be dropped. [parse] checks its rank together with the others'. */
    fun server(dto: NetworkServerDto): NetworkServer? {
        val region = RegionCode.normalize(dto.regionCode).takeIf { it != RegionCode.AUTO } ?: return null
        val country = dto.countryCode?.trim()?.takeIf { COUNTRY.matches(it) }?.uppercase(Locale.ROOT) ?: return null
        val endpoint = dto.endpoint?.let(::endpoint) ?: return null
        val key = dto.serverPublicKey?.trim()?.takeIf(::isPublicKey) ?: return null
        val obfuscation = obfuscation(dto.obfuscation.orEmpty()) ?: return null
        return NetworkServer(
            regionCode = region,
            countryCode = country,
            city = city(dto.city),
            endpoint = endpoint.text,
            host = endpoint.host,
            port = endpoint.port,
            serverPublicKey = key,
            obfuscation = obfuscation,
            autoRank = dto.autoRank,
        )
    }

    private class Endpoint(val text: String, val host: String, val port: Int)

    /** `host:port` with a domain name or IPv4 host, or `[ipv6]:port`. */
    private fun endpoint(value: String): Endpoint? {
        if (value.isEmpty() || value.length > MAX_HOST_LENGTH + 8 || value.any { it.isWhitespace() }) return null
        val host: String
        val portText: String
        if (value.startsWith("[")) {
            val close = value.indexOf("]:")
            if (close < 0) return null
            host = value.substring(1, close)
            portText = value.substring(close + 2)
            if (!isIpv6(host)) return null
        } else {
            val colon = value.indexOf(':')
            if (colon <= 0 || colon != value.lastIndexOf(':')) return null
            host = value.substring(0, colon)
            portText = value.substring(colon + 1)
            if (!isIpv4(host) && !isHostName(host)) return null
        }
        if (portText.isEmpty() || portText.length > 5 || !portText.all { it in '0'..'9' }) return null
        val port = portText.toInt()
        if (port !in 1..65535) return null
        return Endpoint(value, host, port)
    }

    private fun isPublicKey(value: String): Boolean = try {
        Key.fromBase64(value)
        true
    } catch (e: KeyFormatException) {
        false
    }

    private fun obfuscation(params: List<EngineParamDto>): List<ObfuscationParam>? {
        if (params.size > MAX_PARAMS) return null
        val seen = HashSet<String>()
        return params.map { param ->
            val key = param.key ?: return null
            val value = param.value ?: return null
            if (key !in ENGINE_PARAMS || !seen.add(key) || !isParamValue(value)) return null
            ObfuscationParam(key, value)
        }
    }

    private fun isParamValue(value: String): Boolean =
        value.length in 1..MAX_PARAM_LENGTH && value.first() != ' ' && value.last() != ' ' &&
            value.all { it in ' '..'~' && it != '#' }

    private fun city(value: String?): String {
        val text = value?.trim() ?: return ""
        if (text.codePointCount(0, text.length) > MAX_CITY_CODE_POINTS) return ""
        var i = 0
        while (i < text.length) {
            val codePoint = text.codePointAt(i)
            if (Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT.toInt() ||
                Character.getType(codePoint) == Character.SURROGATE.toInt()
            ) return ""
            i += Character.charCount(codePoint)
        }
        return text
    }

    private fun parseTime(value: String): Long? = try {
        OffsetDateTime.parse(value.trim()).toInstant().toEpochMilli()
    } catch (e: DateTimeException) {
        null
    } catch (e: ArithmeticException) {
        null
    }

    private fun isHostName(host: String): Boolean {
        if (host.isEmpty() || host.length > MAX_HOST_LENGTH) return false
        val labels = host.removeSuffix(".").split('.')
        if (labels.any { !HOST_LABEL.matches(it) }) return false
        // A last label of digits only is an IPv4 address (checked separately), not a name.
        return !labels.last().all { it in '0'..'9' }
    }

    internal fun isIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.length in 1..3 && part.all { it in '0'..'9' } && (part.length == 1 || part[0] != '0') && part.toInt() <= 255
        }
    }

    internal fun isIpv6(value: String): Boolean {
        if (value.length !in 2..45 || value.contains(":::")) return false
        val tailStart = value.lastIndexOf(':') + 1
        if (tailStart == 0) return false
        var text = value
        if ('.' in value.substring(tailStart)) {
            // An embedded IPv4 address (::ffff:192.0.2.1) counts as two groups.
            if (!isIpv4(value.substring(tailStart))) return false
            text = value.substring(0, tailStart) + "0:0"
        }
        val halves = text.split("::")
        if (halves.size > 2) return false
        val groups = halves.map { half ->
            if (half.isEmpty()) emptyList() else half.split(':').takeIf { list ->
                list.all { group -> group.length in 1..4 && group.all { it.isHexDigit() } }
            } ?: return false
        }
        return if (groups.size == 2) groups[0].size + groups[1].size <= 7 else groups[0].size == 8
    }

    private fun isIpv4Cidr(value: String): Boolean = isCidr(value, 32, ::isIpv4)

    private fun isIpv6Cidr(value: String): Boolean = isCidr(value, 128, ::isIpv6)

    private fun isCidr(value: String, maxPrefix: Int, address: (String) -> Boolean): Boolean {
        val slash = value.indexOf('/')
        if (slash <= 0 || slash != value.lastIndexOf('/')) return false
        val prefix = value.substring(slash + 1)
        if (prefix.isEmpty() || prefix.length > 3 || !prefix.all { it in '0'..'9' }) return false
        if (prefix.length > 1 && prefix[0] == '0') return false
        return prefix.toInt() <= maxPrefix && address(value.substring(0, slash))
    }

    private fun Char.isHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
