/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.google.android.material.card.MaterialCardView
import com.google.android.material.snackbar.Snackbar
import org.amnezia.awg.R
import org.amnezia.awg.appinfo.LoginBanner
import org.amnezia.awg.appinfo.LoginInfo
import org.amnezia.awg.databinding.FragmentAuthIdentifyBinding
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.ui.CountryFlags
import java.util.Locale

/**
 * The notice at the top and the banner above the version on the login screen. Both are gone while
 * the Core has none, on a sideways phone (`auth_login_notices`) and while the keyboard is open, so
 * that they never push the form away.
 */
class LoginNotices(private val binding: FragmentAuthIdentifyBinding) {
    private val root: View = binding.root
    private val hasRoom = root.resources.getBoolean(R.bool.auth_login_notices)
    private var info = LoginInfo.EMPTY

    init {
        // The keyboard changes the height of the screen's content (RouteVpnActivity's insets).
        root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) root.post(::updateVisibility)
        }
    }

    fun show(info: LoginInfo) {
        this.info = info
        // The app's language, which can differ from the phone's (Android 13+ per-app language).
        @Suppress("DEPRECATION")
        val locale: Locale = root.resources.configuration.locale
        info.notice?.let { notice ->
            binding.loginTop.loginNoticeText.text = notice.text.get(locale)
            opens(binding.loginTop.loginNotice, notice.url)
        }
        info.banner?.let { showBanner(it, locale) }
        updateVisibility()
    }

    private fun showBanner(banner: LoginBanner, locale: Locale) {
        val views = binding.loginBottom
        val context = root.context
        views.loginBanner.setCardBackgroundColor(
            ContextCompat.getColor(
                context,
                when (banner.style) {
                    LoginBanner.Style.OFFER -> R.color.routevpn_banner_offer
                    LoginBanner.Style.NEWS -> R.color.routevpn_banner_news
                },
            ),
        )
        val text = banner.text?.get(locale)
        views.loginBannerTitle.text = banner.title.get(locale)
        views.loginBannerText.text = text
        views.loginBannerText.isVisible = text != null
        val flag = banner.countryCode?.let(CountryFlags::of)
        val icon = when (banner.icon) {
            LoginBanner.Icon.TAG -> R.drawable.auth_ic_tag
            LoginBanner.Icon.MOON -> R.drawable.auth_ic_moon
            LoginBanner.Icon.FLAG, null -> null
        }
        flag?.let(views.loginBannerFlag::setImageResource)
        views.loginBannerFlag.isVisible = flag != null
        icon?.let(views.loginBannerIcon::setImageResource)
        views.loginBannerIcon.isVisible = icon != null
        opens(views.loginBanner, banner.url)
    }

    /** A tap opens [url]; without one [card] is plain text, also for TalkBack. */
    private fun opens(card: MaterialCardView, url: String?) {
        if (url == null) {
            card.setOnClickListener(null)
            card.isClickable = false
            card.isFocusable = false
            return
        }
        card.isFocusable = true
        card.setOnClickListener {
            if (!Navigation.openUrl(card.context, url)) {
                Snackbar.make(root, R.string.routevpn_open_link_failed, Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private fun updateVisibility() {
        val keyboard = ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        val shown = hasRoom && !keyboard
        binding.loginTop.loginNotice.isVisible = shown && info.notice != null
        binding.loginBottom.loginBanner.isVisible = shown && info.banner != null
    }
}
