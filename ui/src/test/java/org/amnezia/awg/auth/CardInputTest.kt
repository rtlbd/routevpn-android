/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import org.amnezia.awg.auth.CardInput.Edit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardInputTest {
    /** Types [keys] one by one at the cursor ('<' is backspace), as the login field does. */
    private fun type(keys: String, start: String = "", at: Int = start.length): Edit {
        var text = start
        var cursor = at
        for (key in keys) {
            val wasCard = CardInput.isCard(text)
            if (key == '<') {
                if (cursor == 0) continue
                text = text.removeRange(cursor - 1, cursor)
                cursor--
            } else {
                text = text.substring(0, cursor) + key + text.substring(cursor)
                cursor++
            }
            CardInput.edit(text, cursor, wasCard)?.let {
                text = it.text
                cursor = it.cursor
            }
            assertNull("an edit needs no further edit", CardInput.edit(text, cursor, CardInput.isCard(text)))
        }
        return Edit(text, cursor)
    }

    private fun assertField(text: String, cursor: Int, actual: Edit) {
        assertEquals(text, actual.text)
        assertEquals(cursor, actual.cursor)
    }

    @Test
    fun groupsACardNumberWhileItIsTyped() {
        assertField("1234", 4, type("1234"))
        assertField("1234 5", 6, type("12345"))
        assertField("1234 5678 9012", 14, type("123456789012"))
    }

    @Test
    fun typedSpacesDoNotDouble() = assertField("1234 5678", 9, type("1234 5678"))

    @Test
    fun backspaceWorksAcrossAGroup() {
        assertField("1234", 4, type("12345<"))
        assertField("123", 3, type("12345<<"))
        // Right after a group's space: the cursor passes the space, then digits go.
        assertField("1235 678", 3, type("<<", start = "1234 5678", at = 5))
    }

    @Test
    fun editsInTheMiddleKeepTheCursor() = assertField("1290 3456 78", 4, type("90", start = "1234 5678", at = 2))

    @Test
    fun pastedNumberIsGrouped() {
        assertEquals("1234 5678 9012", CardInput.edit("123456789012", 12, false)?.text)
        assertEquals("1234 5678 9012", CardInput.edit(" 123456789012 ", 14, false)?.text)
    }

    @Test
    fun emailsStayAsTyped() {
        assertField("rahim@example.com", 17, type("rahim@example.com"))
        assertField("12rahim@example.com", 19, type("12rahim@example.com"))
        // The spaces added while it looked like a card number are gone again.
        assertField("01712345678@example.com", 23, type("01712345678@example.com"))
        assertField("2024-12@example.com", 19, type("2024-12@example.com"))
    }

    @Test
    fun cardLookStartsAtFourDigits() {
        assertFalse(CardInput.isCard(""))
        assertFalse(CardInput.isCard("123"))
        assertTrue(CardInput.isCard("1234"))
        assertTrue(CardInput.isCard("1234-5678"))
        assertFalse(CardInput.isCard("1234a"))
    }

    @Test
    fun groupedNumberIsStillAValidCard() {
        val identifier = AuthValidator.identifier(type("400000000003").text)
        assertTrue((identifier as Identifier.Card).valid)
    }

    @Test
    fun theTextIsNotInToString() = assertFalse("1234" in Edit("1234 5", 6).toString())
}
