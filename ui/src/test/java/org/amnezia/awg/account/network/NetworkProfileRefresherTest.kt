/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.amnezia.awg.account.MemoryNetworkProfileCache
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.network.NetworkProfileTestData.DEVICE
import org.amnezia.awg.account.network.NetworkProfileTestData.ETAG
import org.amnezia.awg.account.network.NetworkProfileTestData.OTHER_DEVICE
import org.amnezia.awg.appinfo.AppInfoRepository
import org.amnezia.awg.appinfo.AppInfoStore
import org.amnezia.awg.appinfo.StoredFlag
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Collections

class NetworkProfileRefresherTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val account = MutableStateFlow<String?>(null)
    private val tunnel = MutableStateFlow(TunnelLink.DOWN)
    private val cache = MemoryNetworkProfileCache()

    /** Device ids the repository asked for, in order. */
    private val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private var restored = 0

    @After
    fun stop() = scope.cancel()

    private val startedAt = System.nanoTime()

    /** A phone that was on for an hour. The real clock starts with the machine, and a CI runner is minutes old. */
    private fun elapsed(): Long = UPTIME_MILLIS + (System.nanoTime() - startedAt) / 1_000_000

    /** No interval or budget in the way: these tests count the triggers. */
    private val repository = NetworkProfileRepository(
        fetch = { id, _ ->
            calls += id
            NetworkProfileAnswer.Fresh(NetworkProfileTestData.profile(id), ETAG, 0)
        },
        cache = cache,
        deviceId = account,
        signedIn = { true },
        localSwitching = MutableStateFlow(true),
        elapsedClock = { elapsed() },
        wallClock = { NetworkProfileTestData.NOW },
        policy = RefreshPolicy(minIntervalMillis = 0, forceMinIntervalMillis = 0, budget = 1_000),
    )

    private fun refresher() = NetworkProfileRefresher(
        repository = repository,
        account = account,
        tunnel = tunnel,
        restore = { restored++ },
        periodMillis = 300,
        settleMillis = 150,
        networkSettleMillis = 100,
        accountSettleMillis = 100,
    )

    private suspend fun awaitCalls(count: Int) = withTimeout(5_000) {
        while (calls.size < count) delay(5)
    }

    @Test
    fun theFeatureTurnedOffRefreshesOnce() = runBlocking {
        val feature = MutableStateFlow(false)
        account.value = DEVICE
        NetworkProfileRefresher(
            repository = repository,
            account = account,
            tunnel = tunnel,
            localSwitching = feature,
            accountSettleMillis = 100,
        ).start(scope)
        awaitCalls(1) // app start
        // false -> true (the first answer of a process) is not a reason to call.
        feature.value = true
        delay(100)
        assertEquals(1, calls.size)
        feature.value = false
        awaitCalls(2)
        delay(100)
        assertEquals(2, calls.size)
    }

    @Test
    fun theFeatureTurnedOffWhileTheAppWasNotRunningRefreshesOnce() = runBlocking {
        val store = AppInfoStore(PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("app_info.preferences_pb") })
        store.setLocalSwitching(StoredFlag(true, System.currentTimeMillis()))
        val appInfo = AppInfoRepository(fetch = { ApiResult.Success(AppConfigDto()) }, store = store)
        account.value = DEVICE
        NetworkProfileRefresher(repository, account, tunnel, localSwitching = appInfo.localSwitching).start(scope)
        awaitCalls(1) // app start
        delay(100)
        assertEquals(1, calls.size)
        appInfo.refresh() // the first live answer says off
        awaitCalls(2)
        delay(100)
        assertEquals(2, calls.size)
    }

    @Test
    fun aRefusedConnectRefreshesOnce() = runBlocking {
        account.value = DEVICE
        val refresher = refresher()
        refresher.onConnectRefused() // before start: ignored
        refresher.start(scope)
        awaitCalls(1) // app start
        delay(100) // a call still running would be shared
        assertEquals(1, calls.size)
        refresher.onConnectRefused()
        awaitCalls(2)
        delay(100)
        assertEquals(2, calls.size)
    }

    @Test
    fun appStartSignInAndANewDeviceIdRefresh() = runBlocking {
        refresher().start(scope)
        delay(100)
        assertEquals("no device id: no call", 0, calls.size)
        assertEquals(1, restored)

        // Sign-in or registration: refreshed after the settle time (the connect comes first).
        account.value = DEVICE
        delay(30)
        assertEquals(0, calls.size)
        awaitCalls(1)
        // Stored just after the call was counted.
        withTimeout(5_000) { while (cache.entry?.deviceId != DEVICE) delay(5) }

        // Re-registration: the old profile goes first, then the new id is fetched.
        account.value = OTHER_DEVICE
        awaitCalls(2)
        assertEquals(listOf(DEVICE, OTHER_DEVICE), calls.toList())
        assertTrue(cache.clears >= 1)
        withTimeout(5_000) { while (cache.entry?.deviceId != OTHER_DEVICE) delay(5) }

        // Sign-out (no device id): cleared, no call.
        account.value = null
        withTimeout(5_000) { while (cache.entry != null) delay(5) }
        delay(100)
        assertEquals(2, calls.size)
    }

    @Test
    fun tunnelConnectedRefreshesThenPeriodicallyWhileUp() = runBlocking {
        account.value = DEVICE
        refresher().start(scope)
        awaitCalls(1) // app start, at once

        tunnel.value = TunnelLink.CONNECTING
        delay(50)
        assertEquals("connecting alone does not refresh at once", 1, calls.size)
        tunnel.value = TunnelLink.CONNECTED
        awaitCalls(2) // connected
        awaitCalls(3) // after the settle time
        awaitCalls(4) // one period later

        tunnel.value = TunnelLink.DOWN
        val seen = calls.size
        delay(700)
        assertEquals("nothing while the tunnel is down", seen, calls.size)
    }

    @Test
    fun aBurstOfNetworkChangesMakesOneCall() = runBlocking {
        val refresher = refresher()
        refresher.onNetworkChange() // before start: ignored
        account.value = DEVICE
        refresher.start(scope)
        awaitCalls(1)
        repeat(5) {
            refresher.onNetworkChange()
            delay(20)
        }
        awaitCalls(2)
        delay(300)
        assertEquals(2, calls.size)
    }

    @Test
    fun startIsIdempotent() {
        val refresher = refresher()
        assertSame(refresher.start(scope), refresher.start(scope))
    }

    @Test
    fun aFailingTriggerDoesNotStopTheOthers() = runBlocking {
        val failingRepository = NetworkProfileRepository(
            fetch = { _, _ -> throw IllegalStateException("boom") },
            cache = cache,
            deviceId = account,
            signedIn = { true },
            localSwitching = MutableStateFlow(true),
            elapsedClock = { elapsed() },
        )
        account.value = DEVICE
        NetworkProfileRefresher(failingRepository, account, tunnel).start(scope)
        delay(100)
        assertNull(cache.entry)
    }

    @Test
    fun aPreparedPhoneRefreshesSoonAndOnceMore() = runBlocking {
        val refresher = NetworkProfileRefresher(
            repository, account, tunnel, preparedSettleMillis = 100, preparedFollowUpMillis = 150,
        )
        refresher.onPrepared() // before start: ignored
        refresher.start(scope)
        delay(50)
        account.value = DEVICE // 30 s until the account trigger
        refresher.onPrepared()
        delay(30)
        assertEquals(0, calls.size)
        awaitCalls(1)
        awaitCalls(2) // the servers that were not ready the first time
        delay(400)
        assertEquals("no more than two", 2, calls.size)
    }

    @Test
    fun thePreparedRefreshesFitTheRealLimits() = runBlocking {
        var now = 10_000_000L
        val limited = NetworkProfileRepository(
            fetch = { id, _ ->
                calls += id
                if (calls.size == 1) NetworkProfileAnswer.NotAvailable
                else NetworkProfileAnswer.Fresh(NetworkProfileTestData.profile(id), ETAG, 0)
            },
            cache = cache,
            deviceId = account,
            signedIn = { true },
            localSwitching = MutableStateFlow(true),
            elapsedClock = { now },
            wallClock = { NetworkProfileTestData.NOW },
        )
        account.value = DEVICE
        // The app started with a device the fleet does not know yet, then prepared it.
        assertEquals(ProfileRefreshResult.NOT_AVAILABLE, limited.refresh(RefreshReason.APP_START))
        now += NetworkProfileRefresher.PREPARED_SETTLE_MILLIS
        assertEquals(ProfileRefreshResult.UPDATED, limited.refresh(RefreshReason.PREPARED))
        now += 25_000
        assertEquals("the account trigger does not add a call", ProfileRefreshResult.THROTTLED, limited.refresh(RefreshReason.ACCOUNT))
        now += NetworkProfileRefresher.PREPARED_FOLLOW_UP_MILLIS - 25_000
        assertEquals(ProfileRefreshResult.UPDATED, limited.refresh(RefreshReason.ACCOUNT))
    }

    @Test
    fun aPreparedPhoneStillWaitsForRetryAfter() = runBlocking {
        var now = 10_000_000L
        val limited = NetworkProfileRepository(
            fetch = { id, _ ->
                calls += id
                NetworkProfileAnswer.RetryLater(429, 120_000)
            },
            cache = cache,
            deviceId = account,
            signedIn = { true },
            localSwitching = MutableStateFlow(true),
            elapsedClock = { now },
            wallClock = { NetworkProfileTestData.NOW },
        )
        account.value = DEVICE
        assertEquals(ProfileRefreshResult.RATE_LIMITED, limited.refresh(RefreshReason.PREPARED))
        now += 70_000
        assertEquals(ProfileRefreshResult.THROTTLED, limited.refresh(RefreshReason.PREPARED))
        assertEquals(1, calls.size)
    }

    /** Every stored profile has an order this many minutes old. */
    private fun ordered(minutesAgo: Int): CachedNetworkProfile {
        val now = elapsed()
        val entry = NetworkProfileTestData.entry(elapsed = now)
        val servers = entry.profile.servers.mapIndexed { i, server -> server.copy(autoRank = i + 1) }
        return entry.copy(profile = entry.profile.copy(servers = servers), ranksAtElapsedMillis = now - minutesAgo * 60_000L)
    }

    @Test
    fun becomingVisibleAsksForAnOldOrderOnlyWhileTheTunnelIsDown() = runBlocking {
        val refresher = NetworkProfileRefresher(repository, account, tunnel, settleMillis = 60_000)
        refresher.onVisible() // before start: ignored
        account.value = DEVICE
        refresher.start(scope)
        awaitCalls(1)
        delay(50)
        cache.entry = ordered(14)
        refresher.onVisible()
        delay(100)
        assertEquals("a current order", 1, calls.size)

        tunnel.value = TunnelLink.CONNECTING
        delay(50)
        cache.entry = ordered(16)
        refresher.onVisible()
        delay(100)
        assertEquals("the tunnel is up", 1, calls.size)

        tunnel.value = TunnelLink.DOWN
        delay(50)
        refresher.onVisible()
        awaitCalls(2)
    }

    @Test
    fun theTunnelGoingDownAsksForAnOldOrderSoonAfter() = runBlocking {
        account.value = DEVICE
        NetworkProfileRefresher(repository, account, tunnel, settleMillis = 60_000, downSettleMillis = 200).start(scope)
        awaitCalls(1)
        delay(300)
        assertEquals("down since the start: no reason to call", 1, calls.size)
        tunnel.value = TunnelLink.CONNECTING
        delay(50)
        cache.entry = ordered(16)

        // Connected again before the wait is over.
        tunnel.value = TunnelLink.DOWN
        delay(80)
        tunnel.value = TunnelLink.CONNECTING
        delay(400)
        assertEquals(1, calls.size)

        tunnel.value = TunnelLink.DOWN
        delay(80)
        assertEquals("not through a tunnel that is just closing", 1, calls.size)
        awaitCalls(2)
        delay(300)
        assertEquals(2, calls.size)

        // A current order: nothing to ask.
        tunnel.value = TunnelLink.CONNECTING
        delay(50)
        cache.entry = ordered(1)
        tunnel.value = TunnelLink.DOWN
        delay(400)
        assertEquals(2, calls.size)
    }

    @Test
    fun aShortConnectionIsAskedOnceMoreWhenTheIntervalAllowsIt() = runBlocking {
        var now = 10_000_000L
        cache.entry = NetworkProfileTestData.entry(elapsed = now)
        val limited = NetworkProfileRepository(
            fetch = { id, _ ->
                calls += id
                NetworkProfileAnswer.NotModified
            },
            cache = cache,
            deviceId = account,
            signedIn = { true },
            localSwitching = MutableStateFlow(true),
            elapsedClock = { now },
            wallClock = { NetworkProfileTestData.NOW },
        )
        // No account trigger here; the stored profile counts as a call just made.
        tunnel.value = TunnelLink.CONNECTING
        account.value = DEVICE
        NetworkProfileRefresher(
            limited, MutableStateFlow(null), tunnel, settleMillis = 60_000, downSettleMillis = 50, downFollowUpMillis = 200,
        ).start(scope)
        delay(50)
        tunnel.value = TunnelLink.DOWN
        delay(150)
        assertEquals("throttled", 0, calls.size)
        now += 60_000
        awaitCalls(1)
        delay(300)
        assertEquals(1, calls.size)
    }

    @Test
    fun aSharedAnswerFromBeforeTheTunnelWentDownIsAskedAgain() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        cache.entry = NetworkProfileTestData.entry(elapsed = 1)
        val hanging = NetworkProfileRepository(
            fetch = { id, _ ->
                calls += id
                if (calls.size == 1) gate.await()
                NetworkProfileAnswer.NotModified
            },
            cache = cache,
            deviceId = account,
            signedIn = { true },
            localSwitching = MutableStateFlow(true),
            elapsedClock = { 10_000_000L },
            wallClock = { NetworkProfileTestData.NOW },
            policy = RefreshPolicy(minIntervalMillis = 0),
        )
        account.value = DEVICE
        tunnel.value = TunnelLink.CONNECTED
        NetworkProfileRefresher(
            hanging, MutableStateFlow(null), tunnel, settleMillis = 60_000, downSettleMillis = 20, downFollowUpMillis = 100,
        ).start(scope)
        awaitCalls(1) // through the VPN
        tunnel.value = TunnelLink.DOWN
        delay(80)
        gate.complete(Unit)
        awaitCalls(2)
        delay(200)
        assertEquals(2, calls.size)
    }

    private companion object {
        const val UPTIME_MILLIS = 60 * 60_000L
    }
}
