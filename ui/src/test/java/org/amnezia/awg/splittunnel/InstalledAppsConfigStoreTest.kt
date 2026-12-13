/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import org.amnezia.awg.config.Config
import org.amnezia.awg.configStore.ConfigStore
import org.amnezia.awg.crypto.KeyPair
import org.amnezia.awg.vpn.RouteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** Saved configs never hand an uninstalled app to the engine (boot restore, Always-on). */
class InstalledAppsConfigStoreTest {
    private val serverConfig = """
        [Interface]
        Address = 10.8.0.5/32
        DNS = 192.0.2.53

        [Peer]
        PublicKey = vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg=
        Endpoint = 192.0.2.1:51820
        AllowedIPs = 0.0.0.0/0, ::/0
    """.trimIndent()

    private class MapStore(val configs: MutableMap<String, Config>) : ConfigStore {
        val calls = mutableListOf<String>()
        var saveFailure: IOException? = null

        override fun create(name: String, config: Config): Config {
            calls += "create"
            configs[name] = config
            return config
        }

        override fun delete(name: String) {
            calls += "delete"
            configs.remove(name)
        }

        override fun enumerate(): Set<String> = configs.keys.also { calls += "enumerate" }

        override fun load(name: String): Config = configs[name] ?: throw IOException("missing")

        override fun rename(name: String, replacement: String) {
            calls += "rename"
        }

        override fun save(name: String, config: Config): Config {
            calls += "save"
            saveFailure?.let { throw it }
            configs[name] = config
            return config
        }
    }

    private val keys = KeyPair()

    @Test
    fun uninstalledAppsAreLeftOutWhenAConfigIsLoaded() {
        val saved = RouteConfig.build(serverConfig, keys.privateKey, TunnelApps.Excluded(listOf("com.example.bank", "com.example.gone")))
        val logged = mutableListOf<String>()
        val store = InstalledAppsConfigStore(MapStore(mutableMapOf("RouteVPN" to saved)), { it == "com.example.bank" }) { message, _ ->
            logged += message
        }
        val loaded = store.load("RouteVPN")
        assertEquals(setOf("com.example.bank"), loaded.`interface`.excludedApplications)
        assertEquals(keys.privateKey, loaded.`interface`.keyPair.privateKey)
        assertEquals(1, logged.size)
        assertTrue(logged.none { it.contains("com.example") })
    }

    @Test
    fun theConfigWithoutTheUninstalledAppIsWrittenBack() {
        // Otherwise the file keeps naming the app, and if it is installed again later the next
        // restore (boot, Always-on) would bring the old line back.
        val saved = RouteConfig.build(serverConfig, keys.privateKey, TunnelApps.Included(listOf("com.example.gone")))
        val inner = MapStore(mutableMapOf("RouteVPN" to saved))
        val loaded = InstalledAppsConfigStore(inner, { false }).load("RouteVPN")
        assertEquals(listOf("save"), inner.calls)
        assertSame(loaded, inner.configs["RouteVPN"])
        // The only included app is gone: no per-app line, every app uses the VPN.
        assertTrue(loaded.`interface`.includedApplications.isEmpty())
        assertTrue(loaded.`interface`.excludedApplications.isEmpty())
        assertEquals(keys.privateKey, loaded.`interface`.keyPair.privateKey)
    }

    @Test
    fun aFailedWriteBackStillReturnsTheFilteredConfig() {
        val saved = RouteConfig.build(serverConfig, keys.privateKey, TunnelApps.Excluded(listOf("com.example.bank", "com.example.gone")))
        val inner = MapStore(mutableMapOf("RouteVPN" to saved)).apply { saveFailure = IOException("read-only") }
        val logged = mutableListOf<String>()
        val loaded = InstalledAppsConfigStore(inner, { it == "com.example.bank" }) { message, _ -> logged += message }.load("RouteVPN")
        assertEquals(setOf("com.example.bank"), loaded.`interface`.excludedApplications)
        assertSame(saved, inner.configs["RouteVPN"])
        assertEquals(2, logged.size)
        assertTrue(logged.none { it.contains("com.example") })
    }

    @Test
    fun configsWithoutMissingAppsAreReturnedAsStored() {
        val complete = RouteConfig.build(serverConfig, keys.privateKey, TunnelApps.Included(listOf("com.example.browser")))
        val plain = RouteConfig.build(serverConfig, keys.privateKey)
        val store = InstalledAppsConfigStore(MapStore(mutableMapOf("a" to complete, "b" to plain)), { name ->
            if (name != "com.example.browser") fail("looked up $name")
            true
        })
        assertSame(complete, store.load("a"))
        assertSame(plain, store.load("b"))
    }

    @Test
    fun configsWithoutMissingAppsAreNotWritten() {
        val complete = RouteConfig.build(serverConfig, keys.privateKey, TunnelApps.Excluded(listOf("com.example.bank")))
        val inner = MapStore(mutableMapOf("RouteVPN" to complete))
        InstalledAppsConfigStore(inner, { true }).load("RouteVPN")
        assertTrue(inner.calls.isEmpty())
    }

    @Test
    fun everythingElseGoesToTheRealStore() {
        val inner = MapStore(mutableMapOf())
        val store = InstalledAppsConfigStore(inner, { true })
        val config = RouteConfig.build(serverConfig, keys.privateKey)
        store.create("RouteVPN", config)
        store.save("RouteVPN", config)
        assertEquals(setOf("RouteVPN"), store.enumerate())
        store.rename("RouteVPN", "Other")
        store.delete("RouteVPN")
        assertEquals(listOf("create", "save", "enumerate", "rename", "delete"), inner.calls)
        try {
            store.load("missing")
            fail("loaded a missing config")
        } catch (expected: IOException) {
        }
    }
}
