/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.launch

import org.amnezia.awg.account.session.SessionState

/** Where the app opens. Plain Kotlin so the rule is JVM-testable. */
enum class LaunchDestination {
    /** No RouteVPN API in this build (release without `routevpnApiBaseUrl`): the classic tunnel list. */
    ADVANCED,

    /** Signed in: the VPN home screen. */
    VPN,

    /** Signed out: the login screen. */
    AUTH,
}

object LaunchRouter {
    /** [state] is the session after `AccountRepository.restoreIfNeeded()`. */
    fun destination(accountAvailable: Boolean, state: SessionState): LaunchDestination = when {
        !accountAvailable -> LaunchDestination.ADVANCED
        state is SessionState.SignedIn -> LaunchDestination.VPN
        else -> LaunchDestination.AUTH
    }
}
