/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.Interceptor
import okio.Buffer
import org.amnezia.awg.account.MemoryNetworkProfileCache
import org.amnezia.awg.account.TestAccount
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.mock.MockBackendInterceptor
import org.amnezia.awg.account.network.NetworkProfileApi
import org.amnezia.awg.account.network.NetworkProfileRepository
import org.amnezia.awg.account.network.ProfileRefreshResult
import org.amnezia.awg.account.network.RefreshReason
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.crypto.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** The local switch against the real account stack, profile repository and the debug mock backend. */
class VpnLocalSwitchMockBackendTest {
    private class Run(scope: CoroutineScope) {
        /** Every request as "METHOD path" plus its body. */
        val requests: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
        private val mock = MockBackendInterceptor(latencyMillis = 0)
        val account = TestAccount(
            "https://mock.routevpn.invalid/",
            testInterceptor = Interceptor { chain ->
                val request = chain.request()
                val body = request.body?.let { Buffer().also(it::writeTo).readUtf8() }.orEmpty()
                requests += "${request.method} ${request.url.encodedPath.substringAfter("/api/v1/")}" to body
                mock.intercept(chain)
            },
        )
        var clock = 1_000L
        var wall = System.currentTimeMillis()
        val profiles = NetworkProfileRepository(
            fetch = NetworkProfileApi(account.api, ApiClientFactory.json)::fetch,
            cache = MemoryNetworkProfileCache(),
            deviceId = flow { emit(account.devices.get()?.id) },
            signedIn = { account.session.state.value is SessionState.SignedIn },
            localSwitching = MutableStateFlow(true),
            elapsedClock = { clock },
            wallClock = { wall },
        )
        val tunnel = FakeTunnel().apply { afterUp = TunnelStatus.CONNECTED }
        val handshakes = FakeHandshakes(tunnel) { wall }
        val preference = FakeLocationPreference("sg")
        val memory = VpnSessionMemory()
        val effects = mutableListOf<VpnEffect>()
        val controller = VpnController(
            RepositoryVpnAccountSource(account.repository, account.repository::appConfig),
            DeviceKeySource { account.keys.current()!! }, tunnel, preference, scope, versionCode = 1,
            memory = memory,
            now = { clock },
            localSwitch = ProfileLocalSwitchSource(profiles, account.keys, refused = {}),
            handshakes = handshakes,
            wallClock = { wall },
            sleep = { millis ->
                clock += millis
                wall += millis
                yield()
            },
        ).also { c -> scope.launch { c.effects.collect { effects += it } } }

        val connects: List<String>
            get() = synchronized(requests) { requests.filter { it.first == "POST vpn/connect" }.map { it.second } }

        suspend fun start() {
            assertTrue(account.repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
            controller.onVisible()
            withTimeout(10_000) { controller.state.first { !it.loading } }
            repeat(50) { yield() }
        }

        suspend fun waitFor(condition: () -> Boolean) {
            withTimeout(10_000) { while (!condition() || controller.state.value.working) delay(5) }
            repeat(50) { yield() }
        }
    }

    private fun run(block: suspend Run.() -> Unit) = runBlocking {
        val job = SupervisorJob()
        try {
            Run(CoroutineScope(coroutineContext + job)).block()
        } finally {
            job.cancel()
        }
    }

    /** The first connect goes through the Core (no profile yet); the profile is fetched after it, as the app's refresher does. */
    private suspend fun Run.connectSingaporeThroughTheCore() {
        start()
        controller.connect()
        waitFor { tunnel.saved != null }
        assertEquals(1, connects.size)
        assertTrue(connects.single().contains("\"region_code\":\"sg\""))
        assertEquals(ProfileRefreshResult.UPDATED, profiles.refresh(RefreshReason.TUNNEL_CONNECTED))
        assertEquals(listOf("sg", "in", "de", "us-west"), profiles.current()?.regions)
    }

    @Test
    fun firstConnectThroughTheCoreThenSwitchToIndiaLocally() = run {
        connectSingaporeThroughTheCore()
        val india = profiles.current()!!.serversIn("in").single()
        handshakes.answering += india.serverPublicKey

        controller.selectLocation("in")
        waitFor { controller.state.value.server?.regionCode == "in" }

        assertEquals("no POST /vpn/connect for the switch", 1, connects.size)
        val saved = tunnel.saved!!
        assertTrue(saved.`interface`.addresses.single().toString().startsWith("10.200.0."))
        assertEquals(Key.fromBase64(india.serverPublicKey), saved.peers.single().publicKey)
        assertEquals("203.0.113.3", saved.peers.single().endpoint.get().host)
        assertEquals(account.keys.current()!!.privateKey, saved.`interface`.keyPair.privateKey)
        assertEquals(ConnectPath.LOCAL, memory.switches.recent.last().path)
        assertTrue(effects.isEmpty())
    }

    @Test
    fun aSwitchNobodyAnswersEndsWithTheCoreConnectWithoutScope() = run {
        connectSingaporeThroughTheCore()
        // The forced refresh may run 5 s after the last call.
        clock += 10_000

        controller.selectLocation("in")
        waitFor { connects.size == 2 }

        val body = connects.last()
        assertTrue(body, body.contains("\"region_code\":\"in\""))
        assertFalse(body, body.contains("scope"))
        // One forced refresh between the rounds (answered 304).
        assertEquals(2, requests.count { it.first.startsWith("GET devices/") && it.first.endsWith("/network") })
        val saved = tunnel.saved!!
        assertTrue("the Core's session address, not the fleet's", saved.`interface`.addresses.any { it.toString().startsWith("10.8.0.") })
        assertEquals("in", controller.state.value.server?.regionCode)
    }

    @Test
    fun autoAfterTheFirstConnectIsLocal() = run {
        connectSingaporeThroughTheCore()
        val order = profiles.current()!!.servers.sortedBy { it.autoRank }
        handshakes.answering += order[1].serverPublicKey

        controller.selectLocation("auto")
        waitFor { tunnel.saved!!.peers.single().publicKey == Key.fromBase64(order[1].serverPublicKey) }

        assertEquals("no POST /vpn/connect for AUTO", 1, connects.size)
        assertEquals(ConnectPath.LOCAL, memory.switches.recent.last().path)
        assertEquals(1, memory.switches.recent.last().timeouts)
        assertEquals("auto", controller.state.value.selected)
        assertTrue(effects.isEmpty())
    }
}
