/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.account.session.StoredSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AccountRepositoryTest {
    private val server = MockWebServer()

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.shutdown()

    private fun account(store: MemoryTokenStore = MemoryTokenStore()) = TestAccount(server.url("/").toString(), store)

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun error(code: Int, errorCode: String) = json(code, """{"error":{"code":"$errorCode","message":"x"}}""")

    @Test
    fun identifySendsNormalizedEmail() = runBlocking {
        server.enqueue(json(200, """{"exists":true,"email_verified":true}"""))
        val result = account().repository.identify("  Rahim@Example.com ")
        assertEquals(true, (result as ApiResult.Success).value.exists)
        val request = server.takeRequest()
        assertEquals("/v1/auth/identify", request.path)
        assertEquals("""{"email":"rahim@example.com"}""", request.body.readUtf8())
        assertNull("no token on auth requests", request.getHeader("Authorization"))
        assertEquals("RouteVPN/test", request.getHeader("User-Agent"))
    }

    @Test
    fun signInStoresTheSessionAndSendsTheToken() = runBlocking {
        val store = MemoryTokenStore()
        val account = account(store)
        server.enqueue(json(200, tokenPairJson("a1", "r1")))
        server.enqueue(json(200, SUBSCRIPTION_JSON))

        val user = (account.repository.signIn("rahim@example.com", "password123") as ApiResult.Success).value
        assertEquals(AccountKind.EMAIL, user.kind)
        assertEquals("r1", store.stored?.refreshToken)
        assertEquals(SessionState.SignedIn(user), account.repository.state.value)

        val login = server.takeRequest()
        assertTrue(login.body.readUtf8().contains("\"device_id\":\"device-1\""))
        assertTrue(account.repository.subscription() is ApiResult.Success)
        assertEquals("Bearer a1", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun wrongPasswordIsAFailureWithTheServerCode() = runBlocking {
        server.enqueue(error(401, ErrorCodes.INVALID_CREDENTIALS))
        val account = account()
        val result = account.repository.signIn("rahim@example.com", "nope")
        assertEquals(ErrorCodes.INVALID_CREDENTIALS, (result as ApiResult.Failure).code)
        assertEquals(401, result.status)
        // A 401 on an auth request must not trigger a token refresh.
        assertEquals(1, server.requestCount)
        assertEquals(SessionState.Unknown, account.repository.state.value)
    }

    @Test
    fun cardSignInChecksTheNumberBeforeCallingTheServer() = runBlocking {
        val result = account().repository.signInWithCard("4000 0000 0000 0003")
        assertEquals(ErrorCodes.INVALID_CARD_FORMAT, (result as ApiResult.Failure).code)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun cardSignInSendsDigitsOnly() = runBlocking {
        server.enqueue(json(200, tokenPairJson("a1", "r1", kind = "card", last4 = "0002")))
        val user = (account().repository.signInWithCard("4000-0000-0000-0002") as ApiResult.Success).value
        assertEquals(AccountKind.CARD, user.kind)
        assertEquals("0002", user.cardLast4)
        val request = server.takeRequest()
        assertEquals("/v1/auth/card", request.path)
        assertTrue(request.body.readUtf8().contains("\"card_number\":\"4000000000000002\""))
    }

    @Test
    fun expiredCardIsReported() = runBlocking {
        server.enqueue(error(402, ErrorCodes.CARD_EXPIRED))
        val result = account().repository.signInWithCard("4000 0000 0000 0002")
        assertEquals(ErrorCodes.CARD_EXPIRED, (result as ApiResult.Failure).code)
    }

    @Test
    fun restoredSessionRefreshesBeforeTheFirstCall() = runBlocking {
        val store = MemoryTokenStore(StoredSession("r1", AccountUser("u1", AccountKind.EMAIL, "rahim@example.com")))
        val account = account(store)
        account.repository.restore()
        assertTrue(account.repository.state.value is SessionState.SignedIn)

        server.enqueue(json(200, tokenPairJson("a2", "r2")))
        server.enqueue(json(200, SUBSCRIPTION_JSON))
        assertTrue(account.repository.subscription() is ApiResult.Success)

        val refresh = server.takeRequest()
        assertEquals("/v1/auth/refresh", refresh.path)
        assertEquals("""{"refresh_token":"r1"}""", refresh.body.readUtf8())
        assertEquals("Bearer a2", server.takeRequest().getHeader("Authorization"))
        assertEquals("rotated token is stored", "r2", store.stored?.refreshToken)
    }

    @Test
    fun expiredAccessTokenIsRefreshedOnceAndRetried() = runBlocking {
        val store = MemoryTokenStore()
        val account = account(store)
        server.enqueue(json(200, tokenPairJson("a1", "r1")))
        account.repository.signIn("rahim@example.com", "password123")

        server.enqueue(error(401, ErrorCodes.TOKEN_EXPIRED))
        server.enqueue(json(200, tokenPairJson("a2", "r2")))
        server.enqueue(json(200, SUBSCRIPTION_JSON))
        assertTrue(account.repository.subscription() is ApiResult.Success)

        server.takeRequest() // login
        assertEquals("Bearer a1", server.takeRequest().getHeader("Authorization"))
        assertEquals("/v1/auth/refresh", server.takeRequest().path)
        assertEquals("Bearer a2", server.takeRequest().getHeader("Authorization"))
        assertEquals("r2", store.stored?.refreshToken)
    }

    @Test
    fun concurrent401sShareOneRefresh() = runBlocking {
        val refreshes = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/v1/auth/login" -> json(200, tokenPairJson("a1", "r1"))
                "/v1/auth/refresh" -> {
                    refreshes.incrementAndGet()
                    Thread.sleep(200) // keep the other requests waiting on the lock
                    json(200, tokenPairJson("a2", "r2"))
                }
                "/v1/subscription" ->
                    if (request.getHeader("Authorization") == "Bearer a2") json(200, SUBSCRIPTION_JSON)
                    else error(401, ErrorCodes.TOKEN_EXPIRED)
                else -> error(404, "NOT_FOUND")
            }
        }
        val account = account()
        account.repository.signIn("rahim@example.com", "password123")
        val results = (1..5).map { async(Dispatchers.IO) { account.repository.subscription() } }.awaitAll()
        assertTrue(results.all { it is ApiResult.Success })
        assertEquals(1, refreshes.get())
    }

    @Test
    fun rejectedRefreshSignsOut() = runBlocking {
        val store = MemoryTokenStore()
        val account = account(store)
        server.enqueue(json(200, tokenPairJson("a1", "r1")))
        account.repository.signIn("rahim@example.com", "password123")

        server.enqueue(error(401, ErrorCodes.TOKEN_EXPIRED))
        server.enqueue(error(401, ErrorCodes.INVALID_TOKEN))
        val result = account.repository.subscription()
        assertEquals(401, (result as ApiResult.Failure).status)
        assertEquals(SessionState.SignedOut, account.repository.state.value)
        assertNull(store.stored)
    }

    @Test
    fun failedRefreshKeepsTheSession() = runBlocking {
        val store = MemoryTokenStore()
        val account = account(store)
        server.enqueue(json(200, tokenPairJson("a1", "r1")))
        account.repository.signIn("rahim@example.com", "password123")

        server.enqueue(error(401, ErrorCodes.TOKEN_EXPIRED))
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(account.repository.subscription() is ApiResult.Failure)
        assertTrue(account.repository.state.value is SessionState.SignedIn)
        assertEquals("r1", store.stored?.refreshToken)
    }

    @Test
    fun signOutClearsTheSessionEvenWhenTheServerIsDown() = runBlocking {
        val store = MemoryTokenStore()
        val account = account(store)
        server.enqueue(json(200, tokenPairJson("a1", "r1")))
        account.repository.signIn("rahim@example.com", "password123")
        server.shutdown()

        account.repository.signOut()
        assertNull(store.stored)
        assertEquals(SessionState.SignedOut, account.repository.state.value)
    }

    @Test
    fun signOutTellsTheServer() = runBlocking {
        val account = account()
        server.enqueue(json(200, tokenPairJson("a1", "r1")))
        account.repository.signIn("rahim@example.com", "password123")
        server.enqueue(MockResponse().setResponseCode(204))
        account.repository.signOut()
        server.takeRequest()
        val logout = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/v1/auth/logout", logout.path)
        assertEquals("""{"refresh_token":"r1"}""", logout.body.readUtf8())
    }

    @Test
    fun callsThatNeedASessionFailWithoutOne() = runBlocking {
        val account = account()
        account.repository.restore()
        assertEquals(ErrorCodes.NOT_SIGNED_IN, (account.repository.subscription() as ApiResult.Failure).code)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun nonContractErrorBodyIsAnUnexpectedResponse() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("<html>oops</html>"))
        val result = account().repository.identify("rahim@example.com")
        assertEquals(500, (result as ApiResult.UnexpectedResponse).status)
    }

    @Test
    fun noConnectionIsANetworkError() = runBlocking {
        val account = account()
        server.shutdown()
        assertTrue(account.repository.identify("rahim@example.com") is ApiResult.NetworkError)
    }
}
