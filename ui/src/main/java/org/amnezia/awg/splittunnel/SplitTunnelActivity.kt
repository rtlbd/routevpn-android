/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.databinding.ActivitySplitTunnelBinding
import org.amnezia.awg.ui.RouteVpnActivity
import org.amnezia.awg.util.ErrorMessages
import org.amnezia.awg.util.applicationScope

/**
 * Split tunnelling (approved design "Split tunnelling"): which apps use the VPN. Opened from
 * Settings. Renders [SplitTunnelViewModel]'s state; the rules live in [SplitTunnelScreen] and
 * [SplitTunnelScreenController].
 *
 * Changes are stored at once and applied to the RouteVPN tunnel 1.5 s after the last one (a
 * connected VPN reconnects once), or as soon as the screen stops. The result shows as a snackbar
 * while the screen is visible, or as a toast once it is gone. Needs no session: the setting is
 * the phone's, and it is kept after logging out.
 *
 * Search and "Show system apps" stay pinned above the list; focusing the field collapses the
 * controls above it, so the results stay visible with the keyboard open.
 */
class SplitTunnelActivity : RouteVpnActivity() {
    private lateinit var binding: ActivitySplitTunnelBinding
    private lateinit var adapter: SplitTunnelAdapter

    private val viewModel: SplitTunnelViewModel by viewModels {
        SplitTunnelViewModel.factory(
            Application.getAccount().splitTunnel,
            resources.getDimensionPixelSize(R.dimen.split_tunnel_app_icon),
        )
    }

    // What the switches and radio rows show now: flipped at once on a tap (so screen readers hear
    // the new state), then confirmed by the stored setting.
    private var enabled = false
    private var mode = SplitTunnelMode.EXCLUDE
    private var showSystem = false
    private var rendered = false
    private var renderedQuery = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySplitTunnelBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(binding.splitRoot)
        binding.splitToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        // The icon cache lives in the ViewModel, so a rotation does not load every icon again.
        adapter = SplitTunnelAdapter(viewModel.icons, lifecycleScope, viewModel::toggleApp)
        binding.splitList.layoutManager = LinearLayoutManager(this)
        binding.splitList.adapter = adapter
        // A toggled row is rebound in place (no cross-fade to a second view), so it does not blink
        // and TalkBack keeps its focus on it.
        (binding.splitList.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        // Package visibility (Android 11+): only some system apps are visible to RouteVPN.
        binding.splitSystemCaption.isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

        setUpSwitches()
        setUpSearch()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect { render(it) } }
                launch { viewModel.notices.collect { show(it) } }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.back()
    }

    override fun onRestart() {
        super.onRestart()
        // Apps may have been installed or removed while the screen was in the background.
        viewModel.reloadApps()
    }

    override fun onStop() {
        super.onStop()
        if (isChangingConfigurations) return
        // A change still waiting for its delay is applied now; this screen can no longer show the
        // result, so a toast does.
        viewModel.leave()?.let { toastWhenDone(applicationContext, it) }
    }

    private fun setUpSwitches() {
        binding.splitMasterRow.setOnClickListener {
            enabled = !enabled
            binding.splitMasterSwitch.isChecked = enabled
            viewModel.toggleEnabled()
        }
        CheckableRow.install(binding.splitMasterRow, CheckableRow.SWITCH) { enabled }

        binding.splitSystemRow.setOnClickListener {
            showSystem = !showSystem
            binding.splitSystemSwitch.isChecked = showSystem
            viewModel.toggleShowSystem()
        }
        CheckableRow.install(binding.splitSystemRow, CheckableRow.SWITCH) { showSystem }

        for ((row, rowMode) in listOf(
            binding.splitModeExclude to SplitTunnelMode.EXCLUDE,
            binding.splitModeInclude to SplitTunnelMode.INCLUDE,
        )) {
            row.setOnClickListener {
                if (mode == rowMode) return@setOnClickListener
                showMode(rowMode)
                viewModel.setMode(rowMode)
            }
            CheckableRow.install(row, CheckableRow.RADIO) { mode == rowMode }
        }
    }

    private fun setUpSearch() {
        binding.splitSearch.doAfterTextChanged { viewModel.setQuery(it?.toString().orEmpty()) }
        // The keyboard takes half the screen: move the field up under the toolbar, results below it.
        binding.splitSearch.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) binding.splitAppbar.setExpanded(false, true)
        }
        binding.splitSearch.setOnEditorActionListener { view, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            ContextCompat.getSystemService(this, InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
            view.clearFocus()
            true
        }
    }

    private fun render(state: SplitTunnelScreenState) {
        if (!state.ready) return
        val wasEnabled = rendered && enabled
        enabled = state.enabled
        binding.splitMasterSwitch.isChecked = state.enabled
        binding.splitMasterCaption.setText(if (state.enabled) R.string.split_tunnel_master_on else R.string.split_tunnel_master_off)
        for (view in listOf(binding.splitModeCard, binding.splitLockdownNote, binding.splitPinned, binding.splitList)) {
            view.isVisible = state.enabled
        }
        // Turned off while scrolled: the shorter controls must not stay half scrolled away.
        if (wasEnabled && !state.enabled) binding.splitAppbar.setExpanded(true, false)

        showMode(state.mode)
        binding.splitIncludeWarning.isVisible = state.enabled && state.includeEmptyWarning
        showSystem = state.showSystem
        binding.splitSystemSwitch.isChecked = state.showSystem
        // A new search starts at the top; otherwise stay at the top if the list was there (the
        // first chosen app adds "Selected · 1" above the rows on screen, which must not slide out
        // of view), and keep the position elsewhere.
        val toTop = state.query != renderedQuery || !binding.splitList.canScrollVertically(-1)
        renderedQuery = state.query
        adapter.submitList(state.rows) {
            if (toTop) binding.splitList.scrollToPosition(0)
        }

        if (!rendered) {
            // The first state is not a change: no switch animation.
            binding.splitMasterSwitch.jumpDrawablesToCurrentState()
            binding.splitSystemSwitch.jumpDrawablesToCurrentState()
            rendered = true
        }
    }

    private fun showMode(value: SplitTunnelMode) {
        mode = value
        binding.splitModeExclude.isSelected = value == SplitTunnelMode.EXCLUDE
        binding.splitModeInclude.isSelected = value == SplitTunnelMode.INCLUDE
    }

    private fun show(notice: SplitTunnelNotice) {
        when (notice) {
            SplitTunnelNotice.Reconnected -> snackbar(getString(R.string.split_tunnel_applied_reconnected), success = true).show()
            SplitTunnelNotice.Saved -> snackbar(getString(R.string.split_tunnel_applied_saved), success = true).show()
            is SplitTunnelNotice.ApplyFailed ->
                snackbar(getString(R.string.split_tunnel_apply_failed, ErrorMessages[notice.error]), success = false)
                    .setAction(R.string.routevpn_retry) { viewModel.retry() }
                    .show()
            SplitTunnelNotice.SaveFailed -> {
                snackbar(getString(R.string.split_tunnel_save_failed), success = false).show()
                // The tapped switch showed the change at once; go back to what is stored.
                rendered = false
                render(viewModel.state.value)
                adapter.notifyItemRangeChanged(0, adapter.itemCount)
            }
        }
    }

    /** The design's light bar: dark text, a green check mark after a successful change. */
    private fun snackbar(text: String, success: Boolean): Snackbar {
        val snackbar = Snackbar.make(binding.splitCoordinator, text, Snackbar.LENGTH_LONG)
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

    private companion object {
        /**
         * The result of the apply that runs as the screen goes away, as a toast in the app's scope.
         * Android 12+ shows at most two lines of toast text, so a failure says only that it failed
         * (the screen's snackbar shows the reason).
         */
        fun toastWhenDone(app: Context, pending: Deferred<SplitTunnelApplyOutcome>) {
            app.applicationScope.launch {
                val text = when (pending.await()) {
                    SplitTunnelApplyOutcome.Reconnected -> app.getString(R.string.split_tunnel_applied_reconnected)
                    is SplitTunnelApplyOutcome.Saved -> app.getString(R.string.split_tunnel_applied_saved)
                    is SplitTunnelApplyOutcome.Failed -> app.getString(R.string.split_tunnel_apply_failed_short)
                    is SplitTunnelApplyOutcome.SaveFailed -> app.getString(R.string.split_tunnel_save_failed)
                    SplitTunnelApplyOutcome.Unchanged -> return@launch
                }
                Toast.makeText(app, text, Toast.LENGTH_LONG).show()
            }
        }
    }
}
