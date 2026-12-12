/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.CardLoginRequest
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.api.IdentifyRequest
import org.amnezia.awg.account.api.IdentifyResponse
import org.amnezia.awg.account.api.LoginRequest
import org.amnezia.awg.account.api.LogoutRequest
import org.amnezia.awg.account.api.RouteApi
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.api.TokenPairDto
import org.amnezia.awg.account.api.apiCall
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionManager
import org.amnezia.awg.account.session.SessionState

/** Device id and name sent with sign-in, as the API contract asks. */
data class DeviceIdentity(val id: String, val name: String)

/**
 * Sign-in, sign-out and account data. Plain Kotlin: no Android types, JVM-testable.
 * Callers run on any dispatcher; network calls suspend on OkHttp's threads.
 *
 * Signing out does not touch the tunnel: the caller brings the tunnel down first through
 * `TunnelManager` (vpn-lifecycle rules), then calls [signOut].
 */
class AccountRepository(
    private val api: RouteApi,
    private val session: SessionManager,
    private val device: suspend () -> DeviceIdentity,
    private val json: Json,
) {
    val state: StateFlow<SessionState> = session.state

    /** Reads the stored session; call once at start-up. */
    suspend fun restore() = session.restore()

    /** First login step for an email: does it have an account, and is it verified? */
    suspend fun identify(email: String): ApiResult<IdentifyResponse> =
        apiCall(json) { api.identify(IdentifyRequest(normalizeEmail(email))) }

    suspend fun signIn(email: String, password: String): ApiResult<AccountUser> {
        val device = device()
        return startSession { api.login(LoginRequest(normalizeEmail(email), password, device.id, device.name)) }
    }

    /**
     * Signs in with a prepaid card. [input] may contain spaces or dashes. A number that is not
     * 16 digits or fails its check digit is refused here, without calling the server.
     */
    suspend fun signInWithCard(input: String): ApiResult<AccountUser> {
        val digits = CardNumber.normalize(input)
            ?: return ApiResult.Failure(0, ErrorCodes.INVALID_CARD_FORMAT, null)
        val device = device()
        return startSession { api.loginWithCard(CardLoginRequest(digits, device.id, device.name)) }
    }

    suspend fun subscription(): ApiResult<SubscriptionDto> = whenSignedIn { apiCall(json) { api.subscription() } }

    /**
     * Ends the session: tells the server (best effort, so it revokes the token and removes this
     * device's peer), then forgets everything stored on the device even if the server call failed.
     */
    suspend fun signOut() {
        val refreshToken = session.refreshToken()
        withContext(NonCancellable) {
            if (refreshToken != null) apiCall(json) { api.logout(LogoutRequest(refreshToken)) }
            session.end()
        }
    }

    private suspend fun startSession(call: suspend () -> TokenPairDto): ApiResult<AccountUser> =
        when (val result = apiCall(json, call)) {
            is ApiResult.Success -> ApiResult.Success(session.start(result.value))
            is ApiResult.Failure -> result
            is ApiResult.NetworkError -> result
            is ApiResult.UnexpectedResponse -> result
        }

    private inline fun <T> whenSignedIn(block: () -> ApiResult<T>): ApiResult<T> =
        if (state.value is SessionState.SignedIn) block()
        else ApiResult.Failure(0, ErrorCodes.NOT_SIGNED_IN, null)

    private fun normalizeEmail(email: String) = email.trim().lowercase()
}
