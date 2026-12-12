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
        assertEquals("400000000003", CardNumber.normalize("4000 0000 0003"))
        assertEquals("400000000003", CardNumber.normalize("4000-0000-0003"))
        assertEquals("400000000003", CardNumber.normalize("400000000003"))
    }

    @Test
    fun rejectsWrongCheckDigit() {
        assertNull(CardNumber.normalize("4000 0000 0002"))
    }

    @Test
    fun rejectsWrongLengthAndNonDigits() {
        assertNull(CardNumber.normalize("4000 0000 002"))
        assertNull(CardNumber.normalize("4000 0000 00030"))
        assertNull(CardNumber.normalize("4000 0000 000a"))
        // Non-ASCII digits (here Bengali) are not card digits.
        assertNull(CardNumber.normalize("৪০০০ ০০০০ ০০০২"))
        assertNull(CardNumber.normalize(""))
    }

    @Test
    fun dammMatchesKnownValues() {
        assertTrue(CardNumber.hasValidCheckDigit("5724"))
        assertFalse(CardNumber.hasValidCheckDigit("5727"))
        assertTrue(CardNumber.hasValidCheckDigit("123456789018"))
        assertFalse(CardNumber.hasValidCheckDigit(""))
        assertFalse(CardNumber.hasValidCheckDigit("12a4"))
    }

    @Test
    fun catchesSwappedNeighbours() {
        // Damm detects every single-digit error and every swap of two adjacent digits.
        assertNull(CardNumber.normalize("213456789018"))
        assertNull(CardNumber.normalize("132456789018"))
        assertNull(CardNumber.normalize("400000000030"))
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
        assertEquals("1234 5678 9012", CardNumber.format("123456789012"))
    }
}
