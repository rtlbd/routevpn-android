/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.launch

import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionState
import org.junit.Assert.assertEquals
import org.junit.Test

class LaunchRouterTest {
    private val signedIn = SessionState.SignedIn(AccountUser("u1", AccountKind.CARD, cardLast4 = "0002"))

    @Test
    fun withoutAnApiNothingOpens() {
        assertEquals(LaunchDestination.UNAVAILABLE, LaunchRouter.destination(false, signedIn))
        assertEquals(LaunchDestination.UNAVAILABLE, LaunchRouter.destination(false, SessionState.SignedOut))
        assertEquals(LaunchDestination.UNAVAILABLE, LaunchRouter.destination(false, SessionState.Unknown))
    }

    @Test
    fun signedInOpensTheVpnScreen() {
        assertEquals(LaunchDestination.VPN, LaunchRouter.destination(true, signedIn))
    }

    @Test
    fun otherwiseLogin() {
        assertEquals(LaunchDestination.AUTH, LaunchRouter.destination(true, SessionState.SignedOut))
    }

    @Test
    fun aSessionThatCannotBeReadNowIsNotSignedOut() {
        // The VPN screen shows the error with Retry; the login screen would mean there is no account.
        assertEquals(LaunchDestination.VPN, LaunchRouter.destination(true, SessionState.Unknown))
    }
}
