/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import android.content.Context
import androidx.annotation.StringRes
import org.amnezia.awg.R
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes

/**
 * User-facing text for RouteVPN API outcomes: the one place that maps [ErrorCodes] and
 * network failures to string resources (res/values/strings_errors.xml, translated in values-bn).
 * Engine and config errors (`BackendException`, `BadConfigException`) keep using `ErrorMessages`.
 *
 * Some codes need an action besides the message; screens handle those themselves:
 * `device_limit_reached` opens Devices, `subscription_required` offers Renew,
 * `no_server_available` suggests AUTO, `unauthenticated` / `invalid_token` / NOT_SIGNED_IN return
 * to login.
 */
object ApiErrorMessages {
    private val CODES = mapOf(
        ErrorCodes.VALIDATION_FAILED to R.string.api_error_validation,
        ErrorCodes.INVALID_REQUEST to R.string.api_error_validation,
        ErrorCodes.INVALID_CREDENTIALS to R.string.api_error_invalid_credentials,
        ErrorCodes.UNAUTHENTICATED to R.string.api_error_session_expired,
        ErrorCodes.INVALID_TOKEN to R.string.api_error_session_expired,
        ErrorCodes.INVALID_LOGIN_CODE to R.string.api_error_invalid_otp,
        ErrorCodes.ACCOUNT_SUSPENDED to R.string.api_error_account_suspended,
        ErrorCodes.FORBIDDEN to R.string.api_error_unexpected,
        ErrorCodes.NOT_FOUND to R.string.api_error_unexpected,
        ErrorCodes.CONFLICT to R.string.api_error_unexpected,
        ErrorCodes.RATE_LIMITED to R.string.api_error_rate_limited,
        ErrorCodes.INVALID_CARD to R.string.api_error_invalid_card,
        ErrorCodes.CARD_IN_USE to R.string.api_error_card_in_use,
        ErrorCodes.SUBSCRIPTION_REQUIRED to R.string.api_error_subscription_required,
        ErrorCodes.DEVICE_LIMIT_REACHED to R.string.api_error_device_limit,
        ErrorCodes.BANDWIDTH_LIMIT_REACHED to R.string.api_error_bandwidth,
        ErrorCodes.NO_SERVER_AVAILABLE to R.string.api_error_no_server,
        ErrorCodes.INVALID_CARD_FORMAT to R.string.api_error_invalid_card_format,
        ErrorCodes.NOT_SIGNED_IN to R.string.api_error_session_expired,
        ErrorCodes.TWO_FACTOR_ACCOUNT to R.string.api_error_two_factor_account,
        ErrorCodes.REGION_NOT_ALLOWED to R.string.api_error_country_not_available,
        ErrorCodes.CONNECTION_NOT_READY to R.string.api_error_connection_not_ready,
    )

    /** True if [code] has its own message (every code in [ErrorCodes] does). */
    fun isKnown(code: String): Boolean = code in CODES

    /** The message for an error [code]; unknown codes get a generic message. */
    @StringRes
    fun forCode(code: String): Int = CODES[code] ?: R.string.api_error_unexpected

    /** The message for a failed [result]. Must not be called with a success. */
    @StringRes
    fun forResult(result: ApiResult<*>): Int = when (result) {
        is ApiResult.Failure -> forCode(result.code)
        is ApiResult.NetworkError -> R.string.api_error_network
        is ApiResult.UnexpectedResponse -> R.string.api_error_unexpected
        is ApiResult.Success -> throw IllegalArgumentException("not a failure")
    }

    /**
     * Text for a failed [result]. For a code the app does not know (a newer server), the
     * server's own message is shown if it sent one.
     */
    fun message(context: Context, result: ApiResult<*>): String {
        if (result is ApiResult.Failure && !isKnown(result.code) && !result.message.isNullOrBlank()) return result.message
        return context.getString(forResult(result))
    }

    /** True for outcomes where "Retry" makes sense (no connection, timeout, server trouble). */
    fun isRetryable(result: ApiResult<*>): Boolean = when (result) {
        is ApiResult.NetworkError -> true
        is ApiResult.UnexpectedResponse -> result.status == null || result.status >= 500
        is ApiResult.Failure -> result.code == ErrorCodes.RATE_LIMITED || result.code == ErrorCodes.NO_SERVER_AVAILABLE ||
            result.code == ErrorCodes.CONNECTION_NOT_READY || result.status >= 500
        is ApiResult.Success -> false
    }
}
