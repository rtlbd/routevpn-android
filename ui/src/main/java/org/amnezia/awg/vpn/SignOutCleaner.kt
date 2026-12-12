/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.util.Log
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.amnezia.awg.account.AccountContainer

/**
 * Ends a RouteVPN session on this device in the order the security rules ask for
 * (secure-config-storage, vpn-lifecycle): tunnel down first, then the server and local data.
 * Runs to the end even if the calling screen goes away (NonCancellable).
 */
object SignOutCleaner {
    private const val TAG = "AmneziaWG/SignOutCleaner"

    /**
     * Log out: brings the RouteVPN tunnel down, tells the server (best effort, `/auth/logout`),
     * forgets the tokens, then deletes the tunnel with its config, the device key and the chosen
     * location. Afterwards open the login screen (`Navigation.auth`).
     */
    suspend fun signOut(account: AccountContainer): Unit = withContext(NonCancellable) {
        RouteTunnel.down()
        account.repository.signOut()
        clearLocalData(account)
    }

    /**
     * After `AccountRepository.deleteAccount` succeeded (it already ended the session): deletes the
     * tunnel (bringing it down first), the device key and the chosen location.
     *
     * Not for a refresh token the server rejected: then only the login screen opens and a running
     * VPN keeps running (product rule), so nothing here is called.
     */
    suspend fun clearLocalData(account: AccountContainer): Unit = withContext(NonCancellable) {
        RouteTunnel.delete()
        try {
            account.deviceKeys.clear()
            account.selectedLocation.clear()
        } catch (e: Exception) {
            Log.e(TAG, "Could not clear local account data: ${e.javaClass.simpleName}")
        }
    }
}
