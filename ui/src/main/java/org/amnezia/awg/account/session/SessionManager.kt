/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import org.amnezia.awg.account.api.TokenPairDto
import java.io.IOException

/** Result of one refresh attempt. */
sealed interface RefreshResult {
    data class Refreshed(val pair: TokenPairDto) : RefreshResult

    /** The server refused the refresh token (expired, revoked or reused): the session is over. */
    data object Rejected : RefreshResult

    /** No usable answer (network, 5xx): keep the session and let the caller fail this request. */
    data object Failed : RefreshResult
}

/** Exchanges a refresh token for a new token pair. Blocking: called on OkHttp threads. */
fun interface TokenRefresher {
    fun refresh(refreshToken: String): RefreshResult
}

/**
 * Owns the session: the access token (memory only), the refresh token and user (through
 * [TokenStore], encrypted at rest), and [state].
 *
 * It is both the OkHttp interceptor that adds `Authorization: Bearer …` and the authenticator
 * that refreshes on 401. Refreshes are serialised by [lock], so many requests failing at once
 * cause one refresh, and the others retry with its result. Refresh tokens rotate: the new one
 * is stored before any request uses the new access token.
 *
 * Public requests never get the access token and never trigger a refresh or a sign-out:
 * requests under `/auth/` (a 401 there means wrong credentials, not an expired token), except
 * `/auth/logout`, which revokes the session of the access token it carries; and `/app/config`
 * (version check, links) and `/app/pages/` (FAQ, privacy, terms), which must work the same signed in, signed out or with a dead session.
 */
class SessionManager(
    private val store: TokenStore,
    private val refresher: TokenRefresher,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : Interceptor, Authenticator {
    private val lock = Any()

    @Volatile
    private var accessToken: String? = null

    @Volatile
    private var session: StoredSession? = null

    /**
     * Names the running session: [start] makes a new one, and every request carries the one it was
     * sent in. A late 401 of an ended session is then never sent again as the next account's.
     */
    private class Owner

    @Volatile
    private var owner = Owner()

    private val mutableState = MutableStateFlow<SessionState>(SessionState.Unknown)
    val state: StateFlow<SessionState> = mutableState.asStateFlow()

    /** Reads the stored session. Call once at start-up, before any request that needs one. */
    suspend fun restore() {
        val stored = try {
            store.load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not read the stored session", e)
            null
        }
        synchronized(lock) {
            session = stored
            accessToken = null
        }
        mutableState.value = stored?.let { SessionState.SignedIn(it.user) } ?: SessionState.SignedOut
    }

    /** Starts a session from a sign-in response and the account it signed in ([user], from `GET /profile`). */
    suspend fun start(pair: TokenPairDto, user: AccountUser): AccountUser {
        val started = StoredSession(pair.refreshToken, user)
        synchronized(lock) {
            owner = Owner()
            session = started
            accessToken = pair.accessToken
        }
        persist(started)
        mutableState.value = SessionState.SignedIn(started.user)
        return started.user
    }

    /** Replaces the stored account details (name, e-mail) after `GET` or `PATCH /profile`. */
    suspend fun updateUser(user: AccountUser) {
        val updated = synchronized(lock) {
            val active = session ?: return
            if (active.user.id != user.id) return
            StoredSession(active.refreshToken, user).also { session = it }
        }
        persist(updated)
        mutableState.value = SessionState.SignedIn(user)
    }

    /** Ends the session on this device: forgets both tokens and the stored session. */
    suspend fun end() {
        synchronized(lock) {
            session = null
            accessToken = null
        }
        try {
            store.clear()
        } catch (e: Exception) {
            log("Could not clear the stored session", e)
        }
        mutableState.value = SessionState.SignedOut
    }

    /** The current refresh token, for logout. */
    fun refreshToken(): String? = session?.refreshToken

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (isPublicRequest(request) || request.header(AUTHORIZATION) != null) return chain.proceed(request)
        // Read before the token: a session that starts in between only loses a retry.
        val sender = owner
        val owned = request.newBuilder().tag(Owner::class.java, sender).build()
        // No access token yet (e.g. after a restart) but a session exists: refresh first instead of
        // sending a request that can only fail with 401.
        val token = accessToken ?: if (session != null) refreshIfStill(null, sender) else null
        // Tagged without a token too (the refresh failed for now): its 401 belongs to this session.
        return chain.proceed(if (token == null) owned else owned.withToken(token))
    }

    override fun authenticate(route: Route?, response: Response): Request? {
        val request = response.request
        if (isPublicRequest(request) || priorResponses(response) >= MAX_ATTEMPTS) return null
        // A 401 that refuses a confirmation (wrong password on POST /profile/delete) is not
        // about the token: refreshing would not help.
        if (isConfirmationError(response)) return null
        val sent = request.header(AUTHORIZATION)?.removePrefix(BEARER)
        val token = refreshIfStill(sent, request.tag(Owner::class.java)) ?: return null
        return request.withToken(token)
    }

    /**
     * Returns an access token newer than [stale]: the current one if another request already
     * refreshed, else the result of a refresh. Null when there is no session, the refresh failed,
     * or the request belongs to an earlier session ([sender]).
     */
    private fun refreshIfStill(stale: String?, sender: Owner?): String? = synchronized(lock) {
        if (sender != null && sender !== owner) return@synchronized null
        val current = accessToken
        if (current != null && current != stale) return@synchronized current
        val active = session ?: return@synchronized null
        when (val result = refresher.refresh(active.refreshToken)) {
            is RefreshResult.Refreshed -> {
                // The Core's token pair names no user: the account stays the one signed in.
                val renewed = StoredSession(result.pair.refreshToken, active.user)
                session = renewed
                accessToken = result.pair.accessToken
                runBlocking { persist(renewed) }
                mutableState.value = SessionState.SignedIn(renewed.user)
                result.pair.accessToken
            }
            RefreshResult.Rejected -> {
                session = null
                accessToken = null
                runBlocking {
                    try {
                        store.clear()
                    } catch (e: Exception) {
                        log("Could not clear the stored session", e)
                    }
                }
                mutableState.value = SessionState.SignedOut
                null
            }
            RefreshResult.Failed -> null
        }
    }

    private suspend fun persist(stored: StoredSession) {
        try {
            store.save(stored)
        } catch (e: Exception) {
            // The session still works until the app stops; the user signs in again after that.
            log("Could not store the session", e)
        }
    }

    /** Requests sent without the access token, whose 401 is never answered with a refresh. */
    private fun isPublicRequest(request: Request): Boolean {
        val path = request.url.encodedPath
        return (path.contains("/auth/") && !path.endsWith("/auth/logout")) ||
            path.endsWith(APP_CONFIG_PATH) || path.contains(APP_PAGES_PATH)
    }

    private fun isConfirmationError(response: Response): Boolean = try {
        CONFIRMATION_ERROR.containsMatchIn(response.peekBody(ERROR_PEEK_BYTES).string())
    } catch (e: IOException) {
        false
    }

    private fun Request.withToken(token: String) = newBuilder().header(AUTHORIZATION, BEARER + token).build()

    private fun priorResponses(response: Response): Int {
        var count = 0
        var prior = response.priorResponse
        while (prior != null) {
            count++
            prior = prior.priorResponse
        }
        return count
    }

    private companion object {
        const val AUTHORIZATION = "Authorization"
        const val BEARER = "Bearer "
        const val APP_CONFIG_PATH = "/app/config"
        const val APP_PAGES_PATH = "/app/pages/"
        const val MAX_ATTEMPTS = 2
        const val ERROR_PEEK_BYTES = 4096L
        val CONFIRMATION_ERROR = Regex("\"code\"\\s*:\\s*\"(invalid_credentials|invalid_mfa_code)\"")
    }
}
