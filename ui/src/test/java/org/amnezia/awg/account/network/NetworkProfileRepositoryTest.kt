/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.amnezia.awg.account.MemoryNetworkProfileCache
import org.amnezia.awg.account.TestAccount
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.data
import org.amnezia.awg.account.network.NetworkProfileTestData.DEVICE
import org.amnezia.awg.account.network.NetworkProfileTestData.ETAG
import org.amnezia.awg.account.network.NetworkProfileTestData.NOW
import org.amnezia.awg.account.network.NetworkProfileTestData.OTHER_DEVICE
import org.amnezia.awg.account.network.NetworkProfileTestData.entry
import org.amnezia.awg.account.network.NetworkProfileTestData.profileJson
import org.amnezia.awg.crypto.KeyPair
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue

/** [NetworkProfileRepository] through the real client stack against a local server speaking the Core contract. */
class NetworkProfileRepositoryTest {
    private val server = MockWebServer()
    private val requests = ConcurrentLinkedQueue<RecordedRequest>()
    private val answers = ConcurrentLinkedQueue<MockResponse>()

    private var elapsed = 10_000_000L
    private var wall = NOW
    private val deviceId = MutableStateFlow<String?>(DEVICE)
    private val flag = MutableStateFlow(true)
    private var signedIn = true
    private val cache = MemoryNetworkProfileCache()
    private val logged = mutableListOf<String>()

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return answers.poll() ?: MockResponse().setResponseCode(500)
            }
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private fun api() = NetworkProfileApi(TestAccount(server.url("/").toString()).api, ApiClientFactory.json)

    private fun repository(
        fetch: suspend (String, String?) -> NetworkProfileAnswer = api()::fetch,
        policy: RefreshPolicy = RefreshPolicy(),
    ) = NetworkProfileRepository(
        fetch = fetch,
        cache = cache,
        deviceId = deviceId,
        signedIn = { signedIn },
        localSwitching = flag,
        elapsedClock = { elapsed },
        wallClock = { wall },
        policy = policy,
        log = { message, _ -> synchronized(logged) { logged += message } },
    )

    private fun profile200(json: String = profileJson(), etag: String? = ETAG) = MockResponse().setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setHeader("Cache-Control", "private, no-store")
        .apply { if (etag != null) setHeader("ETag", etag) }
        .setBody(data(json))

    private fun error(code: Int, errorCode: String, retryAfter: String? = null) = MockResponse().setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .apply { if (retryAfter != null) setHeader("Retry-After", retryAfter) }
        .setBody("""{"error":{"code":"$errorCode","message":"x","request_id":"r","details":null}}""")

    private fun notModified() = MockResponse().setResponseCode(304).setHeader("ETag", ETAG)

    private fun minutes(n: Int) = n * 60_000L

    private fun later(millis: Long) {
        elapsed += millis
        wall += millis
    }

    /** The stored profile, confirmed at this time of the running boot. */
    private fun confirmedAt(at: Long) = entry(elapsed = at).copy(fetchedAtMillis = wall - (elapsed - at))

    /** The tunnel, as the refresher tells it to the repository. */
    private var tunnelDown = true

    private suspend fun NetworkProfileRepository.refreshAutoOrder(reason: RefreshReason) = refreshAutoOrder(reason) { tunnelDown }

    @Test
    fun okThenNotModifiedWithIfNoneMatch() = runBlocking {
        val repository = repository()
        answers += profile200()
        assertEquals(ProfileRefreshResult.UPDATED, repository.refresh(RefreshReason.APP_START))
        val first = requests.poll()
        assertEquals("/api/v1/devices/$DEVICE/network", first.path)
        assertNull("nothing stored yet: no If-None-Match", first.getHeader("If-None-Match"))
        assertEquals(ETAG, cache.entry?.etag)
        assertEquals(NOW, cache.entry?.fetchedAtMillis)
        val profile = repository.current()
        assertNotNull(profile)
        assertEquals(2, profile!!.servers.size)

        elapsed += minutes(2)
        wall += minutes(2)
        answers += notModified()
        assertEquals(ProfileRefreshResult.UNCHANGED, repository.refresh(RefreshReason.PERIODIC))
        assertEquals(ETAG, requests.poll().getHeader("If-None-Match"))
        assertEquals("fetch time updated", NOW + minutes(2), cache.entry?.fetchedAtMillis)
        assertEquals(elapsed, cache.entry?.fetchedAtElapsedMillis)
        assertEquals(profile, repository.current())
        assertEquals(NOW + minutes(2), repository.lastFetchedAtMillis())
    }

    @Test
    fun notFoundClearsAndIsNotAnError() = runBlocking {
        cache.entry = entry()
        val repository = repository()
        answers += error(404, "not_found")
        assertEquals(ProfileRefreshResult.NOT_AVAILABLE, repository.refresh(RefreshReason.APP_START))
        assertEquals("the stored ETag was sent", ETAG, requests.poll().getHeader("If-None-Match"))
        assertNull(cache.entry)
        assertNull(repository.current())
    }

    @Test
    fun rateLimitedHonoursRetryAfterAndKeepsTheCache() = runBlocking {
        cache.entry = entry()
        val repository = repository()
        answers += error(429, "rate_limited", retryAfter = "300")
        assertEquals(ProfileRefreshResult.RATE_LIMITED, repository.refresh(RefreshReason.APP_START))
        assertNotNull(cache.entry)
        assertNotNull(repository.current())

        elapsed += minutes(4)
        assertEquals("still inside Retry-After", ProfileRefreshResult.THROTTLED, repository.refresh(RefreshReason.PERIODIC))
        assertEquals("forced too", ProfileRefreshResult.THROTTLED, repository.refresh(RefreshReason.SWITCH_FAILED))
        assertEquals(1, requests.size)

        elapsed += minutes(1)
        answers += notModified()
        assertEquals(ProfileRefreshResult.UNCHANGED, repository.refresh(RefreshReason.PERIODIC))
        assertEquals(2, requests.size)
    }

    @Test
    fun serviceUnavailableKeepsTheCacheAndWaits() = runBlocking {
        cache.entry = entry()
        val repository = repository()
        answers += error(503, "service_unavailable", retryAfter = "120")
        assertEquals(ProfileRefreshResult.RATE_LIMITED, repository.refresh(RefreshReason.APP_START))
        assertEquals(entry(), cache.entry)
        elapsed += minutes(1) + 1
        assertEquals(ProfileRefreshResult.THROTTLED, repository.refresh(RefreshReason.NETWORK_CHANGED))
        elapsed += minutes(1)
        answers += notModified()
        assertEquals(ProfileRefreshResult.UNCHANGED, repository.refresh(RefreshReason.NETWORK_CHANGED))
    }

    @Test
    fun aMissingRetryAfterWaitsTheDefault() = runBlocking {
        val repository = repository()
        answers += error(503, "service_unavailable")
        assertEquals(ProfileRefreshResult.RATE_LIMITED, repository.refresh(RefreshReason.APP_START))
        elapsed += 30_000
        assertEquals(ProfileRefreshResult.THROTTLED, repository.refresh(RefreshReason.SWITCH_FAILED))
    }

    @Test
    fun networkErrorsServerErrorsAndUnauthenticatedKeepTheCache() = runBlocking {
        cache.entry = entry()
        server.shutdown()
        val repository = repository()
        assertEquals(ProfileRefreshResult.NETWORK_ERROR, repository.refresh(RefreshReason.APP_START))
        assertEquals(entry(), cache.entry)

        // Each repository is a new process: the stored floor of the call before still applies.
        elapsed += minutes(2)
        wall += minutes(2)
        val failing = repository(fetch = { _, _ -> NetworkProfileAnswer.Failed(500) })
        assertEquals(ProfileRefreshResult.FAILED, failing.refresh(RefreshReason.APP_START))
        elapsed += minutes(2)
        wall += minutes(2)
        val unauthenticated = repository(fetch = { _, _ -> NetworkProfileAnswer.Unauthenticated })
        assertEquals(ProfileRefreshResult.UNAUTHENTICATED, unauthenticated.refresh(RefreshReason.APP_START))
        elapsed += minutes(2)
        wall += minutes(2)
        val throwing = repository(fetch = { _, _ -> throw IllegalStateException("boom") })
        assertEquals(ProfileRefreshResult.FAILED, throwing.refresh(RefreshReason.APP_START))
        assertEquals(entry(), cache.entry)
    }

    @Test
    fun unauthenticatedThroughTheSessionManager() = runBlocking {
        cache.entry = entry()
        answers += error(401, "unauthenticated")
        assertEquals(ProfileRefreshResult.UNAUTHENTICATED, repository().refresh(RefreshReason.APP_START))
        assertEquals(entry(), cache.entry)
    }

    @Test
    fun anAnswerForAnotherDeviceOrNotAProfileIsRefused() = runBlocking {
        val repository = repository(policy = RefreshPolicy(minIntervalMillis = 0))
        answers += profile200(profileJson(deviceId = OTHER_DEVICE))
        assertEquals(ProfileRefreshResult.FAILED, repository.refresh(RefreshReason.APP_START))
        answers += profile200("""{"device_id":"$DEVICE"}""")
        assertEquals(ProfileRefreshResult.FAILED, repository.refresh(RefreshReason.APP_START))
        answers += MockResponse().setResponseCode(200).setBody("not json")
        assertEquals(ProfileRefreshResult.FAILED, repository.refresh(RefreshReason.APP_START))
        assertNull(cache.entry)
    }

    @Test
    fun concurrentCallersShareOneRequest() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val repository = repository(fetch = { id, _ ->
            calls++
            gate.await()
            NetworkProfileAnswer.Fresh(NetworkProfileTestData.profile(id), ETAG, 0)
        })
        val results = (1..5).map {
            async(start = CoroutineStart.UNDISPATCHED) { repository.refresh(RefreshReason.TUNNEL_CONNECTED) }
        }
        gate.complete(Unit)
        assertEquals(List(5) { ProfileRefreshResult.UPDATED }, results.awaitAll())
        assertEquals(1, calls)
    }

    @Test
    fun atMostOneRequestPerMinute() = runBlocking {
        var calls = 0
        val repository = repository(fetch = { _, _ ->
            calls++
            NetworkProfileAnswer.NetworkError(IOException("offline"))
        })
        assertEquals(ProfileRefreshResult.NETWORK_ERROR, repository.refresh(RefreshReason.APP_START))
        elapsed += 59_999
        assertEquals("failures count too", ProfileRefreshResult.THROTTLED, repository.refresh(RefreshReason.NETWORK_CHANGED))
        assertEquals(ProfileRefreshResult.THROTTLED, repository.refresh(RefreshReason.TUNNEL_CONNECTED))
        assertEquals(1, calls)
        elapsed += 1
        assertEquals(ProfileRefreshResult.NETWORK_ERROR, repository.refresh(RefreshReason.NETWORK_CHANGED))
        assertEquals(2, calls)
        // A forced refresh (part 2, after a failed switch) only waits a few seconds.
        elapsed += 5_000
        assertEquals(ProfileRefreshResult.NETWORK_ERROR, repository.refresh(RefreshReason.SWITCH_FAILED))
        assertEquals(3, calls)
    }

    @Test
    fun aProfileFetchedBeforeAProcessRestartCountsForTheInterval() = runBlocking {
        cache.entry = entry(elapsed = elapsed - 10_000)
        var calls = 0
        val repository = repository(fetch = { _, _ -> calls++; NetworkProfileAnswer.NotModified })
        assertEquals(ProfileRefreshResult.THROTTLED, repository.refresh(RefreshReason.APP_START))
        elapsed += 50_000
        assertEquals(ProfileRefreshResult.UNCHANGED, repository.refresh(RefreshReason.APP_START))
        assertEquals(1, calls)
    }

    @Test
    fun flappingNetworksStayWellUnderTheCoreLimit() = runBlocking {
        var calls = 0
        val repository = repository(fetch = { _, _ -> calls++; NetworkProfileAnswer.NetworkError(IOException("flap")) })
        // A network change every 10 seconds for two hours, forced refreshes included.
        repeat(720) { i ->
            repository.refresh(if (i % 3 == 0) RefreshReason.SWITCH_FAILED else RefreshReason.NETWORK_CHANGED)
            elapsed += 10_000
        }
        assertTrue("$calls calls in two hours", calls <= 2 * RefreshPolicy().budget)
        assertTrue(RefreshPolicy().budget < 120)
    }

    @Test
    fun afterNotFoundWithTheFeatureOffItWaitsLonger() = runBlocking {
        flag.value = false
        var answer: NetworkProfileAnswer = NetworkProfileAnswer.NotAvailable
        var calls = 0
        val repository = repository(fetch = { _, _ -> calls++; answer })
        assertEquals(ProfileRefreshResult.NOT_AVAILABLE, repository.refresh(RefreshReason.APP_START))
        elapsed += minutes(5)
        assertEquals(ProfileRefreshResult.THROTTLED, repository.refresh(RefreshReason.TUNNEL_CONNECTED))
        elapsed += minutes(10)
        answer = NetworkProfileAnswer.Fresh(NetworkProfileTestData.profile(), ETAG, 0)
        assertEquals(ProfileRefreshResult.UPDATED, repository.refresh(RefreshReason.PERIODIC))
        assertEquals(2, calls)
        // With the feature on, the normal minute applies even after a 404.
        flag.value = true
        answer = NetworkProfileAnswer.NotAvailable
        elapsed += minutes(1)
        assertEquals(ProfileRefreshResult.NOT_AVAILABLE, repository.refresh(RefreshReason.PERIODIC))
        elapsed += minutes(1)
        assertEquals(ProfileRefreshResult.NOT_AVAILABLE, repository.refresh(RefreshReason.PERIODIC))
        assertEquals(4, calls)
    }

    @Test
    fun killSwitchWithTheFeatureOffNeedsARecentConfirmation() = runBlocking {
        var answer: NetworkProfileAnswer = NetworkProfileAnswer.NotModified
        var calls = 0
        val repository = repository(fetch = { _, _ -> calls++; answer })
        // The feature on: the stored profile is used as it is, no request.
        cache.entry = confirmedAt(1)
        assertNotNull(repository.profileForSwitch())
        assertEquals(0, calls)

        // Off, and the stored profile was last confirmed long ago (or before a reboot): one refresh decides.
        flag.value = false
        answer = NetworkProfileAnswer.NotAvailable
        assertNull("a 404 means the Core path", repository.profileForSwitch())
        assertEquals(1, calls)
        assertNull(cache.entry)

        // Off, confirmed 5 minutes ago: used without a request.
        cache.entry = confirmedAt(elapsed - minutes(5))
        assertNotNull(repository.profileForSwitch())
        assertEquals(1, calls)

        // Off, confirmed 20 minutes ago, and the refresh may not run yet (throttled): not used.
        cache.entry = confirmedAt(elapsed - minutes(20))
        assertNull(repository.profileForSwitch())
        assertEquals(1, calls)

        // The staff case: off for everyone, but this device gets a 200 (or 304): used.
        later(minutes(16))
        answer = NetworkProfileAnswer.NotModified
        assertNotNull(repository.profileForSwitch())
        assertEquals(2, calls)
        // ...and now confirmed, so the next switch asks nothing.
        assertNotNull(repository.profileForSwitch())
        assertEquals(2, calls)
    }

    @Test
    fun retryAfterSurvivesAProcessRestart() = runBlocking {
        answers += error(429, "rate_limited", retryAfter = "600")
        assertEquals(ProfileRefreshResult.RATE_LIMITED, repository().refresh(RefreshReason.APP_START))
        // A new process, same boot, 2 minutes later: still waiting, no request.
        elapsed += minutes(2)
        wall += minutes(2)
        val restarted = repository()
        assertEquals(ProfileRefreshResult.THROTTLED, restarted.refresh(RefreshReason.APP_START))
        assertEquals(ProfileRefreshResult.THROTTLED, restarted.refresh(RefreshReason.SWITCH_FAILED))
        assertEquals(1, requests.size)
        // After a reboot (the monotonic clock starts again), the wall clock still counts.
        elapsed = 5_000
        wall += minutes(2)
        assertEquals(ProfileRefreshResult.THROTTLED, repository().refresh(RefreshReason.APP_START))
        wall += minutes(7)
        answers += notModified()
        assertEquals(ProfileRefreshResult.FAILED, repository().refresh(RefreshReason.APP_START))
        assertEquals(2, requests.size)
    }

    @Test
    fun theIntervalAndBudgetSurviveARestartAfterA404() = runBlocking {
        answers += error(404, "not_found")
        assertEquals(ProfileRefreshResult.NOT_AVAILABLE, repository().refresh(RefreshReason.APP_START))
        assertNull(cache.entry)
        // Restart 10 s later: the 404 removed the profile, but not the limits.
        elapsed += 10_000
        wall += 10_000
        assertEquals(ProfileRefreshResult.THROTTLED, repository().refresh(RefreshReason.APP_START))
        // Reboot 20 s later: the wall clock gives the floor.
        elapsed = 3_000
        wall += 20_000
        assertEquals(ProfileRefreshResult.THROTTLED, repository().refresh(RefreshReason.APP_START))
        assertEquals(1, requests.size)

        // The hourly budget: 30 calls, then restarts do not open a new hour.
        var calls = 0
        val policy = RefreshPolicy(minIntervalMillis = 0, forceMinIntervalMillis = 0)
        repeat(40) {
            elapsed += 1_000
            wall += 1_000
            repository(fetch = { _, _ -> calls++; NetworkProfileAnswer.NetworkError(IOException("x")) }, policy = policy)
                .refresh(RefreshReason.APP_START)
        }
        assertEquals(policy.budget - 1, calls)
    }

    @Test
    fun anExpiredProfileIsNotReturned() = runBlocking {
        cache.entry = entry()
        val repository = repository()
        assertNotNull(repository.current())
        assertNotNull(repository.profile.first())
        wall = NetworkProfileTestData.EXPIRES_MILLIS
        assertNull(repository.current())
        assertNull(repository.profile.first())
        assertTrue("still stored: a refresh may renew it", repository.enabled.first())
    }

    @Test
    fun aProfileOfAnotherDeviceIsNeverReturnedOrSent() = runBlocking {
        cache.entry = entry(deviceId = OTHER_DEVICE)
        val repository = repository()
        flag.value = false
        assertNull(repository.current())
        assertNull(repository.profile.first())
        assertNull(repository.lastFetchedAtMillis())
        assertFalse(repository.enabled.first())

        answers += profile200()
        assertEquals(ProfileRefreshResult.UPDATED, repository.refresh(RefreshReason.ACCOUNT))
        assertNull("the other device's ETag is not sent", requests.poll().getHeader("If-None-Match"))
        assertEquals(DEVICE, cache.entry?.deviceId)

        // Re-registration: a new device id hides it at once.
        deviceId.value = OTHER_DEVICE
        assertNull(repository.current())
        deviceId.value = null
        assertNull(repository.current())
        assertEquals(ProfileRefreshResult.NO_DEVICE, repository.refresh(RefreshReason.ACCOUNT))
    }

    @Test
    fun noRequestWhenSignedOut() = runBlocking {
        signedIn = false
        assertEquals(ProfileRefreshResult.NO_DEVICE, repository().refresh(RefreshReason.APP_START))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun signOutClearsAndDropsAnAnswerInFlight() = runBlocking {
        cache.entry = entry()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val repository = repository(fetch = { id, _ ->
            entered.complete(Unit)
            gate.await()
            NetworkProfileAnswer.Fresh(NetworkProfileTestData.profile(id), ETAG, 0)
        })
        val refresh = async { repository.refresh(RefreshReason.PERIODIC) }
        entered.await()
        repository.clear() // the sign-out step; does not wait for the call
        assertNull(cache.entry)
        gate.complete(Unit)
        assertEquals(ProfileRefreshResult.FAILED, refresh.await())
        assertNull("the late answer is not stored", cache.entry)
        assertNull(repository.current())
    }

    @Test
    fun enabledIsTheFlagOrAStoredProfile() = runBlocking {
        flag.value = false
        val repository = repository()
        assertFalse(repository.enabled.first())
        flag.value = true
        assertTrue(repository.enabled.first())
        flag.value = false
        // The staff case: the feature is off for everyone, but this account got a profile.
        answers += profile200()
        assertEquals(ProfileRefreshResult.UPDATED, repository.refresh(RefreshReason.APP_START))
        assertTrue(repository.enabled.first())
        elapsed += minutes(1)
        answers += error(404, "not_found")
        assertEquals(ProfileRefreshResult.NOT_AVAILABLE, repository.refresh(RefreshReason.PERIODIC))
        assertFalse(repository.enabled.first())
    }

    @Test
    fun droppedServersAreCountedNotLogged() = runBlocking {
        val bad = NetworkProfileTestData.serverJson(endpoint = "nowhere")
        answers += profile200(profileJson(servers = listOf(bad, NetworkProfileTestData.serverJson())))
        assertEquals(ProfileRefreshResult.UPDATED, repository().refresh(RefreshReason.APP_START))
        assertEquals(1, cache.entry?.profile?.servers?.size)
        assertTrue(logged.any { it.contains("1 server(s) dropped") })
        assertFalse(logged.any { it.contains("nowhere") || it.contains("example.net") })
    }

    @Test
    fun retryAfterParsing() {
        assertEquals(120_000L, NetworkProfileApi.retryAfterMillis(" 120 "))
        assertNull(NetworkProfileApi.retryAfterMillis("Wed, 21 Oct 2026 07:28:00 GMT"))
        assertNull(NetworkProfileApi.retryAfterMillis("-5"))
        assertNull(NetworkProfileApi.retryAfterMillis(null))
    }

    private fun ranks() = cache.entry?.profile?.servers?.map { it.autoRank }

    private fun servers(vararg ranks: String?) = ranks.mapIndexed { i, rank ->
        NetworkProfileTestData.serverJson(endpoint = "203.0.113.${i + 1}:51820", key = KEYS[i], rank = rank)
    }

    @Test
    fun anAnswerWithoutAnAutoOrderKeepsTheStoredOne() = runBlocking {
        val repository = repository(policy = RefreshPolicy(minIntervalMillis = 0))
        answers += profile200(profileJson(servers = servers("2", "1")))
        repository.refresh(RefreshReason.APP_START)
        assertEquals(listOf(2, 1), ranks())
        // Through the VPN: no order in the answer.
        answers += profile200(profileJson(servers = servers(null, null)), etag = "\"other\"")
        assertEquals(ProfileRefreshResult.UPDATED, repository.refresh(RefreshReason.PERIODIC))
        assertEquals(listOf(2, 1), ranks())
        assertEquals("the new answer's tag", "\"other\"", cache.entry?.etag)
        // 304: as it is.
        answers += notModified()
        assertEquals(ProfileRefreshResult.UNCHANGED, repository.refresh(RefreshReason.PERIODIC))
        assertEquals(listOf(2, 1), ranks())
        // An order of its own replaces it.
        answers += profile200(profileJson(servers = servers("1", "2")))
        repository.refresh(RefreshReason.PERIODIC)
        assertEquals(listOf(1, 2), ranks())
        // After sign-out there is nothing to keep.
        repository.clear()
        answers += profile200(profileJson(servers = servers(null, null)))
        repository.refresh(RefreshReason.PERIODIC)
        assertEquals(listOf(null, null), ranks())
    }

    @Test
    fun autoReadsTheProfileWhileARefreshHangs() = runBlocking {
        var calls = 0
        val repository = repository(fetch = { _, _ ->
            calls++
            CompletableDeferred<NetworkProfileAnswer>().await()
        })
        cache.entry = confirmedAt(elapsed - minutes(20))
        val hanging = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAutoOrder(RefreshReason.VISIBLE) }
        while (calls == 0) delay(1)
        // Feature on: at once.
        withTimeout(2_000) { assertNotNull(repository.profileForAuto()) }
        // Off and not confirmed: the Core at once; no request of its own.
        flag.value = false
        withTimeout(2_000) { assertNull(repository.profileForAuto()) }
        // Off, confirmed recently: at once.
        cache.entry = confirmedAt(elapsed - minutes(15))
        assertNotNull(repository.profileForAuto())
        assertEquals(1, calls)
        hanging.cancel()
    }

    private fun rankedProfile(vararg ranks: String?) =
        requireNotNull(NetworkProfileParser.parse(NetworkProfileTestData.dto(profileJson(servers = servers(*ranks)))))

    private fun fresh(vararg ranks: String?, etag: String = ETAG) = NetworkProfileAnswer.Fresh(rankedProfile(*ranks), etag, 0)

    /** A repository without an interval in the way, answering [answer]; [calls] counts. */
    private class Asked(var answer: NetworkProfileAnswer) {
        var calls = 0
        suspend fun fetch(): NetworkProfileAnswer {
            calls++
            return answer
        }
    }

    private fun asked(asked: Asked) = repository(fetch = { _, _ -> asked.fetch() }, policy = RefreshPolicy(minIntervalMillis = 0))

    @Test
    fun onlyAnAnswerWithItsOwnOrderRenewsItsTime() = runBlocking {
        val asked = Asked(fresh("2", "1"))
        val repository = asked(asked)
        repository.refresh(RefreshReason.APP_START)
        val received = elapsed
        assertEquals(received, cache.entry?.ranksAtElapsedMillis)
        // 304 to the answer that had the order: confirmed.
        later(minutes(2))
        asked.answer = NetworkProfileAnswer.NotModified
        repository.refresh(RefreshReason.PERIODIC)
        val confirmed = elapsed
        assertEquals(confirmed, cache.entry?.ranksAtElapsedMillis)
        // Through the VPN: carried over, with the time it had.
        later(minutes(2))
        asked.answer = fresh(null, null, etag = "\"vpn\"")
        repository.refresh(RefreshReason.PERIODIC)
        assertEquals(listOf(2, 1), ranks())
        assertEquals(confirmed, cache.entry?.ranksAtElapsedMillis)
        assertEquals("the profile itself is confirmed", elapsed, cache.entry?.fetchedAtElapsedMillis)
        // 304 to that answer says nothing about the order.
        later(minutes(2))
        asked.answer = NetworkProfileAnswer.NotModified
        assertEquals(ProfileRefreshResult.UNCHANGED, repository.refresh(RefreshReason.PERIODIC))
        assertEquals(confirmed, cache.entry?.ranksAtElapsedMillis)
        // No order left at all: no time either.
        asked.answer = NetworkProfileAnswer.Fresh(NetworkProfileTestData.profile(), ETAG, 0)
        repository.refresh(RefreshReason.PERIODIC)
        assertNull(cache.entry?.ranksAtElapsedMillis)
    }

    @Test
    fun theOrderIsAskedForWhenItIsOldHoweverFreshTheProfileIs() = runBlocking {
        val asked = Asked(fresh("2", "1"))
        val repository = asked(asked)
        assertNull("nothing stored: the other triggers bring the first profile", repository.refreshAutoOrder(RefreshReason.VISIBLE))
        repository.refresh(RefreshReason.APP_START)
        later(minutes(14))
        asked.answer = fresh(null, null, etag = "\"vpn\"")
        repository.refresh(RefreshReason.PERIODIC) // through the VPN, just now
        later(minutes(1))
        assertNull("15 minutes old", repository.refreshAutoOrder(RefreshReason.TUNNEL_DOWN))
        assertEquals(2, asked.calls)
        later(1)
        asked.answer = fresh("1", "2")
        assertEquals(ProfileRefreshResult.UPDATED, repository.refreshAutoOrder(RefreshReason.TUNNEL_DOWN))
        assertEquals(listOf(1, 2), ranks())
        assertNull(repository.refreshAutoOrder(RefreshReason.VISIBLE))
        assertEquals(3, asked.calls)
    }

    @Test
    fun aCoreThatSendsNoOrderIsAskedOnceInFifteenMinutes() = runBlocking {
        cache.entry = confirmedAt(elapsed)
        val asked = Asked(NetworkProfileAnswer.NotModified)
        val repository = asked(asked)
        assertEquals("missing, although just confirmed", ProfileRefreshResult.UNCHANGED, repository.refreshAutoOrder(RefreshReason.VISIBLE))
        repeat(15) {
            assertNull(repository.refreshAutoOrder(RefreshReason.TUNNEL_DOWN))
            later(minutes(1))
        }
        assertNull(repository.refreshAutoOrder(RefreshReason.VISIBLE))
        assertEquals(1, asked.calls)
        later(1)
        assertEquals(ProfileRefreshResult.UNCHANGED, repository.refreshAutoOrder(RefreshReason.VISIBLE))
        // An ordinary refresh (the tunnel may be up) or a failed one does not count as checked.
        later(minutes(16))
        repository.refresh(RefreshReason.PERIODIC)
        asked.answer = NetworkProfileAnswer.NetworkError(IOException("offline"))
        assertEquals(ProfileRefreshResult.NETWORK_ERROR, repository.refreshAutoOrder(RefreshReason.VISIBLE))
        asked.answer = NetworkProfileAnswer.NotModified
        assertEquals(ProfileRefreshResult.UNCHANGED, repository.refreshAutoOrder(RefreshReason.VISIBLE))
        // Another account starts anew.
        repository.clear()
        cache.entry = confirmedAt(elapsed)
        assertEquals(ProfileRefreshResult.UNCHANGED, repository.refreshAutoOrder(RefreshReason.VISIBLE))
    }

    @Test
    fun askingForTheOrderKeepsTheLimits() = runBlocking {
        cache.entry = confirmedAt(elapsed)
        val asked = Asked(NetworkProfileAnswer.RetryLater(503, minutes(5)))
        val repository = repository(fetch = { _, _ -> asked.fetch() })
        later(59_999)
        assertEquals(ProfileRefreshResult.THROTTLED, repository.refreshAutoOrder(RefreshReason.TUNNEL_DOWN))
        later(1)
        assertEquals(ProfileRefreshResult.RATE_LIMITED, repository.refreshAutoOrder(RefreshReason.TUNNEL_DOWN))
        later(minutes(5) - 1)
        assertEquals("Retry-After", ProfileRefreshResult.THROTTLED, repository.refreshAutoOrder(RefreshReason.VISIBLE))
        assertEquals(1, asked.calls)
    }

    @Test
    fun aSharedAnswerDoesNotCountAsAskedOverThePhonesNetwork() = runBlocking {
        cache.entry = confirmedAt(elapsed)
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val repository = repository(
            fetch = { _, _ ->
                calls++
                gate.await()
                NetworkProfileAnswer.NotModified
            },
            policy = RefreshPolicy(minIntervalMillis = 0),
        )
        // Begun while the tunnel was up.
        val running = async(start = CoroutineStart.UNDISPATCHED) { repository.refresh(RefreshReason.TUNNEL_CONNECTED) }
        val shared = async(start = CoroutineStart.UNDISPATCHED) { repository.refreshAutoOrder(RefreshReason.VISIBLE) }
        gate.complete(Unit)
        running.await()
        assertEquals(ProfileRefreshResult.UNCHANGED, shared.await())
        assertEquals(1, calls)
        assertEquals(ProfileRefreshResult.UNCHANGED, repository.refreshAutoOrder(RefreshReason.VISIBLE))
        assertEquals(2, calls)
    }

    @Test
    fun aConfirmationFromBeforeARebootIsNotRecent() = runBlocking {
        val repository = repository(fetch = { _, _ -> NetworkProfileAnswer.NotAvailable })
        flag.value = false
        // Confirmed ten minutes after the last boot; this boot is eleven minutes old, a day later.
        elapsed = minutes(11)
        cache.entry = entry(elapsed = minutes(10)).copy(fetchedAtMillis = wall - 24 * minutes(60), ranksAtElapsedMillis = minutes(10))
        assertNull(repository.profileForAuto())
        assertTrue("nor is its order", repository.needsAutoOrder())
        // The same times in one boot.
        cache.entry = confirmedAt(minutes(10)).copy(ranksAtElapsedMillis = minutes(10))
        assertNotNull(repository.profileForAuto())
        assertFalse(repository.needsAutoOrder())
        cache.entry = entry(elapsed = minutes(10)).copy(fetchedAtMillis = wall - 24 * minutes(60))
        assertNull("a region switch asks the Core", repository.profileForSwitch())
    }

    @Test
    fun anOrderCarriedOverFromAnotherBootHasNoTime() = runBlocking {
        for (answer in listOf(fresh(null, null, etag = "\"vpn\""), NetworkProfileAnswer.NotModified)) {
            elapsed = minutes(11)
            val old = entry(elapsed = minutes(10)).copy(profile = rankedProfile("2", "1"))
            cache.entry = old.copy(fetchedAtMillis = wall - 24 * minutes(60), ranksAtElapsedMillis = minutes(10))
            val repository = asked(Asked(answer))
            repository.refresh(RefreshReason.PERIODIC)
            assertEquals(listOf(2, 1), ranks())
            assertNull(cache.entry?.ranksAtElapsedMillis)
            assertTrue(repository.needsAutoOrder())
        }
    }

    @Test
    fun anAnswerThatMayHaveComeThroughTheVpnIsNoCheckOfTheOrder() = runBlocking {
        for ((before, after) in listOf(true to false, false to true)) {
            cache.entry = confirmedAt(elapsed)
            var calls = 0
            val repository = repository(
                fetch = { _, _ ->
                    calls++
                    tunnelDown = after
                    NetworkProfileAnswer.NotModified
                },
                policy = RefreshPolicy(minIntervalMillis = 0),
            )
            tunnelDown = before
            assertEquals(ProfileRefreshResult.UNCHANGED, repository.refreshAutoOrder(RefreshReason.VISIBLE))
            assertTrue("$before, $after", repository.needsAutoOrder())
            tunnelDown = true
            // Down before and after.
            if (after) repository.refreshAutoOrder(RefreshReason.VISIBLE)
            assertEquals(!after, repository.needsAutoOrder())
            assertEquals(if (after) 2 else 1, calls)
        }
    }

    private companion object {
        val KEYS = List(2) { KeyPair().publicKey.toBase64() }
    }
}
