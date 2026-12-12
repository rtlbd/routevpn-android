/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes

/** What the VPN screen does with a failed API call (besides showing its message). */
enum class ConnectRoute {
    /** SUBSCRIPTION_EXPIRED: show the expired card and offer Renew. */
    SUBSCRIPTION_EXPIRED,

    /** NO_SUBSCRIPTION: show the "no plan" card and offer Renew. */
    NO_SUBSCRIPTION,

    /** DEVICE_LIMIT_REACHED: open Devices. */
    DEVICE_LIMIT,

    /** NO_SERVER_AVAILABLE / COUNTRY_NOT_AVAILABLE for a country: suggest AUTO. */
    TRY_AUTO,

    /**
     * The session is gone (the session manager signed out: the server rejected the refresh
     * token): open login (and leave the VPN alone).
     */
    SESSION_ENDED,

    /** No connection or server trouble: offer Retry. */
    RETRY,

    /** Anything else: the message alone. */
    MESSAGE,
}

/** Maps API failures of the VPN screen to [ConnectRoute]. Plain Kotlin, JVM-tested. */
object ConnectErrorRouting {
    private val SESSION_CODES = setOf(ErrorCodes.NOT_SIGNED_IN, ErrorCodes.TOKEN_EXPIRED, ErrorCodes.INVALID_TOKEN)

    /**
     * [signedOut] is whether the session manager has ended the session (`SessionState.SignedOut`).
     * Only that means the session is over: a 401 while the session still exists means the token
     * refresh failed for a passing reason (no connection, 5xx, 429), so it is a Retry.
     */
    fun route(result: ApiResult<*>, selectedIsAuto: Boolean, signedOut: Boolean): ConnectRoute = when (result) {
        is ApiResult.Success -> throw IllegalArgumentException("not a failure")
        is ApiResult.NetworkError -> ConnectRoute.RETRY
        is ApiResult.UnexpectedResponse ->
            if (result.status == null || result.status >= 500) ConnectRoute.RETRY else ConnectRoute.MESSAGE
        is ApiResult.Failure -> when (result.code) {
            ErrorCodes.SUBSCRIPTION_EXPIRED -> ConnectRoute.SUBSCRIPTION_EXPIRED
            ErrorCodes.NO_SUBSCRIPTION -> ConnectRoute.NO_SUBSCRIPTION
            ErrorCodes.DEVICE_LIMIT_REACHED -> ConnectRoute.DEVICE_LIMIT
            ErrorCodes.NO_SERVER_AVAILABLE -> if (selectedIsAuto) ConnectRoute.RETRY else ConnectRoute.TRY_AUTO
            ErrorCodes.COUNTRY_NOT_AVAILABLE -> if (selectedIsAuto) ConnectRoute.MESSAGE else ConnectRoute.TRY_AUTO
            in SESSION_CODES -> if (signedOut) ConnectRoute.SESSION_ENDED else ConnectRoute.RETRY
            else -> if (result.status >= 500) ConnectRoute.RETRY else ConnectRoute.MESSAGE
        }
    }

    /**
     * The failure to show for [result]: a session code while the session still exists (a refresh
     * that failed for a passing reason) is shown as a generic error with Retry, not as
     * "session ended", because the user stays signed in.
     */
    fun shown(result: ApiResult<*>, signedOut: Boolean): ApiResult<*> =
        if (!signedOut && result is ApiResult.Failure && result.code in SESSION_CODES) {
            ApiResult.UnexpectedResponse(null, null)
        } else {
            result
        }

    /** The action offered next to the message for [route]. */
    fun noticeAction(route: ConnectRoute): NoticeAction = when (route) {
        ConnectRoute.SUBSCRIPTION_EXPIRED, ConnectRoute.NO_SUBSCRIPTION -> NoticeAction.RENEW
        ConnectRoute.TRY_AUTO -> NoticeAction.USE_AUTO
        ConnectRoute.RETRY -> NoticeAction.RETRY
        ConnectRoute.DEVICE_LIMIT, ConnectRoute.SESSION_ENDED, ConnectRoute.MESSAGE -> NoticeAction.NONE
    }
}
