/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import java.util.Locale

/** A one-line text per language the app ships; at least one of them is set. */
data class LocalText(val en: String?, val bn: String?) {
    /** Bengali for a Bengali locale, else English; the other language when that one is not set. */
    fun get(locale: Locale): String? = if (locale.language == "bn") bn ?: en else en ?: bn
}

/** One line at the top of the login screen (maintenance, an outage). */
data class LoginNotice(val text: LocalText, val url: String? = null, val endsAt: Long? = null)

/**
 * What the login screen shows besides the form: `GET /app/config` `login`, set by an admin in the
 * Core. Null for nothing. Ends are in epoch seconds; null for no end. Build it with
 * [LoginInfoParser]; the constructors do not check anything. Never logged (see [toString]).
 */
data class LoginInfo(val notice: LoginNotice? = null, val banner: AppBanner? = null) {
    /** This without what has ended: the Core drops it too, but a stored copy may be old. */
    fun at(epochMillis: Long): LoginInfo = LoginInfo(
        notice = notice?.takeIf { it.endsAt.isAfter(epochMillis) },
        banner = banner?.takeIf { it.isCurrent(epochMillis) },
    )

    override fun toString() = "LoginInfo(notice=${notice != null}, banner=${banner != null})"

    companion object {
        val EMPTY = LoginInfo()
    }
}
