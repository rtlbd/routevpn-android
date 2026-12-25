/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/** Builds DNS messages for the tests. */
internal object Dns {
    class Rr(val name: ByteArray, val type: Int, val ttl: Long, val data: ByteArray)

    fun name(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (label in name.split('.').filter { it.isNotEmpty() }) {
            out.write(label.length)
            out.write(label.toByteArray())
        }
        out.write(0)
        return out.toByteArray()
    }

    fun a(name: String, address: String, ttl: Long = 300) =
        Rr(name(name), TYPE_A, ttl, address.split('.').map { it.toInt().toByte() }.toByteArray())

    fun cname(name: String, target: String, ttl: Long = 300) = Rr(name(name), TYPE_CNAME, ttl, name(target))

    fun soa(zone: String, ttl: Long, minimum: Long) =
        Rr(name(zone), TYPE_SOA, ttl, name("ns.$zone") + name("admin.$zone") + ByteArray(16) + u32(minimum))

    fun opt(size: Int, dnssecOk: Boolean = false) =
        byteArrayOf(0) + u16(TYPE_OPT) + u16(size) + byteArrayOf(0, 0, if (dnssecOk) 0x80.toByte() else 0, 0) + u16(0)

    fun query(name: String, id: Int = 0x1234, type: Int = TYPE_A, flags: Int = 0x0100, opt: ByteArray? = null): ByteArray =
        u16(id) + u16(flags) + u16(1) + u16(0) + u16(0) + u16(if (opt != null) 1 else 0) +
            name(name) + u16(type) + u16(1) + (opt ?: ByteArray(0))

    /** An answer to [query] with its id and question. */
    fun answer(
        query: ByteArray,
        answers: List<Rr> = emptyList(),
        authority: List<Rr> = emptyList(),
        rcode: Int = 0,
        flags: Int = 0x8180,
    ): ByteArray {
        var out = query.copyOf(2) + u16(flags or rcode) + u16(1) + u16(answers.size) + u16(authority.size) + u16(0) +
            query.copyOfRange(DNS_HEADER, query.questionEnd())
        for (rr in answers + authority) out += rr.name + u16(rr.type) + u16(1) + u32(rr.ttl) + u16(rr.data.size) + rr.data
        return out
    }

    /** The address in the first record of [answer]. */
    fun address(answer: ByteArray): String {
        val record = answer.records(answer.questionEnd())!!.first { it.type == TYPE_A }
        return (0 until 4).joinToString(".") { answer.u8(record.dataAt + it).toString() }
    }

    fun u16(value: Int) = byteArrayOf((value shr 8).toByte(), value.toByte())
    fun u32(value: Long) = u16((value shr 16).toInt()) + u16(value.toInt())
}

/** The engine's side: packets in and out through queues. */
internal class FakeChannel : DnsPacketChannel {
    private val incoming = LinkedBlockingQueue<ByteArray>()
    val answers = LinkedBlockingQueue<ByteArray>()

    override fun receive(buffer: ByteArray): Int {
        val packet = incoming.take()
        if (packet.isEmpty()) throw IOException("closed")
        packet.copyInto(buffer)
        return packet.size
    }

    override fun send(packet: ByteArray) {
        answers += packet
    }

    fun packet(packet: ByteArray) {
        incoming += packet
    }

    fun ask(query: ByteArray, header: ByteArray = HEADER) = packet(header + query)

    fun close() = packet(ByteArray(0))

    /** The next answer without its header. */
    fun answer(seconds: Long = 10): ByteArray {
        val packet = answers.poll(seconds, TimeUnit.SECONDS) ?: throw AssertionError("no answer")
        return packet.copyOfRange(6, packet.size)
    }

    companion object {
        val HEADER = byteArrayOf(10, 0, 0, 2, 0x30, 0x39)
    }
}

/**
 * Throw-away certificates, made by the JDK's keytool once per test run so that no private key is in
 * the repository: "good" for localhost, dns.test and 127.0.0.1, "other" for other.test.
 */
internal object TestTls {
    private val password = "test-only".toCharArray()

    private fun keyStore(alias: String, san: String): KeyStore {
        val folder = Files.createTempDirectory("dns-proxy-test").toFile()
        val file = folder.resolve("$alias.p12")
        try {
            val process = ProcessBuilder(
                "${System.getProperty("java.home")}/bin/keytool", "-genkeypair", "-alias", alias, "-keyalg", "EC",
                "-groupname", "secp256r1", "-dname", "CN=$alias", "-ext", "san=$san", "-validity", "3650",
                "-storetype", "PKCS12", "-keystore", file.path, "-storepass", String(password),
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { output }
            return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, password) } }
        } finally {
            folder.deleteRecursively()
        }
    }

    private val good by lazy { keyStore("good", "dns:localhost,dns:dns.test,ip:127.0.0.1") }
    private val other by lazy { keyStore("other", "dns:other.test") }

    private fun serverContext(store: KeyStore): SSLContext {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
    }

    val goodServer by lazy { serverContext(good) }
    val otherServer by lazy { serverContext(other) }

    /** Trusts both certificates. */
    fun client(): OkHttpClient {
        val trusted = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("good", good.getCertificate("good"))
            setCertificateEntry("other", other.getCertificate("other"))
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
        val manager = trust.trustManagers.filterIsInstance<X509TrustManager>().single()
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
        return OkHttpClient.Builder().sslSocketFactory(context.socketFactory, manager).build()
    }
}

/** A DNS-over-TLS server on localhost; [handle] gets each query and a way to answer, on the reading thread. */
internal class DotServer(
    context: SSLContext = TestTls.goodServer,
    port: Int = 0,
    private val handle: (query: ByteArray, connection: Connection) -> Unit,
) : AutoCloseable {
    class Connection(val socket: SSLSocket) {
        fun reply(message: ByteArray) = synchronized(this) {
            socket.outputStream.run { write(Dns.u16(message.size) + message); flush() }
        }
    }

    private val server = context.serverSocketFactory.createServerSocket(port, 50, LOCALHOST) as SSLServerSocket
    val port: Int get() = server.localPort
    val connections = CopyOnWriteArrayList<Connection>()
    val queries = LinkedBlockingQueue<ByteArray>()
    val serverNames = CopyOnWriteArrayList<String>()

    /** TLS handshakes tried, also those the client refused. */
    val accepted = AtomicInteger()

    init {
        thread(isDaemon = true) {
            try {
                while (true) serve(server.accept() as SSLSocket)
            } catch (_: IOException) {
                // Closed.
            }
        }
    }

    private fun serve(socket: SSLSocket) = thread(isDaemon = true) {
        accepted.incrementAndGet()
        try {
            socket.startHandshake()
            val session = socket.session as javax.net.ssl.ExtendedSSLSession
            serverNames += session.requestedServerNames.map { String(it.encoded) }
            val connection = Connection(socket).also { connections += it }
            val input = DataInputStream(socket.inputStream)
            while (true) {
                val message = ByteArray(input.readUnsignedShort()).also(input::readFully)
                queries += message
                handle(message, connection)
            }
        } catch (_: IOException) {
            // Closed by either side, or the client refused the certificate.
        }
    }

    fun closeConnections() = connections.forEach { it.socket.close() }

    override fun close() {
        server.close()
        closeConnections()
    }

    companion object {
        val LOCALHOST: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}

/** A plain DNS server on localhost; [handle] may answer through its socket. */
internal class UdpServer(private val handle: DatagramSocket.(query: DatagramPacket) -> Unit) : AutoCloseable {
    private val socket = DatagramSocket(0, DotServer.LOCALHOST)
    val port: Int get() = socket.localPort
    val queries = CopyOnWriteArrayList<ByteArray>()

    init {
        thread(isDaemon = true) {
            try {
                while (true) {
                    val packet = DatagramPacket(ByteArray(1500), 1500)
                    socket.receive(packet)
                    queries += packet.data.copyOf(packet.length)
                    socket.handle(packet)
                }
            } catch (_: IOException) {
                // Closed.
            }
        }
    }

    override fun close() = socket.close()

    companion object {
        fun DatagramSocket.reply(to: DatagramPacket, message: ByteArray) =
            send(DatagramPacket(message, message.size, to.address, to.port))

        val DatagramPacket.message: ByteArray get() = data.copyOf(length)
    }
}
