/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.text.Normalizer
import java.util.Locale

/**
 * One app the split-tunnelling screen offers ([AppCatalog]).
 *
 * @param launchable the app has a launcher icon: listed by default. Apps without one (services
 *   such as WebView or Play services) only show with "Show system apps", or when already chosen.
 * @param system a preinstalled app without a launcher icon: shown with the "System app" tag.
 *   Launcher apps never carry it, even when preinstalled (Chrome, YouTube): users open them.
 */
data class AppEntry(
    val packageName: String,
    val label: String,
    val launchable: Boolean,
    val system: Boolean,
) {
    /** Package names say which apps are installed: never logged. */
    override fun toString(): String = "AppEntry(launchable=$launchable, system=$system)"
}

/** The groups of the app list. */
enum class AppGroup {
    /** "Selected · N": the chosen apps of the current mode (no search). */
    SELECTED,

    /** "All apps": everything else (no search). */
    ALL,

    /** "Results · N": the apps matching the search, chosen or not. */
    RESULTS,
}

/** Where a row sits in its group's card: decides its rounded corners and the divider above it. */
enum class RowPosition {
    SINGLE,
    FIRST,
    MIDDLE,
    LAST,
    ;

    /** True if a divider separates this row from the one above it. */
    val dividerAbove: Boolean
        get() = this == MIDDLE || this == LAST

    companion object {
        fun of(index: Int, size: Int): RowPosition = when {
            size == 1 -> SINGLE
            index == 0 -> FIRST
            index == size - 1 -> LAST
            else -> MIDDLE
        }
    }
}

/** One row of the app list (a RecyclerView item). */
sealed interface SplitTunnelRow {
    /** Stable identity for DiffUtil. */
    val key: String

    /** A group label; [count] is shown for [AppGroup.SELECTED] and [AppGroup.RESULTS]. */
    data class Header(val group: AppGroup, val count: Int) : SplitTunnelRow {
        override val key: String get() = "header:$group"
    }

    /** An app with its switch: [selected] is "in the current mode's list". */
    data class App(val app: AppEntry, val selected: Boolean, val position: RowPosition) : SplitTunnelRow {
        override val key: String get() = "app:${app.packageName}"
    }

    /** The app list (or the system apps) is still being read. */
    data object Loading : SplitTunnelRow {
        override val key: String get() = "loading"
    }

    /** The search matches no app. */
    data object NoResults : SplitTunnelRow {
        override val key: String get() = "no_results"
    }

    /** No app to show at all (e.g. only system apps, hidden). */
    data object NoApps : SplitTunnelRow {
        override val key: String get() = "no_apps"
    }
}

/**
 * Everything the split-tunnelling screen shows, built by [SplitTunnelScreen.state] (plain Kotlin,
 * JVM-tested).
 *
 * @param ready the stored setting has been read; until then the screen shows nothing.
 * @param includeEmptyWarning include mode with no (installed) app chosen: nothing is restricted,
 *   every app uses the VPN, and the screen says so.
 * @param rows the app list; empty when split tunnelling is off.
 */
data class SplitTunnelScreenState(
    val ready: Boolean = false,
    val enabled: Boolean = false,
    val mode: SplitTunnelMode = SplitTunnelMode.EXCLUDE,
    val includeEmptyWarning: Boolean = false,
    val query: String = "",
    val showSystem: Boolean = false,
    val rows: List<SplitTunnelRow> = emptyList(),
)

/** The app list as loaded so far: null while the first load runs. */
data class LoadedApps(
    val apps: List<AppEntry>,
    /** The list also holds the apps without a launcher icon ("Show system apps" was turned on). */
    val withSystem: Boolean,
)

/** The screen's rules: grouping, search, system apps, the include-mode warning. Plain Kotlin. */
object SplitTunnelScreen {
    /**
     * The screen for [setting] (null: not read yet) and [loaded] apps (null: loading), with the
     * search [query] and the "Show system apps" switch. The order of [LoadedApps.apps] is kept
     * (the catalog sorts by label).
     *
     * - Off: no rows.
     * - An app is listed if it has a launcher icon, or "Show system apps" is on, or it is chosen
     *   in the current mode (a chosen app never disappears from view).
     * - No search: "Selected · N" (the chosen ones) then "All apps" (the rest).
     * - Search (by label, ignoring case, Latin accents and how Bengali letters are encoded; see
     *   [normalise]): one "Results · N" group, or "no results".
     */
    fun state(
        setting: SplitTunnelSetting?,
        loaded: LoadedApps?,
        query: String,
        showSystem: Boolean,
        locale: Locale = Locale.getDefault(),
    ): SplitTunnelScreenState {
        if (setting == null) return SplitTunnelScreenState(query = query, showSystem = showSystem)
        val chosen = setting.selected
        val includeEmpty = setting.mode == SplitTunnelMode.INCLUDE &&
            (loaded?.apps?.none { it.packageName in chosen } ?: chosen.isEmpty())
        val base = SplitTunnelScreenState(
            ready = true,
            enabled = setting.enabled,
            mode = setting.mode,
            includeEmptyWarning = setting.enabled && includeEmpty,
            query = query,
            showSystem = showSystem,
        )
        if (!setting.enabled) return base
        if (loaded == null) return base.copy(rows = listOf(SplitTunnelRow.Loading))

        val needle = normalise(query, locale)
        val visible = loaded.apps.filter { app ->
            (showSystem || app.launchable || app.packageName in chosen) &&
                (needle.isEmpty() || normalise(app.label, locale).contains(needle))
        }
        val rows = mutableListOf<SplitTunnelRow>()
        if (needle.isNotEmpty()) {
            if (visible.isEmpty()) {
                rows += SplitTunnelRow.NoResults
            } else {
                group(rows, AppGroup.RESULTS, visible, chosen)
            }
        } else {
            val (picked, rest) = visible.partition { it.packageName in chosen }
            if (picked.isNotEmpty()) group(rows, AppGroup.SELECTED, picked, chosen)
            if (rest.isNotEmpty()) group(rows, AppGroup.ALL, rest, chosen)
            if (visible.isEmpty() && !(showSystem && !loaded.withSystem)) rows += SplitTunnelRow.NoApps
        }
        // The system apps are still being read: say so below what is already listed.
        if (showSystem && !loaded.withSystem) rows += SplitTunnelRow.Loading
        return base.copy(rows = rows)
    }

    private fun group(rows: MutableList<SplitTunnelRow>, group: AppGroup, apps: List<AppEntry>, chosen: Set<String>) {
        rows += SplitTunnelRow.Header(group, apps.size)
        apps.forEachIndexed { index, app ->
            rows += SplitTunnelRow.App(app, app.packageName in chosen, RowPosition.of(index, apps.size))
        }
    }

    /**
     * [text] as the search compares it: trimmed, lower case, in one Unicode form (NFC), so a
     * Bengali letter typed as two code points (ড + nukta) finds the same letter stored as one (ড়),
     * and with the accents of Latin letters removed ("cafe" finds "Café"). Marks on other scripts
     * (Bengali vowel signs, the nukta) are kept: they change the letter.
     */
    internal fun normalise(text: String, locale: Locale): String {
        val decomposed = Normalizer.normalize(text.trim().lowercase(locale), Normalizer.Form.NFD)
        val out = StringBuilder(decomposed.length)
        var afterLatin = false
        var i = 0
        while (i < decomposed.length) {
            val codePoint = decomposed.codePointAt(i)
            i += Character.charCount(codePoint)
            if (Character.getType(codePoint) == Character.NON_SPACING_MARK.toInt()) {
                if (!afterLatin) out.appendCodePoint(codePoint)
                continue
            }
            afterLatin = isLatinLetter(codePoint)
            out.appendCodePoint(codePoint)
        }
        return Normalizer.normalize(out, Normalizer.Form.NFC)
    }

    /**
     * A letter of the Latin blocks (Basic Latin to Latin Extended-B, Latin Extended Additional).
     * By code point range because `Character.UnicodeScript` needs API 24 (minSdk is 21).
     */
    private fun isLatinLetter(codePoint: Int): Boolean =
        Character.isLetter(codePoint) && (codePoint <= 0x024F || codePoint in 0x1E00..0x1EFF)
}

/** The Settings row's summary of the setting ("Off", "2 apps bypass VPN", "Only 3 apps use VPN"). */
sealed interface SplitTunnelSummary {
    data object Off : SplitTunnelSummary

    /** On, but nothing usable chosen in the current mode: every app uses the VPN. */
    data object NoneSelected : SplitTunnelSummary

    /** Exclude mode: [count] apps bypass the VPN. */
    data class Bypass(val count: Int) : SplitTunnelSummary

    /** Include mode: only [count] apps use the VPN. */
    data class OnlyThese(val count: Int) : SplitTunnelSummary

    companion object {
        /** [setting] with [apps], what its config carries ([SplitTunnelRules.resolve]). */
        fun of(setting: SplitTunnelSetting, apps: TunnelApps): SplitTunnelSummary = when {
            !setting.enabled -> Off
            apps is TunnelApps.Excluded -> Bypass(apps.packages.size)
            apps is TunnelApps.Included -> OnlyThese(apps.packages.size)
            else -> NoneSelected
        }
    }
}

/** The Settings row's summary as a flow. Plain Kotlin. */
object SplitTunnelSummaries {
    /**
     * [SplitTunnelSummary] for every stored [settings] value; [resolve] says what the config would
     * carry (it may read PackageManager: make it move off the main thread). Never counts
     * uninstalled apps or RouteVPN itself, like the config.
     */
    fun of(settings: Flow<SplitTunnelSetting>, resolve: suspend (SplitTunnelSetting) -> TunnelApps): Flow<SplitTunnelSummary> =
        settings
            .map { setting -> SplitTunnelSummary.of(setting, if (setting.enabled) resolve(setting) else TunnelApps.All) }
            .distinctUntilChanged()
}
