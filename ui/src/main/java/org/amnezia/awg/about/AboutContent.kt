/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.about

import org.amnezia.awg.appinfo.AppInfo
import java.util.Locale

/**
 * What the About screen shows, from the server's `about` block and links (`AppInfo`). Plain
 * Kotlin, JVM-tested; the activity turns it into views.
 *
 * @property tagline Bengali when the app runs in Bengali and the server has one, else English;
 *   null hides the line.
 * @property websiteUrl null hides the Website row.
 * @property company for "© <year> <company>"; the server's, else the built-in default.
 */
data class AboutContent(val tagline: String?, val websiteUrl: String?, val company: String) {
    companion object {
        /** [locale] is the app's language; [defaultCompany] is used when the server sends none. */
        fun of(info: AppInfo, locale: Locale, defaultCompany: String): AboutContent = AboutContent(
            tagline = info.tagline(locale),
            websiteUrl = info.websiteUrl,
            company = info.company ?: defaultCompany,
        )
    }
}
