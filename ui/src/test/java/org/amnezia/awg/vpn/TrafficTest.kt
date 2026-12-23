/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrafficTest {
    @Test
    fun speedIsTheDifferenceBetweenTwoReadings() {
        val meter = TrafficMeter()
        // The first reading has nothing to compare with.
        assertEquals(Traffic(5_000, 1_000, 0, 0), meter.sample(TrafficTotals(5_000, 1_000), at = 10_000))
        assertEquals(Traffic(9_000, 1_500, 2_000, 250), meter.sample(TrafficTotals(9_000, 1_500), at = 12_000))
        assertEquals(Traffic(9_000, 1_500, 0, 0), meter.sample(TrafficTotals(9_000, 1_500), at = 13_000))
    }

    @Test
    fun aRestartedTunnelCountsFromZeroAgain() {
        val meter = TrafficMeter()
        meter.sample(TrafficTotals(5_000, 1_000), at = 0)
        assertEquals(Traffic(300, 2_000, 0, 0), meter.sample(TrafficTotals(300, 2_000), at = 1_000))
        assertEquals(Traffic(800, 2_000, 500, 0), meter.sample(TrafficTotals(800, 2_000), at = 2_000))
    }

    @Test
    fun twoReadingsAtTheSameTimeHaveNoSpeed() {
        val meter = TrafficMeter()
        meter.sample(TrafficTotals(0, 0), at = 7)
        assertEquals(Traffic(10, 10, 0, 0), meter.sample(TrafficTotals(10, 10), at = 7))
    }

    @Test
    fun feedReadsOncePerPauseAndSkipsFailedReadings() = runBlocking {
        val readings = ArrayDeque(listOf(TrafficTotals(0, 0), null, TrafficTotals(4_000, 2_000)))
        var clock = 0L
        val feed = TrafficFeed(
            read = { if (readings.isEmpty()) awaitCancellation() else readings.removeFirst() },
            now = { clock },
            pause = { clock += 1_000 },
        )
        val seen = withTimeout(5_000) { feed.of(MutableStateFlow(true)).take(2).toList() }
        assertEquals(listOf(Traffic(), Traffic(4_000, 2_000, 2_000, 1_000)), seen)
    }

    @Test
    fun feedDoesNotReadWhileDisconnected() = runBlocking {
        var reads = 0
        val feed = TrafficFeed(read = { reads++; null }, now = { 0 }, pause = { yield() })
        assertNull(withTimeout(5_000) { feed.of(flowOf(false)).first() })
        assertEquals(0, reads)
    }

    @Test
    fun feedStopsReadingAfterADisconnect() = runBlocking {
        var reads = 0
        val connected = MutableStateFlow(true)
        val off = CompletableDeferred<Unit>()
        val feed = TrafficFeed(read = { reads++; TrafficTotals(1, 1) }, now = { 0 }, pause = { yield() })
        val job = launch { feed.of(connected).collect { if (it == null) off.complete(Unit) } }
        withTimeout(5_000) {
            while (reads < 3) yield()
            connected.value = false
            off.await()
        }
        val after = reads
        repeat(20) { yield() }
        assertEquals(after, reads)
        job.cancel()
    }
}
