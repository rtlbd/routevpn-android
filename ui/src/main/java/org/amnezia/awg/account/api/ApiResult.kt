/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.api

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.amnezia.awg.account.session.SessionRefreshException
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

/** Outcome of one API call. Screens turn [Failure.code] into a message (one place, in the UI layer). */
sealed interface ApiResult<out T> {
    data class Success<T>(val value: T) : ApiResult<T>

    /**
     * The server, or a check done on the phone before calling it ([status] 0), refused the request.
     * [code] is one of [ErrorCodes]; [message] is the server's text, for logs and as a fallback.
     */
    data class Failure(val status: Int, val code: String, val message: String?) : ApiResult<Nothing>

    /** No answer: no connection, DNS failure, timeout, TLS failure (also of a token refresh before the call). */
    data class NetworkError(val cause: IOException) : ApiResult<Nothing>

    /**
     * An answer that does not follow the contract (unparsable body, missing error envelope), or a
     * token refresh before the call that was answered without a new token ([status] null). Also when
     * the stored session or device key cannot be read now ([status] null, nothing was sent).
     */
    data class UnexpectedResponse(val status: Int?, val cause: Throwable?) : ApiResult<Nothing>
}

inline fun <T, R> ApiResult<T>.map(transform: (T) -> R): ApiResult<R> = when (this) {
    is ApiResult.Success -> ApiResult.Success(transform(value))
    is ApiResult.Failure -> this
    is ApiResult.NetworkError -> this
    is ApiResult.UnexpectedResponse -> this
}

/** Runs [next] with the value of a success; any other outcome is passed on unchanged. */
inline fun <T, R> ApiResult<T>.then(next: (T) -> ApiResult<R>): ApiResult<R> = when (this) {
    is ApiResult.Success -> next(value)
    is ApiResult.Failure -> this
    is ApiResult.NetworkError -> this
    is ApiResult.UnexpectedResponse -> this
}

/**
 * Error codes of the Core API (docs/api/core-api.md, the Core's docs/api/error-codes.md), plus the
 * ones the app produces itself (status 0).
 */
object ErrorCodes {
    const val VALIDATION_FAILED = "validation_failed"
    const val INVALID_REQUEST = "invalid_request"
    const val UNAUTHENTICATED = "unauthenticated"
    const val INVALID_CREDENTIALS = "invalid_credentials"
    const val INVALID_TOKEN = "invalid_token"
    const val INVALID_LOGIN_CODE = "invalid_login_code"
    const val ACCOUNT_SUSPENDED = "account_suspended"
    const val FORBIDDEN = "forbidden"
    const val NOT_FOUND = "not_found"
    const val CONFLICT = "conflict"
    const val RATE_LIMITED = "rate_limited"
    const val INVALID_CARD = "invalid_card"
    const val CARD_IN_USE = "card_in_use"
    const val SUBSCRIPTION_REQUIRED = "subscription_required"
    const val DEVICE_LIMIT_REACHED = "device_limit_reached"
    const val BANDWIDTH_LIMIT_REACHED = "bandwidth_limit_reached"
    const val NO_SERVER_AVAILABLE = "no_server_available"

    /** Produced on the phone: the card number is not 12 digits or fails its check digit. */
    const val INVALID_CARD_FORMAT = "app_invalid_card_format"

    /** Produced on the phone: the call needs a signed-in session and there is none. */
    const val NOT_SIGNED_IN = "app_not_signed_in"

    /**
     * Produced on the phone: the account signs in with two-factor authentication (staff or
     * reseller). The app does not support that; such accounts use the web dashboard.
     */
    const val TWO_FACTOR_ACCOUNT = "app_two_factor_account"

    /** Produced on the phone: `POST /vpn/connect` answered 403 `forbidden` (region not in the plan). */
    const val REGION_NOT_ALLOWED = "app_region_not_allowed"

    /** Produced on the phone: the server did not confirm the connection in time, or refused it. */
    const val CONNECTION_NOT_READY = "app_connection_not_ready"
}

/**
 * Runs one Retrofit call and maps every outcome to an [ApiResult]. Cancellation is rethrown.
 * Retrofit buffers error bodies, so reading one here does not block on the network.
 */
suspend fun <T> apiCall(json: Json, block: suspend () -> T): ApiResult<T> = try {
    ApiResult.Success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: HttpException) {
    failure(json, e.code(), e.response(), e)
} catch (e: SessionRefreshException) {
    // Not sent: the access token could not be renewed for now, and the user is still signed in.
    if (e.answered) ApiResult.UnexpectedResponse(null, e) else ApiResult.NetworkError(e)
} catch (e: IOException) {
    ApiResult.NetworkError(e)
} catch (e: SerializationException) {
    ApiResult.UnexpectedResponse(null, e)
} catch (e: IllegalArgumentException) {
    // kotlinx.serialization reports some malformed bodies as IllegalArgumentException.
    ApiResult.UnexpectedResponse(null, e)
}

/**
 * For calls declared to return [Response] (several success codes): a non-2xx answer becomes a
 * failure as in [apiCall]; a 2xx one is passed on for the caller to read.
 */
suspend fun <T> apiResponse(json: Json, block: suspend () -> Response<T>): ApiResult<Response<T>> =
    when (val result = apiCall(json, block)) {
        is ApiResult.Success ->
            if (result.value.isSuccessful) result
            else failure(json, result.value.code(), result.value, null)
        else -> result
    }

private fun failure(json: Json, status: Int, response: Response<*>?, cause: Throwable?): ApiResult<Nothing> {
    val error = errorBody(json, response)
    return if (error != null) ApiResult.Failure(status, error.code, error.message)
    else ApiResult.UnexpectedResponse(status, cause)
}

/** The Core's error code of a refused [response]; null when the body is not the Core's error envelope. */
internal fun errorCode(json: Json, response: Response<*>): String? = errorBody(json, response)?.code

private fun errorBody(json: Json, response: Response<*>?): ErrorBody? {
    val body = try {
        response?.errorBody()?.string()
    } catch (ignored: IOException) {
        null
    }
    return body?.let {
        try {
            json.decodeFromString(ErrorEnvelope.serializer(), it).error
        } catch (ignored: SerializationException) {
            null
        } catch (ignored: IllegalArgumentException) {
            null
        }
    }
}
