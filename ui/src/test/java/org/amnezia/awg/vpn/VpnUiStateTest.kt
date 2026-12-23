/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Locale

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
    fun autoServerIsTheRegionAutoChoseWhileConnected() {
        val india = LocationOption("in", "IN", listOf("Mumbai", "Delhi"), withCity = true, load = ServerLoad.LOW)
        val on = VpnUiState(
            tunnel = TunnelStatus.CONNECTED,
            locations = listOf(LocationOption.AUTO, india),
            server = ServerDto("IN", "in", "Mumbai"),
        )
        assertEquals(LocationOption("in", "IN", listOf("Mumbai")), on.autoServer)
        // No city from the Core: the region's own ones; a region no longer listed still shows.
        assertEquals(listOf("Mumbai", "Delhi"), on.copy(server = ServerDto("in", "IN")).autoServer?.cities)
        assertEquals(LocationOption("sg", "SG"), on.copy(server = ServerDto("sg", "SG", " ")).autoServer)

        assertNull(on.copy(tunnel = TunnelStatus.DOWN).autoServer)
        assertNull(on.copy(working = true).autoServer)
        assertNull(on.copy(server = null).autoServer)
        // A region the user picked is shown as picked.
        assertNull(on.copy(selected = "in").autoServer)
    }

    @Test
    fun distinctCityLeavesOutACityNamedLikeItsCountry() {
        assertEquals("Mumbai", LocationOption("in", "IN", listOf("Mumbai", "Delhi")).distinctCity)
        assertNull(LocationOption("sg", "SG", listOf("Singapore")).distinctCity)
        assertNull(LocationOption("sg", "SG", listOf(" ")).distinctCity)
        assertNull(LocationOption("sg", "SG").distinctCity)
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
                LocationDto("sg", "SG", listOf("Singapore")),
                LocationDto("DE", "de", listOf("Frankfurt")),
                LocationDto("SG", "SG", listOf("Singapore again")),
                LocationDto("auto", "XX"),
                LocationDto("us_east", "US"),
                LocationDto("us-east", "US", listOf("New York")),
                LocationDto("us-west", "US", listOf("Los Angeles")),
            ),
        )
        assertEquals(listOf("auto", "sg", "de", "us-east", "us-west"), options.map { it.code })
        assertTrue(options.first().isAuto)
        assertEquals("Singapore", options[1].name(Locale.ENGLISH))
        assertEquals("DE", options[2].badge)
        assertEquals("Germany", options[2].name(Locale.ENGLISH))
        // Two regions in one country: the city tells them apart.
        assertEquals("United States · New York", options[3].name(Locale.ENGLISH))
        assertEquals("United States · Los Angeles", options[4].name(Locale.ENGLISH))
        assertEquals("", options[0].name(Locale.ENGLISH))
    }

    @Test
    fun normalize() {
        assertEquals("de", LocationOption.normalize(" DE "))
        assertEquals("us-east", LocationOption.normalize("US-East"))
        assertEquals("auto", LocationOption.normalize("AUTO"))
        assertEquals("auto", LocationOption.normalize("D1"))
        assertEquals("auto", LocationOption.normalize("usa"))
        assertEquals("auto", LocationOption.normalize(""))
    }

    @Test
    fun selectedOptionKeepsARememberedRegionMissingFromTheList() {
        val state = VpnUiState(selected = "jp")
        assertEquals("jp", state.selectedOption.code)
        assertEquals("JP", state.selectedOption.badge)
        assertEquals("Japan", state.selectedOption.name(Locale.ENGLISH))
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

        assertEquals(ConnectRoute.SUBSCRIPTION_REQUIRED, route(ErrorCodes.SUBSCRIPTION_REQUIRED, status = 403))
        assertEquals(ConnectRoute.DEVICE_LIMIT, route(ErrorCodes.DEVICE_LIMIT_REACHED, status = 409))
        assertEquals(ConnectRoute.TRY_AUTO, route(ErrorCodes.NO_SERVER_AVAILABLE, status = 503))
        assertEquals(ConnectRoute.RETRY, route(ErrorCodes.NO_SERVER_AVAILABLE, auto = true, status = 503))
        assertEquals(ConnectRoute.TRY_AUTO, route(ErrorCodes.REGION_NOT_ALLOWED, status = 403))
        assertEquals(ConnectRoute.MESSAGE, route(ErrorCodes.REGION_NOT_ALLOWED, auto = true, status = 403))
        assertEquals(ConnectRoute.RETRY, route(ErrorCodes.CONNECTION_NOT_READY, status = 0))
        assertEquals(ConnectRoute.MESSAGE, route(ErrorCodes.BANDWIDTH_LIMIT_REACHED, status = 403))
        assertEquals(ConnectRoute.SESSION_ENDED, route(ErrorCodes.NOT_SIGNED_IN, status = 0, signedOut = true))
        assertEquals(ConnectRoute.SESSION_ENDED, route(ErrorCodes.INVALID_TOKEN, status = 401, signedOut = true))
        // A 401 while the session still exists: the refresh failed for a passing reason.
        assertEquals(ConnectRoute.RETRY, route(ErrorCodes.INVALID_TOKEN, status = 401))
        assertEquals(ConnectRoute.RETRY, route(ErrorCodes.UNAUTHENTICATED, status = 401))
        assertEquals(ConnectRoute.RETRY, route(ErrorCodes.NOT_SIGNED_IN, status = 0))
        assertEquals(ConnectRoute.RETRY, route(ErrorCodes.RATE_LIMITED, status = 429))
        assertEquals(ConnectRoute.MESSAGE, route(ErrorCodes.VALIDATION_FAILED, status = 422))
        assertEquals(ConnectRoute.RETRY, route("something_new", status = 500))
        assertEquals(ConnectRoute.RETRY, ConnectErrorRouting.route(ApiResult.NetworkError(IOException("x")), false, false))
        assertEquals(ConnectRoute.RETRY, ConnectErrorRouting.route(ApiResult.UnexpectedResponse(502, null), false, false))
        assertEquals(ConnectRoute.MESSAGE, ConnectErrorRouting.route(ApiResult.UnexpectedResponse(200, null), false, false))

        val sessionFailure = ApiResult.Failure(401, ErrorCodes.INVALID_TOKEN, null)
        assertEquals(ApiResult.UnexpectedResponse(null, null), ConnectErrorRouting.shown(sessionFailure, signedOut = false))
        assertEquals(sessionFailure, ConnectErrorRouting.shown(sessionFailure, signedOut = true))
        val other = ApiResult.Failure(403, ErrorCodes.SUBSCRIPTION_REQUIRED, null)
        assertEquals(other, ConnectErrorRouting.shown(other, signedOut = false))

        assertEquals(NoticeAction.RENEW, ConnectErrorRouting.noticeAction(ConnectRoute.SUBSCRIPTION_REQUIRED))
        assertEquals(NoticeAction.USE_AUTO, ConnectErrorRouting.noticeAction(ConnectRoute.TRY_AUTO))
        assertEquals(NoticeAction.RETRY, ConnectErrorRouting.noticeAction(ConnectRoute.RETRY))
        assertEquals(NoticeAction.NONE, ConnectErrorRouting.noticeAction(ConnectRoute.MESSAGE))
    }
}
