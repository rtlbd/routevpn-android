/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** The split-tunnelling screen's rules (SplitTunnelScreen) and the Settings summary. */
class SplitTunnelScreenTest {
    private val bank = app("com.example.bank", "bKash")
    private val browser = app("com.example.browser", "Chrome")
    private val chat = app("com.example.chat", "WeChat")
    private val tv = app("com.example.tv", "YouTube")
    private val webView = app("com.example.webview", "Android System WebView", launchable = false, system = true)
    private val services = app("com.example.services", "Carrier Services", launchable = false, system = true)
    private val all = LoadedApps(listOf(bank, browser, chat, tv), withSystem = false)

    private fun app(name: String, label: String, launchable: Boolean = true, system: Boolean = false) =
        AppEntry(name, label, launchable, system)

    private fun on(
        mode: SplitTunnelMode = SplitTunnelMode.EXCLUDE,
        excluded: Set<String> = emptySet(),
        included: Set<String> = emptySet(),
    ) = SplitTunnelSetting(enabled = true, mode = mode, excluded = excluded, included = included)

    private fun state(
        setting: SplitTunnelSetting?,
        loaded: LoadedApps? = all,
        query: String = "",
        showSystem: Boolean = false,
    ) = SplitTunnelScreen.state(setting, loaded, query, showSystem, Locale.ENGLISH)

    private fun SplitTunnelScreenState.apps(): List<String> =
        rows.filterIsInstance<SplitTunnelRow.App>().map { it.app.packageName }

    private fun SplitTunnelScreenState.headers(): List<SplitTunnelRow.Header> = rows.filterIsInstance<SplitTunnelRow.Header>()

    @Test
    fun nothingShowsUntilTheSettingIsRead() {
        val state = state(null)
        assertFalse(state.ready)
        assertTrue(state.rows.isEmpty())
    }

    @Test
    fun offListsNoApps() {
        val state = state(SplitTunnelSetting(enabled = false, excluded = setOf(bank.packageName)))
        assertTrue(state.ready)
        assertFalse(state.enabled)
        assertTrue(state.rows.isEmpty())
        assertFalse(state.includeEmptyWarning)
    }

    @Test
    fun theListLoadsAfterTheSetting() {
        assertEquals(listOf(SplitTunnelRow.Loading), state(on(), loaded = null).rows)
    }

    @Test
    fun chosenAppsComeFirstThenAllTheOthers() {
        val state = state(on(excluded = setOf(browser.packageName, tv.packageName)))
        assertEquals(
            listOf(
                SplitTunnelRow.Header(AppGroup.SELECTED, 2),
                SplitTunnelRow.App(browser, selected = true, position = RowPosition.FIRST),
                SplitTunnelRow.App(tv, selected = true, position = RowPosition.LAST),
                SplitTunnelRow.Header(AppGroup.ALL, 2),
                SplitTunnelRow.App(bank, selected = false, position = RowPosition.FIRST),
                SplitTunnelRow.App(chat, selected = false, position = RowPosition.LAST),
            ),
            state.rows,
        )
    }

    @Test
    fun withNothingChosenThereIsOnlyAllApps() {
        val state = state(on())
        assertEquals(listOf(SplitTunnelRow.Header(AppGroup.ALL, 4)), state.headers())
        assertEquals(listOf(bank, browser, chat, tv).map { it.packageName }, state.apps())
        val positions = state.rows.filterIsInstance<SplitTunnelRow.App>().map { it.position }
        assertEquals(listOf(RowPosition.FIRST, RowPosition.MIDDLE, RowPosition.MIDDLE, RowPosition.LAST), positions)
    }

    @Test
    fun rowPositionsDrawOneCardPerGroup() {
        assertEquals(RowPosition.SINGLE, RowPosition.of(0, 1))
        assertEquals(RowPosition.FIRST, RowPosition.of(0, 3))
        assertEquals(RowPosition.MIDDLE, RowPosition.of(1, 3))
        assertEquals(RowPosition.LAST, RowPosition.of(2, 3))
        assertFalse(RowPosition.SINGLE.dividerAbove)
        assertFalse(RowPosition.FIRST.dividerAbove)
        assertTrue(RowPosition.MIDDLE.dividerAbove)
        assertTrue(RowPosition.LAST.dividerAbove)
    }

    @Test
    fun eachModeShowsItsOwnList() {
        val excludeMode = on(excluded = setOf(bank.packageName), included = setOf(browser.packageName))
        val exclude = state(excludeMode)
        assertEquals(SplitTunnelMode.EXCLUDE, exclude.mode)
        assertEquals(listOf(bank.packageName), exclude.rows.filterIsInstance<SplitTunnelRow.App>().filter { it.selected }.map { it.app.packageName })

        val include = state(excludeMode.copy(mode = SplitTunnelMode.INCLUDE))
        assertEquals(SplitTunnelMode.INCLUDE, include.mode)
        assertEquals(listOf(browser.packageName), include.rows.filterIsInstance<SplitTunnelRow.App>().filter { it.selected }.map { it.app.packageName })
    }

    @Test
    fun systemAppsShowOnlyWhenAskedOrChosen() {
        val loaded = LoadedApps(listOf(bank, services, webView), withSystem = true)
        assertEquals(listOf(bank.packageName), state(on(), loaded).apps())
        // A chosen app never disappears from view, even with system apps hidden.
        assertEquals(listOf(webView.packageName, bank.packageName), state(on(excluded = setOf(webView.packageName)), loaded).apps())
        assertEquals(listOf(bank.packageName, services.packageName, webView.packageName), state(on(), loaded, showSystem = true).apps())
    }

    @Test
    fun whileSystemAppsLoadTheListSaysSo() {
        val state = state(on(), all, showSystem = true)
        assertEquals(SplitTunnelRow.Loading, state.rows.last())
        assertEquals(4, state.apps().size)
        val onlySystem = state(on(), LoadedApps(emptyList(), withSystem = false), showSystem = true)
        assertEquals(listOf(SplitTunnelRow.Loading), onlySystem.rows)
    }

    @Test
    fun nothingToShowSaysSo() {
        val onlySystem = LoadedApps(listOf(webView), withSystem = true)
        assertEquals(listOf(SplitTunnelRow.NoApps), state(on(), onlySystem).rows)
    }

    @Test
    fun searchMatchesLabelsIgnoringCaseInOneGroup() {
        val state = state(on(excluded = setOf(chat.packageName)), query = "  CHA ")
        assertEquals(listOf(SplitTunnelRow.Header(AppGroup.RESULTS, 1)), state.headers())
        assertEquals(listOf(SplitTunnelRow.App(chat, selected = true, position = RowPosition.SINGLE)), state.rows.drop(1))

        val both = state(on(excluded = setOf(chat.packageName)), query = "e")
        assertEquals(listOf(SplitTunnelRow.Header(AppGroup.RESULTS, 3)), both.headers())
        // Chosen and not chosen together, in list order.
        assertEquals(listOf(browser.packageName, chat.packageName, tv.packageName), both.apps())
    }

    @Test
    fun searchFindsBengaliLettersHoweverTheyAreEncoded() {
        // ড় and য় exist as one code point (U+09DC, U+09DF) and as the letter plus nukta (U+09BC);
        // labels and keyboards use either.
        val clock = app("com.example.clock", "ঘ\u09DCি")
        val time = app("com.example.time", "সম\u09AF\u09BC")
        val loaded = LoadedApps(listOf(clock, time), withSystem = false)
        assertEquals(listOf(clock.packageName), state(on(), loaded, query = "ঘ\u09A1\u09BCি").apps())
        assertEquals(listOf(time.packageName), state(on(), loaded, query = "সম\u09DF").apps())
        // The nukta still matters: ডি (no nukta) is another syllable than ড়ি.
        assertEquals(listOf(SplitTunnelRow.NoResults), state(on(), loaded, query = "ঘডি").rows)
        // So do vowel signs that are combining marks (ু, U+09C1): কল does not find কুল.
        val school = app("com.example.school", "কুল")
        assertEquals(
            listOf(SplitTunnelRow.NoResults),
            state(on(), LoadedApps(listOf(school), withSystem = false), query = "কল").rows,
        )
    }

    @Test
    fun searchIgnoresLatinAccents() {
        val cafe = app("com.example.cafe", "Café Finder")
        val loaded = LoadedApps(listOf(cafe, bank), withSystem = false)
        assertEquals(listOf(cafe.packageName), state(on(), loaded, query = "cafe").apps())
        assertEquals(listOf(cafe.packageName), state(on(), loaded, query = "CAFÉ").apps())
        assertEquals(listOf(cafe.packageName), state(on(), loaded, query = "cafe\u0301").apps())
        // Latin Extended Additional (Vietnamese): U+1EBF is e + two accents.
        val news = app("com.example.news", "Ti\u1ebfng Vi\u1ec7t")
        assertEquals(
            listOf(news.packageName),
            state(on(), LoadedApps(listOf(news), withSystem = false), query = "tieng viet").apps(),
        )
    }

    @Test
    fun searchWithoutMatchesSaysSo() {
        val state = state(on(), query = "zzz")
        assertEquals(listOf(SplitTunnelRow.NoResults), state.rows)
        assertEquals("zzz", state.query)
    }

    @Test
    fun searchSkipsHiddenSystemApps() {
        val loaded = LoadedApps(listOf(bank, webView), withSystem = true)
        assertEquals(listOf(SplitTunnelRow.NoResults), state(on(), loaded, query = "webview").rows)
        assertEquals(listOf(webView.packageName), state(on(), loaded, query = "webview", showSystem = true).apps())
    }

    @Test
    fun includeModeWithoutAnAppWarns() {
        assertTrue(state(on(mode = SplitTunnelMode.INCLUDE)).includeEmptyWarning)
        // A chosen app that is no longer installed does not count: every app still uses the VPN.
        assertTrue(state(on(mode = SplitTunnelMode.INCLUDE, included = setOf("com.example.gone"))).includeEmptyWarning)
        assertFalse(state(on(mode = SplitTunnelMode.INCLUDE, included = setOf(bank.packageName))).includeEmptyWarning)
        // Until the list is read, the stored choice decides.
        assertFalse(state(on(mode = SplitTunnelMode.INCLUDE, included = setOf(bank.packageName)), loaded = null).includeEmptyWarning)
        assertTrue(state(on(mode = SplitTunnelMode.INCLUDE), loaded = null).includeEmptyWarning)
    }

    @Test
    fun noWarningOutsideIncludeMode() {
        assertFalse(state(on(mode = SplitTunnelMode.EXCLUDE)).includeEmptyWarning)
        assertFalse(state(SplitTunnelSetting(enabled = false, mode = SplitTunnelMode.INCLUDE)).includeEmptyWarning)
    }

    @Test
    fun appEntriesNeverPrintPackageNames() {
        assertFalse(bank.toString().contains(bank.packageName))
        val row = SplitTunnelRow.App(bank, selected = true, position = RowPosition.SINGLE).toString()
        assertFalse(row, row.contains(bank.packageName))
    }

    @Test
    fun summaryFollowsTheSetting() {
        val excluded = TunnelApps.Excluded(listOf(bank.packageName, tv.packageName))
        assertEquals(SplitTunnelSummary.Off, SplitTunnelSummary.of(SplitTunnelSetting.DEFAULT, TunnelApps.All))
        assertEquals(SplitTunnelSummary.Off, SplitTunnelSummary.of(SplitTunnelSetting(enabled = false), excluded))
        assertEquals(SplitTunnelSummary.Bypass(2), SplitTunnelSummary.of(on(), excluded))
        assertEquals(
            SplitTunnelSummary.OnlyThese(1),
            SplitTunnelSummary.of(on(mode = SplitTunnelMode.INCLUDE), TunnelApps.Included(listOf(browser.packageName))),
        )
        // On, but nothing installed is chosen: every app uses the VPN.
        assertEquals(SplitTunnelSummary.NoneSelected, SplitTunnelSummary.of(on(), TunnelApps.All))
    }

    @Test
    fun summaryFlowResolvesOnlyWhenOn() = runBlocking {
        val resolved = mutableListOf<SplitTunnelSetting>()
        val settings = flowOf(
            SplitTunnelSetting.DEFAULT,
            on(excluded = setOf(bank.packageName, "com.example.gone")),
            on(excluded = setOf(bank.packageName, "com.example.gone")),
        )
        val summaries = SplitTunnelSummaries.of(settings) { setting ->
            resolved += setting
            TunnelApps.Excluded(setting.selected.filter { it != "com.example.gone" })
        }.toList()
        assertEquals(listOf(SplitTunnelSummary.Off, SplitTunnelSummary.Bypass(1)), summaries)
        assertEquals(2, resolved.size)
        assertTrue(resolved.all { it.enabled })
    }
}
