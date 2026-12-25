/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * DNS over TLS (RFC 7858): one connection for all queries, opened by the first one and again by the
 * next one after it closed. The server must prove its name with a certificate the phone trusts
 * before anything is asked.
 *
 * @param baseClient gives the platform's TLS and OkHttp's check of the certificate's name.
 */
internal class DotUpstream(
    private val scope: CoroutineScope,
    private val server: EncryptedDns,
    private val bootstrap: DnsBootstrap,
    private val tuning: DnsProxyTuning,
    private val baseClient: () -> OkHttpClient,
) : DnsUpstream {
    private val sockets = TrackedSockets()
    private val lock = Any()
    private var current: Deferred<DotConnection>? = null

    /** Tried first, so an address that is down costs time only once. */
    @Volatile
    private var lastGood: InetAddress? = null

    override suspend fun query(message: ByteArray, again: Boolean): ByteArray {
        val connecting = synchronized(lock) {
            current?.takeIf { it.isUsable } ?: scope.async(Dispatchers.IO) { connect() }.also { current = it }
        }
        val reused = connecting.isCompleted
        val connection = try {
            connecting.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("Connection reset")
        }
        val sent = System.nanoTime()
        val answer = connection.send(message)
        try {
            if (reused && !again) {
                withTimeoutOrNull(tuning.staleMillis) { answer.value.await() }?.let { return it }
                // Nothing came for anyone: the connection is dead, not just slow at this name.
                if (connection.lastRead - sent < 0) {
                    connection.close()
                    throw SocketTimeoutException()
                }
            }
            return answer.value.await()
        } finally {
            connection.forget(answer.id)
        }
    }

    override fun reset() {
        synchronized(lock) { current.also { current = null } }?.cancel()
        sockets.closeAll()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val Deferred<DotConnection>.isUsable: Boolean
        get() = isActive || (!isCancelled && !getCompleted().isClosed)

    private suspend fun connect(): DotConnection {
        var failure: Exception = UnknownHostException("DNS server")
        for (address in bootstrap.addresses().sortedByDescending { it == lastGood }) {
            try {
                return open(address).also { lastGood = address }
            } catch (e: IOException) {
                failure = e
            }
            currentCoroutineContext().ensureActive()
        }
        throw failure
    }

    private suspend fun open(address: InetAddress): DotConnection {
        val tcp = sockets.createSocket()
        try {
            tcp.connect(InetSocketAddress(address, server.port), tuning.connectMillis.toInt())
            tcp.tcpNoDelay = true
            tcp.soTimeout = tuning.connectMillis.toInt()
            // Made with the server's name, so the platform sends it (SNI) in the handshake.
            val tls = baseClient().sslSocketFactory.createSocket(tcp, server.host, server.port, true) as SSLSocket
            tls.enabledProtocols = tls.supportedProtocols.filter { it in TLS_VERSIONS }.toTypedArray()
            tls.startHandshake()
            if (!baseClient().hostnameVerifier.verify(server.host, tls.session)) {
                throw SSLPeerUnverifiedException("Certificate of another server")
            }
            tls.soTimeout = 0
            currentCoroutineContext().ensureActive()
            return DotConnection(scope, tcp, tls)
        } catch (e: Exception) {
            closeQuietly(tcp)
            // Old Android versions throw unchecked exceptions for a connection that fails.
            throw if (e is IOException || e is CancellationException) e else IOException(e)
        }
    }

    private companion object {
        val TLS_VERSIONS = setOf("TLSv1.3", "TLSv1.2")
    }
}

/**
 * An open connection. Answers come in any order and are matched by the id each query got here. One
 * daemon thread waits for them; it ends when either side closes. Idle, it costs no wakeups.
 */
private class DotConnection(private val scope: CoroutineScope, private val tcp: Socket, private val tls: SSLSocket) {
    class Answer(val id: Int, val value: CompletableDeferred<ByteArray>)

    private val waiting = HashMap<Int, CompletableDeferred<ByteArray>>()
    private var lastId = 0
    private val writeLock = Any()

    @Volatile
    var isClosed = false
        private set

    @Volatile
    var lastRead = System.nanoTime()
        private set

    init {
        thread(isDaemon = true, name = "dns-over-tls") { read() }
    }

    /** Sends [message] in the background; a failure closes the connection and so fails the answer. */
    fun send(message: ByteArray): Answer {
        val answer = synchronized(waiting) {
            if (isClosed) throw IOException("Connection closed")
            do lastId = (lastId + 1) and 0xffff while (lastId in waiting)
            Answer(lastId, CompletableDeferred()).also { waiting[it.id] = it.value }
        }
        // Length and message in one write, so in one TLS record.
        val frame = ByteArray(2 + message.size)
        frame.setU16(0, message.size)
        message.copyInto(frame, 2)
        frame.setU16(2, answer.id)
        scope.launch(Dispatchers.IO) {
            try {
                synchronized(writeLock) { tls.getOutputStream().run { write(frame); flush() } }
            } catch (_: Exception) {
                close()
            }
        }
        return answer
    }

    fun forget(id: Int) {
        synchronized(waiting) { waiting.remove(id) }
    }

    fun close() {
        val failed = synchronized(waiting) {
            isClosed = true
            waiting.values.toList().also { waiting.clear() }
        }
        for (answer in failed) answer.completeExceptionally(IOException("Connection closed"))
        // TCP first: then closing TLS has nobody to say goodbye to, which could block on a dead network.
        closeQuietly(tcp)
        closeQuietly(tls)
    }

    private fun read() {
        try {
            val input = DataInputStream(tls.getInputStream().buffered())
            while (true) {
                val message = ByteArray(input.readUnsignedShort())
                input.readFully(message)
                if (message.size < DNS_HEADER) break
                lastRead = System.nanoTime()
                synchronized(waiting) { waiting.remove(message.u16(0)) }?.complete(message)
            }
        } catch (_: Exception) {
            // Closed by the server, by the network or by us.
        } finally {
            close()
        }
    }
}
