/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.amnezia.awg.account.TestAccount
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.mock.MockBackendInterceptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The VPN screen logic against the real account stack and the debug mock backend. */
class VpnMockBackendTest {
    private class Run(scope: CoroutineScope, email: String) {
        val account = TestAccount("https://mock.routevpn.invalid/", testInterceptor = MockBackendInterceptor(latencyMillis = 0))
        val email = email
        val tunnel = FakeTunnel()
        val preference = FakeLocationPreference()
        val effects = mutableListOf<VpnEffect>()
        // The raw call, on purpose: this test covers the VPN flow, not AppInfoRepository's sharing.
        val controller = VpnController(
            RepositoryVpnAccountSource(account.repository, account.repository::appConfig),
            DeviceKeySource { account.keys.current()!! }, tunnel, preference, scope, versionCode = 1,
        ).also { c -> scope.launch { c.effects.collect { effects += it } } }

        suspend fun start() {
            assertTrue(account.repository.signIn(email, "password123") is ApiResult.Success)
            controller.onVisible()
            withTimeout(10_000) { controller.state.first { !it.loading } }
            repeat(50) { yield() }
        }

        suspend fun connectAndWait() {
            controller.connect()
            // Wait for the outcome, not for the working=true/false transition: with the mock
            // answering instantly, StateFlow can conflate that transition away.
            withTimeout(10_000) {
                while (controller.state.value.working || (tunnel.saved == null && effects.isEmpty())) delay(10)
            }
            repeat(50) { yield() }
        }
    }

    private fun run(email: String, block: suspend Run.() -> Unit) = runBlocking {
        val job = SupervisorJob()
        try {
            Run(CoroutineScope(coroutineContext + job), email).block()
        } finally {
            job.cancel()
        }
    }

    @Test
    fun activeAccountRegistersThePhoneAndConnectsWithItsOwnPrivateKey() = run("rahim@example.com") {
        start()
        assertEquals(SubscriptionAccess.ACTIVE, controller.state.value.access)
        // nl is not in the plan (allowed: false), so it is not offered.
        assertEquals(listOf("auto", "sg", "in", "de", "us", "us-west"), controller.state.value.locations.map { it.code })
        connectAndWait()
        val config = tunnel.saved!!
        val registered = account.devices.get()!!
        assertEquals(account.keys.current()!!.publicKey.toBase64(), registered.publicKey)
        assertEquals(account.keys.current()!!.privateKey, config.`interface`.keyPair.privateKey)
        val endpoint = config.peers.single().endpoint.get()
        assertEquals("203.0.113.1", endpoint.host)
        assertEquals(51820, endpoint.port)
        assertEquals("sg", controller.state.value.server?.regionCode)
        assertEquals(TunnelStatus.CONNECTING, controller.state.value.tunnel)
        assertTrue(effects.isEmpty())
    }

    @Test
    fun usAnswersNoServerAndSuggestsAuto() = run("rahim@example.com") {
        start()
        controller.selectLocation("us")
        connectAndWait()
        val notice = (effects.single() as VpnEffect.Notice).notice as VpnNotice.Api
        assertEquals(NoticeAction.USE_AUTO, notice.action)
        assertEquals(ErrorCodes.NO_SERVER_AVAILABLE, (notice.result as ApiResult.Failure).code)
    }

    @Test
    fun expiredAccountIsDisabledOnOpen() = run("expired@example.com") {
        start()
        assertEquals(SubscriptionAccess.EXPIRED, controller.state.value.access)
        assertEquals(ConnectAction.NONE, controller.state.value.action)
    }
}
