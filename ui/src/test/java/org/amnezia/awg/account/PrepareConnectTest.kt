/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.account.session.StoredSession
import org.amnezia.awg.account.session.TokenStore
import org.amnezia.awg.account.store.DeviceKeyStore
import org.amnezia.awg.account.store.SecretUnavailableException
import org.amnezia.awg.accountui.SignOutSteps
import org.amnezia.awg.accountui.SignOutUseCase
import org.amnezia.awg.crypto.KeyPair
import org.amnezia.awg.vpn.ConnectErrorRouting
import org.amnezia.awg.vpn.ConnectRoute
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * "Prepare at sign-in" ([AccountRepository.prepare], [ConnectPreparer]) against a small Core with
 * accounts, sessions and devices, above all what is left on the server and on the phone when
 * connects, sign-out or another account get in the way.
 */
class PrepareConnectTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val server = MockWebServer()

    /** The requests after sign-in, `METHOD path`. */
    private val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val activations: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val connectBodies: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val refreshes: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Device id to account, as the Core has them. */
    private val devices: MutableMap<String, String> = Collections.synchronizedMap(linkedMapOf())
    private val publicKeys: MutableMap<String, String> = Collections.synchronizedMap(mutableMapOf())
    private val usedKeys: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    private var deviceLimit = 5
    private val sessions: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    private var nextDevice = 1
    private var nextSession = 1

    /** A held call has reached the Core ([arrived]) and is answered when [release] opens. */
    private class Hold(val call: String, val afterHandling: Boolean = true) {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    @Volatile
    private var hold: Hold? = null

    @Volatile
    private var registerError: MockResponse? = null

    @Volatile
    private var listError: MockResponse? = null

    @Volatile
    private var deleteError: MockResponse? = null

    @Volatile
    private var activateError: MockResponse? = null

    /** The next activation is handled, but its answer never arrives. */
    @Volatile
    private var activationLost = false

    @Volatile
    private var connectError: MockResponse? = null

    /** What becomes of the next `POST devices`: handled or not, its answer never arrives. */
    private enum class Lost { AFTER_HANDLING, BEFORE_HANDLING, SERVER_ERROR }

    @Volatile
    private var lost: Lost? = null

    /** `POST auth/refresh` cannot answer now (the session is kept). */
    @Volatile
    private var refreshDown = false

    /** The account whose refresh token is still good (a new process needs it); else it is refused. */
    @Volatile
    private var refreshable: String? = null

    private val memoryDevices = MemoryCoreDeviceStore()
    private val keys = MemoryDeviceKeys()
    private val logs: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private var elapsed = 1_000_000L
    private var feature = true
    private var featureReads = 0
    private var prepared = 0

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val call = "${request.method} ${request.path!!.removePrefix("/api/v1/")}"
                val held = hold?.takeIf { it.call == call && it.arrived.count > 0 }
                if (held != null && !held.afterHandling) held.await()
                val answer = synchronized(this) { handle(call, request) }
                if (held != null && held.afterHandling) held.await()
                return answer
            }
        }
        server.start()
    }

    /** By number: after a lost first answer OkHttp goes on to the host's next address, and "localhost" can have `::1` too. */
    private fun baseUrl() = server.url("/").newBuilder().host("127.0.0.1").build().toString()

    private fun Hold.await() {
        arrived.countDown()
        release.await(10, TimeUnit.SECONDS)
    }

    @After
    fun stop() {
        hold?.release?.countDown()
        server.shutdown()
        storeScope.cancel()
    }

    private fun handle(call: String, request: RecordedRequest): MockResponse {
        val body = request.body.readUtf8()
        if (call == "POST auth/login") {
            val user = if ("second@" in body) "u2" else "u1"
            return json(200, loginJson(newSession(user), "r-$user"))
        }
        if (call == "POST cards/activate") {
            activations += body
            activateError?.let { return it }
            val user = if ("400000000016" in body) "u2" else "u1"
            val key = Json.parseToJsonElement(body).jsonObject["device"]?.jsonObject?.get("public_key")?.jsonPrimitive?.content
            // As the Core does: no device sent, or the limit is reached: signed in without one; a key used before fails it all.
            val full = devices.values.count { it == user } >= deviceLimit
            if (key != null && !full && !usedKeys.add(key)) return error(409, ErrorCodes.CONFLICT)
            val device = if (key == null || full) "null" else deviceJson(newDevice(user).also { publicKeys[it] = key })
            if (activationLost) {
                activationLost = false
                return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            }
            return json(201, data("""{"tokens":${tokensJson(newSession(user), "r-$user")},"device":$device,"subscription":null,"rebound":false}"""))
        }
        if (call == "POST auth/refresh") {
            refreshes += body
            if (refreshDown) return MockResponse().setResponseCode(503)
            refreshable?.let { return json(200, tokenPairJson(newSession(it), "r-$it")) }
            return error(400, ErrorCodes.INVALID_TOKEN)
        }
        val token = request.getHeader("Authorization")?.removePrefix("Bearer ")
        if (token == null || token !in sessions) return error(401, ErrorCodes.UNAUTHENTICATED).also { calls += "$call 401" }
        val user = token.substringBefore('-')
        if (call == "GET profile") return json(200, profileJson().replace("\"u1\"", "\"$user\""))
        calls += call
        return when {
            call == "POST devices" -> register(user, body)
            call == "GET devices" -> listError ?: json(
                200,
                data(devices.filterValues { it == user }.keys.joinToString(",", "[", "]") { id ->
                    deviceJson(id).replace("\"public_key\":null", "\"public_key\":\"${publicKeys[id]}\"")
                }),
            )
            call.startsWith("DELETE devices/") ->
                deleteError ?: if (devices.remove(call.substringAfterLast('/')) != null) noContent() else error(404, ErrorCodes.NOT_FOUND)
            call == "POST vpn/connect" -> {
                connectBodies += body
                val id = Json.parseToJsonElement(body).jsonObject["device_id"]!!.jsonPrimitive.content
                connectError ?: when {
                    devices[id] != user -> error(404, ErrorCodes.NOT_FOUND)
                    "\"prepare\"" in body -> json(201, data(connectionJson("c1", active = false)))
                    else -> json(200, data(connectionJson("c1", active = true)))
                }
            }
            call == "POST auth/logout" -> noContent().also { sessions -= token }
            call == "POST profile/delete" -> {
                sessions.removeAll { it.startsWith("$user-") }
                devices.values.removeAll { it == user }
                noContent()
            }
            else -> error(404, ErrorCodes.NOT_FOUND)
        }
    }

    /** As the Core does: the device limit first, then the public key, which is accepted once, ever. */
    private fun register(user: String, body: String): MockResponse {
        val key = Json.parseToJsonElement(body).jsonObject["public_key"]!!.jsonPrimitive.content
        val how = lost.also { lost = null }
        val answer = when {
            how == Lost.BEFORE_HANDLING -> null
            registerError != null -> registerError
            devices.values.count { it == user } >= deviceLimit -> error(409, ErrorCodes.DEVICE_LIMIT_REACHED)
            !usedKeys.add(key) -> error(409, ErrorCodes.CONFLICT)
            else -> json(201, data(deviceJson(newDevice(user).also { publicKeys[it] = key })))
        }
        return when (how) {
            null -> answer!!
            Lost.SERVER_ERROR -> error(500, "internal_error")
            else -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
    }

    private fun newSession(user: String) = "$user-${nextSession++}".also { sessions += it }

    private fun newDevice(user: String) = "d${nextDevice++}".also { devices[it] = user }

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun error(code: Int, errorCode: String) =
        json(code, """{"error":{"code":"$errorCode","message":"x","request_id":"r","details":null}}""")

    private fun noContent() = MockResponse().setResponseCode(204)

    private fun account(store: TokenStore = MemoryTokenStore(), registrationWaitMillis: Long = 5_000) = TestAccount(
        baseUrl(), store, keys = keys, devices = memoryDevices,
        registrationWaitMillis = registrationWaitMillis, log = { message, _ -> logs += message },
    )

    private suspend fun signedIn(account: TestAccount = account(), email: String = "rahim@example.com"): AccountRepository {
        assertTrue(account.repository.signIn(email, "password123") is ApiResult.Success)
        return account.repository
    }

    private fun preparer(repository: AccountRepository) = ConnectPreparer(
        repository,
        enabled = {
            featureReads++
            feature
        },
        onPrepared = { prepared++ },
        elapsedClock = { elapsed },
        log = { message, _ -> logs += message },
    )

    private fun holding(call: String, afterHandling: Boolean = true) = Hold(call, afterHandling).also { hold = it }

    private suspend fun Hold.awaitArrival() = withTimeout(5_000) { while (arrived.count > 0) delay(5) }

    private suspend fun eventually(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(5) }

    // When

    @Test
    fun signInIsPreparedOnce() = runBlocking {
        val repository = signedIn()
        assertEquals("u1", memoryDevices.prepare)
        val preparer = preparer(repository)
        preparer.run()
        assertEquals(listOf("POST devices", "POST vpn/connect"), calls)
        assertEquals(listOf("""{"device_id":"d1","prepare":true}"""), connectBodies)
        assertEquals("d1", memoryDevices.device?.id)
        assertNull(memoryDevices.prepare)
        assertEquals("the profile refresh was asked for", 1, prepared)
        preparer.run()
        assertEquals(2, calls.size)
    }

    @Test
    fun aNormalConnectAfterwardsUsesTheSamePhoneAndNeverSendsTheField() = runBlocking {
        val repository = signedIn()
        preparer(repository).run()
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(listOf("POST devices", "POST vpn/connect", "POST vpn/connect"), calls)
        assertEquals("""{"device_id":"d1"}""", connectBodies.last())
        assertEquals(1, keys.replaced)
    }

    @Test
    fun aCardSignInKeepsTheDeviceItCameWith() = runBlocking {
        val repository = account().repository
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        assertEquals("u1", memoryDevices.prepare)
        preparer(repository).run()
        assertEquals(listOf("POST vpn/connect"), calls)
        assertEquals(listOf("""{"device_id":"d1","prepare":true}"""), connectBodies)
        assertEquals(1, keys.replaced)
        assertNull(memoryDevices.prepare)
    }

    @Test
    fun aNormalConnectFirstLeavesNothingToPrepare() = runBlocking {
        val repository = signedIn()
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertNull(memoryDevices.prepare)
        preparer(repository).run()
        assertEquals(listOf("POST devices", "POST vpn/connect"), calls)
        assertEquals("not even the feature is asked for", 0, featureReads)
    }

    @Test
    fun aSessionFromBeforeTheUpdateIsNeverPrepared() = runBlocking {
        val stored = StoredSession("r-u1", AccountUser("u1", AccountKind.EMAIL, "rahim@example.com"))
        val repository = account(MemoryTokenStore(stored)).repository
        repository.restore()
        preparer(repository).run()
        assertEquals(PrepareOutcome.DROPPED, repository.prepare())
        assertTrue(calls.isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aRestartedAppStillPrepares() = runBlocking {
        val store = MemoryTokenStore()
        signedIn(account(store))
        val restarted = account(store).repository
        restarted.restore()
        assertTrue(restarted.prepareWanted())
    }

    @Test
    fun theFeatureOffDoesNothingAndIsAskedAgain() = runBlocking {
        feature = false
        val preparer = preparer(signedIn())
        preparer.run()
        assertTrue(calls.isEmpty())
        assertEquals("u1", memoryDevices.prepare)
        feature = true
        preparer.run()
        assertEquals(1, prepared)
    }

    // Failures

    @Test
    fun theDeviceLimitEndsPreparing() = runBlocking {
        registerError = error(409, ErrorCodes.DEVICE_LIMIT_REACHED)
        val repository = signedIn()
        preparer(repository).run()
        assertEquals(listOf("POST devices"), calls)
        assertNull("every try would cost one of ten registrations an hour", memoryDevices.prepare)
        // A new process, or the pause is over: nothing more is sent.
        elapsed += ConnectPreparer.PAUSE_MILLIS
        preparer(repository).run()
        assertEquals(1, calls.size)
        assertEquals(0, prepared)
        // The user's own connect asks and gets the answer as always.
        assertEquals(ErrorCodes.DEVICE_LIMIT_REACHED, (repository.vpnConfig("auto") as ApiResult.Failure).code)
        assertNull("a definite answer", memoryDevices.registering)
    }

    @Test
    fun aRegistrationTheCoreRefusesForNowPausesForFifteenMinutes() = runBlocking {
        for (refusal in listOf(error(429, ErrorCodes.RATE_LIMITED), error(403, ErrorCodes.SUBSCRIPTION_REQUIRED))) {
            calls.clear()
            prepared = 0
            memoryDevices.clear() // a phone without an earlier device
            registerError = refusal
            val preparer = preparer(signedIn())
            preparer.run()
            assertEquals("u1", memoryDevices.prepare)
            assertNull(memoryDevices.registering)
            elapsed += ConnectPreparer.PAUSE_MILLIS - 1
            preparer.run()
            assertEquals(listOf("POST devices"), calls)
            registerError = null
            elapsed += 1
            preparer.run()
            assertEquals(1, prepared)
        }
    }

    @Test
    fun thePauseIsForOneSignInOnly() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        connectError = error(503, ErrorCodes.NO_SERVER_AVAILABLE)
        val preparer = preparer(repository)
        preparer.run()
        connectError = null
        preparer.run()
        assertEquals("paused", 0, prepared)
        repository.signOut()
        signedIn(account, "second@example.com")
        preparer.run()
        assertEquals("another sign-in is not", 1, prepared)
    }

    // The answer to the registration is lost

    @Test
    fun aLostAnswerDoesNotRegisterThePhoneTwice() = runBlocking {
        deviceLimit = 1
        val store = MemoryTokenStore()
        for (how in listOf(Lost.AFTER_HANDLING, Lost.SERVER_ERROR)) {
            calls.clear()
            devices.clear()
            connectBodies.clear()
            memoryDevices.clear() // a phone without an earlier device
            val repository = signedIn(account(store))
            val replacedBefore = keys.replaced
            lost = how
            preparer(repository).run()
            assertNull(memoryDevices.device)
            assertEquals(keys.pair!!.publicKey.toBase64(), memoryDevices.registering)
            assertEquals("u1", memoryDevices.prepare)

            // The user taps Connect, here in a new process: same phone, although the plan has one device.
            refreshable = "u1"
            val restarted = account(store).repository
            restarted.restore()
            assertTrue(restarted.vpnConfig("auto") is ApiResult.Success)
            assertEquals(listOf("POST devices", "GET devices", "POST vpn/connect"), calls)
            assertEquals(1, devices.size)
            assertEquals(devices.keys.single(), memoryDevices.device?.id)
            assertEquals("the key pair was kept", replacedBefore + 1, keys.replaced)
            assertEquals(keys.pair!!.publicKey.toBase64(), memoryDevices.device?.publicKey)
            assertNull(memoryDevices.registering)
        }
    }

    @Test
    fun aRequestThatNeverArrivedIsSentAgainWithTheSameKey() = runBlocking {
        val repository = signedIn()
        lost = Lost.BEFORE_HANDLING
        assertTrue(repository.vpnConfig("auto") is ApiResult.NetworkError)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(listOf("POST devices", "GET devices", "POST devices", "POST vpn/connect"), calls)
        assertEquals(1, keys.replaced)
        assertEquals(setOf("d1"), devices.keys)
    }

    @Test
    fun aFirstRequestThatFinishesDuringTheSecondIsFound() = runBlocking {
        deviceLimit = 1
        val repository = signedIn()
        lost = Lost.BEFORE_HANDLING
        assertTrue(repository.vpnConfig("auto") is ApiResult.NetworkError)
        // The Core commits the first request between the look and the second request.
        val held = holding("POST devices", afterHandling = false)
        val connect = async(Dispatchers.IO) { repository.vpnConfig("auto") }
        held.awaitArrival()
        val key = keys.pair!!.publicKey.toBase64()
        usedKeys += key
        publicKeys[newDevice("u1")] = key
        held.release.countDown()
        assertTrue(connect.await() is ApiResult.Success)
        assertEquals("d1", memoryDevices.device?.id)
        assertEquals(setOf("d1"), devices.keys)
    }

    @Test
    fun aDefiniteRefusalForgetsTheKey() = runBlocking {
        val repository = signedIn()
        lost = Lost.BEFORE_HANDLING
        repository.vpnConfig("auto")
        registerError = error(409, ErrorCodes.DEVICE_LIMIT_REACHED)
        repository.vpnConfig("auto")
        assertNull(memoryDevices.registering)
        registerError = null
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals("a new pair", 2, keys.replaced)
    }

    @Test
    fun whenTheCoreCannotSayNothingIsRegistered() = runBlocking {
        val repository = signedIn()
        lost = Lost.AFTER_HANDLING
        repository.vpnConfig("auto")
        val key = memoryDevices.registering
        server.shutdown()
        assertTrue(repository.vpnConfig("auto") is ApiResult.NetworkError)
        assertEquals("kept for the next try", key, memoryDevices.registering)
        assertEquals(1, keys.replaced)
    }

    @Test
    fun aLostPhoneThatWasRemovedComesBackOnlyWithAConnect() = runBlocking {
        val repository = signedIn()
        lost = Lost.AFTER_HANDLING
        val preparer = preparer(repository)
        preparer.run()
        devices.clear() // removed in the dashboard
        elapsed += ConnectPreparer.PAUSE_MILLIS
        preparer.run()
        assertEquals(listOf("POST devices", "GET devices", "POST devices", "GET devices"), calls)
        assertTrue(devices.isEmpty())
        assertNull("the key is used up: removed", memoryDevices.prepare)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(2, keys.replaced)
        assertEquals(1, devices.size)
    }

    @Test
    fun signOutRemovesAPhoneWhoseAnswerWasLost() = runBlocking {
        val repository = signedIn()
        lost = Lost.AFTER_HANDLING
        preparer(repository).run()
        assertEquals(1, devices.size)
        repository.signOut()
        assertEquals(listOf("POST devices", "GET devices", "DELETE devices/d1", "POST auth/logout"), calls)
        assertTrue(devices.isEmpty())
        assertNothingLeft(repository)
    }

    @Test
    fun aRefusedConnectKeepsTheRegisteredPhone() = runBlocking {
        // The Core's usual answer for a plan its fleet cannot serve.
        connectError = error(503, ErrorCodes.NO_SERVER_AVAILABLE).setHeader("Retry-After", "30")
        val repository = signedIn()
        val preparer = preparer(repository)
        preparer.run()
        preparer.run()
        // Not after Retry-After either: prepares count towards the Core's connect limit.
        elapsed += 31_000
        preparer.run()
        assertEquals(listOf("POST devices", "POST vpn/connect"), calls)
        assertEquals("d1", memoryDevices.device?.id)
        assertEquals("u1", memoryDevices.prepare)
        connectError = null
        elapsed += ConnectPreparer.PAUSE_MILLIS
        preparer.run()
        assertEquals("not registered again", listOf("POST devices", "POST vpn/connect", "POST vpn/connect"), calls)
        assertNull(memoryDevices.prepare)
    }

    @Test
    fun noNetworkIsAQuietFailure() = runBlocking {
        val repository = signedIn()
        server.shutdown()
        val preparer = preparer(repository)
        preparer.run()
        assertNull(memoryDevices.device)
        assertEquals("u1", memoryDevices.prepare)
        assertEquals(1, logs.count { it.startsWith("Prepare: failed") })
        preparer.run()
        assertEquals("paused", 1, logs.count { it.startsWith("Prepare: failed") })
    }

    @Test
    fun logsHoldNoIds() = runBlocking {
        connectError = error(503, ErrorCodes.NO_SERVER_AVAILABLE)
        preparer(signedIn()).run()
        assertEquals(listOf("Prepare: failed (503)"), logs)
    }

    // The phone was removed

    @Test
    fun aPhoneRemovedElsewhereIsNotRegisteredAgain() = runBlocking {
        for (gone in listOf(error(404, ErrorCodes.NOT_FOUND), error(409, ErrorCodes.CONFLICT))) {
            calls.clear()
            memoryDevices.clear() // a phone without an earlier device
            connectError = gone
            val repository = signedIn()
            val preparer = preparer(repository)
            preparer.run()
            assertEquals(listOf("POST devices", "POST vpn/connect"), calls)
            assertNull(memoryDevices.prepare)
            preparer.run()
            assertEquals(2, calls.size)
        }
        // The next connect deals with it, as always.
        connectError = null
        devices.clear()
        calls.clear()
        memoryDevices.newPhone()
        val repository = account().repository
        assertTrue(repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        memoryDevices.device = CoreDevice("gone", keys.pair!!.publicKey.toBase64())
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(listOf("POST vpn/connect", "POST devices", "POST vpn/connect"), calls)
    }

    @Test
    fun removingThisPhoneFromTheListEndsPreparing() = runBlocking {
        connectError = error(503, ErrorCodes.NO_SERVER_AVAILABLE)
        val repository = signedIn()
        val preparer = preparer(repository)
        preparer.run()
        assertTrue(repository.removeDevice("d1") is ApiResult.Success)
        assertNull(memoryDevices.prepare)
        elapsed += ConnectPreparer.PAUSE_MILLIS
        connectError = null
        preparer.run()
        assertTrue("no ghost", devices.isEmpty())
        assertEquals(listOf("POST devices", "POST vpn/connect", "DELETE devices/d1"), calls)
    }

    @Test
    fun removingThisPhoneWhilePrepareStartsDoesNotBringItBack() = runBlocking {
        connectError = error(503, ErrorCodes.NO_SERVER_AVAILABLE)
        val repository = signedIn()
        preparer(repository).run()
        // Prepare has seen the marker and is about to read the device when the removal finishes.
        memoryDevices.beforeGet = { assertTrue(repository.removeDevice("d1") is ApiResult.Success) }
        assertEquals(PrepareOutcome.DROPPED, repository.prepare())
        assertTrue(devices.isEmpty())
        assertEquals(1, calls.count { it == "POST devices" })
    }

    @Test
    fun removingAnotherDeviceKeepsPreparing() = runBlocking {
        val repository = signedIn()
        devices["other"] = "u1"
        assertTrue(repository.removeDevice("other") is ApiResult.Success)
        assertEquals("u1", memoryDevices.prepare)
    }

    // Connect during prepare

    @Test
    fun connectSharesARegistrationInFlight() = runBlocking {
        val repository = signedIn()
        val held = holding("POST devices")
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        held.awaitArrival()
        // The screen cancels prepare when the user taps Connect; the sent registration goes on.
        withTimeout(1_000) { preparing.cancelAndJoin() }
        val connect = async(Dispatchers.IO) { repository.vpnConfig("auto") }
        delay(50)
        held.release.countDown()
        assertTrue(connect.await() is ApiResult.Success)
        assertEquals(listOf("POST devices", "POST vpn/connect"), calls)
        assertEquals(listOf("""{"device_id":"d1"}"""), connectBodies)
        assertEquals(1, keys.replaced)
        assertNull(memoryDevices.prepare)
    }

    @Test
    fun connectDoesNotWaitForTheRestOfPrepare() = runBlocking {
        val repository = signedIn()
        val held = holding("POST vpn/connect")
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        held.awaitArrival()
        // Prepare's connect is still unanswered (and not even cancelled here).
        withTimeout(3_000) { assertTrue(repository.vpnConfig("auto") is ApiResult.Success) }
        assertTrue(preparing.isActive)
        held.release.countDown()
        preparing.join()
        assertEquals(1, calls.count { it == "POST devices" })
        assertEquals("d1", memoryDevices.device?.id)
    }

    @Test
    fun aCancelledConnectLeavesNoUnknownDevice() = runBlocking {
        val repository = signedIn()
        val held = holding("POST devices")
        val connect = launch(Dispatchers.IO) { repository.vpnConfig("auto") }
        held.awaitArrival()
        withTimeout(1_000) { connect.cancelAndJoin() }
        held.release.countDown()
        eventually { memoryDevices.device != null }
        assertEquals(setOf(memoryDevices.device!!.id), devices.keys)
    }

    @Test
    fun aConnectCancelledBeforeTheRegistrationIsSentSendsNothing() = runBlocking {
        val slow = SlowKeys()
        val account = account()
        val repository = repository(account, slow)
        assertTrue(repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        val connect = launch(Dispatchers.IO) { repository.vpnConfig("auto") }
        slow.awaitReached()
        withTimeout(1_000) { connect.cancelAndJoin() }
        slow.gate.countDown()
        // The next connect waits for what is left of the first one.
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(listOf("POST devices", "POST vpn/connect"), calls)
        assertEquals("the second one made its own key", 2, keys.replaced)
    }

    /** Key creation that waits (a slow Keystore) until [gate] opens; quick afterwards. */
    private inner class SlowKeys : DeviceKeys {
        val gate = CountDownLatch(1)
        private val reached = CountDownLatch(1)

        suspend fun awaitReached() = withTimeout(5_000) { while (reached.count > 0) delay(5) }

        override suspend fun current(): KeyPair? = keys.current()

        override suspend fun replace(): KeyPair {
            reached.countDown()
            gate.await(10, TimeUnit.SECONDS)
            return keys.replace()
        }
    }

    private fun repository(account: TestAccount, keys: DeviceKeys) = AccountRepository(
        account.api, account.session, { DeviceIdentity("Pixel 8") }, keys, memoryDevices, ApiClientFactory.json,
    )

    // Sign-out during prepare

    @Test
    fun signOutWaitsForARegistrationInFlightAndRemovesIt() = runBlocking {
        val repository = signedIn()
        val held = holding("POST devices")
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        held.awaitArrival()
        // Through the use case, as the menu does it, with the screen's prepare still running.
        val steps = object : SignOutSteps {
            override suspend fun stopTunnel() = true
            override suspend fun endSession() = repository.signOut()
            override suspend fun deleteTunnel() = Unit
            override suspend fun forgetTunnelState() = Unit
            override suspend fun clearDeviceKey() {
                keys.pair = null
            }
            override suspend fun clearSelectedLocation() = Unit
            override suspend fun clearNetworkProfile() = Unit
        }
        val signOut = launch(Dispatchers.IO) { SignOutUseCase(steps).signOut() }
        delay(100)
        assertTrue("waits", signOut.isActive)
        held.release.countDown()
        signOut.join()
        preparing.join()
        assertEquals("prepare went no further", listOf("POST devices", "DELETE devices/d1", "POST auth/logout"), calls)
        assertTrue("no ghost on the server", devices.isEmpty())
        assertNothingLeft(repository)
        assertNull("no new key either", keys.pair)
        assertEquals(0, prepared)
    }

    @Test
    fun signOutBeforeTheRegistrationIsSentStopsIt() = runBlocking {
        val slow = SlowKeys()
        val repository = repository(account(), slow)
        assertTrue(repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        slow.awaitReached()
        val signOut = launch(Dispatchers.IO) { repository.signOut() }
        delay(100)
        slow.gate.countDown()
        signOut.join()
        preparing.join()
        assertEquals(listOf("POST auth/logout"), calls)
        assertNothingLeft(repository)
    }

    @Test
    fun signOutDuringTheConnectOfPrepareRemovesThePhone() = runBlocking {
        val repository = signedIn()
        val held = holding("POST vpn/connect")
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        held.awaitArrival()
        withTimeout(3_000) { repository.signOut() }
        assertNothingLeft(repository)
        held.release.countDown()
        preparing.join()
        assertEquals(listOf("POST devices", "POST vpn/connect", "DELETE devices/d1", "POST auth/logout"), calls)
        assertTrue(devices.isEmpty())
        assertNothingLeft(repository)
        assertEquals(0, prepared)
    }

    @Test
    fun signOutWaitsOnlyABoundedTimeAndALateAnswerIsDropped() = runBlocking {
        val repository = signedIn(account(registrationWaitMillis = 100))
        val held = holding("POST devices")
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        held.awaitArrival()
        withTimeout(3_000) { repository.signOut() }
        assertNothingLeft(repository)
        assertTrue("found by its key, although the answer has not arrived", devices.isEmpty())
        held.release.countDown()
        preparing.join()
        delay(100)
        assertNothingLeft(repository)
        assertEquals(0, prepared)
    }

    @Test
    fun aConnectInFlightDoesNotRegisterThePhoneAgainDuringSignOut() = runBlocking {
        val repository = signedIn()
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        // Reaches the Core only after sign-out has removed the phone: 404, "lost device".
        val held = holding("POST vpn/connect", afterHandling = false)
        // Not handled yet: the session is still good, so the connect does get the 404 and not a 401.
        val logout = Hold("POST auth/logout", afterHandling = false)
        val connect = async(Dispatchers.IO) { repository.vpnConfig("auto") }
        held.awaitArrival()
        hold = logout
        val signOut = launch(Dispatchers.IO) { repository.signOut() }
        logout.awaitArrival()
        held.release.countDown()
        connect.await()
        logout.release.countDown()
        signOut.join()
        assertEquals(
            listOf("POST devices", "POST vpn/connect", "DELETE devices/d1", "POST vpn/connect", "POST auth/logout"), calls,
        )
        assertTrue(devices.isEmpty())
        assertNothingLeft(repository)
    }

    @Test
    fun accountDeletionDuringPrepareLeavesNothing() = runBlocking {
        val repository = signedIn()
        val held = holding("POST devices")
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        held.awaitArrival()
        val delete = async(Dispatchers.IO) { repository.deleteAccount("password123") }
        delay(50)
        held.release.countDown()
        assertTrue(delete.await() is ApiResult.Success)
        preparing.join()
        assertEquals(listOf("POST devices", "POST profile/delete"), calls)
        assertTrue(devices.isEmpty())
        assertNothingLeft(repository)
    }

    private fun assertNothingLeft(repository: AccountRepository) {
        assertEquals(SessionState.SignedOut, repository.state.value)
        assertNull(memoryDevices.device)
        assertNull(memoryDevices.prepare)
        assertNull(memoryDevices.registering)
        assertEquals(emptyList<String>(), memoryDevices.earlier)
    }

    // Another account

    @Test
    fun aLateAnswerNeverReachesTheNextAccount() = runBlocking {
        val account = account(registrationWaitMillis = 50)
        val repository = signedIn(account)
        val held = holding("POST devices")
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        held.awaitArrival()
        repository.signOut()
        signedIn(account, "second@example.com")
        assertEquals("u2", memoryDevices.prepare)
        held.release.countDown()
        preparing.join()
        delay(100)
        assertNull("the first account's device", memoryDevices.device)
        assertEquals("u2", memoryDevices.prepare)
        // The second account registers its own.
        preparer(repository).run()
        assertEquals("u2", devices[memoryDevices.device!!.id])
        assertEquals(keys.pair!!.publicKey.toBase64(), memoryDevices.device!!.publicKey)
    }

    @Test
    fun aLateRefusalIsNotSentAgainAsTheNextAccount() = runBlocking {
        val account = account(registrationWaitMillis = 50)
        val repository = signedIn(account)
        // The Core looks at the request only after the log-out: 401.
        val held = holding("POST devices", afterHandling = false)
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        held.awaitArrival()
        repository.signOut()
        signedIn(account, "second@example.com")
        held.release.countDown()
        preparing.join()
        delay(100)
        assertEquals(listOf("GET devices", "POST auth/logout", "POST devices 401"), calls)
        assertTrue(devices.isEmpty())
        assertTrue(refreshes.isEmpty())
        assertTrue(repository.state.value is SessionState.SignedIn)
        assertFalse(memoryDevices.device != null)
    }

    @Test
    fun aRequestWaitingForAFailedRefreshIsNeverSentAlsoNotAsTheNextAccount() = runBlocking {
        val store = MemoryTokenStore()
        signedIn(account(store))
        // A new process: no access token yet, and the refresh cannot answer now.
        val account = account(store, registrationWaitMillis = 50)
        val repository = account.repository
        repository.restore()
        refreshDown = true
        val held = holding("POST auth/refresh", afterHandling = false)
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        held.awaitArrival()
        val signOut = launch(Dispatchers.IO) { repository.signOut() }
        delay(100)
        held.release.countDown()
        signOut.join()
        signedIn(account, "second@example.com")
        preparing.join()
        delay(100)
        assertEquals("nothing of the first account without a token", emptyList<String>(), calls.filter { it.startsWith("POST devices") })
        assertTrue(devices.isEmpty())
        assertTrue(repository.state.value is SessionState.SignedIn)
    }

    /** The refresh token is refused: signed out without [AccountRepository.signOut]. */
    private suspend fun expire(repository: AccountRepository) {
        sessions.clear()
        assertTrue(repository.subscription() is ApiResult.Failure)
        assertEquals(SessionState.SignedOut, repository.state.value)
    }

    @Test
    fun anExpiredSessionsRegistrationNeverReachesTheNextAccount() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        val held = holding("POST devices")
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        held.awaitArrival()
        expire(repository)
        signedIn(account, "second@example.com")
        held.release.countDown()
        preparing.join()
        assertNull(memoryDevices.device)
        assertNull(memoryDevices.registering)
        assertEquals("u2", memoryDevices.prepare)
        assertEquals(0, prepared)
    }

    @Test
    fun theNextAccountDoesNotWaitForAHangingRegistration() = runBlocking {
        val account = account(registrationWaitMillis = 50)
        val repository = signedIn(account)
        val held = holding("POST devices")
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        held.awaitArrival()
        repository.signOut()
        signedIn(account, "second@example.com")
        withTimeout(3_000) { assertTrue(repository.vpnConfig("auto") is ApiResult.Success) }
        val mine = memoryDevices.device
        assertEquals("u2", devices[mine!!.id])
        held.release.countDown()
        preparing.join()
        assertEquals("untouched by the late answer", mine, memoryDevices.device)
        assertEquals(keys.pair!!.publicKey.toBase64(), mine.publicKey)
    }

    @Test
    fun aLateLostDeviceOfTheLastAccountKeepsTheNextOnes() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        devices.clear() // removed in the dashboard: the next connect is answered with 404
        val held = holding("POST vpn/connect")
        val connect = async(Dispatchers.IO) { repository.vpnConfig("auto") }
        held.awaitArrival()
        repository.signOut()
        signedIn(account, "second@example.com")
        memoryDevices.device = CoreDevice("second", "key")
        held.release.countDown()
        assertEquals(ErrorCodes.NOT_SIGNED_IN, (connect.await() as ApiResult.Failure).code)
        assertEquals("second", memoryDevices.device?.id)
        assertEquals("u2", memoryDevices.prepare)
    }

    @Test
    fun aLateSuccessOfTheLastAccountLeavesTheNextOneToPrepare() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        val held = holding("POST vpn/connect")
        val connect = async(Dispatchers.IO) { repository.vpnConfig("auto") }
        held.awaitArrival()
        repository.signOut()
        signedIn(account, "second@example.com")
        held.release.countDown()
        connect.await()
        assertEquals("u2", memoryDevices.prepare)
    }

    // Signing in again after a session that ended without sign-out

    @Test
    fun theSameAccountAgainKeepsThePhonesDevice() = runBlocking {
        deviceLimit = 1
        val account = account()
        val repository = signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        val before = memoryDevices.device
        expire(repository)
        calls.clear()
        signedIn(account)
        assertNull("not taken over before the Core says it is this account's", memoryDevices.device)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(listOf("GET devices", "POST vpn/connect"), calls)
        assertEquals(before, memoryDevices.device)
        assertEquals(1, keys.replaced)
        assertEquals(1, devices.size)
        assertEquals(emptyList<String>(), memoryDevices.earlier)
        calls.clear()
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals("looked up once", listOf("POST vpn/connect"), calls)
    }

    @Test
    fun prepareFindsThePhonesDeviceToo() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        preparer(repository).run()
        expire(repository)
        calls.clear()
        signedIn(account)
        preparer(repository).run()
        assertEquals(listOf("GET devices", "POST vpn/connect"), calls)
        assertEquals(setOf("d1"), devices.keys)
        assertEquals(2, prepared)
    }

    @Test
    fun severalSignInsWithoutAConnectStillFindIt() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        expire(repository)
        signedIn(account, "second@example.com")
        expire(repository)
        signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(setOf("d1"), devices.keys)
        assertEquals(1, keys.replaced)
    }

    @Test
    fun aDeviceRemovedInTheMeantimeIsRegisteredWithANewKey() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        expire(repository)
        devices.clear()
        calls.clear()
        signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(listOf("GET devices", "POST devices", "POST vpn/connect"), calls)
        assertEquals(2, keys.replaced)
        assertEquals(setOf("d2"), devices.keys)
    }

    @Test
    fun anotherAccountGetsNothingOfTheFirstOne() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        val first = memoryDevices.device!!
        expire(repository)
        val bodies = mutableListOf<String>()
        val original = server.dispatcher
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                synchronized(bodies) { bodies += request.path + request.body.clone().readUtf8() }
                return original.dispatch(request)
            }
        }
        signedIn(account, "second@example.com")
        assertNull(memoryDevices.device)
        assertTrue((repository.devices() as ApiResult.Success).value.isEmpty())
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertNotEquals(first.publicKey, memoryDevices.device!!.publicKey)
        assertEquals("u2", devices[memoryDevices.device!!.id])
        assertEquals("the first account's device cannot be removed by this one", "u1", devices[first.id])
        assertFalse("its key and id are not sent", bodies.any { first.publicKey in it || "\"${first.id}\"" in it || it.endsWith("/${first.id}") })
    }

    @Test
    fun whenTheListCannotBeReadNothingChanges() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        val key = memoryDevices.device!!.publicKey
        expire(repository)
        signedIn(account)
        listError = error(503, "internal_error")
        assertTrue(repository.vpnConfig("auto") is ApiResult.Failure)
        assertEquals(1, keys.replaced)
        assertEquals(listOf(key), memoryDevices.earlier)
        assertEquals(1, devices.size)
        listError = null
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(key, memoryDevices.device!!.publicKey)
        assertEquals(1, devices.size)
    }

    @Test
    fun signOutBeforeTheFirstConnectRemovesTheEarlierDevice() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        expire(repository)
        signedIn(account)
        calls.clear()
        repository.signOut()
        assertEquals(listOf("GET devices", "DELETE devices/d1", "POST auth/logout"), calls)
        assertTrue(devices.isEmpty())
        assertNothingLeft(repository)
    }

    @Test
    fun aLostKeyDoesNotLeaveItsDeviceBehind() = runBlocking {
        deviceLimit = 1
        val account = account()
        val repository = signedIn(account)
        for (signInAgain in listOf(true, false)) {
            assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
            val old = devices.keys.single()
            if (signInAgain) {
                expire(repository)
                signedIn(account)
            }
            keys.pair = null // the Keystore lost its key for good
            calls.clear()
            assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
            assertEquals(listOf("GET devices", "DELETE devices/$old", "POST devices", "POST vpn/connect"), calls)
            assertEquals(1, devices.size)
        }
    }

    @Test
    fun aCardSignsThePhoneInAgainWithTheSameDevice() = runBlocking {
        deviceLimit = 1
        val account = account()
        val repository = account.repository
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        val before = memoryDevices.device
        expire(repository)
        calls.clear()
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        assertEquals("the phone is known: nothing is registered", """{"code":"400000000003"}""", activations.last())
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(listOf("GET devices", "POST vpn/connect"), calls)
        assertEquals(before, memoryDevices.device)
        assertEquals(1, keys.replaced)
        assertEquals(1, devices.size)
    }

    @Test
    fun aCardOfAnotherAccountRegistersANewKey() = runBlocking {
        val repository = account().repository
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        val first = memoryDevices.device!!
        expire(repository)
        assertTrue(repository.signInWithCard("4000 0000 0016") is ApiResult.Success)
        assertFalse(first.publicKey in activations.last())
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertNotEquals(first.publicKey, memoryDevices.device!!.publicKey)
        assertEquals("u2", devices[memoryDevices.device!!.id])
    }

    @Test
    fun aCardWhoseAnswerWasLostDoesNotUseUpTwoSlots() = runBlocking {
        deviceLimit = 1
        val repository = account().repository
        activationLost = true
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.NetworkError)
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(setOf("d1"), devices.keys)
        assertEquals("d1", memoryDevices.device?.id)
        assertEquals(1, keys.replaced)
    }

    @Test
    fun aRefusedCardLeavesNoTrace() = runBlocking {
        val repository = account().repository
        activateError = error(422, ErrorCodes.INVALID_CARD)
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.Failure)
        assertNull(memoryDevices.registering)
        activateError = null
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        assertEquals("registered with the sign-in, as always", "d1", memoryDevices.device?.id)
    }

    @Test
    fun aRefusedCardKeepsThePhonesKey() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        val pair = keys.pair
        expire(repository)
        activateError = error(422, ErrorCodes.INVALID_CARD)
        assertEquals(ErrorCodes.INVALID_CARD, (repository.signInWithCard("4000 0000 0003") as ApiResult.Failure).code)
        assertEquals(pair, keys.pair)
        signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(1, devices.size)
    }

    // Signing in again after a log-out that could not remove the phone

    /** Log out as the menu does it: the key pair goes too. */
    private suspend fun logOut(repository: AccountRepository) {
        repository.signOut()
        keys.pair = null
    }

    @Test
    fun aPhoneThatLogOutCouldNotRemoveIsReplacedAtTheNextSignIn() = runBlocking {
        deviceLimit = 1
        val account = account()
        for (failure in listOf(
            error(503, "internal_error"),
            error(429, ErrorCodes.RATE_LIMITED),
            MockResponse().setResponseCode(502).setBody("<html>"),
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
        )) {
            memoryDevices.clear()
            devices.clear()
            val repository = signedIn(account)
            assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
            val old = memoryDevices.device!!
            deleteError = failure
            logOut(repository)
            assertEquals(SessionState.SignedOut, repository.state.value)
            assertNull(memoryDevices.device)
            assertEquals("still on the account", listOf(old.publicKey), memoryDevices.earlier)
            deleteError = null
            signedIn(account)
            calls.clear()
            assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
            assertEquals(listOf("GET devices", "DELETE devices/${old.id}", "POST devices", "POST vpn/connect"), calls)
            assertEquals(setOf(memoryDevices.device!!.id), devices.keys)
            assertEquals(emptyList<String>(), memoryDevices.earlier)
        }
    }

    @Test
    fun aPhoneThatLogOutCouldNotRemoveIsReplacedWithACardToo() = runBlocking {
        deviceLimit = 1
        val repository = account().repository
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        deleteError = error(503, "internal_error")
        logOut(repository)
        deleteError = null
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(setOf("d2"), devices.keys)
        assertEquals("d2", memoryDevices.device?.id)
    }

    @Test
    fun aPhoneThatIsGoneAtLogOutIsForgotten() = runBlocking {
        val repository = signedIn()
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        devices.clear() // removed in the dashboard: 404
        logOut(repository)
        assertNothingLeft(repository)
    }

    @Test
    fun logOutKeepsTheKeyWhenTheCoreCannotSayWhetherThePhoneIsThere() = runBlocking {
        deviceLimit = 1
        val account = account()
        val repository = signedIn(account)
        lost = Lost.AFTER_HANDLING
        assertTrue(repository.vpnConfig("auto") is ApiResult.NetworkError)
        val key = memoryDevices.registering
        listError = error(503, "internal_error")
        logOut(repository)
        assertEquals(listOf(key), memoryDevices.earlier)
        assertNull(memoryDevices.registering)
        listError = null
        signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(setOf("d2"), devices.keys)
    }

    @Test
    fun logOutKeepsTheKeyWhenTheListTakesTooLong() = runBlocking {
        val account = account(registrationWaitMillis = 100)
        val repository = signedIn(account)
        lost = Lost.AFTER_HANDLING
        repository.vpnConfig("auto")
        val key = memoryDevices.registering
        val held = holding("GET devices")
        withTimeout(3_000) { logOut(repository) }
        held.release.countDown()
        assertEquals(listOf(key), memoryDevices.earlier)
    }

    @Test
    fun logOutKeepsTheKeyWhenTheSessionCannotBeRead() = runBlocking {
        deviceLimit = 1
        assertTrue(signedIn().vpnConfig("auto") is ApiResult.Success)
        val key = memoryDevices.device!!.publicKey
        val unreadable = object : TokenStore {
            val memory = MemoryTokenStore()
            var broken = true
            override suspend fun load(): StoredSession? =
                if (broken) throw SecretUnavailableException(null) else memory.load()
            override suspend fun save(session: StoredSession) = memory.save(session)
            override suspend fun clear() = memory.clear()
        }
        val account = account(unreadable)
        account.repository.restoreIfNeeded()
        logOut(account.repository)
        assertEquals(SessionState.SignedOut, account.repository.state.value)
        assertEquals(listOf(key), memoryDevices.earlier)
        signedIn(account)
        assertTrue(account.repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(setOf("d2"), devices.keys)
    }

    @Test
    fun logOutOfASessionThatHasEndedKeepsTheKey() = runBlocking {
        val repository = signedIn()
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        val key = memoryDevices.device!!.publicKey
        expire(repository)
        logOut(repository)
        assertEquals("nobody removed it", listOf(key), memoryDevices.earlier)
        logOut(repository)
        assertEquals(listOf(key), memoryDevices.earlier)
    }

    @Test
    fun anotherAccountAfterSuchALogOutGetsNothingOfTheFirstOne() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        val old = memoryDevices.device!!
        deleteError = error(503, "internal_error")
        logOut(repository)
        deleteError = null
        calls.clear()
        signedIn(account, "second@example.com")
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals("only the look at its own list more", listOf("GET devices", "POST devices", "POST vpn/connect"), calls)
        assertNotEquals(old.publicKey, memoryDevices.device!!.publicKey)
        assertEquals(mapOf(old.id to "u1", memoryDevices.device!!.id to "u2"), devices.toMap())
        assertEquals("for the first account's next sign-in", listOf(old.publicKey), memoryDevices.earlier)
    }

    @Test
    fun deletingTheAccountKeepsNothing() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        deleteError = error(503, "internal_error")
        logOut(repository)
        signedIn(account)
        assertTrue(memoryDevices.earlier.isNotEmpty())
        assertTrue(repository.deleteAccount("password123") is ApiResult.Success)
        assertNothingLeft(repository)
    }

    @Test
    fun theKeptKeyIsNoDeadEnd() = runBlocking {
        val account = account()
        val repository = signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        deleteError = error(503, "internal_error")
        logOut(repository)
        signedIn(account)
        // The Core cannot answer the look or the removal: a passing error, and the next try goes on.
        for (passing in listOf(error(503, "internal_error"), error(429, ErrorCodes.RATE_LIMITED))) {
            listError = passing
            assertEquals(ConnectRoute.RETRY, ConnectErrorRouting.route(repository.vpnConfig("auto"), true, false))
            listError = null
            deleteError = passing
            assertEquals(ConnectRoute.RETRY, ConnectErrorRouting.route(repository.vpnConfig("auto"), true, false))
            assertTrue(memoryDevices.earlier.isNotEmpty())
        }
        // The Core refuses the removal for good: the phone connects anyway, and a later session tries again.
        val left = memoryDevices.earlier
        deleteError = error(403, ErrorCodes.FORBIDDEN)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(left, memoryDevices.earlier)
        logOut(repository)
        deleteError = null
        signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals("both are gone", setOf(memoryDevices.device!!.id), devices.keys)
        assertEquals(emptyList<String>(), memoryDevices.earlier)
    }

    // Several accounts on one phone

    /** Signs in as u1 or u2, by e-mail or by card. */
    private suspend fun signInAs(repository: AccountRepository, user: String, card: Boolean) {
        val result = when {
            card -> repository.signInWithCard(if (user == "u1") "4000 0000 0003" else "4000 0000 0016")
            else -> repository.signIn(if (user == "u1") "rahim@example.com" else "second@example.com", "password123")
        }
        assertTrue(result is ApiResult.Success)
    }

    private fun devicesOf(user: String) = devices.filterValues { it == user }.keys

    /** Signed in as [user] on a phone that is registered there; the session then ends without sign-out. */
    private suspend fun leftBehind(repository: AccountRepository, user: String, card: Boolean = false): CoreDevice {
        signInAs(repository, user, card)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        return memoryDevices.device!!.also { expire(repository) }
    }

    @Test
    fun anAccountFindsItsDeviceAfterAnotherOneUsedThePhone() = runBlocking {
        deviceLimit = 1
        for (firstCard in listOf(false, true)) for (otherCard in listOf(false, true)) for (otherLogsOut in listOf(true, false)) {
            val case = "first by card $firstCard, other by card $otherCard, other logs out $otherLogsOut"
            memoryDevices.newPhone()
            devices.clear()
            keys.pair = null
            val repository = account().repository
            leftBehind(repository, "u1", firstCard)
            signInAs(repository, "u2", otherCard)
            assertTrue(case, repository.vpnConfig("auto") is ApiResult.Success)
            if (otherLogsOut) logOut(repository) else expire(repository)

            signInAs(repository, "u1", firstCard)
            calls.clear()
            assertTrue(case, repository.vpnConfig("auto") is ApiResult.Success)
            assertEquals(case, setOf(memoryDevices.device!!.id), devicesOf("u1"))
            assertEquals("one look for all keys", 1, calls.count { it == "GET devices" })
            calls.clear()
            assertTrue(case, repository.vpnConfig("auto") is ApiResult.Success)
            assertEquals("none once the phone is registered", listOf("POST vpn/connect"), calls)

            // The other one too, whether or not its device was left behind.
            expire(repository)
            signInAs(repository, "u2", otherCard)
            assertTrue(case, repository.vpnConfig("auto") is ApiResult.Success)
            assertEquals(case, setOf(memoryDevices.device!!.id), devicesOf("u2"))
        }
    }

    @Test
    fun twoLogOutsThatRemovedNothingAreBothMadeUpFor() = runBlocking {
        deviceLimit = 1
        for (order in listOf(listOf("u1", "u2"), listOf("u2", "u1"))) {
            memoryDevices.newPhone()
            devices.clear()
            val repository = account().repository
            for (user in listOf("u1", "u2")) {
                signInAs(repository, user, card = false)
                assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
                deleteError = error(503, "internal_error")
                logOut(repository)
                deleteError = null
            }
            for (user in order) {
                signInAs(repository, user, card = false)
                assertTrue("$order: $user", repository.vpnConfig("auto") is ApiResult.Success)
                logOut(repository)
            }
            assertTrue("$order", devices.isEmpty())
        }
    }

    @Test
    fun anErrorPageInsteadOfTheRemovalIsNotTheCoresRefusal() = runBlocking {
        deviceLimit = 1
        val account = account()
        val repository = signedIn(account)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        deleteError = error(503, "internal_error")
        logOut(repository)
        signedIn(account)
        deleteError = MockResponse().setResponseCode(403).setBody("<html>")
        val left = memoryDevices.earlier
        calls.clear()
        assertTrue(repository.vpnConfig("auto") is ApiResult.UnexpectedResponse)
        assertEquals(left, memoryDevices.earlier)
        assertEquals("nothing registered beside it", listOf("GET devices", "DELETE devices/d1"), calls)
        deleteError = null
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(setOf(memoryDevices.device!!.id), devices.keys)
    }

    /** Puts a device of [user] on the Core that this phone registered in an earlier session. */
    private fun earlierDevice(user: String, publicKey: String): String {
        val id = newDevice(user)
        publicKeys[id] = publicKey
        memoryDevices.earlier += publicKey
        return id
    }

    @Test
    fun ofSeveralDevicesTheOneWithThePhonesKeyIsUsedAndTheOthersRemoved() = runBlocking {
        val repository = account().repository
        val own = leftBehind(repository, "u1")
        val old = earlierDevice("u1", "old-1")
        val others = earlierDevice("u2", "other")
        val removedElsewhere = earlierDevice("u1", "old-2")
        val notNow = earlierDevice("u1", "old-3")
        devices.remove(removedElsewhere)
        signInAs(repository, "u1", card = true)
        calls.clear()
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(listOf("GET devices", "DELETE devices/$old", "DELETE devices/$notNow", "POST vpn/connect"), calls)
        assertEquals(own, memoryDevices.device)
        assertEquals(mapOf(own.id to "u1", others to "u2"), devices.toMap())
        assertEquals("the Core cannot say whose the second is", listOf("other", "old-2"), memoryDevices.earlier)
    }

    @Test
    fun aFailedRemovalDoesNotKeepAPhoneThatHasItsDeviceFromConnecting() = runBlocking {
        val repository = account().repository
        val own = leftBehind(repository, "u1")
        earlierDevice("u1", "old")
        signInAs(repository, "u1", card = false)
        deleteError = error(503, "internal_error")
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(own, memoryDevices.device)
        assertEquals("for the next session", listOf("old"), memoryDevices.earlier)
        calls.clear()
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(listOf("POST vpn/connect"), calls)
    }

    @Test
    fun aRemovalThatFailsHalfwayGoesOnWithTheRest() = runBlocking {
        val repository = signedIn()
        val first = earlierDevice("u1", "old-1")
        val second = earlierDevice("u1", "old-2")
        val held = holding("DELETE devices/$second", afterHandling = false)
        val connect = async(Dispatchers.IO) { repository.vpnConfig("auto") }
        held.awaitArrival()
        deleteError = error(503, "internal_error")
        held.release.countDown()
        assertTrue(connect.await() is ApiResult.Failure)
        assertEquals("only what is still there", listOf("old-2"), memoryDevices.earlier)
        assertFalse(first in devices)
        deleteError = null
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(setOf(memoryDevices.device!!.id), devices.keys)
    }

    @Test
    fun aLostAnswerIsFoundWhileOtherAccountsKeysAreKept() = runBlocking {
        deviceLimit = 1
        val repository = signedIn()
        earlierDevice("u2", "other")
        lost = Lost.AFTER_HANDLING
        assertTrue(repository.vpnConfig("auto") is ApiResult.NetworkError)
        calls.clear()
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(listOf("GET devices", "POST vpn/connect"), calls)
        assertEquals(1, keys.replaced)
        assertEquals(listOf("other"), memoryDevices.earlier)
    }

    @Test
    fun signOutRemovesThisAccountsEarlierDevicesOnly() = runBlocking {
        val repository = signedIn()
        val old = earlierDevice("u1", "old")
        val others = earlierDevice("u2", "other")
        calls.clear()
        repository.signOut()
        assertEquals(listOf("GET devices", "DELETE devices/$old", "POST auth/logout"), calls)
        assertEquals(setOf(others), devices.keys)
        assertEquals(listOf("other"), memoryDevices.earlier)
    }

    @Test
    fun signOutWithoutAnAnswerKeepsAllKeysAndDoesNotWaitForEachOne() = runBlocking {
        val repository = signedIn()
        val old = earlierDevice("u1", "old")
        lost = Lost.AFTER_HANDLING
        listOf("old-2", "old-3").forEach { earlierDevice("u1", it) }
        deleteError = error(403, ErrorCodes.FORBIDDEN) // lets the registration go ahead
        assertTrue(repository.vpnConfig("auto") is ApiResult.NetworkError)
        val own = memoryDevices.registering!!
        deleteError = error(503, "internal_error")
        calls.clear()
        repository.signOut()
        assertEquals(listOf("GET devices", "DELETE devices/$old", "POST auth/logout"), calls)
        assertEquals(listOf(own, "old", "old-2", "old-3"), memoryDevices.earlier)
    }

    @Test
    fun deletingTheAccountForgetsItsKeysOnly() = runBlocking {
        val repository = signedIn()
        earlierDevice("u1", "old")
        earlierDevice("u2", "other")
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        memoryDevices.earlier += "old-2"
        publicKeys[newDevice("u1")] = "old-2"
        assertTrue(repository.deleteAccount("password123") is ApiResult.Success)
        assertEquals(listOf("other"), memoryDevices.earlier)
        assertNull(memoryDevices.device)
    }

    @Test
    fun anAccountThatIsNotDeletedKeepsItsKeys() = runBlocking {
        val repository = signedIn()
        earlierDevice("u1", "old")
        val original = server.dispatcher
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path!!.endsWith("/profile/delete")) error(403, "invalid_password") else original.dispatch(request)
        }
        assertTrue(repository.deleteAccount("wrong") is ApiResult.Failure)
        assertEquals(listOf("old"), memoryDevices.earlier)
    }

    @Test
    fun theEarlierKeysAreNeverSentOrLogged() = runBlocking {
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val original = server.dispatcher
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                sent += "${request.path} ${request.headers} ${request.body.clone().readUtf8()}"
                return original.dispatch(request)
            }
        }
        val repository = account().repository
        val first = leftBehind(repository, "u1")
        sent.clear()
        for (card in listOf(false, true)) leftBehind(repository, "u2", card)
        signInAs(repository, "u2", card = true)
        repository.signOut()
        signInAs(repository, "u2", card = false)
        assertTrue(repository.deleteAccount("password123") is ApiResult.Success)
        assertEquals(listOf(first.publicKey), memoryDevices.earlier)
        assertFalse(sent.any { first.publicKey in it })
        assertFalse(logs.any { first.publicKey in it })
    }

    // The Keystore does not answer now

    private fun realKeys(box: TroubledBox): DeviceKeyStore {
        val dataStore = PreferenceDataStoreFactory.create(scope = storeScope) { folder.root.resolve("account.preferences_pb") }
        return DeviceKeyStore(dataStore, box, sleep = { })
    }

    @Test
    fun aBusyKeystoreFailsTheConnectAndChangesNothing() = runBlocking {
        deviceLimit = 1
        val box = TroubledBox()
        val real = realKeys(box)
        val repository = repository(account(), real)
        assertTrue(repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        val before = memoryDevices.device
        calls.clear()
        box.failures = Int.MAX_VALUE
        val result = repository.vpnConfig("auto")
        assertEquals("shown as a passing error with Retry", ConnectRoute.RETRY, ConnectErrorRouting.route(result, true, false))
        assertTrue(result is ApiResult.UnexpectedResponse)
        assertTrue(calls.isEmpty())
        assertEquals(before, memoryDevices.device)
        box.failures = 0
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(listOf("POST vpn/connect"), calls)
        assertEquals("the same device and key", before, memoryDevices.device)
        assertEquals(before!!.publicKey, real.current()!!.publicKey.toBase64())
        assertEquals(1, devices.size)
    }

    @Test
    fun aBusyKeystoreAtTheFirstConnectRegistersNothing() = runBlocking {
        val box = TroubledBox()
        val repository = repository(account(), realKeys(box))
        assertTrue(repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        box.sealFails = true
        assertTrue(repository.vpnConfig("auto") is ApiResult.UnexpectedResponse)
        assertTrue(calls.isEmpty())
        box.sealFails = false
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(1, devices.size)
    }

    @Test
    fun aCardSignInWorksWhileTheKeystoreDoesNot() = runBlocking {
        val box = TroubledBox()
        box.sealFails = true
        val repository = repository(account(), realKeys(box))
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        box.sealFails = false
        assertTrue(repository.vpnConfig("auto") is ApiResult.Success)
        assertEquals(1, devices.size)
    }

    // Polling

    @Test
    fun aConnectPollsQuicklyFirstForThirtySecondsInAll() = runBlocking {
        val waits = mutableListOf<Long>()
        val polling = object : Dispatcher() {
            val original = server.dispatcher
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path!!.endsWith("/vpn/connect") || "/vpn/connections/" in request.path!! ->
                    json(200, data(connectionJson("c1", active = false)))
                else -> original.dispatch(request)
            }
        }
        server.dispatcher = polling
        val account = TestAccount(
            baseUrl(), keys = keys, devices = memoryDevices,
            pollIntervalMillis = AccountRepository.POLL_INTERVAL_MILLIS,
            pollTimeoutMillis = AccountRepository.POLL_TIMEOUT_MILLIS,
            sleep = { waits += it },
        )
        val result = signedIn(account).vpnConfig("auto")
        assertEquals(ErrorCodes.CONNECTION_NOT_READY, (result as ApiResult.Failure).code)
        assertEquals(List(5) { 300L } + List(28) { 1_000L } + 500L, waits)
        assertEquals(30_000L, waits.sum())
        assertEquals("a connect that did not succeed leaves the marker", "u1", memoryDevices.prepare)
    }
}
