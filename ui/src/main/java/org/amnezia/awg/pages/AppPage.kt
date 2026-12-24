/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.pages

import org.amnezia.awg.appinfo.AppInfo
import org.amnezia.awg.appinfo.LocalText

/** The pages an admin writes in the Core; [key] is their name in `GET /app/config` and in the path. */
enum class AppPage(val key: String) {
    FAQ("faq"),
    PRIVACY("privacy"),
    TERMS("terms");

    companion object {
        fun of(key: String?): AppPage? = entries.firstOrNull { it.key == key }
    }
}

/**
 * A written page: questions and answers (FAQ), or headings and texts (privacy policy, terms).
 * Build it with [PageParser]; the constructor does not check anything. Public texts, never logged.
 *
 * @property version compared with the one `GET /app/config` names, to know when to fetch again.
 * @property updatedAt epoch seconds, null when the Core sent none.
 */
data class PageContent(val version: Long, val updatedAt: Long?, val sections: List<PageSection>) {
    override fun toString() = "PageContent(version=$version, sections=${sections.size})"
}

/** [title] is one line; [text] has several, and a line that starts with "- " is a bullet ([PageText]). */
data class PageSection(val title: LocalText, val text: LocalText) {
    override fun toString() = "PageSection"
}

/** How a page opens: written in the Core, in the app; else its link, in the browser. */
sealed interface PageTarget {
    data class InApp(val page: AppPage) : PageTarget

    data class Browser(val url: String) : PageTarget {
        override fun toString() = "Browser"
    }

    companion object {
        /** Null when there is neither a page nor a link: whatever opens it is hidden. */
        fun of(info: AppInfo, page: AppPage): PageTarget? {
            if (page in info.pages) return InApp(page)
            val url = when (page) {
                AppPage.FAQ -> info.faqUrl
                AppPage.PRIVACY -> info.privacyUrl
                AppPage.TERMS -> info.termsUrl
            }
            return url?.let(::Browser)
        }
    }
}
