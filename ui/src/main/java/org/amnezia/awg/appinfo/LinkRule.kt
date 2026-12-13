/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

/**
 * The link rule of the Core (`checkLink` in `internal/appinfo/validate.go`), together with the
 * parts of Go's `net/url.Parse` and `net/netip.ParseAddr` that it relies on, rewritten step by
 * step. The app must accept exactly the links the Core accepts: never one the Core would refuse,
 * and never hide one an admin saved without an error. No URL library is used here because OkHttp's
 * `HttpUrl` and Android's `Uri` read some links differently from Go (backslashes, upper-case
 * schemes, bad percent escapes, ports, empty labels).
 *
 * A trimmed link is accepted when:
 * - it is printable ASCII (0x21 to 0x7E) without a backslash and at most
 *   [AppInfoParser.MAX_URL_BYTES] long;
 * - it starts with `https://` (lower case);
 * - every `%` in its path and fragment starts an escape (`%` and two hex digits). The query is not
 *   checked, as in Go;
 * - its authority (up to the first `/`, `?` or `#`) has no `@`, so it has no user name or password;
 * - its host has no `%` and is one of: an IPv6 address in brackets (no zone), an IPv4 address
 *   `a.b.c.d` (no leading zeros), or dot-separated labels of 1 to 63 letters, digits, `-` and `_`,
 *   at most 253 long, whose last label is not a number;
 * - its port, if any, is 1 to 65535 (`host:` with an empty port means the default).
 *
 * `LinkRuleTest` holds the Core's `TestCheckLink` vectors. Change both sides together.
 */
internal object LinkRule {
    private const val PREFIX = "https://"
    private const val MAX_HOST_LENGTH = 253
    private const val MAX_LABEL_LENGTH = 63
    private const val MAX_PORT = 65535
    private const val IPV6_BYTES = 16
    private const val IPV4_BYTES = 4
    private const val IPV6_GROUP_DIGITS = 4

    /** True if [link], already trimmed, follows the Core's link rule. */
    fun accepts(link: String): Boolean {
        // The Core counts bytes; for ASCII (checked first) that is the length.
        if (link.any { it < '!' || it > '~' || it == '\\' } || link.length > AppInfoParser.MAX_URL_BYTES) return false
        if (!link.startsWith(PREFIX)) return false
        // url.Parse: the fragment follows the first '#'; the query follows the first '?' before it;
        // the authority runs from "//" to the first '/' after it.
        val fragment = link.substringAfter('#', missingDelimiterValue = "")
        val authorityAndPath = link.substringBefore('#').substring(PREFIX.length).substringBefore('?')
        val authority = authorityAndPath.substringBefore('/')
        val path = authorityAndPath.substring(authority.length)
        if (!hasValidEscapes(path) || !hasValidEscapes(fragment)) return false
        // An '@' makes url.Parse set a user, or fail: refused either way.
        if ('@' in authority) return false
        return isHostAndPort(authority)
    }

    /** url.Parse's parseHost (https: at most one ':' outside brackets) and the Core's host and port rules. */
    private fun isHostAndPort(hostPort: String): Boolean {
        // A host may only escape "%25" (a zone) or non-ASCII bytes; neither passes the host rules.
        if ('%' in hostPort) return false
        val host: String
        val colonPort: String
        if (hostPort.startsWith('[')) {
            val close = hostPort.lastIndexOf(']')
            if (hostPort.lastIndexOf('[') > 0 || close < 0) return false
            host = hostPort.substring(1, close)
            colonPort = hostPort.substring(close + 1)
            if (!isOptionalPort(colonPort) || !isIpv6(host)) return false
        } else {
            val colon = hostPort.indexOf(':')
            if (colon >= 0 && hostPort.lastIndexOf(':') != colon) return false
            host = if (colon >= 0) hostPort.substring(0, colon) else hostPort
            colonPort = if (colon >= 0) hostPort.substring(colon) else ""
            if (!isOptionalPort(colonPort) || !isDomainOrIpv4(host)) return false
        }
        return isPort(colonPort.removePrefix(":"))
    }

    /** Empty, or ':' followed by digits (possibly none). */
    private fun isOptionalPort(colonPort: String): Boolean =
        colonPort.isEmpty() || colonPort[0] == ':' && colonPort.drop(1).all { it in '0'..'9' }

    /** Empty (the default port) or a number from 1 to 65535; [port] has only digits. */
    private fun isPort(port: String): Boolean {
        if (port.isEmpty()) return true
        val number = port.toIntOrNull() ?: return false
        return number in 1..MAX_PORT
    }

    /** Labels of letters, digits, '-' and '_'; a last label that reads as a number needs an IPv4 address. */
    private fun isDomainOrIpv4(host: String): Boolean {
        if (host.length > MAX_HOST_LENGTH) return false
        val labels = host.split('.')
        if (labels.any { it.isEmpty() || it.length > MAX_LABEL_LENGTH || !it.all(::isLabelChar) }) return false
        return !isNumber(labels.last()) || isIpv4(host)
    }

    private fun isLabelChar(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_'

    /** Decimal digits, or anything starting with 0x (browsers read both as a number). */
    private fun isNumber(label: String): Boolean =
        label.startsWith("0x") || label.startsWith("0X") || label.isNotEmpty() && label.all { it in '0'..'9' }

    /** netip.ParseAddr's IPv4 form: four decimal fields 0 to 255, no leading zeros. */
    private fun isIpv4(address: String): Boolean {
        var value = 0
        var digits = 0
        var dots = 0
        address.forEachIndexed { index, c ->
            when {
                c in '0'..'9' -> {
                    if (digits == 1 && value == 0) return false
                    value = value * 10 + (c - '0')
                    digits++
                    if (value > 255) return false
                }
                c == '.' -> {
                    if (index == 0 || index == address.length - 1 || address[index - 1] == '.' || dots == 3) return false
                    dots++
                    value = 0
                    digits = 0
                }
                else -> return false
            }
        }
        return dots == 3
    }

    /**
     * netip.ParseAddr for an address that must be IPv6 without a zone: hex groups of 1 to 4 digits,
     * at most one "::" that stands for at least one group, and an IPv4 address only in the last 4 bytes.
     */
    private fun isIpv6(address: String): Boolean {
        // ParseAddr decides by the first '.', ':' or '%': only ':' is IPv6 ('%' would be a zone).
        val first = address.indexOfFirst { it == '.' || it == ':' || it == '%' }
        if (first < 0 || address[first] != ':' || '%' in address) return false
        var s = address
        var ellipsis = -1
        if (s.startsWith("::")) {
            ellipsis = 0
            s = s.substring(2)
            if (s.isEmpty()) return true
        }
        var filled = 0
        while (filled < IPV6_BYTES) {
            var off = 0
            while (off < s.length) {
                if (hexValue(s[off]) < 0) break
                if (off >= IPV6_GROUP_DIGITS) return false
                off++
            }
            if (off == 0) return false
            if (off < s.length && s[off] == '.') {
                if (ellipsis < 0 && filled != IPV6_BYTES - IPV4_BYTES) return false
                if (filled + IPV4_BYTES > IPV6_BYTES || !isIpv4(s)) return false
                s = ""
                filled += IPV4_BYTES
                break
            }
            filled += 2
            s = s.substring(off)
            if (s.isEmpty()) break
            if (s[0] != ':' || s.length == 1) return false
            s = s.substring(1)
            if (s[0] == ':') {
                if (ellipsis >= 0) return false
                ellipsis = filled
                s = s.substring(1)
                if (s.isEmpty()) break
            }
        }
        if (s.isNotEmpty()) return false
        // Too short needs a "::"; a full address must not have one (it would stand for nothing).
        return if (filled < IPV6_BYTES) ellipsis >= 0 else ellipsis < 0
    }

    /** Every '%' is followed by two hex digits (url.Parse's check for the path and fragment). */
    private fun hasValidEscapes(part: String): Boolean {
        var index = 0
        while (index < part.length) {
            if (part[index] != '%') {
                index++
                continue
            }
            if (index + 2 >= part.length || hexValue(part[index + 1]) < 0 || hexValue(part[index + 2]) < 0) return false
            index += 3
        }
        return true
    }

    /** The value of an ASCII hex digit, or -1 (Character.digit would also take non-ASCII digits). */
    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
