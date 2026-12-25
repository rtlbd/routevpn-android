/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import org.amnezia.awg.dns.proxy.DnsProtocol
import org.amnezia.awg.dns.proxy.EncryptedDns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DnsAddressTest {
    private fun ok(protocol: DnsProtocol, typed: String, stored: String) =
        assertEquals(typed, TypedAddress.Ok(stored), DnsAddress.read(protocol, typed))

    private fun invalid(protocol: DnsProtocol, vararg typed: String) {
        for (address in typed) assertEquals(address, TypedAddress.Invalid, DnsAddress.read(protocol, address))
    }

    @Test
    fun readsDotNamesAsServicesWriteThem() {
        ok(DnsProtocol.DOT, "dns.example.net", "dns.example.net")
        ok(DnsProtocol.DOT, " tls://DNS.Example.net/ ", "dns.example.net")
        ok(DnsProtocol.DOT, "ab-12.dns.example.net.", "ab-12.dns.example.net")
        ok(DnsProtocol.DOT, "9.9.9.9", "9.9.9.9")
        invalid(
            DnsProtocol.DOT, "", "example", "https://dns.example.net", "dns.example.net/x", "dns.example.net:853",
            "-a.example.net", "a..net", "a b.net", "1.2.3", "2620:fe::fe", "dns.example.net\nPostUp",
        )
        assertEquals(TypedAddress.LocalNetwork, DnsAddress.read(DnsProtocol.DOT, "192.168.1.1"))
    }

    @Test
    fun readsDohAddressesWithOrWithoutSchemeAndPath() {
        ok(DnsProtocol.DOH, "https://dns.example.net/dns-query", "https://dns.example.net/dns-query")
        ok(DnsProtocol.DOH, "https://dns.example.net/dns-query{?dns}", "https://dns.example.net/dns-query")
        ok(DnsProtocol.DOH, "dns.example.net", "https://dns.example.net/dns-query")
        ok(DnsProtocol.DOH, "DNS.example.net/ab12cd", "https://dns.example.net/ab12cd")
        ok(DnsProtocol.DOH, "https://9.9.9.9:8443/q?k=1", "https://9.9.9.9:8443/q?k=1")
        invalid(
            DnsProtocol.DOH, "", "http://dns.example.net/dns-query", "tls://dns.example.net", "https://user:pw@dns.example.net/",
            "https://dns.example.net/#a", "https://[2620:fe::fe]/dns-query", "https://localhost/dns-query", "https://1.2.3.400/",
        )
        invalid(DnsProtocol.DOH, "dns.example.net/" + "আ".repeat(100))
        assertEquals(TypedAddress.LocalNetwork, DnsAddress.read(DnsProtocol.DOH, "https://10.0.0.1/dns-query"))
    }

    @Test
    fun readsIpAddressesInAnyDigits() {
        ok(DnsProtocol.PLAIN, " 9.9.9.9 ", "9.9.9.9")
        ok(DnsProtocol.PLAIN, "৯.৯.৯.১০", "9.9.9.10")
        ok(DnsProtocol.DOT, "dns৯.example.net", "dns9.example.net")
        invalid(DnsProtocol.PLAIN, "", "9.9.9", "9.9.9.256", "dns.example.net")
    }

    @Test
    fun aStoredAddressBecomesAServer() {
        assertEquals(EncryptedDns(DnsProtocol.DOT, "dns.example.net", 853), DnsAddress.server(DnsProtocol.DOT, "dns.example.net"))
        assertEquals(
            EncryptedDns(DnsProtocol.DOH, "dns.example.net", 8443, "/ab12?k=1"),
            DnsAddress.server(DnsProtocol.DOH, "https://dns.example.net:8443/ab12?k=1"),
        )
        assertNull(DnsAddress.server(DnsProtocol.DOH, "http://dns.example.net/"))
        assertEquals("dns.example.net", DnsAddress.host(DnsProtocol.DOH, "https://dns.example.net/ab12"))
    }
}
