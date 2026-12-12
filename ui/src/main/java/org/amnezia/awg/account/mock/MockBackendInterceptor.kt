/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.mock

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.amnezia.awg.account.CardNumber
import java.util.UUID

/**
 * A fake RouteVPN API for debug builds without a backend URL: answers requests in memory,
 * following docs/api/backend-prompt.md, so the account screens can be built and tried before
 * the real server exists. Debug builds only (see AccountContainer); R8 removes it from release.
 *
 * Test accounts (sample values, not real credentials):
 * - `rahim@example.com` / `password123`: email account with an active subscription.
 * - Any other well-formed email: no account (identify says so).
 * - Card numbers: any 16-digit number with a valid check digit signs in, e.g. 4000 0000 0000 0002;
 *   one starting with 0000 is refused (`INVALID_CARD`), one starting with 9 has expired.
 */
class MockBackendInterceptor(private val latencyMillis: Long = 400) : Interceptor {
    private val json = Json { ignoreUnknownKeys = true }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (latencyMillis > 0) Thread.sleep(latencyMillis)
        val path = request.url.encodedPath.substringAfter("/v1/", missingDelimiterValue = "")
        val body = readBody(request)
        return when ("${request.method} $path") {
            "POST auth/identify" -> {
                val email = body.string("email")?.lowercase()
                if (email == null || !EMAIL.matches(email)) error(request, 400, "VALIDATION_ERROR", "Enter a valid email address.")
                else ok(request, """{"exists":${email == TEST_EMAIL},"email_verified":${email == TEST_EMAIL}}""")
            }
            "POST auth/login" ->
                if (body.string("email")?.lowercase() == TEST_EMAIL && body.string("password") == TEST_PASSWORD) ok(request, tokenPair(EMAIL_USER))
                else error(request, 401, "INVALID_CREDENTIALS", "Email or password is incorrect.")
            "POST auth/card" -> {
                val digits = body.string("card_number")?.let(CardNumber::normalize)
                when {
                    digits == null -> error(request, 400, "VALIDATION_ERROR", "Card number is not valid.")
                    digits.startsWith("0000") -> error(request, 401, "INVALID_CARD", "Card number is not valid.")
                    digits.startsWith("9") -> error(request, 402, "CARD_EXPIRED", "This card has expired.")
                    else -> ok(request, tokenPair(cardUser(digits.takeLast(4))))
                }
            }
            "POST auth/refresh" -> {
                val user = body.string("refresh_token")?.let(::userFromToken)
                if (user == null) error(request, 401, "INVALID_TOKEN", "Session expired.")
                else ok(request, tokenPair(user))
            }
            "POST auth/logout" -> empty(request)
            "GET me" -> withUser(request) { user ->
                ok(request, """{"id":"${user.id}","kind":"${user.kind}","email":${user.email.quoted()},"name":${user.name.quoted()},"email_verified":${user.email != null},"card_last4":${user.last4.quoted()}}""")
            }
            "GET subscription" -> withUser(request) {
                ok(request, """{"active":true,"plan":"monthly","expires_at":"2027-01-11T00:00:00Z","device_limit":3,"devices_used":1}""")
            }
            "GET locations" -> withUser(request) {
                ok(request, """{"locations":[{"country_code":"SG","country_name":"Singapore","server_count":2},{"country_code":"DE","country_name":"Germany","server_count":1}]}""")
            }
            else -> error(request, 404, "NOT_FOUND", "The mock API does not implement ${request.method} /v1/$path.")
        }
    }

    private class MockUser(val id: String, val kind: String, val email: String?, val name: String?, val last4: String?)

    private fun cardUser(last4: String) = MockUser("card-$last4", "card", null, null, last4)

    // Mock tokens encode their user so they survive an app restart: "mock-<access|refresh>.<user id>.<random>".
    private fun tokenPair(user: MockUser): String {
        val nonce = UUID.randomUUID()
        return """{"access_token":"mock-access.${user.id}.$nonce","access_expires_in":900,""" +
            """"refresh_token":"mock-refresh.${user.id}.$nonce","refresh_expires_in":2592000,""" +
            """"user":{"id":"${user.id}","kind":"${user.kind}","email":${user.email.quoted()},"name":${user.name.quoted()},"card_last4":${user.last4.quoted()}}}"""
    }

    private fun userFromToken(token: String): MockUser? {
        val parts = token.split('.')
        if (parts.size != 3 || parts[0] !in setOf("mock-access", "mock-refresh")) return null
        val id = parts[1]
        return when {
            id == EMAIL_USER.id -> EMAIL_USER
            id.startsWith("card-") && id.length == 9 -> cardUser(id.removePrefix("card-"))
            else -> null
        }
    }

    private fun withUser(request: Request, block: (MockUser) -> Response): Response {
        val token = request.header("Authorization")?.removePrefix("Bearer ")
        val user = token?.takeIf { it.startsWith("mock-access.") }?.let(::userFromToken)
            ?: return error(request, 401, "TOKEN_EXPIRED", "Access token expired.")
        return block(user)
    }

    private fun readBody(request: Request): JsonObject? {
        val buffer = Buffer()
        request.body?.writeTo(buffer) ?: return null
        return try {
            json.parseToJsonElement(buffer.readUtf8()).jsonObject
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun JsonObject?.string(key: String): String? = this?.get(key)?.jsonPrimitive?.contentOrNull

    private fun String?.quoted() = if (this == null) "null" else "\"$this\""

    private fun ok(request: Request, body: String) = respond(request, 200, body)

    private fun empty(request: Request) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(204).message("No Content")
        .body("".toResponseBody(null)).build()

    private fun error(request: Request, status: Int, code: String, message: String) =
        respond(request, status, """{"error":{"code":"$code","message":"$message"}}""")

    private fun respond(request: Request, status: Int, body: String) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(status).message("Mock")
        .body(body.toResponseBody(JSON)).build()

    private companion object {
        const val TEST_EMAIL = "rahim@example.com"
        const val TEST_PASSWORD = "password123"
        val EMAIL_USER = MockUser("user-rahim", "email", TEST_EMAIL, "Rahim", null)
        val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
        val JSON = "application/json".toMediaType()
    }
}
