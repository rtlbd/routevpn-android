/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import android.os.Bundle
import android.view.View
import org.amnezia.awg.BuildConfig
import org.amnezia.awg.R
import org.amnezia.awg.databinding.FragmentAuthForgotBinding
import org.amnezia.awg.databinding.FragmentAuthIdentifyBinding
import org.amnezia.awg.databinding.FragmentAuthOtpBinding
import org.amnezia.awg.databinding.FragmentAuthPasswordBinding
import org.amnezia.awg.databinding.FragmentAuthRegisterBinding
import org.amnezia.awg.databinding.FragmentAuthResetBinding

/** Step 1 (Main.dc.html, CardError.dc.html): email or card number, Next, version. */
class IdentifyFragment : AuthStepFragment(R.layout.fragment_auth_identify) {
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentAuthIdentifyBinding.bind(view)
        binding.identifyVersion.text = getString(R.string.routevpn_version_format, BuildConfig.VERSION_NAME)
        if (savedInstanceState == null) {
            (currentScreen() as? AuthScreen.Identify)?.prefill?.takeIf { it.isNotEmpty() }?.let { binding.identifyInput.setText(it) }
        }
        clearErrorOnEdit(binding.identifyInput, AuthField.IDENTIFIER)
        val submit = {
            hideKeyboard()
            viewModel.submitIdentifier(text(binding.identifyInput))
        }
        binding.identifyNext.setOnClickListener { submit() }
        onKeyboardDone(binding.identifyInput, submit)
        observe { state ->
            showBusy(binding.identifyNext, binding.identifyProgress, state.busy, R.string.auth_next)
            // Every error of step 1 shows under its only field (CardError design).
            showFieldError(binding.identifyField, state.errorFor(AuthField.IDENTIFIER) ?: state.generalError)
            showNotice(binding.identifyNotice, state.notice)
        }
    }
}

/** Step 2 (Password.dc.html). */
class PasswordFragment : AuthStepFragment(R.layout.fragment_auth_password) {
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentAuthPasswordBinding.bind(view)
        val email = (currentScreen() as? AuthScreen.Password)?.email.orEmpty()
        binding.passwordEmail.text = email
        binding.passwordAvatar.text = email.firstOrNull()?.uppercaseChar()?.toString().orEmpty()
        binding.passwordBack.setOnClickListener { viewModel.back() }
        binding.passwordChange.setOnClickListener { viewModel.changeEmail() }
        binding.passwordForgot.setOnClickListener { viewModel.openForgot() }
        clearErrorOnEdit(binding.passwordInput, AuthField.PASSWORD)
        val submit = {
            hideKeyboard()
            viewModel.submitPassword(text(binding.passwordInput))
        }
        binding.passwordSubmit.setOnClickListener { submit() }
        onKeyboardDone(binding.passwordInput, submit)
        observe { state ->
            showBusy(binding.passwordSubmit, binding.passwordProgress, state.busy, R.string.auth_log_in)
            binding.passwordChange.isEnabled = !state.busy
            binding.passwordForgot.isEnabled = !state.busy
            showFieldError(binding.passwordField, state.errorFor(AuthField.PASSWORD))
            showError(binding.passwordError, state.generalError)
            showNotice(binding.passwordNotice, state.notice)
        }
    }
}

/** Registration (Register.dc.html); the email comes from step 1. */
class RegisterFragment : AuthStepFragment(R.layout.fragment_auth_register) {
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentAuthRegisterBinding.bind(view)
        if (savedInstanceState == null) {
            (currentScreen() as? AuthScreen.Register)?.email?.let { binding.registerEmailInput.setText(it) }
            binding.registerNameInput.requestFocus()
        }
        binding.registerBack.setOnClickListener { viewModel.back() }
        binding.registerLogIn.setOnClickListener { viewModel.changeEmail() }
        clearErrorOnEdit(binding.registerNameInput, AuthField.NAME)
        clearErrorOnEdit(binding.registerEmailInput, AuthField.EMAIL)
        clearErrorOnEdit(binding.registerPasswordInput, AuthField.PASSWORD)
        clearErrorOnEdit(binding.registerConfirmInput, AuthField.CONFIRM)
        val submit = {
            hideKeyboard()
            viewModel.submitRegistration(
                text(binding.registerNameInput),
                text(binding.registerEmailInput),
                text(binding.registerPasswordInput),
                text(binding.registerConfirmInput),
            )
        }
        binding.registerSubmit.setOnClickListener { submit() }
        onKeyboardDone(binding.registerConfirmInput, submit)
        observe { state ->
            showBusy(binding.registerSubmit, binding.registerProgress, state.busy, R.string.auth_register_action)
            binding.registerLogIn.isEnabled = !state.busy
            showFieldError(binding.registerNameField, state.errorFor(AuthField.NAME))
            showFieldError(binding.registerEmailField, state.errorFor(AuthField.EMAIL))
            showFieldError(binding.registerPasswordField, state.errorFor(AuthField.PASSWORD))
            showFieldError(binding.registerConfirmField, state.errorFor(AuthField.CONFIRM))
            showError(binding.registerError, state.generalError)
        }
    }
}

/** Email verification code (Otp.dc.html). */
class OtpFragment : AuthStepFragment(R.layout.fragment_auth_otp) {
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentAuthOtpBinding.bind(view)
        binding.otpMessage.text = withEmphasis(R.string.auth_otp_message, (currentScreen() as? AuthScreen.VerifyEmail)?.email.orEmpty())
        if (savedInstanceState == null) binding.otpInput.requestFocus()
        binding.otpBack.setOnClickListener { viewModel.back() }
        binding.otpChangeEmail.setOnClickListener { viewModel.changeEmail() }
        binding.otpResend.setOnClickListener { viewModel.resendCode() }
        clearErrorOnEdit(binding.otpInput, AuthField.CODE)
        val submit = {
            hideKeyboard()
            viewModel.submitCode(text(binding.otpInput))
        }
        binding.otpSubmit.setOnClickListener { submit() }
        onKeyboardDone(binding.otpInput, submit)
        observe { state ->
            showBusy(binding.otpSubmit, binding.otpProgress, state.busy, R.string.auth_verify)
            binding.otpChangeEmail.isEnabled = !state.busy
            showResend(binding.otpResend, state.busy)
            showFieldError(binding.otpField, state.errorFor(AuthField.CODE))
            binding.otpInput.showError = state.errorFor(AuthField.CODE) != null
            showError(binding.otpError, state.generalError)
            showNotice(binding.otpNotice, state.notice)
        }
        everySecond { showResend(binding.otpResend, viewModel.state.value.busy) }
    }
}

/** Forgot password (Forgot.dc.html). */
class ForgotFragment : AuthStepFragment(R.layout.fragment_auth_forgot) {
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentAuthForgotBinding.bind(view)
        if (savedInstanceState == null) {
            (currentScreen() as? AuthScreen.Forgot)?.email?.let { binding.forgotEmailInput.setText(it) }
        }
        binding.forgotBack.setOnClickListener { viewModel.back() }
        binding.forgotLogIn.setOnClickListener { viewModel.back() }
        clearErrorOnEdit(binding.forgotEmailInput, AuthField.EMAIL)
        val submit = {
            hideKeyboard()
            viewModel.submitForgot(text(binding.forgotEmailInput))
        }
        binding.forgotSubmit.setOnClickListener { submit() }
        onKeyboardDone(binding.forgotEmailInput, submit)
        observe { state ->
            showBusy(binding.forgotSubmit, binding.forgotProgress, state.busy, R.string.auth_send_code)
            binding.forgotLogIn.isEnabled = !state.busy
            showFieldError(binding.forgotEmailField, state.errorFor(AuthField.EMAIL))
            showError(binding.forgotError, state.generalError)
        }
    }
}

/** New password with the emailed code (Reset.dc.html). */
class ResetFragment : AuthStepFragment(R.layout.fragment_auth_reset) {
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentAuthResetBinding.bind(view)
        binding.resetMessage.text = withEmphasis(R.string.auth_reset_message, (currentScreen() as? AuthScreen.Reset)?.email.orEmpty())
        if (savedInstanceState == null) binding.resetCodeInput.requestFocus()
        binding.resetBack.setOnClickListener { viewModel.back() }
        binding.resetResend.setOnClickListener { viewModel.resendCode() }
        clearErrorOnEdit(binding.resetCodeInput, AuthField.CODE)
        clearErrorOnEdit(binding.resetPasswordInput, AuthField.PASSWORD)
        clearErrorOnEdit(binding.resetConfirmInput, AuthField.CONFIRM)
        val submit = {
            hideKeyboard()
            viewModel.submitReset(text(binding.resetCodeInput), text(binding.resetPasswordInput), text(binding.resetConfirmInput))
        }
        binding.resetSubmit.setOnClickListener { submit() }
        onKeyboardDone(binding.resetConfirmInput, submit)
        observe { state ->
            showBusy(binding.resetSubmit, binding.resetProgress, state.busy, R.string.auth_save_password)
            showResend(binding.resetResend, state.busy)
            showFieldError(binding.resetCodeField, state.errorFor(AuthField.CODE))
            binding.resetCodeInput.showError = state.errorFor(AuthField.CODE) != null
            showFieldError(binding.resetPasswordField, state.errorFor(AuthField.PASSWORD))
            showFieldError(binding.resetConfirmField, state.errorFor(AuthField.CONFIRM))
            showError(binding.resetError, state.generalError)
            showNotice(binding.resetNotice, state.notice)
        }
        everySecond { showResend(binding.resetResend, viewModel.state.value.busy) }
    }
}
