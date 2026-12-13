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
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.amnezia.awg.Application
import org.amnezia.awg.BuildConfig
import org.amnezia.awg.QuickTileService
import org.amnezia.awg.R
import org.amnezia.awg.databinding.ActivityRouteSettingsBinding
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.ui.RouteVpnActivity

/**
 * RouteVPN settings: add the Quick Settings tile (Android 13+), view logs, and the app and
 * engine versions. Opened from the account menu.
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

        binding.settingsTileRow.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) requestAddTile()
        }

        binding.settingsLogsRow.setOnClickListener { startActivity(Navigation.logs(this)) }

        binding.settingsAppVersion.text = getString(R.string.settings_app_version, BuildConfig.VERSION_NAME)
        binding.settingsEngineVersion.setText(R.string.settings_engine_version_checking)
        lifecycleScope.launch { showEngineVersion() }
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

    private fun showTileRow(visible: Boolean) {
        binding.settingsTileRow.isVisible = visible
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

    private suspend fun showEngineVersion() {
        val version = try {
            val backend = Application.getBackend()
            withContext(Dispatchers.IO) { backend.version }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Could not read the engine version: ${e.javaClass.simpleName}")
            null
        }
        binding.settingsEngineVersion.text = if (version.isNullOrBlank()) {
            getString(R.string.settings_engine_version_unknown)
        } else {
            getString(R.string.settings_engine_version, version)
        }
    }

    private companion object {
        const val TAG = "AmneziaWG/RouteSettings"
    }
}
