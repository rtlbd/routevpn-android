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
 * EMAIL_NOT_VERIFIED opens the code screen, DEVICE_LIMIT_REACHED opens Devices,
 * SUBSCRIPTION_EXPIRED / NO_SUBSCRIPTION offer Renew, NO_SERVER_AVAILABLE suggests AUTO,
 * TOKEN_EXPIRED / INVALID_TOKEN / NOT_SIGNED_IN return to login.
 */
object ApiErrorMessages {
    private val CODES = mapOf(
        ErrorCodes.VALIDATION_ERROR to R.string.api_error_validation,
        ErrorCodes.INVALID_CREDENTIALS to R.string.api_error_invalid_credentials,
        ErrorCodes.EMAIL_NOT_VERIFIED to R.string.api_error_email_not_verified,
        ErrorCodes.TOKEN_EXPIRED to R.string.api_error_session_expired,
        ErrorCodes.INVALID_TOKEN to R.string.api_error_session_expired,
        ErrorCodes.EMAIL_TAKEN to R.string.api_error_email_taken,
        ErrorCodes.INVALID_OTP to R.string.api_error_invalid_otp,
        ErrorCodes.OTP_EXPIRED to R.string.api_error_otp_expired,
        ErrorCodes.RATE_LIMITED to R.string.api_error_rate_limited,
        ErrorCodes.INVALID_CARD to R.string.api_error_invalid_card,
        ErrorCodes.CARD_EXPIRED to R.string.api_error_card_expired,
        ErrorCodes.CARD_ALREADY_USED to R.string.api_error_card_already_used,
        ErrorCodes.SUBSCRIPTION_EXPIRED to R.string.api_error_subscription_expired,
        ErrorCodes.NO_SUBSCRIPTION to R.string.api_error_no_subscription,
        ErrorCodes.DEVICE_LIMIT_REACHED to R.string.api_error_device_limit,
        ErrorCodes.NO_SERVER_AVAILABLE to R.string.api_error_no_server,
        ErrorCodes.COUNTRY_NOT_AVAILABLE to R.string.api_error_country_not_available,
        ErrorCodes.INVALID_CARD_FORMAT to R.string.api_error_invalid_card_format,
        ErrorCodes.NOT_SIGNED_IN to R.string.api_error_session_expired,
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
        is ApiResult.Failure -> result.code == ErrorCodes.RATE_LIMITED || result.code == ErrorCodes.NO_SERVER_AVAILABLE
        is ApiResult.Success -> false
    }
}
