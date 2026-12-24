/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import org.amnezia.awg.account.api.AppConfigDto

/**
 * What the Google Play build (`googleplay`, `BuildConfig.GOOGLE_PLAY`) leaves out of the Core's
 * answers. Google Play allows an app whose plans are bought elsewhere only while nothing in it
 * leads to that purchase, and wants updates to come from Play. So every link that an admin could
 * point at a page with prices goes: Renew, Website, FAQ, privacy and terms (these three open in the
 * app once they are written in the Core) and the links of the notice and the banners. Support stays.
 *
 * [AppInfoRepository] applies it to everything it hands out, so no screen has to know the build.
 * The release build does not contain this class (R8 drops it), which the release workflow checks.
 * Plain Kotlin, JVM-tested.
 */
object GooglePlayRule {
    const val STORE_URL = "https://play.google.com/store/apps/details?id=io.routedns.awg"

    fun apply(info: AppInfo): AppInfo = info.copy(
        renewUrl = null,
        websiteUrl = null,
        faqUrl = null,
        privacyUrl = null,
        termsUrl = null,
        login = LoginInfo(info.login.notice?.copy(url = null), info.login.banner?.copy(url = null)),
        homeBanner = info.homeBanner?.copy(url = null),
    )

    /** For the version check: the same versions, the update always from Play, and no raw blocks with links. */
    fun apply(config: AppConfigDto): AppConfigDto =
        config.copy(updateUrl = STORE_URL, links = null, login = null, home = null)
}
