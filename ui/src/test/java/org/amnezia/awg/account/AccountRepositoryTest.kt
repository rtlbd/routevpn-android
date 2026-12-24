/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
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
import org.amnezia.awg.crypto.KeyPair
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** [AccountRepository] against a local HTTP server speaking the Core contract (docs/api/core-api.md). */
class AccountRepositoryTest {
    private val server = MockWebServer()

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.shutdown()

    private fun account(
        store: MemoryTokenStore = MemoryTokenStore(),
        keys: MemoryDeviceKeys = MemoryDeviceKeys(),
        devices: MemoryCoreDeviceStore = MemoryCoreDeviceStore(),
        pollTimeoutMillis: Long = 1_000,
    ) = TestAccount(server.url("/").toString(), store, keys = keys, devices = devices, pollTimeoutMillis = pollTimeoutMillis)

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun error(code: Int, errorCode: String) =
        json(code, """{"error":{"code":"$errorCode","message":"x","request_id":"r","details":null}}""")

    private fun noContent() = MockResponse().setResponseCode(204)

    /** Login and profile answers for one e-mail sign-in. */
    private fun enqueueSignIn(access: String = "a1", refresh: String = "r1", name: String? = null) {
        server.enqueue(json(200, loginJson(access, refresh)))
        server.enqueue(json(200, profileJson(name = name)))
    }

    private suspend fun signedIn(
        store: MemoryTokenStore = MemoryTokenStore(),
        keys: MemoryDeviceKeys = MemoryDeviceKeys(),
        devices: MemoryCoreDeviceStore = MemoryCoreDeviceStore(),
        pollTimeoutMillis: Long = 1_000,
    ): TestAccount {
        val account = account(store, keys, devices, pollTimeoutMillis)
        enqueueSignIn()
        assertTrue(account.repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        server.takeRequest() // login
        server.takeRequest() // profile
        return account
    }

    // Sign-in

    @Test
    fun identifySendsNormalizedEmail() = runBlocking {
        server.enqueue(json(200, data("""{"exists":true,"email_verified":true}""")))
        val result = account().repository.identify("  Rahim@Example.com ")
        assertEquals(true, (result as ApiResult.Success).value.exists)
        val request = server.takeRequest()
        assertEquals("/api/v1/auth/identify", request.path)
        assertEquals("""{"email":"rahim@example.com"}""", request.body.readUtf8())
        assertNull("no token on auth requests", request.getHeader("Authorization"))
        assertEquals("RouteVPN/test", request.getHeader("User-Agent"))
    }

    @Test
    fun signInReadsTheProfileAndStoresTheSession() = runBlocking {
        val store = MemoryTokenStore()
        val devices = MemoryCoreDeviceStore(CoreDevice("old", TEST_PUBLIC_KEY))
        val account = account(store, devices = devices)
        enqueueSignIn(name = "Rahim")
        server.enqueue(json(200, SUBSCRIPTION_JSON))

        val user = (account.repository.signIn("Rahim@Example.com", "password123") as ApiResult.Success).value
        assertEquals(AccountUser("u1", AccountKind.EMAIL, "rahim@example.com", "Rahim"), user)
        assertEquals("r1", store.stored?.refreshToken)
        assertEquals(SessionState.SignedIn(user), account.repository.state.value)
        assertNull("a new sign-in forgets the device of an earlier one", devices.device)

        server.takeRequest().let {
            assertEquals("/api/v1/auth/login", it.path)
            assertEquals("""{"email":"rahim@example.com","password":"password123"}""", it.body.readUtf8())
        }
        server.takeRequest().let {
            assertEquals("/api/v1/profile", it.path)
            assertEquals("Bearer a1", it.getHeader("Authorization"))
        }
        assertTrue(account.repository.subscription() is ApiResult.Success)
        assertEquals("Bearer a1", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun twoFactorAccountsAreSentToTheDashboard() = runBlocking {
        server.enqueue(json(200, data("""{"mfa_required":true,"mfa":{"challenge_token":"c","expires_in":300}}""")))
        val account = account()
        val result = account.repository.signIn("staff@example.com", "password123")
        assertEquals(ErrorCodes.TWO_FACTOR_ACCOUNT, (result as ApiResult.Failure).code)
        assertEquals(SessionState.Unknown, account.repository.state.value)
        assertEquals(1, server.requestCount)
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
        val result = account().repository.signInWithCard("4000 0000 0002")
        assertEquals(ErrorCodes.INVALID_CARD_FORMAT, (result as ApiResult.Failure).code)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun cardSignInRegistersThePhoneWithANewKey() = runBlocking {
        val keys = MemoryDeviceKeys(KeyPair())
        val old = keys.pair!!.publicKey.toBase64()
        val devices = MemoryCoreDeviceStore()
        val account = account(keys = keys, devices = devices)
        server.enqueue(
            json(201, data("""{"tokens":${tokensJson("a1", "r1")},"device":${deviceJson("d1")},"subscription":${subscriptionJson(devicesUsed = null)},"rebound":false}""")),
        )
        server.enqueue(json(200, profileJson(kind = "card", last4 = "0003")))

        val user = (account.repository.signInWithCard("4000-0000-0003") as ApiResult.Success).value
        assertEquals(AccountKind.CARD, user.kind)
        assertEquals("0003", user.cardLast4)
        assertNull("a card account shows no e-mail", user.email)
        val key = keys.pair!!.publicKey.toBase64()
        assertNotEquals("each registration uses a new key", old, key)
        assertEquals(CoreDevice("d1", key), devices.device)
        server.takeRequest().let {
            assertEquals("/api/v1/cards/activate", it.path)
            assertEquals(
                """{"code":"400000000003","device":{"name":"Pixel 8","platform":"android","app_version":"1.0.0","public_key":"$key"}}""",
                it.body.readUtf8(),
            )
        }
    }

    @Test
    fun lapsedCardAccountSignsInWithoutADevice() = runBlocking {
        val devices = MemoryCoreDeviceStore()
        val account = account(devices = devices)
        server.enqueue(json(200, data("""{"tokens":${tokensJson("a1", "r1")},"device":null,"subscription":null,"rebound":true}""")))
        server.enqueue(json(200, profileJson(kind = "card", last4 = "0003")))
        assertTrue(account.repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        assertNull(devices.device)
        assertTrue(account.repository.state.value is SessionState.SignedIn)
    }

    @Test
    fun cardOfAnEmailAccountIsRefused() = runBlocking {
        server.enqueue(error(409, ErrorCodes.CARD_IN_USE))
        val result = account().repository.signInWithCard("4000 0000 0003")
        assertEquals(ErrorCodes.CARD_IN_USE, (result as ApiResult.Failure).code)
    }

    @Test
    fun registerSendsOnlyTheCredentialsAndSetsTheNameAfterConfirmation() = runBlocking {
        val account = account()
        server.enqueue(MockResponse().setResponseCode(202))
        assertTrue(account.repository.register(" New@Example.com ", "password123", " Nadia ") is ApiResult.Success)
        assertEquals(SessionState.Unknown, account.repository.state.value)
        server.takeRequest().let {
            assertEquals("/api/v1/auth/register", it.path)
            assertEquals("""{"email":"new@example.com","password":"password123"}""", it.body.readUtf8())
        }

        server.enqueue(json(200, tokenPairJson("a1", "r1")))
        server.enqueue(json(200, profileJson()))
        server.enqueue(json(200, profileJson(name = "Nadia")))
        val user = (account.repository.verifyEmail("new@example.com", " 123456 ") as ApiResult.Success).value
        assertEquals("Nadia", user?.name)
        assertEquals("Nadia", account.repository.currentUser?.name)
        server.takeRequest().let {
            assertEquals("/api/v1/auth/verify-email/code", it.path)
            // The registration password goes with the code: the Core removes one it does not repeat.
            assertEquals("""{"email":"new@example.com","code":"123456","password":"password123"}""", it.body.readUtf8())
        }
        server.takeRequest() // profile
        server.takeRequest().let {
            assertEquals("PATCH", it.method)
            assertEquals("/api/v1/profile", it.path)
            assertEquals("""{"display_name":"Nadia"}""", it.body.readUtf8())
            assertEquals("Bearer a1", it.getHeader("Authorization"))
        }
    }

    @Test
    fun verifyEmailSendsNoPasswordForAnAddressNotRegisteredHere() = runBlocking {
        val account = account()
        server.enqueue(MockResponse().setResponseCode(202))
        account.repository.register("other@example.com", "password123", "")
        server.takeRequest()
        server.enqueue(error(401, ErrorCodes.INVALID_LOGIN_CODE))
        account.repository.verifyEmail("new@example.com", "123456")
        assertEquals("""{"email":"new@example.com","code":"123456"}""", server.takeRequest().body.readUtf8())
    }

    @Test
    fun aWrongCodeKeepsThePasswordForTheNextTry() = runBlocking {
        val account = account()
        server.enqueue(MockResponse().setResponseCode(202))
        account.repository.register("new@example.com", "password123", "")
        server.takeRequest()
        server.enqueue(error(401, ErrorCodes.INVALID_LOGIN_CODE))
        account.repository.verifyEmail("new@example.com", "000000")
        server.takeRequest()
        server.enqueue(noContent())
        account.repository.verifyEmail("new@example.com", "123456")
        assertEquals(
            """{"email":"new@example.com","code":"123456","password":"password123"}""",
            server.takeRequest().body.readUtf8(),
        )
        server.enqueue(noContent())
        account.repository.verifyEmail("new@example.com", "123456")
        assertEquals("""{"email":"new@example.com","code":"123456"}""", server.takeRequest().body.readUtf8())
    }

    @Test
    fun verifyEmailWithoutTokensMeansSignInWithThePassword() = runBlocking {
        server.enqueue(noContent())
        val account = account()
        val result = account.repository.verifyEmail("staff@example.com", "123456")
        assertNull((result as ApiResult.Success).value)
        assertEquals(SessionState.Unknown, account.repository.state.value)
    }

    @Test
    fun wrongCodeKeepsTheServerCode() = runBlocking {
        server.enqueue(error(401, ErrorCodes.INVALID_LOGIN_CODE))
        val result = account().repository.verifyEmail("new@example.com", "000000")
        assertEquals(ErrorCodes.INVALID_LOGIN_CODE, (result as ApiResult.Failure).code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun codeAndPasswordResetCalls() = runBlocking {
        val repository = account().repository
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(MockResponse().setResponseCode(202))
        server.enqueue(noContent())
        assertTrue(repository.resendOtp("a@example.com", OtpPurpose.RESET_PASSWORD) is ApiResult.Success)
        assertTrue(repository.forgotPassword("A@example.com") is ApiResult.Success)
        assertTrue(repository.resetPassword("a@example.com", "123456", "new-password") is ApiResult.Success)
        server.takeRequest().let {
            assertEquals("/api/v1/auth/resend-code", it.path)
            assertEquals("""{"email":"a@example.com","purpose":"reset_password"}""", it.body.readUtf8())
        }
        server.takeRequest().let {
            assertEquals("/api/v1/auth/forgot-password", it.path)
            assertEquals("""{"email":"a@example.com"}""", it.body.readUtf8())
        }
        server.takeRequest().let {
            assertEquals("/api/v1/auth/reset-password/code", it.path)
            assertEquals("""{"email":"a@example.com","code":"123456","new_password":"new-password"}""", it.body.readUtf8())
        }
    }

    // Tokens

    @Test
    fun restoredSessionRefreshesBeforeTheFirstCall() = runBlocking {
        val user = AccountUser("u1", AccountKind.EMAIL, "rahim@example.com")
        val store = MemoryTokenStore(StoredSession("r1", user))
        val account = account(store)
        account.repository.restore()
        assertTrue(account.repository.state.value is SessionState.SignedIn)

        server.enqueue(json(200, tokenPairJson("a2", "r2")))
        server.enqueue(json(200, SUBSCRIPTION_JSON))
        assertTrue(account.repository.subscription() is ApiResult.Success)

        val refresh = server.takeRequest()
        assertEquals("/api/v1/auth/refresh", refresh.path)
        assertEquals("""{"refresh_token":"r1"}""", refresh.body.readUtf8())
        assertEquals("Bearer a2", server.takeRequest().getHeader("Authorization"))
        assertEquals("rotated token is stored", "r2", store.stored?.refreshToken)
        assertEquals("the account stays the one signed in", user, store.stored?.user)
    }

    @Test
    fun expiredAccessTokenIsRefreshedOnceAndRetried() = runBlocking {
        val store = MemoryTokenStore()
        val account = signedIn(store)

        server.enqueue(error(401, ErrorCodes.UNAUTHENTICATED))
        server.enqueue(json(200, tokenPairJson("a2", "r2")))
        server.enqueue(json(200, SUBSCRIPTION_JSON))
        assertTrue(account.repository.subscription() is ApiResult.Success)

        assertEquals("Bearer a1", server.takeRequest().getHeader("Authorization"))
        assertEquals("/api/v1/auth/refresh", server.takeRequest().path)
        assertEquals("Bearer a2", server.takeRequest().getHeader("Authorization"))
        assertEquals("r2", store.stored?.refreshToken)
    }

    @Test
    fun concurrent401sShareOneRefresh() = runBlocking {
        val refreshes = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/v1/auth/login" -> json(200, loginJson("a1", "r1"))
                "/api/v1/profile" -> json(200, profileJson())
                "/api/v1/auth/refresh" -> {
                    refreshes.incrementAndGet()
                    Thread.sleep(200) // keep the other requests waiting on the lock
                    json(200, tokenPairJson("a2", "r2"))
                }
                "/api/v1/subscriptions/current" ->
                    if (request.getHeader("Authorization") == "Bearer a2") json(200, SUBSCRIPTION_JSON)
                    else error(401, ErrorCodes.UNAUTHENTICATED)
                else -> error(404, ErrorCodes.NOT_FOUND)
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
        val account = signedIn(store)

        server.enqueue(error(401, ErrorCodes.UNAUTHENTICATED))
        server.enqueue(error(400, ErrorCodes.INVALID_TOKEN))
        val result = account.repository.subscription()
        assertEquals(401, (result as ApiResult.Failure).status)
        assertEquals(SessionState.SignedOut, account.repository.state.value)
        assertNull(store.stored)
    }

    @Test
    fun failedRefreshKeepsTheSession() = runBlocking {
        val store = MemoryTokenStore()
        val account = signedIn(store)

        server.enqueue(error(401, ErrorCodes.UNAUTHENTICATED))
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(account.repository.subscription() is ApiResult.Failure)
        assertTrue(account.repository.state.value is SessionState.SignedIn)
        assertEquals("r1", store.stored?.refreshToken)
    }

    // Sign-out and deletion

    @Test
    fun signOutRemovesThisPhoneAndRevokesTheSession() = runBlocking {
        val devices = MemoryCoreDeviceStore()
        val account = signedIn(devices = devices)
        devices.device = CoreDevice("d1", TEST_PUBLIC_KEY)
        server.enqueue(noContent())
        server.enqueue(noContent())
        account.repository.signOut()

        server.takeRequest(1, TimeUnit.SECONDS)!!.let {
            assertEquals("DELETE", it.method)
            assertEquals("/api/v1/devices/d1", it.path)
        }
        server.takeRequest(1, TimeUnit.SECONDS)!!.let {
            assertEquals("/api/v1/auth/logout", it.path)
            assertEquals("logout carries the access token", "Bearer a1", it.getHeader("Authorization"))
            assertEquals(0L, it.bodySize)
        }
        assertNull(devices.device)
        assertEquals(SessionState.SignedOut, account.repository.state.value)
    }

    @Test
    fun signOutClearsTheSessionEvenWhenTheServerIsDown() = runBlocking {
        val store = MemoryTokenStore()
        val devices = MemoryCoreDeviceStore()
        val account = signedIn(store, devices = devices)
        devices.device = CoreDevice("d1", TEST_PUBLIC_KEY)
        server.shutdown()

        account.repository.signOut()
        assertNull(store.stored)
        assertNull(devices.device)
        assertEquals(SessionState.SignedOut, account.repository.state.value)
    }

    @Test
    fun deleteEmailAccountSendsThePasswordAndEndsTheSession() = runBlocking {
        val store = MemoryTokenStore()
        val repository = signedIn(store).repository
        server.enqueue(error(401, ErrorCodes.INVALID_CREDENTIALS))
        server.enqueue(noContent())

        assertEquals(ErrorCodes.INVALID_CREDENTIALS, (repository.deleteAccount("wrong") as ApiResult.Failure).code)
        assertTrue("a refused deletion keeps the session", repository.state.value is SessionState.SignedIn)
        assertEquals("a wrong password does not trigger a token refresh", 3, server.requestCount)
        assertTrue(repository.deleteAccount("password123") is ApiResult.Success)
        assertEquals(SessionState.SignedOut, repository.state.value)
        assertNull(store.stored)

        server.takeRequest()
        server.takeRequest().let {
            assertEquals("POST", it.method)
            assertEquals("/api/v1/profile/delete", it.path)
            assertEquals("""{"password":"password123"}""", it.body.readUtf8())
        }
    }

    @Test
    fun deleteCardAccountSendsTheCardCode() = runBlocking {
        val account = account()
        server.enqueue(json(201, data("""{"tokens":${tokensJson("a1", "r1")},"device":${deviceJson("d1")},"subscription":null,"rebound":false}""")))
        server.enqueue(json(200, profileJson(kind = "card", last4 = "0003")))
        account.repository.signInWithCard("4000 0000 0003")
        server.takeRequest()
        server.takeRequest()
        val repository = account.repository
        assertEquals(ErrorCodes.INVALID_CARD_FORMAT, (repository.deleteAccount("12") as ApiResult.Failure).code)
        server.enqueue(noContent())
        assertTrue(repository.deleteAccount("4000 0000 0003") is ApiResult.Success)
        assertEquals("""{"card_code":"400000000003"}""", server.takeRequest().body.readUtf8())
        assertNull(account.devices.device)
    }

    // Account data

    @Test
    fun subscriptionIsTheCurrentOneOrElseTheLast() = runBlocking {
        val repository = signedIn().repository
        server.enqueue(json(200, SUBSCRIPTION_JSON))
        server.enqueue(json(200, data("null")))
        server.enqueue(json(200, data("[${subscriptionJson(status = "expired", endsAt = "2026-11-01T00:00:00Z", devicesUsed = null)}]")))
        server.enqueue(json(200, data("null")))
        server.enqueue(json(200, data("[]")))

        val current = (repository.subscription() as ApiResult.Success).value
        assertTrue(current.active)
        assertEquals("Monthly", current.plan)
        assertEquals(3, current.deviceLimit)
        assertEquals(1, current.devicesUsed)

        val ended = (repository.subscription() as ApiResult.Success).value
        assertFalse(ended.active)
        assertEquals("2026-11-01T00:00:00Z", ended.expiresAt)

        val none = (repository.subscription() as ApiResult.Success).value
        assertFalse(none.active)
        assertNull(none.plan)
        assertNull(none.expiresAt)

        assertEquals("/api/v1/subscriptions/current", server.takeRequest().path)
        assertEquals("/api/v1/subscriptions/current", server.takeRequest().path)
        assertEquals("/api/v1/subscriptions?limit=1", server.takeRequest().path)
    }

    @Test
    fun locationsLeaveOutRegionsThePlanDoesNotInclude() = runBlocking {
        val repository = signedIn().repository
        server.enqueue(
            json(
                200,
                data(
                    """[{"region_code":"sg","country_code":"SG","cities":["Singapore"],"load":"low","allowed":true},""" +
                        """{"region_code":"NL","country_code":"nl","cities":["Amsterdam"],"load":"low","allowed":true},""" +
                        """{"region_code":"us","country_code":"US","cities":[],"load":"high","allowed":false}]""",
                ),
            ),
        )
        val locations = (repository.locations() as ApiResult.Success).value
        assertEquals(listOf("sg", "nl"), locations.map { it.code })
        assertEquals("NL", locations[1].countryCode)
        assertEquals("/api/v1/vpn/servers", server.takeRequest().path)
    }

    @Test
    fun devicesMarkThisPhone() = runBlocking {
        val devices = MemoryCoreDeviceStore()
        val repository = signedIn(devices = devices).repository
        devices.device = CoreDevice("d2", TEST_PUBLIC_KEY)
        server.enqueue(json(200, data("[${deviceJson("d1", "Laptop", "2026-12-01T00:00:00Z")},${deviceJson("d2")}]")))
        server.enqueue(noContent())
        server.enqueue(noContent())

        val list = (repository.devices() as ApiResult.Success).value
        assertEquals(listOf(false, true), list.map { it.current })
        assertEquals("2026-12-01T00:00:00Z", list[0].lastUsedAt)
        assertEquals("2026-01-01T00:00:00Z", list[1].lastUsedAt)
        assertTrue(repository.removeDevice("d1") is ApiResult.Success)
        assertEquals("another device leaves this phone's registration alone", "d2", devices.device?.id)
        assertTrue(repository.removeDevice("d2") is ApiResult.Success)
        assertNull(devices.device)

        assertEquals("/api/v1/devices", server.takeRequest().path)
        server.takeRequest().let {
            assertEquals("DELETE", it.method)
            assertEquals("/api/v1/devices/d1", it.path)
            assertEquals("Bearer a1", it.getHeader("Authorization"))
        }
    }

    @Test
    fun redeemCardChecksTheNumberFirstThenReloadsThePlan() = runBlocking {
        val repository = signedIn().repository
        assertEquals(ErrorCodes.INVALID_CARD_FORMAT, (repository.redeemCard("1234") as ApiResult.Failure).code)
        assertEquals(2, server.requestCount)
        server.enqueue(json(200, data("""{"card_id":"c1","created":true,"subscription":${subscriptionJson(devicesUsed = null)}}""")))
        server.enqueue(json(200, SUBSCRIPTION_JSON))
        assertTrue((repository.redeemCard("4000-0000-0003") as ApiResult.Success).value.active)
        server.takeRequest().let {
            assertEquals("/api/v1/cards/redeem", it.path)
            assertEquals("""{"code":"400000000003"}""", it.body.readUtf8())
        }
    }

    // VPN

    @Test
    fun firstConnectRegistersThePhoneAndWaitsForTheServer() = runBlocking {
        val keys = MemoryDeviceKeys()
        val devices = MemoryCoreDeviceStore()
        val repository = signedIn(keys = keys, devices = devices).repository
        server.enqueue(json(201, data(deviceJson("d1"))))
        server.enqueue(json(201, data(connectionJson("c1", active = false))))
        server.enqueue(json(200, data(connectionJson("c1", active = false))))
        server.enqueue(json(200, data(connectionJson("c1", active = true))))

        val config = (repository.vpnConfig("auto") as ApiResult.Success).value
        assertEquals("sg", config.server.regionCode)
        assertEquals("SG", config.server.countryCode)
        assertEquals("[Interface]\nAddress = 10.8.0.5/32\n", config.config)
        val key = keys.pair!!.publicKey.toBase64()
        assertEquals(CoreDevice("d1", key), devices.device)

        server.takeRequest().let {
            assertEquals("/api/v1/devices", it.path)
            assertEquals("""{"name":"Pixel 8","platform":"android","app_version":"1.0.0","public_key":"$key"}""", it.body.readUtf8())
        }
        server.takeRequest().let {
            assertEquals("/api/v1/vpn/connect", it.path)
            assertEquals("""{"device_id":"d1"}""", it.body.readUtf8())
        }
        assertEquals("/api/v1/vpn/connections/c1", server.takeRequest().path)
        assertEquals("/api/v1/vpn/connections/c1", server.takeRequest().path)
    }

    @Test
    fun laterConnectsReuseTheRegisteredPhone() = runBlocking {
        val pair = KeyPair()
        val keys = MemoryDeviceKeys(pair)
        val devices = MemoryCoreDeviceStore()
        val repository = signedIn(keys = keys, devices = devices).repository
        devices.device = CoreDevice("d1", pair.publicKey.toBase64())
        server.enqueue(json(200, data(connectionJson("c1", active = true, region = "de", country = "DE"))))

        assertEquals("de", (repository.vpnConfig("DE") as ApiResult.Success).value.server.regionCode)
        assertEquals(0, keys.replaced)
        server.takeRequest().let {
            assertEquals("/api/v1/vpn/connect", it.path)
            assertEquals("""{"device_id":"d1","region_code":"de"}""", it.body.readUtf8())
        }
    }

    @Test
    fun aRemovedPhoneIsRegisteredAgainOnce() = runBlocking {
        val pair = KeyPair()
        val keys = MemoryDeviceKeys(pair)
        val devices = MemoryCoreDeviceStore()
        val repository = signedIn(keys = keys, devices = devices).repository
        devices.device = CoreDevice("d1", pair.publicKey.toBase64())
        server.enqueue(error(409, ErrorCodes.CONFLICT))
        server.enqueue(json(201, data(deviceJson("d2"))))
        server.enqueue(json(201, data(connectionJson("c2", active = true))))

        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(1, keys.replaced)
        assertEquals("d2", devices.device?.id)
        assertEquals("/api/v1/vpn/connect", server.takeRequest().path)
        assertEquals("/api/v1/devices", server.takeRequest().path)
        assertEquals("""{"device_id":"d2"}""", server.takeRequest().body.readUtf8())
    }

    @Test
    fun connectErrorsKeepTheirCode() = runBlocking {
        val repository = signedIn().repository
        server.enqueue(error(409, ErrorCodes.DEVICE_LIMIT_REACHED))
        server.enqueue(error(403, ErrorCodes.SUBSCRIPTION_REQUIRED))
        assertEquals(ErrorCodes.DEVICE_LIMIT_REACHED, (repository.vpnConfig("auto") as ApiResult.Failure).code)
        assertEquals(ErrorCodes.SUBSCRIPTION_REQUIRED, (repository.vpnConfig("auto") as ApiResult.Failure).code)
    }

    @Test
    fun aRegionOutsideThePlanAndAFailedPeerHaveTheirOwnCodes() = runBlocking {
        val pair = KeyPair()
        val devices = MemoryCoreDeviceStore()
        val repository = signedIn(keys = MemoryDeviceKeys(pair), devices = devices, pollTimeoutMillis = 50).repository
        devices.device = CoreDevice("d1", pair.publicKey.toBase64())
        val failed = connectionJson("c1", active = false).replace("\"provisioning\"", "\"failed\"")
        server.dispatcher = object : Dispatcher() {
            private val queue = ArrayDeque(listOf(error(403, ErrorCodes.FORBIDDEN), json(201, data(failed))))
            override fun dispatch(request: RecordedRequest): MockResponse =
                queue.removeFirstOrNull() ?: json(200, data(connectionJson("c2", active = false)))
        }

        assertEquals(ErrorCodes.REGION_NOT_ALLOWED, (repository.vpnConfig("nl") as ApiResult.Failure).code)
        assertEquals(ErrorCodes.CONNECTION_NOT_READY, (repository.vpnConfig("sg") as ApiResult.Failure).code)
        // Never confirmed within the wait: the same code, so the screen offers Retry.
        assertEquals(ErrorCodes.CONNECTION_NOT_READY, (repository.vpnConfig("sg") as ApiResult.Failure).code)
    }

    @Test
    fun appConfigWorksSignedOut() = runBlocking {
        val account = account()
        account.repository.restore()
        server.enqueue(json(200, data("""{"platform":"android","min_version_code":17,"latest_version_code":18,"update_url":"https://example.com/app"}""")))
        assertEquals(17, (account.repository.appConfig() as ApiResult.Success).value.minVersionCode)
        server.takeRequest().let {
            assertEquals("/api/v1/app/config?platform=android", it.path)
            assertNull(it.getHeader("Authorization"))
        }
    }

    @Test
    fun appConfigIsPublicEvenWithAStoredSession() = runBlocking {
        // After a restart: a session is stored, no access token in memory yet. Other calls would
        // refresh first; app/config must not (it is public and has to work with a dead session).
        val store = MemoryTokenStore(StoredSession("r1", AccountUser("u1", AccountKind.EMAIL, "rahim@example.com")))
        val account = account(store)
        account.repository.restore()
        server.enqueue(json(200, data("""{"platform":"android","min_version_code":3,"latest_version_code":4,"update_url":null}""")))
        assertEquals(3, (account.repository.appConfig() as ApiResult.Success).value.minVersionCode)
        server.takeRequest().let {
            assertEquals("/api/v1/app/config?platform=android", it.path)
            assertNull(it.getHeader("Authorization"))
        }
        assertEquals("no refresh", 1, server.requestCount)
        assertEquals(0, store.saves)
        assertTrue(account.repository.state.value is SessionState.SignedIn)
    }

    @Test
    fun a401OnAppConfigNeverRefreshesOrSignsOut() = runBlocking {
        val store = MemoryTokenStore()
        val account = signedIn(store)
        server.enqueue(error(401, ErrorCodes.UNAUTHENTICATED))
        assertEquals(401, (account.repository.appConfig() as ApiResult.Failure).status)
        assertNull("no token even when one is in memory", server.takeRequest().getHeader("Authorization"))
        assertEquals("login, profile, app/config: no refresh", 3, server.requestCount)
        assertTrue(account.repository.state.value is SessionState.SignedIn)
        assertEquals("r1", store.stored?.refreshToken)

        // Other calls still carry the token.
        server.enqueue(json(200, SUBSCRIPTION_JSON))
        assertTrue(account.repository.subscription() is ApiResult.Success)
        assertEquals("Bearer a1", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun pagesAreMissingOnAnOlderCoreAndNullWhenNotAvailable() = runBlocking {
        val repository = account().repository
        server.enqueue(json(200, data("""{"min_version_code":1}""")))
        assertEquals(JsonObject(emptyMap()), (repository.appConfig() as ApiResult.Success).value.pages)
        server.enqueue(json(200, data("""{"min_version_code":1,"pages":null}""")))
        assertNull((repository.appConfig() as ApiResult.Success).value.pages)
    }

    @Test
    fun appPagesArePublic() = runBlocking {
        val account = signedIn(MemoryTokenStore())
        server.enqueue(json(200, data("""{"page":"faq"}""")))
        assertEquals("""{"page":"faq"}""", (account.repository.appPage("faq") as ApiResult.Success).value.toString())
        server.takeRequest().let {
            assertEquals("/api/v1/app/pages/faq", it.path)
            assertNull("no token even when one is in memory", it.getHeader("Authorization"))
        }
        server.enqueue(error(404, ErrorCodes.NOT_FOUND))
        assertEquals(404, (account.repository.appPage("terms") as ApiResult.Failure).status)
    }

    @Test
    fun appConfigToleratesMalformedLinkBlocks() = runBlocking {
        // A broken links/about block must never fail the response (and skip a forced update).
        server.enqueue(json(200, data("""{"min_version_code":9,"latest_version_code":9,"update_url":null,"links":"oops","about":[1]}""")))
        val config = (account().repository.appConfig() as ApiResult.Success).value
        assertEquals(9, config.minVersionCode)
        assertFalse(config.toString().contains("oops"))
    }

    @Test
    fun accountCallsNeedASession() = runBlocking {
        val repository = account().repository
        repository.restore()
        assertEquals(ErrorCodes.NOT_SIGNED_IN, (repository.subscription() as ApiResult.Failure).code)
        assertEquals(ErrorCodes.NOT_SIGNED_IN, (repository.vpnConfig("auto") as ApiResult.Failure).code)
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
