/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.account.session.StoredSession
import org.amnezia.awg.accountui.SignOutSteps
import org.amnezia.awg.accountui.SignOutUseCase
import org.amnezia.awg.crypto.KeyPair
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * "Prepare at sign-in" ([AccountRepository.prepare], [ConnectPreparer]) against a small Core with
 * accounts, sessions and devices, above all what is left on the server and on the phone when
 * connects, sign-out or another account get in the way.
 */
class PrepareConnectTest {
    private val server = MockWebServer()

    /** The requests after sign-in, `METHOD path`. */
    private val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val connectBodies: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val refreshes: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Device id to account, as the Core has them. */
    private val devices: MutableMap<String, String> = Collections.synchronizedMap(linkedMapOf())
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
    private var connectError: MockResponse? = null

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

    private fun Hold.await() {
        arrived.countDown()
        release.await(10, TimeUnit.SECONDS)
    }

    @After
    fun stop() {
        hold?.release?.countDown()
        server.shutdown()
    }

    private fun handle(call: String, request: RecordedRequest): MockResponse {
        val body = request.body.readUtf8()
        if (call == "POST auth/login") {
            val user = if ("second@" in body) "u2" else "u1"
            return json(200, loginJson(newSession(user), "r-$user"))
        }
        if (call == "POST cards/activate") {
            val id = newDevice("u1")
            return json(201, data("""{"tokens":${tokensJson(newSession("u1"), "r-u1")},"device":${deviceJson(id)},"subscription":null,"rebound":false}"""))
        }
        if (call == "POST auth/refresh") {
            refreshes += body
            return error(400, ErrorCodes.INVALID_TOKEN)
        }
        val token = request.getHeader("Authorization")?.removePrefix("Bearer ")
        if (token == null || token !in sessions) return error(401, ErrorCodes.UNAUTHENTICATED).also { calls += "$call 401" }
        val user = token.substringBefore('-')
        if (call == "GET profile") return json(200, profileJson().replace("\"u1\"", "\"$user\""))
        calls += call
        return when {
            call == "POST devices" -> registerError ?: json(201, data(deviceJson(newDevice(user))))
            call.startsWith("DELETE devices/") ->
                if (devices.remove(call.substringAfterLast('/')) != null) noContent() else error(404, ErrorCodes.NOT_FOUND)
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

    private fun newSession(user: String) = "$user-${nextSession++}".also { sessions += it }

    private fun newDevice(user: String) = "d${nextDevice++}".also { devices[it] = user }

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun error(code: Int, errorCode: String) =
        json(code, """{"error":{"code":"$errorCode","message":"x","request_id":"r","details":null}}""")

    private fun noContent() = MockResponse().setResponseCode(204)

    private fun account(store: MemoryTokenStore = MemoryTokenStore(), registrationWaitMillis: Long = 5_000) = TestAccount(
        server.url("/").toString(), store, keys = keys, devices = memoryDevices,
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
    fun theDeviceLimitPausesForFifteenMinutes() = runBlocking {
        registerError = error(409, ErrorCodes.DEVICE_LIMIT_REACHED)
        val repository = signedIn()
        val preparer = preparer(repository)
        preparer.run()
        assertEquals(listOf("POST devices"), calls)
        assertEquals("u1", memoryDevices.prepare)
        assertEquals(0, prepared)
        elapsed += ConnectPreparer.PAUSE_MILLIS - 1
        preparer.run()
        assertEquals(1, calls.size)
        // The user's own connect is not held back.
        assertEquals(ErrorCodes.DEVICE_LIMIT_REACHED, (repository.vpnConfig("auto") as ApiResult.Failure).code)
        registerError = null
        elapsed += 1
        preparer.run()
        assertEquals(1, prepared)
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
        val gate = CountDownLatch(1)
        val reached = CountDownLatch(1)
        val slowKeys = object : DeviceKeys {
            override suspend fun current(): KeyPair? = null
            override suspend fun replace(): KeyPair {
                reached.countDown()
                gate.await(10, TimeUnit.SECONDS)
                return keys.replace()
            }
        }
        val account = account()
        val repository = AccountRepository(
            account.api, account.session, { DeviceIdentity("Pixel 8") }, slowKeys, memoryDevices,
            org.amnezia.awg.account.api.ApiClientFactory.json,
        )
        assertTrue(repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        val preparing = launch(Dispatchers.IO) { preparer(repository).run() }
        assertTrue(reached.await(5, TimeUnit.SECONDS))
        val signOut = launch(Dispatchers.IO) { repository.signOut() }
        delay(100)
        gate.countDown()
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
        val logout = Hold("POST auth/logout")
        val connect = async(Dispatchers.IO) { repository.vpnConfig("auto") }
        held.awaitArrival()
        hold = logout
        val signOut = launch(Dispatchers.IO) { repository.signOut() }
        logout.awaitArrival()
        held.release.countDown()
        connect.await()
        logout.release.countDown()
        signOut.join()
        assertEquals("one registration only", 1, calls.count { it.startsWith("POST devices") })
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
        assertEquals(listOf("POST auth/logout", "POST devices 401"), calls)
        assertTrue(devices.isEmpty())
        assertTrue(refreshes.isEmpty())
        assertTrue(repository.state.value is SessionState.SignedIn)
        assertFalse(memoryDevices.device != null)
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
            server.url("/").toString(), keys = keys, devices = memoryDevices,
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
