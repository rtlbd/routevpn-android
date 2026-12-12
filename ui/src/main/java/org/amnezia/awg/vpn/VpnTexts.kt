/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.content.Context
import androidx.core.os.ConfigurationCompat
import org.amnezia.awg.R
import org.amnezia.awg.account.api.SubscriptionDto
import java.time.ZoneId
import java.util.Locale

/** String resources for the VPN screen's data (location rows, plan pill, expired card). */
object VpnTexts {
    fun locationName(context: Context, option: LocationOption): String =
        if (option.isAuto) context.getString(R.string.routevpn_auto) else option.name

    fun locationDetail(context: Context, option: LocationOption): String = when {
        option.isAuto -> context.getString(R.string.routevpn_auto_subtitle)
        option.serverCount > 0 ->
            context.resources.getQuantityString(R.plurals.vpn_location_servers, option.serverCount, option.serverCount)
        else -> ""
    }

    /** "Monthly plan · active until 11 Jan 2027" (or shorter when the API leaves fields out). */
    fun activePlan(context: Context, subscription: SubscriptionDto): String {
        val locale = locale(context)
        val plan = VpnFormat.planName(subscription.plan, locale)
        val until = VpnFormat.date(subscription.expiresAt, locale, ZoneId.systemDefault())
        return when {
            plan != null && until != null -> context.getString(R.string.vpn_plan_active_until, plan, until)
            plan != null -> context.getString(R.string.vpn_plan_active_named, plan)
            until != null -> context.getString(R.string.vpn_plan_active_date, until)
            else -> context.getString(R.string.vpn_plan_active)
        }
    }

    /** Body of the "Your subscription has ended" card. */
    fun expiredBody(context: Context, subscription: SubscriptionDto?): String {
        val until = VpnFormat.date(subscription?.expiresAt, locale(context), ZoneId.systemDefault())
        return if (until != null) context.getString(R.string.vpn_expired_body, until)
        else context.getString(R.string.vpn_expired_body_no_date)
    }

    fun locale(context: Context): Locale =
        ConfigurationCompat.getLocales(context.resources.configuration)[0] ?: Locale.getDefault()
}
