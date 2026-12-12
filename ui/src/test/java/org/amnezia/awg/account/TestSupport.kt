/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiConfig
import org.amnezia.awg.account.api.ApiTokenRefresher
import org.amnezia.awg.account.session.SessionManager
import org.amnezia.awg.account.session.StoredSession
import org.amnezia.awg.account.session.TokenStore
import okhttp3.Interceptor

/** Stored session kept in memory; counts writes so tests can check rotation. */
class MemoryTokenStore(var stored: StoredSession? = null) : TokenStore {
    var saves = 0

    override suspend fun load() = stored

    override suspend fun save(session: StoredSession) {
        saves++
        stored = session
    }

    override suspend fun clear() {
        stored = null
    }
}

class TestAccount(
    baseUrl: String,
    val store: MemoryTokenStore = MemoryTokenStore(),
    testInterceptor: Interceptor? = null,
    device: DeviceIdentity = DeviceIdentity("device-1", "Pixel 8"),
) {
    private val config = ApiConfig(baseUrl = baseUrl, userAgent = "RouteVPN/test", testInterceptor = testInterceptor)
    private val base = ApiClientFactory.baseClient(config)
    val session = SessionManager(store, ApiTokenRefresher(ApiClientFactory.refreshApi(config, base)))
    val repository = AccountRepository(
        ApiClientFactory.routeApi(config, session, base),
        session,
        { device },
        ApiClientFactory.json,
    )
}

fun tokenPairJson(access: String, refresh: String, kind: String = "email", last4: String? = null): String {
    val email = if (kind == "email") "\"rahim@example.com\"" else "null"
    val card = if (last4 == null) "null" else "\"$last4\""
    return """{"access_token":"$access","access_expires_in":900,"refresh_token":"$refresh",""" +
        """"refresh_expires_in":2592000,"user":{"id":"u1","kind":"$kind","email":$email,"name":null,"card_last4":$card}}"""
}

/** A throw-away Curve25519 public key (Base64), not used anywhere real. */
const val TEST_PUBLIC_KEY = "vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg="

const val SUBSCRIPTION_JSON =
    """{"active":true,"plan":"monthly","expires_at":"2027-01-11T00:00:00Z","device_limit":3,"devices_used":1}"""
