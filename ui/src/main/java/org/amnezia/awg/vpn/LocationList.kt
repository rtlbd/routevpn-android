/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import java.text.Collator
import java.util.Locale

/** One row of the location sheet ([LocationSheet]); built by [LocationList.rows]. */
sealed interface LocationRow {
    data class Auto(val selected: Boolean) : LocationRow

    data class Header(val section: Section) : LocationRow

    /** A region picked before (not the selected one). */
    data class Recent(val option: LocationOption) : LocationRow

    /**
     * A country. With one region the row picks it; with several it opens or closes their list.
     * [selected]: the selected region is in this country.
     */
    data class Country(
        val countryCode: String,
        val name: String,
        val regions: List<LocationOption>,
        val expanded: Boolean,
        val selected: Boolean,
    ) : LocationRow {
        /** The country's only region, or null when it has several. */
        val single: LocationOption?
            get() = regions.singleOrNull()
    }

    /** A region of an open country with several regions; [last] ends the country's list. */
    data class City(val option: LocationOption, val selected: Boolean, val last: Boolean) : LocationRow

    /** Nothing matches the search [query] (trimmed). */
    data class NoMatch(val query: String) : LocationRow

    enum class Section { RECENT, ALL }
}

/**
 * The rows of the location sheet: AUTO, the recent regions, then the countries by name, each with
 * its regions (cities) when open. Plain Kotlin.
 */
object LocationList {
    /**
     * @param options AUTO and the regions (`LocationOption.options`).
     * @param selected AUTO or the selected region code.
     * @param recent regions picked before, newest first.
     * @param query search text: country name (in [locale] or English), country code, region code or city.
     * @param expanded country codes whose regions are shown.
     */
    fun rows(
        options: List<LocationOption>,
        selected: String,
        recent: List<String>,
        query: String,
        expanded: Set<String>,
        locale: Locale,
    ): List<LocationRow> {
        val regions = options.filter { !it.isAuto }
        val needle = normalize(query)
        val countries = countries(regions, locale)
        val rows = ArrayList<LocationRow>()
        if (needle.isEmpty()) {
            rows += LocationRow.Auto(selected == LocationOption.AUTO_CODE)
            val byCode = regions.associateBy { it.code }
            val recentRows = recent.filter { it != selected }.mapNotNull { byCode[it] }.distinct()
            if (recentRows.isNotEmpty()) {
                rows += LocationRow.Header(LocationRow.Section.RECENT)
                recentRows.mapTo(rows) { LocationRow.Recent(it) }
            }
            if (countries.isNotEmpty()) rows += LocationRow.Header(LocationRow.Section.ALL)
        }
        var shown = 0
        for ((code, name, list) in countries) {
            val visible = if (needle.isEmpty() || countryMatches(code, name, needle)) {
                list
            } else {
                list.filter { regionMatches(it, needle) }
            }
            if (visible.isEmpty()) continue
            shown++
            val open = list.size > 1 && code in expanded
            rows += LocationRow.Country(code, name, list, open, list.any { it.code == selected })
            if (open) {
                visible.forEachIndexed { i, option ->
                    rows += LocationRow.City(option, option.code == selected, i == visible.lastIndex)
                }
            }
        }
        if (needle.isNotEmpty() && shown == 0) rows += LocationRow.NoMatch(query.trim())
        return rows
    }

    /** The country of [selected], so the sheet opens with the selected city in view. */
    fun initiallyExpanded(options: List<LocationOption>, selected: String): Set<String> =
        options.firstOrNull { !it.isAuto && it.code == selected }?.let { setOf(countryKey(it)) } ?: emptySet()

    /** Every country with several regions: all open while searching, so matching cities show. */
    fun allExpandable(options: List<LocationOption>): Set<String> =
        options.filter { !it.isAuto }.groupBy(::countryKey).filterValues { it.size > 1 }.keys

    /** The country a region belongs to (upper case ISO code). */
    fun countryKey(option: LocationOption): String = option.badge.take(2)

    private data class Group(val code: String, val name: String, val regions: List<LocationOption>)

    private fun countries(regions: List<LocationOption>, locale: Locale): List<Group> {
        val collator = Collator.getInstance(locale)
        return regions.groupBy(::countryKey).map { (code, list) ->
            Group(
                code,
                LocationOption.countryName(code, locale) ?: code,
                list.sortedWith(compareBy(collator) { it.cityLabel }),
            )
        }.sortedWith(compareBy(collator) { it.name })
    }

    private fun countryMatches(code: String, name: String, needle: String): Boolean =
        normalize(code) == needle ||
            normalize(name).contains(needle) ||
            normalize(LocationOption.countryName(code, Locale.ENGLISH).orEmpty()).contains(needle)

    private fun regionMatches(option: LocationOption, needle: String): Boolean =
        normalize(option.code).startsWith(needle) || option.cities.any { normalize(it).contains(needle) }

    private fun normalize(text: String): String = text.trim().lowercase(Locale.ROOT)
}
