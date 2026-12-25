/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.databinding.ActivityDnsBinding
import org.amnezia.awg.databinding.DnsEncryptionBinding
import org.amnezia.awg.databinding.DnsRowBinding
import org.amnezia.awg.dns.proxy.DnsProtocol
import org.amnezia.awg.splittunnel.CheckableRow
import org.amnezia.awg.ui.RouteVpnActivity
import org.amnezia.awg.util.ErrorMessages

/**
 * Settings > DNS (approved design): RouteVPN's own servers, two blocking services with DoT or DoH,
 * and the servers the user added ([DnsServerSheet] adds, changes and deletes them). A tap applies at
 * once: [DnsApplier] stores the choice, and a connected VPN reconnects once if it has to. Needs no
 * session: the setting is the phone's.
 */
class DnsActivity : RouteVpnActivity(), DnsServerSheet.Host {
    private lateinit var binding: ActivityDnsBinding
    private val dns by lazy { Application.getAccount().dns }

    private var stored = DnsSetting()
    private var loaded = false
    private var rendering = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDnsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(binding.dnsRoot)
        binding.dnsToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        setUp(binding.dnsDefault, R.string.dns_default, R.string.dns_default_caption, null)
        setUp(binding.dnsAds, DnsPreset.BLOCK_ADS.title, R.string.dns_ads_caption, DnsPreset.BLOCK_ADS.name)
        setUp(binding.dnsFamily, DnsPreset.FAMILY.title, R.string.dns_family_caption, DnsPreset.FAMILY.name)
        setUp(binding.dnsAdsEncryption)
        setUp(binding.dnsFamilyEncryption)
        binding.dnsAdd.setOnClickListener { if (loaded) DnsServerSheet.show(supportFragmentManager, null) }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    dns.store.setting.collect {
                        stored = it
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

    private fun setUp(row: DnsRowBinding, @StringRes title: Int, @StringRes caption: Int, id: String?) {
        row.dnsRowTitle.setText(title)
        row.dnsRowCaption.setText(caption)
        row.root.setOnClickListener { change(stored.copy(selected = id)) }
        CheckableRow.install(row.root, CheckableRow.RADIO) { stored.selected == id }
    }

    private fun setUp(encryption: DnsEncryptionBinding) {
        encryption.dnsEncryptionChoice.root.addOnButtonCheckedListener { group, buttonId, checked ->
            if (checked && !rendering) change(stored.copy(encryption = group.protocolOf(buttonId)))
        }
    }

    /** Shown at once; the store and the tunnel follow. */
    private fun change(setting: DnsSetting) {
        if (!loaded || setting == stored) return
        stored = setting
        dns.applier.change(setting)
        render()
    }

    override fun server(id: String): CustomDns? = stored.custom.firstOrNull { it.id == id }

    /** A new server is used at once; a changed one stays as chosen or not as it was. */
    override fun save(server: CustomDns) {
        val new = server(server.id) == null
        change(stored.with(server).let { if (new) it.copy(selected = server.id) else it })
    }

    override fun delete(id: String) = change(stored.without(id))

    private fun render() {
        rendering = true
        binding.dnsDefault.root.isSelected = stored.selected == null
        binding.dnsAds.root.isSelected = stored.preset == DnsPreset.BLOCK_ADS
        binding.dnsFamily.root.isSelected = stored.preset == DnsPreset.FAMILY
        binding.dnsAdsEncryption.root.isVisible = stored.preset == DnsPreset.BLOCK_ADS
        binding.dnsFamilyEncryption.root.isVisible = stored.preset == DnsPreset.FAMILY
        for (encryption in listOf(binding.dnsAdsEncryption, binding.dnsFamilyEncryption)) {
            encryption.dnsEncryptionChoice.root.check(stored.encryption.button)
        }
        renderCustom()
        rendering = false
    }

    private fun renderCustom() {
        val list = binding.dnsCustomList
        while (list.childCount > stored.custom.size) list.removeViewAt(list.childCount - 1)
        while (list.childCount < stored.custom.size) DnsRowBinding.inflate(layoutInflater, list, true)
        stored.custom.forEachIndexed { index, server ->
            val row = DnsRowBinding.bind(list.getChildAt(index))
            row.dnsRowTitle.text = server.name
            row.dnsRowCaption.text = getString(
                R.string.dns_custom_caption,
                getString(server.protocol.label),
                server.addresses.joinToString(", ") { DnsAddress.host(server.protocol, it) },
            )
            row.root.isSelected = stored.selected == server.id
            row.root.setOnClickListener { change(stored.copy(selected = server.id)) }
            CheckableRow.install(row.root, CheckableRow.RADIO) { stored.selected == server.id }
            row.dnsRowEdit.isVisible = true
            row.dnsRowEdit.contentDescription = getString(R.string.dns_edit_named, server.name)
            row.dnsRowEdit.setOnClickListener { DnsServerSheet.show(supportFragmentManager, server.id) }
        }
    }

    private fun show(outcome: DnsOutcome) {
        dns.applier.shown(outcome)
        when (outcome) {
            DnsOutcome.Reconnected -> snackbar(getString(R.string.dns_reconnected), success = true).show()
            DnsOutcome.Changed -> snackbar(getString(R.string.dns_changed), success = true).show()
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

    /** True if the phone's Private DNS names a provider: Android then asks that one, whatever is chosen here. */
    private fun privateDnsIsSet(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val connectivity = ContextCompat.getSystemService(this, ConnectivityManager::class.java) ?: return false
        return connectivity.getLinkProperties(connectivity.activeNetwork)?.privateDnsServerName != null
    }
}

@get:StringRes
private val DnsPreset.title: Int
    get() = when (this) {
        DnsPreset.BLOCK_ADS -> R.string.dns_ads
        DnsPreset.FAMILY -> R.string.dns_family
    }

@get:StringRes
private val DnsProtocol.label: Int
    get() = when (this) {
        DnsProtocol.PLAIN -> R.string.dns_ip
        DnsProtocol.DOT -> R.string.dns_dot
        DnsProtocol.DOH -> R.string.dns_doh
    }

/** The choice's name, for the settings row. */
fun DnsSetting.title(text: (Int) -> String): String =
    selectedCustom?.name ?: text(preset?.title ?: R.string.dns_default)

/** The buttons of `dns_protocol.xml` (off or IP, DoT, DoH). */
internal val DnsProtocol.button: Int
    get() = when (this) {
        DnsProtocol.PLAIN -> R.id.dns_choice_plain
        DnsProtocol.DOT -> R.id.dns_choice_dot
        DnsProtocol.DOH -> R.id.dns_choice_doh
    }

internal fun MaterialButtonToggleGroup.protocolOf(buttonId: Int = checkedButtonId): DnsProtocol =
    DnsProtocol.entries.firstOrNull { it.button == buttonId } ?: DnsProtocol.DOH
