/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.AccountRepository
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto

/** What the subscription allows, from `GET /subscription`. */
enum class SubscriptionAccess {
    /** Not loaded (yet). Connecting is allowed; the server decides. */
    UNKNOWN,
    ACTIVE,

    /** There was a plan and it has ended. */
    EXPIRED,

    /** The account never had a plan. */
    NONE;

    companion object {
        fun of(dto: SubscriptionDto): SubscriptionAccess = when {
            dto.active -> ACTIVE
            dto.plan.isNullOrBlank() && dto.expiresAt.isNullOrBlank() -> NONE
            else -> EXPIRED
        }
    }
}

/** One entry of the location dropdown: AUTO or a country from `GET /locations`. */
data class LocationOption(val code: String, val name: String, val serverCount: Int) {
    val isAuto: Boolean
        get() = code == AUTO_CODE

    companion object {
        /** Same value as the API's `country: "auto"` and `SelectedLocationStore.AUTO`. */
        const val AUTO_CODE = AccountRepository.COUNTRY_AUTO

        /** AUTO; its name and subtitle come from string resources. */
        val AUTO = LocationOption(AUTO_CODE, "", 0)

        /** [AUTO_CODE] for AUTO or anything that is not a two-letter code; otherwise the code upper-cased. */
        fun normalize(code: String): String {
            val trimmed = code.trim()
            return if (trimmed.length == 2 && trimmed.all { it in 'a'..'z' || it in 'A'..'Z' }) trimmed.uppercase() else AUTO_CODE
        }

        /** AUTO first, then the server's countries in its order (bad or repeated codes skipped). */
        fun options(locations: List<LocationDto>): List<LocationOption> {
            val seen = HashSet<String>()
            val countries = locations.mapNotNull { dto ->
                val code = normalize(dto.countryCode)
                if (code == AUTO_CODE || !seen.add(code)) null
                else LocationOption(code, dto.countryName.ifBlank { code }, dto.serverCount)
            }
            return listOf(AUTO) + countries
        }
    }
}

/** Look of the connect button and status texts (Vpn.dc.html `status`). */
enum class VpnLook { OFF, CONNECTING, ON, EXPIRED }

/** What tapping the round button does. */
enum class ConnectAction { CONNECT, CANCEL, DISCONNECT, NONE }

/** Everything the VPN screen draws. Immutable; built by [VpnController]. */
data class VpnUiState(
    /** First load of subscription and locations still running (nothing to show yet). */
    val loading: Boolean = true,
    /** The last load failed (shown with Retry); null when it worked. */
    val loadError: ApiResult<*>? = null,
    val access: SubscriptionAccess = SubscriptionAccess.UNKNOWN,
    val subscription: SubscriptionDto? = null,
    val locations: List<LocationOption> = listOf(LocationOption.AUTO),
    /** AUTO or a two-letter code. */
    val selected: String = LocationOption.AUTO_CODE,
    val tunnel: TunnelStatus = TunnelStatus.DOWN,
    /** A connect is running (fetching the config, starting the tunnel). */
    val working: Boolean = false,
    /** The server of the last config fetched in this process, if known. */
    val server: ServerDto? = null,
    /** When the tunnel connected (the controller's clock), if this process saw it happen. */
    val connectedSince: Long? = null,
) {
    val look: VpnLook
        get() = when {
            working || tunnel == TunnelStatus.CONNECTING -> VpnLook.CONNECTING
            tunnel == TunnelStatus.CONNECTED -> VpnLook.ON
            !canConnect -> VpnLook.EXPIRED
            else -> VpnLook.OFF
        }

    val action: ConnectAction
        get() = when (look) {
            VpnLook.OFF -> ConnectAction.CONNECT
            VpnLook.CONNECTING -> ConnectAction.CANCEL
            VpnLook.ON -> ConnectAction.DISCONNECT
            VpnLook.EXPIRED -> ConnectAction.NONE
        }

    /** False when the subscription is known to have ended or never existed. */
    val canConnect: Boolean
        get() = access != SubscriptionAccess.EXPIRED && access != SubscriptionAccess.NONE

    /** The selected entry; a remembered country missing from the list keeps its code as name. */
    val selectedOption: LocationOption
        get() = locations.firstOrNull { it.code == selected }
            ?: if (selected == LocationOption.AUTO_CODE) LocationOption.AUTO else LocationOption(selected, selected, 0)
}

/** Extra action offered with a [VpnNotice.Api] message. */
enum class NoticeAction { NONE, RENEW, USE_AUTO, RETRY }

/** A message for the user (shown once, e.g. in a snackbar). */
sealed interface VpnNotice {
    /** An API failure; text from `ApiErrorMessages`. */
    data class Api(val result: ApiResult<*>, val action: NoticeAction = NoticeAction.NONE) : VpnNotice

    /** The server's config could not be parsed. */
    data object BadServerConfig : VpnNotice

    /** The engine or the tunnel store failed; text from `ErrorMessages[error]`. */
    data class Engine(val error: Throwable) : VpnNotice

    /** The subscription has ended, so the running tunnel was brought down. */
    data object SubscriptionEnded : VpnNotice

    /** The RouteVPN API could not be reached; the last saved config was used instead. */
    data object UsedSavedConfig : VpnNotice

    /** The user did not allow the VPN connection. */
    data object ConsentDenied : VpnNotice

    /** Bringing the tunnel down failed. */
    data object DisconnectFailed : VpnNotice
}

/** One-shot things for the screen to do. */
sealed interface VpnEffect {
    data class Notice(val notice: VpnNotice) : VpnEffect

    /** `/vpn/config` answered DEVICE_LIMIT_REACHED: open Devices with the limit hint. */
    data object OpenDevicesForLimit : VpnEffect

    /** The session ended (refresh token refused): open login. The VPN keeps running. */
    data object SessionEnded : VpnEffect

    /** `/app/config` says this version is too old. */
    data class UpdateRequired(val updateUrl: String?) : VpnEffect
}

/** `/app/config` rule: an update is required when `min_version_code` is above this build's. */
object UpdatePolicy {
    fun isUpdateRequired(config: AppConfigDto, versionCode: Int): Boolean = config.minVersionCode > versionCode
}
