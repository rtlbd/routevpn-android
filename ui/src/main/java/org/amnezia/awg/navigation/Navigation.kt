/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.navigation

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.amnezia.awg.about.AboutActivity
import org.amnezia.awg.about.LicencesActivity
import org.amnezia.awg.accountui.AccountActivity
import org.amnezia.awg.accountui.DevicesActivity
import org.amnezia.awg.activity.LogViewerActivity
import org.amnezia.awg.auth.AuthActivity
import org.amnezia.awg.dns.DnsActivity
import org.amnezia.awg.launch.LaunchActivity
import org.amnezia.awg.pages.PageActivity
import org.amnezia.awg.pages.PageTarget
import org.amnezia.awg.settings.RouteSettingsActivity
import org.amnezia.awg.splittunnel.SplitTunnelActivity
import org.amnezia.awg.vpn.VpnActivity

/**
 * Intents between the RouteVPN screens, in one place so every screen opens the others the same
 * way. All targets are this app's own, non-exported activities (explicit intents only); extras
 * carry no secrets.
 *
 * [auth] and [vpn] start a new task: the back button never returns from the VPN screen to the
 * login screen or the other way round.
 */
object Navigation {
    /** [auth] extra: the email to fill in (String). */
    const val EXTRA_EMAIL = "org.amnezia.awg.extra.EMAIL"

    /** [auth] extra: why the login screen opens, one of the `REASON_*` values (String). */
    const val EXTRA_REASON = "org.amnezia.awg.extra.REASON"

    /** The session ended on the server (refresh token refused). The VPN may still be running. */
    const val REASON_SESSION_EXPIRED = "session_expired"

    /** The user logged out. */
    const val REASON_SIGNED_OUT = "signed_out"

    /** The account was deleted. */
    const val REASON_ACCOUNT_DELETED = "account_deleted"

    /** [devices] extra: true when opened because connecting answered `device_limit_reached` (Boolean). */
    const val EXTRA_DEVICE_LIMIT = "org.amnezia.awg.extra.DEVICE_LIMIT"

    /** [home] extra: true to open the location sheet (Boolean). */
    const val EXTRA_LOCATIONS = "org.amnezia.awg.extra.LOCATIONS"

    /** [openPage] extra: which page, an `AppPage.key` (String). */
    const val EXTRA_PAGE = "org.amnezia.awg.extra.PAGE"

    private const val NEW_ROOT = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK

    /** The launch screen: restores the session and routes. */
    fun launch(context: Context): Intent = Intent(context, LaunchActivity::class.java).addFlags(NEW_ROOT)

    /** Login (step 1: email or card number), as the only screen of a new task. */
    fun auth(context: Context, email: String? = null, reason: String? = null): Intent =
        Intent(context, AuthActivity::class.java).addFlags(NEW_ROOT).apply {
            if (email != null) putExtra(EXTRA_EMAIL, email)
            if (reason != null) putExtra(EXTRA_REASON, reason)
        }

    /** VPN home, as the only screen of a new task. */
    fun vpn(context: Context): Intent = Intent(context, VpnActivity::class.java).addFlags(NEW_ROOT)

    /**
     * From the menu's bottom bar back to the VPN screen below it (same task, unlike [vpn]), with the
     * location sheet open when [locations] is true. No animation, as between tabs.
     */
    fun home(context: Context, locations: Boolean = false): Intent = Intent(context, VpnActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        .putExtra(EXTRA_LOCATIONS, locations)

    /** The menu (account, help and about links), on top of the VPN screen; no animation, as between tabs. */
    fun account(context: Context): Intent =
        Intent(context, AccountActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)

    /** Devices list, on top of the current screen. */
    fun devices(context: Context, deviceLimitReached: Boolean = false): Intent =
        Intent(context, DevicesActivity::class.java).putExtra(EXTRA_DEVICE_LIMIT, deviceLimitReached)

    /** RouteVPN settings (DNS, Quick Settings tile, logs), on top. */
    fun settings(context: Context): Intent = Intent(context, RouteSettingsActivity::class.java)

    /** About RouteVPN (tagline, website, licences), on top of the menu. */
    fun about(context: Context): Intent = Intent(context, AboutActivity::class.java)

    /** The open-source licences, on top of About. */
    fun licences(context: Context): Intent = Intent(context, LicencesActivity::class.java)

    /** Split tunnelling (which apps use the VPN), on top of the menu. */
    fun splitTunnel(context: Context): Intent = Intent(context, SplitTunnelActivity::class.java)

    /** The DNS choice, on top of the settings screen. */
    fun dns(context: Context): Intent = Intent(context, DnsActivity::class.java)

    /** Opens the FAQ, privacy policy or terms, in the app or in the browser. False if nothing was opened. */
    fun openPage(context: Context, target: PageTarget?): Boolean = when (target) {
        is PageTarget.InApp -> {
            context.startActivity(Intent(context, PageActivity::class.java).putExtra(EXTRA_PAGE, target.page.key))
            true
        }
        is PageTarget.Browser -> openUrl(context, target.url)
        null -> false
    }

    /** The log viewer, on top of the settings screen. */
    fun logs(context: Context): Intent = Intent(context, LogViewerActivity::class.java)

    /**
     * Opens the renewal page ([url]: `AppInfo.renewUrl` from `/app/config` `links.renew`) in the
     * browser. False if there is none or no app can open it; screens hide the button when it is null.
     */
    fun openRenew(context: Context, url: String?): Boolean = openUrl(context, url)

    /** Opens the support page ([url]: `AppInfo.supportUrl`, `links.support`). False if nothing was opened. */
    fun openSupport(context: Context, url: String?): Boolean = openUrl(context, url)

    /**
     * Opens an https link (`/app/config` `links`: FAQ, privacy, terms, website; or `update_url`) in
     * another app. Anything that is not https is refused. Returns false if nothing was opened.
     */
    fun openUrl(context: Context, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = Uri.parse(url.trim())
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            false
        }
    }
}
