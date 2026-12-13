/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.amnezia.awg.backend.BackendException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Locale

/** The split-tunnelling screen's logic (SplitTunnelScreenController) with fake store, applier and catalog. */
class SplitTunnelScreenControllerTest {
    private class FakeStore(initial: SplitTunnelSetting) : SplitTunnelSettingStore {
        /** What the screen sees; behind [stored] while [lagging]. */
        val flow = MutableStateFlow(initial)
        var failure: Exception? = null
        var writes = 0

        /** While true, writes are stored but [flow] does not show them yet (a write not yet committed). */
        var lagging = false

        /** What is stored; equals [flow] unless [lagging]. */
        var stored = initial
            private set
        override val setting: Flow<SplitTunnelSetting> = flow

        override suspend fun update(transform: (SplitTunnelSetting) -> SplitTunnelSetting): SplitTunnelSetting {
            failure?.let { throw it }
            writes++
            return transform(stored).also {
                stored = it
                if (!lagging) flow.value = it
            }
        }

        /** The writes held back while [lagging] are committed and shown. */
        fun catchUp() {
            lagging = false
            flow.value = stored
        }
    }

    /** The applier: [change] writes to [store] at once (as the real one does, in its own scope). */
    private class FakeApplies(val store: FakeStore) : SplitTunnelApplies {
        val emitted = MutableSharedFlow<SplitTunnelApplyOutcome>(extraBufferCapacity = 8)
        var schedules = 0
        var flushes = 0
        var applies = 0
        var pending: Deferred<SplitTunnelApplyOutcome>? = null
        override val outcomes: Flow<SplitTunnelApplyOutcome> = emitted

        override fun change(transform: (SplitTunnelSetting) -> SplitTunnelSetting) {
            try {
                runBlocking { store.update(transform) }
                schedules++
            } catch (e: Exception) {
                emitted.tryEmit(SplitTunnelApplyOutcome.SaveFailed(e))
            }
        }

        override fun flush(): Deferred<SplitTunnelApplyOutcome>? {
            flushes++
            return pending
        }

        override suspend fun applyNow(): SplitTunnelApplyOutcome {
            applies++
            return SplitTunnelApplyOutcome.Reconnected.also { emitted.emit(it) }
        }
    }

    private class FakeCatalog(var apps: List<AppEntry>) : AppCatalog {
        val calls = mutableListOf<Pair<Boolean, Set<String>>>()
        var failure: Exception? = null

        override suspend fun load(includeSystem: Boolean, extra: Set<String>): List<AppEntry> {
            calls += includeSystem to extra
            failure?.let { throw it }
            return if (includeSystem) apps else apps.filter { it.launchable || it.packageName in extra }
        }
    }

    private class Run(val scope: CoroutineScope, initial: SplitTunnelSetting) {
        val bank = AppEntry("com.example.bank", "bKash", launchable = true, system = false)
        val browser = AppEntry("com.example.browser", "Chrome", launchable = true, system = false)
        val webView = AppEntry("com.example.webview", "WebView", launchable = false, system = true)
        val store = FakeStore(initial)
        val applies = FakeApplies(store)
        val catalog = FakeCatalog(listOf(bank, browser, webView))
        val logged = mutableListOf<String>()
        val notices = mutableListOf<SplitTunnelNotice>()
        lateinit var controller: SplitTunnelScreenController

        fun start() {
            controller = SplitTunnelScreenController(scope, store, applies, catalog, { Locale.ENGLISH }) { message, _ -> logged += message }
            scope.launch { controller.notices.collect { notices += it } }
        }

        val state get() = controller.state.value

        fun shown(): List<String> = state.rows.filterIsInstance<SplitTunnelRow.App>().map { it.app.packageName }

        fun selected(): List<String> =
            state.rows.filterIsInstance<SplitTunnelRow.App>().filter { it.selected }.map { it.app.packageName }

        suspend fun settle() = repeat(50) { yield() }
    }

    private fun screenTest(
        initial: SplitTunnelSetting = SplitTunnelSetting(enabled = true),
        start: Boolean = true,
        block: suspend Run.() -> Unit,
    ) = runBlocking {
        val job = SupervisorJob()
        try {
            Run(CoroutineScope(coroutineContext + job), initial).run {
                if (start) {
                    start()
                    settle()
                }
                block()
            }
        } finally {
            job.cancel()
        }
    }

    @Test
    fun readsTheSettingThenListsTheApps() = screenTest(
        SplitTunnelSetting(enabled = true, excluded = setOf("com.example.webview"), included = setOf("com.example.browser")),
    ) {
        assertTrue(state.ready)
        assertTrue(state.enabled)
        // The stored choices of both modes are read too, so a chosen app without an icon is listed.
        assertEquals(listOf(false to setOf("com.example.webview", "com.example.browser")), catalog.calls)
        assertEquals(listOf(webView.packageName, bank.packageName, browser.packageName), shown())
        assertEquals(listOf(webView.packageName), selected())
    }

    @Test
    fun aTappedAppIsStoredInTheModeOnScreenAndApplied() = screenTest {
        controller.toggleApp(bank.packageName)
        settle()
        assertEquals(setOf(bank.packageName), store.flow.value.excluded)
        assertEquals(1, applies.schedules)
        assertEquals(listOf(bank.packageName), selected())

        controller.setMode(SplitTunnelMode.INCLUDE)
        settle()
        controller.toggleApp(browser.packageName)
        settle()
        // Each mode keeps its own list.
        assertEquals(setOf(bank.packageName), store.flow.value.excluded)
        assertEquals(setOf(browser.packageName), store.flow.value.included)
        assertEquals(listOf(browser.packageName), selected())
        assertEquals(3, applies.schedules)
    }

    @Test
    fun twoTapsOnTheSameAppEndWhereTheyStarted() = screenTest {
        controller.toggleApp(bank.packageName)
        controller.toggleApp(bank.packageName)
        settle()
        assertTrue(store.flow.value.excluded.isEmpty())
        assertEquals(2, applies.schedules)
    }

    @Test
    fun theMasterSwitchAndModesAreStored() = screenTest(SplitTunnelSetting.DEFAULT) {
        assertFalse(state.enabled)
        assertTrue(state.rows.isEmpty())
        controller.toggleEnabled()
        settle()
        assertTrue(store.flow.value.enabled)
        assertTrue(state.enabled)
        assertEquals(listOf(bank.packageName, browser.packageName), shown())

        controller.setMode(SplitTunnelMode.INCLUDE)
        settle()
        assertEquals(SplitTunnelMode.INCLUDE, state.mode)
        assertTrue(state.includeEmptyWarning)
        val before = store.stored
        // Picking the mode that is already on stores the same setting (the apply then finds
        // nothing to change).
        controller.setMode(SplitTunnelMode.INCLUDE)
        settle()
        assertEquals(before, store.stored)
        assertEquals(SplitTunnelMode.INCLUDE, state.mode)
    }

    @Test
    fun aQuickTapBackToTheOldModeIsNotLost() = screenTest {
        // The stored setting has not caught up with the first tap yet when the second one comes.
        store.lagging = true
        controller.setMode(SplitTunnelMode.INCLUDE)
        settle()
        assertEquals(SplitTunnelMode.EXCLUDE, state.mode)
        controller.setMode(SplitTunnelMode.EXCLUDE)
        settle()
        store.catchUp()
        settle()
        // The last tap wins.
        assertEquals(SplitTunnelMode.EXCLUDE, store.stored.mode)
        assertEquals(SplitTunnelMode.EXCLUDE, state.mode)
    }

    @Test
    fun anAppTappedRightAfterAModeTapGoesToTheNewModesList() = screenTest {
        store.lagging = true
        controller.setMode(SplitTunnelMode.INCLUDE)
        controller.toggleApp(browser.packageName)
        settle()
        store.catchUp()
        settle()
        assertEquals(setOf(browser.packageName), store.stored.included)
        assertTrue(store.stored.excluded.isEmpty())
        assertEquals(listOf(browser.packageName), selected())
    }

    @Test
    fun systemAppsAreReadOnceWhenFirstShown() = screenTest {
        assertEquals(listOf(bank.packageName, browser.packageName), shown())
        controller.toggleShowSystem()
        settle()
        assertTrue(state.showSystem)
        assertEquals(listOf(false to emptySet<String>(), true to emptySet<String>()), catalog.calls)
        assertEquals(listOf(bank.packageName, browser.packageName, webView.packageName), shown())

        controller.toggleShowSystem()
        settle()
        controller.toggleShowSystem()
        settle()
        assertEquals(2, catalog.calls.size)
        // Not a setting: nothing is stored or applied.
        assertEquals(0, store.writes)
        assertEquals(0, applies.schedules)
    }

    @Test
    fun reloadingKeepsTheSystemAppsOnceRead() = screenTest {
        controller.toggleShowSystem()
        settle()
        controller.reloadApps()
        settle()
        assertEquals(true, catalog.calls.last().first)
    }

    @Test
    fun searchFiltersWithoutStoringAnything() = screenTest {
        controller.setQuery("chr")
        settle()
        assertEquals(listOf(SplitTunnelRow.Header(AppGroup.RESULTS, 1)), state.rows.filterIsInstance<SplitTunnelRow.Header>())
        assertEquals(listOf(browser.packageName), shown())
        controller.setQuery("")
        settle()
        assertEquals(2, shown().size)
        assertEquals(0, store.writes)
    }

    @Test
    fun applyResultsBecomeNotices() = screenTest {
        val error = BackendException(BackendException.Reason.UNABLE_TO_START_VPN)
        applies.emitted.emit(SplitTunnelApplyOutcome.Reconnected)
        applies.emitted.emit(SplitTunnelApplyOutcome.Saved(TunnelAppsUpdate.SAVED))
        applies.emitted.emit(SplitTunnelApplyOutcome.Saved(TunnelAppsUpdate.NO_TUNNEL))
        applies.emitted.emit(SplitTunnelApplyOutcome.Unchanged)
        applies.emitted.emit(SplitTunnelApplyOutcome.Failed(error))
        settle()
        assertEquals(
            listOf(
                SplitTunnelNotice.Reconnected,
                SplitTunnelNotice.Saved,
                SplitTunnelNotice.Saved,
                SplitTunnelNotice.ApplyFailed(error),
            ),
            notices,
        )
    }

    @Test
    fun aFailedWriteIsReportedAndNotApplied() = screenTest {
        store.failure = IOException("disk full")
        controller.toggleApp(bank.packageName)
        settle()
        assertEquals(listOf<SplitTunnelNotice>(SplitTunnelNotice.SaveFailed), notices)
        assertEquals(0, applies.schedules)
        assertTrue(selected().isEmpty())
        assertTrue(logged.none { it.contains(bank.packageName) })
    }

    @Test
    fun changesGoThroughTheApplierNotTheScreensScope() = screenTest {
        // The write and the apply belong to the applier (application scope): the screen's scope
        // ending right after a tap cannot leave the change stored but never applied.
        controller.toggleApp(bank.packageName)
        scope.coroutineContext.cancelChildren()
        assertEquals(setOf(bank.packageName), store.flow.value.excluded)
        assertEquals(1, applies.schedules)
    }

    @Test
    fun leavingRunsTheWaitingApplyAndHandsBackItsResult() = screenTest {
        assertEquals(null, controller.leave())
        val pending = CompletableDeferred<SplitTunnelApplyOutcome>(SplitTunnelApplyOutcome.Reconnected)
        applies.pending = pending
        assertSame(pending, controller.leave())
        assertEquals(2, applies.flushes)
    }

    @Test
    fun noticesWaitWhileTheScreenIsRecreated() = runBlocking {
        val job = SupervisorJob()
        try {
            Run(CoroutineScope(coroutineContext + job), SplitTunnelSetting(enabled = true)).run {
                controller = SplitTunnelScreenController(scope, store, applies, catalog, { Locale.ENGLISH })
                settle()
                // Rotation: no screen collects, yet the result is kept for the new one.
                applies.emitted.emit(SplitTunnelApplyOutcome.Reconnected)
                settle()
                val received = mutableListOf<SplitTunnelNotice>()
                val collector = scope.launch { controller.notices.collect { received += it } }
                settle()
                assertEquals(listOf<SplitTunnelNotice>(SplitTunnelNotice.Reconnected), received)
                collector.cancel()
            }
        } finally {
            job.cancel()
        }
    }

    @Test
    fun noticesAreDroppedWhileTheScreenIsAway() = screenTest {
        // Left (not a rotation): the result of leave() is shown as a toast, so not again later.
        controller.leave()
        applies.emitted.emit(SplitTunnelApplyOutcome.Reconnected)
        settle()
        assertTrue(notices.isEmpty())
        controller.back()
        applies.emitted.emit(SplitTunnelApplyOutcome.Saved(TunnelAppsUpdate.SAVED))
        settle()
        assertEquals(listOf<SplitTunnelNotice>(SplitTunnelNotice.Saved), notices)
    }

    @Test
    fun retryAppliesAtOnce() = screenTest {
        controller.retry()
        settle()
        assertEquals(1, applies.applies)
        assertEquals(listOf<SplitTunnelNotice>(SplitTunnelNotice.Reconnected), notices)
    }

    @Test
    fun anUnreadableAppListShowsNoAppsInsteadOfLoadingForever() = screenTest(start = false) {
        catalog.failure = IllegalStateException("package manager died")
        start()
        settle()
        assertEquals(listOf(SplitTunnelRow.NoApps), state.rows)
        assertTrue(logged.any { it.startsWith("Could not read the app list") })
    }

    @Test
    fun logsNeverNamePackages() = screenTest {
        controller.toggleApp(bank.packageName)
        controller.toggleShowSystem()
        settle()
        assertTrue(logged.isNotEmpty())
        for (message in logged) {
            assertFalse(message, listOf(bank, browser, webView).any { message.contains(it.packageName) })
        }
    }
}
