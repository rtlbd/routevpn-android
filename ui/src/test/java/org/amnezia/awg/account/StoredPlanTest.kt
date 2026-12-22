/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import org.amnezia.awg.account.api.SubscriptionDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StoredPlanTest {
    private val ends = "2027-01-11T00:00:00Z"
    private val endsMillis = 1_799_625_600_000L

    @Test
    fun activeUntilItsEndDate() {
        val plan = SubscriptionDto(true, "Monthly", ends, 3, 1)
        assertTrue(StoredPlan.asOf(plan, endsMillis - 1).active)
        val after = StoredPlan.asOf(plan, endsMillis)
        assertFalse(after.active)
        // Everything else as stored, for "Ended on …".
        assertEquals(plan.copy(active = false), after)
    }

    @Test
    fun anEndedPlanOrOneWithoutAnEndDateIsShownAsStored() {
        val ended = SubscriptionDto(false, "Monthly", ends)
        assertEquals(ended, StoredPlan.asOf(ended, 0L))
        val open = SubscriptionDto(true, "Monthly", null)
        assertEquals(open, StoredPlan.asOf(open, Long.MAX_VALUE))
        val unreadable = SubscriptionDto(true, "Monthly", "soon")
        assertEquals(unreadable, StoredPlan.asOf(unreadable, Long.MAX_VALUE))
    }

    @Test
    fun readsOffsetsToo() {
        assertEquals(endsMillis, StoredPlan.endMillis("2027-01-11T06:00:00+06:00"))
        assertNull(StoredPlan.endMillis(" "))
    }
}
