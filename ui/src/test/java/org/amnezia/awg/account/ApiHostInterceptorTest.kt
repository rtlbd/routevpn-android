/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiConfig
import org.amnezia.awg.account.api.ApiDns
import org.amnezia.awg.account.api.ApiHostInterceptor.Companion.withHosts
import org.amnezia.awg.account.api.ApiHosts
import org.amnezia.awg.dns.proxy.TestTls
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException

/** A domain that cannot be reached leaves the request to the next one; nothing but a `GET` is sent twice. */
class ApiHostInterceptorTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val servers = ArrayList<MockWebServer>()
    private val logged = ArrayList<String>()

    private fun server(tls: SSLContext? = null) = MockWebServer().also {
        tls?.let { context -> it.useHttps(context.socketFactory, false) }
        it.start(loopback, 0)
        servers += it
    }

    /** An address where nothing listens. */
    private fun nothing() = "http://127.0.0.1:${ServerSocket(0, 1, loopback).use { it.localPort }}"

    @After
    fun stop() = servers.forEach { it.shutdown() }

    // One fixed address: "localhost" can also resolve to ::1 (CI runners), where nothing listens.
    private fun MockWebServer.base(host: String = "127.0.0.1", scheme: String = "http") = "$scheme://$host:$port"

    private class Api(val client: OkHttpClient, val hosts: ApiHosts, val base: HttpUrl) {
        fun get(): String = send(Request.Builder().url(base.resolve("/api/v1/profile")!!).build())

        fun post(): String = send(
            Request.Builder().url(base.resolve("/api/v1/vpn/connect")!!).post("{}".toRequestBody("application/json".toMediaType())).build(),
        )

        private fun send(request: Request) = client.newCall(request).execute().use { "${it.code} ${it.body?.string()}" }
    }

    private fun api(vararg urls: String, ask: (List<String>) -> Map<String, List<InetAddress>> = { emptyMap() }): Api {
        val hosts = ApiHosts(urls.toList())
        val config = ApiConfig(urls[0], userAgent = "test", hosts = hosts, dns = ApiDns(ask), log = { text, _ -> logged += text })
        val base = ApiClientFactory.baseClient(config)
        val tls = TestTls.client()
        val client = base.newBuilder().proxy(Proxy.NO_PROXY).withHosts(config, base.connectionPool)
        if (urls.any { it.startsWith("https") }) client.sslSocketFactory(tls.sslSocketFactory, tls.x509TrustManager!!)
        return Api(client.build(), hosts, urls[0].toHttpUrl())
    }

    private fun dropped() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    @Test
    fun aDomainThatCannotBeReachedLeavesEveryRequestToTheNext() {
        val second = server()
        repeat(2) { second.enqueue(MockResponse().setBody("ok")) }
        val api = api(nothing(), second.base())
        assertEquals("200 ok", api.post())
        assertEquals("/api/v1/vpn/connect", second.takeRequest().path)
        assertEquals(listOf("API domain 1 failed"), logged)
        // The one that answered is used at once from now on.
        assertEquals("200 ok", api.get())
        assertEquals(1, logged.size)
    }

    @Test
    fun aPostIsNeverSentAgain() {
        val first = server().apply { enqueue(dropped()) }
        val second = server()
        assertThrows(IOException::class.java) { api(first.base(), second.base()).post() }
        assertEquals(1, first.requestCount)
        assertEquals(0, second.requestCount)
    }

    @Test
    fun aGetThatLostItsConnectionGoesToTheSameDomainOnceMore() {
        val first = server().apply { enqueue(dropped()); enqueue(MockResponse().setBody("ok")) }
        assertEquals("200 ok", api(first.base(), nothing()).get())
        assertEquals(2, first.requestCount)
        assertTrue(logged.isEmpty())
    }

    @Test
    fun aGetThatKeepsFailingGoesToTheNextDomain() {
        val first = server().apply { repeat(3) { enqueue(dropped()) } }
        val second = server().apply { enqueue(MockResponse().setBody("ok")) }
        assertEquals("200 ok", api(first.base(), second.base()).get())
        assertEquals(2, first.requestCount)
    }

    @Test
    fun withOneDomainAGetIsSentAtMostTwice() {
        val only = server().apply { repeat(3) { enqueue(dropped()) } }
        assertThrows(IOException::class.java) { api(only.base()).get() }
        assertEquals(2, only.requestCount)
    }

    @Test
    fun anHttpErrorIsTheAnswer() {
        val first = server().apply { enqueue(MockResponse().setResponseCode(503)) }
        val second = server()
        assertEquals("503 ", api(first.base(), second.base()).get())
        assertEquals(1, first.requestCount)
        assertEquals(0, second.requestCount)
    }

    @Test
    fun anAnswerThatIsNotTheCoresLeavesTheRequestToTheNext() {
        for (code in listOf(308, 525)) {
            val first = server().apply { enqueue(MockResponse().setResponseCode(code).setHeader("Location", "/api/v1/vpn/connect")) }
            val second = server().apply { enqueue(MockResponse().setBody("ok")) }
            assertEquals("200 ok", api(first.base(), second.base()).post())
            assertEquals(1, first.requestCount)
        }
        // The Core may have the request after this one.
        val slow = server().apply { enqueue(MockResponse().setResponseCode(524)) }
        assertEquals("524 ", api(slow.base(), nothing()).post())
    }

    @Test
    fun aCertificateOfAnotherNameLeavesTheRequestToTheNext() {
        val fake = server(TestTls.otherServer)
        val real = server(TestTls.goodServer).apply { enqueue(MockResponse().setBody("ok")) }
        assertEquals("200 ok", api(fake.base(scheme = "https"), real.base(scheme = "https")).post())
        assertEquals(0, fake.requestCount)
    }

    @Test
    fun aServerSilentInTheHandshakeIsGivenUpEarly() {
        val second = server(TestTls.goodServer).apply { enqueue(MockResponse().setBody("ok")) }
        ServerSocket(0, 5, loopback).use { silent ->
            val config = ApiConfig("https://127.0.0.1:${silent.localPort}", userAgent = "test")
            val started = System.nanoTime()
            val e = assertThrows(IOException::class.java) {
                ApiClientFactory.baseClient(config).newCall(Request.Builder().url(config.baseUrl).build()).execute()
            }
            assertTrue("$e", e !is SSLException || e.cause is java.net.SocketTimeoutException)
            assertTrue((System.nanoTime() - started) / 1_000_000_000 in 4..12)
        }
        assertEquals(0, second.requestCount)
    }

    @Test
    fun withoutInternetTheFirstFailureCountsAndNoDomainIsMarked() {
        val api = api(nothing(), nothing())
        val order = api.hosts.order()
        assertThrows(IOException::class.java) { api.post() }
        assertEquals(order, api.hosts.order())
        assertEquals(api.hosts.stored().used, null)
    }

    @Test
    fun encryptedDnsHelpsWhenThePhonesDnsLies() {
        val real = server(TestTls.goodServer).apply { enqueue(MockResponse().setBody("ok")) }
        val asked = ArrayList<List<String>>()
        // No DNS server knows ".test" names.
        val api = api(real.base("dns.test", "https")) { names ->
            asked += names
            mapOf("dns.test" to listOf(loopback))
        }
        assertEquals("200 ok", api.post())
        assertEquals(listOf(listOf("dns.test")), asked)
    }

    @Test
    fun aCancelledCallStops() {
        val second = server()
        val api = api(nothing(), second.base())
        val call = api.client.newBuilder().addInterceptor { chain ->
            chain.call().cancel()
            chain.proceed(chain.request())
        }.build().newCall(Request.Builder().url(api.base).build())
        assertThrows(IOException::class.java) { call.execute() }
        assertEquals(0, second.requestCount)
    }
}
