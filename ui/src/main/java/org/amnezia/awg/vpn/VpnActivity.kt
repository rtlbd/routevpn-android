/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.ColorRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.appinfo.AppBanner
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.databinding.ActivityVpnBinding
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.ui.ApiErrorMessages
import org.amnezia.awg.ui.BannerCard
import org.amnezia.awg.ui.MainTab
import org.amnezia.awg.ui.PlanTexts
import org.amnezia.awg.ui.RouteVpnActivity
import org.amnezia.awg.ui.UpdatePrompt
import org.amnezia.awg.ui.setUp
import org.amnezia.awg.util.ErrorMessages

/**
 * VPN home: status, connection time, the round connect button and (while connected) download and
 * upload in one card; the server location, which opens the location sheet ([LocationSheet]); the
 * plan; an offer or news when the Core has one ([HomeBanner]); and the bottom bar shared with the
 * menu. Logic lives in [VpnController] (through [VpnViewModel]); this class draws [VpnUiState] and
 * [Traffic], asks for VPN consent the way `TunnelToggleActivity` does, and carries out [VpnEffect]s.
 */
class VpnActivity : RouteVpnActivity() {
    private lateinit var binding: ActivityVpnBinding
    private val viewModel: VpnViewModel by viewModels()
    private lateinit var locationSheet: LocationSheet
    private lateinit var bannerCard: BannerCard
    private var lastLook: VpnLook? = null

    /** Turns the ring around the button while connecting; with animations off the ring stands still. */
    private val ringTurn by lazy {
        ObjectAnimator.ofFloat(binding.vpnConnectProgress, View.ROTATION, 0f, 360f).apply {
            duration = RING_TURN_MILLIS
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
        }
    }

    /** `/app/config` asked for an update; kept across recreation so the prompt comes back. */
    private var updateRequired = false
    private var updateUrl: String? = null
    private var updateDialog: AlertDialog? = null

    private val consentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) viewModel.connect() else viewModel.onConsentDenied()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Application.getAccount().isAvailable) {
            // A build without the RouteVPN API has no screens: the launch screen says so and closes.
            startActivity(Navigation.launch(this))
            finish()
            return
        }
        binding = ActivityVpnBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(binding.vpnRoot)
        updateRequired = savedInstanceState?.getBoolean(STATE_UPDATE_REQUIRED) ?: false
        updateUrl = savedInstanceState?.getString(STATE_UPDATE_URL)

        locationSheet = LocationSheet(
            context = this,
            onPick = { viewModel.selectLocation(it.code) },
            onShownChanged = ::showLocationOpen,
        )
        binding.vpnTabs.setUp(MainTab.HOME) { tab ->
            if (tab == MainTab.LOCATIONS) showLocations() else startActivity(Navigation.account(this))
        }
        binding.vpnConnect.setOnClickListener { onConnectButton() }
        binding.vpnLocation.setOnClickListener { showLocations() }
        binding.vpnPlan.setOnClickListener { startActivity(Navigation.account(this)) }
        binding.vpnPlanRenew.setOnClickListener { openRenew(viewModel.state.value.renewUrl) }
        binding.vpnLoadRetry.setOnClickListener { viewModel.retryLoad() }
        binding.vpnRenew.setOnClickListener { openRenew(viewModel.state.value.renewUrl) }
        bannerCard = with(binding) {
            BannerCard(vpnBanner, vpnBannerTitle, vpnBannerText, vpnBannerIcon, vpnBannerFlag, ::showLinkFailed)
        }
        renderTraffic(Traffic())
        binding.vpnTime.setOnChronometerTickListener { chronometer ->
            chronometer.text = VpnFormat.duration(SystemClock.elapsedRealtime() - chronometer.base, VpnTexts.locale(this))
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.effects.collect(::handle) }
                launch { viewModel.traffic.collect { renderTraffic(it ?: Traffic()) } }
                launch { viewModel.banner.collect(::renderBanner) }
            }
        }
        if (updateRequired) showUpdateRequired(updateUrl)
        // Normally the menu comes back to this screen (onNewIntent); only a new one reads its own intent.
        if (savedInstanceState == null) openLocationsFrom(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (::binding.isInitialized) openLocationsFrom(intent)
    }

    /** The menu's bottom bar opens this screen with the location sheet ([Navigation.home]). */
    private fun openLocationsFrom(intent: Intent) {
        if (intent.getBooleanExtra(Navigation.EXTRA_LOCATIONS, false)) showLocations()
    }

    override fun onStart() {
        super.onStart()
        if (::binding.isInitialized) viewModel.onVisible()
    }

    override fun onStop() {
        if (::binding.isInitialized) {
            viewModel.onHidden()
            binding.vpnTime.stop()
            ringTurn.cancel()
            lastLook = null // The first state after onStart draws the button again and restarts the ring.
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (::locationSheet.isInitialized) locationSheet.dismiss()
        updateDialog?.dismiss()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_UPDATE_REQUIRED, updateRequired)
        outState.putString(STATE_UPDATE_URL, updateUrl)
    }

    private fun onConnectButton() {
        when (viewModel.state.value.action) {
            ConnectAction.CONNECT -> requestConsentAndConnect()
            ConnectAction.CANCEL, ConnectAction.DISCONNECT -> viewModel.disconnect()
            ConnectAction.NONE -> Unit
        }
    }

    /** VPN consent as in TunnelToggleActivity: only the userspace backend needs it. */
    private fun requestConsentAndConnect() {
        lifecycleScope.launch {
            val consent = try {
                if (Application.getBackend() is GoBackend) GoBackend.VpnService.prepare(this@VpnActivity) else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Could not check VPN permission: ${e.javaClass.simpleName}")
                null
            }
            if (consent == null) {
                viewModel.connect()
                return@launch
            }
            try {
                consentLauncher.launch(consent)
            } catch (e: ActivityNotFoundException) {
                viewModel.onConsentDenied()
            }
        }
    }

    private fun render(state: VpnUiState) {
        renderStatus(state)
        renderLocation(state)
        renderPlan(state)
        val error = state.loadError
        binding.vpnLoadError.isVisible = error != null
        if (error != null) binding.vpnLoadErrorText.text = ApiErrorMessages.message(this, error)
        locationSheet.update(state.locations, state.selected, state.recent)
    }

    /** The first card: status, connection time, the round button, Renew / Get a plan, traffic. */
    private fun renderStatus(state: VpnUiState) {
        val look = state.look
        val none = state.access == SubscriptionAccess.NONE
        if (lastLook != look) {
            lastLook = look
            drawButton(look)
        }
        val title = getString(
            when (look) {
                VpnLook.OFF -> R.string.vpn_status_off
                VpnLook.CONNECTING -> R.string.vpn_status_connecting
                VpnLook.ON -> R.string.vpn_status_on
                VpnLook.EXPIRED -> if (none) R.string.vpn_status_no_plan else R.string.vpn_status_expired
            },
        )
        val label = getString(
            when (state.action) {
                ConnectAction.CANCEL -> R.string.vpn_button_cancel
                ConnectAction.DISCONNECT -> R.string.vpn_button_disconnect
                ConnectAction.CONNECT, ConnectAction.NONE -> R.string.vpn_button_connect
            },
        )
        binding.vpnStatusTitle.text = title
        binding.vpnStatusDetail.isVisible = look == VpnLook.EXPIRED
        if (look == VpnLook.EXPIRED) {
            binding.vpnStatusDetail.setText(PlanTexts.vpnDetail(none, canRenew = state.renewUrl != null))
        }
        binding.vpnConnect.isEnabled = state.action != ConnectAction.NONE
        binding.vpnConnect.contentDescription = getString(R.string.vpn_button_description, label, title)

        val ended = none || state.access == SubscriptionAccess.EXPIRED
        binding.vpnRenew.isVisible = ended && state.renewUrl != null
        binding.vpnRenew.setText(if (none) R.string.vpn_get_plan else R.string.vpn_renew)

        binding.vpnTraffic.isVisible = look == VpnLook.ON
        renderTime(state.connectedSince.takeIf { look == VpnLook.ON })
    }

    private fun drawButton(look: VpnLook) {
        val connecting = look == VpnLook.CONNECTING
        val icon = when (look) {
            VpnLook.OFF, VpnLook.ON -> R.color.routevpn_on_primary
            VpnLook.CONNECTING -> R.color.routevpn_text_primary
            VpnLook.EXPIRED -> R.color.routevpn_text_hint
        }
        val title = when (look) {
            VpnLook.OFF, VpnLook.CONNECTING -> R.color.routevpn_text_primary
            VpnLook.ON -> R.color.routevpn_success_text
            VpnLook.EXPIRED -> R.color.routevpn_danger_text
        }
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(
                when (look) {
                    VpnLook.OFF -> color(R.color.routevpn_primary)
                    VpnLook.CONNECTING -> Color.TRANSPARENT
                    VpnLook.ON -> color(R.color.routevpn_connected)
                    VpnLook.EXPIRED -> color(R.color.routevpn_disabled)
                },
            )
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        binding.vpnConnect.background = RippleDrawable(ColorStateList.valueOf(RIPPLE), circle, mask)
        binding.vpnConnectProgress.isVisible = connecting
        if (connecting) ringTurn.start() else ringTurn.cancel()
        ImageViewCompat.setImageTintList(binding.vpnConnectIcon, ColorStateList.valueOf(color(icon)))
        binding.vpnStatusTitle.setTextColor(color(title))
    }

    /** [since] is null when not connected or not known; the empty line stays, so nothing moves. */
    private fun renderTime(since: Long?) {
        binding.vpnTime.isInvisible = since == null
        if (since == null) {
            binding.vpnTime.stop()
            return
        }
        binding.vpnTime.base = since
        binding.vpnTime.text = VpnFormat.duration(SystemClock.elapsedRealtime() - since, VpnTexts.locale(this))
        binding.vpnTime.start()
    }

    private fun renderTraffic(traffic: Traffic) {
        val locale = VpnTexts.locale(this)
        val down = VpnFormat.dataSize(traffic.downloadPerSecond, locale)
        val up = VpnFormat.dataSize(traffic.uploadPerSecond, locale)
        binding.vpnDownloadSpeed.text = down.value
        binding.vpnDownloadUnit.text = getString(R.string.vpn_traffic_per_second, down.unit)
        binding.vpnDownloadTotal.text = getString(R.string.vpn_traffic_total, VpnFormat.dataSize(traffic.downloaded, locale))
        binding.vpnUploadSpeed.text = up.value
        binding.vpnUploadUnit.text = getString(R.string.vpn_traffic_per_second, up.unit)
        binding.vpnUploadTotal.text = getString(R.string.vpn_traffic_total, VpnFormat.dataSize(traffic.uploaded, locale))
    }

    private fun renderPlan(state: VpnUiState) {
        val subscription = state.subscription
        val active = state.access == SubscriptionAccess.ACTIVE
        val shown = subscription != null && (active || state.access == SubscriptionAccess.EXPIRED)
        binding.vpnPlan.isVisible = shown
        if (subscription == null || !shown) return
        val end = VpnTexts.planEnd(this, subscription)
        val ending = if (active) VpnTexts.planEnding(this, subscription) else null
        binding.vpnPlanName.text = VpnTexts.planName(this, subscription)
        binding.vpnPlanEnd.text = when {
            ending != null -> ending
            active || end.isEmpty() -> end
            else -> getString(R.string.vpn_plan_ended, end)
        }
        binding.vpnPlanEnd.setTextColor(color(if (ending != null) R.color.routevpn_connecting else R.color.routevpn_text_secondary))
        val renew = ending != null && state.renewUrl != null
        binding.vpnPlanRenew.isVisible = renew
        binding.vpnPlanChevron.isVisible = !renew
    }

    private fun renderBanner(banner: AppBanner?) {
        binding.vpnBanner.isVisible = banner != null
        if (banner == null) return
        bannerCard.draw(banner, VpnTexts.locale(this))
        binding.vpnBannerClose.setOnClickListener { viewModel.closeBanner(banner) }
    }

    private fun renderLocation(state: VpnUiState) {
        val server = state.autoServer
        val option = server ?: state.selectedOption
        val name = VpnTexts.locationName(this, option)
        LocationBadge.bind(binding.vpnLocationBadge, binding.vpnLocationAutoIcon, binding.vpnLocationCode, binding.vpnLocationFlag, option)
        binding.vpnLocationName.text = name
        val detail = if (server != null) VpnTexts.autoServerDetail(this, server) else VpnTexts.locationDetail(this, option)
        binding.vpnLocationDetail.text = detail
        binding.vpnLocationDetail.isVisible = detail.isNotEmpty()
        binding.vpnLocation.contentDescription = getString(
            R.string.vpn_location_description,
            listOf(name, detail).filter { it.isNotEmpty() }.joinToString(", "),
        )
    }

    private fun showLocations() {
        val state = viewModel.state.value
        locationSheet.show(state.locations, state.selected, state.recent)
    }

    private fun showLocationOpen(open: Boolean) {
        binding.vpnLocation.setStrokeColor(color(if (open) R.color.routevpn_accent else R.color.routevpn_surface_border))
    }

    private fun handle(effect: VpnEffect) {
        when (effect) {
            is VpnEffect.Notice -> showNotice(effect.notice)
            VpnEffect.OpenDevicesForLimit -> startActivity(Navigation.devices(this, deviceLimitReached = true))
            VpnEffect.SessionEnded -> {
                // The refresh token was refused: log in again, but leave a running VPN alone.
                startActivity(Navigation.auth(this, reason = Navigation.REASON_SESSION_EXPIRED))
                finish()
            }
            is VpnEffect.UpdateRequired -> showUpdateRequired(effect.updateUrl)
        }
    }

    private fun showNotice(notice: VpnNotice) {
        val message = when (notice) {
            is VpnNotice.Api -> if (notice.action == NoticeAction.RENEW) {
                getString(PlanTexts.connectRefused(canRenew = viewModel.state.value.renewUrl != null))
            } else {
                ApiErrorMessages.message(this, notice.result)
            }
            VpnNotice.BadServerConfig -> getString(R.string.api_error_bad_server_config)
            is VpnNotice.Engine -> getString(R.string.vpn_engine_error, ErrorMessages[notice.error])
            VpnNotice.SubscriptionEnded -> getString(R.string.vpn_subscription_ended_disconnected)
            VpnNotice.UsedSavedConfig -> getString(R.string.vpn_used_saved_config)
            VpnNotice.ConsentDenied -> getString(R.string.vpn_consent_denied)
            VpnNotice.DisconnectFailed -> getString(R.string.vpn_disconnect_failed)
        }
        val snackbar = Snackbar.make(binding.vpnRoot, message, Snackbar.LENGTH_LONG)
            .setTextMaxLines(4)
            .setAnchorView(binding.vpnTabs.root)
        when ((notice as? VpnNotice.Api)?.action ?: NoticeAction.NONE) {
            NoticeAction.RENEW -> viewModel.state.value.renewUrl?.let { url -> snackbar.setAction(R.string.vpn_renew) { openRenew(url) } }
            NoticeAction.USE_AUTO -> snackbar.setAction(R.string.vpn_use_auto) { viewModel.selectLocation(LocationOption.AUTO_CODE) }
            NoticeAction.RETRY -> snackbar.setAction(R.string.routevpn_retry) { onConnectButton() }
            NoticeAction.NONE -> Unit
        }
        snackbar.show()
    }

    private fun showUpdateRequired(url: String?) {
        updateRequired = true
        updateUrl = url
        if (updateDialog?.isShowing == true) return
        updateDialog = UpdatePrompt.show(this, url)
    }

    private fun openRenew(url: String?) {
        if (!Navigation.openRenew(this, url)) showLinkFailed()
    }

    private fun showLinkFailed() = Toast.makeText(this, R.string.routevpn_open_link_failed, Toast.LENGTH_LONG).show()

    private fun color(@ColorRes id: Int): Int = ContextCompat.getColor(this, id)

    private companion object {
        const val TAG = "AmneziaWG/VpnActivity"
        const val STATE_UPDATE_REQUIRED = "vpn_update_required"
        const val STATE_UPDATE_URL = "vpn_update_url"

        /** Press feedback on the filled button: white at 20 %. */
        const val RIPPLE = 0x33FFFFFF
        const val RING_TURN_MILLIS = 1100L
    }
}
