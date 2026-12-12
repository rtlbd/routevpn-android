/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthValidatorTest {
    @Test
    fun emptyIdentifier() {
        assertEquals(Identifier.Invalid(InputProblem.IDENTIFIER_EMPTY), AuthValidator.identifier(""))
        assertEquals(Identifier.Invalid(InputProblem.IDENTIFIER_EMPTY), AuthValidator.identifier("   "))
    }

    @Test
    fun emailIsTrimmedAndLowerCased() {
        assertEquals(Identifier.Email("rahim@example.com"), AuthValidator.identifier("  Rahim@Example.COM "))
    }

    @Test
    fun malformedEmail() {
        for (input in listOf("rahim@", "@example.com", "rahim@example", "ra him@example.com", "a@b@c.com")) {
            assertEquals(input, Identifier.Invalid(InputProblem.EMAIL_INVALID), AuthValidator.identifier(input))
        }
    }

    @Test
    fun textThatIsNeitherEmailNorCard() {
        assertEquals(Identifier.Invalid(InputProblem.IDENTIFIER_INVALID), AuthValidator.identifier("rahim"))
        assertEquals(Identifier.Invalid(InputProblem.IDENTIFIER_INVALID), AuthValidator.identifier("4000 abcd"))
    }

    @Test
    fun cardNumbers() {
        val valid = AuthValidator.identifier("4000 0000 0003") as Identifier.Card
        assertTrue(valid.valid)
        assertEquals("4000 0000 0003", valid.input)
        assertTrue((AuthValidator.identifier("4000-0000-0003") as Identifier.Card).valid)
        // Wrong check digit, too short, too long: still a card (so the card message shows), not valid.
        assertFalse((AuthValidator.identifier("4000 0000 0002") as Identifier.Card).valid)
        assertFalse((AuthValidator.identifier("4000 0000") as Identifier.Card).valid)
        assertFalse((AuthValidator.identifier("4000 0000 0003 3") as Identifier.Card).valid)
    }

    @Test
    fun cardNumberIsNotPrinted() {
        val card = AuthValidator.identifier("4000 0000 0003")
        assertFalse(card.toString().contains("4000"))
    }

    @Test
    fun passwords() {
        assertEquals(InputProblem.PASSWORD_EMPTY, AuthValidator.signInPasswordProblem(""))
        assertNull("sign-in accepts any non-empty password", AuthValidator.signInPasswordProblem("x"))
        assertEquals(InputProblem.PASSWORD_EMPTY, AuthValidator.newPasswordProblem(""))
        // The Core's rule: at least 12 characters (code points, like the Core's runes).
        assertEquals(InputProblem.PASSWORD_SHORT, AuthValidator.newPasswordProblem("12345678901"))
        assertNull(AuthValidator.newPasswordProblem("123456789012"))
        assertNull("spaces count", AuthValidator.newPasswordProblem("           a"))
        assertEquals(InputProblem.PASSWORD_SHORT, AuthValidator.newPasswordProblem("\uD83D\uDD11".repeat(11)))
        assertNull(AuthValidator.newPasswordProblem("\uD83D\uDD11".repeat(12)))
        assertEquals(InputProblem.PASSWORD_MISMATCH, AuthValidator.confirmProblem("password123", "password124"))
        assertNull(AuthValidator.confirmProblem("password123", "password123"))
    }

    @Test
    fun names() {
        assertEquals(InputProblem.NAME_EMPTY, AuthValidator.nameProblem("  "))
        assertEquals(InputProblem.NAME_TOO_LONG, AuthValidator.nameProblem("x".repeat(AuthValidator.NAME_MAX_LENGTH + 1)))
        assertNull(AuthValidator.nameProblem(" Rahim "))
    }

    @Test
    fun codes() {
        assertEquals("123456", AuthValidator.code("123456"))
        assertEquals("123456", AuthValidator.code(" 123 456 "))
        assertNull(AuthValidator.code("12345"))
        assertNull(AuthValidator.code("1234567"))
        assertNull(AuthValidator.code("12345a"))
        assertNull(AuthValidator.code(""))
    }
}
