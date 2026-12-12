/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import org.amnezia.awg.account.api.DeviceDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountPresentationTest {
    @Test
    fun emailHeader() {
        val named = AccountHeader.of(AccountUser("u1", AccountKind.EMAIL, email = "you@example.com", name = "Your  Name"))
        assertEquals(AccountHeader.Email("YN", "Your  Name", "you@example.com"), named)

        val unnamed = AccountHeader.of(AccountUser("u1", AccountKind.EMAIL, email = "rahim@example.com", name = " "))
        assertEquals(AccountHeader.Email("R", "rahim@example.com", null), unnamed)

        assertEquals("MR", AccountHeader.initials("Md. Abdur Rahim", null))
        assertEquals("R", AccountHeader.initials("rahim", "x@example.com"))
        assertEquals("রহ".take(1), AccountHeader.initials("রহিম", null))
        assertEquals("?", AccountHeader.initials(null, null))
        assertEquals("?", AccountHeader.initials("  - ", ""))
    }

    @Test
    fun cardHeaderShowsOnlyTheLastFourDigits() {
        assertEquals(AccountHeader.Card("0002"), AccountHeader.of(AccountUser("c1", AccountKind.CARD, cardLast4 = "0002")))
        assertEquals(AccountHeader.Card(null), AccountHeader.of(AccountUser("c1", AccountKind.CARD)))
    }

    @Test
    fun planNames() {
        assertEquals(PlanName.Monthly, PlanName.of("monthly"))
        assertEquals(PlanName.Yearly, PlanName.of("Annual"))
        assertEquals(PlanName.Prepaid, PlanName.of("card-30"))
        assertEquals(PlanName.Other("Family plus"), PlanName.of("family_plus"))
        assertNull(PlanName.of(null))
        assertNull(PlanName.of(" "))
    }

    @Test
    fun subscriptionStatus() {
        val active = SubscriptionSummary.of(SubscriptionDto(true, "monthly", "2027-01-11T00:00:00Z", 3, 2))
        assertEquals(SubscriptionSummary.Status.ACTIVE, active.status)
        assertEquals(PlanName.Monthly, active.plan)
        assertEquals(1799625600000L, active.expiresAtMillis)
        assertEquals(DeviceUsage(2, 3), active.usage)

        val expired = SubscriptionSummary.of(SubscriptionDto(false, "monthly", "2026-01-11T00:00:00+06:00", 3, 1))
        assertEquals(SubscriptionSummary.Status.EXPIRED, expired.status)
        assertEquals(1768068000000L, expired.expiresAtMillis)

        val none = SubscriptionSummary.of(SubscriptionDto(false, null, null, 0, 0))
        assertEquals(SubscriptionSummary.Status.NONE, none.status)
        assertNull(none.expiresAtMillis)
        assertFalse(none.usage.hasLimit)
    }

    @Test
    fun deviceUsage() {
        assertTrue(DeviceUsage(3, 3).isFull)
        assertFalse(DeviceUsage(2, 3).isFull)
        assertFalse(DeviceUsage(5, 0).isFull)
        assertEquals(3, DeviceUsage(4, 3).progress)
        assertEquals(0, DeviceUsage(2, 0).progress)
    }

    @Test
    fun deviceListPutsThisPhoneFirstThenMostRecent() {
        val items = DeviceItem.list(
            listOf(
                DeviceDto("a", "Old tablet", null, "2026-01-01T00:00:00Z", false),
                DeviceDto("b", "Galaxy A54", "in", "2026-12-09T10:00:00Z", false),
                DeviceDto("c", "Pixel 8", "SG", "2026-11-01T00:00:00Z", true),
                DeviceDto("d", " ", "XYZ", null, false),
            ),
        )
        assertEquals(listOf("c", "b", "a", "d"), items.map { it.id })
        assertFalse(items[0].removable)
        assertTrue(items[1].removable)
        assertEquals("IN", items[1].countryCode)
        assertNull(items[3].countryCode)
        assertEquals("d", items[3].name)
        assertNull(items[3].lastUsedMillis)
    }

    @Test
    fun isoTime() {
        assertEquals(0L, IsoTime.parseMillis("1970-01-01T00:00:00Z"))
        assertEquals(1000L, IsoTime.parseMillis("1970-01-01T00:00:01.000+00:00"))
        assertNull(IsoTime.parseMillis("yesterday"))
        assertNull(IsoTime.parseMillis(""))
        assertNull(IsoTime.parseMillis(null))
    }
}
