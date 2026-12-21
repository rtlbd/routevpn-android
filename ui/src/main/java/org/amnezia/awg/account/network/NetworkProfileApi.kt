/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

import kotlinx.serialization.json.Json
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.Envelope
import org.amnezia.awg.account.api.NetworkProfileDto
import org.amnezia.awg.account.api.RouteApi
import org.amnezia.awg.account.api.apiCall
import retrofit2.Response
import java.io.IOException

/** What one `GET /devices/{id}/network` answered. */
sealed interface NetworkProfileAnswer {
    /** `200`: the checked profile, its `ETag`, and how many servers were dropped by the checks. */
    data class Fresh(val profile: NetworkProfile, val etag: String?, val droppedServers: Int) : NetworkProfileAnswer

    /** `304`: the stored profile is still current. */
    data object NotModified : NetworkProfileAnswer

    /** `404`: no profile now (fleet off or excluding the account, no fleet address yet, …). A normal outcome. */
    data object NotAvailable : NetworkProfileAnswer

    /** `401` after `SessionManager` already tried to refresh the session. */
    data object Unauthenticated : NetworkProfileAnswer

    /** `429` or `503`: no request before [retryAfterMillis] (from `Retry-After`, or null when missing). */
    data class RetryLater(val status: Int, val retryAfterMillis: Long?) : NetworkProfileAnswer

    /** No answer (offline, DNS, timeout, TLS). */
    data class NetworkError(val cause: IOException) : NetworkProfileAnswer

    /** Anything else: `400`, another status, a body that is not a usable profile for this device. */
    data class Failed(val status: Int?) : NetworkProfileAnswer
}

/**
 * The network profile call: sends the stored `ETag` in `If-None-Match` and turns the answer into a
 * [NetworkProfileAnswer]. The access token and the refresh on `401` come from `SessionManager`, as
 * for every account call. Never logs anything of the answer.
 */
class NetworkProfileApi(private val api: RouteApi, private val json: Json) {
    suspend fun fetch(deviceId: String, etag: String?): NetworkProfileAnswer =
        when (val result = apiCall(json) { api.deviceNetwork(deviceId, etag) }) {
            is ApiResult.Success -> answer(result.value, deviceId)
            is ApiResult.NetworkError -> NetworkProfileAnswer.NetworkError(result.cause)
            is ApiResult.Failure -> NetworkProfileAnswer.Failed(result.status)
            is ApiResult.UnexpectedResponse -> NetworkProfileAnswer.Failed(result.status)
        }

    private fun answer(response: Response<Envelope<NetworkProfileDto>>, deviceId: String): NetworkProfileAnswer =
        when (val status = response.code()) {
            200 -> {
                val dto = response.body()?.data
                val profile = dto?.let(NetworkProfileParser::parse)
                if (dto == null || profile == null || !profile.deviceId.equals(deviceId, ignoreCase = true)) {
                    NetworkProfileAnswer.Failed(status)
                } else {
                    val etag = response.headers()[ETAG]?.trim()?.takeIf(NetworkProfileStore::isEtag)
                    NetworkProfileAnswer.Fresh(profile, etag, dto.servers.orEmpty().size - profile.servers.size)
                }
            }
            304 -> NetworkProfileAnswer.NotModified
            401 -> NetworkProfileAnswer.Unauthenticated
            404 -> NetworkProfileAnswer.NotAvailable
            429, 503 -> NetworkProfileAnswer.RetryLater(status, retryAfterMillis(response.headers()[RETRY_AFTER]))
            else -> NetworkProfileAnswer.Failed(status)
        }

    companion object {
        private const val ETAG = "ETag"
        private const val RETRY_AFTER = "Retry-After"

        /** `Retry-After` in seconds (the Core sends a number), as milliseconds; null when missing or not a number. */
        fun retryAfterMillis(value: String?): Long? {
            val text = value?.trim()?.takeIf { it.isNotEmpty() && it.length <= 9 && it.all { c -> c in '0'..'9' } } ?: return null
            return text.toLong() * 1000L
        }
    }
}
