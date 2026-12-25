/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import org.amnezia.awg.config.BadConfigException
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.KeyPair
import org.amnezia.awg.vpn.RouteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SplitTunnelRulesTest {
    // Documentation addresses and throw-away keys only (tunnel-testing rules).
    private val serverConfig = """
        [Interface]
        Address = 10.8.0.5/32, fd00::5/128
        DNS = 192.0.2.53
        MTU = 1280
        Jc = 4
        Jmin = 40
        Jmax = 70
        H1 = 1
        H2 = 2
        H3 = 3
        H4 = 4

        [Peer]
        PublicKey = vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg=
        Endpoint = 192.0.2.1:51820
        AllowedIPs = 0.0.0.0/0, ::/0
        PersistentKeepalive = 25
    """.trimIndent()

    /** The same config with per-app lines the server should never send (any spelling). */
    private val serverConfigWithAppLines = serverConfig.replace(
        "MTU = 1280",
        "MTU = 1280\nExcludedApplications = com.example.server\r\nincludedapplications=com.example.other # note",
    )

    private val own = "io.routedns.awg"
    private val installed = setOf("com.example.bank", "com.example.tv", "com.example.browser", own)
    private val isInstalled: (String) -> Boolean = { it in installed }

    private fun setting(mode: SplitTunnelMode, vararg packages: String, enabled: Boolean = true) =
        SplitTunnelSetting(enabled = enabled, mode = mode).withPackages(mode, packages.toSet())

    private fun appLines(text: String) = text.lines().filter {
        val key = it.substringBefore('=').trim().lowercase()
        key == "excludedapplications" || key == "includedapplications"
    }

    @Test
    fun serverAppLinesAreDroppedWhenSplitTunnellingIsOff() {
        val text = SplitTunnelRules.apply(serverConfigWithAppLines, TunnelApps.All)
        assertTrue(appLines(text).isEmpty())
        assertFalse(text.contains("com.example"))
        assertFalse(text.contains('\r'))
        // Everything else is kept as it was.
        assertTrue(text.contains("Jc = 4"))
        assertTrue(text.contains("AllowedIPs = 0.0.0.0/0, ::/0"))
    }

    @Test
    fun excludeModeAddsOneExcludedApplicationsLine() {
        val apps = SplitTunnelRules.resolve(setting(SplitTunnelMode.EXCLUDE, "com.example.tv", "com.example.bank"), isInstalled, own)
        assertEquals(TunnelApps.Excluded(listOf("com.example.bank", "com.example.tv")), apps)
        val text = SplitTunnelRules.apply(serverConfigWithAppLines, apps)
        assertEquals(listOf("ExcludedApplications = com.example.bank, com.example.tv"), appLines(text))
        assertEquals("[Interface]", text.lines()[0])
        assertEquals("ExcludedApplications = com.example.bank, com.example.tv", text.lines()[1])
    }

    @Test
    fun includeModeAddsOneIncludedApplicationsLine() {
        val apps = SplitTunnelRules.resolve(setting(SplitTunnelMode.INCLUDE, "com.example.browser"), isInstalled, own)
        assertEquals(TunnelApps.Included(listOf("com.example.browser")), apps)
        val text = SplitTunnelRules.apply(serverConfigWithAppLines, apps)
        assertEquals(listOf("IncludedApplications = com.example.browser"), appLines(text))
    }

    @Test
    fun offOrAnEmptyIncludeListMeansEveryAppUsesTheVpn() {
        assertEquals(TunnelApps.All, SplitTunnelRules.resolve(setting(SplitTunnelMode.EXCLUDE, "com.example.bank", enabled = false), isInstalled, own))
        assertEquals(TunnelApps.All, SplitTunnelRules.resolve(setting(SplitTunnelMode.INCLUDE), isInstalled, own))
        assertEquals(TunnelApps.All, SplitTunnelRules.resolve(setting(SplitTunnelMode.EXCLUDE), isInstalled, own))
        assertEquals(TunnelApps.All, SplitTunnelRules.resolve(SplitTunnelSetting.DEFAULT, isInstalled, own))
    }

    @Test
    fun onlyTheCurrentModesListCounts() {
        val both = SplitTunnelSetting(
            enabled = true,
            mode = SplitTunnelMode.INCLUDE,
            excluded = setOf("com.example.bank"),
            included = setOf("com.example.browser"),
        )
        assertEquals(TunnelApps.Included(listOf("com.example.browser")), SplitTunnelRules.resolve(both, isInstalled, own))
        assertEquals(
            TunnelApps.Excluded(listOf("com.example.bank")),
            SplitTunnelRules.resolve(both.copy(mode = SplitTunnelMode.EXCLUDE), isInstalled, own),
        )
    }

    @Test
    fun uninstalledAppsAndRouteVpnItselfAreLeftOut() {
        val apps = SplitTunnelRules.resolve(
            setting(SplitTunnelMode.EXCLUDE, "com.example.bank", "com.example.gone", own),
            isInstalled,
            own,
        )
        assertEquals(TunnelApps.Excluded(listOf("com.example.bank")), apps)
        // Nothing usable left in include mode: every app uses the VPN, never "no app".
        assertEquals(
            TunnelApps.All,
            SplitTunnelRules.resolve(setting(SplitTunnelMode.INCLUDE, "com.example.gone", own), isInstalled, own),
        )
    }

    @Test
    fun malformedNamesAndFailingLookupsAreLeftOut() {
        val lookups = mutableListOf<String>()
        val apps = SplitTunnelRules.resolve(
            setting(SplitTunnelMode.EXCLUDE, "com.example.bank", "bad name", "x,y", "a#b", "com.example.tv"),
            { name ->
                lookups += name
                if (name == "com.example.tv") throw SecurityException("no")
                name in installed
            },
            own,
        )
        assertEquals(TunnelApps.Excluded(listOf("com.example.bank")), apps)
        // Malformed names never reach PackageManager.
        assertEquals(setOf("com.example.bank", "com.example.tv"), lookups.toSet())
        assertFalse(SplitTunnelRules.isValidPackageName(""))
        assertFalse(SplitTunnelRules.isValidPackageName("1abc.def"))
        assertFalse(SplitTunnelRules.isValidPackageName("com..example"))
        assertTrue(SplitTunnelRules.isValidPackageName("android"))
        assertTrue(SplitTunnelRules.isValidPackageName("com.example_app.v2"))
    }

    @Test
    fun routeConfigAddsThePrivateKeyOnceAndTheParserAcceptsTheResult() {
        val keys = KeyPair()
        val apps = TunnelApps.Excluded(listOf("com.example.bank", "com.example.tv"))
        val withKey = RouteConfig.withPrivateKey(serverConfigWithAppLines, keys.privateKey.toBase64())
        val text = SplitTunnelRules.apply(withKey, apps)
        assertEquals(1, text.lines().count { it.trim().startsWith("PrivateKey", ignoreCase = true) })

        val config = RouteConfig.build(serverConfigWithAppLines, keys.privateKey, apps)
        assertEquals(keys.publicKey, config.`interface`.keyPair.publicKey)
        assertEquals(setOf("com.example.bank", "com.example.tv"), config.`interface`.excludedApplications)
        assertTrue(config.`interface`.includedApplications.isEmpty())
        assertEquals(4, config.`interface`.junkPacketCount.get())

        val included = RouteConfig.build(serverConfigWithAppLines, keys.privateKey, TunnelApps.Included(listOf("com.example.browser")))
        assertEquals(setOf("com.example.browser"), included.`interface`.includedApplications)
        assertTrue(included.`interface`.excludedApplications.isEmpty())

        // Without split tunnelling the server's lines are gone too (they would otherwise clash).
        val plain = RouteConfig.build(serverConfigWithAppLines, keys.privateKey)
        assertTrue(plain.`interface`.excludedApplications.isEmpty())
        assertTrue(plain.`interface`.includedApplications.isEmpty())
    }

    @Test
    fun serverLinesInEverySectionOfInterfaceAreDroppedAndOneLineIsAdded() {
        val split = serverConfig.replace("[Peer]", "[Interface]\nIncludedApplications = com.example.server\n\n[Peer]")
        val text = SplitTunnelRules.apply(split, TunnelApps.Excluded(listOf("com.example.bank")))
        assertEquals(listOf("ExcludedApplications = com.example.bank"), appLines(text))
        val config = Config.parse(RouteConfig.withPrivateKey(text, KeyPair().privateKey.toBase64()).byteInputStream())
        assertEquals(setOf("com.example.bank"), config.`interface`.excludedApplications)
    }

    @Test
    fun aSavedConfigIsRebuiltWithNewApps() {
        val keys = KeyPair()
        val saved = RouteConfig.build(serverConfig, keys.privateKey, TunnelApps.Excluded(listOf("com.example.bank")))
        assertEquals(TunnelApps.Excluded(listOf("com.example.bank")), SplitTunnelRules.appsOf(saved))

        val included = SplitTunnelRules.apply(saved, TunnelApps.Included(listOf("com.example.browser")))
        assertEquals(TunnelApps.Included(listOf("com.example.browser")), SplitTunnelRules.appsOf(included))
        assertEquals(keys.privateKey, included.`interface`.keyPair.privateKey)
        assertEquals(saved.peers, included.peers)
        assertEquals(saved.`interface`.junkPacketMaxSize, included.`interface`.junkPacketMaxSize)

        val all = SplitTunnelRules.apply(included, TunnelApps.All)
        assertEquals(TunnelApps.All, SplitTunnelRules.appsOf(all))
        // Back to the original apps: the same config as before (Config.equals compares key pairs
        // by identity, so compare what the store would write).
        val again = SplitTunnelRules.apply(all, TunnelApps.Excluded(listOf("com.example.bank")))
        assertEquals(saved.toAwgQuickString(), again.toAwgQuickString())
    }

    @Test
    fun missingAppsAreLeftOutOfASavedConfig() {
        val keys = KeyPair()
        val saved = RouteConfig.build(serverConfig, keys.privateKey, TunnelApps.Excluded(listOf("com.example.bank", "com.example.gone")))
        val filtered = SplitTunnelRules.withoutMissingApps(saved, isInstalled = isInstalled)
        assertEquals(TunnelApps.Excluded(listOf("com.example.bank")), SplitTunnelRules.appsOf(filtered))
        assertEquals(keys.privateKey, filtered.`interface`.keyPair.privateKey)

        // Nothing missing: the very same object, no rebuild.
        val complete = RouteConfig.build(serverConfig, keys.privateKey, TunnelApps.Excluded(listOf("com.example.bank")))
        assertSame(complete, SplitTunnelRules.withoutMissingApps(complete, isInstalled = isInstalled))

        // No apps listed: no lookups at all.
        val plain = RouteConfig.build(serverConfig, keys.privateKey)
        assertSame(plain, SplitTunnelRules.withoutMissingApps(plain) { fail("looked up $it"); false })

        // Every included app missing: every app uses the VPN.
        val onlyGone = RouteConfig.build(serverConfig, keys.privateKey, TunnelApps.Included(listOf("com.example.gone")))
        assertEquals(TunnelApps.All, SplitTunnelRules.appsOf(SplitTunnelRules.withoutMissingApps(onlyGone, isInstalled = isInstalled)))
    }

    @Test
    fun aBrokenConfigStillFailsInTheParser() {
        try {
            RouteConfig.build(serverConfig.replace("Jmin = 40", "Jmin = banana"), KeyPair().privateKey, TunnelApps.Excluded(listOf("com.example.bank")))
            fail("accepted a broken config")
        } catch (expected: BadConfigException) {
        }
    }

    @Test
    fun logTextNeverNamesApps() {
        val apps = TunnelApps.Excluded(listOf("com.example.bank"))
        assertFalse(apps.toString().contains("com.example"))
        assertEquals(1, apps.count)
        val stored = setting(SplitTunnelMode.EXCLUDE, "com.example.bank")
        assertFalse(stored.toString().contains("com.example"))
    }
}
