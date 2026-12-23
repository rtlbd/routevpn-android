/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.RegionCode
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.appinfo.AppInfo
import java.util.Locale

/** What the subscription allows (`AccountRepository.subscription`). */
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

/** How busy a region is (`GET /vpn/servers` `load`). */
enum class ServerLoad {
    LOW, MEDIUM, HIGH;

    companion object {
        /** `low`, `medium` or `high` (any case); null for anything else. */
        fun of(value: String?): ServerLoad? = when (value?.trim()?.lowercase(Locale.ROOT)) {
            "low" -> LOW
            "medium" -> MEDIUM
            "high" -> HIGH
            else -> null
        }
    }
}

/**
 * One location: AUTO or a region from `GET /vpn/servers`. [code] is the region code sent with
 * connect; [countryCode] is ISO alpha-2 (upper case) for the name, flag and badge. [withCity] is
 * set when several regions share the country, so their names show the city.
 */
data class LocationOption(
    val code: String,
    val countryCode: String = "",
    val cities: List<String> = emptyList(),
    val withCity: Boolean = false,
    val load: ServerLoad? = null,
) {
    val isAuto: Boolean
        get() = code == AUTO_CODE

    /** The short code shown in the badge ("SG"). */
    val badge: String
        get() = countryCode.ifEmpty { code.uppercase(Locale.ROOT) }

    /** The region's cities ("New York, Newark"), or its code in capitals when the Core sent none. */
    val cityLabel: String
        get() = cities.filter { it.isNotBlank() }.joinToString(", ").ifEmpty { code.uppercase(Locale.ROOT) }

    /**
     * The first city, or null when there is none or it is named like its country (Singapore), in
     * English as the Core sends city names.
     */
    val distinctCity: String?
        get() = cities.firstOrNull()?.takeIf { it.isNotBlank() && it != countryName(countryCode, Locale.ENGLISH) }

    /** "Singapore", or "United States · New York" when [withCity]; empty for AUTO. */
    fun name(locale: Locale): String {
        if (isAuto) return ""
        val country = countryName(countryCode, locale) ?: badge
        val city = cities.firstOrNull()?.takeIf { withCity && it.isNotBlank() } ?: return country
        return "$country · $city"
    }

    companion object {
        /** Same value as [RegionCode.AUTO] and `SelectedLocationStore.AUTO`. */
        const val AUTO_CODE = RegionCode.AUTO

        /** AUTO; its name and subtitle come from string resources. */
        val AUTO = LocationOption(AUTO_CODE)

        /** [AUTO_CODE] for AUTO or anything that is not a region code; otherwise the code lower-cased. */
        fun normalize(code: String): String = RegionCode.normalize(code)

        /** A remembered region that the list does not contain (yet). */
        fun unlisted(code: String): LocationOption =
            if (code == AUTO_CODE) AUTO else LocationOption(code, code.take(2).uppercase(Locale.ROOT))

        /** The name of [countryCode] (ISO alpha-2) in [locale], or null when the platform has none. */
        fun countryName(countryCode: String, locale: Locale): String? = countryCode.takeIf { it.length == 2 }
            ?.let { Locale("", it).getDisplayCountry(locale) }
            ?.takeIf { it.isNotBlank() && !it.equals(countryCode, ignoreCase = true) }

        /** AUTO first, then the server's regions in its order (bad or repeated codes skipped). */
        fun options(locations: List<LocationDto>): List<LocationOption> {
            val seen = HashSet<String>()
            val regions = locations.filter { dto ->
                val code = normalize(dto.code)
                code != AUTO_CODE && seen.add(code)
            }
            val perCountry = regions.groupingBy { it.countryCode.uppercase(Locale.ROOT) }.eachCount()
            return listOf(AUTO) + regions.map { dto ->
                val country = dto.countryCode.uppercase(Locale.ROOT)
                LocationOption(
                    normalize(dto.code),
                    country,
                    dto.cities,
                    withCity = (perCountry[country] ?: 0) > 1,
                    load = ServerLoad.of(dto.load),
                )
            }
        }
    }
}

/** Look of the connect button and status texts. */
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
    /**
     * [subscription] and [access] come from the copy stored at the last load and have not been
     * confirmed by the Core yet in this screen (offline, or the load still running). Shown, but they
     * never stop a connect: the Core decides.
     */
    val subscriptionStored: Boolean = false,
    val locations: List<LocationOption> = listOf(LocationOption.AUTO),
    /** AUTO or a region code. */
    val selected: String = LocationOption.AUTO_CODE,
    /** Regions picked before, newest first (at most [LocationPreference.RECENT_MAX]); may include [selected]. */
    val recent: List<String> = emptyList(),
    val tunnel: TunnelStatus = TunnelStatus.DOWN,
    /** A connect is running (fetching the config, starting the tunnel). */
    val working: Boolean = false,
    /** The server of the last config fetched in this process, if known. */
    val server: ServerDto? = null,
    /** When the tunnel connected (the controller's clock), if this process saw it happen. */
    val connectedSince: Long? = null,
    /** Links and texts from `GET /app/config` (stored copy); [AppInfo.EMPTY] until known. */
    val appInfo: AppInfo = AppInfo.EMPTY,
) {
    /** Where "Renew" / "Get a plan" leads; null hides the button and the snackbar action. */
    val renewUrl: String?
        get() = appInfo.renewUrl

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

    /**
     * False when the Core said the subscription has ended or never existed. A stored copy that says
     * so ([subscriptionStored]) does not stop a connect.
     */
    val canConnect: Boolean
        get() = subscriptionStored || (access != SubscriptionAccess.EXPIRED && access != SubscriptionAccess.NONE)

    /** The selected entry; a remembered region missing from the list is shown by its code. */
    val selectedOption: LocationOption
        get() = locations.firstOrNull { it.code == selected } ?: LocationOption.unlisted(selected)

    /** While connected with AUTO selected: the region it chose, if known; otherwise null. */
    val autoServer: LocationOption?
        get() {
            val chosen = server?.takeIf { look == VpnLook.ON && selected == LocationOption.AUTO_CODE } ?: return null
            val code = LocationOption.normalize(chosen.regionCode)
            if (code == LocationOption.AUTO_CODE) return null
            val listed = locations.firstOrNull { it.code == code }
            return LocationOption(
                code = code,
                countryCode = chosen.countryCode.uppercase(Locale.ROOT),
                cities = listOfNotNull(chosen.city?.takeIf { it.isNotBlank() }).ifEmpty { listed?.cities.orEmpty() },
            )
        }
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

    /** Registering the phone answered `device_limit_reached`: open Devices with the limit hint. */
    data object OpenDevicesForLimit : VpnEffect

    /** The session ended (refresh token refused): open login. The VPN keeps running. */
    data object SessionEnded : VpnEffect

    /** `/app/config` says this version is too old. */
    data class UpdateRequired(val updateUrl: String?) : VpnEffect
}

/** `GET /app/config` rule: an update is required when `min_version_code` is above this build's. */
object UpdatePolicy {
    fun isUpdateRequired(config: AppConfigDto, versionCode: Int): Boolean = config.minVersionCode > versionCode
}
