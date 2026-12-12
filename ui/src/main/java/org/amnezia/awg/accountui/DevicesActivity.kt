/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import android.os.Bundle
import android.text.format.DateUtils
import androidx.activity.viewModels
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.databinding.ActivityDevicesBinding
import org.amnezia.awg.databinding.DevicesItemBinding
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.ui.ApiErrorMessages
import org.amnezia.awg.ui.RouteVpnActivity
import java.util.IllformedLocaleException
import java.util.Locale

/**
 * The account's devices (Devices design): "x of N devices used", one card per device with Remove
 * (not for this phone), loading / error + Retry / empty states, and the device-limit note. Opened
 * with [Navigation.EXTRA_DEVICE_LIMIT] when `/vpn/config` answered DEVICE_LIMIT_REACHED.
 */
class DevicesActivity : RouteVpnActivity() {
    private lateinit var binding: ActivityDevicesBinding

    private val viewModel: DevicesViewModel by viewModels { DevicesViewModel.factory(Application.getAccount()) }

    /** What the list shows now, so re-renders that change nothing keep the views (and focus). */
    private var shownDevices: List<DeviceItem>? = null
    private var shownRemoving: Set<String> = emptySet()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDevicesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(findViewById(R.id.devices_root))
        if (!Application.getAccount().isAvailable) {
            startActivity(Navigation.launch(this))
            finish()
            return
        }

        binding.devicesToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.devicesLimitBox.isVisible = intent.getBooleanExtra(Navigation.EXTRA_DEVICE_LIMIT, false)
        binding.devicesRetry.setOnClickListener { viewModel.load() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect { render(it) } }
                launch { viewModel.events.collect { onEvent(it) } }
            }
        }
    }

    private fun render(state: DevicesViewModel.UiState) {
        val list = state.list
        binding.devicesProgress.isVisible = list is DevicesViewModel.ListState.Loading
        binding.devicesError.isVisible = list is DevicesViewModel.ListState.Failed
        if (list is DevicesViewModel.ListState.Failed) {
            binding.devicesErrorText.text = ApiErrorMessages.message(this, list.result)
        }
        val devices = (list as? DevicesViewModel.ListState.Loaded)?.devices
        binding.devicesEmpty.isVisible = devices?.isEmpty() == true
        binding.devicesList.isVisible = !devices.isNullOrEmpty()
        if (devices != shownDevices || state.removing != shownRemoving) renderList(devices.orEmpty(), state.removing)

        val subscription = state.subscription
        val usage = subscription?.usage
        binding.devicesUsageBlock.isVisible = devices != null && usage?.hasLimit == true
        if (subscription != null && usage != null && usage.hasLimit) {
            binding.devicesUsageText.text = getString(R.string.devices_usage, usage.used, usage.limit)
            binding.devicesUsageBar.max = usage.limit
            binding.devicesUsageBar.progress = usage.progress
            binding.devicesPlan.text = planLabel(subscription.plan)
            binding.devicesPlan.isVisible = subscription.plan != null
        }
        binding.devicesInfoBox.isVisible = devices != null
        binding.devicesInfoText.text = if (usage != null && usage.hasLimit) {
            resources.getQuantityString(R.plurals.devices_info, usage.limit, usage.limit)
        } else {
            getString(R.string.devices_info_no_limit)
        }
    }

    private fun renderList(devices: List<DeviceItem>, removing: Set<String>) {
        shownDevices = devices
        shownRemoving = removing
        binding.devicesList.removeAllViews()
        val now = System.currentTimeMillis()
        for (device in devices) {
            val row = DevicesItemBinding.inflate(layoutInflater, binding.devicesList, false)
            row.deviceName.text = device.name
            row.deviceCurrent.isVisible = device.current
            row.deviceMeta.text = meta(device, now)
            row.deviceRemove.isVisible = device.removable
            row.deviceRemove.isEnabled = device.id !in removing
            row.deviceRemove.contentDescription = getString(R.string.devices_remove_description, device.name)
            row.deviceRemove.setOnClickListener { confirmRemove(device) }
            binding.devicesList.addView(row.root)
        }
    }

    private fun meta(device: DeviceItem, now: Long): String {
        val lastUsed = device.lastUsedMillis?.let { millis ->
            val relative = DateUtils.getRelativeTimeSpanString(millis.coerceAtMost(now), now, DateUtils.MINUTE_IN_MILLIS)
            getString(R.string.devices_last_used, relative)
        } ?: getString(R.string.devices_never_used)
        val country = device.countryCode?.let { code ->
            val name = try {
                Locale.Builder().setRegion(code).build().displayCountry
            } catch (_: IllformedLocaleException) {
                null
            }
            name?.takeIf { it.isNotBlank() && it != code } ?: code
        }
        return if (country == null) lastUsed else getString(R.string.devices_meta_format, country, lastUsed)
    }

    private fun planLabel(plan: PlanName?): String? = when (plan) {
        null -> null
        PlanName.Monthly -> getString(R.string.account_plan_monthly)
        PlanName.Yearly -> getString(R.string.account_plan_yearly)
        PlanName.Prepaid -> getString(R.string.account_plan_prepaid)
        is PlanName.Other -> plan.text
    }

    private fun confirmRemove(device: DeviceItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.devices_remove_title, device.name))
            .setMessage(R.string.devices_remove_message)
            .setNegativeButton(R.string.routevpn_cancel, null)
            .setPositiveButton(R.string.devices_remove) { _, _ -> viewModel.remove(device) }
            .show()
    }

    private fun onEvent(event: DevicesViewModel.Event) {
        when (event) {
            is DevicesViewModel.Event.Removed ->
                Snackbar.make(binding.root, getString(R.string.devices_removed, event.name), Snackbar.LENGTH_SHORT).show()
            is DevicesViewModel.Event.RemoveFailed ->
                Snackbar.make(binding.root, ApiErrorMessages.message(this, event.result), Snackbar.LENGTH_LONG).show()
            DevicesViewModel.Event.SessionExpired -> {
                // Refresh token rejected: back to login; a running VPN keeps running (product rule).
                startActivity(Navigation.auth(this, reason = Navigation.REASON_SESSION_EXPIRED))
                finish()
            }
        }
    }
}
