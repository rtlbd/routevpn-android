/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

    /** The Core itself refused the refresh token (expired, revoked or reused): the session is over. */
    data object Rejected : RefreshResult

    /**
     * Anything else says nothing about the session: keep it and let the caller fail this request.
     * Either no answer arrived ([cause]), or one that is not the Core's refusal ([status], with its
     * `Retry-After` in [retryAfterMillis]).
     */
    data class Failed(
        val status: Int? = null,
        val cause: IOException? = null,
        val retryAfterMillis: Long? = null,
    ) : RefreshResult
}

/**
 * The access token could not be renewed for a passing reason, so the request was not sent. The user
 * is still signed in. [answered]: something answered `POST /auth/refresh` (a proxy's error page,
 * `429`, `5xx`); else there was no answer (offline, timeout, connection lost).
 */
class SessionRefreshException(val answered: Boolean, cause: IOException?) :
    IOException("the access token could not be renewed", cause)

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
 * cause one refresh, and the others retry with its result, or give up with it when it failed.
 * Refresh tokens rotate: the new one is stored before any request uses the new access token.
 *
 * Only [RefreshResult.Rejected] (the Core refused the refresh token) ends the session. After a
 * refresh that failed in any other way the user stays signed in and the next request tries the
 * same refresh token again; a request without an access token is then not sent at all
 * ([SessionRefreshException]). Only a server that asks for time (`429`, or `503` with `Retry-After`)
 * holds back the next refresh, for at most [MAX_HOLD_MILLIS]; a new sign-in is not held back.
 *
 * Every write to [store] takes what the session is at that moment ([storeCurrent]), so a slow
 * write can never leave an older refresh token, or an ended session, on the disk.
 *
 * Public requests never get the access token and never trigger a refresh or a sign-out:
 * requests under `/auth/` (a 401 there means wrong credentials, not an expired token), except
 * `/auth/logout`, which revokes the session of the access token it carries; and `/app/config`
 * (version check, links) and `/app/pages/` (FAQ, privacy, terms), which must work the same signed in, signed out or with a dead session.
 * A request that brings its own `Authorization` (the first call of a sign-in) is not this session's
 * either: its 401 is the caller's answer.
 *
 * [elapsedClock] is monotonic, in milliseconds.
 */
class SessionManager(
    private val store: TokenStore,
    private val refresher: TokenRefresher,
    private val elapsedClock: () -> Long,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : Interceptor, Authenticator {
    /** Guards the session and [mutableState]. Held during a refresh: never wait for it on the main thread. */
    private val lock = Any()

    /** One access to [store] at a time. Whoever holds it never waits for [lock] or the main thread. */
    private val storeLock = Mutex()

    /** The stored session was read, or a session started or ended before that: too late for [restore]. */
    private var known = false

    /** The last write failed: [store] may still have a refresh token that is used up. */
    @Volatile
    private var unsaved = false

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

    /** A refresh for the session [owner] that ended with [result] at [at] ([elapsedClock]); compared with `===`. */
    private class FailedRefresh(val owner: Owner, val result: RefreshResult.Failed, val at: Long) {
        /** How long the server wants no other refresh. The Core counts them per address, which many phones can share. */
        val holdMillis: Long = when (result.status) {
            429 -> result.retryAfterMillis ?: DEFAULT_HOLD_MILLIS
            503 -> result.retryAfterMillis ?: 0
            else -> 0
        }.coerceAtMost(MAX_HOLD_MILLIS)
    }

    @Volatile
    private var lastFailure: FailedRefresh? = null

    /** What a request carries: its session, and the last failed refresh when it was sent. */
    private class Sender(val owner: Owner, val lastFailure: FailedRefresh?)

    private val mutableState = MutableStateFlow<SessionState>(SessionState.Unknown)
    val state: StateFlow<SessionState> = mutableState.asStateFlow()

    /**
     * Reads the stored session. Call at start-up, before any request that needs one. A second call,
     * or one that is overtaken by a sign-in, changes nothing: what it read may be out of date.
     *
     * If the stored session cannot be read now ([TokenStore.load] throws), [state] stays
     * [SessionState.Unknown] and nothing is written: the user is not signed out, and the next call
     * tries again.
     */
    suspend fun restore() = withContext(Dispatchers.IO) {
        val stored = try {
            storeLock.withLock { store.load() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not read the stored session, still kept", e)
            return@withContext
        }
        synchronized(lock) {
            if (!known) {
                known = true
                session = stored
                showCurrent()
            }
        }
    }

    /** Starts a session from a sign-in response and the account it signed in ([user], from `GET /profile`). */
    suspend fun start(pair: TokenPairDto, user: AccountUser): AccountUser = changing {
        synchronized(lock) {
            known = true
            owner = Owner()
            session = StoredSession(pair.refreshToken, user)
            accessToken = pair.accessToken
        }
        storeCurrent()
        synchronized(lock) { showCurrent() }
        user
    }

    /** Replaces the stored account details (name, e-mail) after `GET` or `PATCH /profile`. */
    suspend fun updateUser(user: AccountUser) = changing {
        val updated = synchronized(lock) {
            val active = session?.takeIf { it.user.id == user.id }
            if (active != null) {
                session = StoredSession(active.refreshToken, user)
                showCurrent()
            }
            active != null
        }
        if (updated) storeCurrent()
    }

    /** Ends the session on this device: forgets both tokens and the stored session. */
    suspend fun end() = changing {
        synchronized(lock) {
            known = true
            session = null
            accessToken = null
        }
        storeCurrent()
        synchronized(lock) { showCurrent() }
    }

    /** The current refresh token, for logout. */
    fun refreshToken(): String? = session?.refreshToken

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (isPublicRequest(request) || request.header(AUTHORIZATION) != null) return chain.proceed(request)
        // Read before the token: a session that starts in between only loses a retry.
        val sender = Sender(owner, lastFailure)
        val owned = request.newBuilder().tag(Sender::class.java, sender).build()
        // No access token yet (e.g. after a restart) but a session exists: refresh first instead of
        // sending a request that can only fail with 401. If that fails for now, so does this request.
        val token = accessToken ?: if (session != null) refreshIfStill(null, sender) else null
        // Without a token only when the session is over: its 401 is the caller's answer.
        return chain.proceed(if (token == null) owned else owned.withToken(token))
    }

    override fun authenticate(route: Route?, response: Response): Request? {
        val request = response.request
        if (isPublicRequest(request) || priorResponses(response) >= MAX_ATTEMPTS) return null
        // A 401 that refuses a confirmation (wrong password on POST /profile/delete) is not
        // about the token: refreshing would not help.
        if (isConfirmationError(response)) return null
        // Not sent by [intercept]: it brought its own token, and must not go out again as this session's.
        val sender = request.tag(Sender::class.java) ?: return null
        val sent = request.header(AUTHORIZATION)?.removePrefix(BEARER)
        val token = try {
            refreshIfStill(sent, sender)
        } catch (e: SessionRefreshException) {
            null // The caller gets this 401; the session goes on.
        }
        return token?.let { request.withToken(it) }
    }

    /**
     * Returns an access token newer than [stale]: the current one if another request already
     * refreshed, else the result of a refresh. Null when there is no session (any more) or the
     * request belongs to an earlier one ([sender]).
     *
     * A refresh that failed since the request was sent counts for it too: many requests at once
     * must not each wait for their own, or repeat a refresh whose answer was lost right away. It
     * counts for later requests too while the server wants no other refresh ([FailedRefresh.holdMillis]).
     *
     * @throws SessionRefreshException when the refresh failed but the session goes on.
     */
    private fun refreshIfStill(stale: String?, sender: Sender): String? = synchronized(lock) {
        if (sender.owner !== owner) return@synchronized null
        val current = accessToken
        if (current != null && current != stale) return@synchronized current
        val active = session ?: return@synchronized null
        val failed = lastFailure
        if (failed != null && failed.owner === owner &&
            (failed !== sender.lastFailure || elapsedClock() - failed.at < failed.holdMillis)
        ) {
            throw failed.result.toException()
        }
        // This refresh may use up the only token that a later app start could still use.
        if (unsaved) runBlocking { storeCurrent() }
        when (val result = refresher.refresh(active.refreshToken)) {
            is RefreshResult.Refreshed -> {
                // The Core's token pair names no user: the account stays the one signed in.
                session = StoredSession(result.pair.refreshToken, active.user)
                runBlocking { storeCurrent() }
                accessToken = result.pair.accessToken
                result.pair.accessToken
            }
            RefreshResult.Rejected -> {
                session = null
                accessToken = null
                runBlocking { storeCurrent() }
                log("Token refresh: refused by the server, signed out", null)
                showCurrent()
                null
            }
            is RefreshResult.Failed -> {
                lastFailure = FailedRefresh(owner, result, elapsedClock())
                val answer = if (result.cause != null) "no answer" else "unusable answer (${result.status ?: "no status"})"
                log("Token refresh: $answer, still signed in", result.cause)
                throw result.toException()
            }
        }
    }

    /** A new one for each request: they are thrown on different threads. */
    private fun RefreshResult.Failed.toException() = SessionRefreshException(answered = cause == null, cause)

    /**
     * Runs a change of the session to its end even if the caller is cancelled, and off the main
     * thread: [lock] can be held for as long as a refresh takes.
     */
    private suspend fun <T> changing(block: suspend () -> T): T =
        withContext(NonCancellable + Dispatchers.IO) { block() }

    /** Makes [state] what the session is now. Under [lock]. */
    private fun showCurrent() {
        mutableState.value = session?.let { SessionState.SignedIn(it.user) } ?: SessionState.SignedOut
    }

    /**
     * Writes what the session is now, not what the caller changed it to: after the last change, the
     * last write always leaves the current refresh token (or nothing). A write that fails is made up
     * for before the next refresh or with the next change ([unsaved]).
     */
    private suspend fun storeCurrent() = storeLock.withLock {
        val current = session
        try {
            if (current == null) store.clear() else store.save(current)
            unsaved = false
        } catch (e: Exception) {
            unsaved = true
            // A session still works until the app stops; the user may have to sign in again after that.
            log(if (current == null) "Could not clear the stored session" else "Could not store the session", e)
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

        /** After a `429` without a usable `Retry-After`. */
        const val DEFAULT_HOLD_MILLIS = 5_000L
        const val MAX_HOLD_MILLIS = 60_000L
        val CONFIRMATION_ERROR = Regex("\"code\"\\s*:\\s*\"(invalid_credentials|invalid_mfa_code)\"")
    }
}
