/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

import java.io.ByteArrayOutputStream
import java.net.InetAddress

/*
 * The little of the DNS message format (RFC 1035, EDNS: RFC 6891) that forwarding needs. Messages
 * come from other apps and from the network: every read is bounded, nothing here throws for a bad one.
 */

internal const val DNS_HEADER = 12
internal const val TYPE_A = 1
internal const val TYPE_CNAME = 5
internal const val TYPE_SOA = 6
internal const val TYPE_OPT = 41
internal const val TYPE_ANY = 255
internal const val RCODE_OK = 0
internal const val RCODE_SERVFAIL = 2
internal const val RCODE_NXDOMAIN = 3

private const val MAX_NAME = 255
private const val MAX_LABEL = 63
private const val EDNS_SIZE = 1232

/** The largest answer sent to an app in one packet. */
private const val MAX_UDP_ANSWER = 4096
private const val MIN_UDP_ANSWER = 512

/** One resource record; [section] is 1 (answer), 2 (authority) or 3 (additional). */
internal class DnsRecord(val section: Int, val ownerAt: Int, val type: Int, val ttlAt: Int, val dataAt: Int, val dataLength: Int)

internal fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xff
internal fun ByteArray.u16(at: Int): Int = (u8(at) shl 8) or u8(at + 1)
internal fun ByteArray.u32(at: Int): Long = (u16(at).toLong() shl 16) or u16(at + 2).toLong()

internal fun ByteArray.setU16(at: Int, value: Int) {
    this[at] = (value shr 8).toByte()
    this[at + 1] = value.toByte()
}

internal val ByteArray.isResponse: Boolean get() = u8(2) and 0x80 != 0
internal val ByteArray.isTruncated: Boolean get() = u8(2) and 0x02 != 0
internal val ByteArray.rcode: Int get() = u8(3) and 0x0f

/** A TTL in seconds; one with the top bit set counts as 0 (RFC 2181). */
internal fun ByteArray.ttl(at: Int): Long = u32(at).takeIf { it <= Int.MAX_VALUE } ?: 0

/** Where the name at [start] ends, or -1. A compression pointer ends a name and is not followed. */
private fun ByteArray.skipName(start: Int, pointers: Boolean = true): Int {
    var at = start
    while (at < size) {
        val length = u8(at)
        when {
            length == 0 -> return at + 1
            length <= MAX_LABEL -> at += length + 1
            pointers && length >= 0xc0 -> return if (at + 2 <= size) at + 2 else -1
            else -> return -1
        }
    }
    return -1
}

/** Where the only question of this message ends, or -1. */
internal fun ByteArray.questionEnd(): Int {
    if (size < DNS_HEADER || u16(4) != 1) return -1
    val nameEnd = skipName(DNS_HEADER, pointers = false)
    return if (nameEnd < 0 || nameEnd - DNS_HEADER > MAX_NAME || nameEnd + 4 > size) -1 else nameEnd + 4
}

/** The question in [DNS_HEADER] until [end] with its name (not its type and class) in lower case. */
internal fun ByteArray.questionKey(end: Int): String = buildString(end - DNS_HEADER + 1) {
    for (i in DNS_HEADER until end) {
        val char = u8(i).toChar()
        append(if (i < end - 4 && char in 'A'..'Z') char + ('a' - 'A') else char)
    }
}

/** The records after the question that ends at [start]; null if the message is cut or malformed. */
internal fun ByteArray.records(start: Int): List<DnsRecord>? {
    val records = ArrayList<DnsRecord>()
    var at = start
    for (section in 1..3) {
        repeat(u16(4 + 2 * section)) {
            val fixed = skipName(at)
            if (fixed < 0 || fixed + 10 > size) return null
            val data = fixed + 10
            val length = u16(fixed + 8)
            if (data + length > size) return null
            records += DnsRecord(section, at, u16(fixed), fixed + 4, data, length)
            at = data + length
        }
    }
    return records
}

/** The name at [start], lower case without the last dot; null if malformed. */
internal fun ByteArray.readName(start: Int): String? {
    val name = StringBuilder()
    var at = start
    var lowest = start
    while (at < size) {
        val length = u8(at)
        when {
            length == 0 -> return name.toString()
            length <= MAX_LABEL -> {
                if (at + 1 + length > size || name.length + length + 1 > MAX_NAME) return null
                if (name.isNotEmpty()) name.append('.')
                name.append(String(this, at + 1, length, Charsets.ISO_8859_1).lowercase())
                at += length + 1
            }
            length >= 0xc0 && at + 2 <= size -> {
                // Only ever backwards, so pointers cannot loop.
                at = u16(at) and 0x3fff
                if (at >= lowest) return null
                lowest = at
            }
            else -> return null
        }
    }
    return null
}

/** A recursive query for the IPv4 addresses of [host]; null if that is not a possible name. */
internal fun addressQuery(id: Int, host: String): ByteArray? {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf((id shr 8).toByte(), id.toByte(), 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
    for (label in host.removeSuffix(".").split('.')) {
        if (label.isEmpty() || label.length > MAX_LABEL || label.any { it.code !in 0x21..0x7e }) return null
        out.write(label.length)
        out.write(label.toByteArray(Charsets.US_ASCII))
    }
    out.write(byteArrayOf(0, 0, TYPE_A.toByte(), 0, 1))
    return out.toByteArray().takeIf { it.questionEnd() > 0 }
}

/** The addresses of a name and how long they may be used, 5 minutes to an hour. */
internal class FoundAddresses(val addresses: List<InetAddress>, val seconds: Long)

/** The A records of the name this answer is about, or of the name its CNAMEs lead to, as addresses of [host]. */
internal fun ByteArray.addressesOf(host: String): FoundAddresses? {
    if (questionEnd() < 0 || rcode != RCODE_OK) return null
    val records = records(questionEnd())?.filter { it.section == 1 } ?: return null
    var name = readName(DNS_HEADER) ?: return null
    var seconds = MAX_ADDRESS_SECONDS
    repeat(MAX_CNAMES) {
        val own = records.filter { readName(it.ownerAt) == name }
        val addresses = own.filter { it.type == TYPE_A && it.dataLength == 4 }
        val cname = own.firstOrNull { it.type == TYPE_CNAME }
        for (record in addresses + listOfNotNull(cname)) seconds = minOf(seconds, ttl(record.ttlAt))
        if (addresses.isNotEmpty()) {
            return FoundAddresses(
                addresses.map { InetAddress.getByAddress(host, copyOfRange(it.dataAt, it.dataAt + 4)) },
                seconds.coerceAtLeast(MIN_ADDRESS_SECONDS),
            )
        }
        name = cname?.let { readName(it.dataAt) } ?: return null
    }
    return null
}

private const val MAX_CNAMES = 8
private const val MIN_ADDRESS_SECONDS = 300L
private const val MAX_ADDRESS_SECONDS = 3600L

/** A query an app sent, and the answers made for it. */
internal class DnsQuery private constructor(val message: ByteArray, val questionEnd: Int, private val opt: DnsRecord?) {
    private val question = message.questionKey(questionEnd)
    private val dnssecOk = opt != null && message.u8(opt.ttlAt + 2) and 0x80 != 0

    /** Equal for queries with the same answer: the question and what else changes it (RD, AD, CD, EDNS, DO). */
    val key: String = question + (
        (message.u8(2) and 0x01) or (message.u8(3) and 0x30) or
            (if (opt != null) 0x02 else 0) or (if (dnssecOk) 0x04 else 0)
        ).toChar()

    /** Whether [response] is an answer to this question. */
    fun isAnsweredBy(response: ByteArray): Boolean = response.questionEnd() == questionEnd &&
        response.isResponse && response.questionKey(questionEnd) == question

    /**
     * [response] (see [isAnsweredBy]) for the asking app: with its id and its spelling of the name.
     *
     * An answer over the size the app gave with EDNS is cut (TC bit). Without EDNS the limit would
     * be 512 bytes, but the app could only ask again over TCP, which nobody serves at our address;
     * Android's resolver reads larger packets, so it gets the answer whole.
     */
    fun reply(response: ByteArray): ByteArray {
        val limit = opt?.let { message.u16(it.ttlAt - 2).coerceIn(MIN_UDP_ANSWER, MAX_UDP_ANSWER) } ?: MAX_UDP_ANSWER
        if (response.size > limit) return emptyReply(response.rcode, truncated = true)
        val reply = response.copyOf()
        message.copyInto(reply, 0, 0, 2)
        message.copyInto(reply, DNS_HEADER, DNS_HEADER, questionEnd)
        return reply
    }

    fun servfail(): ByteArray = emptyReply(RCODE_SERVFAIL, truncated = false)

    private fun emptyReply(rcode: Int, truncated: Boolean): ByteArray {
        val reply = message.copyOf(questionEnd + if (opt != null) 11 else 0)
        reply[2] = (0x80 or (message.u8(2) and 0x01) or (if (truncated) 0x02 else 0)).toByte()
        reply[3] = (0x80 or (message.u8(3) and 0x10) or rcode).toByte()
        reply.fill(0, 6, DNS_HEADER)
        if (opt != null) {
            reply.fill(0, questionEnd)
            reply.setU16(10, 1)
            reply.setU16(questionEnd + 1, TYPE_OPT)
            reply.setU16(questionEnd + 3, EDNS_SIZE)
            if (dnssecOk) reply[questionEnd + 7] = 0x80.toByte()
        }
        return reply
    }

    companion object {
        /** Null for anything but a well-formed standard query with one question. */
        fun parse(message: ByteArray): DnsQuery? {
            val end = message.questionEnd()
            if (end < 0 || message.u8(2) and 0xf8 != 0) return null
            val records = message.records(end) ?: return null
            return DnsQuery(message, end, records.firstOrNull { it.section == 3 && it.type == TYPE_OPT })
        }
    }
}
