/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.api

import kotlinx.serialization.json.Json
import okhttp3.CertificatePinner
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import org.amnezia.awg.account.network.NetworkProfileApi
import org.amnezia.awg.account.session.RefreshResult
import org.amnezia.awg.account.session.SessionManager
import org.amnezia.awg.account.session.TokenRefresher
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * @property baseUrl the API origin, e.g. `https://api.example.com/`; `/api/v1/` is appended.
 * @property pins SPKI pins for the API host (`sha256/…`): none, or at least two (primary and
 *   backup), so that one certificate change cannot lock every user out.
 * @property testInterceptor answers requests itself instead of the network (debug mock only).
 */
class ApiConfig(
    val baseUrl: String,
    val pins: List<String> = emptyList(),
    val userAgent: String,
    val testInterceptor: Interceptor? = null,
)

/** Builds the OkHttp clients and Retrofit services of the RouteVPN API. */
object ApiClientFactory {
    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private val jsonMediaType = "application/json".toMediaType()

    /** The API base URL with `/api/v1/` appended. HTTPS only, except loopback (local tests). */
    fun apiUrl(baseUrl: String): HttpUrl {
        val url = baseUrl.trimEnd('/').plus("/api/v1/").toHttpUrl()
        require(url.isHttps || url.host == "localhost" || url.host == "127.0.0.1") { "the API must use HTTPS" }
        return url
    }

    /** Client without session handling, used for token refresh (see [refreshClient]). */
    fun refreshApi(config: ApiConfig, base: OkHttpClient = baseClient(config)): RefreshApi =
        retrofit(config, refreshClient(config, base)).create(RefreshApi::class.java)

    /**
     * [base] with its own connection pool that keeps nothing: every refresh opens a new connection.
     * A refresh sent on a pooled connection that a network or VPN change has cut may reach the Core
     * while its answer is lost, and the refresh token works only once.
     */
    internal fun refreshClient(config: ApiConfig, base: OkHttpClient): OkHttpClient = base.newBuilder()
        .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        .withUserAgent(config)
        .withTestInterceptor(config)
        .build()

    /**
     * The API, with [session] adding the access token and refreshing it on 401. A `GET` that fails
     * on a stale connection is sent once more ([GetRetryInterceptor]); other methods never are.
     */
    fun routeApi(config: ApiConfig, session: SessionManager, base: OkHttpClient = baseClient(config)): RouteApi {
        val client = base.newBuilder()
            .addInterceptor(GetRetryInterceptor(base.connectionPool))
            .withUserAgent(config)
            .addInterceptor(session)
            .authenticator(session)
            .withTestInterceptor(config)
            .build()
        return retrofit(config, client).create(RouteApi::class.java)
    }

    /**
     * Timeouts and pinning shared by every client, and the connection pool of all but the token
     * refresh ([refreshClient]). OkHttp's own retry stays off so that no `POST` is ever sent twice;
     * `GET`s get one retry from [GetRetryInterceptor].
     */
    fun baseClient(config: ApiConfig): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
        if (config.pins.isNotEmpty()) {
            require(config.pins.size >= 2) { "pin at least two keys (primary and backup)" }
            require(config.pins.all { it.startsWith("sha256/") }) { "pins must be sha256/… SPKI hashes" }
            val host = apiUrl(config.baseUrl).host
            builder.certificatePinner(
                CertificatePinner.Builder().apply { config.pins.forEach { add(host, it) } }.build()
            )
        }
        return builder.build()
    }

    private fun retrofit(config: ApiConfig, client: OkHttpClient): Retrofit = Retrofit.Builder()
        .baseUrl(apiUrl(config.baseUrl))
        .client(client)
        .addConverterFactory(json.asConverterFactory(jsonMediaType))
        .build()

    private fun OkHttpClient.Builder.withUserAgent(config: ApiConfig) = addInterceptor { chain ->
        chain.proceed(chain.request().newBuilder().header("User-Agent", config.userAgent).build())
    }

    private fun OkHttpClient.Builder.withTestInterceptor(config: ApiConfig) =
        apply { config.testInterceptor?.let { addInterceptor(it) } }
}

/**
 * [TokenRefresher] backed by `POST /auth/refresh`. The Core answers a dead token in one way only,
 * `400` with its error envelope and `invalid_token`; nothing else ends the session, because a proxy,
 * a firewall or a hotspot's login page in between answers `4xx` too.
 */
class ApiTokenRefresher(private val api: RefreshApi, private val json: Json = ApiClientFactory.json) : TokenRefresher {
    override fun refresh(refreshToken: String): RefreshResult = try {
        val response = api.refresh(RefreshRequest(refreshToken)).execute()
        val body = response.body()?.data
        when {
            response.isSuccessful && body != null -> RefreshResult.Refreshed(body)
            response.code() == 400 && errorCode(json, response) == ErrorCodes.INVALID_TOKEN -> RefreshResult.Rejected
            else -> RefreshResult.Failed(
                status = response.code(),
                retryAfterMillis = NetworkProfileApi.retryAfterMillis(response.headers()["Retry-After"]),
            )
        }
    } catch (e: IOException) {
        RefreshResult.Failed(cause = e)
    } catch (e: RuntimeException) {
        // Malformed body (kotlinx.serialization exceptions are RuntimeExceptions).
        RefreshResult.Failed()
    }
}
