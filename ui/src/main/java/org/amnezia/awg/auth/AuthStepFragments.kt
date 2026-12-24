/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import org.amnezia.awg.BuildConfig
import org.amnezia.awg.R
import org.amnezia.awg.databinding.FragmentAuthForgotBinding
import org.amnezia.awg.databinding.FragmentAuthIdentifyBinding
import org.amnezia.awg.databinding.FragmentAuthOtpBinding
import org.amnezia.awg.databinding.FragmentAuthPasswordBinding
import org.amnezia.awg.databinding.FragmentAuthRegisterBinding
import org.amnezia.awg.databinding.FragmentAuthResetBinding
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.pages.PageTarget
import org.amnezia.awg.ui.TextLink
import org.amnezia.awg.ui.setTextWithLinks

/** Step 1: email or card number, Log in, Sign up, version; a notice and a banner ([LoginNotices]). */
class IdentifyFragment : AuthStepFragment(R.layout.fragment_auth_identify) {
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentAuthIdentifyBinding.bind(view)
        binding.loginBottom.identifyVersion.text = getString(R.string.routevpn_version_format, BuildConfig.VERSION_NAME)
        if (savedInstanceState == null) {
            (currentScreen() as? AuthScreen.Identify)?.prefill?.takeIf { it.isNotEmpty() }?.let { binding.identifyInput.setText(it) }
        }
        showCardNumbers(binding)
        clearErrorOnEdit(binding.identifyInput, AuthField.IDENTIFIER)
        val submit = {
            hideKeyboard()
            viewModel.submitIdentifier(text(binding.identifyInput))
        }
        binding.identifyLogIn.setOnClickListener { submit() }
        binding.identifySignUp.setOnClickListener {
            hideKeyboard()
            viewModel.openRegister()
        }
        onKeyboardDone(binding.identifyInput, submit)
        observe { state ->
            showBusy(binding.identifyLogIn, binding.identifyProgress, state.busy, R.string.auth_log_in)
            binding.identifySignUp.isEnabled = !state.busy
            // Every error of step 1 shows under its only field (CardError design).
            showFieldError(binding.identifyField, state.errorFor(AuthField.IDENTIFIER) ?: state.generalError)
            showNotice(binding.identifyNotice, state.notice)
        }
        val notices = LoginNotices(binding)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.loginInfo.collect(notices::show)
            }
        }
    }

    /** A card number is grouped while it is typed ([CardInput]) and gets a card icon and a label. */
    private fun showCardNumbers(binding: FragmentAuthIdentifyBinding) {
        val field = binding.identifyField
        val input = binding.identifyInput
        val label = binding.identifyCardLabel
        val context = requireContext()
        val restingTop = input.paddingTop
        val restingBottom = input.paddingBottom
        val labelTop = (label.layoutParams as ViewGroup.MarginLayoutParams).topMargin
        var card = false

        fun render() {
            field.setStartIconDrawable(if (card) R.drawable.auth_ic_field_card else R.drawable.auth_ic_field_mail)
            val tint = if (card) R.color.routevpn_link else R.color.routevpn_text_secondary
            field.setStartIconTintList(ContextCompat.getColorStateList(context, tint))
            // The label is part of the drawing; TalkBack reads it as the field's hint.
            input.setHint(if (card) R.string.auth_card_number_label else R.string.auth_identifier_hint)
            label.isVisible = card
            // Make room for the label above the number, also with a large font.
            input.updatePadding(
                top = if (card) labelTop + label.lineHeight else restingTop,
                bottom = if (card) labelTop else restingBottom,
            )
        }

        // The number starts after the icon; the label starts at the same place.
        input.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> label.translationX = input.compoundPaddingLeft.toFloat() }
        render()
        input.doAfterTextChanged { text ->
            if (text == null) return@doAfterTextChanged
            val edit = CardInput.edit(text.toString(), input.selectionStart, card)
            val isCard = CardInput.isCard(edit?.text ?: text.toString())
            if (isCard != card) {
                card = isCard
                render()
            }
            // Calls this listener again, with text that needs no further edit.
            if (edit != null) {
                text.replace(0, text.length, edit.text)
                input.setSelection(edit.cursor.coerceAtMost(input.length()))
            }
        }
        // Text filled in before the listener was added.
        if (CardInput.isCard(text(input))) {
            card = true
            render()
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

/** Registration (Register.dc.html); the email comes from step 1, or is empty after "Sign up". */
class RegisterFragment : AuthStepFragment(R.layout.fragment_auth_register) {
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = FragmentAuthRegisterBinding.bind(view)
        val email = (currentScreen() as? AuthScreen.Register)?.email.orEmpty()
        if (savedInstanceState == null) {
            binding.registerEmailInput.setText(email)
            binding.registerNameInput.requestFocus()
        }
        binding.registerSubtitle.setText(
            if (email.isEmpty()) R.string.auth_register_subtitle_sign_up else R.string.auth_register_subtitle,
        )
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
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.legal.collect { (terms, privacy) -> showLegal(binding.registerLegal, terms, privacy) }
            }
        }
    }

    /** "By creating an account you accept the Terms and the Privacy Policy", with what there is of the two. */
    private fun showLegal(view: TextView, terms: PageTarget?, privacy: PageTarget?) {
        val links = listOfNotNull(
            terms?.let { TextLink(getString(R.string.page_terms_short)) { open(view, it) } },
            privacy?.let { TextLink(getString(R.string.account_privacy)) { open(view, it) } },
        )
        view.isVisible = links.isNotEmpty()
        when (links.size) {
            1 -> view.setTextWithLinks(getString(R.string.page_accept_one, links[0].label), links)
            2 -> view.setTextWithLinks(getString(R.string.page_accept_both, links[0].label, links[1].label), links)
        }
    }

    private fun open(view: View, target: PageTarget) {
        if (!Navigation.openPage(requireContext(), target)) {
            Snackbar.make(view, R.string.routevpn_open_link_failed, Snackbar.LENGTH_LONG).show()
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
