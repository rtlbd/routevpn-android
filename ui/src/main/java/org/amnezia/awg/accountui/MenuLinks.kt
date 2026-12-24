/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import org.amnezia.awg.appinfo.AppInfo
import org.amnezia.awg.pages.AppPage
import org.amnezia.awg.pages.PageTarget

/**
 * Which entries the menu shows and where they lead, from the server's links and pages (`AppInfo`).
 * FAQ, privacy and terms open in the app when they are written in the Core, else their link opens
 * in the browser ([PageTarget]); an entry with neither is hidden. The HELP section only shows with
 * at least one of FAQ and Support. The ABOUT section always shows (About RouteVPN needs no link).
 * Plain Kotlin, JVM-tested.
 */
data class MenuLinks(
    /** "Renew or change plan" / "Get a plan" on the plan card. */
    val renew: Boolean,
    val faq: PageTarget?,
    val support: Boolean,
    val privacy: PageTarget?,
    val terms: PageTarget?,
) {
    val helpSection: Boolean
        get() = faq != null || support

    companion object {
        fun of(info: AppInfo): MenuLinks = MenuLinks(
            renew = info.renewUrl != null,
            faq = PageTarget.of(info, AppPage.FAQ),
            support = info.supportUrl != null,
            privacy = PageTarget.of(info, AppPage.PRIVACY),
            terms = PageTarget.of(info, AppPage.TERMS),
        )
    }
}
