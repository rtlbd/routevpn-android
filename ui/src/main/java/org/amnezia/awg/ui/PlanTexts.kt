/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import androidx.annotation.StringRes
import org.amnezia.awg.R

/**
 * What the screens say when there is no current plan. Only with a Renew link ([canRenew]) do they
 * ask for a plan: without one there is nothing to tap, and the Google Play build must not send
 * anyone to buy one elsewhere. JVM-tested.
 */
object PlanTexts {
    /** Under the status on the VPN screen; [none]: there never was a plan. */
    @StringRes
    fun vpnDetail(none: Boolean, canRenew: Boolean): Int = when {
        !canRenew -> R.string.vpn_plan_needed
        none -> R.string.vpn_status_no_plan_detail
        else -> R.string.vpn_status_expired_detail
    }

    /** On the menu's plan card for an account without a plan. */
    @StringRes
    fun menuNoPlan(canRenew: Boolean): Int = if (canRenew) R.string.account_no_plan_body else R.string.vpn_plan_needed

    /** When the Core refused a connect with `subscription_required`. */
    @StringRes
    fun connectRefused(canRenew: Boolean): Int =
        if (canRenew) R.string.api_error_subscription_required else R.string.vpn_plan_needed
}
