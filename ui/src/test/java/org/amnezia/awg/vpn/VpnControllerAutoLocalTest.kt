/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.amnezia.awg.account.MemoryDeviceKeys
import org.amnezia.awg.account.MemoryNetworkProfileCache
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.network.CachedNetworkProfile
import org.amnezia.awg.account.network.NetworkProfile
import org.amnezia.awg.account.network.NetworkProfileAnswer
import org.amnezia.awg.account.network.NetworkProfileRepository
import org.amnezia.awg.account.network.NetworkServer
import org.amnezia.awg.account.network.ObfuscationParam
import org.amnezia.awg.account.network.RefreshReason
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.appinfo.AppInfoRepository
import org.amnezia.awg.appinfo.AppInfoStore
import org.amnezia.awg.appinfo.StoredFlag
import org.amnezia.awg.vpn.LocalSwitchTestData.DEVICE
import org.amnezia.awg.vpn.LocalSwitchTestData.FLEET_ADDRESS
import org.amnezia.awg.vpn.LocalSwitchTestData.profile
import org.amnezia.awg.vpn.LocalSwitchTestData.server
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** Connect with AUTO without the Core, in the order it sent, with the real profile repository. */
class VpnControllerAutoLocalTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** Not in rank order, as the Core sends them by region: rank 1 is Germany, 4 is India. */
    private val fourth = server("in", "203.0.113.4", rank = 4)
    private val first = server("de", "203.0.113.1", rank = 1)
    private val third = server("sg", "203.0.113.3", rank = 3)
    private val second = server("sg", "203.0.113.2", rank = 2)
    private val ranked = listOf(fourth, first, third, second)

    private class Fleet(harness: Harness, profile: NetworkProfile?, flag: Flow<Boolean> = MutableStateFlow(true)) {
        var fetches = 0
        var fetch: suspend () -> NetworkProfileAnswer = { NetworkProfileAnswer.NotModified }
        val cache = MemoryNetworkProfileCache(profile?.let { CachedNetworkProfile(it, "\"e1\"", harness.wall, 0L) })
        val repository = NetworkProfileRepository(
            fetch = { _, _ ->
                fetches++
                fetch()
            },
            cache = cache,
            deviceId = MutableStateFlow(DEVICE),
            signedIn = { true },
            localSwitching = flag,
            elapsedClock = { harness.clock },
            wallClock = { harness.wall },
        )
        val source = ProfileLocalSwitchSource(repository, MemoryDeviceKeys(harness.keyPair))

        init {
            harness.localSwitch = source
        }
    }

    private fun Harness.fleet(servers: List<NetworkServer> = ranked) = Fleet(this, profile(servers))

    private fun Harness.answers(vararg servers: NetworkServer) {
        handshakes.answering.clear()
        handshakes.answering += servers.map { it.serverPublicKey }
    }

    private fun Harness.applied(from: Int = 0): List<String> =
        tunnel.savedConfigs.drop(from).map { it.peers.single().publicKey.toBase64() }

    private fun keys(vararg servers: NetworkServer) = servers.map { it.serverPublicKey }

    private suspend fun Harness.tapConnect() {
        controller.connect()
        settle()
        until { !it.working }
        settle()
    }

    private suspend fun Harness.tapDisconnect() {
        controller.disconnect()
        until { it.tunnel == TunnelStatus.DOWN && !it.working }
        settle()
    }

    private suspend fun eventually(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(1) }

    private val Harness.lastRecord: SwitchRecord
        get() = memory.switches.recent.last()

    private suspend fun Harness.coreServerAnswers() {
        tunnel.set(TunnelStatus.CONNECTED)
        until { it.tunnel == TunnelStatus.CONNECTED }
        settle()
    }

    private val coreKey = "vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg="

    @Test
    fun theFirstServerAnswersAndTheCoreIsNotAsked() = vpnTest {
        val fleet = fleet()
        answers(*ranked.toTypedArray())
        start()
        tapConnect()

        assertEquals(emptyList<String>(), account.configCalls)
        assertEquals(0, fleet.fetches)
        assertEquals(keys(first), applied())
        assertEquals("the saved config is the one the tile and Always-on start", FLEET_ADDRESS, tunnel.saved!!.`interface`.addresses.single().toString())
        assertEquals("AUTO stays selected", LocationOption.AUTO_CODE, state.selected)
        assertEquals("the server in use is shown", "de", state.server?.regionCode)
        assertEquals("and stored for the account", "de", account.storedServer?.regionCode)
        assertEquals(ConnectPath.LOCAL, lastRecord.path)
        assertNull(lastRecord.coreReason)
        assertTrue(lastRecord.fromDown)
        assertEquals(1, lastRecord.serversTried)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun rightAfterTheAppStartsItIsLocalEvenIfTheCoreCannotBeReached() {
        for (region in listOf(LocationOption.AUTO_CODE, "de")) vpnTest {
            val store = AppInfoStore(PreferenceDataStoreFactory.create { folder.root.resolve("$region.preferences_pb") })
            store.setLocalSwitching(StoredFlag(true, wall - 6 * 24 * 3_600_000L))
            val appInfo = AppInfoRepository(fetch = { awaitCancellation() }, store = store, wallClock = { wall })
            clock = 20 * 60_000L // the stored profile was not confirmed for longer than 15 minutes
            val fleet = Fleet(this, profile(ranked), appInfo.localSwitching)
            preference.value = region
            answers(first)
            account.subscription = ApiResult.NetworkError(IOException("blocked"))
            controller.connect() // before the screen is ready
            controller.onVisible()
            until { it.server?.regionCode == "de" && !it.working }
            settle()
            assertEquals(keys(first), applied())
            assertEquals(emptyList<String>(), account.configCalls)
            assertEquals(0, fleet.fetches)
            assertEquals(ConnectPath.LOCAL, lastRecord.path)
        }
    }

    @Test
    fun aSilentServerIsFollowedByTheNextAndIsLastOnTheNextTap() = vpnTest {
        fleet()
        answers(second)
        start()
        val before = clock
        tapConnect()
        assertEquals(keys(first, second), applied())
        assertEquals("the first had its 3 s", 3_000L, clock - before)
        assertEquals("sg", state.server?.regionCode)
        assertEquals(1, lastRecord.timeouts)
        assertEquals(ConnectPath.LOCAL, lastRecord.path)

        tapDisconnect()
        tapConnect()
        assertEquals("the next tap starts with the one that worked", keys(second), applied(from = 2))
        assertEquals(emptyList<String>(), account.configCalls)
    }

    @Test
    fun afterAnHourTheFirstServerComesFirstAgain() = vpnTest {
        fleet()
        answers(second)
        start()
        tapConnect()
        tapDisconnect()
        answers(first, second)
        clock += 3_600_000L - 1
        tapConnect()
        assertEquals("still within the hour", keys(second), applied(from = 2))
        tapDisconnect()
        clock += 1
        tapConnect()
        assertEquals(keys(first), applied(from = 3))
    }

    @Test
    fun anotherNetworkForgetsTheSilentServers() = vpnTest {
        fleet()
        answers(second)
        start()
        tapConnect()
        tapDisconnect()
        answers(first, second)
        memory.silentServers.forgetAll() // Application.onNetworkChange
        tapConnect()
        assertEquals(keys(first), applied(from = 2))
    }

    @Test
    fun aNetworkChangeWhileWaitingLeavesNoMark() = vpnTest {
        fleet()
        answers(second)
        val gate = CompletableDeferred<Unit>()
        handshakes.gate = gate
        start()
        controller.connect()
        eventually { handshakes.probes > 0 }
        memory.silentServers.forgetAll()
        handshakes.gate = null
        gate.complete(Unit)
        until { !it.working && it.server?.regionCode == "sg" }
        settle()
        tapDisconnect()
        answers(first, second)
        tapConnect()
        assertEquals("not blamed for the network that went away", keys(first), applied(from = 2))
    }

    @Test
    fun allSilentPutsTheOldConfigBackThenAsksTheCoreOnce() = vpnTest {
        val fleet = fleet()
        tunnel.afterUp = TunnelStatus.CONNECTED
        tunnel.saved = RouteConfig.build(SERVER_CONFIG, keyPair.privateKey)
        tunnel.set(TunnelStatus.CONNECTED)
        preference.value = "sg"
        start()
        var savedAtTheCall: String? = null
        val answer = account.vpnConfig
        account.vpnConfig = {
            savedAtTheCall = tunnel.saved!!.peers.single().publicKey.toBase64()
            answer(it)
        }
        controller.selectLocation(LocationOption.AUTO_CODE)
        until { !it.working && account.configCalls.isNotEmpty() }
        settle()

        assertEquals("three servers, never the fourth; then back, then the Core's", keys(first, second, third) + coreKey + coreKey, applied())
        assertEquals("the Core is asked through what ran before", coreKey, savedAtTheCall)
        assertEquals(listOf(LocationOption.AUTO_CODE), account.configCalls)
        assertEquals("no forced refresh", 0, fleet.fetches)
        // The engine rebuilds the interface for the Core's config, then the server answers.
        tunnel.set(TunnelStatus.DOWN)
        settle()
        tunnel.set(TunnelStatus.CONNECTED)
        settle()
        assertEquals(ConnectPath.CORE, lastRecord.path)
        assertEquals(CoreReason.LOCAL_FAILED, lastRecord.coreReason)
        assertEquals(3, lastRecord.serversTried)
        assertEquals(3, lastRecord.timeouts)
        assertFalse(lastRecord.refreshed)
        assertFalse(lastRecord.fromDown)
        val secrets = ranked.flatMap { listOf(it.serverPublicKey, it.host) } + keyPair.privateKey.toBase64()
        for (line in logs) for (secret in secrets) assertFalse(line, line.contains(secret))
        for (line in logs) assertFalse(line, Regex("\\b(sg|de|in|City)\\b").containsMatchIn(line))
    }

    @Test
    fun allSilentFromDownGoesDownBeforeTheCoreAndKeepsItsRealAnswer() = vpnTest {
        fleet()
        tunnel.saved = RouteConfig.build(SERVER_CONFIG, keyPair.privateKey)
        account.vpnConfig = {
            assertEquals(TunnelStatus.DOWN, tunnel.status.value)
            ApiResult.Failure(403, "subscription_required", null)
        }
        start()
        tapConnect()
        assertEquals(1, account.configCalls.size)
        assertEquals(TunnelStatus.DOWN, tunnel.status.value)
        assertEquals(coreKey, tunnel.saved!!.peers.single().publicKey.toBase64())
        assertEquals("the Core's reason is shown", 1, notices.size)
    }

    @Test
    fun theThreeAreChosenAfterTheSilentOnesMovedBack() = vpnTest {
        fleet()
        start()
        tapConnect() // all silent, then the Core's server answers
        coreServerAnswers()
        assertEquals(1, account.configCalls.size)
        tapDisconnect()
        val from = tunnel.saves
        answers(second)
        tapConnect()
        // The fourth was never silent; then the silent ones in the Core's order.
        assertEquals(keys(fourth, first, second), applied(from))
    }

    @Test
    fun whenNobodyAnsweredNobodyIsBlamed() = vpnTest {
        fleet()
        account.vpnConfig = { ApiResult.NetworkError(IOException("dead network")) }
        start()
        tapConnect()
        assertEquals(1, account.configCalls.size)
        assertEquals("no server that never answered is running", TunnelStatus.DOWN, tunnel.status.value)
        assertNull("nor saved", tunnel.saved)
        assertFalse(notices.contains(VpnNotice.UsedSavedConfig))
        val from = tunnel.saves
        answers(*ranked.toTypedArray())
        tapDisconnect()
        tapConnect()
        assertEquals("the best server first again", keys(first), applied(from))
    }

    @Test
    fun aCoreServerThatNeverAnsweredIsNoEvidence() = vpnTest {
        fleet()
        start()
        tapConnect() // all silent, and the Core's server too
        tapDisconnect()
        // The saved config starts later (tile) and connects: another attempt.
        tunnel.set(TunnelStatus.CONNECTED)
        settle()
        for (server in ranked) assertFalse(memory.silentServers.isSilent(server.serverPublicKey, clock))
    }

    @Test
    fun aCancelledConnectBlamesNobodyThoughTheNextOneAnswers() = vpnTest {
        fleet()
        start()
        var reads = 0
        hasNetwork = {
            // Before the second server: the next wait hangs.
            if (++reads == 2) handshakes.gate = CompletableDeferred()
            true
        }
        controller.connect()
        eventually { reads == 2 }
        settle()
        handshakes.gate = null
        answers(fourth)
        controller.selectLocation("in")
        until { !it.working && it.server?.regionCode == "in" }
        settle()
        assertEquals(keys(first, second, fourth), applied())
        assertFalse(memory.silentServers.isSilent(first.serverPublicKey, clock))
    }

    @Test
    fun aRegionThatFailsIsBlamedOnceTheCoresServerAnswers() = vpnTest {
        fleet()
        preference.value = "de"
        start()
        tapConnect()
        assertEquals(listOf("de"), account.configCalls)
        assertFalse(memory.silentServers.isSilent(first.serverPublicKey, clock))
        coreServerAnswers()
        assertTrue(memory.silentServers.isSilent(first.serverPublicKey, clock))
    }

    @Test
    fun aConfigTheEngineRefusedIsNoSilence() = vpnTest {
        fleet()
        start()
        val core = account.vpnConfig
        account.vpnConfig = {
            tunnel.upError = null
            core(it)
        }
        var reads = 0
        hasNetwork = {
            if (++reads == 2) tunnel.upError = IOException("refused") // the second server
            true
        }
        tapConnect()
        coreServerAnswers()
        assertEquals(keys(first, second), applied().take(2))
        assertEquals(CoreReason.ENGINE_ERROR, lastRecord.coreReason)
        assertTrue(memory.silentServers.isSilent(first.serverPublicKey, clock))
        assertFalse(memory.silentServers.isSilent(second.serverPublicKey, clock))
    }

    @Test
    fun aServerThatDoesNotBuildIsNotOneOfTheThree() = vpnTest {
        val broken = server("de", "203.0.113.9", obfuscation = listOf(ObfuscationParam("Zq", "1")), rank = 1)
        fleet(listOf(broken, first.copy(autoRank = 2), second.copy(autoRank = 3), third.copy(autoRank = 4)))
        answers(third)
        start()
        tapConnect()
        assertEquals(keys(first, second, third), applied())
        assertEquals(emptyList<String>(), account.configCalls)
    }

    @Test
    fun serversWithoutARankAreNotTried() = vpnTest {
        fleet(listOf(first.copy(autoRank = null), second))
        start()
        tapConnect()
        assertEquals(keys(second), applied().take(1))
        assertEquals(1, account.configCalls.size)
        assertEquals(2, tunnel.saves)
    }

    @Test
    fun aHandshakeThroughTheCoreClearsTheMark() = vpnTest {
        val core = server("de", "203.0.113.1", key = coreKey, rank = 1)
        fleet(listOf(core, second))
        start()
        tapConnect() // both silent, then the Core's config, which has the first server's key
        assertFalse("no evidence yet", memory.silentServers.isSilent(second.serverPublicKey, clock))
        coreServerAnswers()
        assertFalse(memory.silentServers.isSilent(coreKey, clock))
        assertTrue(memory.silentServers.isSilent(second.serverPublicKey, clock))
    }

    @Test
    fun withoutANetworkNoServerIsTriedAndTheSavedConfigStarts() = vpnTest {
        fleet()
        answers(*ranked.toTypedArray())
        hasNetwork = { false }
        tunnel.saved = RouteConfig.build(SERVER_CONFIG, keyPair.privateKey)
        account.vpnConfig = { ApiResult.NetworkError(IOException("offline")) }
        start()
        val before = clock
        tapConnect()
        assertEquals(0, tunnel.saves)
        assertEquals(0, handshakes.probes)
        assertEquals("at once", before, clock)
        assertEquals(1, account.configCalls.size)
        assertEquals(listOf<VpnNotice>(VpnNotice.UsedSavedConfig), notices)
    }

    @Test
    fun aNetworkThatGoesAwayStopsTheTries() = vpnTest {
        fleet()
        hasNetwork = { tunnel.saves == 0 }
        start()
        tapConnect()
        assertEquals(keys(first), applied().take(1))
        assertEquals("one server, then the Core", 2, tunnel.saves)
        assertEquals(1, account.configCalls.size)
    }

    @Test
    fun anUnreadableNetworkStateCountsAsANetwork() = vpnTest {
        fleet()
        answers(first)
        hasNetwork = { throw SecurityException("no") }
        start()
        tapConnect()
        assertEquals(emptyList<String>(), account.configCalls)
    }

    @Test
    fun theCoreAsBeforeWhenAutoCannotBeLocal() {
        coreAtOnce(CoreReason.AUTO) { fleet(ranked.map { it.copy(autoRank = null) }) }
        coreAtOnce(CoreReason.NO_PROFILE) { Fleet(this, profile(ranked, expiresAtMillis = wall - 1)) }
        coreAtOnce(CoreReason.NO_PROFILE) { Fleet(this, null) }
        // The feature off, and the stored profile not confirmed lately.
        coreAtOnce(CoreReason.NO_PROFILE) {
            clock = 20 * 60_000L
            Fleet(this, profile(ranked), MutableStateFlow(false)).also { it.fetch = { error("AUTO asks nothing") } }
        }
        coreAtOnce(CoreReason.DISABLED) { Fleet(this, null, MutableStateFlow(false)) }
        coreAtOnce(CoreReason.NO_NETWORK) {
            fleet()
            hasNetwork = { false }
        }
        coreAtOnce(CoreReason.NO_DEVICE_KEY) {
            val real = fleet().source
            localSwitch = object : LocalSwitchSource by real {
                override suspend fun deviceKey() = null
            }
        }
        coreAtOnce(CoreReason.NO_USABLE_SERVER) {
            fleet(listOf(server("de", "203.0.113.1", obfuscation = listOf(ObfuscationParam("Zq", "1")), rank = 1)))
        }
    }

    private fun coreAtOnce(reason: CoreReason, setUp: Harness.() -> Unit) = vpnTest {
        setUp()
        answers(*ranked.toTypedArray())
        start()
        val before = clock
        tapConnect()
        assertEquals(reason.name, before, clock)
        tunnel.set(TunnelStatus.CONNECTED)
        until { it.tunnel == TunnelStatus.CONNECTED }
        settle()
        assertEquals(reason.name, listOf(LocationOption.AUTO_CODE), account.configCalls)
        assertEquals(reason.name, 1, tunnel.saves)
        assertEquals(reason.name, 0, handshakes.probes)
        assertEquals(reason, lastRecord.coreReason)
    }

    @Test
    fun aRunningRefreshDoesNotHoldUpTheConnect() = vpnTest {
        val fleet = fleet()
        answers(first)
        fleet.fetch = { CompletableDeferred<NetworkProfileAnswer>().await() }
        start()
        val refresh = CoroutineScope(Dispatchers.Default).launch { fleet.repository.refresh(RefreshReason.VISIBLE) }
        eventually { fleet.fetches == 1 }
        tapConnect()
        assertTrue(refresh.isActive)
        assertEquals(keys(first), applied())
        assertEquals(emptyList<String>(), account.configCalls)
        refresh.cancel()
    }

    @Test
    fun theEngineRefusingAConfigGoesToTheCoreWithoutAMark() = vpnTest {
        fleet()
        tunnel.upError = IllegalStateException("engine")
        start()
        tapConnect()
        assertEquals(1, account.configCalls.size)
        assertFalse(memory.silentServers.isSilent(first.serverPublicKey, clock))
    }

    @Test
    fun disconnectInTheMiddleLeavesNothingRunningAndNoMark() = vpnTest {
        fleet()
        tunnel.saved = RouteConfig.build(SERVER_CONFIG, keyPair.privateKey)
        handshakes.gate = CompletableDeferred()
        start()
        controller.connect()
        eventually { handshakes.probes > 0 }
        controller.disconnect()
        until { it.tunnel == TunnelStatus.DOWN && !it.working }
        settle()
        assertEquals(emptyList<String>(), account.configCalls)
        assertEquals("the unverified server is not the saved config", coreKey, tunnel.saved!!.peers.single().publicKey.toBase64())
        assertFalse(memory.silentServers.isSilent(first.serverPublicKey, clock))

        // The next tap starts with the same server again.
        handshakes.gate = null
        answers(first)
        val from = tunnel.saves
        tapConnect()
        assertEquals(keys(first), applied(from))
    }

    @Test
    fun aLocationPickedInTheMiddleReplacesTheConnect() = vpnTest {
        fleet()
        handshakes.gate = CompletableDeferred()
        start()
        controller.connect()
        eventually { handshakes.probes > 0 }
        settle()
        handshakes.gate = null
        answers(first, second, third, fourth)
        controller.selectLocation("in")
        until { !it.working && it.server?.regionCode == "in" }
        settle()
        assertEquals(keys(first, fourth), applied())
        assertEquals(emptyList<String>(), account.configCalls)
        assertEquals("in", state.selected)
    }

    @Test
    fun signOutInTheMiddleStopsItAndForgets() = vpnTest {
        fleet()
        val gate = CompletableDeferred<Unit>()
        handshakes.gate = gate
        start()
        controller.connect()
        eventually { handshakes.probes > 0 }
        memory.signingOut = true
        handshakes.gate = null
        gate.complete(Unit)
        until { !it.working }
        settle()
        assertEquals("no second server, no restore", keys(first), applied())
        assertEquals(1, tunnel.ups)
        assertEquals(emptyList<String>(), account.configCalls)
        assertFalse("the wait that ended after sign-out began left no mark", memory.silentServers.isSilent(first.serverPublicKey, clock))
    }

    @Test
    fun aSessionThatEndsForgetsToo() = vpnTest {
        fleet()
        answers(second)
        start()
        tapConnect()
        assertTrue(memory.silentServers.isSilent(first.serverPublicKey, clock))
        account.session.value = SessionState.SignedOut
        settle()
        assertFalse(memory.silentServers.isSilent(first.serverPublicKey, clock))
        assertEquals("a VPN that works is left alone", TunnelStatus.CONNECTING, tunnel.status.value)
        assertEquals(keys(second).single(), tunnel.saved!!.peers.single().publicKey.toBase64())
        assertEquals(0, tunnel.downs)
    }

    @Test
    fun silenceDuringARegionSwitchCountsForAutoButNotForRegions() = vpnTest {
        val sg = profile(ranked).let { ServerOrder.rank(it.deviceId, it.serversIn("sg")) }
        fleet(listOf(sg[0].copy(autoRank = 1), sg[1].copy(autoRank = 2)))
        preference.value = "sg"
        answers(sg[1])
        start()
        tapConnect()
        assertEquals(keys(sg[0], sg[1]), applied())
        tapDisconnect()
        // The region keeps its own order.
        tapConnect()
        assertEquals(keys(sg[0], sg[1]), applied(from = 2))
        tapDisconnect()
        // AUTO starts with the one that worked.
        controller.selectLocation(LocationOption.AUTO_CODE)
        settle()
        tapConnect()
        assertEquals(keys(sg[1]), applied(from = 4))
        assertEquals("a region never looks for a network first", 1, networkReads)
    }
}
