/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import org.amnezia.awg.appinfo.AppInfo

/**
 * Which link entries the menu shows, from the server's links (`AppInfo`): an entry whose link is
 * null is hidden, and the HELP section only shows with at least one of FAQ and Support. The ABOUT
 * section always shows (About RouteVPN needs no link). Plain Kotlin, JVM-tested.
 */
data class MenuLinks(
    /** "Renew or change plan" / "Get a plan" on the plan card. */
    val renew: Boolean,
    val faq: Boolean,
    val support: Boolean,
    val privacy: Boolean,
    val terms: Boolean,
) {
    val helpSection: Boolean
        get() = faq || support

    companion object {
        fun of(info: AppInfo): MenuLinks = MenuLinks(
            renew = info.renewUrl != null,
            faq = info.faqUrl != null,
            support = info.supportUrl != null,
            privacy = info.privacyUrl != null,
            terms = info.termsUrl != null,
        )
    }
}
