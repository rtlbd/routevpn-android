/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
        cache.entry = entry(elapsed = 1)
        assertNotNull(repository.profileForSwitch())
        assertEquals(0, calls)

        // Off, and the stored profile was last confirmed long ago (or before a reboot): one refresh decides.
        flag.value = false
        answer = NetworkProfileAnswer.NotAvailable
        assertNull("a 404 means the Core path", repository.profileForSwitch())
        assertEquals(1, calls)
        assertNull(cache.entry)

        // Off, confirmed 5 minutes ago: used without a request.
        cache.entry = entry(elapsed = elapsed - minutes(5))
        assertNotNull(repository.profileForSwitch())
        assertEquals(1, calls)

        // Off, confirmed 20 minutes ago, and the refresh may not run yet (throttled): not used.
        cache.entry = entry(elapsed = elapsed - minutes(20))
        assertNull(repository.profileForSwitch())
        assertEquals(1, calls)

        // The staff case: off for everyone, but this device gets a 200 (or 304): used.
        elapsed += minutes(16)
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
}
