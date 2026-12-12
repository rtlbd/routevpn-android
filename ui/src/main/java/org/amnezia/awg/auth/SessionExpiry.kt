/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import org.amnezia.awg.account.session.SessionState
import java.util.concurrent.atomic.AtomicInteger

/**
 * Decides when a signed-in screen must give way to the login screen because the server ended the
 * session (refresh token refused: `SessionManager` moves the state to SignedOut by itself).
 * Plain Kotlin; [SessionGuard] applies it to an activity.
 *
 * A deliberate log out or account deletion also ends in SignedOut. Code that does one wraps it in
 * [signingOut], so the screen that started it can open the login screen with its own reason.
 *
 * Nothing here touches the tunnel: a running VPN keeps running (product rule, step 7).
 */
object SessionExpiry {
    private val deliberate = AtomicInteger()

    /** True while a log out or account deletion started by the user is running. */
    val isSigningOut: Boolean
        get() = deliberate.get() > 0

    /** Runs [block] (a log out or account deletion) without [SessionGuard] reacting to it. */
    suspend fun <T> signingOut(block: suspend () -> T): T {
        deliberate.incrementAndGet()
        try {
            return block()
        } finally {
            deliberate.decrementAndGet()
        }
    }

    /**
     * True if a screen that needs a session must open the login screen now. Unknown (not read yet)
     * waits; SignedOut while the user is signing out on purpose is left to that flow.
     */
    fun mustSignInAgain(state: SessionState, signingOut: Boolean = isSigningOut): Boolean =
        state is SessionState.SignedOut && !signingOut

    /** The email to put in the login field afterwards: the last signed-in email account's, else null. */
    fun emailToPrefill(lastSignedIn: SessionState.SignedIn?): String? = lastSignedIn?.user?.email
}
