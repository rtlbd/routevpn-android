/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DnsCacheTest {
    private var now = 1_000_000L
    private val cache = DnsCache({ now }, maxEntries = 3)
    private val query = Dns.query("example.com")
    private val address = Dns.a("example.com", "192.0.2.1", ttl = 300)
    private val soa = Dns.soa("example.com", ttl = 900, minimum = 60)

    /** How many seconds [answer] is kept; 0 if it is not stored. */
    private fun lifetime(answer: ByteArray): Long {
        now = 1_000_000L
        cache.put("key", answer)
        if (cache.get("key") == null) return 0
        var seconds = 0L
        while (cache.get("key") != null) {
            seconds++
            now += 1000
        }
        return seconds
    }

    @Test
    fun keepsForTheShortestTtlAndCountsDown() {
        val answers = listOf(Dns.cname("example.com", "b.example.com", ttl = 120), Dns.a("b.example.com", "192.0.2.1", ttl = 300))
        cache.put("key", Dns.answer(query, answers))
        now += 50_999
        val stored = cache.get("key")!!
        assertEquals(listOf(70L, 250L), stored.records(stored.questionEnd())!!.map { stored.ttl(it.ttlAt) })
        now += 70_000
        assertNull(cache.get("key"))
    }

    @Test
    fun nothingIsKeptOverAnHourOrWithTtlZero() {
        assertEquals(3600, lifetime(Dns.answer(query, listOf(Dns.a("example.com", "192.0.2.1", ttl = 86_400)))))
        assertEquals(0, lifetime(Dns.answer(query, listOf(address, Dns.a("example.com", "192.0.2.2", ttl = 0)))))
        assertEquals("top bit set", 0, lifetime(Dns.answer(query, listOf(Dns.a("example.com", "192.0.2.1", ttl = 0x80000001)))))
    }

    @Test
    fun negativeAnswersFollowTheSoa() {
        assertEquals("NXDOMAIN", 60, lifetime(Dns.answer(query, authority = listOf(soa), rcode = RCODE_NXDOMAIN)))
        assertEquals("no such type", 60, lifetime(Dns.answer(query, authority = listOf(soa))))
        assertEquals("SOA's own TTL is shorter", 20, lifetime(Dns.answer(query, authority = listOf(Dns.soa("example.com", 20, 60)))))
        assertEquals("only a CNAME", 60, lifetime(Dns.answer(query, listOf(Dns.cname("example.com", "b")), listOf(soa))))
        assertEquals("no SOA", 0, lifetime(Dns.answer(query, rcode = RCODE_NXDOMAIN)))
        assertEquals("no SOA, CNAME", 0, lifetime(Dns.answer(query, listOf(Dns.cname("example.com", "b")))))
    }

    @Test
    fun failuresAndCutOrHugeAnswersAreNotKept() {
        assertEquals(0, lifetime(Dns.answer(query, listOf(address), rcode = RCODE_SERVFAIL)))
        assertEquals(0, lifetime(Dns.answer(query, listOf(address), flags = 0x8380)))
        assertEquals(0, lifetime(Dns.answer(query, List(200) { address })))
        assertEquals(0, lifetime(Dns.answer(query, listOf(address)).run { copyOf(size - 1) }))
    }

    @Test
    fun clockSetBackDropsTheAnswer() {
        cache.put("key", Dns.answer(query, listOf(address)))
        now -= 5_000
        assertNull(cache.get("key"))
    }

    @Test
    fun theLeastUsedAnswerGoesFirst() {
        for (key in listOf("a", "b", "c")) cache.put(key, Dns.answer(query, listOf(address)))
        cache.get("a")
        cache.put("d", Dns.answer(query, listOf(address)))
        assertNull(cache.get("b"))
        for (key in listOf("a", "c", "d")) assertNotNull(cache.get(key))
    }
}
