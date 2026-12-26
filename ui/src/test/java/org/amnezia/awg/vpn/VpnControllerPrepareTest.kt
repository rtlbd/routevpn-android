/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.session.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** When the VPN screen lets the account layer prepare the connection, and that nobody notices. */
class VpnControllerPrepareTest {
    private val noPlan = ApiResult.Success(SubscriptionDto(false, null, null, 0, 0))

    @Test
    fun anActivePlanPreparesWithoutTouchingTheTunnelOrTheScreen() = vpnTest {
        val gate = CompletableDeferred<Unit>()
        account.onPrepare = { gate.await() }
        start()
        assertEquals(1, account.prepareCalls)
        val during = state
        assertFalse(during.working)
        assertFalse(during.loading)
        assertEquals(VpnLook.OFF, during.look)
        assertEquals(ConnectAction.CONNECT, during.action)
        // A second load while it runs does not start another one.
        controller.retryLoad()
        settle()
        assertEquals(1, account.prepareCalls)
        gate.complete(Unit)
        settle()
        assertEquals("the state did not change", during, state)
        assertTrue(effects.isEmpty())
        assertEquals(0, tunnel.saves + tunnel.ups + tunnel.downs)
        assertTrue(account.configCalls.isEmpty())
    }

    @Test
    fun aFailureIsQuiet() = vpnTest {
        account.onPrepare = { throw IOException("offline") }
        start()
        assertEquals(1, account.prepareCalls)
        assertTrue(effects.isEmpty())
        assertEquals(null, state.loadError)
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
    }

    @Test
    fun noPlanPreparesOnlyOnceItIsBought() = vpnTest {
        account.subscription = noPlan
        start()
        assertEquals(0, account.prepareCalls)
        account.subscription = ApiResult.Success(ACTIVE_SUBSCRIPTION)
        clock += VpnController.RELOAD_INTERVAL_MILLIS
        controller.onVisible()
        settle()
        assertEquals(1, account.prepareCalls)
    }

    @Test
    fun aStoredPlanIsNotEnough() = vpnTest {
        account.storedSubscription = ACTIVE_SUBSCRIPTION.copy(expiresAt = "2030-01-01T00:00:00Z")
        account.subscription = ApiResult.NetworkError(IOException("offline"))
        start()
        assertEquals(SubscriptionAccess.ACTIVE, state.access)
        assertEquals(0, account.prepareCalls)
    }

    @Test
    fun notWhileTheTunnelIsUpOrAConnectRuns() = vpnTest {
        tunnel.set(TunnelStatus.CONNECTED)
        start()
        assertEquals(0, account.prepareCalls)
        controller.disconnect()
        until { it.tunnel == TunnelStatus.DOWN }
        settle()
        account.vpnConfig = { awaitCancellation() }
        controller.connect()
        until { it.working }
        controller.retryLoad()
        settle()
        assertEquals(0, account.prepareCalls)
    }

    @Test
    fun connectDoesNotWaitForPrepareAndTakesOver() = vpnTest {
        var cancelled = false
        account.onPrepare = {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        start()
        assertFalse(cancelled)
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        assertTrue(cancelled)
        assertEquals(1, account.configCalls.size)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun theEndOfTheSessionStopsIt() = vpnTest {
        var cancelled = false
        account.onPrepare = {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        start()
        account.session.value = SessionState.SignedOut
        settle()
        assertTrue(cancelled)
    }

    @Test
    fun notOnceSignOutHasStarted() = vpnTest {
        val answer = CompletableDeferred<Unit>()
        account.subscriptionGate = answer
        controller.onVisible()
        settle()
        // The menu's log out (another activity) while the plan is still loading.
        memory.signingOut = true
        answer.complete(Unit)
        until { !it.loading }
        settle()
        assertEquals(0, account.prepareCalls)
    }
}
