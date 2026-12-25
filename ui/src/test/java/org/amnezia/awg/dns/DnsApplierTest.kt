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
import org.amnezia.awg.dns.proxy.DnsProtocol
import org.amnezia.awg.dns.proxy.DnsProxy
import org.amnezia.awg.dns.proxy.EncryptedDns
import org.amnezia.awg.splittunnel.TunnelAppsUpdate
import org.amnezia.awg.vpn.RouteConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
    private val asked = mutableListOf<EncryptedDns>()

    private val quad9 = CustomDns("q", "Quad9", DnsProtocol.PLAIN, listOf("9.9.9.9", "149.112.112.112"))
    private val doh = CustomDns("h", "Mine", DnsProtocol.DOH, listOf("https://dns.example.net/ab12"))
    private val dot = CustomDns("t", "Other", DnsProtocol.DOT, listOf("dot.example.net"))
    private val plainAds = DnsSetting(DnsPreset.BLOCK_ADS.name, DnsProtocol.PLAIN)
    private val plainFamily = DnsSetting(DnsPreset.FAMILY.name, DnsProtocol.PLAIN)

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
            proxy = { synchronized(asked) { asked += it } },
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

    private fun assertNoOutcome() {
        Thread.sleep(200)
        assertNull(applier.outcome.value)
    }

    @Test
    fun aRunningTunnelReconnectsAndDefaultPutsTheServersOwnDnsBack() {
        val before = saved!!.toAwgQuickString()
        assertEquals(DnsOutcome.Reconnected, change(plainAds))
        assertEquals(DnsPreset.BLOCK_ADS.servers, savedDns)
        assertEquals(DnsOutcome.Reconnected, change(DnsSetting("q", custom = listOf(quad9))))
        assertEquals(quad9.addresses, savedDns)
        assertEquals(DnsOutcome.Reconnected, change(DnsSetting(custom = listOf(quad9))))
        assertEquals(before, saved!!.toAwgQuickString())
        assertTrue(asked.isEmpty())
        assertTrue(logs.none { it.contains("9.9.9.9") })
    }

    @Test
    fun encryptedServersAnswerAtTheTunnelsOwnAddress() = runBlocking {
        assertEquals(DnsOutcome.Reconnected, change(DnsSetting(DnsPreset.BLOCK_ADS.name)))
        assertEquals(listOf(DnsProxy.ADDRESS), savedDns)
        val ads = EncryptedDns(DnsProtocol.DOH, "dns.adguard-dns.com", 443, "/dns-query", DnsPreset.BLOCK_ADS.servers)
        assertEquals(listOf(ads), asked)
        assertEquals(ads, store.active())

        // From one encrypted server to another the tunnel stays as it is.
        assertEquals(DnsOutcome.Changed, change(DnsSetting("h", custom = listOf(doh))))
        assertEquals(1, rewrites)
        assertEquals("dns.example.net", asked.last().host)

        // Back to RouteVPN's own; nothing is left for the next start.
        assertEquals(DnsOutcome.Reconnected, change(DnsSetting(custom = listOf(doh))))
        assertEquals(listOf("192.0.2.53"), savedDns)
        assertNull(store.active())
        assertTrue(logs.none { it.contains("example") })
    }

    @Test
    fun aRestartedAppGoesOnAnsweringTheSavedTunnel() = runBlocking {
        change(DnsSetting("t", custom = listOf(dot)))
        asked.clear()
        // The newer choice could not be applied: the tunnel still needs the old server.
        failure = IOException("engine")
        assertTrue(change(plainFamily) is DnsOutcome.Failed)
        applier.start()
        assertEquals(listOf(EncryptedDns(DnsProtocol.DOT, "dot.example.net", 853)), asked)
    }

    @Test
    fun editingTheListChangesTheTunnelOnlyForTheServerInUse() = runBlocking {
        change(DnsSetting("q", custom = listOf(quad9)))
        val setting = store.get()
        applier.change(setting.with(doh))
        assertNoOutcome()
        applier.change(store.get().with(quad9.copy(name = "New name")))
        assertNoOutcome()
        assertEquals(listOf("New name", "Mine"), store.get().custom.map { it.name })
        assertEquals(DnsOutcome.Reconnected, change(store.get().with(quad9.copy(addresses = listOf("9.9.9.10")))))
        assertEquals(DnsOutcome.Reconnected, change(store.get().without("q")))
        assertEquals(DnsSetting(custom = listOf(doh)), store.get())
        assertEquals(listOf("192.0.2.53"), savedDns)
    }

    @Test
    fun aListChangeRightAfterAChoiceDoesNotLoseTheChoice() {
        applier.change(plainFamily)
        assertEquals(DnsOutcome.Reconnected, change(plainFamily.with(doh)))
        assertEquals(DnsPreset.FAMILY.servers, savedDns)
    }

    @Test
    fun aTunnelThatIsDownOrMissingOnlySaves() {
        up = false
        assertEquals(DnsOutcome.Saved, change(plainFamily))
        assertEquals(DnsPreset.FAMILY.servers, savedDns)
        saved = null
        assertEquals(DnsOutcome.Saved, change(plainAds))
    }

    @Test
    fun quickChangesReconnectOnceWithTheLastOne() = runBlocking {
        applier.change(plainAds)
        applier.change(DnsSetting(DnsPreset.FAMILY.name))
        assertEquals(DnsOutcome.Reconnected, change(DnsSetting("q", custom = listOf(quad9))))
        assertEquals(1, rewrites)
        assertEquals(quad9.addresses, savedDns)
        assertEquals("q", store.get().selected)
    }

    @Test
    fun aFailedReconnectKeepsTheChoiceAndRetryApplies() = runBlocking {
        failure = IOException("engine")
        assertTrue(change(plainFamily) is DnsOutcome.Failed)
        assertEquals(listOf("192.0.2.53"), savedDns)
        assertEquals(plainFamily, store.get())
        failure = null
        applier.retry()
        assertEquals(DnsOutcome.Reconnected, withTimeout(5_000) { applier.outcome.filterNotNull().first() })
        assertEquals(DnsPreset.FAMILY.servers, savedDns)
    }

    @Test
    fun aConnectCarriesTheChoiceAndRemembersTheServersDns() = runBlocking {
        val sent = config("192.0.2.99")
        assertEquals(sent, applier.apply(sent))
        store.set(plainFamily)
        assertEquals(DnsPreset.FAMILY.servers, DnsRules.of(applier.apply(sent)))
        store.set(DnsSetting(DnsPreset.FAMILY.name, DnsProtocol.DOT))
        val encrypted = applier.apply(sent)
        assertEquals(listOf(DnsProxy.ADDRESS), DnsRules.of(encrypted))
        assertEquals("family.cloudflare-dns.com", asked.single().host)
        // Applying it again does not take our own address for the server's.
        assertEquals(encrypted, applier.apply(encrypted))
        assertEquals(listOf("192.0.2.99"), store.serverDns())
    }

    @Test
    fun aChangeThatNeverReachedTheTunnelIsAppliedAtTheNextStart() = runBlocking {
        store.set(DnsSetting(DnsPreset.FAMILY.name))
        applier.reconcile()
        assertEquals(listOf(DnsProxy.ADDRESS), savedDns)
        assertEquals("family.cloudflare-dns.com", store.active()!!.host)
        store.set(DnsSetting())
        applier.reconcile()
        assertEquals(listOf("192.0.2.53"), savedDns)
        applier.reconcile()
        assertEquals("nothing to do, no reconnect", 2, rewrites)
        assertNull("nobody asked for a message", applier.outcome.value)
    }

    @Test
    fun aConfigThatIsPutBackGetsTheChoiceOfNow() = runBlocking {
        val before = config("192.0.2.53")
        applier.apply(before)
        val sent = applier.sent()
        applier.apply(config("192.0.2.99")) // The server that was tried in between.
        assertSame(before, applier.restore(before, sent))
        assertEquals(listOf("192.0.2.53"), store.serverDns())

        store.set(DnsSetting("h", custom = listOf(doh)))
        val encrypted = applier.restore(before, sent)
        assertEquals(listOf(DnsProxy.ADDRESS), DnsRules.of(encrypted))
        assertEquals("dns.example.net", asked.single().host)
        store.set(DnsSetting())
        assertEquals(listOf("192.0.2.53"), DnsRules.of(applier.restore(encrypted, sent)))
    }

    @Test
    fun fullStorageDoesNotLoseTheChoiceOnConnect() = runBlocking {
        store.set(DnsSetting("h", custom = listOf(doh)))
        val full = object : DataStore<Preferences> {
            override val data = dataStore.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                throw IOException("no space")
        }
        val applier = DnsApplier(scope, DnsStore(full), DnsTarget { TunnelAppsUpdate.NO_TUNNEL }, asked::add)
        assertEquals(listOf(DnsProxy.ADDRESS), DnsRules.of(applier.apply(config("192.0.2.53"))))
        assertEquals("dns.example.net", asked.single().host)
    }

    @Test
    fun theStoreStartsAtDefaultAndDropsDamagedServers() = runBlocking {
        assertEquals(DnsSetting(), store.get())
        assertNull(store.serverDns())
        val setting = DnsSetting("h", DnsProtocol.DOT, listOf(quad9, doh, dot))
        store.set(setting)
        assertEquals(setting, store.get())
        val list = stringPreferencesKey("routevpn_dns_custom")
        dataStore.edit { it[list] = it[list]!!.replace("https://dns.example.net", "http://dns.example.net") }
        assertEquals(DnsSetting(null, DnsProtocol.DOT, listOf(quad9, dot)), store.get())
        dataStore.edit { it[list] = "not json" }
        assertEquals(DnsSetting(encryption = DnsProtocol.DOT), store.get())
        dataStore.edit { it[stringPreferencesKey("routevpn_dns_active")] = "{}" }
        assertNull(store.active())
    }
}
