/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The link rule shared with the Core. [coreAccepts] and [coreRefuses] are the vectors of the
 * Core's `TestCheckLink` (`internal/appinfo/validate_test.go`), with `routevpn.example` as there;
 * keep them in step. The other tests cover what Go's URL and IP parsers decide for the Core.
 */
class LinkRuleTest {
    private val long = "https://routevpn.example/" + "a".repeat(AppInfoParser.MAX_URL_BYTES - "https://routevpn.example/".length)
    private val label63 = "a".repeat(63)
    private val host253 = "$label63.$label63.$label63." + "b".repeat(61)
    private val host254 = host253 + "b"

    private val coreAccepts = listOf(
        "https://routevpn.example",
        "https://routevpn.example/",
        "https://routevpn.example/renew?plan=monthly&ref=app#top",
        "https://sub.routevpn.example:8443/a/b",
        "https://routevpn.example:1/",
        "https://routevpn.example:65535/",
        "https://routevpn.example:/",
        "https://[2001:db8::1]/faq",
        "https://[2001:db8::1]:8443/faq",
        "https://[::ffff:192.0.2.1]/",
        "https://192.0.2.1/",
        "https://123.routevpn.example/",
        "https://localhost/",
        "https://my_host.routevpn.example/",
        "https://xn--bcher-kva.example/",
        "https://routevpn.example/%E0%A6%B8%E0%A6%BE%E0%A6%B9",
        "https://$label63.example/",
        "https://$host253/",
        long,
    )

    private val coreRefuses = mapOf(
        "http" to "http://routevpn.example/",
        "upper-case scheme" to "HTTPS://routevpn.example/",
        "no scheme" to "routevpn.example/renew",
        "scheme-relative" to "//routevpn.example/",
        "other scheme" to "javascript:alert(1)",
        "opaque" to "https:routevpn.example",
        "no host" to "https:///renew",
        "port only" to "https://:443/",
        "user" to "https://admin@routevpn.example/",
        "user and password" to "https://admin:secret@routevpn.example/",
        "empty user" to "https://@routevpn.example/",
        "space" to "https://routevpn.example/a b",
        "tab" to "https://routevpn.example/\tx",
        "newline" to "https://routevpn.example/\nx",
        "non-ASCII host" to "https://bücher.example/",
        "non-ASCII path" to "https://routevpn.example/সাহায্য",
        "DEL" to "https://routevpn.example/\u007f",
        "bad port" to "https://routevpn.example:port/",
        "port 0" to "https://routevpn.example:0/",
        "port 65536" to "https://routevpn.example:65536/",
        "port 99999" to "https://routevpn.example:99999/",
        "huge port" to "https://routevpn.example:99999999999999999999/",
        "IPv6 port 0" to "https://[2001:db8::1]:0/",
        "second colon" to "https://routevpn.example:443:/",
        "backslash in path" to "https://routevpn.example/a\\b",
        "backslash in query" to "https://routevpn.example/?a=\\",
        "backslash in host" to "https://routevpn.example\\.evil.example/",
        "empty label" to "https://a..routevpn.example/",
        "leading dot" to "https://.routevpn.example/",
        "trailing dot" to "https://routevpn.example./",
        "label too long" to "https://${label63}a.example/",
        "host too long" to "https://$host254/",
        "punctuation host" to "https://a!b.example/",
        "quote in host" to "https://a\"b.example/",
        "encoded host" to "https://b%C3%BCcher.example/",
        "encoded % in host" to "https://a%25b.example/",
        "not IPv6" to "https://[v1.x]/",
        "bad IPv6" to "https://[zzz]/",
        "IPv4 in brackets" to "https://[192.0.2.1]/",
        "IPv6 zone" to "https://[fe80::1%25en0]/",
        "five numbers" to "https://192.0.2.1.5/",
        "bad IPv4" to "https://999.0.2.1/",
        "IPv4 leading zero" to "https://192.0.2.01/",
        "numeric last label" to "https://routevpn.123/",
        "hex last label" to "https://routevpn.0x1f/",
        "too long" to long + "a",
    )

    @Test
    fun theCoresAcceptedLinksAreAccepted() {
        assertEquals(AppInfoParser.MAX_URL_BYTES, long.length)
        assertEquals(253, host253.length)
        coreAccepts.forEach { assertTrue("refused: $it", LinkRule.accepts(it)) }
    }

    @Test
    fun theCoresRefusedLinksAreRefused() {
        coreRefuses.forEach { (name, link) -> assertTrue("$name accepted: $link", !LinkRule.accepts(link)) }
    }

    @Test
    fun percentEscapesAreCheckedInThePathAndFragmentOnly() {
        // url.Parse checks the escapes of the path and the fragment, not of the query.
        listOf("https://example.com/%zz", "https://example.com/a%", "https://example.com/a%4", "https://example.com/#%zz")
            .forEach { assertTrue("accepted: $it", !LinkRule.accepts(it)) }
        listOf("https://example.com/%2F%41", "https://example.com/?q=%zz", "https://example.com/?q=%", "https://example.com/#a%20b")
            .forEach { assertTrue("refused: $it", LinkRule.accepts(it)) }
    }

    @Test
    fun theFirstHashAndQuestionMarkSplitTheLink() {
        listOf(
            "https://example.com?q=1", "https://example.com#top", "https://example.com/?", "https://example.com/#",
            "https://example.com?q=a/b@c", "https://example.com#a/b@c?d", "https://example.com/u/@name", "https://example.com/a:b",
        ).forEach { assertTrue("refused: $it", LinkRule.accepts(it)) }
        listOf("https://?q=1", "https://#top", "https://a@example.com?q=1").forEach { assertTrue("accepted: $it", !LinkRule.accepts(it)) }
    }

    @Test
    fun ipv6FollowsNetipParseAddr() {
        listOf(
            "[::]", "[::1]", "[1::]", "[1:2:3:4:5:6:7:8]", "[1:2:3:4:5:6:7::]", "[::2:3:4:5:6:7:8]", "[FFFF::abcd]",
            "[0000:0:00:000::1]", "[1:2:3:4:5:6:1.2.3.4]", "[::1.2.3.4]", "[1::1.2.3.4]", "[::1]:", "[::1]:443",
        ).forEach { assertTrue("refused: $it", LinkRule.accepts("https://$it/")) }
        listOf(
            "[]", "[:]", "[:::]", "[1:2:3:4:5:6:7:8:9]", "[1:2:3:4:5:6:7]", "[1::2::3]", "[12345::]", "[1:2:3:4:5:6:7:8::]",
            "[::1:2:3:4:5:6:7:8]", "[1:2:3:4:5:1.2.3.4]", "[::1.2.3]", "[::01.2.3.4]", "[::1.2.3.256]", "[1:]", "[:1]",
            "[::1]x", "[::1]:x", "[::1]]", "[[::1]", "[::1", "[::g]", "[::1%en0]", "[::1]:65536",
        ).forEach { assertTrue("accepted: $it", !LinkRule.accepts("https://$it/")) }
    }

    @Test
    fun hostsFollowTheCoresLabelRule() {
        // A last label that only starts like a number is a name ("-4", "x1"); "0x" always counts as one.
        listOf("a", "A-B_c.example", "0x.example", "1.2.3.4", "255.255.255.255", "0.0.0.0", "x1", "a.b.c.d", "1.2.3.-4")
            .forEach { assertTrue("refused: $it", LinkRule.accepts("https://$it/")) }
        listOf("1", "0x", "0X1", "1.2.3", "1.2.3.4.", "256.1.1.1", "a.1", "a~b", "a+b", "a[b", "a]b")
            .forEach { assertTrue("accepted: $it", !LinkRule.accepts("https://$it/")) }
    }
}
