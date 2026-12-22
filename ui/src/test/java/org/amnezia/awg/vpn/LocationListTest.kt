/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.vpn.LocationRow.Section
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class LocationListTest {
    private val options = LocationOption.options(
        listOf(
            LocationDto("in-mumbai", "IN", listOf("Mumbai"), "high"),
            LocationDto("bd-kushtia", "BD", listOf("Kushtia"), "medium"),
            LocationDto("fi", "FI", listOf("Helsinki"), "low"),
            LocationDto("bd-dhaka", "BD", listOf("Dhaka"), "low"),
            LocationDto("in-delhi", "IN", listOf("Delhi")),
        ),
    )

    private fun rows(
        selected: String = LocationOption.AUTO_CODE,
        recent: List<String> = emptyList(),
        query: String = "",
        expanded: Set<String> = emptySet(),
        locale: Locale = Locale.ENGLISH,
    ) = LocationList.rows(options, selected, recent, query, expanded, locale)

    private fun List<LocationRow>.describe(): List<String> = map { row ->
        when (row) {
            is LocationRow.Auto -> if (row.selected) "AUTO*" else "AUTO"
            is LocationRow.Header -> "# ${row.section}"
            is LocationRow.Recent -> "recent ${row.option.code}"
            is LocationRow.Country -> buildString {
                append(row.name)
                if (row.regions.size > 1) append(if (row.expanded) " v" else " >")
                if (row.selected) append("*")
            }
            is LocationRow.City -> "  ${row.option.cityLabel}" + (if (row.selected) "*" else "") + (if (row.last) " ." else "")
            is LocationRow.NoMatch -> "no match ${row.query}"
        }
    }

    @Test
    fun countriesAreGroupedAndSortedByNameWithTheirCities() {
        assertEquals(
            listOf("AUTO*", "# ALL", "Bangladesh >", "Finland", "India >"),
            rows().describe(),
        )
        assertEquals(
            listOf("AUTO", "# ALL", "Bangladesh v*", "  Dhaka*", "  Kushtia .", "Finland", "India >"),
            rows(selected = "bd-dhaka", expanded = setOf("BD")).describe(),
        )
    }

    @Test
    fun aSingleRegionCountryIsTheRegionItself() {
        val finland = rows(selected = "fi").filterIsInstance<LocationRow.Country>().single { it.countryCode == "FI" }
        assertEquals("fi", finland.single?.code)
        assertEquals(true, finland.selected)
        val india = rows().filterIsInstance<LocationRow.Country>().single { it.countryCode == "IN" }
        assertNull(india.single)
        assertEquals(listOf("Delhi", "Mumbai"), india.regions.map { it.cityLabel })
    }

    @Test
    fun theSheetOpensOnTheSelectedCountry() {
        assertEquals(setOf("BD"), LocationList.initiallyExpanded(options, "bd-kushtia"))
        assertEquals(emptySet<String>(), LocationList.initiallyExpanded(options, "auto"))
        assertEquals(emptySet<String>(), LocationList.initiallyExpanded(options, "gone"))
        assertEquals(setOf("BD", "IN"), LocationList.allExpandable(options))
    }

    @Test
    fun recentShowsKnownRegionsOtherThanTheSelectedOne() {
        assertEquals(
            listOf("AUTO", "# RECENT", "recent bd-kushtia", "recent fi", "# ALL"),
            rows(selected = "bd-dhaka", recent = listOf("bd-dhaka", "bd-kushtia", "gone", "fi")).describe().take(5),
        )
        assertEquals(listOf("AUTO*", "# ALL"), rows(recent = listOf("gone")).describe().take(2))
    }

    @Test
    fun searchMatchesCountryNamesCodesAndCities() {
        val all = LocationList.allExpandable(options)
        // Country name: the whole country, no AUTO or recent while searching.
        assertEquals(listOf("Bangladesh v", "  Dhaka", "  Kushtia ."), rows(query = "bangla", recent = listOf("fi"), expanded = all).describe())
        // City: only the matching city under its country.
        assertEquals(listOf("India v", "  Mumbai ."), rows(query = " MUM ", expanded = all).describe())
        // ISO code, exactly.
        assertEquals(listOf("Finland"), rows(query = "fi", expanded = all).describe())
        // English name while the app is in Bengali; the row shows the Bengali name.
        val bn = rows(query = "india", expanded = all, locale = Locale("bn")).filterIsInstance<LocationRow.Country>().single()
        assertEquals("IN", bn.countryCode)
        assertEquals(LocationOption.countryName("IN", Locale("bn")), bn.name)
        assertEquals(listOf("no match zzz"), rows(query = " zzz ").describe())
    }

    @Test
    fun loadComesFromTheServerList() {
        assertEquals(ServerLoad.HIGH, options.single { it.code == "in-mumbai" }.load)
        assertNull(options.single { it.code == "in-delhi" }.load)
        assertEquals(ServerLoad.LOW, ServerLoad.of(" Low "))
        assertNull(ServerLoad.of("busy"))
    }

    @Test
    fun aCountryWithoutAFlagOrNameStillShows() {
        val odd = LocationOption.options(listOf(LocationDto("qx-lab", "QX", listOf("Lab"))))
        val rows = LocationList.rows(odd, "auto", emptyList(), "", emptySet(), Locale.ENGLISH)
        assertEquals("QX", (rows.last() as LocationRow.Country).name)
    }

    @Test
    fun sectionsAreLabelled() {
        assertEquals(listOf(Section.ALL), rows().filterIsInstance<LocationRow.Header>().map { it.section })
    }
}
