/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.api.VpnConfigDto
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.account.store.SecretUnavailableException
import org.amnezia.awg.appinfo.AppInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.ProviderException

class VpnControllerTest {
    private fun failure(code: String, status: Int = 400) = ApiResult.Failure(status, code, null)

    @Test
    fun firstStartRestoresSessionLoadsSubscriptionAndLocations() = vpnTest {
        preference.value = "de"
        start()
        assertEquals(1, account.restores)
        assertEquals(SubscriptionAccess.ACTIVE, state.access)
        assertEquals(listOf("auto", "sg", "de"), state.locations.map { it.code })
        assertEquals("de", state.selected)
        assertEquals("Germany", state.selectedOption.name(java.util.Locale.ENGLISH))
        assertNull(state.loadError)
        assertEquals(VpnLook.OFF, state.look)
        assertEquals(ConnectAction.CONNECT, state.action)
    }

    @Test
    fun connectSavesConfigWithTheDevicePrivateKey() = vpnTest {
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        assertEquals(listOf("auto"), account.configCalls)
        val saved = tunnel.saved!!
        assertEquals(keyPair.privateKey, saved.`interface`.keyPair.privateKey)
        assertEquals(1, saved.peers.size)
        assertEquals(1, tunnel.ups)
        assertEquals(VpnLook.CONNECTING, state.look)
        assertEquals(ConnectAction.CANCEL, state.action)
        assertEquals("sg", state.server?.regionCode)

        clock = 5_000
        tunnel.set(TunnelStatus.CONNECTED)
        until { it.tunnel == TunnelStatus.CONNECTED }
        assertEquals(VpnLook.ON, state.look)
        assertEquals(ConnectAction.DISCONNECT, state.action)
        assertEquals(5_000L, state.connectedSince)
        assertEquals(5_000L, memory.connectedSince)

        controller.disconnect()
        until { it.tunnel == TunnelStatus.DOWN }
        assertEquals(1, tunnel.downs)
        assertNull(state.connectedSince)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun brokenServerConfigShowsAnErrorAndNeverStartsTheTunnel() = vpnTest {
        account.vpnConfig = { ApiResult.Success(VpnConfigDto(org.amnezia.awg.account.api.ServerDto("sg", "SG"), "[Interface]\nAddress = nonsense\n")) }
        start()
        controller.connect()
        settle()
        until { !it.working }
        assertEquals(listOf<VpnNotice>(VpnNotice.BadServerConfig), notices)
        assertEquals(0, tunnel.saves)
        assertEquals(0, tunnel.ups)
        assertEquals(VpnLook.OFF, state.look)
    }

    @Test
    fun subscriptionRequiredDisablesConnectAndOffersRenew() = vpnTest {
        account.vpnConfig = { failure(ErrorCodes.SUBSCRIPTION_REQUIRED, 403) }
        start()
        // The plan ended since the screen loaded it; the reload after the refusal shows that.
        account.subscription = ApiResult.Success(SubscriptionDto(false, "monthly", "2026-01-11T00:00:00Z", 3, 0))
        controller.connect()
        until { it.access == SubscriptionAccess.EXPIRED && !it.working }
        settle()
        assertEquals(VpnLook.EXPIRED, state.look)
        assertEquals(ConnectAction.NONE, state.action)
        val notice = notices.single() as VpnNotice.Api
        assertEquals(NoticeAction.RENEW, notice.action)
        // Disabled: another tap does nothing.
        controller.connect()
        settle()
        assertEquals(1, account.configCalls.size)
    }

    @Test
    fun expiredOrMissingPlanOnOpenDisablesTheButton() = vpnTest {
        account.subscription = ApiResult.Success(SubscriptionDto(false, null, null, 0, 0))
        start()
        assertEquals(SubscriptionAccess.NONE, state.access)
        assertEquals(ConnectAction.NONE, state.action)
        assertEquals(0, tunnel.downs)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun subscriptionEndedWhileConnectedBringsTheTunnelDown() = vpnTest {
        tunnel.set(TunnelStatus.CONNECTED)
        account.subscription = ApiResult.Success(SubscriptionDto(false, "monthly", "2026-12-02T00:00:00Z", 3, 1))
        start()
        until { it.tunnel == TunnelStatus.DOWN }
        settle()
        assertEquals(SubscriptionAccess.EXPIRED, state.access)
        assertEquals(1, tunnel.downs)
        assertEquals(listOf<VpnNotice>(VpnNotice.SubscriptionEnded), notices)
        assertEquals(VpnLook.EXPIRED, state.look)
    }

    @Test
    fun deviceLimitOpensDevices() = vpnTest {
        account.vpnConfig = { failure(ErrorCodes.DEVICE_LIMIT_REACHED, 409) }
        start()
        controller.connect()
        settle()
        until { !it.working }
        assertEquals(listOf<VpnEffect>(VpnEffect.OpenDevicesForLimit), effects)
        assertEquals(0, tunnel.ups)
    }

    @Test
    fun noServerForACountrySuggestsAuto() = vpnTest {
        preference.value = "us"
        account.vpnConfig = { if (it == "us") failure(ErrorCodes.NO_SERVER_AVAILABLE, 503) else ApiResult.Success(VpnConfigDto(org.amnezia.awg.account.api.ServerDto("sg", "SG"), SERVER_CONFIG)) }
        start()
        controller.connect()
        settle()
        until { !it.working }
        assertEquals(NoticeAction.USE_AUTO, (notices.single() as VpnNotice.Api).action)
        // Choosing AUTO while down only remembers it; it does not connect by itself.
        controller.selectLocation("auto")
        settle()
        assertEquals("auto", preference.value)
        assertEquals(1, account.configCalls.size)
    }

    @Test
    fun changingLocationWhileConnectedReconnects() = vpnTest {
        tunnel.afterUp = TunnelStatus.CONNECTED
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTED && !it.working }
        controller.selectLocation("DE")
        assertEquals("de", state.selected)
        settle()
        until { !it.working }
        assertEquals("de", preference.value)
        assertEquals(listOf("auto", "de"), account.configCalls)
        assertEquals(2, tunnel.saves)
        assertEquals("de", state.server?.regionCode)
        assertEquals(TunnelStatus.CONNECTED, state.tunnel)
    }

    @Test
    fun pickedRegionsBecomeRecentAndAutoLeavesThemAlone() = vpnTest {
        preference.recentValue = listOf("sg")
        start()
        settle()
        assertEquals(listOf("sg"), state.recent)
        controller.selectLocation("DE")
        assertEquals(listOf("de", "sg"), state.recent)
        controller.selectLocation("auto")
        settle()
        assertEquals(listOf("de", "sg"), state.recent)
        assertEquals(listOf("de", "sg"), preference.recentValue)
    }

    @Test
    fun cancelWhileFetchingStopsAndNeverStartsTheTunnel() = vpnTest {
        val answer = CompletableDeferred<ApiResult<VpnConfigDto>>()
        account.vpnConfig = { answer.await() }
        start()
        controller.connect()
        until { it.working }
        assertEquals(ConnectAction.CANCEL, state.action)
        controller.disconnect()
        until { !it.working }
        settle()
        assertEquals(0, tunnel.ups)
        assertEquals(1, tunnel.downs)
        assertEquals(VpnLook.OFF, state.look)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun noInternetOnLoadShowsRetry() = vpnTest {
        account.subscription = ApiResult.NetworkError(IOException("offline"))
        start()
        assertTrue(state.loadError is ApiResult.NetworkError)
        assertEquals(SubscriptionAccess.UNKNOWN, state.access)
        // Unknown subscription still lets the user try.
        assertEquals(ConnectAction.CONNECT, state.action)
        account.subscription = ApiResult.Success(ACTIVE_SUBSCRIPTION)
        controller.retryLoad()
        until { it.loadError == null && it.access == SubscriptionAccess.ACTIVE }
    }

    @Test
    fun offlineConnectFallsBackToTheSavedConfig() = vpnTest {
        start()
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        controller.disconnect()
        until { it.tunnel == TunnelStatus.DOWN }
        account.vpnConfig = { ApiResult.NetworkError(IOException("offline")) }
        controller.connect()
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        settle()
        assertEquals(2, tunnel.ups)
        assertEquals(listOf<VpnNotice>(VpnNotice.UsedSavedConfig), notices)
    }

    @Test
    fun offlineConnectWithoutSavedConfigOffersRetry() = vpnTest {
        account.vpnConfig = { ApiResult.NetworkError(IOException("offline")) }
        start()
        controller.connect()
        settle()
        until { !it.working }
        assertEquals(NoticeAction.RETRY, (notices.single() as VpnNotice.Api).action)
        assertEquals(0, tunnel.ups)
    }

    @Test
    fun engineErrorIsReportedNotThrown() = vpnTest {
        tunnel.upError = IllegalStateException("engine refused")
        start()
        controller.connect()
        settle()
        until { !it.working }
        assertTrue(notices.single() is VpnNotice.Engine)
        assertEquals(VpnLook.OFF, state.look)
    }

    @Test
    fun keyStoreFailureIsReportedNotThrown() = vpnTest {
        keys = DeviceKeySource { throw java.security.GeneralSecurityException("keystore") }
        start()
        controller.connect()
        settle()
        until { !it.working }
        assertTrue(notices.single() is VpnNotice.Engine)
        // The key is read after the account layer has registered the phone.
        assertEquals(1, account.configCalls.size)
        assertEquals(0, tunnel.saves)
        assertEquals(0, tunnel.ups)
    }

    @Test
    fun sessionEndedOpensLoginWithoutStoppingTheVpn() = vpnTest {
        tunnel.set(TunnelStatus.CONNECTED)
        start()
        account.session.value = SessionState.SignedOut
        settle()
        assertEquals(listOf<VpnEffect>(VpnEffect.SessionEnded), effects)
        assertEquals(0, tunnel.downs)
        // Nothing else runs once the session is gone.
        controller.connect()
        settle()
        assertTrue(account.configCalls.isEmpty())
    }

    @Test
    fun refreshTokenRejectedDuringLoadOpensLogin() = vpnTest {
        // The session manager signs out when the server rejects the refresh token, then the call fails.
        account.subscription = failure(ErrorCodes.INVALID_TOKEN, 401)
        account.onSubscription = { account.session.value = SessionState.SignedOut }
        start()
        assertEquals(listOf<VpnEffect>(VpnEffect.SessionEnded), effects)
        assertEquals(0, tunnel.downs)
    }

    @Test
    fun failedRefreshWhileStillSignedInOffersRetryNotLogin() = vpnTest {
        // 401, then POST /auth/refresh answered 503: the session is kept, the call ends with its 401.
        account.subscription = failure(ErrorCodes.INVALID_TOKEN, 401)
        start()
        assertTrue(effects.none { it is VpnEffect.SessionEnded })
        assertEquals(ApiResult.UnexpectedResponse(null, null), state.loadError)

        account.vpnConfig = { failure(ErrorCodes.UNAUTHENTICATED, 401) }
        controller.connect()
        settle()
        until { !it.working }
        assertTrue(effects.none { it is VpnEffect.SessionEnded })
        assertEquals(
            listOf<VpnNotice>(VpnNotice.Api(ApiResult.UnexpectedResponse(null, null), NoticeAction.RETRY)),
            notices,
        )

        account.subscription = ApiResult.Success(ACTIVE_SUBSCRIPTION)
        controller.retryLoad()
        until { it.loadError == null && it.access == SubscriptionAccess.ACTIVE }
    }

    @Test
    fun logoutDuringConnectNeverStartsTheTunnel() = vpnTest {
        val answer = CompletableDeferred<ApiResult<VpnConfigDto>>()
        account.vpnConfig = { answer.await() }
        start()
        controller.connect()
        settle()
        assertEquals(1, account.configCalls.size)
        // Log out from the account screen while /vpn/config is still in flight.
        account.session.value = SessionState.SignedOut
        settle()
        answer.complete(ApiResult.Success(VpnConfigDto(org.amnezia.awg.account.api.ServerDto("sg", "SG"), SERVER_CONFIG)))
        settle()
        until { !it.working }
        assertEquals(listOf<VpnEffect>(VpnEffect.SessionEnded), effects)
        assertEquals(0, tunnel.saves)
        assertEquals(0, tunnel.ups)
    }

    @Test
    fun signedOutOnStartDoesNotLoad() = vpnTest {
        account.session.value = SessionState.SignedOut
        controller.onVisible()
        settle()
        assertEquals(listOf<VpnEffect>(VpnEffect.SessionEnded), effects)
        assertEquals(0, account.subscriptionCalls)
    }

    @Test
    fun updateRequiredWhenMinVersionIsAboveThisBuild() = vpnTest {
        account.appConfig = ApiResult.Success(AppConfigDto(minVersionCode = 6, latestVersionCode = 7, updateUrl = "https://example.com/app"))
        start()
        assertEquals(listOf<VpnEffect>(VpnEffect.UpdateRequired("https://example.com/app")), effects)
    }

    @Test
    fun storedLinksReachTheStateAndFollowChanges() = vpnTest {
        val links = MutableStateFlow(AppInfo(renewUrl = "https://example.com/renew"))
        appInfo = links
        start()
        assertEquals("https://example.com/renew", until { it.renewUrl != null }.renewUrl)
        links.value = AppInfo.EMPTY
        assertNull(until { it.renewUrl == null }.renewUrl)
    }

    @Test
    fun noLinksByDefault() = vpnTest {
        start()
        assertNull(state.renewUrl)
        assertEquals(AppInfo.EMPTY, state.appInfo)
    }

    @Test
    fun noUpdatePromptForTheMinimumVersion() = vpnTest {
        account.appConfig = ApiResult.Success(AppConfigDto(minVersionCode = 5, latestVersionCode = 9))
        start()
        assertTrue(effects.isEmpty())
    }

    @Test
    fun connectTappedBeforeStartIsDoneAfterStart() = vpnTest {
        controller.connect()
        controller.onVisible()
        until { !it.loading }
        until { it.tunnel == TunnelStatus.CONNECTING && !it.working }
        assertEquals(1, account.configCalls.size)
    }

    @Test
    fun reloadOnReturnIsThrottled() = vpnTest {
        start()
        assertEquals(1, account.subscriptionCalls)
        controller.onVisible()
        settle()
        assertEquals(1, account.subscriptionCalls)
        clock += VpnController.RELOAD_INTERVAL_MILLIS
        controller.onVisible()
        settle()
        assertEquals(2, account.subscriptionCalls)
    }

    @Test
    fun tunnelAlreadyConnectedAtStartHasNoKnownStartTime() = vpnTest {
        tunnel.set(TunnelStatus.CONNECTED)
        start()
        assertEquals(VpnLook.ON, state.look)
        assertNull(state.connectedSince)
        assertFalse(state.working)
    }

    @Test
    fun aSessionThatCannotBeReadNowIsTriedAgainWithoutLogin() = vpnTest {
        wall = 1_798_000_000_000L // before the plan ends
        account.session.value = SessionState.Unknown
        account.subscription = ApiResult.UnexpectedResponse(null, null)
        account.locations = ApiResult.UnexpectedResponse(null, null)
        start()
        assertEquals(ApiResult.UnexpectedResponse(null, null), state.loadError)
        assertTrue("no login screen", effects.none { it is VpnEffect.SessionEnded })

        // Retry, or coming back to the screen: now it can be read, but the Core cannot be reached.
        account.onSubscription = {
            account.session.value = SessionState.SignedIn(AccountUser("u1", AccountKind.EMAIL, "user@example.com"))
        }
        account.storedSubscription = ACTIVE_SUBSCRIPTION
        account.storedLocations = listOf(LocationDto("sg", "SG", listOf("Singapore")))
        controller.onVisible()
        until { it.subscription != null }
        settle()
        assertEquals("the stored copy, as at a normal start", ACTIVE_SUBSCRIPTION, state.subscription)
        assertNull(state.loadError)

        account.subscription = ApiResult.Success(ACTIVE_SUBSCRIPTION)
        account.locations = ApiResult.Success(account.storedLocations!!)
        controller.retryLoad()
        until { !it.subscriptionStored }
    }

    @Test
    fun aSessionThatTurnsOutToBeGoneOpensLogin() = vpnTest {
        account.session.value = SessionState.Unknown
        account.subscription = ApiResult.UnexpectedResponse(null, null)
        start()
        account.session.value = SessionState.SignedOut
        settle()
        assertEquals(1, effects.count { it is VpnEffect.SessionEnded })
    }

    @Test
    fun aDeviceKeyThatCannotBeReadNowOffersRetry() = vpnTest {
        keys = DeviceKeySource { throw SecretUnavailableException(ProviderException("Keystore busy")) }
        start()
        controller.connect()
        settle()
        until { !it.working }
        val notice = notices.single() as VpnNotice.Api
        assertEquals(NoticeAction.RETRY, notice.action)
        assertTrue(notice.result is ApiResult.UnexpectedResponse)
        assertEquals(0, tunnel.ups)
    }
}
