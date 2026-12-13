/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.amnezia.awg.backend.BackendException
import org.amnezia.awg.vpn.SplitTunnelSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SplitTunnelApplierTest {
    /** The debounce delay, released by the test. */
    private class FakeTimer {
        val waits = mutableListOf<Long>()
        private val gates = mutableListOf<CompletableDeferred<Unit>>()

        suspend fun wait(millis: Long) {
            val gate = CompletableDeferred<Unit>()
            waits += millis
            gates += gate
            gate.await()
        }

        /** Lets every pending delay end (cancelled ones stay cancelled). */
        fun elapse() = gates.forEach { it.complete(Unit) }
    }

    /** The RouteVPN tunnel: records what it was asked to carry, answers [result]. */
    private class FakeTarget {
        val applied = mutableListOf<TunnelApps>()
        var result: () -> TunnelAppsUpdate = { TunnelAppsUpdate.SAVED }
        var gate: CompletableDeferred<Unit>? = null
        var active = 0
        var maxActive = 0

        val target = SplitTunnelTarget { apps ->
            active++
            maxActive = maxOf(maxActive, active)
            try {
                gate?.await()
                applied += apps
                result()
            } finally {
                active--
            }
        }
    }

    /** The stored setting: [gate] holds a write back, [failure] makes it fail. */
    private class FakeStore : SplitTunnelSettingStore {
        val flow = MutableStateFlow(SplitTunnelSetting(enabled = true))
        var gate: CompletableDeferred<Unit>? = null
        var failure: Exception? = null
        override val setting: Flow<SplitTunnelSetting> = flow

        override suspend fun update(transform: (SplitTunnelSetting) -> SplitTunnelSetting): SplitTunnelSetting {
            gate?.await()
            failure?.let { throw it }
            return transform(flow.value).also { flow.value = it }
        }
    }

    private class Run(val scope: CoroutineScope) {
        val timer = FakeTimer()
        val tunnel = FakeTarget()
        val store = FakeStore()
        var apps: TunnelApps = TunnelApps.Excluded(listOf("com.example.bank"))
        val logged = mutableListOf<String>()
        val outcomes = mutableListOf<SplitTunnelApplyOutcome>()
        val applier = SplitTunnelApplier(
            scope = scope,
            store = store,
            source = SplitTunnelSource { apps },
            target = tunnel.target,
            wait = timer::wait,
            log = { message, _ -> logged += message },
        ).also { applier -> scope.launch { applier.outcomes.collect { outcomes += it } } }

        suspend fun settle() = repeat(50) { yield() }
    }

    private fun applierTest(block: suspend Run.() -> Unit) = runBlocking {
        val job = SupervisorJob()
        try {
            Run(CoroutineScope(coroutineContext + job)).run {
                settle()
                block()
            }
        } finally {
            job.cancel()
        }
    }

    @Test
    fun aChangeIsAppliedAfterTheDelay() = applierTest {
        applier.schedule()
        settle()
        assertEquals(listOf(SplitTunnelApplier.DEBOUNCE_MILLIS), timer.waits)
        assertTrue(tunnel.applied.isEmpty())
        assertTrue(applier.busy.value)

        apps = TunnelApps.Included(listOf("com.example.browser"))
        timer.elapse()
        settle()
        // The setting is read when the apply runs, not when it was scheduled.
        assertEquals(listOf<TunnelApps>(TunnelApps.Included(listOf("com.example.browser"))), tunnel.applied)
        assertEquals(listOf<SplitTunnelApplyOutcome>(SplitTunnelApplyOutcome.Saved(TunnelAppsUpdate.SAVED)), outcomes)
        assertFalse(applier.busy.value)
    }

    @Test
    fun aChangeIsStoredThenAppliedAfterTheDelay() = applierTest {
        applier.change { it.copy(enabled = false) }
        settle()
        assertFalse(store.flow.value.enabled)
        assertEquals(listOf(SplitTunnelApplier.DEBOUNCE_MILLIS), timer.waits)
        assertTrue(tunnel.applied.isEmpty())
        timer.elapse()
        settle()
        assertEquals(1, tunnel.applied.size)
        assertFalse(applier.busy.value)
    }

    @Test
    fun aChangeStillBeingStoredWhenTheScreenStopsIsAppliedAtOnce() = applierTest {
        val gate = CompletableDeferred<Unit>()
        store.gate = gate
        applier.change { it.copy(enabled = false) }
        settle()
        assertTrue(applier.busy.value)
        // The screen stops before the write has finished: the flush waits for it.
        val pending = applier.flush()
        assertNotNull(pending)
        settle()
        assertTrue(tunnel.applied.isEmpty())
        gate.complete(Unit)
        assertEquals(SplitTunnelApplyOutcome.Saved(TunnelAppsUpdate.SAVED), pending!!.await())
        assertFalse(store.flow.value.enabled)
        assertEquals(1, tunnel.applied.size)
        // The delay the write started does not apply a second time.
        timer.elapse()
        settle()
        assertEquals(1, tunnel.applied.size)
        assertFalse(applier.busy.value)
    }

    @Test
    fun aFailedWriteIsReportedAndNothingIsApplied() = applierTest {
        val error = IOException("disk full")
        store.failure = error
        applier.change { it.copy(enabled = false) }
        settle()
        // (Coroutines may hand on a copy of the exception: compare what it says.)
        val failed = outcomes.single() as SplitTunnelApplyOutcome.SaveFailed
        assertEquals(error.message, failed.error.message)
        assertTrue(failed.error is IOException)
        assertTrue(timer.waits.isEmpty())
        assertTrue(tunnel.applied.isEmpty())
        assertFalse(applier.busy.value)
        assertEquals(listOf("Could not save the split tunnelling setting"), logged)
    }

    @Test
    fun aFlushDuringAFailingWriteHandsBackTheFailure() = applierTest {
        val gate = CompletableDeferred<Unit>()
        val error = IOException("disk full")
        store.gate = gate
        store.failure = error
        applier.change { it.copy(enabled = false) }
        settle()
        val pending = applier.flush()
        gate.complete(Unit)
        val failed = pending?.await() as SplitTunnelApplyOutcome.SaveFailed
        assertEquals(error.message, failed.error.message)
        assertTrue(tunnel.applied.isEmpty())
    }

    @Test
    fun aFlushWhileAnApplyRunsHandsBackItsResult() = applierTest {
        val gate = CompletableDeferred<Unit>()
        tunnel.gate = gate
        tunnel.result = { TunnelAppsUpdate.RECONNECTED }
        applier.schedule()
        settle()
        timer.elapse()
        settle()
        assertEquals(1, tunnel.active)
        // The delay is over and the reconnect is running when the screen stops.
        val pending = applier.flush()
        assertNotNull(pending)
        gate.complete(Unit)
        assertSame(SplitTunnelApplyOutcome.Reconnected, pending!!.await())
        settle()
        assertEquals(1, tunnel.applied.size)
        assertFalse(applier.busy.value)
        // Once it has finished there is nothing left to hand back.
        assertEquals(null, applier.flush())
    }

    @Test
    fun aBurstOfChangesAppliesOnce() = applierTest {
        repeat(3) {
            applier.schedule()
            settle()
        }
        assertEquals(3, timer.waits.size)
        timer.elapse()
        settle()
        assertEquals(1, tunnel.applied.size)
        assertEquals(1, outcomes.size)
        assertFalse(applier.busy.value)
    }

    @Test
    fun flushAppliesAtOnceWhenTheScreenStops() = applierTest {
        applier.schedule()
        settle()
        tunnel.result = { TunnelAppsUpdate.RECONNECTED }
        val pending = applier.flush()
        settle()
        // A screen that is going away gets the result itself (it cannot collect outcomes any more).
        assertSame(SplitTunnelApplyOutcome.Reconnected, pending?.await())
        assertEquals(listOf<SplitTunnelApplyOutcome>(SplitTunnelApplyOutcome.Reconnected), outcomes)
        assertEquals(1, tunnel.applied.size)
        assertFalse(applier.busy.value)
        // The delay that was cut short does not apply a second time.
        timer.elapse()
        settle()
        assertEquals(1, tunnel.applied.size)
    }

    @Test
    fun flushWithoutAChangeDoesNothing() = applierTest {
        assertEquals(null, applier.flush())
        settle()
        assertTrue(tunnel.applied.isEmpty())
        assertTrue(outcomes.isEmpty())
        assertFalse(applier.busy.value)
    }

    @Test
    fun anUpTunnelReconnectsAndADownOneIsOnlySaved() = applierTest {
        tunnel.result = { TunnelAppsUpdate.RECONNECTED }
        assertSame(SplitTunnelApplyOutcome.Reconnected, applier.applyNow())
        tunnel.result = { TunnelAppsUpdate.SAVED }
        assertEquals(SplitTunnelApplyOutcome.Saved(TunnelAppsUpdate.SAVED), applier.applyNow())
        tunnel.result = { TunnelAppsUpdate.NO_TUNNEL }
        assertEquals(SplitTunnelApplyOutcome.Saved(TunnelAppsUpdate.NO_TUNNEL), applier.applyNow())
        tunnel.result = { TunnelAppsUpdate.UNCHANGED }
        assertSame(SplitTunnelApplyOutcome.Unchanged, applier.applyNow())
        settle()
        assertEquals(4, outcomes.size)
        assertEquals(4, tunnel.applied.size)
    }

    @Test
    fun aFailedReconnectIsReportedWithItsError() = applierTest {
        val error = BackendException(BackendException.Reason.VPN_NOT_AUTHORIZED)
        tunnel.result = { throw error }
        applier.schedule()
        settle()
        timer.elapse()
        settle()
        val failed = outcomes.single() as SplitTunnelApplyOutcome.Failed
        assertSame(error, failed.error)
        assertFalse(applier.busy.value)
        assertEquals(listOf("Could not apply split tunnelling"), logged)
        // The next change is applied normally.
        tunnel.result = { TunnelAppsUpdate.RECONNECTED }
        assertSame(SplitTunnelApplyOutcome.Reconnected, applier.applyNow())
    }

    @Test
    fun anUnreadableSettingIsAFailureNotACrash() = applierTest {
        val broken = SplitTunnelApplier(
            scope = scope,
            store = store,
            source = SplitTunnelSource { throw IllegalStateException("unreadable") },
            target = tunnel.target,
            wait = timer::wait,
        )
        val outcome = broken.applyNow()
        assertTrue(outcome is SplitTunnelApplyOutcome.Failed)
        assertTrue(tunnel.applied.isEmpty())
    }

    @Test
    fun appliesNeverOverlap() = applierTest {
        val gate = CompletableDeferred<Unit>()
        tunnel.gate = gate
        val first = scope.async { applier.applyNow() }
        val second = scope.async { applier.applyNow() }
        settle()
        assertEquals(1, tunnel.active)
        assertTrue(applier.busy.value)
        gate.complete(Unit)
        first.await()
        second.await()
        assertEquals(1, tunnel.maxActive)
        assertEquals(2, tunnel.applied.size)
        assertFalse(applier.busy.value)
    }

    @Test
    fun logsNeverNameApps() = applierTest {
        applier.applyNow()
        assertTrue(logged.isNotEmpty())
        assertTrue(logged.none { it.contains("com.example") })
    }
}
