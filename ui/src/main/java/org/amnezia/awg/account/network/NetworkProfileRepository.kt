/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Why [NetworkProfileRepository.refresh] was called (logs, and [force]). */
enum class RefreshReason(val force: Boolean = false) {
    /** First time in this process the app knows it is signed in with a device id. */
    APP_START,

    /** Sign-in, or this phone registered as a device (a new device id). */
    ACCOUNT,

    /**
     * The Core has just set this phone up after sign-in (`AccountRepository.prepare`), once per
     * sign-in: forced like [SWITCH_FAILED], because an earlier call may have answered `404`.
     */
    PREPARED(force = true),

    /** The RouteVPN tunnel completed its first handshake. */
    TUNNEL_CONNECTED,

    /** The phone moved to another network. */
    NETWORK_CHANGED,

    /** While the tunnel is up (shortly after it came up, then every 15 minutes). */
    PERIODIC,

    /**
     * A local switch to a server of the profile failed (part 2): skips the 60 s floor (still at
     * most one call per [RefreshPolicy.forceMinIntervalMillis], within the hourly budget and never
     * before a `Retry-After`).
     */
    SWITCH_FAILED(force = true),

    /**
     * Before a local switch while `features.local_switching` is off and the stored profile was not
     * confirmed recently ([NetworkProfileRepository.profileForSwitch]). Not forced.
     */
    SWITCH_CHECK,

    /** A live `/app/config` answer turned `features.local_switching` from true to false. Not forced. */
    FEATURE_OFF,

    /** The fleet's servers stayed silent and the Core refused the connect after them. Not forced. */
    CONNECT_REFUSED,

    /**
     * The VPN screen became visible with the tunnel down and an old Auto order or none
     * ([NetworkProfileRepository.refreshAutoOrder]). Not forced.
     */
    VISIBLE,

    /** The same shortly after the tunnel went down. Not forced. */
    TUNNEL_DOWN,
}

/** What [NetworkProfileRepository.refresh] did. */
enum class ProfileRefreshResult {
    /** `200`: a profile was stored (it may have no servers yet). */
    UPDATED,

    /** `304`: the stored profile is current; its fetch time was updated. */
    UNCHANGED,

    /** `404`: no profile for this device now; the stored one was removed. Not an error. */
    NOT_AVAILABLE,

    /** No call: not signed in, or this phone has no Core device id yet. */
    NO_DEVICE,

    /** No call: too soon (interval, hourly budget, or a `Retry-After` still running). */
    THROTTLED,

    /** `429` or `503`: no call before its `Retry-After`; the stored profile is kept. */
    RATE_LIMITED,

    /** `401` after the session manager's own refresh: the stored profile is kept. */
    UNAUTHENTICATED,

    /** No answer: the stored profile is kept. */
    NETWORK_ERROR,

    /** Any other answer, or the profile could not be stored: the stored profile is kept. */
    FAILED,
}

/**
 * Limits on profile requests. The Core allows 120 an hour per device (`304` and `404` included);
 * with these defaults the app sends at most [budget] an hour whatever the triggers do (network
 * flapping included).
 */
data class RefreshPolicy(
    /** Least time between two calls (any outcome), except for a forced refresh. */
    val minIntervalMillis: Long = 60_000L,
    /** Least time between two calls when the caller forces one ([RefreshReason.force]). */
    val forceMinIntervalMillis: Long = 5_000L,
    /**
     * Least time between calls after a `404` while `features.local_switching` is off: the fleet
     * is probably not offered to this account, so most calls would only answer `404` again.
     */
    val notAvailableIntervalMillis: Long = 15 * 60_000L,
    /** At most this many calls in any [budgetWindowMillis]. */
    val budget: Int = 30,
    val budgetWindowMillis: Long = 60 * 60_000L,
    /** Wait after a `429`/`503` without a usable `Retry-After`. */
    val defaultRetryAfterMillis: Long = 60_000L,
    /** A longer `Retry-After` is cut to this. */
    val maxRetryAfterMillis: Long = 60 * 60_000L,
    /**
     * While `features.local_switching` is off, a stored profile is used for a local switch only if
     * a `200`/`304` confirmed it at most this long ago (the kill switch, see
     * [NetworkProfileRepository.profileForSwitch]).
     */
    val confirmMaxAgeMillis: Long = 15 * 60_000L,
    /** The age from which the Auto order is asked for again ([NetworkProfileRepository.refreshAutoOrder]). */
    val autoOrderMaxAgeMillis: Long = 15 * 60_000L,
    /** Two clocks that disagree by less than this about the boot time mean the same boot. */
    val sameBootToleranceMillis: Long = 60_000L,
)

/**
 * The device's fleet network profile (ADR-0048 Phase 4), for the local region switch and the UI.
 * The only caller of `GET /devices/{id}/network`. Plain Kotlin, JVM-tested.
 *
 * - **Reading** ([current], [profile]) never calls the network. A profile is returned only if it
 *   belongs to this phone's current Core device id ([deviceId]) and the wall clock is before its
 *   `expires_at`; otherwise null.
 * - **Refreshing** ([refresh]): one call at a time (callers that arrive while a call runs wait and
 *   get its result), at most one call per [RefreshPolicy.minIntervalMillis] (failures count), at
 *   most [RefreshPolicy.budget] per hour, never before a `Retry-After`. Sends the stored `ETag` in
 *   `If-None-Match`. `200` stores the profile (without an Auto order of its own it keeps the
 *   stored one's, [NetworkProfile.withAutoRanksOf]), `304` keeps it and records the fetch time, `404`
 *   removes it (normal: the fleet is off for the account, or the device has no fleet address
 *   yet), `401` is left to `SessionManager` (which already refreshed the session or ended it),
 *   `429`/`503` and network errors keep it. The last call, the hour's calls, a `Retry-After` and
 *   "the last answer was `404`" are also stored ([RefreshLimits], kept by a `404` and sign-out) and
 *   read back at the first refresh of a process, so a restart bypasses none of them.
 * - **Device changes:** a stored profile of another device id is removed before the next call and
 *   is never returned; [clear] removes it at once (sign-out, re-registration).
 * - **[enabled]:** `features.local_switching` from `GET /app/config`, or a stored profile for this
 *   device (the last call answered `200`, or `304` after it): staff can get a profile while the
 *   feature is off for everyone else.
 * - **Kill switch ([profileForSwitch]):** while the flag is off, a stored profile is used for a local switch only if a
 *   `200`/`304` confirmed it within [RefreshPolicy.confirmMaxAgeMillis]; otherwise one non-forced
 *   refresh decides. So once a phone has read that the Core turned the feature off, it stops
 *   switching locally within that time (staff, who still get `200`, keep it). Auto ([profileForAuto]) follows the same rule
 *   without a request of its own. A process that starts afterwards still goes by the stored flag
 *   until its first `/app/config` answer, so it may make a local attempt; the servers no longer
 *   accept the device then, and the attempt ends at the Core.
 *
 * Nothing of a profile is logged: messages are fixed text with counts.
 *
 * @param fetch the call ([NetworkProfileApi.fetch]): device id and the `ETag` to send, or null.
 * @param deviceId this phone's Core device id, null before it registers (and after sign-out).
 * @param signedIn whether a session exists now (no call without one).
 * @param localSwitching `features.local_switching` (`AppInfoRepository.localSwitching`: the last
 *   answer, at a process start the stored one).
 * @param elapsedClock monotonic milliseconds (`SystemClock.elapsedRealtime`).
 * @param wallClock epoch milliseconds (`System.currentTimeMillis`).
 */
class NetworkProfileRepository(
    private val fetch: suspend (deviceId: String, etag: String?) -> NetworkProfileAnswer,
    private val cache: NetworkProfileCache,
    private val deviceId: Flow<String?>,
    private val signedIn: () -> Boolean,
    private val localSwitching: Flow<Boolean>,
    private val elapsedClock: () -> Long,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val policy: RefreshPolicy = RefreshPolicy(),
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private class Completed(val sequence: Long, val result: ProfileRefreshResult)

    /** Single flight: one refresh (check, call, store) at a time. */
    private val lock = Mutex()

    /** Every write to [cache]; [clear] takes only this one, so it never waits for a call. */
    private val writeLock = Mutex()

    // The fields below are read and written while holding [lock], except [generation] (also under [writeLock]).
    @Volatile
    private var sequence = 0L

    @Volatile
    private var lastCompleted: Completed? = null

    @Volatile
    private var generation = 0L

    private var lastCallAt: Long? = null
    private var restoredLimits = false
    private var retryNotBefore: Long? = null
    private var lastWasNotAvailable = false

    /** Monotonic time of the last `200`/`304` to a call of [refreshAutoOrder], with an order or not. */
    @Volatile
    private var orderCheckedAt: Long? = null
    private val calls = ArrayDeque<Long>()

    /** The stored entry when it belongs to the current device id (expired or not). */
    private val ownEntry: Flow<CachedNetworkProfile?> = combine(cache.cached, deviceId) { entry, id ->
        entry?.takeIf { id != null && it.deviceId.equals(id, ignoreCase = true) }
    }.distinctUntilChanged()

    /**
     * The usable profile: for this device, not expired; null otherwise. Emits on every change and
     * turns to null when the profile expires. Never calls the network.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val profile: Flow<NetworkProfile?> = ownEntry
        .map { it?.profile }
        .distinctUntilChanged()
        .transformLatest { profile ->
            val left = if (profile == null) 0L else profile.expiresAtMillis - wallClock()
            if (profile == null || left <= 0L) {
                emit(null)
            } else {
                emit(profile)
                delay(left)
                emit(null)
            }
        }
        .distinctUntilChanged()

    /** Whether local switching may be offered: the app config flag, or a stored profile for this device. */
    val enabled: Flow<Boolean> = combine(localSwitching, ownEntry) { flag, entry -> flag || entry != null }
        .distinctUntilChanged()

    /** The usable profile now (see [profile]); null when there is none. No network I/O. */
    suspend fun current(): NetworkProfile? {
        val entry = readOwnEntry() ?: return null
        return entry.profile.takeIf { it.isUsableAt(wallClock()) }
    }

    /**
     * The profile a local switch may use now: [current] while `features.local_switching` is on.
     * While it is off, only a profile a `200`/`304` confirmed within
     * [RefreshPolicy.confirmMaxAgeMillis] (same boot); otherwise one non-forced refresh
     * ([RefreshReason.SWITCH_CHECK]) decides, and anything but `200`/`304` means null (the Core
     * path). May call the network only in that last case.
     */
    suspend fun profileForSwitch(): NetworkProfile? {
        if (localSwitchingNow()) return current()
        val entry = readOwnEntry() ?: return null
        if (confirmedRecently(entry)) return current()
        val result = refresh(RefreshReason.SWITCH_CHECK)
        if (result != ProfileRefreshResult.UPDATED && result != ProfileRefreshResult.UNCHANGED) return null
        return current()
    }

    /**
     * The profile a connect with Auto may use now: the rule of [profileForSwitch], but without a
     * request. While the flag is off and the stored profile is not confirmed, null at once (the
     * Core picks a server just as well).
     */
    suspend fun profileForAuto(): NetworkProfile? {
        if (localSwitchingNow()) return current()
        val entry = readOwnEntry() ?: return null
        return if (confirmedRecently(entry)) current() else null
    }

    /**
     * One non-forced refresh when the stored profile has no Auto order, or one that no answer
     * brought or confirmed within [RefreshPolicy.autoOrderMaxAgeMillis]; null when there was nothing
     * to do (also without a stored profile: the other triggers bring the first one). Call it only
     * while the tunnel is down: through the VPN the Core may not see where the phone is and then
     * leaves the order out, so how old the profile is does not tell how old its order is.
     *
     * An answer without an order (an older Core, an unknown place) counts as checked for the same
     * time, so that it is not asked for on every occasion, but only if [tunnelDown] was true before
     * and after the call: otherwise it may have gone through the VPN.
     */
    suspend fun refreshAutoOrder(reason: RefreshReason, tunnelDown: suspend () -> Boolean): ProfileRefreshResult? =
        if (needsAutoOrder()) refresh(reason, tunnelDown) else null

    /** Whether [refreshAutoOrder] would ask now. */
    suspend fun needsAutoOrder(): Boolean {
        val entry = readOwnEntry() ?: return false
        return !(isSameBoot(entry) && isRecent(entry.ranksAtElapsedMillis, policy.autoOrderMaxAgeMillis)) &&
            !isRecent(orderCheckedAt, policy.autoOrderMaxAgeMillis)
    }

    /** A `200`/`304` confirmed [entry] within [RefreshPolicy.confirmMaxAgeMillis], in this boot. */
    private fun confirmedRecently(entry: CachedNetworkProfile): Boolean =
        isSameBoot(entry) && isRecent(entry.fetchedAtElapsedMillis, policy.confirmMaxAgeMillis)

    /** Whether [entry]'s monotonic times count now: they start again at every boot. */
    private fun isSameBoot(entry: CachedNetworkProfile): Boolean =
        isSameBoot(entry.fetchedAtMillis, entry.fetchedAtElapsedMillis)

    /** Both clocks read at one moment ([wall], [elapsed]) give the boot time they give now. */
    private fun isSameBoot(wall: Long, elapsed: Long?): Boolean {
        val now = elapsedClock()
        return elapsed != null && elapsed in 1..now &&
            kotlin.math.abs((wallClock() - now) - (wall - elapsed)) < policy.sameBootToleranceMillis
    }

    private fun isRecent(at: Long?, maxAgeMillis: Long): Boolean {
        val now = elapsedClock()
        return at != null && at in 1..now && now - at <= maxAgeMillis
    }

    /** Wall-clock time of the last `200`/`304` for this device's stored profile, or null. */
    suspend fun lastFetchedAtMillis(): Long? = readOwnEntry()?.fetchedAtMillis

    /**
     * Asks the Core for the profile if the policy allows a call now (see the class comment) and
     * stores the outcome. Never throws (except cancellation); every trigger goes through here.
     */
    suspend fun refresh(reason: RefreshReason): ProfileRefreshResult = refresh(reason, null)

    /** @param tunnelDown for [refreshAutoOrder]: whether the call goes over the phone's own network. */
    private suspend fun refresh(reason: RefreshReason, tunnelDown: (suspend () -> Boolean)?): ProfileRefreshResult {
        val seen = sequence
        return lock.withLock {
            // A call finished while this caller waited: its answer is as fresh as a new one.
            lastCompleted?.takeIf { it.sequence != seen }?.let { return@withLock it.result }
            if (!signedIn()) return@withLock ProfileRefreshResult.NO_DEVICE
            val id = readDeviceId() ?: return@withLock ProfileRefreshResult.NO_DEVICE
            var entry = readEntry()
            if (entry != null && !entry.deviceId.equals(id, ignoreCase = true)) {
                // Stored for another device id (re-registration): never sent, never returned.
                clear()
                entry = null
            }
            val now = elapsedClock()
            restoreLimits(entry, now)
            if (!mayCall(reason, now)) return@withLock ProfileRefreshResult.THROTTLED
            lastCallAt = now
            calls.addLast(now)
            // Stored before the call: a crash or kill during it still counts.
            persistLimits()
            val writes = generation
            val downBefore = tunnelDown?.invoke() ?: false
            val answer = try {
                fetch(id, entry?.etag)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Network profile request failed", e)
                NetworkProfileAnswer.Failed(null)
            }
            val result = apply(answer, id, entry, writes)
            val answered = result == ProfileRefreshResult.UPDATED || result == ProfileRefreshResult.UNCHANGED
            if (answered && downBefore && tunnelDown?.invoke() == true) orderCheckedAt = elapsedClock()
            persistLimits()
            sequence += 1
            lastCompleted = Completed(sequence, result)
            result
        }
    }

    /** Removes the stored profile (sign-out, a new device id). Does not wait for a call in flight; its answer is dropped. */
    suspend fun clear() {
        writeLock.withLock {
            generation += 1
            orderCheckedAt = null
            try {
                cache.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Could not clear the stored network profile", e)
            }
        }
    }

    private suspend fun apply(answer: NetworkProfileAnswer, id: String, entry: CachedNetworkProfile?, writes: Long): ProfileRefreshResult =
        when (answer) {
            is NetworkProfileAnswer.Fresh -> {
                lastWasNotAvailable = false
                if (answer.droppedServers > 0) log("Network profile: ${answer.droppedServers} server(s) dropped by the checks", null)
                val profile = if (entry == null) answer.profile else answer.profile.withAutoRanksOf(entry.profile)
                val own = answer.profile.hasAutoRanks
                val stored = store(writes, id) {
                    val now = elapsedClock()
                    val ranksAt = if (own) now else entry?.takeIf { profile.hasAutoRanks && isSameBoot(it) }?.ranksAtElapsedMillis
                    CachedNetworkProfile(profile, answer.etag, wallClock(), now, own, ranksAt)
                }
                if (stored) ProfileRefreshResult.UPDATED else ProfileRefreshResult.FAILED
            }
            NetworkProfileAnswer.NotModified -> {
                lastWasNotAvailable = false
                if (entry == null) {
                    ProfileRefreshResult.FAILED
                } else {
                    val stored = store(writes, id) {
                        val now = elapsedClock()
                        entry.copy(
                            fetchedAtMillis = wallClock(),
                            fetchedAtElapsedMillis = now,
                            // Only the answer the ETag belongs to is confirmed, not a carried-over order.
                            ranksAtElapsedMillis = if (entry.ownRanks) now else entry.ranksAtElapsedMillis.takeIf { isSameBoot(entry) },
                        )
                    }
                    if (stored) ProfileRefreshResult.UNCHANGED else ProfileRefreshResult.FAILED
                }
            }
            NetworkProfileAnswer.NotAvailable -> {
                lastWasNotAvailable = true
                clear()
                ProfileRefreshResult.NOT_AVAILABLE
            }
            NetworkProfileAnswer.Unauthenticated -> ProfileRefreshResult.UNAUTHENTICATED
            is NetworkProfileAnswer.RetryLater -> {
                val wait = (answer.retryAfterMillis ?: policy.defaultRetryAfterMillis).coerceIn(0L, policy.maxRetryAfterMillis)
                retryNotBefore = elapsedClock() + wait
                log("Network profile: refused with ${answer.status}; waiting ${wait / 1000} s", null)
                ProfileRefreshResult.RATE_LIMITED
            }
            is NetworkProfileAnswer.NetworkError -> ProfileRefreshResult.NETWORK_ERROR
            is NetworkProfileAnswer.Failed -> {
                log("Network profile: unusable answer (${answer.status ?: "no status"})", null)
                ProfileRefreshResult.FAILED
            }
        }

    /**
     * Writes [entry] unless [clear] ran since the call started ([writes]) or the device id changed
     * (sign-out or re-registration while the call ran). True if written.
     */
    private suspend fun store(writes: Long, id: String, entry: () -> CachedNetworkProfile): Boolean = writeLock.withLock {
        if (generation != writes || readDeviceId()?.equals(id, ignoreCase = true) != true) return@withLock false
        try {
            cache.save(entry())
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not store the network profile", e)
            false
        }
    }

    private suspend fun mayCall(reason: RefreshReason, now: Long): Boolean {
        retryNotBefore?.let { if (now < it) return false }
        while (calls.isNotEmpty() && now - calls.first() >= policy.budgetWindowMillis) calls.removeFirst()
        if (calls.size >= policy.budget) return false
        val last = lastCallAt ?: return true
        val interval = when {
            reason.force -> policy.forceMinIntervalMillis
            lastWasNotAvailable && !localSwitchingNow() -> policy.notAvailableIntervalMillis
            else -> policy.minIntervalMillis
        }
        return now - last >= interval
    }

    /**
     * Once per process: the stored [RefreshLimits] (last call, the hour's calls, `Retry-After`,
     * "last was 404") and a profile fetched earlier in this boot count, so restarts cannot bypass
     * the interval, the budget or a `Retry-After`. Elapsed times of the same boot are used as they
     * are; after a reboot (the boot time the two clocks give differs) the wall clock converts them.
     */
    private suspend fun restoreLimits(entry: CachedNetworkProfile?, now: Long) {
        if (restoredLimits) return
        restoredLimits = true
        if (entry != null && lastCallAt == null && isSameBoot(entry)) lastCallAt = entry.fetchedAtElapsedMillis
        val limits = try {
            cache.limits()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not read the stored refresh limits", e)
            null
        } ?: return
        val wallNow = wallClock()
        // Elapsed-clock equivalent of a wall-clock time in the past (never in the future).
        fun fromWall(wall: Long): Long = now - (wallNow - wall).coerceAtLeast(0L)
        val lastWall = limits.lastCallWallMillis
        if (lastWall != null) {
            val lastElapsed = limits.lastCallElapsedMillis
            val restored = if (lastElapsed != null && isSameBoot(lastWall, lastElapsed)) lastElapsed else fromWall(lastWall)
            lastCallAt = maxOf(lastCallAt ?: Long.MIN_VALUE, restored)
        }
        limits.retryNotBeforeWallMillis?.let { wall ->
            val left = (wall - wallNow).coerceAtMost(policy.maxRetryAfterMillis)
            if (left > 0L) retryNotBefore = maxOf(retryNotBefore ?: Long.MIN_VALUE, now + left)
        }
        val restoredCalls = limits.callsWallMillis
            .filter { wallNow - it < policy.budgetWindowMillis }
            .map(::fromWall)
            .sorted()
        if (restoredCalls.isNotEmpty()) {
            val merged = (restoredCalls + calls).sorted()
            calls.clear()
            calls.addAll(merged)
        }
        lastWasNotAvailable = lastWasNotAvailable || limits.lastWasNotAvailable
    }

    /** Stores the limits for the next process. Elapsed times become wall-clock times here. */
    private suspend fun persistLimits() {
        val now = elapsedClock()
        val wallNow = wallClock()
        fun toWall(elapsed: Long): Long = wallNow - (now - elapsed)
        val limits = RefreshLimits(
            lastCallWallMillis = lastCallAt?.let(::toWall),
            lastCallElapsedMillis = lastCallAt,
            retryNotBeforeWallMillis = retryNotBefore?.takeIf { it > now }?.let(::toWall),
            callsWallMillis = calls.map(::toWall),
            lastWasNotAvailable = lastWasNotAvailable,
        )
        try {
            cache.saveLimits(limits)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not store the refresh limits", e)
        }
    }

    private suspend fun localSwitchingNow(): Boolean = try {
        localSwitching.first()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    private suspend fun readOwnEntry(): CachedNetworkProfile? {
        val id = readDeviceId() ?: return null
        return readEntry()?.takeIf { it.deviceId.equals(id, ignoreCase = true) }
    }

    private suspend fun readDeviceId(): String? = try {
        deviceId.first()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Could not read the device id", e)
        null
    }

    private suspend fun readEntry(): CachedNetworkProfile? = try {
        cache.get()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Could not read the stored network profile", e)
        null
    }
}
