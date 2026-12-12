/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Request and response bodies of the RouteVPN API, as specified in docs/api/backend-prompt.md.
// Classes that carry tokens, card numbers, passwords or tunnel configs override toString() so
// that they never end up in a log by accident.

@Serializable
data class IdentifyRequest(val email: String)

@Serializable
data class IdentifyResponse(
    val exists: Boolean,
    @SerialName("email_verified") val emailVerified: Boolean = false,
)

@Serializable
data class LoginRequest(
    val email: String,
    val password: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
) {
    override fun toString() = "LoginRequest(device_id=$deviceId)"
}

@Serializable
data class CardLoginRequest(
    @SerialName("card_number") val cardNumber: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
) {
    override fun toString() = "CardLoginRequest(device_id=$deviceId)"
}

@Serializable
data class RegisterRequest(val email: String, val password: String, val name: String) {
    override fun toString() = "RegisterRequest"
}

@Serializable
data class VerifyEmailRequest(
    val email: String,
    val code: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
) {
    override fun toString() = "VerifyEmailRequest(device_id=$deviceId)"
}

@Serializable
data class ResendOtpRequest(val email: String, val purpose: String) {
    companion object {
        const val PURPOSE_VERIFY_EMAIL = "verify_email"
        const val PURPOSE_RESET_PASSWORD = "reset_password"
    }
}

@Serializable
data class ForgotPasswordRequest(val email: String)

@Serializable
data class ResetPasswordRequest(
    val email: String,
    val code: String,
    @SerialName("new_password") val newPassword: String,
) {
    override fun toString() = "ResetPasswordRequest"
}

@Serializable
data class RefreshRequest(@SerialName("refresh_token") val refreshToken: String) {
    override fun toString() = "RefreshRequest"
}

@Serializable
data class LogoutRequest(@SerialName("refresh_token") val refreshToken: String) {
    override fun toString() = "LogoutRequest"
}

@Serializable
data class RedeemCardRequest(@SerialName("card_number") val cardNumber: String) {
    override fun toString() = "RedeemCardRequest"
}

/** Email accounts confirm with [password], card accounts with the card they were created with. */
@Serializable
data class DeleteAccountRequest(
    val password: String? = null,
    @SerialName("card_number") val cardNumber: String? = null,
) {
    override fun toString() = "DeleteAccountRequest"
}

@Serializable
data class UserDto(
    val id: String,
    val kind: String,
    val email: String? = null,
    val name: String? = null,
    @SerialName("card_last4") val cardLast4: String? = null,
)

@Serializable
data class MeDto(
    val id: String,
    val kind: String,
    val email: String? = null,
    val name: String? = null,
    @SerialName("email_verified") val emailVerified: Boolean = false,
    @SerialName("card_last4") val cardLast4: String? = null,
)

@Serializable
data class TokenPairDto(
    @SerialName("access_token") val accessToken: String,
    @SerialName("access_expires_in") val accessExpiresIn: Long,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("refresh_expires_in") val refreshExpiresIn: Long,
    val user: UserDto,
) {
    override fun toString() = "TokenPairDto(user=${user.id})"
}

@Serializable
data class SubscriptionDto(
    val active: Boolean,
    val plan: String? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
    @SerialName("device_limit") val deviceLimit: Int = 0,
    @SerialName("devices_used") val devicesUsed: Int = 0,
)

@Serializable
data class LocationDto(
    @SerialName("country_code") val countryCode: String,
    @SerialName("country_name") val countryName: String,
    @SerialName("server_count") val serverCount: Int = 0,
)

@Serializable
data class LocationsDto(val locations: List<LocationDto>)

@Serializable
data class VpnConfigRequest(
    val country: String,
    @SerialName("public_key") val publicKey: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
)

@Serializable
data class ServerDto(
    val id: String,
    @SerialName("country_code") val countryCode: String,
    val city: String? = null,
)

@Serializable
data class VpnConfigDto(val server: ServerDto, val config: String) {
    override fun toString() = "VpnConfigDto(server=${server.id})"
}

@Serializable
data class DeviceDto(
    val id: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("country_code") val countryCode: String? = null,
    @SerialName("last_config_at") val lastConfigAt: String? = null,
    val current: Boolean = false,
)

@Serializable
data class DevicesDto(val devices: List<DeviceDto>)

@Serializable
data class AppConfigDto(
    @SerialName("min_version_code") val minVersionCode: Int = 0,
    @SerialName("latest_version_code") val latestVersionCode: Int = 0,
    @SerialName("update_url") val updateUrl: String? = null,
)

@Serializable
data class ErrorEnvelope(val error: ErrorBody)

@Serializable
data class ErrorBody(val code: String, val message: String? = null)
