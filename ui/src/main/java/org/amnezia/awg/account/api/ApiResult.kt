/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.api

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import java.io.IOException

/** Outcome of one API call. Screens turn [Failure.code] into a message (one place, in the UI layer). */
sealed interface ApiResult<out T> {
    data class Success<T>(val value: T) : ApiResult<T>

    /**
     * The server, or a check done on the phone before calling it ([status] 0), refused the request.
     * [code] is one of [ErrorCodes]; [message] is the server's text, for logs and as a fallback.
     */
    data class Failure(val status: Int, val code: String, val message: String?) : ApiResult<Nothing>

    /** No answer: no connection, DNS failure, timeout, TLS or certificate pin failure. */
    data class NetworkError(val cause: IOException) : ApiResult<Nothing>

    /** An answer that does not follow the contract (unparsable body, missing error envelope). */
    data class UnexpectedResponse(val status: Int?, val cause: Throwable?) : ApiResult<Nothing>
}

inline fun <T, R> ApiResult<T>.map(transform: (T) -> R): ApiResult<R> = when (this) {
    is ApiResult.Success -> ApiResult.Success(transform(value))
    is ApiResult.Failure -> this
    is ApiResult.NetworkError -> this
    is ApiResult.UnexpectedResponse -> this
}

/** Error codes of the API contract, plus the ones the app produces itself (status 0). */
object ErrorCodes {
    const val VALIDATION_ERROR = "VALIDATION_ERROR"
    const val INVALID_CREDENTIALS = "INVALID_CREDENTIALS"
    const val EMAIL_NOT_VERIFIED = "EMAIL_NOT_VERIFIED"
    const val TOKEN_EXPIRED = "TOKEN_EXPIRED"
    const val INVALID_TOKEN = "INVALID_TOKEN"
    const val EMAIL_TAKEN = "EMAIL_TAKEN"
    const val INVALID_OTP = "INVALID_OTP"
    const val OTP_EXPIRED = "OTP_EXPIRED"
    const val RATE_LIMITED = "RATE_LIMITED"
    const val INVALID_CARD = "INVALID_CARD"
    const val CARD_EXPIRED = "CARD_EXPIRED"
    const val CARD_ALREADY_USED = "CARD_ALREADY_USED"
    const val SUBSCRIPTION_EXPIRED = "SUBSCRIPTION_EXPIRED"
    const val NO_SUBSCRIPTION = "NO_SUBSCRIPTION"
    const val DEVICE_LIMIT_REACHED = "DEVICE_LIMIT_REACHED"
    const val NO_SERVER_AVAILABLE = "NO_SERVER_AVAILABLE"
    const val COUNTRY_NOT_AVAILABLE = "COUNTRY_NOT_AVAILABLE"

    /** Produced on the phone: the card number is not 16 digits or fails its check digit. */
    const val INVALID_CARD_FORMAT = "INVALID_CARD_FORMAT"

    /** Produced on the phone: the call needs a signed-in session and there is none. */
    const val NOT_SIGNED_IN = "NOT_SIGNED_IN"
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
    val body = try {
        e.response()?.errorBody()?.string()
    } catch (ignored: IOException) {
        null
    }
    val error = body?.let {
        try {
            json.decodeFromString(ErrorEnvelope.serializer(), it).error
        } catch (ignored: SerializationException) {
            null
        } catch (ignored: IllegalArgumentException) {
            null
        }
    }
    if (error != null) ApiResult.Failure(e.code(), error.code, error.message)
    else ApiResult.UnexpectedResponse(e.code(), e)
} catch (e: IOException) {
    ApiResult.NetworkError(e)
} catch (e: SerializationException) {
    ApiResult.UnexpectedResponse(null, e)
} catch (e: IllegalArgumentException) {
    // kotlinx.serialization reports some malformed bodies as IllegalArgumentException.
    ApiResult.UnexpectedResponse(null, e)
}
