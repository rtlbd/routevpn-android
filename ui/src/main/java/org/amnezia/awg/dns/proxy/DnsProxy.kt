/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Limits of [DnsProxy] and what its tests replace. */
class DnsProxyTuning(
    /** For one query, all attempts together: Android's resolver asks again after 5 seconds. */
    val budgetMillis: Long = 5_000,
    /** How long a connection from before may stay silent until a new one is tried. */
    val staleMillis: Long = 2_000,
    val connectMillis: Long = 2_500,
    val bootstrapMillis: Long = 1_000,
    val bootstrapPort: Int = 53,
    val clock: () -> Long = System::currentTimeMillis,
    val client: () -> OkHttpClient = { OkHttpClient() },
)

/**
 * Answers the DNS queries that apps send to the tunnel's own DNS address by asking an encrypted DNS
 * server ([use]). Android lets a VPN announce DNS addresses only, so encrypted DNS needs this
 * detour: the engine hands the packets over through a [DnsPacketChannel]. Plain Kotlin, JVM-tested.
 *
 * A query is never sent unencrypted: if the server cannot be reached or does not prove its name,
 * the app gets SERVFAIL. One thread waits for packets; nothing runs while no app asks.
 *
 * Logs fixed text and exception class names only, never names, addresses or paths.
 */
class DnsProxy(
    scope: CoroutineScope,
    private val openChannel: suspend () -> DnsPacketChannel,
    private val bootstrapServers: suspend () -> List<String>,
    private val log: (String, Throwable?) -> Unit,
    private val tuning: DnsProxyTuning = DnsProxyTuning(),
) {
    /** An app waiting for an answer: its socket, as the engine wrote it, and its query. */
    private class Client(val header: ByteArray, val query: DnsQuery)

    private val scope = scope + SupervisorJob(scope.coroutineContext[Job])
    private val http by lazy { tuning.client() }
    private val lock = Any()
    private var reading = false

    @Volatile
    private var session: Session? = null

    /**
     * Queries go to [server] from now on. Starts reading them the first time, or again if that
     * failed. Any thread, never blocks.
     */
    fun use(server: EncryptedDns) {
        require(server.protocol != DnsProtocol.PLAIN) { "not an encrypted DNS server" }
        synchronized(lock) {
            val old = session
            if (old?.server != server) {
                session = Session(server)
                // Lets the queries it already has finish.
                if (old != null) scope.launch(Dispatchers.IO) { delay(tuning.budgetMillis); old.reset() }
            }
            if (reading) return
            reading = true
        }
        thread(isDaemon = true, name = "dns-proxy") { read() }
    }

    /**
     * The network or the tunnel changed: open connections are probably dead and the server may have
     * another address here. Answers stay stored. Any thread, never blocks.
     */
    fun dropConnections() {
        val current = session ?: return
        // Closing a TLS socket is network traffic, which Android forbids on the main thread.
        scope.launch(Dispatchers.IO) { current.reset() }
    }

    private fun read() {
        try {
            val channel = runBlocking { openChannel() }
            val buffer = ByteArray(MAX_PACKET)
            while (true) {
                val length = channel.receive(buffer)
                if (length <= 0) throw IOException("Closed")
                try {
                    if (length > HEADER) receive(channel, buffer.copyOf(length))
                } catch (e: Exception) {
                    log("DNS query dropped: ${e.javaClass.simpleName}", null)
                }
            }
        } catch (e: Exception) {
            synchronized(lock) { reading = false }
            log("DNS proxy stopped: ${e.javaClass.simpleName}", null)
        }
    }

    private fun receive(channel: DnsPacketChannel, packet: ByteArray) {
        val query = DnsQuery.parse(packet.copyOfRange(HEADER, packet.size)) ?: return
        session?.ask(channel, Client(packet.copyOf(HEADER), query))
    }

    private fun send(channel: DnsPacketChannel, client: Client, message: ByteArray) {
        try {
            channel.send(client.header + message)
        } catch (_: IOException) {
            // The app asks again. A closed channel also ends the reader, which logs it.
        }
    }

    /** One chosen server with its connections and answers, so a change of server mixes nothing up. */
    private inner class Session(val server: EncryptedDns) {
        private val bootstrap = DnsBootstrap(server, bootstrapServers, tuning)
        private val upstream: DnsUpstream = when (server.protocol) {
            DnsProtocol.DOH -> DohUpstream(server, bootstrap, tuning) { http }
            else -> DotUpstream(this@DnsProxy.scope, server, bootstrap, tuning) { http }
        }
        private val cache = DnsCache(tuning.clock)

        /** Who waits for which answer: equal queries are sent once. */
        private val waiting = HashMap<String, MutableList<Client>>()
        private var clients = 0
        private val failures = AtomicInteger()

        fun reset() {
            bootstrap.forget()
            try {
                upstream.reset()
            } catch (e: Exception) {
                // Some Android versions throw unchecked exceptions when a TLS socket closes.
                log("DNS connections not closed: ${e.javaClass.simpleName}", null)
            }
        }

        fun ask(channel: DnsPacketChannel, client: Client) {
            val key = client.query.key
            cache.get(key)?.let { return send(channel, client, client.query.reply(it)) }
            synchronized(waiting) {
                if (clients >= MAX_CLIENTS) return
                clients++
                waiting[key]?.let { it += client; return }
                waiting[key] = mutableListOf(client)
            }
            scope.launch(Dispatchers.IO) {
                val answer = resolve(client.query)
                if (answer != null) cache.put(key, answer)
                val asked = synchronized(waiting) { waiting.remove(key).orEmpty().also { clients -= it.size } }
                for (one in asked) {
                    send(channel, one, answer?.let(one.query::reply) ?: one.query.servfail())
                }
            }
        }

        private suspend fun resolve(query: DnsQuery): ByteArray? = try {
            val answer = withTimeoutOrNull(tuning.budgetMillis) { exchange(query.message) }
                ?: throw SocketTimeoutException()
            if (!query.isAnsweredBy(answer)) throw DnsServerException()
            if (failures.getAndSet(0) >= FAILURES) log("Encrypted DNS works again", null)
            answer
        } catch (e: Exception) {
            // One failure may be about one name; several in a row are the server or the network.
            if (e !is CancellationException && failures.incrementAndGet() == FAILURES) {
                log("Encrypted DNS fails: ${e.javaClass.simpleName}", null)
                bootstrap.forget()
            }
            null
        }

        private suspend fun exchange(message: ByteArray): ByteArray = try {
            upstream.query(message, again = false)
        } catch (e: IOException) {
            if (e.isFinal) throw e
            upstream.query(message, again = true)
        }
    }

    companion object {
        /** The tunnel's DNS address while encrypted DNS is on: in a range for tests, so in no real network. */
        const val ADDRESS = "198.18.0.53"

        private const val HEADER = 6
        private const val MAX_PACKET = HEADER + 4096
        private const val MAX_CLIENTS = 128
        private const val FAILURES = 3
    }
}
