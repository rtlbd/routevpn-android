/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.google.android.material.snackbar.Snackbar
import org.amnezia.awg.R
import org.amnezia.awg.appinfo.LoginInfo
import org.amnezia.awg.databinding.FragmentAuthIdentifyBinding
import org.amnezia.awg.ui.BannerCard
import org.amnezia.awg.ui.opens
import java.util.Locale

/**
 * The notice at the top and the banner above the version on the login screen. Both are gone while
 * the Core has none, on a sideways phone (`auth_login_notices`) and while the keyboard is open, so
 * that they never push the form away.
 */
class LoginNotices(private val binding: FragmentAuthIdentifyBinding) {
    private val root: View = binding.root
    private val hasRoom = root.resources.getBoolean(R.bool.auth_login_notices)
    private val banner = with(binding.loginBottom) {
        BannerCard(loginBanner, loginBannerTitle, loginBannerText, loginBannerIcon, loginBannerFlag, ::showLinkFailed)
    }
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
            binding.loginTop.loginNotice.opens(notice.url, ::showLinkFailed)
        }
        info.banner?.let { banner.draw(it, locale) }
        updateVisibility()
    }

    private fun showLinkFailed() = Snackbar.make(root, R.string.routevpn_open_link_failed, Snackbar.LENGTH_LONG).show()

    private fun updateVisibility() {
        val keyboard = ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        val shown = hasRoom && !keyboard
        binding.loginTop.loginNotice.isVisible = shown && info.notice != null
        binding.loginBottom.loginBanner.isVisible = shown && info.banner != null
    }
}
