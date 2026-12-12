/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.annotation.LayoutRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.amnezia.awg.R
import java.util.Locale

/**
 * Base of the login step fragments: shares [AuthViewModel] with [AuthActivity] and has the
 * small view helpers every step uses. Fragments hold no logic: they read their fields, call the
 * view model, and render [AuthState].
 */
abstract class AuthStepFragment(@LayoutRes layout: Int) : Fragment(layout) {
    protected val viewModel: AuthViewModel by activityViewModels()

    /**
     * The current screen. Right after the process was restored it may be another step's screen
     * for a moment (the activity then replaces this fragment), so callers use `as?`.
     */
    protected fun currentScreen(): AuthScreen = viewModel.state.value.screen

    /** Renders every state while the view is started. */
    protected fun observe(render: (AuthState) -> Unit) {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
    }

    /** Runs [action] now and then every second while the view is started (resend countdown). */
    protected fun everySecond(action: () -> Unit) {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    action()
                    delay(1_000)
                }
            }
        }
    }

    /** While a request runs: the button is disabled and shows a spinner instead of its label. */
    protected fun showBusy(button: MaterialButton, progress: View, busy: Boolean, @StringRes label: Int) {
        button.isEnabled = !busy
        button.text = if (busy) null else getString(label)
        button.contentDescription = if (busy) getString(R.string.routevpn_loading) else null
        progress.isVisible = busy
    }

    protected fun showFieldError(field: TextInputLayout, error: AuthError?) {
        val text = error?.let { AuthMessages.text(requireContext(), it.message) }
        if (text == null) {
            if (field.error != null) field.error = null
            field.isErrorEnabled = false
        } else if (field.error?.toString() != text) {
            field.error = text
        }
    }

    protected fun showError(view: TextView, error: AuthError?) =
        showText(view, error?.let { AuthMessages.text(requireContext(), it.message) })

    protected fun showNotice(view: TextView, notice: AuthNotice?) =
        showText(view, notice?.let { getString(AuthMessages.forNotice(it)) })

    private fun showText(view: TextView, text: String?) {
        if (view.text?.toString() != text.orEmpty()) view.text = text
        view.isVisible = text != null
    }

    /** Typing in a field removes that field's error. */
    protected fun clearErrorOnEdit(input: EditText, field: AuthField) {
        input.doAfterTextChanged { viewModel.clearError(field) }
    }

    /** The keyboard's Done/Go key (or Enter) runs [action]. */
    protected fun onKeyboardDone(input: EditText, action: () -> Unit) {
        input.setOnEditorActionListener { _, actionId, event ->
            val enter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO || enter) {
                action()
                true
            } else {
                false
            }
        }
    }

    protected fun hideKeyboard() {
        val view = view ?: return
        ContextCompat.getSystemService(requireContext(), InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    protected fun text(input: EditText): String = input.text?.toString().orEmpty()

    /** [template] (with one %1$s) filled with [value], the value in bold primary text (Otp/Reset designs). */
    protected fun withEmphasis(@StringRes template: Int, value: String): CharSequence {
        val formatted = getString(template, value)
        val builder = SpannableStringBuilder(formatted)
        val start = formatted.indexOf(value)
        if (value.isNotEmpty() && start >= 0) {
            val end = start + value.length
            builder.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(
                ForegroundColorSpan(ContextCompat.getColor(requireContext(), R.color.routevpn_text_primary)),
                start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return builder
    }

    /** "Resend code" when allowed, else "Resend code in 0:42" (disabled). */
    protected fun showResend(button: MaterialButton, busy: Boolean) {
        val left = viewModel.resendSecondsLeft()
        button.isEnabled = left == 0 && !busy
        button.text = if (left > 0) {
            getString(R.string.auth_resend_in, String.format(Locale.getDefault(), "%d:%02d", left / 60, left % 60))
        } else {
            getString(R.string.auth_resend_code)
        }
    }
}
