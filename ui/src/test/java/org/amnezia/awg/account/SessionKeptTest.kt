/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.api.TokenPairDto
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.account.session.StoredSession
import org.amnezia.awg.account.session.TokenStore
import org.amnezia.awg.vpn.ConnectErrorRouting
import org.amnezia.awg.vpn.ConnectRoute
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * The user stays signed in unless the Core itself says that the session is over
 * (`400 invalid_token` on `POST /auth/refresh`), and the stored refresh token is always the
 * current one.
 */
class SessionKeptTest {
    private val server = MockWebServer()
    private val refreshBodies: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val refreshSequence: MutableList<Int> = Collections.synchronizedList(mutableListOf())

    /** `Authorization` of every request that is not a refresh; null when it was sent without a token. */
    private val sentTokens: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    private val sentSequence: MutableList<Int> = Collections.synchronizedList(mutableListOf())

    /** What `POST /auth/refresh` answers. */
    @Volatile
    private var refresh: () -> MockResponse = { json(200, tokenPairJson("a2", "r2")) }

    /** The only access token the Core takes. */
    @Volatile
    private var goodToken = "a2"

    /** The monotonic clock of the accounts. */
    @Volatile
    private var elapsed = 1_000_000L

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/v1/auth/refresh") {
                    refreshSequence += request.sequenceNumber
                    refreshBodies += request.body.readUtf8()
                    return refresh()
                }
                if (request.path == "/api/v1/auth/login") return json(200, loginJson("b1", "s1"))
                sentSequence += request.sequenceNumber
                val token = request.getHeader("Authorization").also { sentTokens += it }
                return when {
                    token != "Bearer $goodToken" -> error(401, ErrorCodes.UNAUTHENTICATED)
                    request.path == "/api/v1/profile" -> json(200, profileJson(name = "Rahim"))
                    request.path == "/api/v1/auth/logout" -> MockResponse().setResponseCode(204)
                    else -> json(200, SUBSCRIPTION_JSON)
                }
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After
    fun stop() = server.shutdown()

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun error(code: Int, errorCode: String) =
        json(code, """{"error":{"code":"$errorCode","message":"x","request_id":"r","details":null}}""")

    private fun html(code: Int) = MockResponse().setResponseCode(code)
        .setHeader("Content-Type", "text/html").setBody("<html><body>Attention Required!</body></html>")

    private fun lost() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    private fun account(store: TokenStore, client: OkHttpClient.Builder.() -> Unit = {}) =
        TestAccount(server.url("/").newBuilder().host("127.0.0.1").build().toString(), store, client = client, elapsedClock = { elapsed })

    /** After an app restart: a stored session, no access token. */
    private suspend fun restored(store: TokenStore, client: OkHttpClient.Builder.() -> Unit = {}) =
        account(store, client).also { it.repository.restore() }

    /** With the access token a1, which the Core does not take any more. */
    private suspend fun expired(store: TokenStore, client: OkHttpClient.Builder.() -> Unit = {}) =
        account(store, client).also { it.session.start(pair("a1", "r1"), USER) }

    private fun pair(access: String, refresh: String) =
        ApiClientFactory.json.decodeFromString(TokenPairDto.serializer(), tokensJson(access, refresh))

    private fun assertKept(what: String, account: TestAccount, store: MemoryTokenStore) {
        assertEquals(what, SessionState.SignedIn(USER), account.session.state.value)
        assertEquals(what, "r1", store.stored?.refreshToken)
        assertEquals(what, "r1", account.session.refreshToken())
    }

    // Only the Core's own answer ends the session

    /** Answers that say nothing about the session: from a proxy in front of the Core, or trouble. */
    private val passing: Map<String, () -> MockResponse> = mapOf(
        "HTML 400" to { html(400) },
        "HTML 401" to { html(401) },
        "HTML 403" to { html(403) },
        "Core-shaped 401" to { error(401, ErrorCodes.UNAUTHENTICATED) },
        "401 invalid_token" to { error(401, ErrorCodes.INVALID_TOKEN) },
        "Core-shaped 403" to { error(403, ErrorCodes.FORBIDDEN) },
        "403 invalid_token" to { error(403, ErrorCodes.INVALID_TOKEN) },
        "400 with another code" to { error(400, ErrorCodes.INVALID_REQUEST) },
        "400 without a body" to { MockResponse().setResponseCode(400) },
        "404" to { error(404, ErrorCodes.NOT_FOUND) },
        "422" to { error(422, ErrorCodes.VALIDATION_FAILED) },
        "429" to { error(429, ErrorCodes.RATE_LIMITED) },
        "503" to { MockResponse().setResponseCode(503) },
        "empty 200" to { MockResponse().setResponseCode(200) },
        "HTML 200" to { html(200) },
        "204" to { MockResponse().setResponseCode(204) },
    )

    @Test
    fun anAnswerThatIsNotTheCoresRefusalKeepsTheSessionAfterARestart() = runBlocking {
        for ((what, answer) in passing) {
            val store = MemoryTokenStore(StoredSession("r1", USER))
            val account = restored(store)
            refreshBodies.clear()
            sentTokens.clear()
            refresh = answer
            val result = account.repository.subscription()
            assertKept(what, account, store)
            assertEquals("$what: one refresh", 1, refreshBodies.size)
            assertEquals("$what: nothing sent without a token", emptyList<String?>(), sentTokens.toList())
            assertEquals("$what: a passing problem, not the network", null, (result as ApiResult.UnexpectedResponse).status)
            assertEquals(what, ConnectRoute.RETRY, ConnectErrorRouting.route(result, selectedIsAuto = true, signedOut = false))

            if (what == "429") elapsed += 60_000 // see "Not before the server allows it"
            refresh = { json(200, tokenPairJson("a2", "r2")) }
            assertTrue(what, account.repository.subscription() is ApiResult.Success)
            assertEquals(what, """{"refresh_token":"r1"}""", refreshBodies.last())
            assertEquals(what, "r2", store.stored?.refreshToken)
        }
    }

    @Test
    fun anAnswerThatIsNotTheCoresRefusalKeepsTheSessionAfterA401() = runBlocking {
        for ((what, answer) in passing) {
            val store = MemoryTokenStore()
            val account = expired(store)
            refreshBodies.clear()
            refresh = answer
            assertEquals(what, 401, (account.repository.subscription() as ApiResult.Failure).status)
            assertKept(what, account, store)
            assertEquals("$what: one refresh", 1, refreshBodies.size)
        }
    }

    @Test
    fun theCoresRefusalEndsTheSession() = runBlocking {
        refresh = { error(400, ErrorCodes.INVALID_TOKEN) }
        val restoredStore = MemoryTokenStore(StoredSession("r1", USER))
        val restored = restored(restoredStore)
        val expiredStore = MemoryTokenStore()
        val expired = expired(expiredStore)
        for ((account, store) in listOf(restored to restoredStore, expired to expiredStore)) {
            assertTrue(account.repository.subscription() is ApiResult.Failure)
            assertEquals(SessionState.SignedOut, account.session.state.value)
            assertNull(store.stored)
            assertNull(account.session.refreshToken())
        }
        assertEquals(2, refreshBodies.size)
    }

    // Lost answers

    @Test
    fun aLostRefreshAnswerKeepsTheSessionAndTheNextRequestTriesTheSameToken() = runBlocking {
        val store = MemoryTokenStore(StoredSession("r1", USER))
        val account = restored(store)
        refresh = { lost() }
        assertTrue(account.repository.subscription() is ApiResult.NetworkError)
        assertEquals("exactly one refresh", 1, refreshBodies.size)
        assertEquals("nothing sent without a token", emptyList<String?>(), sentTokens.toList())
        assertKept("lost answer", account, store)

        refresh = { json(200, tokenPairJson("a2", "r2")) }
        assertTrue(account.repository.subscription() is ApiResult.Success)
        assertEquals(List(2) { """{"refresh_token":"r1"}""" }, refreshBodies.toList())
        assertEquals(listOf<String?>("Bearer a2"), sentTokens.toList())
        assertEquals("r2", store.stored?.refreshToken)
    }

    @Test
    fun aLostRefreshAnswerAfterA401IsNotTriedAgainAtOnce() = runBlocking {
        val store = MemoryTokenStore()
        val account = expired(store)
        refresh = { lost() }
        assertEquals(401, (account.repository.subscription() as ApiResult.Failure).status)
        assertEquals(1, refreshBodies.size)
        assertKept("lost answer", account, store)
        assertEquals(listOf<String?>("Bearer a1"), sentTokens.toList())
    }

    @Test
    fun aRefreshThatTimesOutKeepsTheSession() = runBlocking {
        val store = MemoryTokenStore(StoredSession("r1", USER))
        val account = restored(store) { readTimeout(200, TimeUnit.MILLISECONDS) }
        refresh = { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        assertTrue(account.repository.subscription() is ApiResult.NetworkError)
        assertEquals(1, refreshBodies.size)
        assertEquals(emptyList<String?>(), sentTokens.toList())
        assertKept("timeout", account, store)
    }

    @Test
    fun withoutNetworkAfterARestartTheUserStaysSignedIn() = runBlocking {
        val store = MemoryTokenStore(StoredSession("r1", USER))
        val account = restored(store)
        server.shutdown()
        val result = account.repository.subscription()
        assertTrue(result is ApiResult.NetworkError)
        assertKept("offline", account, store)
    }

    @Test
    fun aPostIsNotSentEitherWhenTheRefreshFails() = runBlocking {
        val store = MemoryTokenStore(StoredSession("r1", USER))
        val account = restored(store)
        refresh = { lost() }
        assertTrue(account.repository.redeemCard("4000 0000 0003") is ApiResult.NetworkError)
        assertEquals(1, refreshBodies.size)
        assertEquals(emptyList<String?>(), sentTokens.toList())
    }

    // Many requests at once

    private suspend fun manyAtOnce(account: TestAccount): List<ApiResult<*>> = runBlocking {
        (1..5).map { async(Dispatchers.IO) { account.repository.subscription() } }.awaitAll()
    }

    @Test
    fun requestsWaitingForAFailedRefreshShareIt() = runBlocking {
        for (answer in listOf({ MockResponse().setResponseCode(503) }, { lost() })) {
            val store = MemoryTokenStore(StoredSession("r1", USER))
            val account = restored(store)
            refreshBodies.clear()
            refresh = {
                Thread.sleep(500) // the others reach the lock meanwhile
                answer()
            }
            val results = manyAtOnce(account)
            assertTrue(results.none { it is ApiResult.Success || it is ApiResult.Failure })
            assertEquals(1, refreshBodies.size)
            assertEquals(emptyList<String?>(), sentTokens.toList())
            assertKept("shared failure", account, store)
            // A later request is not held to that failure.
            account.repository.subscription()
            assertEquals(2, refreshBodies.size)
        }
    }

    @Test
    fun a401OfARequestSentBeforeTheRefreshFailedSharesTheFailureToo() = runBlocking {
        val store = MemoryTokenStore()
        val account = expired(store)
        refresh = {
            Thread.sleep(500)
            MockResponse().setResponseCode(503)
        }
        val results = manyAtOnce(account)
        assertTrue(results.all { it is ApiResult.Failure && it.status == 401 })
        assertEquals(1, refreshBodies.size)
        assertKept("shared failure", account, store)
        account.repository.subscription()
        assertEquals(2, refreshBodies.size)
    }

    // Not before the server allows it

    private fun busy(code: Int, retryAfter: String?) = MockResponse().setResponseCode(code)
        .apply { if (retryAfter != null) setHeader("Retry-After", retryAfter) }

    /** No refresh for [millis] after [answer], then one again. */
    private suspend fun assertHeldBack(what: String, millis: Long, answer: () -> MockResponse) {
        val store = MemoryTokenStore(StoredSession("r1", USER))
        val account = restored(store)
        refreshBodies.clear()
        sentTokens.clear()
        refresh = answer
        account.repository.subscription()
        assertEquals(what, 1, refreshBodies.size)
        refresh = { json(200, tokenPairJson("a2", "r2")) }
        if (millis > 0) {
            for (wait in listOf(0L, millis - 1)) {
                elapsed += wait
                val result = account.repository.subscription()
                assertTrue(what, result is ApiResult.UnexpectedResponse && result.status == null)
            }
            assertEquals("$what: no refresh yet", 1, refreshBodies.size)
            assertEquals("$what: nothing sent without a token", emptyList<String?>(), sentTokens.toList())
            assertKept(what, account, store)
            elapsed += 1
        }
        assertTrue(what, account.repository.subscription() is ApiResult.Success)
        assertEquals(what, List(2) { "{\"refresh_token\":\"r1\"}" }, refreshBodies.toList())
    }

    @Test
    fun aRefreshWaitsAsLongAsTheServerAsks() = runBlocking {
        assertHeldBack("429 with Retry-After", 7_000) { busy(429, "7") }
        assertHeldBack("503 with Retry-After", 3_000) { busy(503, "3") }
        assertHeldBack("at most a minute", 60_000) { busy(429, "3600") }
        assertHeldBack("429 without Retry-After", 5_000) { busy(429, null) }
        assertHeldBack("429 with a date", 5_000) { busy(429, "Wed, 21 Oct 2026 07:28:00 GMT") }
    }

    @Test
    fun otherFailuresDoNotHoldBackTheNextTry() = runBlocking {
        assertHeldBack("503 without Retry-After", 0) { busy(503, null) }
        assertHeldBack("500", 0) { busy(500, "30") }
        assertHeldBack("no answer", 0) { lost() }
    }

    @Test
    fun a401WhileTheRefreshIsHeldBackStaysA401() = runBlocking {
        val store = MemoryTokenStore()
        val account = expired(store)
        refresh = { busy(429, "10") }
        repeat(3) { assertEquals(401, (account.repository.subscription() as ApiResult.Failure).status) }
        assertEquals(1, refreshBodies.size)
        assertKept("held back", account, store)
    }

    @Test
    fun aNewSignInIsNotHeldBack() = runBlocking {
        val account = expired(MemoryTokenStore())
        refresh = { busy(429, "60") }
        account.repository.subscription()
        account.session.start(pair("b1", "s1"), USER)
        refresh = { json(200, tokenPairJson("a2", "r2")) }
        assertTrue(account.repository.subscription() is ApiResult.Success)
        assertEquals("{\"refresh_token\":\"s1\"}", refreshBodies.last())
    }

    // Requests that bring their own token

    @Test
    fun theFirstCallOfASignInIsNeverRepeatedWithAnotherSessionsToken() = runBlocking {
        for (what in listOf("access token", "after a restart")) {
            val store = MemoryTokenStore(StoredSession("r1", USER))
            val account = if (what == "access token") expired(store) else restored(store)
            sentTokens.clear()
            goodToken = "a1"
            val result = account.repository.signIn("second@example.com", "password123")
            assertEquals(what, 401, (result as ApiResult.Failure).status)
            assertEquals(what, listOf<String?>("Bearer b1"), sentTokens.toList())
            assertEquals("$what: no refresh", 0, refreshBodies.size)
            assertKept(what, account, store)
        }
    }

    // Connections

    @Test
    fun everyRefreshOpensItsOwnConnection() = runBlocking {
        val store = MemoryTokenStore()
        val account = expired(store)
        goodToken = "a1"
        assertTrue(account.repository.subscription() is ApiResult.Success)
        assertTrue(account.repository.subscription() is ApiResult.Success)
        assertEquals("the API keeps its connection", listOf(0, 1), sentSequence.toList())

        goodToken = "a2"
        assertTrue(account.repository.subscription() is ApiResult.Success)
        refresh = { json(200, tokenPairJson("a3", "r3")) }
        goodToken = "a3"
        assertTrue(account.repository.subscription() is ApiResult.Success)
        assertEquals("each refresh is the first request on a new connection", listOf(0, 0), refreshSequence.toList())
        assertEquals("the API goes on with its own", (0..5).toList(), sentSequence.toList())
        assertEquals("r3", store.stored?.refreshToken)
    }

    // What is stored

    /** Holds the first save (or load) after [holdNext] until [release]. */
    private class SlowStore(initial: StoredSession? = null) : TokenStore {
        @Volatile
        var stored: StoredSession? = initial

        @Volatile
        var writes = 0

        @Volatile
        private var gate: CompletableDeferred<Unit>? = null
        val held = CompletableDeferred<Unit>()
        private var current: CompletableDeferred<Unit>? = null

        fun holdNext() {
            gate = CompletableDeferred<Unit>().also { current = it }
        }

        fun release() {
            current?.complete(Unit)
        }

        private suspend fun pass() {
            val gate = gate ?: return
            this.gate = null
            held.complete(Unit)
            gate.await()
        }

        override suspend fun load(): StoredSession? = stored.also { pass() }

        override suspend fun save(session: StoredSession) {
            pass()
            stored = session
            writes++
        }

        override suspend fun clear() {
            stored = null
            writes++
        }
    }

    /** Runs [then] while a save of changed account details with the old token is on its way to the disk. */
    private fun duringASaveOf(updated: AccountUser, store: SlowStore, account: TestAccount, then: suspend () -> Unit) = runBlocking {
        store.holdNext()
        val saving = launch(Dispatchers.IO) { account.session.updateUser(updated) }
        withTimeout(5_000) { store.held.await() }
        val before = store.writes
        val other = launch(Dispatchers.IO) { then() }
        // The other write either lands now (and must win) or waits for the first one.
        withTimeoutOrNull(500) { while (store.writes == before) delay(5) }
        store.release()
        withTimeout(5_000) {
            saving.join()
            other.join()
        }
    }

    @Test
    fun aLateSaveOfTheAccountDetailsNeverBringsBackAUsedToken() = runBlocking {
        val store = SlowStore()
        val account = expired(store)
        duringASaveOf(RENAMED, store, account) { account.repository.subscription() }
        assertEquals(StoredSession("r2", RENAMED), store.stored)
        assertEquals("r2", account.session.refreshToken())
        assertEquals(SessionState.SignedIn(RENAMED), account.session.state.value)
    }

    @Test
    fun aLateSaveNeverUndoesASignOut() = runBlocking {
        val store = SlowStore()
        val account = expired(store)
        duringASaveOf(RENAMED, store, account) { account.session.end() }
        assertNull(store.stored)
        assertEquals(SessionState.SignedOut, account.session.state.value)
    }

    @Test
    fun aLateSaveNeverUndoesTheCoresRefusal() = runBlocking {
        val store = SlowStore()
        val account = expired(store)
        refresh = { error(400, ErrorCodes.INVALID_TOKEN) }
        duringASaveOf(RENAMED, store, account) { account.repository.subscription() }
        assertNull(store.stored)
        assertEquals(SessionState.SignedOut, account.session.state.value)
    }

    @Test
    fun aLateSaveNeverReplacesTheNextAccount() = runBlocking {
        val store = SlowStore()
        val account = expired(store)
        val next = AccountUser("u2", AccountKind.EMAIL, "second@example.com")
        duringASaveOf(RENAMED, store, account) { account.session.start(pair("b1", "s1"), next) }
        assertEquals(StoredSession("s1", next), store.stored)
        assertEquals(SessionState.SignedIn(next), account.session.state.value)
    }

    @Test
    fun aSecondRestoreNeverBringsBackAUsedToken() = runBlocking {
        val store = SlowStore(StoredSession("r1", USER))
        val account = account(store)
        // Two screens restore at once; the second one has read r1 when the first one goes on.
        store.holdNext()
        val slow = launch(Dispatchers.IO) { account.repository.restoreIfNeeded() }
        withTimeout(5_000) { store.held.await() }
        val quick = launch(Dispatchers.IO) {
            account.repository.restoreIfNeeded()
            account.repository.subscription()
        }
        withTimeoutOrNull(500) { quick.join() }
        store.release()
        withTimeout(5_000) {
            slow.join()
            quick.join()
        }
        assertEquals("r2", account.session.refreshToken())
        assertEquals("r2", store.stored?.refreshToken)
        assertEquals(listOf("""{"refresh_token":"r1"}"""), refreshBodies.toList())
    }

    @Test
    fun nothingOfTheSessionIsLeftAfterItEnded() = runBlocking {
        val store = MemoryTokenStore()
        val account = expired(store)
        account.session.end()
        account.session.updateUser(RENAMED)
        assertEquals(SessionState.SignedOut, account.session.state.value)
        assertNull(account.session.refreshToken())
        assertNull(store.stored)
        assertEquals(ErrorCodes.NOT_SIGNED_IN, (account.repository.subscription() as ApiResult.Failure).code)
        assertEquals("no request, no refresh", 0, server.requestCount)
    }

    /** Refuses to save while [full] (no space left, Keystore trouble). */
    private class FullStore : TokenStore {
        @Volatile
        var full = false

        @Volatile
        var stored: StoredSession? = null
        var saves = 0

        override suspend fun load() = stored

        override suspend fun save(session: StoredSession) {
            if (full) throw java.io.IOException("no space left")
            saves++
            stored = session
        }

        override suspend fun clear() {
            stored = null
        }
    }

    /** The token r2 is in use, but the disk still has r1, which the Core has used up. */
    private suspend fun withAnUnsavedToken(store: FullStore): TestAccount {
        val account = expired(store)
        store.full = true
        assertTrue(account.repository.subscription() is ApiResult.Success)
        assertEquals("r2", account.session.refreshToken())
        assertEquals("r1", store.stored?.refreshToken)
        return account
    }

    @Test
    fun aTokenThatCouldNotBeSavedIsSavedBeforeTheNextRefresh() = runBlocking {
        val store = FullStore()
        val account = withAnUnsavedToken(store)
        store.full = false
        goodToken = "a3"
        var onDisk: String? = null
        refresh = {
            onDisk = store.stored?.refreshToken
            lost()
        }
        account.repository.subscription()
        assertEquals("{\"refresh_token\":\"r2\"}", refreshBodies.last())
        assertEquals("saved before the refresh", "r2", onDisk)
        assertEquals(2, store.saves)
        account.repository.subscription()
        assertEquals("only once", 2, store.saves)
    }

    @Test
    fun aTokenThatCouldNotBeSavedIsSavedWithTheNextChange() = runBlocking {
        val store = FullStore()
        val account = withAnUnsavedToken(store)
        store.full = false
        account.session.updateUser(RENAMED)
        assertEquals(StoredSession("r2", RENAMED), store.stored)
    }

    @Test
    fun aStoreThatStaysFullDoesNotStopTheRefresh() = runBlocking {
        val store = FullStore()
        val account = withAnUnsavedToken(store)
        goodToken = "a3"
        refresh = { json(200, tokenPairJson("a3", "r3")) }
        assertTrue(account.repository.subscription() is ApiResult.Success)
        assertEquals("r3", account.session.refreshToken())
        assertTrue(account.session.state.value is SessionState.SignedIn)
    }

    private companion object {
        val USER = AccountUser("u1", AccountKind.EMAIL, "rahim@example.com")
        val RENAMED = USER.copy(name = "Rahim")
    }
}
