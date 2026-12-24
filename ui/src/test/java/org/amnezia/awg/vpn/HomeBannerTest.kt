/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.amnezia.awg.appinfo.AppBanner
import org.amnezia.awg.appinfo.LocalText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class HomeBannerTest {
    private val offer = AppBanner(AppBanner.Style.OFFER, AppBanner.Icon.MOON, null, LocalText("Eid offer", "ঈদ অফার"), null)
    private val core = MutableStateFlow<AppBanner?>(offer)
    private val stored = MutableStateFlow<String?>(null)
    private var clock = 1_000_000L
    private val pauses = mutableListOf<Long>()
    private val logged = mutableListOf<String>()

    private fun homeBanner(save: suspend (String) -> Unit = { stored.value = it }) = HomeBanner(
        banner = core,
        closed = stored,
        saveClosed = save,
        now = { clock },
        log = { message, _ -> logged += message },
        pause = { millis ->
            pauses += millis
            clock += millis
        },
    )

    private fun HomeBanner.now() = runBlocking { withTimeout(5_000) { shown.first() } }

    @Test
    fun showsWhatTheCoreHas() {
        val home = homeBanner()
        assertEquals(offer, home.now())
        core.value = null
        assertNull(home.now())
    }

    @Test
    fun aClosedBannerStaysClosedUntilItsContentChanges() = runBlocking {
        homeBanner().close(offer)
        // A new process: only what was stored counts.
        val home = homeBanner()
        assertNull(home.now())
        core.value = offer.copy(endsAt = 5_000)
        assertNull("only its end moved", home.now())
        val changed = offer.copy(url = "https://example.com/")
        core.value = changed
        assertEquals(changed, home.now())
    }

    @Test
    fun closingHidesItEvenWhenItCannotBeStored() = runBlocking {
        val home = homeBanner(save = { throw IOException("disk full") })
        home.close(offer)
        assertNull(home.now())
        assertEquals(1, logged.size)
        assertFalse(logged.single().contains("Eid"))
    }

    @Test
    fun anEndedStoredBannerIsNotShown() {
        core.value = offer.copy(endsAt = clock / 1000)
        assertNull(homeBanner().now())
    }

    @Test
    fun hidesWhenItEndsWithoutPolling() = runBlocking {
        clock = 1_000_250
        val ending = offer.copy(endsAt = 1_060)
        core.value = ending
        assertEquals(listOf(ending, null), withTimeout(5_000) { homeBanner().shown.take(2).toList() })
        assertEquals(listOf(59_750L), pauses)
    }

    @Test
    fun aFarEndIsWaitedForADayAtATime() = runBlocking {
        val day = 24 * 60 * 60L
        val far = offer.copy(endsAt = clock / 1000 + 2 * day + 60)
        core.value = far
        assertEquals(listOf(far, null), withTimeout(5_000) { homeBanner().shown.take(2).toList() })
        assertEquals(listOf(day * 1000, day * 1000, 60_000L), pauses)
        // The latest time that can be stored does not overflow (a pause must stay positive).
        pauses.clear()
        core.value = offer.copy(endsAt = Long.MAX_VALUE)
        val stopped = HomeBanner(core, stored, {}, { clock }, pause = { pauses += it; awaitCancellation() })
        withTimeoutOrNull(200) { stopped.shown.collect {} }
        assertEquals(listOf(day * 1000), pauses)
    }
}
