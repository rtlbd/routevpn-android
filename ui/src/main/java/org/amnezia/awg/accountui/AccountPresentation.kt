/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import org.amnezia.awg.account.api.DeviceDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale

// What the account and devices screens show, as plain data (no Android types, JVM-tested).
// The activities turn these into text with string resources and the phone's locale.

/** The header of the account screen. */
sealed interface AccountHeader {
    /** Email account: [title] is the name, or the email if there is no name; [subtitle] the email. */
    data class Email(val initials: String, val title: String, val subtitle: String?) : AccountHeader

    /** Prepaid card account: shown as "Card ••••[last4]". */
    data class Card(val last4: String?) : AccountHeader

    companion object {
        fun of(user: AccountUser): AccountHeader = when (user.kind) {
            AccountKind.CARD -> Card(user.cardLast4?.filter { it in '0'..'9' }?.takeLast(4)?.ifEmpty { null })
            AccountKind.EMAIL -> {
                val name = user.name?.trim()?.ifEmpty { null }
                val email = user.email?.trim()?.ifEmpty { null }
                Email(
                    initials = initials(name, email),
                    title = name ?: email.orEmpty(),
                    subtitle = if (name != null) email else null,
                )
            }
        }

        /** Up to two letters: first and last word of the name, else the first letter of the email. */
        fun initials(name: String?, email: String?): String {
            val words = name?.split(' ', '\t', '\n')?.filter { word -> word.any { it.isLetterOrDigit() } }.orEmpty()
            val letters = when {
                words.size >= 2 -> listOf(words.first(), words.last())
                words.size == 1 -> listOf(words.first())
                else -> listOfNotNull(email)
            }.mapNotNull { word -> word.firstOrNull { it.isLetterOrDigit() } }
            return letters.joinToString("").uppercase(Locale.ROOT).ifEmpty { "?" }
        }
    }
}

/** The plan name, mapped to a translated label where the app knows it. */
sealed interface PlanName {
    data object Monthly : PlanName
    data object Yearly : PlanName

    /** Time added with a prepaid card ("card-30" and the like). */
    data object Prepaid : PlanName

    /** A plan the app does not know: shown as the server's text. */
    data class Other(val text: String) : PlanName

    companion object {
        fun of(plan: String?): PlanName? {
            val raw = plan?.trim()?.ifEmpty { null } ?: return null
            val key = raw.lowercase(Locale.ROOT)
            return when {
                key == "monthly" || key == "month" -> Monthly
                key == "yearly" || key == "annual" || key == "year" -> Yearly
                key.startsWith("card") || key == "prepaid" -> Prepaid
                else -> Other(raw.replace('_', ' ').replace('-', ' ').replaceFirstChar { it.titlecase(Locale.ROOT) })
            }
        }
    }
}

/** The subscription block of the account screen. */
data class SubscriptionSummary(
    val status: Status,
    val plan: PlanName?,
    /** When the plan ends (or ended), epoch milliseconds; null if unknown. */
    val expiresAtMillis: Long?,
    val usage: DeviceUsage,
) {
    enum class Status { ACTIVE, EXPIRED, NONE }

    companion object {
        fun of(dto: SubscriptionDto): SubscriptionSummary {
            val plan = PlanName.of(dto.plan)
            val status = when {
                dto.active -> Status.ACTIVE
                plan != null || dto.expiresAt != null -> Status.EXPIRED
                else -> Status.NONE
            }
            return SubscriptionSummary(status, plan, IsoTime.parseMillis(dto.expiresAt), DeviceUsage(dto.devicesUsed, dto.deviceLimit))
        }
    }
}

/** "2 of 3" devices. [limit] 0 means the server sent no limit (no plan). */
data class DeviceUsage(val used: Int, val limit: Int) {
    val hasLimit: Boolean
        get() = limit > 0

    val isFull: Boolean
        get() = hasLimit && used >= limit

    /** Progress bar value, 0..[limit]. */
    val progress: Int
        get() = used.coerceIn(0, limit.coerceAtLeast(0))
}

/** One row of the devices screen. */
data class DeviceItem(
    val id: String,
    val name: String,
    /** ISO 3166 alpha-2, upper case, or null. */
    val countryCode: String?,
    /** Last time this device fetched a VPN config, epoch milliseconds, or null if never. */
    val lastUsedMillis: Long?,
    val current: Boolean,
) {
    /** The phone in hand is never removed from here: logging out does that. */
    val removable: Boolean
        get() = !current

    companion object {
        /** This phone first, then the most recently used. */
        fun list(devices: List<DeviceDto>): List<DeviceItem> = devices
            .map { dto ->
                DeviceItem(
                    id = dto.id,
                    name = dto.deviceName.trim().ifEmpty { dto.id },
                    countryCode = dto.countryCode?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.length == 2 && it.all(Char::isLetter) },
                    lastUsedMillis = IsoTime.parseMillis(dto.lastConfigAt),
                    current = dto.current,
                )
            }
            .sortedWith(compareByDescending<DeviceItem> { it.current }.thenByDescending { it.lastUsedMillis ?: Long.MIN_VALUE })
    }
}

/** ISO-8601 timestamps from the API ("2027-01-11T00:00:00Z", also with an offset). */
object IsoTime {
    fun parseMillis(text: String?): Long? {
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
