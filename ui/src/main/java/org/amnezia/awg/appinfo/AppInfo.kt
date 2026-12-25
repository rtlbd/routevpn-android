/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import org.amnezia.awg.pages.AppPage
import java.util.Locale

/** The public links the Core can send in `GET /app/config` `links` (the JSON key is [key]). */
enum class AppLink(val key: String) {
    RENEW("renew"),
    SUPPORT("support"),
    FAQ("faq"),
    PRIVACY("privacy"),
    TERMS("terms"),
    WEBSITE("website"),
}

/**
 * The app's links and "about" texts, what the login screen shows ([login]) and the VPN screen's
 * banner ([homeBanner]), and which pages are written ([pages]: their versions), from
 * `GET /app/config` (`links`, `about`, `login`, `home`, `pages`), set by an admin in the Core. Public, non-secret values, but never logged (see [toString]).
 *
 * Every other field is null when unset, and only ever holds a value that passed [AppInfoParser]'s
 * rules (the Core's): links are trimmed absolute `https://` URLs in printable ASCII with a host and
 * no user info (at most [AppInfoParser.MAX_URL_BYTES] bytes, see [LinkRule]); texts are trimmed single lines without control characters
 * ([AppInfoParser.MAX_TAGLINE_CODE_POINTS] / [AppInfoParser.MAX_COMPANY_CODE_POINTS] code points).
 * Build instances with [AppInfoParser]; the constructor does not check anything.
 */
data class AppInfo(
    val renewUrl: String? = null,
    val supportUrl: String? = null,
    val faqUrl: String? = null,
    val privacyUrl: String? = null,
    val termsUrl: String? = null,
    val websiteUrl: String? = null,
    val taglineEn: String? = null,
    val taglineBn: String? = null,
    val company: String? = null,
    val login: LoginInfo = LoginInfo.EMPTY,
    val homeBanner: AppBanner? = null,
    val pages: Map<AppPage, Long> = emptyMap(),
) {
    /** The URL of [link], or null when the Core has none (the screen then hides that entry). */
    fun url(link: AppLink): String? = when (link) {
        AppLink.RENEW -> renewUrl
        AppLink.SUPPORT -> supportUrl
        AppLink.FAQ -> faqUrl
        AppLink.PRIVACY -> privacyUrl
        AppLink.TERMS -> termsUrl
        AppLink.WEBSITE -> websiteUrl
    }

    /** The links that are set, in [AppLink] order. */
    val links: List<AppLink>
        get() = AppLink.entries.filter { url(it) != null }

    /**
     * The tagline for [locale]: Bengali for a Bengali locale, falling back to English; English for
     * every other locale. Null when there is none to show.
     */
    fun tagline(locale: Locale): String? =
        if (locale.language == BENGALI) taglineBn ?: taglineEn else taglineEn

    /** Names the fields that are set, never their values (no links or texts in logs). */
    override fun toString(): String {
        val set = listOfNotNull(
            "renewUrl".takeIf { renewUrl != null },
            "supportUrl".takeIf { supportUrl != null },
            "faqUrl".takeIf { faqUrl != null },
            "privacyUrl".takeIf { privacyUrl != null },
            "termsUrl".takeIf { termsUrl != null },
            "websiteUrl".takeIf { websiteUrl != null },
            "taglineEn".takeIf { taglineEn != null },
            "taglineBn".takeIf { taglineBn != null },
            "company".takeIf { company != null },
            "notice".takeIf { login.notice != null },
            "banner".takeIf { login.banner != null },
            "homeBanner".takeIf { homeBanner != null },
            "pages".takeIf { pages.isNotEmpty() },
        )
        return "AppInfo(set=$set)"
    }

    companion object {
        /** Nothing set: what the app shows before the first answer from a Core that sends these keys. */
        val EMPTY = AppInfo()

        private const val BENGALI = "bn"
    }
}
