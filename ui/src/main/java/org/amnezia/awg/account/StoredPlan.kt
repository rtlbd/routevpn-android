/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import org.amnezia.awg.account.api.SubscriptionDto
import java.time.Instant
import java.time.OffsetDateTime

/**
 * The stored plan (`AccountRepository.cachedSubscription`) as it reads now. A plan stored as
 * active whose end date has passed on the phone's clock is shown as ended; everything else is shown
 * as stored. Display only: the Core decides whether a connect is allowed. Plain Kotlin.
 */
object StoredPlan {
    fun asOf(stored: SubscriptionDto, nowMillis: Long): SubscriptionDto {
        if (!stored.active) return stored
        val ends = endMillis(stored.expiresAt) ?: return stored
        return if (ends <= nowMillis) stored.copy(active = false) else stored
    }

    /** An ISO-8601 end time from the API ("2027-01-11T00:00:00Z", also with an offset), or null. */
    fun endMillis(text: String?): Long? {
        val value = text?.trim()?.ifEmpty { null } ?: return null
        return try {
            OffsetDateTime.parse(value).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try {
                Instant.parse(value).toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
    }
}
