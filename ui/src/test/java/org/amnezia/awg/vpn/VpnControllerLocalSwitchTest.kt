/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import org.amnezia.awg.account.MemoryDeviceKeys
import org.amnezia.awg.account.MemoryNetworkProfileCache
import org.amnezia.awg.account.network.CachedNetworkProfile
import org.amnezia.awg.account.network.NetworkProfile
import org.amnezia.awg.account.network.NetworkProfileAnswer
import org.amnezia.awg.account.network.NetworkProfileRepository
import org.amnezia.awg.account.network.NetworkServer
import org.amnezia.awg.account.network.ObfuscationParam
import org.amnezia.awg.account.network.ProfileRefreshResult
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.dns.DnsRules
import org.amnezia.awg.splittunnel.TunnelApps
import org.amnezia.awg.vpn.LocalSwitchTestData.DEVICE
import org.amnezia.awg.vpn.LocalSwitchTestData.FLEET_ADDRESS
import org.amnezia.awg.vpn.LocalSwitchTestData.profile
import org.amnezia.awg.vpn.LocalSwitchTestData.server
import org.amnezia.awg.vpn.LocalSwitchTestData.servers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The local region switch (ADR-0048 Phase 4) in [VpnController], with the real profile repository. */
class VpnControllerLocalSwitchTest {
    /** The profile repository over an in-memory store, wired into [harness] as the app wires it. */
    private class Fleet(val harness: Harness, profile: NetworkProfile?, flag: Boolean = true) {
        val cache = MemoryNetworkProfileCache(profile?.let { CachedNetworkProfile(it, "\"e1\"", harness.wall, 0L) })
        var answer: NetworkProfileAnswer = NetworkProfileAnswer.NotModified
        var fetches = 0
        val repository = NetworkProfileRepository(
            fetch = { _, _ ->
                fetches++
                answer
            },
            cache = cache,
            deviceId = MutableStateFlow(DEVICE),
            signedIn = { true },
            localSwitching = MutableStateFlow(flag),
            elapsedClock = { harness.clock },
            wallClock = { harness.wall },
        )
        val source = ProfileLocalSwitchSource(repository, MemoryDeviceKeys(harness.keyPair))

        init {
            harness.localSwitch = source
        }
    }

    private fun Harness.fleet(profile: NetworkProfile? = profile(), flag: Boolean = true) = Fleet(this, profile, flag)

    /** The region's servers in the order this device tries them. */
    private fun NetworkProfile.ordered(region: String) = ServerOrder.rank(deviceId, serversIn(region))

    private fun Harness.answers(server: NetworkServer) {
        handshakes.answering += server.serverPublicKey
    }

    private fun Config.peerKey(): Key = peers.single().publicKey

    private fun Config.address(): String = `interface`.addresses.single { it.address is java.net.Inet4Address }.toString()

    /** Connects through the Core (AUTO), then waits until the tunnel is connected. */
    private suspend fun Harness.connectedThroughCore() {
        tunnel.afterUp = TunnelStatus.CONNECTED
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTED && !it.working }
        settle()
        assertEquals(listOf("auto"), account.configCalls)
    }

    /** Waits (real time, at most 5 s) until [condition] holds. */
    private suspend fun eventually(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) delay(1)
    }

    /** The Core path is recorded at CONNECTED: let the fake tunnel get there. */
    private suspend fun Harness.handshakeAfterCore() {
        tunnel.set(TunnelStatus.CONNECTED)
        until { it.tunnel == TunnelStatus.CONNECTED }
        settle()
    }

    private val Harness.lastRecord: SwitchRecord
        get() = memory.switches.recent.last()

    @Test
    fun switchingRegionWhileConnectedSkipsTheCore() = vpnTest {
        val profile = profile()
        fleet(profile)
        tunnelApps = { TunnelApps.Excluded(listOf("com.example.bank")) }
        connectedThroughCore()
        val best = profile.ordered("sg").first()
        answers(best)

        controller.selectLocation("sg")
        eventually { memory.switches.recent.size == 2 && !state.working }
        settle()

        assertEquals("no POST /vpn/connect", listOf("auto"), account.configCalls)
        val saved = tunnel.saved!!
        assertEquals(FLEET_ADDRESS, saved.address())
        assertEquals(keyPair.privateKey, saved.`interface`.keyPair.privateKey)
        assertEquals(Key.fromBase64(best.serverPublicKey), saved.peerKey())
        assertEquals(best.host, saved.peers.single().endpoint.get().host)
        assertFalse(saved.peers.single().preSharedKey.isPresent)
        assertEquals(setOf("com.example.bank"), saved.`interface`.excludedApplications)
        val lines = saved.toAwgQuickString().lines()
        for (param in best.obfuscation) assertTrue(param.key, "${param.key} = ${param.value}" in lines)
        assertEquals("sg", state.server?.regionCode)
        assertTrue(notices.isEmpty())

        val record = lastRecord
        assertEquals(ConnectPath.LOCAL, record.path)
        assertFalse(record.fromDown)
        assertEquals(1, record.serversTried)
        assertEquals(0, record.timeouts)
        assertTrue(record.tapToHandshakeMillis!! >= record.tapToUpMillis!!)
        assertNoSecretsLogged(profile)
    }

    @Test
    fun connectFromDownWithARegionGoesLocalToo() = vpnTest {
        val profile = profile()
        fleet(profile)
        preference.value = "de"
        start()
        answers(profile.ordered("de").first())
        controller.connect()
        until { !it.working && it.server != null }
        settle()
        assertEquals(emptyList<String>(), account.configCalls)
        assertEquals(FLEET_ADDRESS, tunnel.saved!!.address())
        assertEquals(1, tunnel.ups)
        assertEquals(ConnectPath.LOCAL, lastRecord.path)
        assertTrue(lastRecord.fromDown)
    }

    @Test
    fun firstServerTimesOutAndTheSecondAnswers() = vpnTest {
        val profile = profile()
        fleet(profile)
        connectedThroughCore()
        val (first, second) = profile.ordered("sg")
        answers(second)
        val clockBefore = clock

        controller.selectLocation("sg")
        until { !it.working && tunnel.saved?.peerKey() == Key.fromBase64(second.serverPublicKey) }
        settle()

        assertEquals(listOf("auto"), account.configCalls)
        val tried = tunnel.savedConfigs.drop(1).map { it.peerKey() }
        assertEquals(listOf(first, second).map { Key.fromBase64(it.serverPublicKey) }, tried)
        assertTrue("the first server had its 3 s", clock - clockBefore >= 3_000)
        val record = lastRecord
        assertEquals(ConnectPath.LOCAL, record.path)
        assertEquals(2, record.serversTried)
        assertEquals(1, record.timeouts)
        assertTrue(record.tapToHandshakeMillis!! >= 3_000)
        assertTrue(logs.any { it.startsWith("Local switch: no handshake within 3000 ms") })
    }

    @Test
    fun aHandshakeOlderThanTheSwitchDoesNotCount() = vpnTest {
        val profile = profile()
        fleet(profile)
        connectedThroughCore()
        val (first, second) = profile.ordered("sg")
        handshakes.stale += first.serverPublicKey
        answers(second)
        controller.selectLocation("sg")
        until { !it.working && tunnel.saved?.peerKey() == Key.fromBase64(second.serverPublicKey) }
        assertEquals(1, lastRecord.timeouts)
    }

    @Test
    fun allServersTimeOutThenForcedRefreshThenRetryThenTheCore() = vpnTest {
        val profile = profile()
        val fleet = fleet(profile)
        connectedThroughCore()
        val coreConfig = tunnel.saved!!
        val savesBefore = tunnel.saves
        tunnel.afterUp = TunnelStatus.CONNECTING

        controller.selectLocation("sg")
        until { !it.working && account.configCalls.size == 2 }
        settle()
        handshakeAfterCore()

        // The Core was asked for the region, after one forced refresh and a second round.
        assertEquals(listOf("auto", "sg"), account.configCalls)
        assertEquals(1, fleet.fetches)
        val saves = tunnel.savedConfigs.drop(savesBefore)
        val sg = profile.ordered("sg").map { Key.fromBase64(it.serverPublicKey) }
        // sg1, sg2, back to the config that ran, sg1, sg2, back again, then the Core's config.
        assertEquals(listOf(sg[0], sg[1], coreConfig.peerKey(), sg[0], sg[1], coreConfig.peerKey()), saves.dropLast(1).map { it.peerKey() })
        // The Core's answer is used as it is: its address, never the fleet's.
        assertEquals("10.8.0.5/32", tunnel.saved!!.address())
        val record = lastRecord
        assertEquals(ConnectPath.CORE, record.path)
        assertEquals(CoreReason.LOCAL_FAILED, record.coreReason)
        assertEquals(4, record.serversTried)
        assertEquals(4, record.timeouts)
        assertTrue(record.refreshed)
        assertTrue(logs.any { it.startsWith("Local switch: fell back to the Core after 4 server(s), 4 timeout(s)") })
        assertNoSecretsLogged(profile)
    }

    @Test
    fun aRefreshThatBringsNothingGoesToTheCoreAfterOneRound() = vpnTest {
        val profile = profile()
        val fleet = fleet(profile)
        fleet.answer = NetworkProfileAnswer.NotAvailable
        preference.value = "in"
        start()
        controller.connect()
        until { !it.working && account.configCalls.isNotEmpty() }
        settle()
        handshakeAfterCore()
        assertEquals(listOf("in"), account.configCalls)
        assertEquals(1, lastRecord.serversTried)
        // Down before, down for the refresh and the Core connect.
        assertEquals(1, tunnel.downs)
    }

    @Test
    fun theCoreAtOnceWhenNothingLocalCanBeUsed() {
        // Expired profile.
        coreAtOnce(CoreReason.NO_PROFILE) { fleet(profile(expiresAtMillis = wall - 1)) }
        // No profile at all (the device's first connect).
        coreAtOnce(CoreReason.NO_PROFILE) { fleet(null) }
        // No server in the region.
        coreAtOnce(CoreReason.NO_SERVER_IN_REGION, region = "us-west") { fleet() }
        // Feature off and nothing stored.
        coreAtOnce(CoreReason.DISABLED) { fleet(null, flag = false) }
        // Feature off as the source reports it.
        coreAtOnce(CoreReason.DISABLED) {
            val real = fleet().source
            localSwitch = object : LocalSwitchSource by real {
                override suspend fun enabled() = false
            }
        }
        // The region's only server does not build.
        coreAtOnce(CoreReason.NO_USABLE_SERVER, region = "in") {
            fleet(profile(listOf(server("in", "203.0.113.3", obfuscation = listOf(ObfuscationParam("Address", "10.0.0.1/32"))))))
        }
        // No device key.
        coreAtOnce(CoreReason.NO_DEVICE_KEY) {
            val real = fleet().source
            localSwitch = object : LocalSwitchSource by real {
                override suspend fun deviceKey() = null
            }
        }
    }

    private fun coreAtOnce(reason: CoreReason, region: String = "sg", setUp: Harness.() -> Unit) = vpnTest {
        setUp()
        handshakes.answering += servers().map { it.serverPublicKey }
        preference.value = region
        start()
        controller.connect()
        until { !it.working && account.configCalls.isNotEmpty() }
        settle()
        handshakeAfterCore()
        assertEquals(reason.name, listOf(region), account.configCalls)
        assertEquals(reason.name, 1, tunnel.saves)
        assertEquals(reason.name, 0, handshakes.probes)
        assertEquals(reason.name, reason, lastRecord.coreReason)
    }

    @Test
    fun autoKeepsTheCoreConnect() = vpnTest {
        fleet()
        handshakes.answering += servers().map { it.serverPublicKey }
        start()
        controller.connect()
        until { !it.working && it.tunnel == TunnelStatus.CONNECTING }
        assertEquals(listOf("auto"), account.configCalls)
        assertEquals(0, handshakes.probes)
        // The Core path is recorded at CONNECTED, with its handshake time.
        assertTrue(memory.switches.recent.isEmpty())
        clock += 700
        tunnel.set(TunnelStatus.CONNECTED)
        until { it.tunnel == TunnelStatus.CONNECTED }
        settle()
        assertEquals(CoreReason.AUTO, lastRecord.coreReason)
        assertEquals(700L, lastRecord.tapToHandshakeMillis)
    }

    @Test
    fun anUnknownObfuscationKeySkipsThatServer() = vpnTest {
        val good = server("sg", "203.0.113.2")
        val candidates = listOf(server("sg", "203.0.113.1", obfuscation = listOf(ObfuscationParam("Zq", "1"))), good)
        // Whatever the order, the broken one is never applied.
        fleet(profile(candidates))
        connectedThroughCore()
        answers(good)
        controller.selectLocation("sg")
        until { !it.working && tunnel.saved?.peerKey() == Key.fromBase64(good.serverPublicKey) }
        settle()
        assertEquals(2, tunnel.saves)
        assertEquals(1, lastRecord.serversTried)
        assertTrue(logs.any { it == "Local switch: skipped a server (unknown obfuscation key)" })
    }

    @Test
    fun selectingAnotherLocationMidSwitchCancelsIt() = vpnTest {
        val profile = profile()
        fleet(profile)
        connectedThroughCore()
        val de = profile.ordered("de").single()
        answers(de)
        handshakes.gate = CompletableDeferred()

        controller.selectLocation("sg")
        // Waiting for the first Singapore server's handshake.
        eventually { handshakes.probes > 0 }
        settle()
        handshakes.gate = null
        controller.selectLocation("de")
        until { !it.working && it.server?.regionCode == "de" }
        settle()

        assertEquals(listOf("auto"), account.configCalls)
        assertEquals(Key.fromBase64(de.serverPublicKey), tunnel.saved!!.peerKey())
        // One Singapore config was applied, then Germany; nothing half-done, no restore.
        assertEquals(3, tunnel.saves)
        assertEquals(listOf(ConnectPath.LOCAL), memory.switches.recent.drop(1).map { it.path })
        assertTrue(notices.isEmpty())
        assertEquals("de", preference.value)
    }

    @Test
    fun autoAfterASwitchCancelledHalfwayPutsTheOldConfigBackFirst() = vpnTest {
        val profile = profile()
        fleet(profile)
        connectedThroughCore()
        val coreKey = tunnel.saved!!.peerKey()
        handshakes.gate = CompletableDeferred()
        controller.selectLocation("sg")
        eventually { handshakes.probes > 0 }
        settle()
        handshakes.gate = null
        controller.selectLocation("auto")
        until { !it.working && account.configCalls.size == 2 }
        settle()
        assertEquals(listOf("auto", "auto"), account.configCalls)
        val sg = Key.fromBase64(profile.ordered("sg").first().serverPublicKey)
        // The Core is asked through the config that worked, not through the unverified server.
        assertEquals(listOf(coreKey, sg, coreKey, coreKey), tunnel.savedConfigs.map { it.peerKey() })
    }

    @Test
    fun dnsChosenDuringASwitchIsInTheConfigThatIsPutBack() {
        for (disconnect in listOf(true, false)) vpnTest {
            var chosen: List<String>? = null
            val restoredWith = mutableListOf<List<String>?>()
            dns = object : DnsSource {
                override suspend fun apply(config: Config) = chosen?.let { DnsRules.apply(config, it) } ?: config
                override suspend fun sent() = listOf("192.0.2.53")
                override suspend fun restore(config: Config, sent: List<String>?): Config {
                    restoredWith += sent
                    return apply(config)
                }
            }
            fleet()
            connectedThroughCore()
            val coreKey = tunnel.saved!!.peerKey()
            handshakes.gate = CompletableDeferred()
            controller.selectLocation("sg")
            eventually { handshakes.probes > 0 }
            settle()
            chosen = listOf("9.9.9.9")
            handshakes.gate = null
            if (disconnect) controller.disconnect() else controller.selectLocation("auto")
            until { !it.working && (if (disconnect) it.tunnel == TunnelStatus.DOWN else account.configCalls.size == 2) }
            settle()
            val putBack = tunnel.savedConfigs[2]
            assertEquals(coreKey, putBack.peerKey())
            assertEquals(chosen, DnsRules.of(putBack))
            assertEquals(listOf(listOf("192.0.2.53")), restoredWith.toList())
        }
    }

    @Test
    fun disconnectMidSwitchBringsTheTunnelDownAndKeepsTheOldConfig() = vpnTest {
        fleet()
        connectedThroughCore()
        val coreKey = tunnel.saved!!.peerKey()
        handshakes.gate = CompletableDeferred()
        controller.selectLocation("sg")
        eventually { handshakes.probes > 0 }
        settle()
        assertTrue(tunnel.saved!!.peerKey() != coreKey)
        controller.disconnect()
        until { it.tunnel == TunnelStatus.DOWN && !it.working }
        settle()
        assertEquals(1, tunnel.downs)
        assertEquals(listOf("auto"), account.configCalls)
        assertNull(state.connectedSince)
        // The unverified server is not left as the saved config (tile, Always-on, offline fallback).
        assertEquals(coreKey, tunnel.saved!!.peerKey())
        assertEquals(TunnelStatus.DOWN, tunnel.status.value)
        assertEquals("sg", state.server?.regionCode) // the Core's AUTO server was in sg too
    }

    @Test
    fun aThrottledRefreshStillGetsTheSecondRound() {
        for (result in listOf(ProfileRefreshResult.THROTTLED, ProfileRefreshResult.RATE_LIMITED, ProfileRefreshResult.NETWORK_ERROR)) {
            vpnTest {
                val real = fleet().source
                var refreshes = 0
                localSwitch = object : LocalSwitchSource by real {
                    override suspend fun refreshAfterFailedSwitch(): ProfileRefreshResult {
                        refreshes++
                        return result
                    }
                }
                preference.value = "sg"
                start()
                controller.connect()
                until { !it.working && account.configCalls.isNotEmpty() }
                settle()
                handshakeAfterCore()
                assertEquals(result.name, 1, refreshes)
                assertEquals(result.name, 4, lastRecord.serversTried)
                assertEquals(result.name, listOf("sg"), account.configCalls)
            }
        }
    }

    @Test
    fun noRoundAfterTheCoreSaysThereIsNoProfile() {
        for (result in listOf(ProfileRefreshResult.NOT_AVAILABLE, ProfileRefreshResult.NO_DEVICE, ProfileRefreshResult.UNAUTHENTICATED)) {
            vpnTest {
                val real = fleet().source
                localSwitch = object : LocalSwitchSource by real {
                    override suspend fun refreshAfterFailedSwitch() = result
                }
                preference.value = "sg"
                start()
                controller.connect()
                until { !it.working && account.configCalls.isNotEmpty() }
                settle()
                handshakeAfterCore()
                assertEquals(result.name, 2, lastRecord.serversTried)
            }
        }
    }

    @Test
    fun signOutStartingMidSwitchStopsIt() = vpnTest {
        fleet()
        connectedThroughCore()
        val savesBefore = tunnel.saves
        val gate = CompletableDeferred<Unit>()
        handshakes.gate = gate
        controller.selectLocation("sg")
        eventually { handshakes.probes > 0 }
        // Sign-out begins (SignOutUseCase → RouteSignOutSteps.beginSignOut), then the wait ends.
        memory.signingOut = true
        handshakes.gate = null
        gate.complete(Unit)
        until { !it.working }
        settle()
        // Only the first server was applied: no second server, no restore, no Core call.
        assertEquals(savesBefore + 1, tunnel.saves)
        assertEquals(2, tunnel.ups)
        assertEquals(listOf("auto"), account.configCalls)
    }

    @Test
    fun fromDownIsRecordedFromBeforeTheFirstTap() = vpnTest {
        val profile = profile()
        fleet(profile)
        preference.value = "sg"
        start()
        handshakes.gate = CompletableDeferred()
        controller.connect()
        eventually { handshakes.probes > 0 }
        settle()
        // The sg server is up (CONNECTING) when the new location cancels the switch.
        handshakes.gate = null
        answers(profile.ordered("de").single())
        controller.selectLocation("de")
        until { !it.working && it.server?.regionCode == "de" }
        settle()
        assertEquals(ConnectPath.LOCAL, lastRecord.path)
        assertTrue("the tunnel was down before the first tap", lastRecord.fromDown)
    }

    @Test
    fun aRestoreWhoseDownFailsDoesNotStartTheOldConfig() = vpnTest {
        val fleet = fleet()
        fleet.answer = NetworkProfileAnswer.NotAvailable
        // A saved config from an earlier session, tunnel down.
        tunnel.saved = RouteConfig.build(SERVER_CONFIG, keyPair.privateKey)
        preference.value = "in"
        start()
        tunnel.downFails = true
        controller.connect()
        until { !it.working && account.configCalls.isNotEmpty() }
        settle()
        handshakeAfterCore()
        // "in" applied, the restore could not bring it down, so the old config was not saved onto
        // the running tunnel; then the Core's config.
        assertEquals(2, tunnel.saves)
        assertTrue(logs.any { it.startsWith("Local switch: could not bring the tunnel down") })
    }

    @Test
    fun aCoreSessionConnectionIsUsedAsItIs() = vpnTest {
        // The profile has no server in the region: the Core answers with a session connection.
        fleet()
        preference.value = "us-west"
        start()
        controller.connect()
        until { !it.working && tunnel.saved != null }
        val saved = tunnel.saved!!
        assertEquals("10.8.0.5/32", saved.address())
        assertEquals(Key.fromBase64("vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg="), saved.peerKey())
        assertTrue(saved.peers.single().endpoint.get().host == "192.0.2.1")
    }

    @Test
    fun theSessionEndingMidSwitchStopsEverything() = vpnTest {
        fleet()
        connectedThroughCore()
        val before = tunnel.saved!!.peerKey()
        handshakes.gate = CompletableDeferred()
        controller.selectLocation("sg")
        eventually { handshakes.probes > 0 }
        settle()
        account.session.value = org.amnezia.awg.account.session.SessionState.SignedOut
        settle()
        until { !it.working }
        assertTrue(effects.contains(VpnEffect.SessionEnded))
        assertEquals(listOf("auto"), account.configCalls)
        assertEquals("login must not go into a server that never answered", TunnelStatus.DOWN, tunnel.status.value)
        assertEquals(before, tunnel.saved!!.peerKey())
        assertEquals("the old config is not started", 2, tunnel.ups)
    }

    /** Nothing of the profile (address, keys, endpoints, obfuscation values) and no private key in the log lines. */
    private fun Harness.assertNoSecretsLogged(profile: NetworkProfile) {
        assertTrue(logs.isNotEmpty())
        val secrets = buildList {
            add(keyPair.privateKey.toBase64())
            add(keyPair.publicKey.toBase64())
            add(profile.address.substringBefore('/'))
            profile.servers.forEach { server ->
                add(server.serverPublicKey)
                add(server.host)
                server.obfuscation.filter { it.value.length > 2 }.forEach { add(it.value) }
            }
        }
        for (line in logs) for (secret in secrets) assertFalse("log line leaks a value: $line", line.contains(secret))
        // Not even the region the user chose.
        for (line in logs) assertFalse(line.contains("sg") || line.contains("Singapore"))
    }
}
