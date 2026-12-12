/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import kotlinx.coroutines.runBlocking
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionExpiryTest {
    private val email = SessionState.SignedIn(AccountUser("u1", AccountKind.EMAIL, "rahim@example.com"))
    private val card = SessionState.SignedIn(AccountUser("u2", AccountKind.CARD, cardLast4 = "0002"))

    @Test
    fun onlyASignedOutStateSendsToLogin() {
        assertTrue(SessionExpiry.mustSignInAgain(SessionState.SignedOut, signingOut = false))
        assertFalse(SessionExpiry.mustSignInAgain(SessionState.Unknown, signingOut = false))
        assertFalse(SessionExpiry.mustSignInAgain(email, signingOut = false))
    }

    @Test
    fun deliberateSignOutIsLeftToItsScreen() = runBlocking {
        assertFalse(SessionExpiry.isSigningOut)
        val inside = SessionExpiry.signingOut {
            SessionExpiry.isSigningOut to SessionExpiry.mustSignInAgain(SessionState.SignedOut)
        }
        assertEquals(true to false, inside)
        assertFalse(SessionExpiry.isSigningOut)
    }

    @Test
    fun signingOutEndsEvenWhenTheBlockFails() = runBlocking {
        try {
            SessionExpiry.signingOut { throw IllegalStateException("boom") }
        } catch (expected: IllegalStateException) {
        }
        assertFalse(SessionExpiry.isSigningOut)
    }

    @Test
    fun prefill() {
        assertEquals("rahim@example.com", SessionExpiry.emailToPrefill(email))
        assertNull(SessionExpiry.emailToPrefill(card))
        assertNull(SessionExpiry.emailToPrefill(null))
    }
}
