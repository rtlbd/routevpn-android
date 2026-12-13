/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.settings

import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.QuickTileService
import org.amnezia.awg.R
import org.amnezia.awg.databinding.ActivityRouteSettingsBinding
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.splittunnel.SplitTunnelSummary
import org.amnezia.awg.ui.MenuRowEnd
import org.amnezia.awg.ui.RouteVpnActivity
import org.amnezia.awg.ui.setSubtitle
import org.amnezia.awg.ui.setUp

/**
 * RouteVPN settings: split tunnelling (first, with a "NEW" chip and a summary of the setting), add
 * the Quick Settings tile (Android 13+) and view logs. Opened from the menu, which shows the app
 * version at its bottom; the engine is not named or versioned here.
 *
 * There is no "restore after restart" switch: with the userspace engine (GoBackend) the
 * `restore_on_boot` knob has no effect (TunnelManager brings back the tunnels that were running
 * whenever the process starts), and the old settings screen hid it for the same reason.
 */
class RouteSettingsActivity : RouteVpnActivity() {
    private lateinit var binding: ActivityRouteSettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRouteSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(binding.settingsRoot)

        binding.settingsToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        binding.settingsSplitRow.setUp(
            R.drawable.settings_ic_split,
            R.string.split_tunnel_title,
            MenuRowEnd.CHEVRON,
            badge = R.string.split_tunnel_new_badge,
        ) { startActivity(Navigation.splitTunnel(this)) }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Application.getAccount().splitTunnel.summary.collect { summary ->
                    binding.settingsSplitRow.setSubtitle(summaryText(summary))
                }
            }
        }

        // No end icon on the tile row: it opens a system prompt, not another screen.
        binding.settingsTileRow.setUp(
            R.drawable.settings_ic_tile,
            R.string.settings_tile_title,
            end = null,
            subtitle = R.string.settings_tile_summary,
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) requestAddTile()
        }
        binding.settingsLogsRow.setUp(
            R.drawable.settings_ic_logs,
            R.string.settings_logs_title,
            MenuRowEnd.CHEVRON,
            subtitle = R.string.settings_logs_summary,
        ) { startActivity(Navigation.logs(this)) }

        showTileRow(false) // Until QuickTileState is read in onResume.
    }

    override fun onResume() {
        super.onResume()
        // The tile may have been added or removed in the system UI meanwhile.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        lifecycleScope.launch {
            val added = try {
                QuickTileState.isAdded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Could not read the tile state: ${e.javaClass.simpleName}")
                false
            }
            showTileRow(!added)
        }
    }

    private fun summaryText(summary: SplitTunnelSummary): String = when (summary) {
        SplitTunnelSummary.Off -> getString(R.string.split_tunnel_summary_off)
        SplitTunnelSummary.NoneSelected -> getString(R.string.split_tunnel_summary_none)
        is SplitTunnelSummary.Bypass ->
            resources.getQuantityString(R.plurals.split_tunnel_summary_bypass, summary.count, summary.count)
        is SplitTunnelSummary.OnlyThese ->
            resources.getQuantityString(R.plurals.split_tunnel_summary_only, summary.count, summary.count)
    }

    private fun showTileRow(visible: Boolean) {
        binding.settingsTileRow.root.isVisible = visible
        binding.settingsTileDivider.isVisible = visible
    }

    /** Same request as the removed QuickTilePreference. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun requestAddTile() {
        val statusBarManager = getSystemService(StatusBarManager::class.java) ?: return
        statusBarManager.requestAddTileService(
            ComponentName(this, QuickTileService::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.ic_tile),
            mainExecutor,
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> {
                    showTileRow(false)
                    lifecycleScope.launch { QuickTileState.setAdded(true) }
                }
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                else -> Toast.makeText(this, getString(R.string.settings_tile_failure, result), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private companion object {
        const val TAG = "AmneziaWG/RouteSettings"
    }
}
