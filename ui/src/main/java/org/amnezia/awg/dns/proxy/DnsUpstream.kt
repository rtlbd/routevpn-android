/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.cert.CertificateException
import javax.net.SocketFactory
import javax.net.ssl.SSLPeerUnverifiedException

/** One encrypted DNS server with its connections. Thread-safe. */
internal interface DnsUpstream {
    /**
     * Sends [message] and returns the answer; its id is any. Does not block. Throws `IOException`,
     * after which the caller may try once more with [again]: the first time a connection from before
     * that stays silent is given up early, as the network behind it may be gone.
     */
    suspend fun query(message: ByteArray, again: Boolean): ByteArray

    /** Closes every connection, which fails the queries on them. May block: call on an IO thread. */
    fun reset()
}

/** The server answered, but not with DNS. */
internal class DnsServerException : IOException("Not a DNS answer")

/** Whether asking again cannot help: the server is not who it should be, or does not serve DNS. */
internal val Exception.isFinal: Boolean
    get() = generateSequence<Throwable>(this) { it.cause }
        .any { it is DnsServerException || it is SSLPeerUnverifiedException || it is CertificateException }

/**
 * Makes TCP sockets and remembers the open ones, so they can all be closed at once, also those that
 * still connect or are in use. Closing the TCP socket below TLS cannot block on a dead network.
 */
internal class TrackedSockets : SocketFactory() {
    private val sockets = ArrayList<Socket>()

    override fun createSocket(): Socket = Socket().also {
        synchronized(sockets) {
            sockets.removeAll(Socket::isClosed)
            sockets += it
        }
    }

    fun anyOpen(): Boolean = synchronized(sockets) { sockets.any { !it.isClosed } }

    fun closeAll() {
        val open = synchronized(sockets) { sockets.toList().also { sockets.clear() } }
        for (socket in open) closeQuietly(socket)
    }

    override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        throw UnsupportedOperationException()
    override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        throw UnsupportedOperationException()
}

internal fun closeQuietly(socket: Socket) {
    try {
        socket.close()
    } catch (_: Exception) {
        // Older Android versions also throw unchecked exceptions here.
    }
}
