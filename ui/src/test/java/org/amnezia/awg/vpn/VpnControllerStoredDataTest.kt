/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlin.coroutines.coroutineContext
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The VPN screen with the copies stored at the last load: shown at once, quiet when offline. */
class VpnControllerStoredDataTest {
    private val offline = ApiResult.NetworkError(IOException("offline"))
    /** Active, ending after the harness's wall clock (2027-01-15). */
    private val storedPlan = SubscriptionDto(true, "monthly", "2028-01-11T00:00:00Z", 3, 1)
    private val storedRegions = listOf(LocationDto("sg", "SG", listOf("Singapore")), LocationDto("de", "DE", listOf("Frankfurt")))

    @Test
    fun offlineStartShowsTheStoredPlanAndRegionsWithoutAnError() = vpnTest {
        account.storedSubscription = storedPlan
        account.storedLocations = storedRegions
        account.subscription = offline
        account.locations = offline
        start()
        assertEquals(storedPlan, state.subscription)
        assertEquals(SubscriptionAccess.ACTIVE, state.access)
        assertTrue(state.subscriptionStored)
        assertEquals(listOf("auto", "sg", "de"), state.locations.map { it.code })
        assertNull(state.loadError)
        assertEquals(ConnectAction.CONNECT, state.action)
    }

    @Test
    fun storedPlanIsShownBeforeTheCoreAnswersThenReplaced() = vpnTest {
        val answer = CompletableDeferred<Unit>()
        account.storedSubscription = storedPlan
        account.storedLocations = storedRegions
        account.subscriptionGate = answer
        val fresh = SubscriptionDto(true, "yearly", "2029-01-11T00:00:00Z", 5, 2)
        account.subscription = ApiResult.Success(fresh)
        controller.onVisible()
        until { it.subscription != null }
        settle()
        // No progress bar: something is on screen while the Core has not answered.
        assertFalse(state.loading)
        assertTrue(state.subscriptionStored)
        assertEquals("monthly", state.subscription?.plan)
        answer.complete(Unit)
        until { it.subscription == fresh }
        assertFalse(state.subscriptionStored)
    }

    @Test
    fun aStoredActivePlanPastItsEndDateReadsAsEnded() = vpnTest {
        // 2026-12-01, after the stored end date.
        wall = 1_796_083_200_000L
        account.storedSubscription = SubscriptionDto(true, "monthly", "2026-11-30T00:00:00Z", 3, 1)
        account.storedLocations = storedRegions
        account.subscription = offline
        start()
        assertEquals(SubscriptionAccess.EXPIRED, state.access)
        assertFalse(state.subscription!!.active)
    }

    @Test
    fun aStoredEndedPlanNeverStopsAConnect() = vpnTest {
        account.storedSubscription = SubscriptionDto(false, "monthly", "2026-11-30T00:00:00Z", 3, 0)
        account.storedLocations = storedRegions
        account.subscription = offline
        start()
        assertEquals(SubscriptionAccess.EXPIRED, state.access)
        assertTrue(state.canConnect)
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        assertEquals(listOf("auto"), account.configCalls)
    }

    @Test
    fun theCoreSayingThePlanEndedReplacesTheStoredCopy() = vpnTest {
        account.storedSubscription = storedPlan
        account.storedLocations = storedRegions
        account.subscription = offline
        start()
        account.vpnConfig = { ApiResult.Failure(403, ErrorCodes.SUBSCRIPTION_REQUIRED, null) }
        controller.connect()
        until { !it.canConnect }
        assertFalse(state.subscriptionStored)
        assertEquals(SubscriptionAccess.EXPIRED, state.access)
    }

    @Test
    fun withoutAStoredCopyAFailedLoadStillShowsTheError() = vpnTest {
        account.storedSubscription = storedPlan
        account.locations = offline
        account.subscription = offline
        start()
        // A plan, but no regions to show: the error stays.
        assertTrue(state.loadError is ApiResult.NetworkError)
    }

    @Test
    fun aFailedLoadIsTriedAgainWhenTheTunnelConnects() = vpnTest {
        account.storedSubscription = storedPlan
        account.storedLocations = storedRegions
        account.subscription = offline
        start()
        val calls = account.subscriptionCalls
        val fresh = SubscriptionDto(true, "yearly", "2028-01-11T00:00:00Z", 5, 2)
        account.subscription = ApiResult.Success(fresh)
        tunnel.set(TunnelStatus.CONNECTED)
        until { it.subscription == fresh }
        assertEquals(calls + 1, account.subscriptionCalls)
        // Worked: the next CONNECTED does not load again.
        tunnel.set(TunnelStatus.DOWN)
        tunnel.set(TunnelStatus.CONNECTED)
        settle()
        assertEquals(calls + 1, account.subscriptionCalls)
    }

    @Test
    fun theLastServerIsStoredAndShownForATunnelStartedElsewhere() = vpnTest {
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        settle()
        assertEquals("sg", account.rememberedServers.last()?.regionCode)

        // A new process: the tile or Always-on started the saved config, the screen opens.
        val job = SupervisorJob()
        try {
            val other = Harness(CoroutineScope(coroutineContext + job))
            other.account.storedServer = ServerDto("de", "DE", "Frankfurt")
            other.tunnel.set(TunnelStatus.CONNECTED)
            other.start()
            assertEquals("Frankfurt", other.state.server?.city)
            assertEquals("de", other.memory.server?.regionCode)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun aServerKnownInThisProcessWinsOverTheStoredOne() = vpnTest {
        memory.server = ServerDto("sg", "SG", "Singapore")
        account.storedServer = ServerDto("de", "DE", "Frankfurt")
        start()
        assertEquals("sg", state.server?.regionCode)
    }
}
