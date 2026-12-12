/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.launch

import android.os.Bundle
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.navigation.Navigation

/**
 * The launcher entry. Shows only its window background (theme `Theme.RouteVPN.Launch`: navy with
 * the mark, so there is no white flash), restores the stored session and opens the VPN screen or
 * the login screen. Builds without a RouteVPN API (release without `routevpnApiBaseUrl`) open the
 * classic tunnel list instead.
 */
class LaunchActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val account = Application.getAccount()
        if (!account.isAvailable) {
            open(LaunchDestination.ADVANCED)
            return
        }
        lifecycleScope.launch {
            val state = try {
                account.repository.restoreIfNeeded()
                account.repository.state.value
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // SessionManager.restore already treats an unreadable session as signed out.
                Log.e(TAG, "Could not restore the session: ${e.javaClass.simpleName}")
                SessionState.SignedOut
            }
            open(LaunchRouter.destination(account.isAvailable, state))
        }
    }

    private fun open(destination: LaunchDestination) {
        val intent = when (destination) {
            LaunchDestination.ADVANCED -> Navigation.advancedTunnels(this)
            LaunchDestination.VPN -> Navigation.vpn(this)
            LaunchDestination.AUTH -> Navigation.auth(this)
        }
        startActivity(intent)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    private companion object {
        const val TAG = "AmneziaWG/LaunchActivity"
    }
}
