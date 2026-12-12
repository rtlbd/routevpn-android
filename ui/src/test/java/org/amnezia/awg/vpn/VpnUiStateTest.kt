/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class VpnUiStateTest {
    @Test
    fun lookAndActionFollowTunnelWorkAndSubscription() {
        val off = VpnUiState(loading = false, access = SubscriptionAccess.ACTIVE)
        assertEquals(VpnLook.OFF to ConnectAction.CONNECT, off.look to off.action)

        val fetching = off.copy(working = true)
        assertEquals(VpnLook.CONNECTING to ConnectAction.CANCEL, fetching.look to fetching.action)

        val handshaking = off.copy(tunnel = TunnelStatus.CONNECTING)
        assertEquals(VpnLook.CONNECTING to ConnectAction.CANCEL, handshaking.look to handshaking.action)

        val on = off.copy(tunnel = TunnelStatus.CONNECTED)
        assertEquals(VpnLook.ON to ConnectAction.DISCONNECT, on.look to on.action)

        // Reconnecting to a new location while connected shows "Connecting".
        val switching = on.copy(working = true)
        assertEquals(VpnLook.CONNECTING, switching.look)

        val expired = off.copy(access = SubscriptionAccess.EXPIRED)
        assertEquals(VpnLook.EXPIRED to ConnectAction.NONE, expired.look to expired.action)
        val none = off.copy(access = SubscriptionAccess.NONE)
        assertEquals(VpnLook.EXPIRED to ConnectAction.NONE, none.look to none.action)

        // A tunnel still up after the plan ended can be disconnected.
        val expiredButUp = expired.copy(tunnel = TunnelStatus.CONNECTED)
        assertEquals(ConnectAction.DISCONNECT, expiredButUp.action)

        // Unknown subscription (not loaded, offline): connecting is allowed.
        assertEquals(ConnectAction.CONNECT, VpnUiState().action)
    }

    @Test
    fun subscriptionAccess() {
        assertEquals(SubscriptionAccess.ACTIVE, SubscriptionAccess.of(SubscriptionDto(true, "monthly", "2027-01-11T00:00:00Z")))
        assertEquals(SubscriptionAccess.EXPIRED, SubscriptionAccess.of(SubscriptionDto(false, "monthly", "2026-12-02T00:00:00Z")))
        assertEquals(SubscriptionAccess.EXPIRED, SubscriptionAccess.of(SubscriptionDto(false, null, "2026-12-02T00:00:00Z")))
        assertEquals(SubscriptionAccess.NONE, SubscriptionAccess.of(SubscriptionDto(false, null, null)))
    }

    @Test
    fun locationOptionsStartWithAutoAndSkipBadCodes() {
        val options = LocationOption.options(
            listOf(
                LocationDto("sg", "Singapore", 3),
                LocationDto("DE", "Germany", 2),
                LocationDto("SG", "Singapore again", 1),
                LocationDto("auto", "Auto", 1),
                LocationDto("USA", "Bad code", 1),
                LocationDto("NL", "", 1),
            ),
        )
        assertEquals(listOf("auto", "SG", "DE", "NL"), options.map { it.code })
        assertTrue(options.first().isAuto)
        assertEquals("Singapore", options[1].name)
        assertEquals("NL", options[3].name)
    }

    @Test
    fun normalize() {
        assertEquals("DE", LocationOption.normalize(" de "))
        assertEquals("auto", LocationOption.normalize("AUTO"))
        assertEquals("auto", LocationOption.normalize("D1"))
        assertEquals("auto", LocationOption.normalize(""))
    }

    @Test
    fun selectedOptionKeepsARememberedCountryMissingFromTheList() {
        val state = VpnUiState(selected = "JP")
        assertEquals("JP", state.selectedOption.code)
        assertEquals("JP", state.selectedOption.name)
        assertTrue(VpnUiState().selectedOption.isAuto)
    }

    @Test
    fun updatePolicy() {
        assertTrue(UpdatePolicy.isUpdateRequired(AppConfigDto(minVersionCode = 10), 9))
        assertFalse(UpdatePolicy.isUpdateRequired(AppConfigDto(minVersionCode = 9), 9))
        assertFalse(UpdatePolicy.isUpdateRequired(AppConfigDto(), 1))
    }

    @Test
    fun errorRouting() {
        fun route(code: String, auto: Boolean = false, status: Int = 400, signedOut: Boolean = false) =
            ConnectErrorRouting.route(ApiResult.Failure(status, code, null), auto, signedOut)

        assertEquals(ConnectRoute.SUBSCRIPTION_EXPIRED, route(ErrorCodes.SUBSCRIPTION_EXPIRED, status = 402))
        assertEquals(ConnectRoute.NO_SUBSCRIPTION, route(ErrorCodes.NO_SUBSCRIPTION, status = 402))
        assertEquals(ConnectRoute.DEVICE_LIMIT, route(ErrorCodes.DEVICE_LIMIT_REACHED, status = 403))
        assertEquals(ConnectRoute.TRY_AUTO, route(ErrorCodes.NO_SERVER_AVAILABLE, status = 503))
        assertEquals(ConnectRoute.RETRY, route(ErrorCodes.NO_SERVER_AVAILABLE, auto = true, status = 503))
        assertEquals(ConnectRoute.TRY_AUTO, route(ErrorCodes.COUNTRY_NOT_AVAILABLE, status = 404))
        assertEquals(ConnectRoute.MESSAGE, route(ErrorCodes.COUNTRY_NOT_AVAILABLE, auto = true, status = 404))
        assertEquals(ConnectRoute.SESSION_ENDED, route(ErrorCodes.NOT_SIGNED_IN, status = 0, signedOut = true))
        assertEquals(ConnectRoute.SESSION_ENDED, route(ErrorCodes.INVALID_TOKEN, status = 401, signedOut = true))
        // A 401 while the session still exists: the refresh failed for a passing reason.
        assertEquals(ConnectRoute.RETRY, route(ErrorCodes.INVALID_TOKEN, status = 401))
        assertEquals(ConnectRoute.RETRY, route(ErrorCodes.TOKEN_EXPIRED, status = 401))
        assertEquals(ConnectRoute.RETRY, route(ErrorCodes.NOT_SIGNED_IN, status = 0))
        assertEquals(ConnectRoute.MESSAGE, route(ErrorCodes.RATE_LIMITED, status = 429))
        assertEquals(ConnectRoute.MESSAGE, route(ErrorCodes.VALIDATION_ERROR))
        assertEquals(ConnectRoute.RETRY, route("SOMETHING_NEW", status = 500))
        assertEquals(ConnectRoute.RETRY, ConnectErrorRouting.route(ApiResult.NetworkError(IOException("x")), false, false))
        assertEquals(ConnectRoute.RETRY, ConnectErrorRouting.route(ApiResult.UnexpectedResponse(502, null), false, false))
        assertEquals(ConnectRoute.MESSAGE, ConnectErrorRouting.route(ApiResult.UnexpectedResponse(200, null), false, false))

        val sessionFailure = ApiResult.Failure(401, ErrorCodes.INVALID_TOKEN, null)
        assertEquals(ApiResult.UnexpectedResponse(null, null), ConnectErrorRouting.shown(sessionFailure, signedOut = false))
        assertEquals(sessionFailure, ConnectErrorRouting.shown(sessionFailure, signedOut = true))
        val other = ApiResult.Failure(402, ErrorCodes.SUBSCRIPTION_EXPIRED, null)
        assertEquals(other, ConnectErrorRouting.shown(other, signedOut = false))

        assertEquals(NoticeAction.RENEW, ConnectErrorRouting.noticeAction(ConnectRoute.SUBSCRIPTION_EXPIRED))
        assertEquals(NoticeAction.RENEW, ConnectErrorRouting.noticeAction(ConnectRoute.NO_SUBSCRIPTION))
        assertEquals(NoticeAction.USE_AUTO, ConnectErrorRouting.noticeAction(ConnectRoute.TRY_AUTO))
        assertEquals(NoticeAction.RETRY, ConnectErrorRouting.noticeAction(ConnectRoute.RETRY))
        assertEquals(NoticeAction.NONE, ConnectErrorRouting.noticeAction(ConnectRoute.MESSAGE))
    }
}
