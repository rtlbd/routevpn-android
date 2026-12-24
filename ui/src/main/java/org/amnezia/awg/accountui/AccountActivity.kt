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
import org.amnezia.awg.databinding.MenuRowBinding
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.pages.AppPage
import org.amnezia.awg.pages.PageTarget
import org.amnezia.awg.splittunnel.SplitTunnelSummary
import org.amnezia.awg.ui.ApiErrorMessages
import org.amnezia.awg.ui.MainTab
import org.amnezia.awg.ui.MenuRowEnd
import org.amnezia.awg.ui.MenuRows
import org.amnezia.awg.ui.PlanTexts
import org.amnezia.awg.ui.RouteVpnActivity
import org.amnezia.awg.ui.setEnd
import org.amnezia.awg.ui.setSubtitle
import org.amnezia.awg.ui.setUp
import java.text.DateFormat
import java.util.Date

/**
 * The menu, the third entry of the bottom bar it shares with the VPN screen: who is signed in and
 * the plan (with Renew), ACCOUNT (Devices, Split tunnelling, Settings), HELP (FAQ, Support), ABOUT (Privacy Policy, Terms of
 * Service, About RouteVPN), Log out, Delete account and the app version. The help and about entries
 * come from the server (`AppInfo`); one that leads nowhere is hidden ([MenuLinks]). The state lives
 * in [AccountViewModel].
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

        binding.accountTabs.setUp(MainTab.MENU) { tab ->
            startActivity(Navigation.home(this, locations = tab == MainTab.LOCATIONS))
        }
        binding.accountVersion.text = getString(R.string.routevpn_version_format, BuildConfig.VERSION_NAME)
        binding.accountSubscriptionRetry.setOnClickListener { viewModel.loadSubscription() }
        binding.accountRenew.setOnClickListener { openLink(Navigation.openRenew(this, appInfo().renewUrl)) }
        binding.accountDevicesRow.setUp(R.drawable.account_ic_devices, R.string.account_devices, MenuRowEnd.CHEVRON) {
            startActivity(Navigation.devices(this))
        }
        binding.accountSplitRow.setUp(R.drawable.settings_ic_split, R.string.split_tunnel_title, MenuRowEnd.CHEVRON) {
            startActivity(Navigation.splitTunnel(this))
        }
        binding.accountSettingsRow.setUp(R.drawable.account_ic_settings, R.string.account_settings, MenuRowEnd.CHEVRON) {
            startActivity(Navigation.settings(this))
        }
        binding.accountFaqRow.setUp(R.drawable.account_ic_help, R.string.account_faq, MenuRowEnd.BROWSER) {
            openLink(Navigation.openPage(this, PageTarget.of(appInfo(), AppPage.FAQ)))
        }
        binding.accountSupportRow.setUp(R.drawable.account_ic_support, R.string.account_support, MenuRowEnd.BROWSER) {
            openLink(Navigation.openSupport(this, appInfo().supportUrl))
        }
        binding.accountPrivacyRow.setUp(R.drawable.account_ic_privacy, R.string.account_privacy, MenuRowEnd.BROWSER) {
            openLink(Navigation.openPage(this, PageTarget.of(appInfo(), AppPage.PRIVACY)))
        }
        binding.accountTermsRow.setUp(R.drawable.account_ic_terms, R.string.account_terms, MenuRowEnd.BROWSER) {
            openLink(Navigation.openPage(this, PageTarget.of(appInfo(), AppPage.TERMS)))
        }
        binding.accountAboutRow.setUp(R.drawable.account_ic_info, R.string.about_title, MenuRowEnd.CHEVRON) {
            startActivity(Navigation.about(this))
        }
        binding.accountLogOutRow.setUp(R.drawable.account_ic_logout, R.string.account_log_out, end = null) { confirmSignOut() }
        // Only the irreversible action is red.
        binding.accountDeleteRow.setUp(R.drawable.account_ic_delete, R.string.account_delete, end = null, danger = true) {
            showDeleteDialog()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect { render(it) } }
                launch { viewModel.events.collect { onEvent(it) } }
                launch { Application.getAccount().splitTunnel.summary.collect(::renderSplitTunnel) }
            }
        }
    }

    override fun onDestroy() {
        deleteDialog?.dismiss()
        deleteDialog = null
        deleteBinding = null
        super.onDestroy()
    }

    private fun appInfo() = viewModel.state.value.appInfo

    private fun render(state: AccountViewModel.UiState) {
        val links = MenuLinks.of(state.appInfo)
        renderHeader(state.header)
        renderSubscription(state.subscription, links.renew)
        renderLinks(links)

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

    /** "Off" at the end of the row; when on, "On" and what it does under the title. */
    private fun renderSplitTunnel(summary: SplitTunnelSummary) {
        val off = summary == SplitTunnelSummary.Off
        binding.accountSplitRow.menuRowValue.isVisible = true
        binding.accountSplitRow.menuRowValue.setText(if (off) R.string.split_tunnel_summary_off else R.string.split_tunnel_summary_on)
        binding.accountSplitRow.setSubtitle(
            when (summary) {
                SplitTunnelSummary.Off -> ""
                SplitTunnelSummary.NoneSelected -> getString(R.string.split_tunnel_summary_none)
                is SplitTunnelSummary.Bypass ->
                    resources.getQuantityString(R.plurals.split_tunnel_summary_bypass, summary.count, summary.count)
                is SplitTunnelSummary.OnlyThese ->
                    resources.getQuantityString(R.plurals.split_tunnel_summary_only, summary.count, summary.count)
            },
        )
    }

    /** Entries that lead nowhere are hidden, and so is HELP without FAQ and Support. */
    private fun renderLinks(links: MenuLinks) {
        binding.accountHelpSection.isVisible = links.helpSection
        binding.accountFaqRow.show(links.faq)
        binding.accountSupportRow.root.isVisible = links.support
        binding.accountSupportDivider.isVisible = MenuRows.dividersAbove(listOf(links.faq != null, links.support))[1]

        val about = MenuRows.dividersAbove(listOf(links.privacy != null, links.terms != null, true))
        binding.accountPrivacyRow.show(links.privacy)
        binding.accountTermsRow.show(links.terms)
        binding.accountTermsDivider.isVisible = about[1]
        binding.accountAboutDivider.isVisible = about[2]
    }

    private fun MenuRowBinding.show(target: PageTarget?) {
        root.isVisible = target != null
        setEnd(if (target is PageTarget.InApp) MenuRowEnd.CHEVRON else MenuRowEnd.BROWSER)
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

    private fun renderSubscription(subscription: AccountViewModel.SubscriptionState, hasRenewUrl: Boolean) {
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
        binding.accountRenew.isVisible = summary != null && hasRenewUrl
        binding.accountDevicesRow.menuRowValue.isVisible = summary?.usage?.hasLimit == true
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
        binding.accountPlan.text = summary.plan?.label(this) ?: getString(R.string.account_plan_none)
        val date = summary.expiresAtMillis?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) }
        binding.accountExpiry.text = when {
            summary.status == SubscriptionSummary.Status.NONE -> getString(PlanTexts.menuNoPlan(hasRenewUrl))
            date == null -> ""
            active -> getString(R.string.account_active_until, date)
            else -> getString(R.string.account_ended_on, date)
        }
        binding.accountExpiry.isVisible = binding.accountExpiry.text.isNotEmpty()
        binding.accountRenew.setText(if (summary.status == SubscriptionSummary.Status.NONE) R.string.account_get_plan else R.string.account_renew)
        if (summary.usage.hasLimit) {
            binding.accountDevicesRow.menuRowValue.text = getString(R.string.account_devices_usage, summary.usage.used, summary.usage.limit)
        }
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
        if (!opened) Snackbar.make(binding.root, R.string.routevpn_open_link_failed, Snackbar.LENGTH_LONG).setAnchorView(binding.accountTabs.root).show()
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
            Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).setAnchorView(binding.accountTabs.root).show()
        }
    }

    private companion object {
        val WRONG_CONFIRMATION = setOf(ErrorCodes.INVALID_CREDENTIALS, ErrorCodes.INVALID_CARD, ErrorCodes.INVALID_CARD_FORMAT)
    }
}
