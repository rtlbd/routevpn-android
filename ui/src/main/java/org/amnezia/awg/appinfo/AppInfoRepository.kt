/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto

/**
 * The single owner of `GET /app/config` (no session needed). Every screen asks here: the login
 * screen's update check (`AppUpdateCheck`), the VPN screen's version check (`VpnController`
 * through its `VpnAccountSource` port) and the screens that show links or texts.
 *
 * - **One call at a time:** callers that arrive while a call runs wait for it and share its
 *   result, success or not. A success is reused for [ttlMillis]; a failure is never reused by a
 *   later caller.
 * - **Live result for the version check:** [appConfig] returns what the Core answered (or the
 *   failure). The stored copy is never turned into an [AppConfigDto]: it holds no version fields
 *   and cannot ask for, or skip, a forced update.
 * - **Links, texts, notices, banners and page versions:** an answer that carries a `links`, `about`,
 *   `login`, `home` or `pages` block replaces that block in [store] (a field null in the answer becomes null); an
 *   answer without them (a Core older than these keys) or with them null (the Core could not read
 *   its record) keeps the stored copy. [appInfo] shows the stored copy.
 * - **Google Play build:** [rule] is set there and changes everything handed out ([appInfo], [get],
 *   [appConfig]); it is null in the other builds. The store keeps what the Core sent.
 * - **Features:** [localSwitching] follows `features.local_switching` of the last successful
 *   answer in this process ([AppFeatures]: absent or malformed means false). Until there is one it
 *   is the stored value of the last answer, for at most [LOCAL_SWITCHING_MAX_AGE_MILLIS], so that a
 *   connect right after opening the app can be local, also while the Core cannot be reached.
 *   `prepare_connect` is never taken from storage.
 * - **Failures never lock anyone out:** an exception from [fetch] becomes
 *   [ApiResult.UnexpectedResponse]; a store failure is logged (fixed text) and the live result is
 *   still returned.
 *
 * Plain Kotlin, JVM-tested.
 *
 * @param fetch the raw call (`AccountRepository.appConfig`).
 * @param clock monotonic milliseconds (SystemClock.elapsedRealtime on Android).
 * @param onApiHosts gets the `api` block of every answer (`ApiHosts.learn`).
 * @param wallClock epoch milliseconds, for the age of the stored flag.
 */
class AppInfoRepository(
    private val fetch: suspend () -> ApiResult<AppConfigDto>,
    private val store: AppInfoStore,
    private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
    private val ttlMillis: Long = TTL_MILLIS,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
    private val rule: GooglePlayRule? = null,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val onApiHosts: (JsonElement?) -> Unit = {},
) {
    private class Fetched(val sequence: Long, val at: Long, val result: ApiResult<AppConfigDto>)

    private val lock = Mutex()

    @Volatile
    private var sequence = 0L

    @Volatile
    private var last: Fetched? = null

    /** `features.local_switching` of the last successful answer in this process, null before the first. */
    private val liveLocalSwitching = MutableStateFlow<Boolean?>(null)

    /**
     * `features.local_switching`: the last successful answer of this process (false when the Core
     * does not send it; a failure keeps the previous value). Before the first one, the stored value
     * of the last process that got one; false when that is missing, older than
     * [LOCAL_SWITCHING_MAX_AGE_MILLIS], from the future or unreadable.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val localSwitching: Flow<Boolean> = liveLocalSwitching.flatMapLatest { live ->
        if (live != null) {
            flowOf(live)
        } else {
            store.localSwitching.map { it?.isOnAt(wallClock(), LOCAL_SWITCHING_MAX_AGE_MILLIS) ?: false }
        }
    }.distinctUntilChanged()

    /** The stored links and texts (validated); [AppInfo.EMPTY] until a Core sends them. */
    val appInfo: Flow<AppInfo> = store.appInfo.map(::ruled)

    /** The stored links and texts once. */
    suspend fun get(): AppInfo = try {
        ruled(store.get())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Could not read the stored app info", e)
        AppInfo.EMPTY
    }

    /**
     * `GET /app/config`: a success younger than [ttlMillis], the result of the call running now,
     * or a new call. Never throws (except cancellation).
     */
    suspend fun appConfig(): ApiResult<AppConfigDto> {
        val seen = sequence
        return lock.withLock {
            val previous = last
            if (previous != null) {
                // A call finished while this caller waited for the lock: share its result.
                if (previous.sequence != seen) return@withLock previous.result
                if (previous.result is ApiResult.Success && clock() - previous.at < ttlMillis) return@withLock previous.result
            }
            val answer = call()
            if (answer is ApiResult.Success) persist(answer.value)
            val result = if (rule != null && answer is ApiResult.Success) ApiResult.Success(rule.apply(answer.value)) else answer
            val next = sequence + 1
            last = Fetched(next, clock(), result)
            sequence = next
            result
        }
    }

    /** Fetches (or reuses within the TTL) so [appInfo] is up to date; the result is not needed. */
    suspend fun refresh() {
        appConfig()
    }

    /**
     * `features.prepare_connect` as the Core says now (within the TTL); false when it cannot be
     * reached, so nothing is ever prepared on a guess.
     */
    suspend fun prepareConnect(): Boolean =
        (appConfig() as? ApiResult.Success)?.let { AppFeatures.prepareConnect(it.value.features) } ?: false

    private fun ruled(info: AppInfo): AppInfo = rule?.apply(info) ?: info

    private suspend fun call(): ApiResult<AppConfigDto> = try {
        fetch()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ApiResult.UnexpectedResponse(null, e)
    }

    private suspend fun persist(config: AppConfigDto) {
        val localSwitching = AppFeatures.localSwitching(config.features)
        // First: an answer that turns it off counts at once, whatever the store does.
        liveLocalSwitching.value = localSwitching
        onApiHosts(config.api)
        try {
            store.setLocalSwitching(StoredFlag(localSwitching, wallClock()))
            store.update(config.links, config.about, config.login, config.home, config.pages)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The screens keep the previous copy; the version check still gets the live answer.
            log("Could not store the app info", e)
        }
    }

    companion object {
        /** How long a successful answer is reused. */
        const val TTL_MILLIS = 5 * 60 * 1000L

        /** How long the stored `features.local_switching` stands in for a live answer. */
        const val LOCAL_SWITCHING_MAX_AGE_MILLIS = 7 * 24 * 60 * 60 * 1000L

        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
