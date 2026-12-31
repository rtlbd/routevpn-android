/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.api

import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.amnezia.awg.account.session.SessionRefreshException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException

/**
 * Sends a request to the next domain of [ApiHosts] when one cannot be reached: no address, no
 * connection, or a certificate that is not the domain's. An answer of the Core, an error too, is the
 * answer; [NOT_THE_CORE] are answers of Cloudflare for a domain whose requests do not reach it.
 *
 * **Nothing but a `GET` is ever sent twice.** A connect, a card redeem or a payment moves on only
 * while it has not been sent: until the connection stands and TLS has proved the domain. After that
 * the failure is the caller's, because the Core may have done the work already. [NOT_THE_CORE] say that
 * it has not, so every request moves on after them.
 *
 * A `GET` reads only, so it also moves on after it was sent. When it lost its connection it first
 * goes to the same domain again: a VPN coming up or going down, or a move between Wi-Fi and mobile
 * data, leaves pooled connections of a network that is gone.
 *
 * When every domain failed, [ApiDns] asks encrypted DNS servers for them, in case this network's DNS
 * lies; domains with other addresses get one more try.
 *
 * A failed token refresh is not repeated here ([SessionRefreshException]: it went through the
 * domains itself), nor is a cancelled call. The client's `callTimeout` covers all attempts.
 *
 * Added first to both API clients, so that each attempt passes the session interceptor and gets the
 * current access token. Logs a domain's number and an exception's class, never a name.
 */
internal class ApiHostInterceptor(
    private val hosts: ApiHosts,
    private val dns: ApiDns,
    private val pool: ConnectionPool,
    private val log: (String, Throwable?) -> Unit,
) : Interceptor {
    /** One request to one domain. */
    private class Attempt {
        @Volatile
        var sent = false
    }

    /** The first failure of a call, and the domains that failed. */
    private class Failures {
        var first: IOException? = null
        val urls = LinkedHashSet<HttpUrl>()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val order = hosts.order()
        val failures = Failures()
        order.forEach { url -> attempt(chain, url, failures, alone = order.size == 1)?.let { return it } }
        for (url in dns.lookUp(order)) {
            if (chain.call().isCanceled()) break
            attempt(chain, url, failures, alone = false)?.let { return it }
        }
        throw checkNotNull(failures.first)
    }

    /** The answer of [url]; null if the next domain may be tried. */
    private fun attempt(chain: Interceptor.Chain, url: HttpUrl, failures: Failures, alone: Boolean): Response? {
        val read = chain.request().method == "GET"
        var again = read
        while (true) {
            val attempt = Attempt()
            try {
                val response = chain.proceed(chain.request().at(url, attempt))
                if (!alone && response.code in NOT_THE_CORE) {
                    response.close()
                    return failed(url, failures, IOException("HTTP ${response.code}"))
                }
                hosts.answered(url, failures.urls)
                return response
            } catch (e: IOException) {
                if (chain.call().isCanceled()) {
                    if (failures.urls.isNotEmpty()) hosts.ranOut(url)
                    throw e
                }
                if (e is SessionRefreshException || (attempt.sent && !read)) throw e
                if (attempt.sent) pool.evictAll()
                if (again && e !is SSLException && (alone || (attempt.sent && e !is SocketTimeoutException))) {
                    again = false
                    continue
                }
                return failed(url, failures, e)
            }
        }
    }

    private fun failed(url: HttpUrl, failures: Failures, e: IOException): Response? {
        log("API domain ${hosts.all().indexOf(url) + 1} failed", e)
        dns.forget(url.host)
        failures.urls += url
        if (failures.first == null) failures.first = e
        return null
    }

    private fun Request.at(url: HttpUrl, attempt: Attempt): Request = newBuilder()
        .url(this.url.newBuilder().scheme(url.scheme).host(url.host).port(url.port).build())
        .tag(Attempt::class.java, attempt)
        .build()

    companion object {
        /**
         * Cloudflare could not connect to the server (521, 523), not agree on TLS with it (525, 526)
         * or not find it (530), or sends the request elsewhere: the Core never redirects. Not 520, 522
         * and 524, after which the Core may have the request.
         */
        private val NOT_THE_CORE = setOf(301, 302, 303, 307, 308, 521, 523, 525, 526, 530)

        /** Adds the domains to a client: first of the interceptors, and [ApiHostInterceptor.Attempt.sent]. */
        fun OkHttpClient.Builder.withHosts(config: ApiConfig, pool: ConnectionPool) = apply {
            interceptors().add(0, ApiHostInterceptor(config.hosts, config.dns, pool, config.log))
            // A network interceptor runs once the connection stands, right before the request goes out.
            addNetworkInterceptor { chain ->
                chain.request().tag(Attempt::class.java)?.sent = true
                chain.proceed(chain.request())
            }
        }
    }
}
