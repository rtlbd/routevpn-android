/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException

/** The stored setting as the split-tunnelling screen reads and changes it (a port for its tests). */
interface SplitTunnelSettingStore {
    /** The stored setting; emits on every change of it. */
    val setting: Flow<SplitTunnelSetting>

    /** Atomically replaces the setting with [transform] of the stored one; returns what was stored. */
    suspend fun update(transform: (SplitTunnelSetting) -> SplitTunnelSetting): SplitTunnelSetting
}

/**
 * The split-tunnelling setting ([SplitTunnelSetting]): on/off, mode, and one app list per mode.
 *
 * Kept in the app's `settings` DataStore (`Application.getPreferencesDataStore()`, the file
 * `UserKnobs` and `QuickTileState` use), under its own `routevpn_split_tunnel_*` keys: it is an app
 * setting, not account data, so sign-out (which clears the `account` DataStore's values and only
 * the running-set/last-used keys here) keeps it. Package names only, no secrets; never logged.
 *
 * Every read drops malformed package names, so a damaged value can never break a config line. A
 * read error reads as [SplitTunnelSetting.DEFAULT] (split tunnelling off: every app uses the VPN).
 *
 * Writing here does not touch the tunnel: call `SplitTunnelApplier.schedule()` afterwards.
 */
class SplitTunnelStore(
    private val dataStore: DataStore<Preferences>,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : SplitTunnelSettingStore {
    /** The stored setting; emits on every change of it (not of other settings). */
    override val setting: Flow<SplitTunnelSetting> = dataStore.data
        .catch { e ->
            if (e !is IOException) throw e
            log("Could not read the split tunnelling setting", e)
            emit(emptyPreferences())
        }
        .map(::read)
        .distinctUntilChanged()

    suspend fun get(): SplitTunnelSetting = setting.first()

    suspend fun setEnabled(enabled: Boolean) {
        update { it.copy(enabled = enabled) }
    }

    suspend fun setMode(mode: SplitTunnelMode) {
        update { it.copy(mode = mode) }
    }

    /** Replaces the app list of [mode] (malformed names are dropped). */
    suspend fun setPackages(mode: SplitTunnelMode, packages: Set<String>) {
        update { it.withPackages(mode, packages) }
    }

    /** Adds [packageName] to, or removes it from, the list of [mode]. */
    suspend fun setSelected(mode: SplitTunnelMode, packageName: String, selected: Boolean) {
        update { current ->
            val list = current.packagesFor(mode)
            current.withPackages(mode, if (selected) list + packageName else list - packageName)
        }
    }

    /**
     * Atomically replaces the setting with [transform] of the stored one and returns what was
     * stored. Throws if the DataStore cannot be written.
     */
    override suspend fun update(transform: (SplitTunnelSetting) -> SplitTunnelSetting): SplitTunnelSetting {
        var result = SplitTunnelSetting.DEFAULT
        dataStore.edit { prefs ->
            result = clean(transform(read(prefs)))
            write(prefs, result)
        }
        return result
    }

    /**
     * Removes [packages] from both lists (an app was uninstalled). Returns true if a list changed.
     * Throws if the DataStore cannot be written.
     */
    suspend fun removePackages(packages: Collection<String>): Boolean {
        if (packages.isEmpty()) return false
        var changed = false
        dataStore.edit { prefs ->
            val current = read(prefs)
            val updated = current.without(packages)
            changed = updated != current
            if (changed) write(prefs, updated)
        }
        return changed
    }

    private fun read(prefs: Preferences) = SplitTunnelSetting(
        enabled = prefs[ENABLED] ?: false,
        mode = if (prefs[MODE] == MODE_INCLUDE) SplitTunnelMode.INCLUDE else SplitTunnelMode.EXCLUDE,
        excluded = validNames(prefs[EXCLUDED]),
        included = validNames(prefs[INCLUDED]),
    )

    private fun write(prefs: MutablePreferences, setting: SplitTunnelSetting) {
        if (setting.enabled) prefs[ENABLED] = true else prefs.remove(ENABLED)
        if (setting.mode == SplitTunnelMode.INCLUDE) prefs[MODE] = MODE_INCLUDE else prefs.remove(MODE)
        if (setting.excluded.isEmpty()) prefs.remove(EXCLUDED) else prefs[EXCLUDED] = setting.excluded
        if (setting.included.isEmpty()) prefs.remove(INCLUDED) else prefs[INCLUDED] = setting.included
    }

    private fun clean(setting: SplitTunnelSetting) = setting.copy(
        excluded = validNames(setting.excluded),
        included = validNames(setting.included),
    )

    private fun validNames(names: Set<String>?): Set<String> =
        names.orEmpty().filterTo(LinkedHashSet()) { SplitTunnelRules.isValidPackageName(it) }

    private companion object {
        val ENABLED = booleanPreferencesKey("routevpn_split_tunnel_enabled")
        val MODE = stringPreferencesKey("routevpn_split_tunnel_mode")
        val EXCLUDED = stringSetPreferencesKey("routevpn_split_tunnel_excluded")
        val INCLUDED = stringSetPreferencesKey("routevpn_split_tunnel_included")

        /** EXCLUDE is the default and stored as "no value". */
        const val MODE_INCLUDE = "include"
    }
}
