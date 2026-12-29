/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.api

import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.Response
import org.amnezia.awg.account.session.SessionRefreshException
import java.io.IOException
import javax.net.ssl.SSLException

/**
 * Sends a `GET` once more when it failed on the connection (reset, closed, timed out), after
 * dropping the pooled connections. A VPN coming up or going down, or a move between Wi-Fi and
 * mobile data, leaves pooled connections bound to a network that is gone; the first request on
 * one fails although the phone is online, which the screens showed as "No internet connection".
 *
 * Only `GET`: it reads and changes nothing, so a second attempt is safe. Every other method keeps
 * the client's `retryOnConnectionFailure(false)` (a connect, a card redeem or a payment must never
 * be sent twice). TLS failures, a wrong certificate pin included, are not retried: they would fail
 * the same way. A failed token refresh is not repeated either ([SessionRefreshException]: the `GET`
 * itself was not sent). A cancelled call is not retried. The client's `callTimeout` covers both attempts.
 *
 * Added first to the API client (`ApiClientFactory.routeApi`), so the retry passes the session
 * interceptor again and gets the current access token.
 */
class GetRetryInterceptor(private val pool: ConnectionPool) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.method != "GET") return chain.proceed(request)
        return try {
            chain.proceed(request)
        } catch (e: IOException) {
            if (!retryable(e) || chain.call().isCanceled()) throw e
            pool.evictAll()
            chain.proceed(request)
        }
    }

    private fun retryable(e: IOException): Boolean = e !is SSLException && e !is SessionRefreshException
}
