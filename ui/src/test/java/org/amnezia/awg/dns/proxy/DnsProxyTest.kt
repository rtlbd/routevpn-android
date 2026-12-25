/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.amnezia.awg.dns.proxy.UdpServer.Companion.message
import org.amnezia.awg.dns.proxy.UdpServer.Companion.reply
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

/** [DnsProxy] with real TLS servers on localhost and a channel in memory. */
class DnsProxyTest {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val channel = FakeChannel()
    private val logs = CopyOnWriteArrayList<String>()
    private val open = mutableListOf<AutoCloseable>()
    private val trusting = TestTls.client()
    private var now = 1_000_000L

    /** The first connection of a server that goes silent. */
    @Volatile
    private var first: Any? = null

    /** The only plain DNS server the proxy knows: whatever it asks in the clear arrives here. */
    private val plain = UdpServer { packet ->
        reply(packet, Dns.answer(packet.message, listOf(Dns.a("dns.test", "127.0.0.1"))))
    }.also(open::add)

    @After
    fun close() {
        channel.close()
        scope.cancel()
        open.forEach { it.close() }
        for (line in logs) for (secret in listOf("example", "dns.test", "127.0.0.1", "query", "user-id")) {
            assertTrue(line, secret !in line)
        }
    }

    private fun proxy(client: OkHttpClient = trusting, openChannel: suspend () -> DnsPacketChannel = { channel }) = DnsProxy(
        scope, openChannel, { listOf("127.0.0.1") }, { text, error -> logs += text + (error ?: "") },
        DnsProxyTuning(
            budgetMillis = 3_000, staleMillis = 400, connectMillis = 1_000, bootstrapMillis = 500,
            bootstrapPort = plain.port, clock = { now }, client = { client },
        ),
    )

    private fun dot(server: DotServer, host: String = "dns.test") = EncryptedDns(DnsProtocol.DOT, host, server.port)
    private fun doh(server: MockWebServer) = EncryptedDns(DnsProtocol.DOH, "dns.test", server.port, "/user-id/query?x=1")

    private fun dotServer(address: String = "192.0.2.1", port: Int = 0) = DotServer(port = port) { query, connection ->
        connection.reply(answer(query, address))
    }.also(open::add)

    private fun answer(query: ByteArray, address: String) =
        Dns.answer(query, listOf(Dns.a(query.readName(DNS_HEADER)!!, address)))

    private fun dohServer(
        certificate: SSLContext = TestTls.goodServer,
        respond: (ByteArray) -> MockResponse = { dnsResponse(answer(it, "192.0.2.1")) },
    ): MockWebServer {
        val server = MockWebServer()
        server.useHttps(certificate.socketFactory, false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = respond(request.body.peek().readByteArray())
        }
        server.start(DotServer.LOCALHOST, 0)
        open += AutoCloseable { server.shutdown() }
        return server
    }

    private fun dnsResponse(message: ByteArray) =
        MockResponse().setHeader("Content-Type", "application/dns-message").setBody(Buffer().write(message))

    private fun resolve(name: String): ByteArray {
        channel.ask(Dns.query(name))
        return channel.answer()
    }

    private fun assertAddress(expected: String, answer: ByteArray) {
        assertEquals(RCODE_OK, answer.rcode)
        assertEquals(expected, Dns.address(answer))
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition not met" }
            Thread.sleep(5)
        }
    }

    // DNS over TLS

    @Test
    fun dotAnswersWithTheHeaderIdAndSpellingOfTheQuery() {
        val server = dotServer()
        proxy().use(dot(server))
        val query = Dns.query("eXample.com", id = 0xbeef)
        channel.ask(query)
        val packet = channel.answers.poll(10, TimeUnit.SECONDS)!!
        assertArrayEquals(FakeChannel.HEADER, packet.copyOf(6))
        assertArrayEquals(query.copyOf(2), packet.copyOfRange(6, 8))
        assertArrayEquals(query.copyOfRange(12, 29), packet.copyOfRange(18, 35))
        assertAddress("192.0.2.1", packet.copyOfRange(6, packet.size))
        assertEquals("server name in the handshake", listOf("dns.test"), server.serverNames)
        assertEquals("only the server's own name is asked in the clear", listOf("dns.test"), plainNames())
    }

    private fun plainNames() = plain.queries.map { it.readName(DNS_HEADER) }

    @Test
    fun dotSendsQueriesTogetherAndTakesAnswersInAnyOrder() {
        val held = mutableListOf<ByteArray>()
        val server = DotServer { query, connection ->
            held += query
            // Answers only once all have come, last one first.
            if (held.size == 20) held.reversed().forEach { connection.reply(answer(it, "192.0.2.${lastLabel(it)}")) }
        }.also(open::add)
        proxy().use(dot(server))
        repeat(20) { channel.ask(Dns.query("example.$it", id = 5), byteArrayOf(10, 0, 0, 2, 0, it.toByte())) }
        repeat(20) {
            val packet = channel.answers.poll(10, TimeUnit.SECONDS)!!
            assertEquals("192.0.2.${packet[5]}", Dns.address(packet.copyOfRange(6, packet.size)))
        }
        assertEquals(1, server.connections.size)
        assertEquals("ids are unique on the connection", 20, held.map { it.u16(0) }.toSet().size)
    }

    private fun lastLabel(query: ByteArray) = query.readName(DNS_HEADER)!!.substringAfterLast('.')

    @Test
    fun dotConnectsAgainAfterTheServerClosedAnIdleConnection() {
        val server = dotServer()
        proxy().use(dot(server))
        assertAddress("192.0.2.1", resolve("one.example"))
        server.closeConnections()
        assertAddress("192.0.2.1", resolve("two.example"))
        assertEquals(2, server.connections.size)
    }

    @Test
    fun dotAsksAgainWhenTheConnectionBreaksUnderAQuery() {
        val asked = AtomicInteger()
        val server = DotServer { query, connection ->
            if (asked.incrementAndGet() == 1) connection.socket.close() else connection.reply(answer(query, "192.0.2.1"))
        }.also(open::add)
        proxy().use(dot(server))
        assertAddress("192.0.2.1", resolve("example.com"))
    }

    @Test
    fun dotLeavesASilentOldConnectionSoon() {
        val server = DotServer { query, connection ->
            if (query.readName(DNS_HEADER) == "first.example" || connection.socket != first) {
                if (first == null) first = connection.socket
                connection.reply(answer(query, "192.0.2.1"))
            }
        }.also(open::add)
        proxy().use(dot(server))
        assertAddress("192.0.2.1", resolve("first.example"))
        val started = System.nanoTime()
        assertAddress("192.0.2.1", resolve("second.example"))
        assertTrue(System.nanoTime() - started < 2_000_000_000)
        assertEquals(2, server.connections.size)
    }

    @Test
    fun oneSlowNameDoesNotCloseTheConnection() {
        val slow = CopyOnWriteArrayList<() -> Unit>()
        val server = DotServer { query, connection ->
            val reply = { connection.reply(answer(query, "192.0.2.1")) }
            if (query.readName(DNS_HEADER) == "slow.example") slow += reply else reply()
        }.also(open::add)
        proxy().use(dot(server))
        resolve("first.example")
        channel.ask(Dns.query("slow.example", id = 1))
        waitFor { slow.isNotEmpty() }
        resolve("other.example")
        assertNull("still waits after the limit for silence", channel.answers.poll(600, TimeUnit.MILLISECONDS))
        slow.forEach { it() }
        assertAddress("192.0.2.1", channel.answer())
        assertEquals(1, server.connections.size)
    }

    @Test
    fun certificateOfAnotherNameIsRefused() {
        val server = DotServer(TestTls.otherServer) { query, connection -> connection.reply(answer(query, "192.0.2.66")) }
            .also(open::add)
        proxy().use(dot(server))
        assertEquals(RCODE_SERVFAIL, resolve("example.com").rcode)
        assertTrue(server.accepted.get() > 0)
        assertEquals("no query was sent", 0, server.queries.size)
        assertEquals("nor in the clear", listOf("dns.test"), plainNames())
    }

    @Test
    fun untrustedCertificateIsRefused() {
        val server = dotServer()
        proxy(client = OkHttpClient()).use(dot(server))
        assertEquals(RCODE_SERVFAIL, resolve("example.com").rcode)
        assertTrue(server.accepted.get() > 0)
        assertEquals(0, server.queries.size)
        assertEquals(listOf("dns.test"), plainNames())
    }

    @Test
    fun certificateOfAnAddressWorks() {
        proxy().use(dot(dotServer(), host = "127.0.0.1"))
        assertAddress("192.0.2.1", resolve("example.com"))
        assertEquals(0, plain.queries.size)
    }

    @Test
    fun theNextAddressIsTriedWhenOneDoesNotConnect() {
        val server = dotServer()
        // Nothing listens at the first address.
        proxy().use(EncryptedDns(DnsProtocol.DOT, "dns.test", server.port, ips = listOf("127.0.0.2", "127.0.0.1")))
        assertAddress("192.0.2.1", resolve("example.com"))
    }

    // DNS over HTTPS

    @Test
    fun dohPostsTheMessageAndNothingAboutTheApp() {
        val server = dohServer()
        proxy().use(doh(server))
        channel.ask(Dns.query("eXample.com", id = 0xbeef))
        val answer = channel.answer()
        assertEquals(0xbeef, answer.u16(0))
        assertAddress("192.0.2.1", answer)
        val request = server.takeRequest()
        assertEquals("POST /user-id/query?x=1", "${request.method} ${request.path}")
        assertEquals("application/dns-message", request.getHeader("Content-Type"))
        assertEquals("dns", request.getHeader("User-Agent"))
        assertArrayEquals(Dns.query("eXample.com", id = 0), request.body.readByteArray())
        assertEquals(listOf("dns.test"), plainNames())
    }

    @Test
    fun dohOpensOneConnectionForManyQueries() {
        val server = dohServer()
        proxy().use(doh(server))
        repeat(30) { channel.ask(Dns.query("example.$it")) }
        repeat(30) { assertAddress("192.0.2.1", channel.answer()) }
        // Together on one connection, so this is also HTTP/2.
        val connections = List(30) { server.takeRequest().sequenceNumber }.count { it == 0 }
        assertEquals(1, connections)
    }

    @Test
    fun dohTakesNothingButADnsAnswer() {
        val responses = mapOf(
            "error" to { _: ByteArray -> MockResponse().setResponseCode(500) },
            "redirect" to { _ -> MockResponse().setResponseCode(307).setHeader("Location", "/elsewhere") },
            "html" to { query -> dnsResponse(answer(query, "192.0.2.66")).setHeader("Content-Type", "text/html") },
            "huge" to { _ -> dnsResponse(ByteArray(70_000)) },
            "junk" to { _ -> dnsResponse(ByteArray(3)) },
            "wrong" to { _ -> dnsResponse(answer(Dns.query("other.example"), "192.0.2.66")) },
        )
        val server = dohServer { query -> responses.getValue(query.readName(DNS_HEADER)!!)(query) }
        proxy().use(doh(server))
        for (name in responses.keys) assertEquals(name, RCODE_SERVFAIL, resolve(name).rcode)
        assertEquals("each was asked once", responses.size, server.requestCount)
    }

    @Test
    fun dohRefusesTheCertificateOfAnotherName() = assertDohRefuses(TestTls.otherServer, trusting)

    @Test
    fun dohRefusesAnUntrustedCertificate() = assertDohRefuses(TestTls.goodServer, OkHttpClient())

    private fun assertDohRefuses(certificate: SSLContext, client: OkHttpClient) {
        val server = dohServer(certificate)
        proxy(client).use(doh(server))
        assertEquals(RCODE_SERVFAIL, resolve("example.com").rcode)
        assertEquals(0, server.requestCount)
        assertEquals("nothing in the clear", listOf("dns.test"), plainNames())
    }

    @Test
    fun dohUsesANewConnectionAfterDropConnections() {
        val server = dohServer()
        val proxy = proxy().apply { use(doh(server)) }
        assertAddress("192.0.2.1", resolve("one.example"))
        proxy.dropConnections()
        // The drop is in the background; the lookup it causes shows that it has happened.
        waitFor {
            resolve("${System.nanoTime()}.example")
            plain.queries.size == 2
        }
        val connections = List(server.requestCount) { server.takeRequest().sequenceNumber }.count { it == 0 }
        assertEquals(2, connections)
    }

    @Test
    fun dohLeavesASilentOldConnectionSoon() {
        val stuck = CountDownLatch(1)
        open += AutoCloseable { stuck.countDown() }
        val asked = AtomicInteger()
        val server = dohServer { query ->
            // The second request is never answered; its repetition comes on another connection.
            if (asked.incrementAndGet() == 2) stuck.await()
            dnsResponse(answer(query, "192.0.2.1"))
        }
        proxy().use(doh(server))
        resolve("first.example")
        val started = System.nanoTime()
        assertAddress("192.0.2.1", resolve("second.example"))
        assertTrue(System.nanoTime() - started < 2_000_000_000)
        assertEquals(listOf(0, 1, 0), List(3) { server.takeRequest().sequenceNumber })
    }

    @Test
    fun dohOnASlowLinkConnectsForTheNextQuery() {
        val server = dohServer()
        // The server's first bytes on every connection take longer than one query may.
        val slow = ServerSocket(0, 50, DotServer.LOCALHOST).also(open::add)
        thread(isDaemon = true) {
            try {
                while (true) {
                    val client = slow.accept()
                    val real = Socket(DotServer.LOCALHOST, server.port)
                    thread(isDaemon = true) { relay(client, real) }
                    thread(isDaemon = true) { Thread.sleep(2_900); relay(real, client) }
                }
            } catch (_: IOException) {
                // Closed.
            }
        }
        proxy().use(EncryptedDns(DnsProtocol.DOH, "dns.test", slow.localPort, "/user-id/query"))
        assertEquals(RCODE_SERVFAIL, resolve("first.example").rcode)
        assertAddress("192.0.2.1", resolve("second.example"))
    }

    private fun relay(from: Socket, to: Socket) {
        try {
            from.getInputStream().copyTo(to.getOutputStream(), 1024)
        } catch (_: IOException) {
            // Closed by either side.
        } finally {
            to.close()
        }
    }

    // The proxy itself

    @Test
    fun badPacketsAndFailuresDoNotStopTheProxy() {
        proxy().use(dot(dotServer()))
        channel.packet(ByteArray(3))
        channel.packet(ByteArray(6))
        channel.packet(ByteArray(40))
        channel.ask(Dns.query("example.com").copyOf(20))
        channel.ask(Dns.query("example.com", flags = 0x8000))
        assertAddress("192.0.2.1", resolve("example.com"))
        assertTrue(channel.answers.isEmpty())
    }

    @Test
    fun failsFastWhenTheServerIsGoneAndLogsOnlyTheChange() {
        val server = dotServer()
        val port = server.port
        proxy().use(dot(server))
        server.close()
        val started = System.nanoTime()
        repeat(6) { assertEquals(RCODE_SERVFAIL, resolve("$it.example").rcode) }
        assertTrue(System.nanoTime() - started < 3_000_000_000)
        dotServer(port = port)
        repeat(3) { assertAddress("192.0.2.1", resolve("again$it.example")) }
        assertEquals(listOf("Encrypted DNS fails: ConnectException", "Encrypted DNS works again"), logs)
        assertTrue(plainNames().all { it == "dns.test" })
    }

    @Test
    fun aServerThatNeverAnswersCostsTheBudget() {
        proxy().use(dot(DotServer { _, _ -> }.also(open::add)))
        val started = System.nanoTime()
        assertEquals(RCODE_SERVFAIL, resolve("example.com").rcode)
        assertTrue((System.nanoTime() - started) / 1_000_000 in 2_900..4_500)
    }

    @Test
    fun equalQueriesAreSentOnceAndThenComeFromTheCache() {
        val held = CopyOnWriteArrayList<() -> Unit>()
        val server = DotServer { query, connection -> held += { connection.reply(answer(query, "192.0.2.1")) } }.also(open::add)
        proxy().use(dot(server))
        repeat(5) { channel.ask(Dns.query(if (it % 2 == 0) "example.com" else "EXAMPLE.com", id = it)) }
        // Another question after them: once it is with the server, the proxy has read them all.
        channel.ask(Dns.query("last.example", id = 99))
        waitFor { held.size == 2 }
        held.forEach { it() }
        val answers = List(6) { channel.answer() }
        assertEquals(setOf(0, 1, 2, 3, 4, 99), answers.map { it.u16(0) }.toSet())
        for (answer in answers.filter { it.u16(0) < 5 }) {
            val expected = if (answer.u16(0) % 2 == 0) "example.com" else "EXAMPLE.com"
            assertArrayEquals(Dns.name(expected), answer.copyOfRange(12, 25))
        }
        now += 100_000
        val cached = resolve("example.com")
        assertEquals(200, cached.ttl(cached.records(29)!!.single().ttlAt))
        assertEquals(2, server.queries.size)
    }

    @Test
    fun queriesOverTheLimitAreDropped() {
        val held = CopyOnWriteArrayList<() -> Unit>()
        val server = DotServer { query, connection -> held += { connection.reply(answer(query, "192.0.2.1")) } }.also(open::add)
        proxy().use(dot(server))
        repeat(140) { channel.ask(Dns.query("example.$it")) }
        waitFor { held.size == 128 }
        held.forEach { it() }
        repeat(128) { channel.answer() }
        assertNull(channel.answers.poll(50, TimeUnit.MILLISECONDS))
        channel.ask(Dns.query("example.139"))
        waitFor { held.size == 129 }
    }

    @Test
    fun anotherServerAnswersFromItsOwnCache() {
        val proxy = proxy()
        val one = dotServer("192.0.2.1")
        proxy.use(dot(one))
        assertAddress("192.0.2.1", resolve("example.com"))
        proxy.use(dot(one))
        assertAddress("192.0.2.1", resolve("example.com"))
        assertEquals("the same server again keeps the cache", 1, one.queries.size)
        proxy.use(dot(dotServer("192.0.2.2")))
        assertAddress("192.0.2.2", resolve("example.com"))
        proxy.use(doh(dohServer { dnsResponse(answer(it, "192.0.2.3")) }))
        assertAddress("192.0.2.3", resolve("example.com"))
    }

    @Test
    fun dropConnectionsKeepsTheCacheAndSavesQueriesInFlight() {
        val asked = AtomicInteger()
        val server = DotServer { query, connection ->
            // The second query stays without an answer on the first connection.
            if (asked.incrementAndGet() != 2) connection.reply(answer(query, "192.0.2.1"))
        }.also(open::add)
        val proxy = proxy().apply { use(dot(server)) }
        resolve("example.com")
        channel.ask(Dns.query("flight.example"))
        waitFor { asked.get() == 2 }
        proxy.dropConnections()
        assertAddress("192.0.2.1", channel.answer())
        assertEquals(2, server.connections.size)
        assertEquals("the server's address was looked up again", 2, plain.queries.size)
        assertAddress("192.0.2.1", resolve("example.com"))
        assertEquals("from the cache", 3, asked.get())
    }

    @Test
    fun useOpensTheChannelAgainAfterItFailed() {
        val opened = AtomicInteger()
        val second = FakeChannel()
        val proxy = proxy {
            when (opened.incrementAndGet()) {
                1 -> throw IOException("127.0.0.1 is secret")
                2 -> channel
                else -> second
            }
        }
        val server = dot(dotServer())
        proxy.use(server)
        waitFor { logs.size == 1 }
        proxy.use(server)
        assertAddress("192.0.2.1", resolve("example.com"))
        proxy.use(server)
        channel.close()
        waitFor { logs.size == 2 }
        proxy.use(server)
        second.ask(Dns.query("example.com"))
        assertAddress("192.0.2.1", second.answer())
        assertEquals(3, opened.get())
        assertEquals(List(2) { "DNS proxy stopped: IOException" }, logs)
        second.close()
    }
}
