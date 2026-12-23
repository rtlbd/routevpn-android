/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.KeyPair
import org.amnezia.awg.splittunnel.TunnelAppsUpdate
import org.amnezia.awg.vpn.RouteConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** [DnsApplier] and [DnsStore] together, on a real DataStore file and a fake tunnel. */
class DnsApplierTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val dataStore: DataStore<Preferences> by lazy {
        PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("settings.preferences_pb") }
    }
    private val store by lazy { DnsStore(dataStore) }
    private val logs = mutableListOf<String>()

    private var saved: Config? = config("192.0.2.53")
    private var up = true
    private var failure: Exception? = null
    private var rewrites = 0

    /** Like `RouteTunnel.setDns`. */
    private val applier by lazy {
        DnsApplier(
            scope,
            store,
            DnsTarget { transform ->
                val current = saved ?: return@DnsTarget TunnelAppsUpdate.NO_TUNNEL
                val updated = transform(current)
                if (updated === current) return@DnsTarget TunnelAppsUpdate.UNCHANGED
                failure?.let { throw it }
                rewrites++
                saved = updated
                if (up) TunnelAppsUpdate.RECONNECTED else TunnelAppsUpdate.SAVED
            },
            debounceMillis = 50,
            log = { message, _ -> synchronized(logs) { logs += message } },
        )
    }

    @After
    fun stop() = scope.cancel()

    private fun config(dns: String): Config = RouteConfig.build(
        "[Interface]\nAddress = 10.8.0.5/32\nDNS = $dns\n[Peer]\nPublicKey = vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg=\n" +
            "Endpoint = 192.0.2.1:51820\nAllowedIPs = 0.0.0.0/0",
        KeyPair().privateKey,
    )

    private fun change(setting: DnsSetting): DnsOutcome = runBlocking {
        applier.change(setting)
        withTimeout(5_000) { applier.outcome.filterNotNull().first() }.also(applier::shown)
    }

    private val savedDns get() = DnsRules.of(saved!!)

    @Test
    fun aRunningTunnelReconnectsAndDefaultPutsTheServersOwnDnsBack() {
        val before = saved!!.toAwgQuickString()
        assertEquals(DnsOutcome.Reconnected, change(DnsSetting(DnsMode.BLOCK_ADS)))
        assertEquals(DnsMode.BLOCK_ADS.servers, savedDns)
        assertEquals(DnsOutcome.Reconnected, change(DnsSetting(DnsMode.CUSTOM, listOf("9.9.9.9"))))
        assertEquals(listOf("9.9.9.9"), savedDns)
        assertEquals(DnsOutcome.Reconnected, change(DnsSetting(DnsMode.DEFAULT, listOf("9.9.9.9"))))
        assertEquals(before, saved!!.toAwgQuickString())
        assertTrue(logs.none { it.contains("9.9.9.9") })
    }

    @Test
    fun aTunnelThatIsDownOrMissingOnlySaves() {
        up = false
        assertEquals(DnsOutcome.Saved, change(DnsSetting(DnsMode.FAMILY)))
        assertEquals(DnsMode.FAMILY.servers, savedDns)
        saved = null
        assertEquals(DnsOutcome.Saved, change(DnsSetting(DnsMode.BLOCK_ADS)))
    }

    @Test
    fun quickChangesReconnectOnceWithTheLastOne() = runBlocking {
        applier.change(DnsSetting(DnsMode.BLOCK_ADS))
        applier.change(DnsSetting(DnsMode.FAMILY))
        assertEquals(DnsOutcome.Reconnected, change(DnsSetting(DnsMode.CUSTOM, listOf("9.9.9.9"))))
        assertEquals(1, rewrites)
        assertEquals(listOf("9.9.9.9"), savedDns)
        assertEquals(DnsMode.CUSTOM, store.get().mode)
    }

    @Test
    fun aFailedReconnectKeepsTheChoiceAndRetryApplies() = runBlocking {
        failure = IOException("engine")
        assertTrue(change(DnsSetting(DnsMode.FAMILY)) is DnsOutcome.Failed)
        assertEquals(listOf("192.0.2.53"), savedDns)
        assertEquals(DnsMode.FAMILY, store.get().mode)
        failure = null
        applier.retry()
        assertEquals(DnsOutcome.Reconnected, withTimeout(5_000) { applier.outcome.filterNotNull().first() })
        assertEquals(DnsMode.FAMILY.servers, savedDns)
    }

    @Test
    fun aConnectCarriesTheChoiceAndRemembersTheServersDns() = runBlocking {
        val sent = config("192.0.2.99")
        assertEquals(sent, applier.apply(sent))
        store.set(DnsSetting(DnsMode.FAMILY))
        assertEquals(DnsMode.FAMILY.servers, DnsRules.of(applier.apply(sent)))
        assertEquals(listOf("192.0.2.99"), store.serverDns())
    }

    @Test
    fun theStoreStartsAtDefaultAndDropsDamagedAddresses() = runBlocking {
        assertEquals(DnsSetting(), store.get())
        assertNull(store.serverDns())
        store.set(DnsSetting(DnsMode.CUSTOM, listOf("9.9.9.9", "149.112.112.112")))
        assertEquals(DnsSetting(DnsMode.CUSTOM, listOf("9.9.9.9", "149.112.112.112")), store.get())
        dataStore.edit { it[stringPreferencesKey("routevpn_dns_custom")] = "9.9.9,\nPostUp = x" }
        assertEquals(DnsSetting(), store.get())
        assertFalse(store.get().servers != null)
    }
}
