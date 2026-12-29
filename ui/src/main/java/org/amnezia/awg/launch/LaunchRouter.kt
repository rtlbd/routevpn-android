/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.launch

import org.amnezia.awg.account.session.SessionState

/** Where the app opens. Plain Kotlin so the rule is JVM-testable. */
enum class LaunchDestination {
    /**
     * This build has no RouteVPN API (no `routevpnApiBaseUrl` and no debug mock). Cannot happen in
     * a shipped build; the launch screen shows a short error and closes.
     */
    UNAVAILABLE,

    /**
     * Signed in: the VPN home screen. Also when the stored session cannot be read now: that screen
     * shows the error with Retry and reads it again when it comes back.
     */
    VPN,

    /** Signed out: the login screen. */
    AUTH,
}

object LaunchRouter {
    /** [state] is the session after `AccountRepository.restoreIfNeeded()`. */
    fun destination(accountAvailable: Boolean, state: SessionState): LaunchDestination = when {
        !accountAvailable -> LaunchDestination.UNAVAILABLE
        state is SessionState.SignedOut -> LaunchDestination.AUTH
        else -> LaunchDestination.VPN
    }
}
