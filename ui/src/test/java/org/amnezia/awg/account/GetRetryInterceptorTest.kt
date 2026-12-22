/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiConfig
import org.amnezia.awg.account.api.GetRetryInterceptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** A `GET` that fails on the connection is sent once more; nothing else ever is. */
class GetRetryInterceptorTest {
    private val server = MockWebServer()

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.shutdown()

    private fun client(): OkHttpClient {
        val base = ApiClientFactory.baseClient(ApiConfig(baseUrl = server.url("/").toString(), userAgent = "test"))
        return base.newBuilder().addInterceptor(GetRetryInterceptor(base.connectionPool)).build()
    }

    private fun dropped() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    @Test
    fun aGetThatLostItsConnectionIsSentOnceMore() {
        server.enqueue(dropped())
        server.enqueue(MockResponse().setBody("ok"))
        val response = client().newCall(Request.Builder().url(server.url("/api/v1/profile")).build()).execute()
        assertEquals("ok", response.body?.string())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aGetIsSentAtMostTwice() {
        server.enqueue(dropped())
        server.enqueue(dropped())
        server.enqueue(MockResponse().setBody("never"))
        try {
            client().newCall(Request.Builder().url(server.url("/api/v1/profile")).build()).execute()
            fail("expected an IOException")
        } catch (e: IOException) {
            // The second failure is the caller's.
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aPostIsNeverSentAgain() {
        server.enqueue(dropped())
        server.enqueue(MockResponse().setBody("never"))
        val body = "{}".toRequestBody("application/json".toMediaType())
        try {
            client().newCall(Request.Builder().url(server.url("/api/v1/vpn/connect")).post(body).build()).execute()
            fail("expected an IOException")
        } catch (e: IOException) {
            // Reported, not repeated.
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun anHttpErrorIsNotRetried() {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody("never"))
        val response = client().newCall(Request.Builder().url(server.url("/api/v1/profile")).build()).execute()
        assertEquals(503, response.code)
        assertEquals(1, server.requestCount)
    }
}
