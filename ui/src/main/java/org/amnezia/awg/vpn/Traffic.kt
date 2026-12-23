/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/** Bytes the running tunnel has carried, as the engine counts them (from 0 at every tunnel start). */
data class TrafficTotals(val received: Long, val sent: Long)

/** What the VPN screen shows while connected: totals of this connection and the current speed. */
data class Traffic(
    val downloaded: Long = 0,
    val uploaded: Long = 0,
    /** Bytes per second between the last two readings; 0 for the first one. */
    val downloadPerSecond: Long = 0,
    val uploadPerSecond: Long = 0,
)

/** Turns readings of the engine's byte counters into [Traffic]. */
class TrafficMeter {
    private var last: TrafficTotals? = null
    private var lastAt = 0L

    /** @param at monotonic time of the reading, milliseconds. */
    fun sample(totals: TrafficTotals, at: Long): Traffic {
        val before = last
        val elapsed = at - lastAt
        last = totals
        lastAt = at
        // Smaller counters: the tunnel was restarted between the readings (new location, new app list).
        val comparable = before != null && elapsed > 0 && totals.received >= before.received && totals.sent >= before.sent
        return Traffic(
            downloaded = totals.received,
            uploaded = totals.sent,
            downloadPerSecond = if (comparable) (totals.received - before!!.received) * 1000 / elapsed else 0,
            uploadPerSecond = if (comparable) (totals.sent - before!!.sent) * 1000 / elapsed else 0,
        )
    }
}

/**
 * Download and upload for the VPN screen. The engine has no traffic callback, so [read] is called
 * once per [pause] (a second), but only while the flow is collected (the screen is visible) and
 * the VPN is connected. Nothing runs in the background.
 *
 * @param read the engine's counters, or null when they cannot be read (that reading is skipped).
 * @param now monotonic clock, milliseconds (SystemClock.elapsedRealtime).
 */
class TrafficFeed(
    private val read: suspend () -> TrafficTotals?,
    private val now: () -> Long,
    private val pause: suspend () -> Unit = { delay(INTERVAL_MILLIS) },
) {
    /** Follows [connected]: a new [Traffic] per reading while true, null while false. */
    fun of(connected: Flow<Boolean>): Flow<Traffic?> = channelFlow {
        connected.distinctUntilChanged().collectLatest { on ->
            if (!on) {
                send(null)
                return@collectLatest
            }
            val meter = TrafficMeter()
            while (true) {
                read()?.let { send(meter.sample(it, now())) }
                pause()
            }
        }
    }

    private companion object {
        const val INTERVAL_MILLIS = 1000L
    }
}
