/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.inputmethod.EditorInfo
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.BuildConfig
import org.amnezia.awg.R
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.databinding.AccountDialogDeleteBinding
import org.amnezia.awg.databinding.ActivityAccountBinding
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.ui.ApiErrorMessages
import org.amnezia.awg.ui.RouteVpnActivity
import java.text.DateFormat
import java.util.Date

/**
 * Account menu (Account design): who is signed in, the subscription, Devices, Settings, Help &
 * support, Log out, Delete account and the app version. The state lives in [AccountViewModel].
 */
class AccountActivity : RouteVpnActivity() {
    private lateinit var binding: ActivityAccountBinding
    private var deleteDialog: AlertDialog? = null
    private var deleteBinding: AccountDialogDeleteBinding? = null

    private val viewModel: AccountViewModel by viewModels { AccountViewModel.factory(Application.getAccount()) }

    /** Back does nothing while logging out or deleting (the work continues anyway). */
    private val blockBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAccountBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(findViewById(R.id.account_root))
        if (!Application.getAccount().isAvailable) {
            // Builds without a RouteVPN API have no account screens.
            startActivity(Navigation.launch(this))
            finish()
            return
        }
        onBackPressedDispatcher.addCallback(this, blockBack)

        binding.accountToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.accountVersion.text = getString(R.string.routevpn_version_format, BuildConfig.VERSION_NAME)
        binding.accountSubscriptionRetry.setOnClickListener { viewModel.loadSubscription() }
        binding.accountRenew.setOnClickListener { openLink(Navigation.openRenew(this)) }
        binding.accountDevicesRow.setOnClickListener { startActivity(Navigation.devices(this)) }
        binding.accountSettingsRow.setOnClickListener { startActivity(Navigation.settings(this)) }
        binding.accountHelpRow.isVisible = Navigation.hasSupportUrl
        binding.accountHelpDivider.isVisible = Navigation.hasSupportUrl
        binding.accountHelpRow.setOnClickListener { openLink(Navigation.openSupport(this)) }
        binding.accountLogOut.setOnClickListener { confirmSignOut() }
        binding.accountDelete.setOnClickListener { showDeleteDialog() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect { render(it) } }
                launch { viewModel.events.collect { onEvent(it) } }
            }
        }
    }

    override fun onDestroy() {
        deleteDialog?.dismiss()
        deleteDialog = null
        deleteBinding = null
        super.onDestroy()
    }

    private fun render(state: AccountViewModel.UiState) {
        renderHeader(state.header)
        renderSubscription(state.subscription)

        val busy = state.busy != AccountViewModel.Busy.NONE
        blockBack.isEnabled = busy
        binding.accountBusy.isVisible = busy
        binding.accountBusyText.setText(
            if (state.busy == AccountViewModel.Busy.DELETING) R.string.account_deleting else R.string.account_signing_out,
        )
        deleteDialog?.let { dialog ->
            val deleting = state.busy == AccountViewModel.Busy.DELETING
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = !deleting && deleteBinding?.accountDeleteInput?.text?.isNotBlank() == true
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = !deleting
            deleteBinding?.accountDeleteField?.isEnabled = !deleting
        }
    }

    private fun renderHeader(header: AccountHeader?) {
        when (header) {
            null -> {
                binding.accountInitials.text = ""
                binding.accountName.text = ""
                binding.accountEmail.isVisible = false
            }
            is AccountHeader.Email -> {
                binding.accountCardIcon.isVisible = false
                binding.accountInitials.isVisible = true
                binding.accountInitials.text = header.initials
                binding.accountName.text = header.title
                binding.accountEmail.text = header.subtitle
                binding.accountEmail.isVisible = header.subtitle != null
            }
            is AccountHeader.Card -> {
                binding.accountCardIcon.isVisible = true
                binding.accountInitials.isVisible = false
                binding.accountName.text = header.last4?.let { getString(R.string.account_card_title, it) }
                    ?: getString(R.string.account_card_title_unknown)
                binding.accountEmail.setText(R.string.account_card_subtitle)
                binding.accountEmail.isVisible = true
            }
        }
    }

    private fun renderSubscription(subscription: AccountViewModel.SubscriptionState) {
        val loaded = subscription as? AccountViewModel.SubscriptionState.Loaded
        val failed = subscription as? AccountViewModel.SubscriptionState.Failed
        binding.accountSubscriptionProgress.isVisible = subscription is AccountViewModel.SubscriptionState.Loading
        binding.accountSubscriptionError.isVisible = failed != null
        binding.accountSubscriptionRetry.isVisible = failed != null && ApiErrorMessages.isRetryable(failed.result)
        if (failed != null) binding.accountSubscriptionError.text = ApiErrorMessages.message(this, failed.result)

        val summary = loaded?.summary
        binding.accountStatusBadge.isVisible = summary != null
        binding.accountPlan.isVisible = summary != null
        binding.accountExpiry.isVisible = summary != null
        binding.accountRenew.isVisible = summary != null && Navigation.hasRenewUrl
        binding.accountDevicesUsage.isVisible = summary?.usage?.hasLimit == true
        if (summary == null) return

        val active = summary.status == SubscriptionSummary.Status.ACTIVE
        binding.accountStatusBadge.setText(
            when (summary.status) {
                SubscriptionSummary.Status.ACTIVE -> R.string.account_status_active
                SubscriptionSummary.Status.EXPIRED -> R.string.account_status_expired
                SubscriptionSummary.Status.NONE -> R.string.account_status_none
            },
        )
        binding.accountStatusBadge.setBackgroundResource(
            if (active) R.drawable.account_bg_status_active else R.drawable.account_bg_status_inactive,
        )
        binding.accountStatusBadge.setTextColor(
            ContextCompat.getColor(this, if (active) R.color.routevpn_on_success_badge else R.color.routevpn_danger_text),
        )
        binding.accountPlan.text = planLabel(summary.plan)
        val date = summary.expiresAtMillis?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) }
        binding.accountExpiry.text = when {
            summary.status == SubscriptionSummary.Status.NONE -> getString(R.string.account_no_plan_body)
            date == null -> ""
            active -> getString(R.string.account_active_until, date)
            else -> getString(R.string.account_ended_on, date)
        }
        binding.accountExpiry.isVisible = binding.accountExpiry.text.isNotEmpty()
        binding.accountRenew.setText(if (summary.status == SubscriptionSummary.Status.NONE) R.string.account_get_plan else R.string.account_renew)
        if (summary.usage.hasLimit) {
            binding.accountDevicesUsage.text = getString(R.string.account_devices_usage, summary.usage.used, summary.usage.limit)
        }
    }

    private fun planLabel(plan: PlanName?): String = when (plan) {
        null -> getString(R.string.account_plan_none)
        PlanName.Monthly -> getString(R.string.account_plan_monthly)
        PlanName.Yearly -> getString(R.string.account_plan_yearly)
        PlanName.Prepaid -> getString(R.string.account_plan_prepaid)
        is PlanName.Other -> plan.text
    }

    private fun onEvent(event: AccountViewModel.Event) {
        when (event) {
            is AccountViewModel.Event.OpenAuth -> {
                deleteDialog?.dismiss()
                startActivity(Navigation.auth(this, reason = event.reason))
                finish()
            }
            is AccountViewModel.Event.DeleteFailed -> showDeleteError(event.result)
        }
    }

    private fun openLink(opened: Boolean) {
        if (!opened) Snackbar.make(binding.root, R.string.routevpn_open_link_failed, Snackbar.LENGTH_LONG).show()
    }

    private fun confirmSignOut() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.account_log_out_title)
            .setMessage(R.string.account_log_out_message)
            .setNegativeButton(R.string.routevpn_cancel, null)
            .setPositiveButton(R.string.account_log_out) { _, _ -> viewModel.signOut() }
            .show()
    }

    private fun showDeleteDialog() {
        if (deleteDialog?.isShowing == true) return
        val card = viewModel.state.value.kind == AccountKind.CARD
        val dialogBinding = AccountDialogDeleteBinding.inflate(LayoutInflater.from(this))
        dialogBinding.accountDeleteField.hint = getString(if (card) R.string.account_delete_card_hint else R.string.account_delete_password_hint)
        if (card) {
            dialogBinding.accountDeleteInput.inputType = InputType.TYPE_CLASS_NUMBER
        } else {
            dialogBinding.accountDeleteInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            dialogBinding.accountDeleteField.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.account_delete_title)
            .setMessage(if (card) R.string.account_delete_message_card else R.string.account_delete_message_email)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.routevpn_cancel, null)
            .setPositiveButton(R.string.account_delete_confirm, null)
            .create()
        dialog.setOnShowListener {
            val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            confirm.setTextColor(ContextCompat.getColor(this, R.color.routevpn_danger_text))
            confirm.isEnabled = false
            // Keep the dialog open until the server answers, so a wrong password can be corrected.
            confirm.setOnClickListener { submitDelete() }
            dialogBinding.accountDeleteInput.doAfterTextChanged { text ->
                dialogBinding.accountDeleteField.error = null
                confirm.isEnabled = !text.isNullOrBlank() && viewModel.state.value.busy == AccountViewModel.Busy.NONE
            }
            dialogBinding.accountDeleteInput.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE && confirm.isEnabled) submitDelete()
                actionId == EditorInfo.IME_ACTION_DONE
            }
            dialogBinding.accountDeleteInput.requestFocus()
        }
        dialog.setOnDismissListener {
            if (deleteDialog === dialog) {
                deleteDialog = null
                deleteBinding = null
            }
        }
        deleteBinding = dialogBinding
        deleteDialog = dialog
        dialog.show()
    }

    private fun submitDelete() {
        val input = deleteBinding?.accountDeleteInput?.text?.toString().orEmpty()
        if (input.isBlank()) return
        viewModel.deleteAccount(input)
    }

    private fun showDeleteError(result: ApiResult<*>) {
        val field = deleteBinding?.accountDeleteField
        val message = ApiErrorMessages.message(this, result)
        // Wrong password / card number: say so under the field; anything else as well, the dialog stays.
        if (field != null && deleteDialog?.isShowing == true) {
            field.error = message
            if (result is ApiResult.Failure && result.code in WRONG_CONFIRMATION) deleteBinding?.accountDeleteInput?.text?.clear()
        } else {
            Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
        }
    }

    private companion object {
        val WRONG_CONFIRMATION = setOf(ErrorCodes.INVALID_CREDENTIALS, ErrorCodes.INVALID_CARD, ErrorCodes.INVALID_CARD_FORMAT)
    }
}
