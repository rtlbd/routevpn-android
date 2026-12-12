/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.commit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.databinding.ActivityAuthBinding
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.ui.RouteVpnActivity
import org.amnezia.awg.ui.UpdatePrompt

/**
 * Login, registration, email code and password reset (Main/Password/CardError/Register/Otp/
 * Forgot/Reset designs). One fragment per step; [AuthViewModel] (through [AuthFlow]) decides the
 * step, and this activity only swaps fragments and opens the VPN screen after sign-in.
 *
 * Extras: [Navigation.EXTRA_EMAIL] fills in the field; [Navigation.EXTRA_REASON] explains why
 * the login screen opened (session ended by the server, account deleted).
 */
class AuthActivity : RouteVpnActivity() {
    private val viewModel: AuthViewModel by viewModels()
    private var leaving = false
    private var updateDialog: AlertDialog? = null

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            viewModel.back()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Application.getAccount().isAvailable) {
            // Builds without a RouteVPN API have no login (LaunchActivity does not open this screen).
            startActivity(Navigation.advancedTunnels(this))
            finish()
            return
        }
        val binding = ActivityAuthBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setTitle(R.string.auth_title)
        applySystemBarInsets(binding.authRoot)
        viewModel.start(intent.getStringExtra(Navigation.EXTRA_EMAIL), intent.getStringExtra(Navigation.EXTRA_REASON))
        // Step 1 leaves back to the system (closes the app); later steps go back one step.
        onBackPressedDispatcher.addCallback(this, backCallback)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect { render(it) } }
                launch {
                    // `/app/config` min_version_code above this build: ask to update (step 7).
                    viewModel.updateRequired.collect { update ->
                        if (update != null && updateDialog?.isShowing != true) {
                            updateDialog = UpdatePrompt.show(this@AuthActivity, update.updateUrl)
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        updateDialog?.dismiss()
        updateDialog = null
        super.onDestroy()
    }

    private fun render(state: AuthState) {
        if (leaving) return
        if (state.signedIn) {
            leaving = true
            startActivity(Navigation.vpn(this))
            finish()
            return
        }
        backCallback.isEnabled = state.screen !is AuthScreen.Identify
        show(state.screen)
    }

    private fun show(screen: AuthScreen) {
        val manager = supportFragmentManager
        val tag = tagOf(screen)
        val shown = manager.findFragmentById(R.id.auth_container)
        if (shown?.tag == tag) return
        // After onSaveInstanceState no commit is allowed; the state is rendered again on start.
        if (manager.isStateSaved) return
        manager.commit {
            setReorderingAllowed(true)
            if (shown != null) setCustomAnimations(android.R.anim.fade_in, android.R.anim.fade_out)
            replace(R.id.auth_container, fragmentFor(screen), tag)
        }
    }

    private fun fragmentFor(screen: AuthScreen): Fragment = when (screen) {
        is AuthScreen.Identify -> IdentifyFragment()
        is AuthScreen.Password -> PasswordFragment()
        is AuthScreen.Register -> RegisterFragment()
        is AuthScreen.VerifyEmail -> OtpFragment()
        is AuthScreen.Forgot -> ForgotFragment()
        is AuthScreen.Reset -> ResetFragment()
    }

    /** One tag per screen and email, without the email itself. */
    private fun tagOf(screen: AuthScreen) = "auth:${screen.javaClass.simpleName}:${screen.hashCode()}"
}
