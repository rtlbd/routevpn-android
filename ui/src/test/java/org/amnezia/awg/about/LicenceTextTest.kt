/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.about

import org.junit.Assert.assertEquals
import org.junit.Test

class LicenceTextTest {
    @Test
    fun splitsOnBlankLinesAndKeepsLineBreaks() {
        val text = "Title\nsecond line\n\n\n  indented\n    more\n \t \nlast   \n"
        assertEquals(listOf("Title\nsecond line", "  indented\n    more", "last"), LicenceText.paragraphs(text))
    }

    @Test
    fun windowsLineEndingsAndEmptyInput() {
        assertEquals(listOf("a\nb", "c"), LicenceText.paragraphs("a\r\nb\r\n\r\nc"))
        assertEquals(emptyList<String>(), LicenceText.paragraphs(""))
        assertEquals(emptyList<String>(), LicenceText.paragraphs("\n \n\n"))
    }
}
