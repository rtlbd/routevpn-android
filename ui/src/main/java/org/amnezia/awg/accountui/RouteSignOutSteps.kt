/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import android.util.Log
import kotlinx.coroutines.flow.first
import org.amnezia.awg.Application
import org.amnezia.awg.account.AccountContainer
import org.amnezia.awg.util.UserKnobs
import org.amnezia.awg.vpn.RouteTunnel
import org.amnezia.awg.vpn.VpnSessionMemory

/**
 * [SignOutSteps] of the app: the RouteVPN tunnel through `TunnelManager` (via [RouteTunnel]), the
 * session through `AccountRepository`, the device key and location through the account DataStore,
 * the fleet network profile through `NetworkProfileRepository`.
 */
class RouteSignOutSteps(private val account: AccountContainer) : SignOutSteps {
    override fun beginSignOut() {
        VpnSessionMemory.process.signingOut = true
    }

    override fun endSignOut() {
        VpnSessionMemory.process.signingOut = false
    }

    override suspend fun stopTunnel(): Boolean = RouteTunnel.down()

    override suspend fun endSession() {
        account.repository.signOut()
    }

    override suspend fun deleteTunnel() {
        // The device key is still stored here (clearDeviceKey runs later): it finds copies of the
        // RouteVPN tunnel the user renamed in the classic list.
        val deviceKey = try {
            account.deviceKeys.current()?.privateKey
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the device key: ${e.javaClass.simpleName}")
            null
        }
        RouteTunnel.delete(deviceKey)
    }

    override suspend fun forgetTunnelState() {
        // TunnelManager.delete clears lastUsedTunnel but does not rewrite the running set; make sure
        // Always-on / boot restore never try to bring a deleted RouteVPN tunnel back. A tunnel
        // still named RouteVPN that these screens did not create is the user's: leave its state.
        val remaining = Application.getTunnelManager().getTunnels()[RouteTunnel.NAME]
        if (remaining != null && RouteTunnel.find() == null) return
        val running = UserKnobs.runningTunnels.first()
        if (RouteTunnel.NAME in running) UserKnobs.setRunningTunnels(running - RouteTunnel.NAME)
        if (UserKnobs.lastUsedTunnel.first() == RouteTunnel.NAME && remaining == null) {
            UserKnobs.setLastUsedTunnel(null)
        }
    }

    override suspend fun clearDeviceKey() {
        account.deviceKeys.clear()
    }

    override suspend fun clearSelectedLocation() {
        account.selectedLocation.clear()
    }

    override suspend fun clearNetworkProfile() {
        // Through the repository when there is one, so an answer still in flight is dropped too.
        if (account.isAvailable) account.networkProfiles.clear() else account.networkProfileStore.clear()
    }

    companion object {
        private const val TAG = "AmneziaWG/SignOut"

        /** The use case wired to the app, logging only fixed text and exception class names. */
        fun useCase(account: AccountContainer) = SignOutUseCase(RouteSignOutSteps(account)) { message, error ->
            Log.w(TAG, if (error == null) message else "$message: ${error.javaClass.simpleName}")
        }
    }
}
