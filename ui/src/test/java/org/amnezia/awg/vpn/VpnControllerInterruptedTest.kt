/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.amnezia.awg.account.MemoryNetworkProfileCache
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.api.VpnConfigDto
import org.amnezia.awg.account.network.CachedNetworkProfile
import org.amnezia.awg.account.network.NetworkProfileAnswer
import org.amnezia.awg.account.network.NetworkProfileRepository
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.backend.BackendException
import org.amnezia.awg.splittunnel.SplitTunnelRules
import org.amnezia.awg.splittunnel.TunnelApps
import org.amnezia.awg.vpn.LocalSwitchTestData.DEVICE
import org.amnezia.awg.vpn.LocalSwitchTestData.profile
import org.amnezia.awg.vpn.LocalSwitchTestData.server
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * A local connect that is stopped, fails or loses its screen, for AUTO and a region alike: what runs
 * and what is saved afterwards.
 */
class VpnControllerInterruptedTest {
    private val a = server("sg", "203.0.113.1", rank = 1)
    private val b = server("sg", "203.0.113.2", rank = 2)
    private val c = server("sg", "203.0.113.3", rank = 3)

    /** The servers in the order they are tried. */
    private fun order(region: String) = if (region == AUTO) listOf(a, b, c) else ServerOrder.rank(DEVICE, listOf(a, b, c))

    /** What there was before the tap. */
    private enum class Before { NO_TUNNEL, DOWN, UP }

    private var fetches = 0
    private var fetched: NetworkProfileAnswer = NetworkProfileAnswer.NotModified

    /** While set, a profile request waits for it. */
    private var fetchGate: CompletableDeferred<Unit>? = null

    private fun Harness.prepare(region: String, before: Before) {
        fetches = 0
        fetched = NetworkProfileAnswer.NotModified
        fetchGate = null
        val repository = NetworkProfileRepository(
            fetch = { _, _ ->
                fetches++
                fetchGate?.await()
                fetched
            },
            cache = MemoryNetworkProfileCache(CachedNetworkProfile(profile(listOf(c, a, b)), "\"e1\"", wall, 0L)),
            deviceId = MutableStateFlow(DEVICE),
            signedIn = { true },
            localSwitching = MutableStateFlow(true),
            elapsedClock = { clock },
            wallClock = { wall },
        )
        localSwitch = profileSource(repository)
        if (before != Before.NO_TUNNEL) {
            tunnel.saved = RouteConfig.build(SERVER_CONFIG, keyPair.privateKey)
            memory.server = OLD_SERVER
        }
        if (before == Before.UP) tunnel.set(TunnelStatus.CONNECTED)
        preference.value = if (before == Before.UP) "us-west" else region
    }

    private fun Harness.tap(region: String, before: Before) {
        if (before == Before.UP) controller.selectLocation(region) else controller.connect()
    }

    private suspend fun eventually(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(1) }

    private fun Harness.savedKey() = tunnel.saved?.peers?.singleOrNull()?.publicKey?.toBase64()

    private fun Harness.applied() = tunnel.savedConfigs.map { it.peers.single().publicKey.toBase64() }.filter { it != CORE_KEY }

    /** Down, and what was there before the tap is what the tile would start. */
    private fun Harness.assertNothingLeft(what: String, before: Before) {
        assertEquals(what, TunnelStatus.DOWN, tunnel.status.value)
        assertEquals(what, if (before == Before.NO_TUNNEL) null else CORE_KEY, savedKey())
        assertEquals(what, if (before == Before.NO_TUNNEL) null else OLD_SERVER, state.server)
    }

    private fun everyCase(test: suspend Harness.(region: String, before: Before) -> Unit) {
        for (region in listOf(AUTO, "sg")) for (before in Before.entries) vpnTest {
            prepare(region, before)
            test(region, before)
        }
    }

    /** Runs [stop] while the first server is waited for. */
    private fun stoppedWhileWaiting(stop: suspend Harness.() -> Unit) = everyCase { region, before ->
        val what = "$region, $before"
        start()
        val gate = CompletableDeferred<Unit>()
        handshakes.gate = gate
        tap(region, before)
        eventually { handshakes.probes > 0 }
        settle()
        assertEquals(what, order(region)[0].serverPublicKey, savedKey())
        stop()
        settle()
        handshakes.gate = null
        gate.complete(Unit)
        settle()
        until { !it.working }
        assertNothingLeft(what, before)
        assertEquals("$what: no other server", 1, applied().size)
        assertEquals("$what: nothing is started again", 1, tunnel.ups)
        assertEquals("$what: the Core is not asked", emptyList<String>(), account.configCalls)
    }

    @Test
    fun cancel() = stoppedWhileWaiting { controller.disconnect() }

    @Test
    fun theSessionEnds() = stoppedWhileWaiting { account.session.value = SessionState.SignedOut }

    @Test
    fun theTileSwitchesItOff() = stoppedWhileWaiting { tunnel.tileOff() }

    @Test
    fun thePlanEnds() = stoppedWhileWaiting {
        account.subscription = ApiResult.Success(ENDED)
        controller.retryLoad()
        eventually { notices.isNotEmpty() }
        assertEquals(listOf<VpnNotice>(VpnNotice.SubscriptionEnded), notices)
    }

    @Test
    fun aLaterConnectKnowsNothingOfTheStoppedOne() = vpnTest {
        // Up before; the plan ends during the switch and is renewed; then connect from down.
        prepare(AUTO, Before.UP)
        start()
        handshakes.gate = CompletableDeferred()
        tap(AUTO, Before.UP)
        eventually { handshakes.probes > 0 }
        account.subscription = ApiResult.Success(ENDED)
        controller.retryLoad()
        eventually { notices.isNotEmpty() }
        handshakes.gate = null
        account.subscription = ApiResult.Success(ACTIVE_SUBSCRIPTION)
        controller.retryLoad()
        until { it.access == SubscriptionAccess.ACTIVE }
        account.vpnConfig = { ApiResult.Failure(503, "unavailable", null) }
        controller.connect()
        eventually { account.configCalls.isNotEmpty() }
        until { !it.working }
        settle()
        assertEquals("the old tunnel is not started", TunnelStatus.DOWN, tunnel.status.value)
        assertEquals(CORE_KEY, savedKey())
    }

    @Test
    fun aDisconnectThatFailsIsFinishedByTheNext() = vpnTest {
        prepare(AUTO, Before.DOWN)
        start()
        handshakes.gate = CompletableDeferred()
        controller.connect()
        eventually { handshakes.probes > 0 }
        tunnel.downFails = true
        controller.disconnect()
        eventually { notices.isNotEmpty() }
        assertEquals(listOf<VpnNotice>(VpnNotice.DisconnectFailed), notices)
        assertEquals("nothing is saved onto a running tunnel", a.serverPublicKey, savedKey())
        tunnel.downFails = false
        controller.disconnect()
        settle()
        assertNothingLeft("second", Before.DOWN)
    }

    @Test
    fun theTileWhileTheCoreIsAsked() {
        for (region in listOf(AUTO, "sg")) vpnTest {
            prepare(region, Before.UP)
            val answer = account.vpnConfig
            val gate = CompletableDeferred<Unit>()
            account.vpnConfig = {
                gate.await()
                answer(it)
            }
            start()
            tap(region, Before.UP)
            eventually { account.configCalls.isNotEmpty() }
            assertEquals("the old config runs again", CORE_KEY, savedKey())
            val ups = tunnel.ups
            tunnel.tileOff()
            settle()
            gate.complete(Unit)
            settle()
            until { !it.working }
            assertNothingLeft(region, Before.UP)
            assertEquals(ups, tunnel.ups)
        }
    }

    @Test
    fun aReconnectIsNotTheTile() = everyCase { region, before ->
        val (_, second) = order(region)
        handshakes.answering += second.serverPublicKey
        start()
        val gate = CompletableDeferred<Unit>()
        handshakes.gate = gate
        tap(region, before)
        eventually { handshakes.probes > 0 }
        // RouteTunnel.reconnect after a network change.
        tunnel.set(TunnelStatus.DOWN)
        settle()
        tunnel.set(TunnelStatus.CONNECTING)
        settle()
        handshakes.gate = null
        gate.complete(Unit)
        eventually { memory.switches.recent.isNotEmpty() }
        assertEquals(second.serverPublicKey, savedKey())
        assertEquals(TunnelStatus.CONNECTING, tunnel.status.value)
    }

    @Test
    fun theTileWithoutAConnectChangesNothingHere() = vpnTest {
        prepare(AUTO, Before.UP)
        start()
        tunnel.tileOff()
        settle()
        assertEquals(0, tunnel.downs)
        assertEquals(CORE_KEY, savedKey())
    }

    @Test
    fun everyServerSilentAndNoCore() = everyCase { region, before ->
        val what = "$region, $before"
        account.vpnConfig = { ApiResult.NetworkError(IOException("captive portal")) }
        start()
        tap(region, before)
        eventually { account.configCalls.isNotEmpty() }
        until { !it.working }
        settle()
        assertEquals(what, if (before == Before.NO_TUNNEL) null else CORE_KEY, savedKey())
        // Up before: that config runs again. Down before: the offline fallback starts it, if there is one.
        assertEquals(what, if (before == Before.NO_TUNNEL) TunnelStatus.DOWN else TunnelStatus.CONNECTING, tunnel.status.value)
        assertEquals(what, before == Before.DOWN, notices.contains(VpnNotice.UsedSavedConfig))
        assertEquals("the profile is not asked for without a network", if (region == AUTO) 0 else 1, fetches)
    }

    @Test
    fun anUnreadableSavedConfigIsNotReplacedByAnUnverifiedServer() {
        for (region in listOf(AUTO, "sg")) vpnTest {
            prepare(region, Before.DOWN)
            tunnel.savedError = IOException("damaged")
            start()
            controller.connect()
            eventually { account.configCalls.isNotEmpty() }
            until { !it.working }
            settle()
            assertEquals(emptyList<String>(), applied())
            assertEquals("the Core's config", 1, tunnel.saves)
            tunnel.set(TunnelStatus.CONNECTED)
            settle()
            assertEquals(CoreReason.SAVED_CONFIG_UNREADABLE, memory.switches.recent.last().coreReason)
        }
    }

    @Test
    fun theAppsAreReadForEveryServerAndForTheConfigThatIsPutBack() = everyCase { region, before ->
        val old = TunnelApps.Excluded(listOf("com.example.old"))
        val new = TunnelApps.Included(listOf("com.example.new"))
        tunnel.saved = tunnel.saved?.let { SplitTunnelRules.apply(it, old) }
        account.vpnConfig = { ApiResult.Failure(503, "unavailable", null) }
        tunnelApps = { if (tunnel.saves == 0) old else new }
        start()
        tap(region, before)
        eventually { account.configCalls.isNotEmpty() }
        settle()
        val apps = tunnel.savedConfigs.map(SplitTunnelRules::appsOf)
        assertEquals(old, apps.first())
        assertTrue(apps.size >= 3)
        assertTrue(apps.drop(1).all { it == new })
        assertEquals(if (before == Before.NO_TUNNEL) null else new, tunnel.saved?.let(SplitTunnelRules::appsOf))
    }

    @Test
    fun unreadableAppsLeaveTheOldConfigAsItWas() = vpnTest {
        prepare(AUTO, Before.DOWN)
        val old = TunnelApps.Excluded(listOf("com.example.old"))
        tunnel.saved = SplitTunnelRules.apply(tunnel.saved!!, old)
        account.vpnConfig = { ApiResult.Failure(503, "unavailable", null) }
        tunnelApps = { throw IOException("unreadable") }
        start()
        controller.connect()
        eventually { account.configCalls.isNotEmpty() }
        settle()
        assertEquals(CORE_KEY, savedKey())
        assertEquals(old, SplitTunnelRules.appsOf(tunnel.saved!!))
    }

    private fun unresolved() = BackendException(BackendException.Reason.DNS_RESOLUTION_FAILURE, "host")

    @Test
    fun aNameThatCannotBeLookedUpIsFollowedByTheNextServer() = everyCase { region, before ->
        val (first, second) = order(region)
        handshakes.answering += second.serverPublicKey
        tunnel.beforeUp = { if (savedKey() == first.serverPublicKey) throw unresolved() }
        start()
        tap(region, before)
        eventually { memory.switches.recent.isNotEmpty() }
        settle()
        assertEquals(second.serverPublicKey, savedKey())
        assertEquals(emptyList<String>(), account.configCalls)
        assertFalse("no silence", memory.silentServers.isSilent(first.serverPublicKey, clock))
        assertEquals(0, memory.switches.recent.last().timeouts)
    }

    @Test
    fun twoNamesThatCannotBeLookedUpEndTheTries() = everyCase { region, before ->
        tunnel.beforeUp = { if (savedKey() != CORE_KEY) throw unresolved() }
        start()
        tap(region, before)
        eventually { account.configCalls.isNotEmpty() }
        until { !it.working }
        settle()
        tunnel.set(TunnelStatus.CONNECTED)
        settle()
        assertEquals("$region, $before", 2, applied().size)
        assertEquals(CoreReason.ENGINE_ERROR, memory.switches.recent.last().coreReason)
    }

    @Test
    fun cancelWhileANameIsLookedUp() = everyCase { region, before ->
        tunnel.beforeUp = {
            controller.disconnect()
            throw unresolved()
        }
        start()
        tap(region, before)
        eventually { tunnel.saves > 0 }
        settle()
        assertNothingLeft("$region, $before", before)
        assertEquals(1, applied().size)
    }

    @Test
    fun aRefusalAfterSilentServersRefreshesTheProfile() = vpnTest {
        prepare(AUTO, Before.NO_TUNNEL)
        fetched = NetworkProfileAnswer.NotAvailable
        account.vpnConfig = { ApiResult.Failure(403, "subscription_required", null) }
        start()
        controller.connect()
        eventually { fetches == 1 }
        until { !it.working }
        settle()
        assertEquals(3, applied().size)
        // The next tap gets the reason at once.
        val before = clock
        controller.connect()
        eventually { account.configCalls.size == 2 }
        settle()
        assertEquals(3, applied().size)
        assertEquals(before, clock)
        assertEquals("only after silent servers", 1, fetches)
    }

    @Test
    fun aRefusalWithoutSilentServersSaysNothingAboutTheProfile() = vpnTest {
        prepare(AUTO, Before.NO_TUNNEL)
        hasNetwork = { false }
        account.vpnConfig = { ApiResult.Failure(503, "unavailable", null) }
        start()
        controller.connect()
        eventually { account.configCalls.isNotEmpty() }
        settle()
        assertEquals(0, fetches)
    }

    @Test
    fun aConnectTappedWhileTheOldConfigIsPutBackWaits() = vpnTest {
        prepare(AUTO, Before.DOWN)
        start()
        handshakes.gate = CompletableDeferred()
        controller.connect()
        eventually { handshakes.probes > 0 }
        val storing = CompletableDeferred<Unit>()
        tunnel.storeGate = storing
        controller.disconnect()
        until { it.tunnel == TunnelStatus.DOWN && !it.working }
        handshakes.gate = null
        handshakes.answering += a.serverPublicKey
        controller.connect()
        settle()
        assertEquals("not at the same time", 1, applied().size)
        storing.complete(Unit)
        eventually { memory.switches.recent.isNotEmpty() }
        settle()
        assertEquals("the new connect's server, not the old config", a.serverPublicKey, savedKey())
        assertEquals(TunnelStatus.CONNECTING, tunnel.status.value)
    }

    @Test
    fun aLocationPickedWhileDisconnectingIsOnlyRemembered() = vpnTest {
        prepare("sg", Before.UP)
        handshakes.answering += listOf(a, b, c).map { it.serverPublicKey }
        start()
        controller.disconnect()
        controller.selectLocation("sg")
        settle()
        assertEquals(TunnelStatus.DOWN, tunnel.status.value)
        assertEquals("sg", state.selected)
        assertEquals("sg", preference.value)
        assertEquals(0, tunnel.saves)
        // A connect tapped then waits its turn.
        controller.disconnect()
        controller.connect()
        eventually { memory.switches.recent.isNotEmpty() }
        settle()
        assertEquals(TunnelStatus.CONNECTING, tunnel.status.value)
        assertEquals(1, tunnel.saves)
    }

    @Test
    fun anOldConfigThatCannotBeStoredTakesTheSilentServerWithIt() = everyCase { region, before ->
        // A full disk, once the attempt ends.
        account.vpnConfig = { ApiResult.Failure(503, "unavailable", null) }
        tunnel.beforeSave = { if (it.peers.single().publicKey.toBase64() == CORE_KEY) throw IOException("no space") }
        start()
        tap(region, before)
        eventually { account.configCalls.isNotEmpty() }
        until { !it.working }
        settle()
        val what = "$region, $before"
        assertNull(what, savedKey())
        assertEquals(what, TunnelStatus.DOWN, tunnel.status.value)
    }

    // The session ends after a Core connect.

    /** AUTO through the Core only; its server has not answered. */
    private suspend fun Harness.throughTheCore() {
        hasNetwork = { false }
        controller.connect()
        eventually { account.configCalls.size == 1 }
        until { !it.working }
        settle()
        assertEquals(TunnelStatus.CONNECTING, tunnel.status.value)
    }

    private suspend fun Harness.endSession() {
        account.session.value = SessionState.SignedOut
        settle()
        assertEquals(VpnEffect.SessionEnded, effects.last())
    }

    @Test
    fun theSessionEndsBeforeTheCoresServerAnswered() = vpnTest {
        prepare(AUTO, Before.NO_TUNNEL)
        start()
        throughTheCore()
        endSession()
        assertEquals(TunnelStatus.DOWN, tunnel.status.value)
        assertEquals(CORE_KEY, savedKey())
    }

    @Test
    fun theSessionEndsWhileTheCoreIsAskedForAnotherServer() = vpnTest {
        prepare(AUTO, Before.NO_TUNNEL)
        start()
        throughTheCore()
        account.vpnConfig = { awaitCancellation() }
        controller.selectLocation("jp")
        eventually { account.configCalls.size == 2 }
        endSession()
        assertEquals(TunnelStatus.DOWN, tunnel.status.value)
    }

    @Test
    fun theSessionEndsBeforeTheSavedConfigsServerAnswered() = vpnTest {
        prepare(AUTO, Before.DOWN)
        account.vpnConfig = { ApiResult.NetworkError(IOException("offline")) }
        start()
        throughTheCore()
        assertEquals(listOf<VpnNotice>(VpnNotice.UsedSavedConfig), notices)
        endSession()
        assertEquals(TunnelStatus.DOWN, tunnel.status.value)
    }

    @Test
    fun aServerThatAnsweredOnceKeepsRunningWhenTheSessionEnds() = vpnTest {
        prepare(AUTO, Before.NO_TUNNEL)
        start()
        throughTheCore()
        tunnel.set(TunnelStatus.CONNECTED)
        settle()
        tunnel.set(TunnelStatus.CONNECTING) // e.g. a network change
        settle()
        endSession()
        assertEquals(TunnelStatus.CONNECTING, tunnel.status.value)
        assertEquals(0, tunnel.downs)
    }

    @Test
    fun aServerThatAnsweredTheLocalConnectKeepsRunningToo() = vpnTest {
        prepare("sg", Before.NO_TUNNEL)
        start()
        throughTheCoreThenLocally()
        endSession()
        assertEquals(TunnelStatus.CONNECTING, tunnel.status.value)
    }

    /** The Core's server is silent; a region picked then answers (the status has not caught up). */
    private suspend fun Harness.throughTheCoreThenLocally() {
        controller.selectLocation(AUTO)
        throughTheCore()
        handshakes.answering += listOf(a, b, c).map { it.serverPublicKey }
        controller.selectLocation("sg")
        eventually { memory.switches.recent.lastOrNull()?.path == ConnectPath.LOCAL }
        settle()
    }

    @Test
    fun aCoreConfigThatCannotBeStoredLeavesTheOldVpnAlone() = vpnTest {
        prepare(AUTO, Before.UP)
        hasNetwork = { false }
        start()
        tunnel.beforeSave = { throw IOException("no space") }
        controller.selectLocation(AUTO)
        eventually { notices.isNotEmpty() }
        until { !it.working }
        endSession()
        assertEquals(TunnelStatus.CONNECTED, tunnel.status.value)
    }

    @Test
    fun aLaterControllerKnowsThatTheServerHasNotAnswered() = vpnTest {
        prepare(AUTO, Before.NO_TUNNEL)
        hasNetwork = { false }
        val host = host()
        val first = host.screen(this)
        first.connect()
        host.leave(first)
        eventually { closed == 1 }
        assertEquals(TunnelStatus.CONNECTING, tunnel.status.value)
        host.screen(this)
        account.session.value = SessionState.SignedOut
        settle()
        assertEquals(TunnelStatus.DOWN, tunnel.status.value)
    }

    // The screen goes away (VpnControllerHost).

    private var closed = 0

    private fun Harness.host(): VpnControllerHost<VpnController> {
        closed = 0
        return VpnControllerHost(scope, { it }, { closed++ }, ::newController)
    }

    private suspend fun VpnControllerHost<VpnController>.screen(harness: Harness) = acquire().also {
        it.onVisible()
        harness.settle()
    }

    private fun VpnControllerHost<VpnController>.leave(controller: VpnController) {
        controller.onHidden()
        release(controller)
    }

    /** What a screen got from [controller] until it is cancelled (the screen is gone). */
    private fun Harness.collect(controller: VpnController, into: MutableList<VpnEffect>) =
        scope.launch { controller.effects.collect { into += it } }

    /** The phone froze the process for longer than a connect may take without a screen. */
    private fun Harness.muchLater() {
        clock += VpnController.UNATTENDED_MILLIS + 1
        wall += VpnController.UNATTENDED_MILLIS + 1
    }

    @Test
    fun muchLaterNoFurtherServerIsTriedWithoutAScreen() = everyCase { region, before ->
        val host = host()
        val controller = host.screen(this)
        val gate = CompletableDeferred<Unit>()
        handshakes.gate = gate
        if (before == Before.UP) controller.selectLocation(region) else controller.connect()
        eventually { handshakes.probes > 0 }
        host.leave(controller)
        muchLater()
        gate.complete(Unit)
        eventually { closed == 1 }
        val what = "$region, $before"
        assertEquals(what, 1, applied().size)
        assertEquals(what, TunnelStatus.DOWN, tunnel.status.value)
        assertEquals(what, if (before == Before.NO_TUNNEL) null else CORE_KEY, savedKey())
        assertEquals(what, emptyList<String>(), account.configCalls)
    }

    /** The Core answers [result] much later; a second screen may be [open] then. */
    private fun coreMuchLater(result: ApiResult<VpnConfigDto>?, open: Boolean, check: suspend Harness.() -> Unit) = vpnTest {
        prepare(AUTO, Before.DOWN)
        hasNetwork = { false }
        val answer = account.vpnConfig
        val gate = CompletableDeferred<Unit>()
        account.vpnConfig = {
            gate.await()
            result ?: answer(it)
        }
        val host = host()
        val first = host.screen(this)
        first.connect()
        eventually { account.configCalls.isNotEmpty() }
        if (open) host.screen(this)
        host.leave(first)
        muchLater()
        gate.complete(Unit)
        eventually { !first.state.value.working }
        settle()
        assertEquals(if (open) 0 else 1, closed)
        check()
    }

    @Test
    fun muchLaterTheCoresConfigIsNotStartedWithoutAScreen() = coreMuchLater(null, open = false) {
        assertEquals(0, tunnel.saves)
        assertEquals(0, tunnel.ups)
    }

    @Test
    fun muchLaterTheSavedConfigIsNotStartedWithoutAScreen() =
        coreMuchLater(ApiResult.NetworkError(IOException("offline")), open = false) { assertEquals(0, tunnel.ups) }

    @Test
    fun withAScreenTheConnectMayTakeLonger() {
        coreMuchLater(null, open = true) { assertEquals(1, tunnel.ups) }
        coreMuchLater(ApiResult.NetworkError(IOException("offline")), open = true) { assertEquals(1, tunnel.ups) }
    }

    @Test
    fun aTapBeforeTheControllerWasReadyIsAsOldAsItIs() = vpnTest {
        prepare(AUTO, Before.NO_TUNNEL)
        val reading = CompletableDeferred<Unit>()
        account.restoreGate = reading
        val host = host()
        val controller = host.screen(this)
        controller.connect()
        host.leave(controller)
        muchLater()
        reading.complete(Unit)
        eventually { closed == 1 }
        assertEquals(0, tunnel.saves)
        assertEquals(TunnelStatus.DOWN, tunnel.status.value)
    }

    @Test
    fun theRefreshAfterARefusalOutlivesTheController() = vpnTest {
        prepare(AUTO, Before.NO_TUNNEL)
        fetched = NetworkProfileAnswer.NotAvailable
        val gate = CompletableDeferred<Unit>()
        fetchGate = gate
        account.vpnConfig = { ApiResult.Failure(403, "subscription_required", null) }
        val host = host()
        val controller = host.screen(this)
        controller.connect()
        host.leave(controller)
        eventually { closed == 1 && fetches == 1 }
        gate.complete(Unit)
        settle()
        assertEquals(3, applied().size)
        // The profile is gone: the next connect asks the Core at once.
        val next = host.screen(this)
        next.connect()
        eventually { account.configCalls.size == 2 }
        settle()
        assertEquals(3, applied().size)
    }

    @Test
    fun aNoticeIsShownOnceByTheNewScreen() = vpnTest {
        prepare(AUTO, Before.NO_TUNNEL)
        hasNetwork = { false }
        val gate = CompletableDeferred<Unit>()
        account.vpnConfig = {
            gate.await()
            ApiResult.Failure(503, "unavailable", null)
        }
        val host = host()
        val old = mutableListOf<VpnEffect>()
        val new = mutableListOf<VpnEffect>()
        val first = host.screen(this)
        val collecting = collect(first, old)
        first.connect()
        eventually { account.configCalls.isNotEmpty() }
        collecting.cancel()
        host.leave(first)
        val second = host.screen(this)
        gate.complete(Unit)
        eventually { !second.state.value.working }
        // The notice waits for the screen to be started.
        collect(second, new)
        settle()
        assertEquals(emptyList<VpnEffect>(), old)
        assertEquals(1, new.size)
        assertTrue(new.single() is VpnEffect.Notice)
        // Nothing is left for the next one.
        val third = mutableListOf<VpnEffect>()
        collect(second, third)
        settle()
        assertEquals(emptyList<VpnEffect>(), third)
    }

    @Test
    fun aNewScreenAsksForTheRequiredUpdateAgain() = vpnTest {
        prepare(AUTO, Before.NO_TUNNEL)
        account.appConfig = ApiResult.Success(AppConfigDto(minVersionCode = versionCode + 1, latestVersionCode = versionCode + 1))
        val update = listOf<VpnEffect>(VpnEffect.UpdateRequired(null))
        val host = host()
        val old = mutableListOf<VpnEffect>()
        val new = mutableListOf<VpnEffect>()
        val first = host.screen(this)
        val collecting = collect(first, old)
        handshakes.gate = CompletableDeferred()
        first.connect()
        eventually { handshakes.probes > 0 }
        assertEquals(update, old)
        collecting.cancel()
        host.leave(first)
        val second = host.screen(this)
        assertSame(first, second)
        collect(second, new)
        settle()
        assertEquals(update, new)
    }

    @Test
    fun theConnectGoesOnWithoutTheScreen() {
        for (region in listOf(AUTO, "sg")) vpnTest {
            prepare(region, Before.NO_TUNNEL)
            val (_, second) = order(region)
            handshakes.answering += second.serverPublicKey
            val host = host()
            val controller = host.screen(this)
            val gate = CompletableDeferred<Unit>()
            handshakes.gate = gate
            controller.connect()
            eventually { handshakes.probes > 0 }
            host.leave(controller)
            settle()
            assertEquals("not while it connects", 0, closed)
            handshakes.gate = null
            gate.complete(Unit)
            eventually { closed == 1 }
            assertEquals(second.serverPublicKey, savedKey())
            assertEquals(TunnelStatus.CONNECTING, tunnel.status.value)
            assertEquals(ConnectPath.LOCAL, memory.switches.recent.single().path)
            assertNotSame(controller, host.acquire())
        }
    }

    @Test
    fun withoutTheScreenItAlsoEndsAtTheCoreOrWithTheOldConfig() = vpnTest {
        prepare(AUTO, Before.DOWN)
        val host = host()
        val controller = host.screen(this)
        account.vpnConfig = { ApiResult.Failure(403, "subscription_required", null) }
        controller.connect()
        host.leave(controller)
        eventually { closed == 1 }
        assertEquals(3, applied().size)
        assertEquals(1, account.configCalls.size)
        assertEquals(TunnelStatus.DOWN, tunnel.status.value)
        assertEquals(CORE_KEY, savedKey())
    }

    @Test
    fun aNewScreenSeesTheConnectAndCanCancelIt() = vpnTest {
        prepare(AUTO, Before.DOWN)
        val host = host()
        val first = host.screen(this)
        handshakes.gate = CompletableDeferred()
        first.connect()
        eventually { handshakes.probes > 0 }
        host.leave(first)
        settle()
        val second = host.screen(this)
        assertSame(first, second)
        assertTrue(second.state.value.working)
        second.connect()
        settle()
        assertEquals("one attempt", 1, applied().size)
        second.disconnect()
        settle()
        assertFalse(second.state.value.working)
        assertEquals(TunnelStatus.DOWN, tunnel.status.value)
        assertEquals(CORE_KEY, savedKey())
        assertEquals("the new screen still uses it", 0, closed)
        host.leave(second)
        settle()
        assertEquals(1, closed)
    }

    @Test
    fun aTapJustBeforeLeavingCounts() = vpnTest {
        prepare(AUTO, Before.NO_TUNNEL)
        handshakes.answering += a.serverPublicKey
        val reading = CompletableDeferred<Unit>()
        account.restoreGate = reading
        val host = host()
        val controller = host.screen(this)
        controller.connect() // the session is not even read yet
        host.leave(controller)
        settle()
        assertEquals(0, closed)
        reading.complete(Unit)
        eventually { closed == 1 }
        assertEquals(a.serverPublicKey, savedKey())
        assertEquals(TunnelStatus.CONNECTING, tunnel.status.value)
    }

    @Test
    fun aDisconnectJustBeforeLeavingIsFinished() = vpnTest {
        prepare(AUTO, Before.UP)
        val host = host()
        val controller = host.screen(this)
        val stopping = CompletableDeferred<Unit>()
        tunnel.downGate = stopping
        controller.disconnect()
        host.leave(controller)
        settle()
        assertEquals(0, closed)
        stopping.complete(Unit)
        eventually { closed == 1 }
        assertEquals(TunnelStatus.DOWN, tunnel.status.value)
        assertEquals(CORE_KEY, savedKey())
    }

    @Test
    fun anEndedSessionsControllerIsNotUsedAgain() = vpnTest {
        prepare(AUTO, Before.NO_TUNNEL)
        val host = host()
        val old = host.screen(this)
        handshakes.gate = CompletableDeferred()
        old.connect()
        eventually { handshakes.probes > 0 }
        account.session.value = SessionState.SignedOut
        settle()
        assertEquals(TunnelStatus.DOWN, tunnel.status.value)
        assertNull(tunnel.saved)
        val new = host.acquire()
        assertNotSame(old, new)
        host.leave(old)
        settle()
        assertEquals(1, closed)
        assertSame(new, host.acquire())
    }

    private companion object {
        const val AUTO = LocationOption.AUTO_CODE
        const val CORE_KEY = "vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg="
        val OLD_SERVER = ServerDto("us-west", "US", "Old")
        val ENDED = SubscriptionDto(false, "monthly", "2026-12-02T00:00:00Z", 3, 1)
    }
}
