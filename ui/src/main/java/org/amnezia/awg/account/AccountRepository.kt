/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.CardLoginRequest
import org.amnezia.awg.account.api.DeleteAccountRequest
import org.amnezia.awg.account.api.DeviceDto
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.api.ForgotPasswordRequest
import org.amnezia.awg.account.api.IdentifyRequest
import org.amnezia.awg.account.api.IdentifyResponse
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.LoginRequest
import org.amnezia.awg.account.api.LogoutRequest
import org.amnezia.awg.account.api.MeDto
import org.amnezia.awg.account.api.RedeemCardRequest
import org.amnezia.awg.account.api.RegisterRequest
import org.amnezia.awg.account.api.ResendOtpRequest
import org.amnezia.awg.account.api.ResetPasswordRequest
import org.amnezia.awg.account.api.RouteApi
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.api.TokenPairDto
import org.amnezia.awg.account.api.VerifyEmailRequest
import org.amnezia.awg.account.api.VpnConfigDto
import org.amnezia.awg.account.api.VpnConfigRequest
import org.amnezia.awg.account.api.apiCall
import org.amnezia.awg.account.api.map
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionManager
import org.amnezia.awg.account.session.SessionState

/** Device id and name sent with sign-in, as the API contract asks. */
data class DeviceIdentity(val id: String, val name: String)

/** Why a one-time code is sent (`POST /auth/resend-otp`). */
enum class OtpPurpose(val wire: String) {
    VERIFY_EMAIL(ResendOtpRequest.PURPOSE_VERIFY_EMAIL),
    RESET_PASSWORD(ResendOtpRequest.PURPOSE_RESET_PASSWORD),
}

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

    /** [restore], unless this process already knows the session (signed in or out). */
    suspend fun restoreIfNeeded() {
        if (state.value is SessionState.Unknown) restore()
    }

    /** The signed-in account, or null. */
    val currentUser: AccountUser?
        get() = (state.value as? SessionState.SignedIn)?.user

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

    /** Creates an unverified email account; the server emails a 6-digit code for [verifyEmail]. */
    suspend fun register(email: String, password: String, name: String): ApiResult<Unit> =
        apiCall(json) { api.register(RegisterRequest(normalizeEmail(email), password, name.trim())) }

    /** Confirms the email with its 6-digit code and signs in. */
    suspend fun verifyEmail(email: String, code: String): ApiResult<AccountUser> {
        val device = device()
        return startSession { api.verifyEmail(VerifyEmailRequest(normalizeEmail(email), code.trim(), device.id, device.name)) }
    }

    /** Sends a new code. The server always answers success, whether or not the email exists. */
    suspend fun resendOtp(email: String, purpose: OtpPurpose): ApiResult<Unit> =
        apiCall(json) { api.resendOtp(ResendOtpRequest(normalizeEmail(email), purpose.wire)) }

    /** Emails a reset code if the account exists; always answers success. */
    suspend fun forgotPassword(email: String): ApiResult<Unit> =
        apiCall(json) { api.forgotPassword(ForgotPasswordRequest(normalizeEmail(email))) }

    /** Sets a new password with the emailed code. The server signs out every device; sign in afterwards. */
    suspend fun resetPassword(email: String, code: String, newPassword: String): ApiResult<Unit> =
        apiCall(json) { api.resetPassword(ResetPasswordRequest(normalizeEmail(email), code.trim(), newPassword)) }

    suspend fun me(): ApiResult<MeDto> = whenSignedIn { apiCall(json) { api.me() } }

    suspend fun subscription(): ApiResult<SubscriptionDto> = whenSignedIn { apiCall(json) { api.subscription() } }

    /** Adds a prepaid card's time to this account. The number is checked on the phone first, as for sign-in. */
    suspend fun redeemCard(input: String): ApiResult<SubscriptionDto> {
        val digits = CardNumber.normalize(input)
            ?: return ApiResult.Failure(0, ErrorCodes.INVALID_CARD_FORMAT, null)
        return whenSignedIn { apiCall(json) { api.redeemCard(RedeemCardRequest(digits)) } }
    }

    /**
     * Deletes the account (Google Play requirement). [confirmation] is the password for email
     * accounts and the card number the account was created with for card accounts. On success the
     * session on this device is ended; the caller then removes the tunnel and other local data.
     */
    suspend fun deleteAccount(confirmation: String): ApiResult<Unit> {
        val user = currentUser ?: return ApiResult.Failure(0, ErrorCodes.NOT_SIGNED_IN, null)
        val body = when (user.kind) {
            AccountKind.EMAIL -> DeleteAccountRequest(password = confirmation)
            AccountKind.CARD -> DeleteAccountRequest(
                cardNumber = CardNumber.normalize(confirmation)
                    ?: return ApiResult.Failure(0, ErrorCodes.INVALID_CARD_FORMAT, null),
            )
        }
        val result = apiCall(json) { api.deleteAccount(body) }
        if (result is ApiResult.Success) withContext(NonCancellable) { session.end() }
        return result
    }

    /** Countries with a working server, in the server's order. The app adds AUTO itself. */
    suspend fun locations(): ApiResult<List<LocationDto>> =
        whenSignedIn { apiCall(json) { api.locations() }.map { it.locations } }

    /**
     * Asks for a tunnel config for this device. [country] is [COUNTRY_AUTO] or an ISO alpha-2
     * code; [publicKey] is the device's WireGuard public key (Base64). The returned config has no
     * `PrivateKey`: the caller adds the device's own (see `org.amnezia.awg.vpn.RouteConfig`).
     */
    suspend fun vpnConfig(country: String, publicKey: String): ApiResult<VpnConfigDto> {
        if (state.value !is SessionState.SignedIn) return ApiResult.Failure(0, ErrorCodes.NOT_SIGNED_IN, null)
        val device = device()
        val code = if (country.equals(COUNTRY_AUTO, ignoreCase = true)) COUNTRY_AUTO else country.uppercase()
        return apiCall(json) { api.vpnConfig(VpnConfigRequest(code, publicKey, device.id, device.name)) }
    }

    suspend fun devices(): ApiResult<List<DeviceDto>> =
        whenSignedIn { apiCall(json) { api.devices() }.map { it.devices } }

    /** Removes a device and its VPN peer, freeing a slot. [id] is [DeviceDto.id], not a device_id. */
    suspend fun removeDevice(id: String): ApiResult<Unit> = whenSignedIn { apiCall(json) { api.removeDevice(id) } }

    /** Minimum and latest app version. Works signed out. */
    suspend fun appConfig(): ApiResult<AppConfigDto> = apiCall(json) { api.appConfig() }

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

    companion object {
        /** `country` value of `POST /vpn/config` that lets the server choose. */
        const val COUNTRY_AUTO = "auto"
    }
}
