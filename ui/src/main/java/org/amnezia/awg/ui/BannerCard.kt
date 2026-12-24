/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.card.MaterialCardView
import org.amnezia.awg.R
import org.amnezia.awg.appinfo.AppBanner
import org.amnezia.awg.navigation.Navigation
import java.util.Locale

/**
 * Draws an [AppBanner] into a layout's views: the login screen's (`auth_login_footer`) and the VPN
 * screen's (`activity_vpn`), which differ in size only. Whether [card] is visible is the caller's.
 */
class BannerCard(
    private val card: MaterialCardView,
    private val title: TextView,
    private val text: TextView,
    private val icon: ImageView,
    private val flag: ImageView,
    private val onLinkFailed: () -> Unit,
) {
    fun draw(banner: AppBanner, locale: Locale) {
        val color = when (banner.style) {
            AppBanner.Style.OFFER -> R.color.routevpn_banner_offer
            AppBanner.Style.NEWS -> R.color.routevpn_banner_news
        }
        card.setCardBackgroundColor(ContextCompat.getColor(card.context, color))
        title.text = banner.title.get(locale)
        val line = banner.text?.get(locale)
        text.text = line
        text.isVisible = line != null
        show(flag, banner.countryCode?.let(CountryFlags::of))
        show(
            icon,
            when (banner.icon) {
                AppBanner.Icon.TAG -> R.drawable.auth_ic_tag
                AppBanner.Icon.MOON -> R.drawable.auth_ic_moon
                AppBanner.Icon.FLAG, null -> null
            },
        )
        card.opens(banner.url, onLinkFailed)
    }

    private fun show(view: ImageView, drawable: Int?) {
        drawable?.let(view::setImageResource)
        view.isVisible = drawable != null
    }
}

/** A tap opens [url] (https only); without one the card is plain text, also for TalkBack. */
fun MaterialCardView.opens(url: String?, onFailed: () -> Unit) {
    if (url == null) {
        setOnClickListener(null)
        isClickable = false
        isFocusable = false
        return
    }
    isFocusable = true
    setOnClickListener { if (!Navigation.openUrl(context, url)) onFailed() }
}
