/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import java.security.MessageDigest
import java.util.Locale

/**
 * A card with an offer or news, set by an admin in the Core: above the version on the login screen
 * ([LoginInfo.banner]) or below the plan on the VPN screen ([AppInfo.homeBanner]). Drawn by the
 * app (`ui/BannerCard`): no download. Build it with [LoginInfoParser]. Never logged.
 */
data class AppBanner(
    val style: Style,
    val icon: Icon?,
    /** ISO 3166-1 alpha-2; set exactly when [icon] is [Icon.FLAG]. */
    val countryCode: String?,
    val title: LocalText,
    val text: LocalText?,
    val url: String? = null,
    /** Epoch seconds; null for no end. */
    val endsAt: Long? = null,
) {
    enum class Style(val key: String) { OFFER("offer"), NEWS("news") }

    enum class Icon(val key: String) { TAG("tag"), MOON("moon"), FLAG("flag") }

    /** False once it has ended: the Core drops it too, but a stored copy may be old. */
    fun isCurrent(epochMillis: Long): Boolean = endsAt.isAfter(epochMillis)

    /**
     * A hash of everything the user sees or opens, but not of [endsAt]: a banner the user closed
     * stays closed when only its end moves, and comes back when anything else changes.
     */
    val identity: String
        get() = MessageDigest.getInstance("SHA-256")
            .digest(LoginInfoParser.bannerJson(copy(endsAt = null)).toString().encodeToByteArray())
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

    override fun toString() = "AppBanner"
}

/** True while an end (epoch seconds, null for none) is still to come. */
internal fun Long?.isAfter(epochMillis: Long): Boolean = this == null || this > Math.floorDiv(epochMillis, 1000L)
