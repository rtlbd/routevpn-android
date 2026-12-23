/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import android.content.Context
import org.amnezia.awg.R

/** "Monthly plan" in the app's language, or the server's text for a plan the app does not know. */
fun PlanName.label(context: Context): String = when (this) {
    PlanName.Monthly -> context.getString(R.string.account_plan_monthly)
    PlanName.Yearly -> context.getString(R.string.account_plan_yearly)
    PlanName.Prepaid -> context.getString(R.string.account_plan_prepaid)
    is PlanName.Other -> text
}
