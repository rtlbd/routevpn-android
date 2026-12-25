/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

/**
 * The last answers of one DNS server, by [DnsQuery.key]. Thread-safe.
 *
 * @param clock wall-clock milliseconds: `System.nanoTime` stands still while the phone sleeps, which
 *   would keep answers far too long. A clock set back only makes entries look new or be dropped.
 */
internal class DnsCache(private val clock: () -> Long, private val maxEntries: Int = 500) {
    private class Entry(val answer: ByteArray, val storedAt: Long, val seconds: Long, val ttlsAt: List<Int>)

    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > maxEntries
    }

    /** The stored answer with its TTLs reduced by its age. */
    fun get(key: String): ByteArray? {
        val entry = synchronized(entries) { entries[key] } ?: return null
        val age = (clock() - entry.storedAt) / 1000
        if (age < 0 || age >= entry.seconds) {
            synchronized(entries) { if (entries[key] === entry) entries.remove(key) }
            return null
        }
        val answer = entry.answer.copyOf()
        for (at in entry.ttlsAt) {
            val left = (answer.ttl(at) - age).coerceAtLeast(0).toInt()
            answer.setU16(at, left ushr 16)
            answer.setU16(at + 2, left)
        }
        return answer
    }

    /** Stores [answer] if it may be kept. */
    fun put(key: String, answer: ByteArray) {
        val questionEnd = answer.questionEnd()
        if (answer.size > MAX_ANSWER || questionEnd < 0) return
        val records = answer.records(questionEnd)?.filter { it.type != TYPE_OPT } ?: return
        val seconds = lifetime(answer, questionEnd, records)
        if (seconds <= 0) return
        val entry = Entry(answer, clock(), seconds, records.map { it.ttlAt })
        synchronized(entries) { entries[key] = entry }
    }

    /** Seconds to keep [answer]; 0 for failures, cut answers and "does not exist" without an SOA (RFC 2308). */
    private fun lifetime(answer: ByteArray, questionEnd: Int, records: List<DnsRecord>): Long {
        if (answer.isTruncated || (answer.rcode != RCODE_OK && answer.rcode != RCODE_NXDOMAIN)) return 0
        val asked = answer.u16(questionEnd - 4)
        val found = answer.rcode == RCODE_OK &&
            records.any { it.section == 1 && (it.type == asked || asked == TYPE_ANY) }
        val soa = records.firstOrNull { it.section == 2 && it.type == TYPE_SOA && it.dataLength >= SOA_MIN_LENGTH }
        if (!found && soa == null) return 0
        var seconds = MAX_SECONDS
        for (record in records) if (record.section != 3) seconds = minOf(seconds, answer.ttl(record.ttlAt))
        // The SOA's last field, MINIMUM, is how long "does not exist" holds.
        if (!found && soa != null) seconds = minOf(seconds, answer.ttl(soa.dataAt + soa.dataLength - 4))
        return seconds
    }

    private companion object {
        const val MAX_ANSWER = 4096
        const val MAX_SECONDS = 3600L

        /** Two names of at least a byte, then five 32-bit numbers. */
        const val SOA_MIN_LENGTH = 22
    }
}
