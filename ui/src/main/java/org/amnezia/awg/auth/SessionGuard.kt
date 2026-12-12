/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.navigation.Navigation

/**
 * Sends a signed-in screen to the login screen when the server ends the session while the app is
 * open (step 7: refresh token rejected). The VPN is NOT stopped: the tunnel and its saved config
 * stay as they are, so a running VPN keeps running and the tile and boot restore keep working.
 *
 * Call [attach] in `onCreate` of the screens that need a session (VPN home, Account, Devices).
 * Screens that log out or delete the account on purpose wrap that work in
 * [SessionExpiry.signingOut] and open the login screen with their own reason.
 */
object SessionGuard {
    private const val TAG = "AmneziaWG/SessionGuard"

    fun attach(activity: ComponentActivity) {
        val account = Application.getAccount()
        if (!account.isAvailable) return
        val repository = account.repository
        var lastSignedIn = repository.state.value as? SessionState.SignedIn
        var left = false
        activity.lifecycleScope.launch {
            try {
                // A screen restored after the process died starts with the state not read yet.
                repository.restoreIfNeeded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Could not restore the session: ${e.javaClass.simpleName}")
            }
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.state.collect { state ->
                    if (state is SessionState.SignedIn) lastSignedIn = state
                    if (!left && SessionExpiry.mustSignInAgain(state)) {
                        left = true
                        Log.i(TAG, "Session ended by the server; opening login (the VPN is left as it is)")
                        activity.startActivity(
                            Navigation.auth(activity, SessionExpiry.emailToPrefill(lastSignedIn), Navigation.REASON_SESSION_EXPIRED),
                        )
                        activity.finish()
                    }
                }
            }
        }
    }
}
