/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.amnezia.awg.Application
import org.amnezia.awg.backend.AwgQuickBackend
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.configStore.FileConfigStore
import org.amnezia.awg.util.RootShell
import org.amnezia.awg.util.ToolsInstaller

/**
 * One-time step for users who ran the removed root kernel-module mode (versions up to 1.0.8,
 * `enable_kernel_module` knob on). The app now always uses GoBackend, which cannot see or stop a
 * tunnel that awg-quick brought up in the kernel, so [TunnelManager][org.amnezia.awg.model.TunnelManager]
 * loads such a tunnel as DOWN and [LegacyTunnelCleanup] would only delete its config, leaving the
 * kernel interface and its routes up until a reboot.
 *
 * Before the cleanup deletes any config, this brings every running kernel tunnel down once with a
 * throwaway [AwgQuickBackend] (the only backend that can), then removes the knob so it never runs
 * again. This bypasses `TunnelManager.setTunnelState` on purpose: TunnelManager only drives
 * GoBackend, and these tunnels are not running there. Engine and root-shell calls run on
 * Dispatchers.IO. Logs only counts and exception class names, never tunnel names or configs.
 */
object KernelTunnelShutdown {
    private const val TAG = "AmneziaWG/KernelTunnelShutdown"
    private val ENABLE_KERNEL_MODULE = booleanPreferencesKey("enable_kernel_module")

    /** Runs the one-time shutdown if the kernel-module knob is still set. Never throws (except cancellation). */
    suspend fun run(context: Context) {
        try {
            val preferences = Application.getPreferencesDataStore()
            if (preferences.data.first()[ENABLE_KERNEL_MODULE] != true) return
            withContext(Dispatchers.IO) { bringDown(context) }
            // One attempt only: after the cleanup the configs awg-quick needs are gone anyway.
            preferences.edit { it.remove(ENABLE_KERNEL_MODULE) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Kernel tunnel shutdown failed: ${e.javaClass.simpleName}")
        }
    }

    private fun bringDown(context: Context) {
        if (!AwgQuickBackend.hasKernelSupport()) return // No kernel module, so no kernel tunnel.
        val rootShell = RootShell(context)
        try {
            rootShell.start()
            val backend = AwgQuickBackend(context, rootShell, ToolsInstaller(context, rootShell))
            val configStore = FileConfigStore(context)
            val running = backend.runningTunnelNames.filter { it.isNotBlank() }
            var stopped = 0
            var failed = 0
            for (name in running) {
                try {
                    // awg-quick down needs the tunnel's config; one without a config is not ours.
                    backend.setState(KernelTunnel(name), Tunnel.State.DOWN, configStore.load(name))
                    stopped++
                } catch (e: Exception) {
                    failed++
                    Log.w(TAG, "Could not bring a kernel tunnel down: ${e.javaClass.simpleName}")
                }
            }
            Log.i(TAG, "Brought $stopped kernel tunnel(s) down" + if (failed > 0) ", $failed failed" else "")
        } catch (e: Exception) {
            Log.w(TAG, "No root shell for the kernel tunnels: ${e.javaClass.simpleName}")
        } finally {
            rootShell.stop()
        }
    }

    private class KernelTunnel(private val name: String) : Tunnel {
        override fun getName(): String = name
        override fun onStateChange(newState: Tunnel.State) = Unit
    }
}
