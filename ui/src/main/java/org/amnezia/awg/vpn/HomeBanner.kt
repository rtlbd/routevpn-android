/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest
import org.amnezia.awg.appinfo.AppBanner

/**
 * Which banner the VPN screen shows below the plan: the stored one, until it ends or the user
 * closes it. A closed banner stays closed (also after a restart and a sign-out) until its content
 * changes; see [AppBanner.identity]. Plain Kotlin, JVM-tested.
 *
 * @param banner the Core's banner (`AppInfo.homeBanner`), null for none.
 * @param closed the stored identity of the banner closed last (`AppInfoStore.closedHomeBanner`).
 * @param saveClosed stores that identity.
 * @param now wall clock in epoch milliseconds, which [AppBanner.endsAt] is compared with.
 */
class HomeBanner(
    banner: Flow<AppBanner?>,
    closed: Flow<String?>,
    private val saveClosed: suspend (String) -> Unit,
    private val now: () -> Long,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    /** Closed in this process: hides it at once, and also when it could not be stored. */
    private val closedNow = MutableStateFlow<String?>(null)

    /** The banner to show, null for none. Waits for the banner's end only while collected. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val shown: Flow<AppBanner?> = combine(banner, closed, closedNow) { current, stored, inProcess ->
        current?.takeIf { it.identity != stored && it.identity != inProcess }
    }.distinctUntilChanged().transformLatest { current ->
        if (current != null && current.isCurrent(now())) {
            emit(current)
            val end = current.endsAt ?: return@transformLatest
            while (current.isCurrent(now())) pause(untilEnd(end))
        }
        emit(null)
    }.distinctUntilChanged()

    suspend fun close(banner: AppBanner) {
        val identity = banner.identity
        closedNow.value = identity
        try {
            saveClosed(identity)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not store the closed banner", e)
        }
    }

    /** At most a day, so that a changed clock is noticed and a very far end cannot overflow. */
    private fun untilEnd(endsAt: Long): Long {
        val millis = now()
        val seconds = endsAt - Math.floorDiv(millis, 1000L)
        return seconds.coerceAtMost(MAX_PAUSE_SECONDS) * 1000 - Math.floorMod(millis, 1000L)
    }

    private companion object {
        const val MAX_PAUSE_SECONDS = 24 * 60 * 60L
    }
}
