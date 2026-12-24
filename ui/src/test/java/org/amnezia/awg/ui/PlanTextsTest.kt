/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import org.amnezia.awg.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

class PlanTextsTest {
    @Test
    fun withARenewLinkTheTextsAskForAPlan() {
        assertEquals(R.string.vpn_status_expired_detail, PlanTexts.vpnDetail(none = false, canRenew = true))
        assertEquals(R.string.vpn_status_no_plan_detail, PlanTexts.vpnDetail(none = true, canRenew = true))
        assertEquals(R.string.account_no_plan_body, PlanTexts.menuNoPlan(canRenew = true))
        assertEquals(R.string.api_error_subscription_required, PlanTexts.connectRefused(canRenew = true))
    }

    @Test
    fun withoutOneTheyAreNeutral() {
        val texts = listOf(
            PlanTexts.vpnDetail(none = false, canRenew = false), PlanTexts.vpnDetail(none = true, canRenew = false),
            PlanTexts.menuNoPlan(canRenew = false), PlanTexts.connectRefused(canRenew = false),
        )
        assertEquals(setOf(R.string.vpn_plan_needed), texts.toSet())
        val strings = listOf(File("src/main/res"), File("ui/src/main/res")).first { it.isDirectory }
            .resolve("values/strings_vpn.xml").readText()
        val text = Regex("""name="vpn_plan_needed">([^<]*)<""").find(strings)!!.groupValues[1]
        assertFalse(Regex("(?i)renew|get a|buy|card|purchase").containsMatchIn(text))
    }

    @Test
    fun textScreensAreOneColumnOnWideWindows() {
        assertEquals(20, ContentColumn.sidePaddingDp(320))
        assertEquals(20, ContentColumn.sidePaddingDp(411))
        assertEquals(20, ContentColumn.sidePaddingDp(640))
        assertEquals(100, ContentColumn.sidePaddingDp(800))
        assertEquals(340, ContentColumn.sidePaddingDp(1280))
    }
}
