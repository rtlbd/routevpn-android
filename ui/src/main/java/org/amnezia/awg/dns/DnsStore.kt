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
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.amnezia.awg.dns.proxy.DnsProtocol
import org.amnezia.awg.dns.proxy.EncryptedDns
import java.io.IOException

/**
 * The DNS choice ([DnsSetting]) in the app's `settings` DataStore, under `routevpn_dns_*` keys. Like
 * split tunnelling it is the phone's setting, not account data: sign-out keeps it.
 *
 * Also remembers what the saved tunnel needs but does not say: the `DNS` line RouteVPN itself sent
 * last ([serverDns]), so "Default" can put it back without a call to the Core, and the encrypted
 * server its queries go to ([active]), so they are answered after a restart and also while a newer
 * choice could not be applied.
 *
 * Unusable stored servers are dropped on read, and a read error reads as the default.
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
            if (setting.selected == null) prefs.remove(SELECTED) else prefs[SELECTED] = setting.selected
            prefs[ENCRYPTION] = setting.encryption.name
            if (setting.custom.isEmpty()) prefs.remove(CUSTOM) else prefs[CUSTOM] = Json.encodeToString(CUSTOM_LIST, setting.custom)
        }
    }

    /** What RouteVPN sent last; null if that was never recorded. */
    suspend fun serverDns(): List<String>? = data.first()[SERVER]?.split(',')?.filter { it.isNotEmpty() }

    suspend fun setServerDns(entries: List<String>) {
        if (serverDns() == entries) return
        dataStore.edit { it[SERVER] = entries.joinToString(",") }
    }

    /** The encrypted server the saved tunnel's queries go to; null if it does not use one. */
    suspend fun active(): EncryptedDns? = data.first()[ACTIVE]?.let { decode(EncryptedDns.serializer(), it) }

    suspend fun setActive(server: EncryptedDns?) {
        if (active() == server) return
        dataStore.edit { if (server == null) it.remove(ACTIVE) else it[ACTIVE] = Json.encodeToString(EncryptedDns.serializer(), server) }
    }

    private fun read(prefs: Preferences): DnsSetting {
        val custom = prefs[CUSTOM]?.let { decode(CUSTOM_LIST, it) }.orEmpty().filter { it.upstream != null }
        val encryption = DnsProtocol.entries.firstOrNull { it.name == prefs[ENCRYPTION] } ?: DnsProtocol.DOH
        val setting = DnsSetting(prefs[SELECTED], encryption, custom)
        return if (setting.preset == null && setting.selectedCustom == null) setting.copy(selected = null) else setting
    }

    private fun <T> decode(serializer: KSerializer<T>, text: String): T? = try {
        Json.decodeFromString(serializer, text)
    } catch (e: IllegalArgumentException) { // also SerializationException
        null
    }

    private companion object {
        val CUSTOM_LIST = ListSerializer(CustomDns.serializer())
        val SELECTED = stringPreferencesKey("routevpn_dns_selected")
        val ENCRYPTION = stringPreferencesKey("routevpn_dns_encryption")
        val CUSTOM = stringPreferencesKey("routevpn_dns_custom")
        val SERVER = stringPreferencesKey("routevpn_dns_server")
        val ACTIVE = stringPreferencesKey("routevpn_dns_active")
    }
}
