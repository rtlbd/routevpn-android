/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/** The generated flag table (scripts/flags) covers every country and matches the drawables. */
class CountryFlagsTest {
    private val drawables = listOf(File("src/main/res/drawable"), File("ui/src/main/res/drawable")).first { it.isDirectory }

    @Test
    fun everyIsoCountryHasAFlag() {
        val missing = Locale.getISOCountries().map { it.lowercase(Locale.ROOT) }.filter { CountryFlags.of(it) == null }
        assertEquals(emptyList<String>(), missing)
        assertNotNull(CountryFlags.of("XK"))
    }

    @Test
    fun codesAreSortedUniqueAndEachHasItsFile() {
        val codes = CountryFlags.CODES.toList()
        assertEquals(codes.sorted().distinct(), codes)
        for (code in codes) {
            assertTrue(code, code.matches(Regex("[a-z]{2}")))
            assertTrue("flag_$code.xml", File(drawables, "flag_$code.xml").isFile)
        }
        val files = drawables.list()!!.filter { it.matches(Regex("flag_[a-z]{2}\\.xml")) }
        assertEquals(codes.size, files.size)
    }

    @Test
    fun lookupIgnoresCaseAndRejectsOtherValues() {
        assertEquals(CountryFlags.of("bd"), CountryFlags.of("BD"))
        assertNull(CountryFlags.of(""))
        assertNull(CountryFlags.of("bgd"))
        assertNull(CountryFlags.of("eu"))
        assertNull(CountryFlags.of("zz"))
    }

    @Test
    fun drawablesNeedNothingNewerThanApi21() {
        for (file in drawables.listFiles { f -> f.name.matches(Regex("flag_[a-z]{2}\\.xml")) }!!) {
            val text = file.readText()
            assertTrue(file.name, text.startsWith("<vector"))
            for (api24 in listOf("gradient", "fillType")) assertTrue("${file.name}: $api24", api24 !in text)
        }
    }
}
