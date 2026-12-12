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

    private suspend fun signedIn(store: MemoryTokenStore = MemoryTokenStore(), kind: String = "email"): TestAccount {
        val account = account(store)
        if (kind == "card") {
            server.enqueue(json(200, tokenPairJson("a1", "r1", kind = "card", last4 = "0002")))
            account.repository.signInWithCard("4000 0000 0000 0002")
        } else {
            server.enqueue(json(200, tokenPairJson("a1", "r1")))
            account.repository.signIn("rahim@example.com", "password123")
        }
        server.takeRequest()
        return account
    }

    @Test
    fun registerSendsTheFormAndDoesNotSignIn() = runBlocking {
        server.enqueue(json(201, "{}"))
        val account = account()
        val result = account.repository.register(" New@Example.com ", "password123", " Nadia ")
        assertTrue(result is ApiResult.Success)
        val request = server.takeRequest()
        assertEquals("/v1/auth/register", request.path)
        assertEquals("""{"email":"new@example.com","password":"password123","name":"Nadia"}""", request.body.readUtf8())
        assertEquals(SessionState.Unknown, account.repository.state.value)
    }

    @Test
    fun verifyEmailSignsIn() = runBlocking {
        server.enqueue(json(200, tokenPairJson("a1", "r1")))
        val account = account()
        assertTrue(account.repository.verifyEmail("new@example.com", " 123456 ") is ApiResult.Success)
        assertTrue(account.repository.state.value is SessionState.SignedIn)
        val request = server.takeRequest()
        assertEquals("/v1/auth/verify-email", request.path)
        assertEquals(
            """{"email":"new@example.com","code":"123456","device_id":"device-1","device_name":"Pixel 8"}""",
            request.body.readUtf8(),
        )
    }

    @Test
    fun otpAndPasswordResetCalls() = runBlocking {
        val repository = account().repository
        repeat(3) { server.enqueue(json(200, "{}")) }
        assertTrue(repository.resendOtp("a@example.com", OtpPurpose.RESET_PASSWORD) is ApiResult.Success)
        assertTrue(repository.forgotPassword("A@example.com") is ApiResult.Success)
        assertTrue(repository.resetPassword("a@example.com", "123456", "new-password") is ApiResult.Success)
        server.takeRequest().let {
            assertEquals("/v1/auth/resend-otp", it.path)
            assertEquals("""{"email":"a@example.com","purpose":"reset_password"}""", it.body.readUtf8())
        }
        server.takeRequest().let {
            assertEquals("/v1/auth/forgot-password", it.path)
            assertEquals("""{"email":"a@example.com"}""", it.body.readUtf8())
        }
        server.takeRequest().let {
            assertEquals("/v1/auth/reset-password", it.path)
            assertEquals("""{"email":"a@example.com","code":"123456","new_password":"new-password"}""", it.body.readUtf8())
        }
    }

    @Test
    fun meLocationsDevicesAndRemoveDevice() = runBlocking {
        val repository = signedIn().repository
        server.enqueue(json(200, """{"id":"u1","kind":"email","email":"rahim@example.com","name":"Rahim","email_verified":true}"""))
        server.enqueue(json(200, """{"locations":[{"country_code":"SG","country_name":"Singapore","server_count":2}]}"""))
        server.enqueue(json(200, """{"devices":[{"id":"d1","device_name":"Pixel 8","country_code":"SG","last_config_at":null,"current":true}]}"""))
        server.enqueue(MockResponse().setResponseCode(204))

        assertEquals("Rahim", (repository.me() as ApiResult.Success).value.name)
        assertEquals("SG", (repository.locations() as ApiResult.Success).value.single().countryCode)
        assertTrue((repository.devices() as ApiResult.Success).value.single().current)
        assertTrue(repository.removeDevice("d1") is ApiResult.Success)

        assertEquals("/v1/me", server.takeRequest().path)
        assertEquals("/v1/locations", server.takeRequest().path)
        assertEquals("/v1/devices", server.takeRequest().path)
        server.takeRequest().let {
            assertEquals("DELETE", it.method)
            assertEquals("/v1/devices/d1", it.path)
            assertEquals("Bearer a1", it.getHeader("Authorization"))
        }
    }

    @Test
    fun vpnConfigSendsCountryKeyAndDevice() = runBlocking {
        val repository = signedIn().repository
        server.enqueue(json(200, """{"server":{"id":"s1","country_code":"SG","city":"Singapore"},"config":"[Interface]\n"}"""))
        server.enqueue(json(200, """{"server":{"id":"s1","country_code":"DE"},"config":"[Interface]\n"}"""))
        assertEquals("s1", (repository.vpnConfig("AUTO", TEST_PUBLIC_KEY) as ApiResult.Success).value.server.id)
        assertTrue(repository.vpnConfig("de", TEST_PUBLIC_KEY) is ApiResult.Success)
        assertEquals(
            """{"country":"auto","public_key":"$TEST_PUBLIC_KEY","device_id":"device-1","device_name":"Pixel 8"}""",
            server.takeRequest().body.readUtf8(),
        )
        assertTrue(server.takeRequest().body.readUtf8().startsWith("""{"country":"DE","""))
    }

    @Test
    fun vpnConfigErrorsKeepTheirCode() = runBlocking {
        val repository = signedIn().repository
        server.enqueue(error(403, ErrorCodes.DEVICE_LIMIT_REACHED))
        server.enqueue(error(402, ErrorCodes.SUBSCRIPTION_EXPIRED))
        assertEquals(ErrorCodes.DEVICE_LIMIT_REACHED, (repository.vpnConfig("auto", TEST_PUBLIC_KEY) as ApiResult.Failure).code)
        assertEquals(ErrorCodes.SUBSCRIPTION_EXPIRED, (repository.vpnConfig("auto", TEST_PUBLIC_KEY) as ApiResult.Failure).code)
    }

    @Test
    fun redeemCardChecksTheNumberFirst() = runBlocking {
        val repository = signedIn().repository
        assertEquals(ErrorCodes.INVALID_CARD_FORMAT, (repository.redeemCard("1234") as ApiResult.Failure).code)
        assertEquals(1, server.requestCount)
        server.enqueue(json(200, SUBSCRIPTION_JSON))
        assertTrue((repository.redeemCard("4000-0000-0000-0002") as ApiResult.Success).value.active)
        server.takeRequest().let {
            assertEquals("/v1/account/redeem-card", it.path)
            assertEquals("""{"card_number":"4000000000000002"}""", it.body.readUtf8())
        }
    }

    @Test
    fun deleteEmailAccountSendsThePasswordAndEndsTheSession() = runBlocking {
        val store = MemoryTokenStore()
        val repository = signedIn(store).repository
        server.enqueue(error(401, ErrorCodes.INVALID_CREDENTIALS))
        server.enqueue(MockResponse().setResponseCode(204))

        assertEquals(ErrorCodes.INVALID_CREDENTIALS, (repository.deleteAccount("wrong") as ApiResult.Failure).code)
        assertTrue("a refused deletion keeps the session", repository.state.value is SessionState.SignedIn)
        assertEquals("a wrong password does not trigger a token refresh", 2, server.requestCount)
        assertTrue(repository.deleteAccount("password123") is ApiResult.Success)
        assertEquals(SessionState.SignedOut, repository.state.value)
        assertNull(store.stored)

        server.takeRequest()
        server.takeRequest().let {
            assertEquals("DELETE", it.method)
            assertEquals("/v1/account", it.path)
            assertEquals("""{"password":"password123"}""", it.body.readUtf8())
        }
    }

    @Test
    fun deleteCardAccountSendsTheCardNumber() = runBlocking {
        val repository = signedIn(kind = "card").repository
        assertEquals(ErrorCodes.INVALID_CARD_FORMAT, (repository.deleteAccount("12") as ApiResult.Failure).code)
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(repository.deleteAccount("4000 0000 0000 0002") is ApiResult.Success)
        assertEquals("""{"card_number":"4000000000000002"}""", server.takeRequest().body.readUtf8())
    }

    @Test
    fun appConfigWorksSignedOut() = runBlocking {
        val account = account()
        account.repository.restore()
        server.enqueue(json(200, """{"min_version_code":17,"latest_version_code":18,"update_url":"https://example.com/app"}"""))
        assertEquals(17, (account.repository.appConfig() as ApiResult.Success).value.minVersionCode)
        server.takeRequest().let {
            assertEquals("/v1/app/config", it.path)
            assertNull(it.getHeader("Authorization"))
        }
    }

    @Test
    fun accountCallsNeedASession() = runBlocking {
        val repository = account().repository
        repository.restore()
        assertEquals(ErrorCodes.NOT_SIGNED_IN, (repository.vpnConfig("auto", TEST_PUBLIC_KEY) as ApiResult.Failure).code)
        assertEquals(ErrorCodes.NOT_SIGNED_IN, (repository.deleteAccount("x") as ApiResult.Failure).code)
        assertEquals(ErrorCodes.NOT_SIGNED_IN, (repository.locations() as ApiResult.Failure).code)
        assertEquals(ErrorCodes.NOT_SIGNED_IN, (repository.devices() as ApiResult.Failure).code)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun restoreIfNeededReadsTheStoreOnce() = runBlocking {
        val store = MemoryTokenStore(StoredSession("r1", AccountUser("u1", AccountKind.EMAIL, "rahim@example.com")))
        val repository = account(store).repository
        repository.restoreIfNeeded()
        assertEquals("rahim@example.com", repository.currentUser?.email)
        store.stored = null
        repository.restoreIfNeeded()
        assertTrue("already known: not read again", repository.state.value is SessionState.SignedIn)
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
