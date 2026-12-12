/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardNumberTest {
    @Test
    fun acceptsValidNumbersWithSpacesOrDashes() {
        assertEquals("4000000000000002", CardNumber.normalize("4000 0000 0000 0002"))
        assertEquals("4000000000000002", CardNumber.normalize("4000-0000-0000-0002"))
        assertEquals("4000000000000002", CardNumber.normalize("4000000000000002"))
    }

    @Test
    fun rejectsWrongCheckDigit() {
        assertNull(CardNumber.normalize("4000 0000 0000 0003"))
    }

    @Test
    fun rejectsWrongLengthAndNonDigits() {
        assertNull(CardNumber.normalize("4000 0000 0000 002"))
        assertNull(CardNumber.normalize("4000 0000 0000 00020"))
        assertNull(CardNumber.normalize("4000 0000 0000 000a"))
        // Non-ASCII digits (here Bengali) are not card digits.
        assertNull(CardNumber.normalize("৪০০০ ০০০০ ০০০০ ০০০২"))
        assertNull(CardNumber.normalize(""))
    }

    @Test
    fun luhnMatchesKnownValues() {
        assertTrue(CardNumber.hasValidCheckDigit("79927398713"))
        assertFalse(CardNumber.hasValidCheckDigit("79927398710"))
        assertFalse(CardNumber.hasValidCheckDigit(""))
    }

    @Test
    fun tellsCardNumbersFromEmails() {
        assertTrue(CardNumber.looksLikeCardNumber("1234 5678"))
        assertTrue(CardNumber.looksLikeCardNumber(" 1234-5678 "))
        assertFalse(CardNumber.looksLikeCardNumber("rahim@example.com"))
        assertFalse(CardNumber.looksLikeCardNumber("1234@example.com"))
        assertFalse(CardNumber.looksLikeCardNumber("   "))
        assertFalse(CardNumber.looksLikeCardNumber("- -"))
    }

    @Test
    fun formatsInGroupsOfFour() {
        assertEquals("1234 5678 9012 3456", CardNumber.format("1234567890123456"))
    }
}
