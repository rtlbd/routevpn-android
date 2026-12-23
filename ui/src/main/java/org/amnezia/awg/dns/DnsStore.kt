/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException

/**
 * The DNS choice ([DnsSetting]) in the app's `settings` DataStore, under `routevpn_dns_*` keys. Like
 * split tunnelling it is the phone's setting, not account data: sign-out keeps it.
 *
 * Also remembers the `DNS` line RouteVPN itself sent last ([serverDns]), because the saved config
 * holds the user's choice instead; "Default" puts it back without a call to the Core.
 *
 * Unusable stored addresses are dropped on read, and a read error reads as the default.
 */
class DnsStore(
    private val dataStore: DataStore<Preferences>,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val data: Flow<Preferences> = dataStore.data.catch { e ->
        if (e !is IOException) throw e
        log("Could not read the DNS setting", e)
        emit(emptyPreferences())
    }

    val setting: Flow<DnsSetting> = data.map(::read).distinctUntilChanged()

    suspend fun get(): DnsSetting = setting.first()

    suspend fun set(setting: DnsSetting) {
        dataStore.edit { prefs ->
            if (setting.mode == DnsMode.DEFAULT) prefs.remove(MODE) else prefs[MODE] = setting.mode.name
            if (setting.custom.isEmpty()) prefs.remove(CUSTOM) else prefs[CUSTOM] = setting.custom.joinToString(",")
        }
    }

    /** What RouteVPN sent last; null if that was never recorded. */
    suspend fun serverDns(): List<String>? = data.first()[SERVER]?.let(::split)

    suspend fun setServerDns(entries: List<String>) {
        if (serverDns() == entries) return
        dataStore.edit { it[SERVER] = entries.joinToString(",") }
    }

    private fun read(prefs: Preferences): DnsSetting {
        val custom = split(prefs[CUSTOM].orEmpty()).filter { DnsRules.check(it) == DnsAddressCheck.OK }
        val mode = DnsMode.entries.firstOrNull { it.name == prefs[MODE] } ?: DnsMode.DEFAULT
        return DnsSetting(if (mode == DnsMode.CUSTOM && custom.isEmpty()) DnsMode.DEFAULT else mode, custom)
    }

    private fun split(value: String): List<String> = value.split(',').filter { it.isNotEmpty() }

    private companion object {
        val MODE = stringPreferencesKey("routevpn_dns_mode")
        val CUSTOM = stringPreferencesKey("routevpn_dns_custom")
        val SERVER = stringPreferencesKey("routevpn_dns_server")
    }
}
