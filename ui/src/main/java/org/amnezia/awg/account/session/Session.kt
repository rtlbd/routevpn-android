/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.session

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.amnezia.awg.account.api.ProfileDto

@Serializable
enum class AccountKind {
    @SerialName("email") EMAIL,
    @SerialName("card") CARD,
}

/** The signed-in account as the app shows it. Contains no credential. */
@Serializable
data class AccountUser(
    val id: String,
    val kind: AccountKind,
    val email: String? = null,
    val name: String? = null,
    @SerialName("card_last4") val cardLast4: String? = null,
)

/** The account as `GET /profile` describes it. */
fun ProfileDto.toAccountUser() = AccountUser(
    id = id,
    kind = if (kind == "card") AccountKind.CARD else AccountKind.EMAIL,
    email = email?.takeIf { kind != "card" && it.isNotBlank() },
    name = displayName?.trim()?.ifEmpty { null },
    cardLast4 = cardLast4,
)

/** What is kept on the device between launches. The access token is never stored. */
@Serializable
data class StoredSession(
    @SerialName("refresh_token") val refreshToken: String,
    val user: AccountUser,
) {
    override fun toString() = "StoredSession(user=${user.id})"
}

sealed interface SessionState {
    /**
     * [SessionManager.restore] has not read the stored session: not called yet, or it cannot be read
     * now (a busy Keystore). There may be an account; never treat it as signed out.
     */
    data object Unknown : SessionState

    data object SignedOut : SessionState

    data class SignedIn(val user: AccountUser) : SessionState
}

/** Persistence for [StoredSession]; implementations encrypt it at rest. */
interface TokenStore {
    /**
     * The stored session, or null if there is none or it is lost for good. Throws if it cannot be
     * read now; it is then still stored.
     */
    suspend fun load(): StoredSession?

    suspend fun save(session: StoredSession)

    suspend fun clear()
}
