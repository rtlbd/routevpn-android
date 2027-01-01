/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.api

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

// Request and response bodies of the RouteVPN Core API (`/api/v1`, see docs/api/core-api.md and
// the Core's api/openapi/openapi.yaml). Only the fields the app uses are declared: the JSON
// parser ignores the others. The Core refuses unknown fields in requests (422), so request
// classes contain exactly the documented fields, and optional ones are left out when null.
// Classes that carry tokens, card numbers, passwords or tunnel configs override toString() so
// that they never end up in a log by accident.

/** Every successful Core response is `{"data": …}`. */
@Serializable
data class Envelope<T>(val data: T)

/**
 * `GET /subscriptions/current`, whose `data` is null without a current subscription. Retrofit
 * passes a Java type to the converter, which loses Kotlin's `?` on `Envelope<T?>`, so the nullable
 * envelope needs its own class.
 */
@Serializable
data class CurrentSubscriptionEnvelope(val data: CoreSubscriptionDto? = null)

@Serializable
data class IdentifyRequest(val email: String)

@Serializable
data class IdentifyResponse(
    val exists: Boolean,
    @SerialName("email_verified") val emailVerified: Boolean = false,
)

/** `POST /auth/login` and `POST /auth/register`. */
@Serializable
data class Credentials(val email: String, val password: String) {
    override fun toString() = "Credentials"
}

/**
 * `POST /auth/login`. Accounts with two-factor authentication (staff, resellers) get
 * [mfaRequired] and no [tokens]: the app does not support them and sends them to the dashboard.
 */
@Serializable
data class LoginResult(
    @SerialName("mfa_required") val mfaRequired: Boolean,
    val tokens: TokenPairDto? = null,
) {
    override fun toString() = "LoginResult(mfa_required=$mfaRequired)"
}

/**
 * `POST /auth/verify-email/code`. The Core makes whoever confirms an address with a code the
 * account's owner: the password becomes [password], or none when it is left out (sent as absent,
 * never as null, which the Core refuses).
 */
@Serializable
data class EmailCodeRequest(val email: String, val code: String, val password: String? = null) {
    override fun toString() = "EmailCodeRequest"
}

@Serializable
data class ResendCodeRequest(val email: String, val purpose: String) {
    companion object {
        const val PURPOSE_VERIFY_EMAIL = "verify_email"
        const val PURPOSE_RESET_PASSWORD = "reset_password"
    }
}

@Serializable
data class ForgotPasswordRequest(val email: String)

/** `POST /auth/reset-password/code`. */
@Serializable
data class ResetPasswordCodeRequest(
    val email: String,
    val code: String,
    @SerialName("new_password") val newPassword: String,
) {
    override fun toString() = "ResetPasswordCodeRequest"
}

@Serializable
data class RefreshRequest(@SerialName("refresh_token") val refreshToken: String) {
    override fun toString() = "RefreshRequest"
}

/** The Core's token pair. It names no user: the app reads `GET /profile` after signing in. */
@Serializable
data class TokenPairDto(
    @SerialName("access_token") val accessToken: String,
    @SerialName("expires_in") val expiresIn: Long = 0,
    @SerialName("refresh_token") val refreshToken: String,
) {
    override fun toString() = "TokenPairDto"
}

/** `GET /profile`. [kind] is `email` or `card`. */
@Serializable
data class ProfileDto(
    val id: String,
    val kind: String,
    val email: String? = null,
    @SerialName("email_verified") val emailVerified: Boolean = false,
    @SerialName("card_last4") val cardLast4: String? = null,
    @SerialName("display_name") val displayName: String? = null,
)

/** `PATCH /profile`: only the display name. */
@Serializable
data class ProfilePatch(@SerialName("display_name") val displayName: String)

/** `POST /profile/delete`: [password] for an e-mail account, [cardCode] for a card account. */
@Serializable
data class DeleteAccountRequest(
    val password: String? = null,
    @SerialName("card_code") val cardCode: String? = null,
) {
    override fun toString() = "DeleteAccountRequest"
}

@Serializable
data class PlanRefDto(val code: String? = null, val name: String? = null)

/**
 * A subscription (`GET /subscriptions/current`, `GET /subscriptions`). [status] is `active`,
 * `suspended`, `expired` or `cancelled`. Only `/subscriptions/current` sends [devicesUsed].
 */
@Serializable
data class CoreSubscriptionDto(
    val id: String,
    val status: String,
    val plan: PlanRefDto? = null,
    @SerialName("device_limit") val deviceLimit: Int = 0,
    @SerialName("ends_at") val endsAt: String? = null,
    @SerialName("devices_used") val devicesUsed: Int? = null,
)

/** `POST /devices`. [publicKey] is the device's own WireGuard key: the Core never gets the private key. */
@Serializable
data class DeviceCreateRequest(
    val name: String,
    val platform: String,
    @SerialName("app_version") val appVersion: String? = null,
    @SerialName("public_key") val publicKey: String,
)

@Serializable
data class CoreDeviceDto(
    val id: String,
    val name: String,
    val status: String? = null,
    @SerialName("last_seen_at") val lastSeenAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    /** The device's current public key (Base64). */
    @SerialName("public_key") val publicKey: String? = null,
)

/** `GET /vpn/servers`: one region. [allowed] is false when the plan does not include it. */
@Serializable
data class VpnServerDto(
    @SerialName("region_code") val regionCode: String,
    @SerialName("country_code") val countryCode: String,
    val cities: List<String> = emptyList(),
    /** `low`, `medium` or `high`: share of the region's capacity in use. */
    val load: String? = null,
    val allowed: Boolean = true,
)

/**
 * `POST /vpn/connect`. Without [regionCode] the Core keeps the device's server or chooses one.
 * [prepare] is `true` or left out, never `false`: a Core without `features.prepare_connect`
 * refuses the field (422).
 */
@Serializable
data class ConnectRequest(
    @SerialName("device_id") val deviceId: String,
    @SerialName("region_code") val regionCode: String? = null,
    val prepare: Boolean? = null,
)

@Serializable
data class ConnectionServerDto(
    @SerialName("region_code") val regionCode: String,
    @SerialName("country_code") val countryCode: String,
    val city: String? = null,
)

/** The tunnel configuration without the private key; [text] is the configuration file. */
@Serializable
data class ClientConfigDto(val text: String) {
    override fun toString() = "ClientConfigDto"
}

/**
 * `POST /vpn/connect`, `GET /vpn/connections/{id}`. [status] is `provisioning` until the server
 * confirms the peer, then `active` (with [config]); `failed`, `revoking` and `revoked` end it.
 */
@Serializable
data class ConnectionDto(
    val id: String,
    val status: String,
    val server: ConnectionServerDto? = null,
    val config: ClientConfigDto? = null,
) {
    override fun toString() = "ConnectionDto(id=$id, status=$status)"
}

/** The device part of `POST /cards/activate` (the same fields as `POST /devices`). */
@Serializable
data class CardDeviceRequest(
    val name: String,
    val platform: String,
    @SerialName("app_version") val appVersion: String? = null,
    @SerialName("public_key") val publicKey: String,
)

/**
 * `POST /cards/activate`: sign in (or create the account) with a prepaid card. With [device] the Core
 * registers this phone in the same call; without it the card only signs in.
 */
@Serializable
data class CardActivateRequest(val code: String, val device: CardDeviceRequest? = null) {
    override fun toString() = "CardActivateRequest"
}

/**
 * [device] and [subscription] are null when a card account whose term has ended signs in again:
 * it renews with `POST /cards/redeem`, then registers the device. [device] is also null when none was
 * sent or the plan's device limit is reached.
 */
@Serializable
data class CardActivationDto(
    val tokens: TokenPairDto,
    val device: CoreDeviceDto? = null,
    val subscription: CoreSubscriptionDto? = null,
    val rebound: Boolean = false,
) {
    override fun toString() = "CardActivationDto(rebound=$rebound)"
}

@Serializable
data class CardRedeemRequest(val code: String) {
    override fun toString() = "CardRedeemRequest"
}

@Serializable
data class CardRedemptionDto(val subscription: CoreSubscriptionDto? = null)

/**
 * `GET /app/config?platform=android`. Version codes are Android `versionCode`s; 0 means not set.
 *
 * [links], [about], [login] and [home] are the app's public links, "about" texts, the login
 * screen's notice and banner, and the VPN screen's banner (`org.amnezia.awg.appinfo`).
 * They stay raw JSON here and are checked field by field by `AppInfoParser` and `LoginInfoParser`, so a malformed block
 * can never make the whole response fail (which would also skip the forced-update check). Null
 * means the Core did not send the block (a Core older than these keys).
 *
 * [pages] names the version of each written page (FAQ, privacy, terms). Unlike the blocks above, a
 * Core that does not send it has no pages, so missing reads as an empty block and only null keeps
 * the stored versions.
 *
 * [features] (optional in the contract) is read the same way by `AppFeatures`: absent, null or
 * malformed means every feature is off.
 */
@Serializable
data class AppConfigDto(
    @SerialName("min_version_code") val minVersionCode: Int = 0,
    @SerialName("latest_version_code") val latestVersionCode: Int = 0,
    @SerialName("update_url") val updateUrl: String? = null,
    val links: JsonElement? = null,
    val about: JsonElement? = null,
    val login: JsonElement? = null,
    val home: JsonElement? = null,
    val pages: JsonElement? = JsonObject(emptyMap()),
    val features: JsonElement? = null,
    val api: JsonElement? = null,
) {
    // Links and texts are public, but full responses are never logged (secure-config-storage).
    override fun toString() = "AppConfigDto(min_version_code=$minVersionCode, latest_version_code=$latestVersionCode)"
}

/**
 * `GET /devices/{id}/network`: the device's fleet network profile (ADR-0048). No private key: the
 * app adds the device's own. Every field is optional here so that one missing or malformed value
 * never fails the whole answer; `org.amnezia.awg.account.network.NetworkProfileParser` checks
 * them and drops the servers it cannot use. Also the stored shape (`NetworkProfileStore`).
 */
@Serializable
data class NetworkProfileDto(
    @SerialName("device_id") val deviceId: String? = null,
    val address: String? = null,
    @SerialName("address_v6") val addressV6: String? = null,
    val dns: List<String>? = null,
    val mtu: Int? = null,
    @SerialName("persistent_keepalive") val persistentKeepalive: Int? = null,
    @SerialName("allowed_ips") val allowedIps: List<String>? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
    val servers: List<NetworkServerDto>? = null,
) {
    // Addresses, endpoints, keys and obfuscation values never reach a log.
    override fun toString() = "NetworkProfileDto(servers=${servers?.size ?: 0})"
}

/** An optional whole number that must not fail the answer: any other JSON value reads as null. */
internal object LenientIntSerializer : KSerializer<Int?> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("LenientInt", PrimitiveKind.INT).nullable

    override fun deserialize(decoder: Decoder): Int? {
        val value = (decoder as JsonDecoder).decodeJsonElement() as? JsonPrimitive
        return value?.takeUnless { it.isString }?.intOrNull
    }

    override fun serialize(encoder: Encoder, value: Int?) {
        if (value == null) encoder.encodeNull() else encoder.encodeInt(value)
    }
}

/** One fleet server of a [NetworkProfileDto]. */
@Serializable
data class NetworkServerDto(
    @SerialName("region_code") val regionCode: String? = null,
    @SerialName("country_code") val countryCode: String? = null,
    val city: String? = null,
    val endpoint: String? = null,
    @SerialName("server_public_key") val serverPublicKey: String? = null,
    val obfuscation: List<EngineParamDto>? = null,
    @Serializable(with = LenientIntSerializer::class)
    @SerialName("auto_rank") val autoRank: Int? = null,
) {
    override fun toString() = "NetworkServerDto(region=$regionCode)"
}

/** An AmneziaWG interface parameter (`Jc`, `S1`, `H1`, `I1`, …) as a config-file key and value. */
@Serializable
data class EngineParamDto(val key: String? = null, val value: String? = null) {
    override fun toString() = "EngineParamDto(key=$key)"
}

@Serializable
data class ErrorEnvelope(val error: ErrorBody)

@Serializable
data class ErrorBody(val code: String, val message: String? = null)
