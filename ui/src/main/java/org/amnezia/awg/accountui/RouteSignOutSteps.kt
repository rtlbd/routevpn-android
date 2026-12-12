/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import android.util.Log
import kotlinx.coroutines.flow.first
import org.amnezia.awg.account.AccountContainer
import org.amnezia.awg.util.UserKnobs
import org.amnezia.awg.vpn.RouteTunnel

/**
 * [SignOutSteps] of the app: the RouteVPN tunnel through `TunnelManager` (via [RouteTunnel]), the
 * session through `AccountRepository`, the device key and location through the account DataStore.
 */
class RouteSignOutSteps(private val account: AccountContainer) : SignOutSteps {
    override suspend fun stopTunnel(): Boolean = RouteTunnel.down()

    override suspend fun endSession() {
        account.repository.signOut()
    }

    override suspend fun deleteTunnel() {
        RouteTunnel.delete()
    }

    override suspend fun forgetTunnelState() {
        // TunnelManager.delete clears lastUsedTunnel but does not rewrite the running set; make sure
        // Always-on / boot restore never try to bring a deleted RouteVPN tunnel back.
        val running = UserKnobs.runningTunnels.first()
        if (RouteTunnel.NAME in running) UserKnobs.setRunningTunnels(running - RouteTunnel.NAME)
        if (UserKnobs.lastUsedTunnel.first() == RouteTunnel.NAME && RouteTunnel.find() == null) {
            UserKnobs.setLastUsedTunnel(null)
        }
    }

    override suspend fun clearDeviceKey() {
        account.deviceKeys.clear()
    }

    override suspend fun clearSelectedLocation() {
        account.selectedLocation.clear()
    }

    companion object {
        private const val TAG = "AmneziaWG/SignOut"

        /** The use case wired to the app, logging only fixed text and exception class names. */
        fun useCase(account: AccountContainer) = SignOutUseCase(RouteSignOutSteps(account)) { message, error ->
            Log.w(TAG, if (error == null) message else "$message: ${error.javaClass.simpleName}")
        }
    }
}
