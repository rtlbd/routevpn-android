/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns.proxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * DNS over HTTPS (RFC 8484) with OkHttp. Requests carry nothing about the app or the phone: no
 * cookies, a fixed User-Agent, id 0. The URL may hold the user's own id: never log it.
 */
internal class DohUpstream(
    private val server: EncryptedDns,
    private val bootstrap: DnsBootstrap,
    private val tuning: DnsProxyTuning,
    private val baseClient: () -> OkHttpClient,
) : DnsUpstream {
    /** One request. [connected] completes once it has a connection, or has failed. */
    private class Attempt {
        val connected = CompletableDeferred<Unit>()

        @Volatile
        var reused = true
    }

    private val sockets = TrackedSockets()
    private val url: HttpUrl? by lazy { "https://${server.host}:${server.port}${server.path}".toHttpUrlOrNull() }

    @Volatile
    private var lastAnswer = System.nanoTime()

    private val lock = Any()
    private var opening: Attempt? = null

    private val patientClient: OkHttpClient by lazy {
        baseClient().newBuilder()
            .dispatcher(Dispatcher().apply { maxRequests = MAX_REQUESTS; maxRequestsPerHost = MAX_REQUESTS })
            .connectionPool(ConnectionPool(2, 5, TimeUnit.MINUTES))
            .socketFactory(sockets)
            .proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String) = try {
                    runBlocking { bootstrap.addresses() }
                } catch (e: IOException) {
                    throw e
                } catch (_: Exception) {
                    // OkHttp would let any other exception crash the app.
                    throw UnknownHostException("DNS server")
                }
            })
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .eventListener(object : EventListener() {
                override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                    call.request().tag(Attempt::class.java)?.reused = false
                }

                override fun connectionAcquired(call: Call, connection: Connection) {
                    call.request().tag(Attempt::class.java)?.connected?.complete(Unit)
                }
            })
            .connectTimeout(tuning.connectMillis, TimeUnit.MILLISECONDS)
            .readTimeout(tuning.budgetMillis, TimeUnit.MILLISECONDS)
            .writeTimeout(tuning.staleMillis, TimeUnit.MILLISECONDS)
            .build()
    }
    private val client: OkHttpClient by lazy {
        patientClient.newBuilder().readTimeout(tuning.staleMillis, TimeUnit.MILLISECONDS).build()
    }

    override suspend fun query(message: ByteArray, again: Boolean): ByteArray {
        val request = Request.Builder().url(url ?: throw DnsServerException())
            .header("Accept", DNS_TYPE)
            .header("User-Agent", "dns")
            .post(message.copyOf().apply { setU16(0, 0) }.toRequestBody(DNS_MEDIA_TYPE))
        val attempt = enter()
        val started = System.nanoTime()
        try {
            val call = (if (again) patientClient else client).newCall(request.tag(Attempt::class.java, attempt).build())
            return call.await(attempt).also { lastAnswer = System.nanoTime() }
        } catch (e: SocketTimeoutException) {
            // Nothing came for anyone on a connection from before: dead, not just slow at this name.
            if (!again && attempt.reused && lastAnswer - started < 0) reset()
            throw e
        }
    }

    override fun reset() {
        sockets.closeAll()
        client.connectionPool.evictAll()
    }

    /**
     * Without a connection the first request makes one and the others wait to share it: OkHttp would
     * make one each, and an app often asks for many names at once.
     */
    private suspend fun enter(): Attempt {
        val attempt = Attempt()
        while (true) {
            val other = synchronized(lock) {
                opening?.takeIf { it.connected.isActive } ?: run {
                    opening = if (sockets.anyOpen()) null else attempt
                    null
                }
            }
            (other ?: return attempt).connected.await()
        }
    }

    /** A query that ends before it has a connection leaves the call making one, for the next query. */
    private suspend fun Call.await(attempt: Attempt): ByteArray = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { if (attempt.connected.isCompleted) cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                attempt.connected.complete(Unit)
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val answer = try {
                    response.use(::read)
                } catch (e: Exception) {
                    return continuation.resumeWithException(e)
                }
                continuation.resume(answer)
            }
        })
    }

    private fun read(response: Response): ByteArray {
        val body = response.body
        val type = body?.contentType()
        if (response.code != 200 || type?.type != DNS_MEDIA_TYPE.type || type.subtype != DNS_MEDIA_TYPE.subtype) {
            throw DnsServerException()
        }
        val source = body.source()
        if (source.request(MAX_ANSWER + 1L)) throw DnsServerException()
        return source.readByteArray()
    }

    private companion object {
        const val DNS_TYPE = "application/dns-message"
        val DNS_MEDIA_TYPE = DNS_TYPE.toMediaType()
        const val MAX_ANSWER = 65535
        const val MAX_REQUESTS = 256
    }
}
