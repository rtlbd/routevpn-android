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

    /** The session is gone: open login (and leave the VPN alone). */
    SESSION_ENDED,

    /** No connection or server trouble: offer Retry. */
    RETRY,

    /** Anything else: the message alone. */
    MESSAGE,
}

/** Maps API failures of the VPN screen to [ConnectRoute]. Plain Kotlin, JVM-tested. */
object ConnectErrorRouting {
    fun route(result: ApiResult<*>, selectedIsAuto: Boolean): ConnectRoute = when (result) {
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
            ErrorCodes.NOT_SIGNED_IN, ErrorCodes.TOKEN_EXPIRED, ErrorCodes.INVALID_TOKEN -> ConnectRoute.SESSION_ENDED
            else -> if (result.status >= 500) ConnectRoute.RETRY else ConnectRoute.MESSAGE
        }
    }

    /** The action offered next to the message for [route]. */
    fun noticeAction(route: ConnectRoute): NoticeAction = when (route) {
        ConnectRoute.SUBSCRIPTION_EXPIRED, ConnectRoute.NO_SUBSCRIPTION -> NoticeAction.RENEW
        ConnectRoute.TRY_AUTO -> NoticeAction.USE_AUTO
        ConnectRoute.RETRY -> NoticeAction.RETRY
        ConnectRoute.DEVICE_LIMIT, ConnectRoute.SESSION_ENDED, ConnectRoute.MESSAGE -> NoticeAction.NONE
    }
}
