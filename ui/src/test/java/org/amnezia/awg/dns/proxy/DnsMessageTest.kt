/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class DnsMessageTest {
    private fun parse(message: ByteArray) = DnsQuery.parse(message)!!

    @Test
    fun malformedQueriesAreRefused() {
        val query = Dns.query("example.com", opt = Dns.opt(1232))
        assertNotNull(DnsQuery.parse(query))
        for (length in 0 until query.size) assertNull("cut at $length", DnsQuery.parse(query.copyOf(length)))
        assertNull("a response", DnsQuery.parse(Dns.query("example.com", flags = 0x8100)))
        assertNull("another opcode", DnsQuery.parse(Dns.query("example.com", flags = 0x2800)))
        assertNull("no question", DnsQuery.parse(Dns.query("example.com").apply { setU16(4, 0) }))
        assertNull("two questions", DnsQuery.parse(Dns.query("example.com").apply { setU16(4, 2) }))
        assertNull("pointer in the question", DnsQuery.parse(Dns.query("example.com").apply { setU16(12, 0xc00c) }))
        assertNull("name over 255 bytes", DnsQuery.parse(Dns.query(List(5) { "a".repeat(60) }.joinToString("."))))
        assertNotNull("the root", DnsQuery.parse(Dns.query("", type = 2)))
    }

    @Test
    fun anyBytesAreSafe() {
        val random = Random(1)
        val good = Dns.answer(Dns.query("a.example.com"), listOf(Dns.cname("a.example.com", "b"), Dns.a("b", "192.0.2.1")))
        val cache = DnsCache({ 0 })
        repeat(20_000) {
            val bytes = good.copyOf(random.nextInt(good.size + 1))
            if (bytes.isNotEmpty()) repeat(random.nextInt(6)) { bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() }
            DnsQuery.parse(bytes)
            for (at in bytes.indices) bytes.readName(at)
            cache.put("key", bytes)
        }
    }

    @Test
    fun compressionPointersCannotLoop() {
        val message = ByteArray(12) + byteArrayOf(0xc0.toByte(), 12) + byteArrayOf(0xc0.toByte(), 16, 0xc0.toByte(), 14)
        assertNull("to itself", message.readName(12))
        assertNull("to each other", message.readName(16))
        assertNull("forward", message.readName(14))
        // A label, then a pointer back to that label.
        assertNull((ByteArray(12) + byteArrayOf(1, 'a'.code.toByte(), 0xc0.toByte(), 12)).readName(12))
        val good = ByteArray(12) + Dns.name("Example.COM") + byteArrayOf(3) + "www".toByteArray() + byteArrayOf(0xc0.toByte(), 12)
        assertEquals("www.example.com", good.readName(25))
    }

    @Test
    fun keyIgnoresCaseAndIdButNotFlags() {
        val key = parse(Dns.query("example.com")).key
        assertEquals(key, parse(Dns.query("eXample.COM", id = 7)).key)
        val others = listOf(
            Dns.query("example.org"),
            Dns.query("example.com", type = 28),
            Dns.query("example.com", flags = 0),
            Dns.query("example.com", flags = 0x0110),
            Dns.query("example.com", opt = Dns.opt(1232)),
            Dns.query("example.com", opt = Dns.opt(1232, dnssecOk = true)),
        ).map { parse(it).key }
        assertEquals(others.size + 1, (others + key).toSet().size)
        // Type 65 (HTTPS) is the letter 'A', which only a name may have in lower case.
        assertNotEquals(parse(Dns.query("a", type = 65)).key, parse(Dns.query("a", type = 97)).key)
    }

    @Test
    fun replyHasTheIdAndTheSpellingOfTheQuery() {
        val answer = Dns.answer(Dns.query("example.com", id = 0), listOf(Dns.a("example.com", "192.0.2.1")))
        val asked = Dns.query("eXamPle.com", id = 0xbeef)
        assertTrue(parse(asked).isAnsweredBy(answer))
        val reply = parse(asked).reply(answer)
        assertArrayEquals(asked.copyOf(2), reply.copyOf(2))
        assertArrayEquals(asked.copyOfRange(12, 29), reply.copyOfRange(12, 29))
        assertEquals("192.0.2.1", Dns.address(reply))
        assertFalse(parse(Dns.query("example.org")).isAnsweredBy(answer))
        assertFalse("a query is no answer", parse(asked).isAnsweredBy(asked))
    }

    @Test
    fun largeAnswersAreCutOnlyForAppsThatGaveASize() {
        fun answer(count: Int) = Dns.answer(Dns.query("example.com"), List(count) { Dns.a("example.com", "192.0.2.$it") })
        val plain = parse(Dns.query("example.com"))
        val sized = parse(Dns.query("example.com", opt = Dns.opt(1232, dnssecOk = true)))
        val tiny = parse(Dns.query("example.com", opt = Dns.opt(100)))

        val large = answer(100)
        assertTrue(large.size in 1233..4096)
        assertEquals(large.size, plain.reply(large).size)
        assertEquals(answer(15).size, tiny.reply(answer(15)).size)
        assertTrue(tiny.reply(answer(20)).isTruncated)

        val cut = sized.reply(large)
        assertTrue(cut.isTruncated && cut.isResponse)
        assertEquals(29 + 11, cut.size)
        val opt = cut.records(cut.questionEnd())!!.single()
        assertEquals(TYPE_OPT, opt.type)
        assertEquals(0x80, cut.u8(opt.ttlAt + 2))

        val huge = plain.reply(answer(200))
        assertTrue(huge.isTruncated)
        assertEquals(29, huge.size)
        assertEquals(emptyList<DnsRecord>(), huge.records(29))
    }

    @Test
    fun servfailRepeatsTheQuestion() {
        val query = Dns.query("eXample.com", id = 0xbeef, opt = Dns.opt(1232))
        val failure = parse(query).servfail()
        assertEquals(RCODE_SERVFAIL, failure.rcode)
        assertEquals(0xbeef, failure.u16(0))
        assertTrue(parse(query).isAnsweredBy(failure))
        assertNotNull(failure.records(failure.questionEnd()))
        assertEquals(29, parse(Dns.query("example.com")).servfail().size)
    }

    @Test
    fun addressQueryNeedsAPossibleName() {
        assertArrayEquals(Dns.query("dns.example.com", id = 9), addressQuery(9, "dns.example.com"))
        for (bad in listOf("", "a..b", "a b", "x".repeat(64), List(5) { "a".repeat(60) }.joinToString("."))) {
            assertNull(bad, addressQuery(9, bad))
        }
    }
}
