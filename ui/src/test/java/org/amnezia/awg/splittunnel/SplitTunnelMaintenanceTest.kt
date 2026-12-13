/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Removed apps and the start-up cleanup, with the real store, source and applier. */
class SplitTunnelMaintenanceTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun stop() = scope.cancel()

    private val own = "io.routedns.awg"

    /** Installed apps; [kept] are uninstalled (or archived) but their data was kept (not "removed"). */
    private class FakeApps(val installed: MutableSet<String>, val kept: Set<String> = emptySet()) : InstalledApps {
        val lookups = mutableListOf<String>()

        override fun isInstalled(packageName: String): Boolean {
            synchronized(lookups) { lookups += packageName }
            return packageName in installed
        }

        override fun isRemoved(packageName: String) = packageName !in installed && packageName !in kept
    }

    /**
     * The saved RouteVPN tunnel, as `RouteTunnel` handles it: [saved] is what its config lists.
     * Dropping missing apps never touches the engine; an apply reconnects only if it is [up] and
     * the apps differ.
     */
    private class FakeTunnel(var saved: TunnelApps, var up: Boolean = true) {
        val applied = mutableListOf<TunnelApps>()
        val events = mutableListOf<String>()

        val savedApps = SavedTunnelApps { isInstalled ->
            val filtered = when (val apps = saved) {
                TunnelApps.All -> apps
                is TunnelApps.Excluded -> apps.packages.filter(isInstalled).let { if (it.isEmpty()) TunnelApps.All else TunnelApps.Excluded(it) }
                is TunnelApps.Included -> apps.packages.filter(isInstalled).let { if (it.isEmpty()) TunnelApps.All else TunnelApps.Included(it) }
            }
            synchronized(events) { events += "drop" }
            (filtered != saved).also { saved = filtered }
        }

        val target = SplitTunnelTarget { apps ->
            synchronized(events) { events += "apply" }
            synchronized(applied) { applied += apps }
            when {
                apps == saved -> TunnelAppsUpdate.UNCHANGED
                up -> TunnelAppsUpdate.RECONNECTED.also { saved = apps }
                else -> TunnelAppsUpdate.SAVED.also { saved = apps }
            }
        }
    }

    private val store = SplitTunnelStore(PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("settings.preferences_pb") })

    private fun applier(apps: FakeApps, tunnel: FakeTunnel): SplitTunnelApplier {
        val source = StoreSplitTunnelSource(store, apps, own, Dispatchers.Unconfined)
        return SplitTunnelApplier(scope = scope, store = store, source = source, target = tunnel.target)
    }

    private fun maintenance(
        apps: FakeApps,
        tunnel: FakeTunnel,
        applier: SplitTunnelApplier = applier(apps, tunnel),
    ): SplitTunnelMaintenance = SplitTunnelMaintenance(store, apps, tunnel.savedApps, applier, Dispatchers.Unconfined)

    @Test
    fun aFullyRemovedAppLeavesBothListsAndTheSavedConfigWithoutAReconnect() = runBlocking {
        val apps = FakeApps(mutableSetOf("com.example.bank"))
        store.update {
            SplitTunnelSetting(true, SplitTunnelMode.EXCLUDE, setOf("com.example.bank", "com.example.gone"), setOf("com.example.gone"))
        }
        val tunnel = FakeTunnel(TunnelApps.Excluded(listOf("com.example.bank", "com.example.gone")), up = true)
        assertTrue(maintenance(apps, tunnel).onPackageRemoved("com.example.gone"))
        assertEquals(setOf("com.example.bank"), store.get().excluded)
        assertTrue(store.get().included.isEmpty())
        assertEquals(TunnelApps.Excluded(listOf("com.example.bank")), tunnel.saved)
        // Saved without an engine call: no apply, so no reconnect that could fail unseen.
        assertTrue(tunnel.applied.isEmpty())
    }

    @Test
    fun anArchivedAppLeavesOnlyTheSavedConfig() = runBlocking {
        // Archived, or uninstalled with its data kept: the choice stays for when it is back.
        val apps = FakeApps(mutableSetOf("com.example.bank"), kept = setOf("com.example.kept"))
        store.update { SplitTunnelSetting(true, SplitTunnelMode.INCLUDE, included = setOf("com.example.kept")) }
        val tunnel = FakeTunnel(TunnelApps.Included(listOf("com.example.kept")), up = true)
        assertTrue(maintenance(apps, tunnel).onPackageUnavailable())
        assertEquals(setOf("com.example.kept"), store.get().included)
        // The only included app is gone: every app uses the VPN, as for an empty choice.
        assertEquals(TunnelApps.All, tunnel.saved)
        assertTrue(tunnel.applied.isEmpty())
    }

    @Test
    fun aChosenAppThatComesBackIsPutBackIntoTheSavedConfig() = runBlocking {
        // Include mode: archived (or uninstalled with its data kept) while the VPN runs, then back.
        val apps = FakeApps(mutableSetOf("com.example.browser"), kept = setOf("com.example.bank"))
        store.update {
            SplitTunnelSetting(true, SplitTunnelMode.INCLUDE, included = setOf("com.example.bank", "com.example.browser"))
        }
        val tunnel = FakeTunnel(TunnelApps.Included(listOf("com.example.bank", "com.example.browser")), up = true)
        val applier = applier(apps, tunnel)
        val maintenance = maintenance(apps, tunnel, applier)
        assertTrue(maintenance.onPackageUnavailable())
        assertEquals(TunnelApps.Included(listOf("com.example.browser")), tunnel.saved)

        apps.installed += "com.example.bank"
        assertTrue(maintenance.onPackagesAvailable(listOf("com.example.bank")))
        // Scheduled after the applier's delay; the flush runs it now.
        assertEquals(SplitTunnelApplyOutcome.Reconnected, applier.flush()?.await())
        assertEquals(TunnelApps.Included(listOf("com.example.bank", "com.example.browser")), tunnel.saved)
    }

    @Test
    fun anAppThatTheSettingDoesNotUseChangesNothingWhenItIsBack() = runBlocking {
        val apps = FakeApps(mutableSetOf("com.example.bank", "com.example.game", "com.example.other"))
        // The other mode's list and a switched-off setting do not reach the config.
        store.update {
            SplitTunnelSetting(true, SplitTunnelMode.EXCLUDE, excluded = setOf("com.example.bank"), included = setOf("com.example.game"))
        }
        val tunnel = FakeTunnel(TunnelApps.Excluded(listOf("com.example.bank")))
        val applier = applier(apps, tunnel)
        val maintenance = maintenance(apps, tunnel, applier)
        assertFalse(maintenance.onPackagesAvailable(listOf("com.example.game", "com.example.other")))
        store.setEnabled(false)
        assertFalse(maintenance.onPackagesAvailable(listOf("com.example.bank")))
        assertEquals(null, applier.flush())
        assertTrue(tunnel.applied.isEmpty())
    }

    @Test
    fun anUpdatedAppThatTheConfigStillNamesReconnectsNothing() = runBlocking {
        val apps = FakeApps(mutableSetOf("com.example.bank"))
        store.update { SplitTunnelSetting(true, SplitTunnelMode.EXCLUDE, excluded = setOf("com.example.bank")) }
        val tunnel = FakeTunnel(TunnelApps.Excluded(listOf("com.example.bank")), up = true)
        val applier = applier(apps, tunnel)
        assertTrue(maintenance(apps, tunnel, applier).onPackagesAvailable(listOf("com.example.bank")))
        assertEquals(SplitTunnelApplyOutcome.Unchanged, applier.flush()?.await())
    }

    @Test
    fun anUnrelatedRemovalChangesNothing() = runBlocking {
        val apps = FakeApps(mutableSetOf("com.example.bank"))
        val tunnel = FakeTunnel(TunnelApps.Excluded(listOf("com.example.bank")))
        assertFalse(maintenance(apps, tunnel).onPackageUnavailable())
        assertEquals(TunnelApps.Excluded(listOf("com.example.bank")), tunnel.saved)
        assertTrue(tunnel.applied.isEmpty())
    }

    @Test
    fun theSourceLeavesOutUninstalledAppsAndRouteVpn() = runBlocking {
        val apps = FakeApps(mutableSetOf("com.example.bank", own))
        val source = StoreSplitTunnelSource(store, apps, own, Dispatchers.Unconfined)
        assertEquals(TunnelApps.All, source.tunnelApps())
        // Off: PackageManager is not even asked.
        store.setPackages(SplitTunnelMode.EXCLUDE, setOf("com.example.bank"))
        assertEquals(TunnelApps.All, source.tunnelApps())
        assertTrue(apps.lookups.isEmpty())

        store.setEnabled(true)
        store.setPackages(SplitTunnelMode.EXCLUDE, setOf("com.example.bank", "com.example.gone", own))
        assertEquals(TunnelApps.Excluded(listOf("com.example.bank")), source.tunnelApps())
        store.setMode(SplitTunnelMode.INCLUDE)
        assertEquals(TunnelApps.All, source.tunnelApps())
    }

    @Test
    fun theStartUpCleanupPrunesOnlyAppsThatAreGoneForGood() = runBlocking {
        val apps = FakeApps(mutableSetOf("com.example.bank"), kept = setOf("com.example.kept"))
        store.update {
            SplitTunnelSetting(
                enabled = true,
                mode = SplitTunnelMode.EXCLUDE,
                excluded = setOf("com.example.bank", "com.example.gone", "com.example.kept"),
                included = setOf("com.example.gone2"),
            )
        }
        val tunnel = FakeTunnel(TunnelApps.Excluded(listOf("com.example.bank", "com.example.gone", "com.example.kept")), up = true)
        val outcome = maintenance(apps, tunnel).cleanUp()
        // An app uninstalled with its data kept stays chosen (it comes back if reinstalled) but is
        // left out of the tunnel until then.
        assertEquals(setOf("com.example.bank", "com.example.kept"), store.get().excluded)
        assertTrue(store.get().included.isEmpty())
        assertEquals(TunnelApps.Excluded(listOf("com.example.bank")), tunnel.saved)
        // The removed apps leave the saved config first (no engine call), so the apply that
        // follows finds nothing to change: a removal never reconnects the tunnel.
        assertEquals(listOf("drop", "apply"), tunnel.events)
        assertEquals(SplitTunnelApplyOutcome.Unchanged, outcome)
    }

    @Test
    fun theStartUpCleanupAppliesAChangeThatNeverReachedTheTunnel() = runBlocking {
        // E.g. the last apply failed: the setting says "bypass bank", the saved config lists nothing.
        val apps = FakeApps(mutableSetOf("com.example.bank"))
        store.update { SplitTunnelSetting(true, SplitTunnelMode.EXCLUDE, setOf("com.example.bank")) }
        val tunnel = FakeTunnel(TunnelApps.All, up = false)
        assertEquals(SplitTunnelApplyOutcome.Saved(TunnelAppsUpdate.SAVED), maintenance(apps, tunnel).cleanUp())
        assertEquals(TunnelApps.Excluded(listOf("com.example.bank")), tunnel.saved)
    }

    @Test
    fun theStartUpCleanupAlwaysChecksTheTunnel() = runBlocking {
        // Nothing stored: still one apply, which fixes a config left behind by an interrupted apply.
        val tunnel = FakeTunnel(TunnelApps.All)
        maintenance(FakeApps(mutableSetOf()), tunnel).cleanUp()
        assertEquals(listOf<TunnelApps>(TunnelApps.All), tunnel.applied)
    }
}
