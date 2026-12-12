/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import org.amnezia.awg.R
import org.amnezia.awg.navigation.Navigation
import org.junit.Assert.assertEquals
import org.junit.Test

class AuthMessagesTest {
    @Test
    fun everyInputProblemHasItsOwnMessage() {
        val messages = InputProblem.entries.map { AuthMessages.forProblem(it) }
        assertEquals(InputProblem.entries.size, messages.toSet().size)
    }

    @Test
    fun everyNoticeHasAMessage() {
        val messages = AuthNotice.entries.map { AuthMessages.forNotice(it) }
        assertEquals(AuthNotice.entries.size, messages.toSet().size)
        assertEquals(R.string.api_error_session_expired, AuthMessages.forNotice(AuthNotice.SESSION_EXPIRED))
    }

    @Test
    fun reasonsMatchNavigation() {
        assertEquals(Navigation.REASON_SESSION_EXPIRED, AuthFlow.REASON_SESSION_EXPIRED)
        assertEquals(Navigation.REASON_ACCOUNT_DELETED, AuthFlow.REASON_ACCOUNT_DELETED)
    }
}
