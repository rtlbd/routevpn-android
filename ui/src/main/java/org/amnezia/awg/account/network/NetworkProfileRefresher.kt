/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The RouteVPN tunnel as the refresh triggers see it. */
enum class TunnelLink {
    /** No RouteVPN tunnel, or it is down. */
    DOWN,

    /** Up, waiting for (or between) handshakes. */
    CONNECTING,

    /** Up with a handshake. */
    CONNECTED,
}

/**
 * Drives [NetworkProfileRepository.refresh] from the app's lifecycle. It only reads: it never
 * starts, stops or reconfigures the tunnel, and every trigger goes through `refresh`, so the
 * repository's interval, hourly budget and `Retry-After` apply to all of them.
 *
 * Triggers:
 * - **App start / account:** [account] (this phone's Core device id while signed in, null when
 *   signed out or not registered). An id known at start refreshes at once
 *   ([RefreshReason.APP_START]); a later new id (sign-in, registration) refreshes
 *   [accountSettleMillis] later ([RefreshReason.ACCOUNT]), after the connect that usually
 *   follows a registration. When the id changes or goes away, the stored profile is cleared
 *   first. [restore] reads the stored session once at start, as the screens do.
 * - **Tunnel:** [tunnel] turning [TunnelLink.CONNECTED] refreshes; while it is not
 *   [TunnelLink.DOWN], one refresh after [settleMillis] (servers installed after the first connect
 *   show up) and then one every [periodMillis].
 * - **Prepared at sign-in:** [onPrepared] refreshes [preparedSettleMillis] later
 *   ([RefreshReason.PREPARED]), when most servers have the phone, and once more
 *   [preparedFollowUpMillis] after that (longer than the repository's interval) for the servers
 *   that were not ready yet. So choosing a country is local even for the first connect.
 * - **Network change:** [onNetworkChange], [networkSettleMillis] after the last change (the
 *   tunnel reconnects first; a burst of changes makes one call).
 * - **Auto order:** a request through the VPN does not show the Core where the phone is, so the
 *   order of the servers is asked for while the tunnel is down, when there is none or it is older
 *   than 15 minutes ([NetworkProfileRepository.refreshAutoOrder]): on [onVisible] (the VPN screen),
 *   and [downSettleMillis] after the tunnel went down, once more [downFollowUpMillis] later when that
 *   brought nothing (the interval did not allow the call, it failed, or it went through the VPN). The latter is cancelled when the tunnel comes up again. Neither
 *   holds up a connect, which reads the stored profile.
 * - **Connect refused:** [onConnectRefused] refreshes at once ([RefreshReason.CONNECT_REFUSED]), so
 *   that a profile the Core no longer gives does not make the next connect wait for silent servers.
 * - **Feature turned off:** [localSwitching] (`features.local_switching`) going from true to false,
 *   also from the value stored by an earlier process to this one's first live answer, refreshes
 *   once ([RefreshReason.FEATURE_OFF]):
 *   a `404` then removes the profile at once instead of at the next periodic refresh.
 *
 * Plain Kotlin, JVM-tested. Call [start] once, with the application scope.
 */
class NetworkProfileRefresher(
    private val repository: NetworkProfileRepository,
    private val account: Flow<String?>,
    private val tunnel: Flow<TunnelLink>,
    private val restore: suspend () -> Unit = {},
    private val localSwitching: Flow<Boolean> = emptyFlow(),
    private val periodMillis: Long = PERIOD_MILLIS,
    private val settleMillis: Long = SETTLE_MILLIS,
    private val networkSettleMillis: Long = NETWORK_SETTLE_MILLIS,
    private val accountSettleMillis: Long = ACCOUNT_SETTLE_MILLIS,
    private val preparedSettleMillis: Long = PREPARED_SETTLE_MILLIS,
    private val preparedFollowUpMillis: Long = PREPARED_FOLLOW_UP_MILLIS,
    private val downSettleMillis: Long = DOWN_SETTLE_MILLIS,
    private val downFollowUpMillis: Long = DOWN_FOLLOW_UP_MILLIS,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private var scope: CoroutineScope? = null
    private var job: Job? = null
    private var networkJob: Job? = null
    private var preparedJob: Job? = null
    private var visibleJob: Job? = null

    /** Starts the triggers in a child of [parent]'s scope; a second call returns the same job. */
    @Synchronized
    fun start(parent: CoroutineScope): Job {
        job?.let { return it }
        val job = SupervisorJob(parent.coroutineContext[Job])
        val own = CoroutineScope(parent.coroutineContext + job)
        this.job = job
        scope = own
        own.launch { guarded("account trigger") { watchAccount() } }
        own.launch { guarded("tunnel trigger") { watchTunnel(own) } }
        own.launch { guarded("feature trigger") { watchFeature() } }
        return job
    }

    /** The phone moved to another network (not called for "no network"). Ignored before [start]. */
    @Synchronized
    fun onNetworkChange() {
        val own = scope ?: return
        networkJob?.cancel()
        networkJob = own.launch {
            delay(networkSettleMillis)
            guarded("network trigger") { repository.refresh(RefreshReason.NETWORK_CHANGED) }
        }
    }

    /** The Core has set this phone up after sign-in. Ignored before [start]. */
    @Synchronized
    fun onPrepared() {
        val own = scope ?: return
        preparedJob?.cancel()
        preparedJob = own.launch {
            delay(preparedSettleMillis)
            guarded("prepare trigger") { repository.refresh(RefreshReason.PREPARED) }
            delay(preparedFollowUpMillis)
            guarded("prepare trigger") { repository.refresh(RefreshReason.ACCOUNT) }
        }
    }

    /** The VPN screen became visible. Ignored before [start] (the app start refresh follows then). */
    @Synchronized
    fun onVisible() {
        val own = scope ?: return
        if (visibleJob?.isActive == true) return
        visibleJob = own.launch {
            guarded("visible trigger") {
                if (isDown()) repository.refreshAutoOrder(RefreshReason.VISIBLE, ::isDown)
            }
        }
    }

    /** Silent servers, then a refusal from the Core. In this scope: the VPN screen may be gone already. */
    @Synchronized
    fun onConnectRefused() {
        val own = scope ?: return
        own.launch { guarded("refusal trigger") { repository.refresh(RefreshReason.CONNECT_REFUSED) } }
    }

    private suspend fun watchAccount() {
        restore()
        var previous: String? = null
        var first = true
        account.distinctUntilChanged().collectLatest { id ->
            if (previous != null && id != previous) repository.clear()
            previous = id
            val atStart = first
            first = false
            if (id == null) return@collectLatest
            if (atStart) {
                repository.refresh(RefreshReason.APP_START)
            } else {
                // A registration is followed by the connect that gives the device its fleet
                // address: asking at once would only answer 404 and use up the interval.
                delay(accountSettleMillis)
                repository.refresh(RefreshReason.ACCOUNT)
            }
        }
    }

    private suspend fun watchFeature() {
        var previous: Boolean? = null
        localSwitching.distinctUntilChanged().collect { on ->
            val turnedOff = previous == true && !on
            previous = on
            if (turnedOff) guarded("feature trigger") { repository.refresh(RefreshReason.FEATURE_OFF) }
        }
    }

    private suspend fun watchTunnel(own: CoroutineScope) {
        var wasUp = false
        tunnel.distinctUntilChanged().collectLatest { link ->
            if (link == TunnelLink.DOWN) {
                if (wasUp) guarded("tunnel down trigger") { afterTunnelDown() }
                return@collectLatest
            }
            wasUp = true
            if (link == TunnelLink.CONNECTED) {
                // Not cancelled when the link changes again right away.
                own.launch { guarded("tunnel trigger") { repository.refresh(RefreshReason.TUNNEL_CONNECTED) } }
            }
            delay(settleMillis)
            while (true) {
                guarded("periodic refresh") { repository.refresh(RefreshReason.PERIODIC) }
                delay(periodMillis)
            }
        }
    }

    /** Cancelled when the tunnel comes up again (also by its short stop while a config is replaced). */
    private suspend fun afterTunnelDown() {
        delay(downSettleMillis)
        repository.refreshAutoOrder(RefreshReason.TUNNEL_DOWN, ::isDown)
        // Not allowed yet, failed, or shared with a call that went through the VPN.
        if (!repository.needsAutoOrder()) return
        delay(downFollowUpMillis)
        repository.refreshAutoOrder(RefreshReason.TUNNEL_DOWN, ::isDown)
    }

    private suspend fun isDown(): Boolean = tunnel.first() == TunnelLink.DOWN

    private suspend fun guarded(name: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Network profile $name failed", e)
        }
    }

    companion object {
        const val PERIOD_MILLIS = 15 * 60_000L
        const val SETTLE_MILLIS = 2 * 60_000L
        const val NETWORK_SETTLE_MILLIS = 5_000L
        const val ACCOUNT_SETTLE_MILLIS = 30_000L
        const val PREPARED_SETTLE_MILLIS = 5_000L
        const val PREPARED_FOLLOW_UP_MILLIS = 65_000L
        const val DOWN_SETTLE_MILLIS = 5_000L
        const val DOWN_FOLLOW_UP_MILLIS = 65_000L
    }
}
