/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.api

// What the screens get from AccountRepository. The repository builds these from one or more Core
// responses (ApiModels.kt), so the screens do not depend on how the Core splits its endpoints.

/**
 * The account's plan as the screens show it. [active] is false when the account has no current
 * subscription; [plan] and [expiresAt] then describe the last one, or are null if there never
 * was one.
 */
data class SubscriptionDto(
    val active: Boolean,
    val plan: String? = null,
    val expiresAt: String? = null,
    val deviceLimit: Int = 0,
    val devicesUsed: Int = 0,
)

/**
 * A server region the account may use. [code] is the Core's region code (`sg`, `us-east`), sent
 * back with `POST /vpn/connect`; [countryCode] is ISO 3166 alpha-2, upper case. [load] is the
 * Core's `low`, `medium` or `high` (null when not given).
 */
data class LocationDto(
    val code: String,
    val countryCode: String,
    val cities: List<String> = emptyList(),
    val load: String? = null,
)

/** The server of a connection. */
data class ServerDto(
    val regionCode: String,
    val countryCode: String,
    val city: String? = null,
)

/** A tunnel configuration for this device, without the `PrivateKey` line. */
data class VpnConfigDto(val server: ServerDto, val config: String) {
    override fun toString() = "VpnConfigDto(server=${server.regionCode})"
}

/** A device of the account; [current] is the phone in hand. */
data class DeviceDto(
    val id: String,
    val deviceName: String,
    val lastUsedAt: String? = null,
    val current: Boolean = false,
)
