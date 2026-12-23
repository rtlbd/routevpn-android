/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.databinding.ActivityDnsBinding
import org.amnezia.awg.databinding.DnsRowBinding
import org.amnezia.awg.splittunnel.CheckableRow
import org.amnezia.awg.ui.RouteVpnActivity
import org.amnezia.awg.util.ErrorMessages

/**
 * Settings > DNS (approved design): RouteVPN's own servers, two blocking services, or the user's
 * own. The first three apply on a tap; "Custom" opens two fields and applies on Save, until then the
 * current choice stays. [DnsApplier] stores and applies; a connected VPN reconnects once. Needs no
 * session: the setting is the phone's.
 */
class DnsActivity : RouteVpnActivity() {
    private lateinit var binding: ActivityDnsBinding
    private val dns by lazy { Application.getAccount().dns }

    private var stored = DnsSetting()
    private var loaded = false

    /** "Custom" is tapped open but not saved yet. */
    private var editing = false

    private val rows: List<Pair<DnsMode, DnsRowBinding>>
        get() = listOf(
            DnsMode.DEFAULT to binding.dnsDefault,
            DnsMode.BLOCK_ADS to binding.dnsAds,
            DnsMode.FAMILY to binding.dnsFamily,
            DnsMode.CUSTOM to binding.dnsCustom,
        )

    private val shownMode: DnsMode
        get() = if (editing) DnsMode.CUSTOM else stored.mode

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDnsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(binding.dnsRoot)
        binding.dnsToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        editing = savedInstanceState?.getBoolean(KEY_EDITING) ?: false

        for ((mode, row) in rows) {
            row.dnsRowTitle.setText(mode.title)
            row.dnsRowCaption.setText(mode.caption)
            row.root.setOnClickListener { choose(mode) }
            CheckableRow.install(row.root, CheckableRow.RADIO) { shownMode == mode }
        }
        setUpField(binding.dnsPrimaryField, required = true)
        setUpField(binding.dnsSecondaryField, required = false)
        binding.dnsSecondaryInput.setOnEditorActionListener { _, action, event ->
            val enter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            val done = action == EditorInfo.IME_ACTION_DONE || enter
            if (done) save()
            done
        }
        binding.dnsSave.setOnClickListener { save() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    dns.store.setting.collect {
                        stored = it
                        // After a rotation the fields have restored themselves.
                        if (!loaded && savedInstanceState == null) fillFields()
                        loaded = true
                        render()
                    }
                }
                launch { dns.applier.outcome.filterNotNull().collect(::show) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        binding.dnsPrivateNote.isVisible = privateDnsIsSet()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_EDITING, editing)
    }

    private fun choose(mode: DnsMode) {
        if (!loaded || mode == shownMode) return
        if (mode == DnsMode.CUSTOM) {
            editing = true
            render()
            binding.dnsPrimaryInput.requestFocus()
            return
        }
        editing = false
        hideKeyboard()
        // Back from an unsaved "Custom" to the choice in use: nothing changed.
        if (mode != stored.mode) {
            stored = stored.copy(mode = mode)
            dns.applier.change(stored)
        }
        render()
    }

    private fun save() {
        val fields = listOf(binding.dnsPrimaryField, binding.dnsSecondaryField)
        if (!fields.map { validate(it, required = it === binding.dnsPrimaryField) }.all { it }) return
        hideKeyboard()
        editing = false
        stored = DnsSetting(DnsMode.CUSTOM, fields.map(::text).filter { it.isNotEmpty() }.distinct())
        dns.applier.change(stored)
        render()
    }

    private fun setUpField(field: TextInputLayout, required: Boolean) {
        field.editText?.doAfterTextChanged {
            // A complete address that can never work is named at once.
            val local = DnsRules.check(text(field)) == DnsAddressCheck.LOCAL_NETWORK
            field.error = if (local) getString(R.string.dns_error_local) else null
            field.isErrorEnabled = local
            renderSave()
        }
        // Red only once the user is done with the field, not while an address is half typed.
        field.editText?.setOnFocusChangeListener { _, focused -> if (!focused && text(field).isNotEmpty()) validate(field, required) }
    }

    private fun validate(field: TextInputLayout, required: Boolean): Boolean {
        val error = errorOf(text(field), required)
        field.error = error?.let(::getString)
        field.isErrorEnabled = error != null
        return error == null
    }

    @StringRes
    private fun errorOf(address: String, required: Boolean): Int? = when {
        address.isEmpty() && !required -> null
        else -> when (DnsRules.check(address)) {
            DnsAddressCheck.OK -> null
            DnsAddressCheck.INVALID -> R.string.dns_error_invalid
            DnsAddressCheck.LOCAL_NETWORK -> R.string.dns_error_local
        }
    }

    private fun text(field: TextInputLayout): String = field.editText?.text?.toString().orEmpty().trim()

    private fun fillFields() {
        binding.dnsPrimaryInput.setText(stored.custom.getOrNull(0))
        binding.dnsSecondaryInput.setText(stored.custom.getOrNull(1))
    }

    private fun render() {
        for ((mode, row) in rows) row.root.isSelected = mode == shownMode
        binding.dnsFields.isVisible = shownMode == DnsMode.CUSTOM
        renderSave()
    }

    private fun renderSave() {
        binding.dnsSave.isEnabled = errorOf(text(binding.dnsPrimaryField), required = true) == null &&
            errorOf(text(binding.dnsSecondaryField), required = false) == null
    }

    private fun show(outcome: DnsOutcome) {
        dns.applier.shown(outcome)
        when (outcome) {
            DnsOutcome.Reconnected -> snackbar(getString(R.string.dns_reconnected), success = true).show()
            DnsOutcome.Saved -> snackbar(getString(R.string.dns_saved), success = true).show()
            is DnsOutcome.Failed -> snackbar(getString(R.string.dns_failed, ErrorMessages[outcome.error]), success = false)
                .setAction(R.string.routevpn_retry) { dns.applier.retry() }
                .show()
            is DnsOutcome.SaveFailed -> {
                snackbar(getString(R.string.split_tunnel_save_failed), success = false).show()
                // The tapped row showed the change at once; go back to what is stored.
                lifecycleScope.launch {
                    stored = dns.store.get()
                    render()
                }
            }
        }
    }

    /** Same light bar as the split-tunnelling screen. */
    private fun snackbar(text: String, success: Boolean): Snackbar {
        val snackbar = Snackbar.make(binding.dnsCoordinator, text, Snackbar.LENGTH_LONG)
            .setBackgroundTint(ContextCompat.getColor(this, R.color.routevpn_text_primary))
            .setTextColor(ContextCompat.getColor(this, R.color.routevpn_background))
            .setActionTextColor(ContextCompat.getColor(this, R.color.routevpn_primary_on_light))
        snackbar.view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.let { message ->
            message.maxLines = 4
            if (success) {
                message.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.split_tunnel_ic_check, 0, 0, 0)
                message.compoundDrawablePadding = resources.getDimensionPixelSize(R.dimen.split_tunnel_snackbar_icon_gap)
            }
        }
        return snackbar
    }

    private fun hideKeyboard() {
        val view: View = currentFocus ?: return
        ContextCompat.getSystemService(this, InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    /** True if the phone's Private DNS names a provider: Android then asks that one, whatever is chosen here. */
    private fun privateDnsIsSet(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val connectivity = ContextCompat.getSystemService(this, ConnectivityManager::class.java) ?: return false
        return connectivity.getLinkProperties(connectivity.activeNetwork)?.privateDnsServerName != null
    }

    private companion object {
        const val KEY_EDITING = "editing"
    }
}

/** The choice's name, on its row and in Settings. */
@get:StringRes
val DnsMode.title: Int
    get() = when (this) {
        DnsMode.DEFAULT -> R.string.dns_default
        DnsMode.BLOCK_ADS -> R.string.dns_ads
        DnsMode.FAMILY -> R.string.dns_family
        DnsMode.CUSTOM -> R.string.dns_custom
    }

@get:StringRes
private val DnsMode.caption: Int
    get() = when (this) {
        DnsMode.DEFAULT -> R.string.dns_default_caption
        DnsMode.BLOCK_ADS -> R.string.dns_ads_caption
        DnsMode.FAMILY -> R.string.dns_family_caption
        DnsMode.CUSTOM -> R.string.dns_custom_caption
    }
