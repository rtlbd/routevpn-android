/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.content.Context
import androidx.core.os.ConfigurationCompat
import org.amnezia.awg.R
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.accountui.PlanName
import org.amnezia.awg.accountui.label
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** String resources for the VPN screen's data (location card and rows, plan row). */
object VpnTexts {
    fun locationName(context: Context, option: LocationOption): String =
        if (option.isAuto) context.getString(R.string.routevpn_auto) else option.name(locale(context))

    fun locationDetail(context: Context, option: LocationOption): String = when {
        option.isAuto -> context.getString(R.string.routevpn_auto_subtitle)
        option.withCity -> ""
        else -> option.cities.joinToString(", ")
    }

    /**
     * The location card's second line while connected to a server that AUTO chose
     * ([VpnUiState.autoServer]): "Auto · Mumbai", so the choice stays visible; only "Auto" for a
     * city named like its country (Singapore), which the first line already says.
     */
    fun autoServerDetail(context: Context, server: LocationOption): String {
        val auto = context.getString(R.string.routevpn_auto)
        return server.distinctCity?.let { "$auto · $it" } ?: auto
    }

    /** "Monthly plan", or "Plan" when the API sent no name. */
    fun planName(context: Context, subscription: SubscriptionDto): String =
        PlanName.of(subscription.plan)?.label(context) ?: context.getString(R.string.vpn_plan_unnamed)

    /** "22 Jan 2027"; empty when the API sent no end date. */
    fun planEnd(context: Context, subscription: SubscriptionDto): String =
        VpnFormat.date(subscription.expiresAt, locale(context), ZoneId.systemDefault()).orEmpty()

    /** "3 days left" / "Ends today" when the plan ends within [ENDING_DAYS] days; null before that. */
    fun planEnding(context: Context, subscription: SubscriptionDto): String? {
        val zone = ZoneId.systemDefault()
        val days = VpnFormat.daysLeft(subscription.expiresAt, LocalDate.now(zone), zone) ?: return null
        return when {
            days > ENDING_DAYS -> null
            days <= 0 -> context.getString(R.string.vpn_plan_ends_today)
            else -> context.resources.getQuantityString(R.plurals.vpn_plan_days_left, days.toInt(), days.toInt())
        }
    }

    fun locale(context: Context): Locale =
        ConfigurationCompat.getLocales(context.resources.configuration)[0] ?: Locale.getDefault()

    private const val ENDING_DAYS = 3L
}
