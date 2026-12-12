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
import okio.ByteString.Companion.decodeBase64
import org.amnezia.awg.account.CardNumber
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.crypto.KeyPair
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * A fake RouteVPN API for debug builds without a backend URL: answers every request the app makes
 * in memory, following docs/api/backend-prompt.md, so the screens can be built and tried before the
 * real server exists. Debug builds only (see AccountContainer); R8 removes it from release.
 *
 * State (registrations, devices, deleted accounts) lives in this object only and is lost when
 * the app process stops. All values below are samples, not real credentials.
 *
 * Accounts (password `password123` unless stated):
 * - `rahim@example.com`: active monthly subscription, 2 other devices, limit 3.
 * - `expired@example.com`: subscription that has ended (`/vpn/config` answers SUBSCRIPTION_EXPIRED).
 * - `unverified@example.com`: registered, email not verified (login answers EMAIL_NOT_VERIFIED).
 * - Any other well-formed email: no account. `/auth/register` creates one, unverified and without
 *   a subscription; every one-time code is [OTP] (`123456`), for registration and password reset.
 * - Card numbers: any 16-digit number with a valid check digit signs in (30-day plan), e.g.
 *   4000 0000 0000 0002; one starting with 0000 is refused (INVALID_CARD), one starting with 9 has
 *   expired. Redeeming a card that starts with 9, or one already used, answers CARD_ALREADY_USED.
 *
 * Locations: SG, IN, DE, NL, US. `/vpn/config` with `US` answers NO_SERVER_AVAILABLE (to try the
 * "use AUTO" message); AUTO picks Singapore. The config is a valid AmneziaWG config without
 * `PrivateKey` (the app adds its own); its server and preshared keys are generated at run time and
 * the endpoint is 203.0.113.1:51820 (TEST-NET-3), so the tunnel comes up but never completes a handshake.
 *
 * @param keyFactory makes a random Base64 key (server public key, preshared key).
 * @param minVersionCode the `min_version_code` that `/app/config` reports.
 */
class MockBackendInterceptor(
    private val latencyMillis: Long = 400,
    private val keyFactory: () -> String = { KeyPair().publicKey.toBase64() },
    private val minVersionCode: Int = 0,
) : Interceptor {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val serverPublicKey by lazy { keyFactory() }

    private class MockSubscription(var active: Boolean, var plan: String?, var expiresAt: Instant?, val deviceLimit: Int = 3)

    private class MockDevice(val id: String, val deviceId: String, val name: String, var country: String?, var lastConfigAt: Instant?, val ip: Int, var publicKey: String? = null)

    private class MockUser(
        val id: String,
        val kind: String,
        val email: String?,
        val name: String?,
        val last4: String?,
        var password: String?,
        var verified: Boolean,
        val subscription: MockSubscription,
    ) {
        val devices = mutableListOf<MockDevice>()
    }

    /** Who a token belongs to: user and the device_id it was issued for. */
    private class Caller(val user: MockUser, val deviceId: String)

    private val users = mutableMapOf<String, MockUser>()
    private val usedCards = mutableSetOf<String>()
    private var nextDevice = 1

    init {
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val rahim = emailUser("user-rahim", "rahim@example.com", "Rahim", verified = true,
            MockSubscription(true, "monthly", now.plus(30, ChronoUnit.DAYS)))
        rahim.devices += MockDevice(newDeviceId(), "seed-phone", "Galaxy A54", "SG", now.minus(2, ChronoUnit.DAYS), ip = 2)
        rahim.devices += MockDevice(newDeviceId(), "seed-laptop", "Windows laptop", "DE", now.minus(9, ChronoUnit.DAYS), ip = 3)
        emailUser("user-expired", "expired@example.com", "Karim", verified = true,
            MockSubscription(false, "monthly", now.minus(10, ChronoUnit.DAYS)))
        emailUser("user-unverified", "unverified@example.com", null, verified = false, MockSubscription(false, null, null))
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (latencyMillis > 0) Thread.sleep(latencyMillis)
        val path = request.url.encodedPath.substringAfter("/v1/", missingDelimiterValue = "")
        val body = readBody(request)
        return synchronized(lock) { route(request, "${request.method} $path", body) }
    }

    private fun route(request: Request, route: String, body: JsonObject?): Response = when (route) {
        "POST auth/identify" -> {
            val email = body.email()
            if (email == null) validation(request, "Enter a valid email address.")
            else {
                val user = users[email]
                ok(request, """{"exists":${user != null},"email_verified":${user?.verified == true}}""")
            }
        }
        "POST auth/register" -> {
            val email = body.email()
            val password = body.string("password")
            when {
                email == null -> validation(request, "Enter a valid email address.")
                password == null || password.length < 8 -> validation(request, "Use at least 8 characters.")
                users[email] != null -> error(request, 409, "EMAIL_TAKEN", "This email already has an account.")
                else -> {
                    emailUser("user-${UUID.randomUUID()}", email, body.string("name")?.trim()?.ifEmpty { null }, verified = false, MockSubscription(false, null, null))
                        .password = password
                    respond(request, 201, "{}")
                }
            }
        }
        "POST auth/resend-otp", "POST auth/forgot-password" -> ok(request, "{}")
        "POST auth/verify-email" -> {
            val user = body.email()?.let { users[it] }
            when {
                body.string("code") != OTP || user == null -> error(request, 400, "INVALID_OTP", "The code is not correct.")
                else -> {
                    user.verified = true
                    ok(request, tokenPair(user, body.deviceId()))
                }
            }
        }
        "POST auth/reset-password" -> {
            val user = body.email()?.let { users[it] }
            val password = body.string("new_password")
            when {
                body.string("code") != OTP || user == null -> error(request, 400, "INVALID_OTP", "The code is not correct.")
                password == null || password.length < 8 -> validation(request, "Use at least 8 characters.")
                else -> {
                    user.password = password
                    ok(request, "{}")
                }
            }
        }
        "POST auth/login" -> {
            val user = body.email()?.let { users[it] }
            when {
                user == null || user.password != body.string("password") ->
                    error(request, 401, "INVALID_CREDENTIALS", "Email or password is incorrect.")
                !user.verified -> error(request, 403, "EMAIL_NOT_VERIFIED", "Verify your email first.")
                else -> ok(request, tokenPair(user, body.deviceId()))
            }
        }
        "POST auth/card" -> {
            val digits = body.string("card_number")?.let(CardNumber::normalize)
            when {
                digits == null -> validation(request, "Card number is not valid.")
                digits.startsWith("0000") -> error(request, 401, "INVALID_CARD", "Card number is not valid.")
                digits.startsWith("9") -> error(request, 402, "CARD_EXPIRED", "This card has expired.")
                else -> {
                    usedCards += digits
                    ok(request, tokenPair(cardUser(digits.takeLast(4)), body.deviceId()))
                }
            }
        }
        "POST auth/refresh" -> {
            val caller = body.string("refresh_token")?.let { callerFromToken(it, REFRESH) }
            if (caller == null) error(request, 401, "INVALID_TOKEN", "Session expired.")
            else ok(request, tokenPair(caller.user, caller.deviceId))
        }
        "POST auth/logout" -> {
            body.string("refresh_token")?.let { callerFromToken(it, REFRESH) }?.let { caller ->
                caller.user.devices.removeAll { it.deviceId == caller.deviceId }
            }
            empty(request)
        }
        "GET me" -> withCaller(request) { caller ->
            val user = caller.user
            ok(request, """{"id":"${user.id}","kind":"${user.kind}","email":${user.email.quoted()},"name":${user.name.quoted()},""" +
                """"email_verified":${user.verified && user.email != null},"card_last4":${user.last4.quoted()}}""")
        }
        "GET subscription" -> withCaller(request) { ok(request, subscriptionJson(it.user)) }
        "POST account/redeem-card" -> withCaller(request) { caller -> redeem(request, caller.user, body) }
        "DELETE account" -> withCaller(request) { caller -> deleteAccount(request, caller.user, body) }
        "GET locations" -> withCaller(request) {
            ok(request, LOCATIONS.joinToString(",", """{"locations":[""", "]}") { (code, name, count) ->
                """{"country_code":"$code","country_name":"$name","server_count":$count}"""
            })
        }
        "POST vpn/config" -> withCaller(request) { caller -> vpnConfig(request, caller, body) }
        "GET devices" -> withCaller(request) { caller ->
            ok(request, caller.user.devices.joinToString(",", """{"devices":[""", "]}") { device ->
                """{"id":"${device.id}","device_name":${device.name.quoted()},"country_code":${device.country.quoted()},""" +
                    """"last_config_at":${device.lastConfigAt?.toString().quoted()},"current":${device.deviceId == caller.deviceId}}"""
            })
        }
        "GET app/config" ->
            ok(request, """{"min_version_code":$minVersionCode,"latest_version_code":$minVersionCode,"update_url":null}""")
        else -> {
            val deviceId = route.removePrefix("DELETE devices/")
            if (deviceId != route && deviceId.isNotEmpty() && '/' !in deviceId) withCaller(request) { caller ->
                if (caller.user.devices.removeAll { it.id == deviceId }) empty(request)
                else error(request, 404, "NOT_FOUND", "No such device.")
            }
            else error(request, 404, "NOT_FOUND", "The mock API does not implement $route.")
        }
    }

    private fun redeem(request: Request, user: MockUser, body: JsonObject?): Response {
        val digits = body.string("card_number")?.let(CardNumber::normalize)
        return when {
            digits == null -> validation(request, "Card number is not valid.")
            digits.startsWith("0000") -> error(request, 401, "INVALID_CARD", "Card number is not valid.")
            digits.startsWith("9") || digits in usedCards -> error(request, 409, "CARD_ALREADY_USED", "This card has already been used.")
            else -> {
                usedCards += digits
                val sub = user.subscription
                val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
                val from = sub.expiresAt?.takeIf { it.isAfter(now) } ?: now
                sub.expiresAt = from.plus(30, ChronoUnit.DAYS)
                sub.active = true
                if (sub.plan == null) sub.plan = "monthly"
                ok(request, subscriptionJson(user))
            }
        }
    }

    private fun deleteAccount(request: Request, user: MockUser, body: JsonObject?): Response {
        val confirmed = when (user.kind) {
            "card" -> body.string("card_number")?.let(CardNumber::normalize)?.takeLast(4) == user.last4
            else -> body.string("password") != null && body.string("password") == user.password
        }
        if (!confirmed) {
            return if (user.kind == "card") error(request, 401, "INVALID_CARD", "Card number is not valid.")
            else error(request, 401, "INVALID_CREDENTIALS", "Password is incorrect.")
        }
        users.remove(user.email ?: user.id)
        return empty(request)
    }

    private fun vpnConfig(request: Request, caller: Caller, body: JsonObject?): Response {
        val user = caller.user
        val sub = user.subscription
        val country = body.string("country")
        val publicKey = body.string("public_key")
        val deviceId = body.string("device_id")
        val location = LOCATIONS.firstOrNull { it.first == country }
        return when {
            publicKey == null || publicKey.decodeBase64()?.size != Key.Format.BINARY.getLength() ||
                deviceId.isNullOrBlank() -> validation(request, "public_key and device_id are required.")
            sub.plan == null -> error(request, 402, "NO_SUBSCRIPTION", "There is no subscription on this account.")
            !sub.isActive() -> error(request, 402, "SUBSCRIPTION_EXPIRED", "Your subscription has ended.")
            country != AUTO && location == null -> error(request, 404, "COUNTRY_NOT_AVAILABLE", "This location is not available.")
            country == "US" -> error(request, 503, "NO_SERVER_AVAILABLE", "No server is available in this location.")
            else -> {
                var device = user.devices.firstOrNull { it.deviceId == deviceId }
                if (device == null && user.devices.size >= sub.deviceLimit) {
                    return error(request, 403, "DEVICE_LIMIT_REACHED", "You have reached your device limit.")
                }
                if (device == null) {
                    val ip = (2..250).first { candidate -> user.devices.none { it.ip == candidate } }
                    device = MockDevice(newDeviceId(), deviceId, body.string("device_name") ?: "Android", null, null, ip)
                    user.devices += device
                }
                val (code, name, _) = location ?: LOCATIONS.first()
                device.country = code
                device.lastConfigAt = Instant.now().truncatedTo(ChronoUnit.SECONDS)
                device.publicKey = publicKey
                val config = listOf(
                    "[Interface]",
                    "Address = 10.8.0.${device.ip}/32, fd00::${device.ip}/128",
                    "DNS = 1.1.1.1, 2606:4700:4700::1111",
                    "MTU = 1280",
                    "Jc = 4", "Jmin = 40", "Jmax = 70", "S1 = 0", "S2 = 0",
                    "H1 = 1", "H2 = 2", "H3 = 3", "H4 = 4",
                    "",
                    "[Peer]",
                    "PublicKey = $serverPublicKey",
                    "PresharedKey = ${keyFactory()}",
                    "Endpoint = 203.0.113.1:51820",
                    "AllowedIPs = 0.0.0.0/0, ::/0",
                    "PersistentKeepalive = 25",
                ).joinToString("\\n", postfix = "\\n")
                ok(request, """{"server":{"id":"mock-${code.lowercase()}-1","country_code":"$code","city":"$name"},"config":"$config"}""")
            }
        }
    }

    private fun MockSubscription.isActive() = active && expiresAt?.isAfter(Instant.now()) == true

    private fun subscriptionJson(user: MockUser): String {
        val sub = user.subscription
        val used = user.devices.size
        return """{"active":${sub.isActive()},"plan":${sub.plan.quoted()},"expires_at":${sub.expiresAt?.toString().quoted()},""" +
            """"device_limit":${sub.deviceLimit},"devices_used":$used}"""
    }

    private fun emailUser(id: String, email: String, name: String?, verified: Boolean, subscription: MockSubscription): MockUser {
        val user = MockUser(id, "email", email, name, null, TEST_PASSWORD, verified, subscription)
        users[email] = user
        return user
    }

    private fun cardUser(last4: String): MockUser = users.getOrPut("card-$last4") {
        MockUser("card-$last4", "card", null, null, last4, null, verified = false,
            MockSubscription(true, "card-30", Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(30, ChronoUnit.DAYS)))
    }

    private fun newDeviceId() = "dev-${nextDevice++}"

    // Mock tokens encode their user and device so they survive an app restart:
    // "mock-<access|refresh>.<user id>.<device_id>.<random>".
    private fun tokenPair(user: MockUser, deviceId: String): String {
        val nonce = UUID.randomUUID()
        val device = deviceId.filter { it.isLetterOrDigit() || it == '-' }.ifEmpty { "unknown" }
        return """{"access_token":"$ACCESS.${user.id}.$device.$nonce","access_expires_in":900,""" +
            """"refresh_token":"$REFRESH.${user.id}.$device.$nonce","refresh_expires_in":2592000,""" +
            """"user":{"id":"${user.id}","kind":"${user.kind}","email":${user.email.quoted()},"name":${user.name.quoted()},"card_last4":${user.last4.quoted()}}}"""
    }

    private fun callerFromToken(token: String, kind: String): Caller? {
        val parts = token.split('.')
        if (parts.size != 4 || parts[0] != kind) return null
        val id = parts[1]
        val user = when {
            id.startsWith("card-") && id.length == 9 && id.drop(5).all { it in '0'..'9' } -> cardUser(id.removePrefix("card-"))
            else -> users.values.firstOrNull { it.id == id }
        } ?: return null
        return Caller(user, parts[2])
    }

    private fun withCaller(request: Request, block: (Caller) -> Response): Response {
        val token = request.header("Authorization")?.removePrefix("Bearer ")
        val caller = token?.let { callerFromToken(it, ACCESS) }
            ?: return error(request, 401, "TOKEN_EXPIRED", "Access token expired.")
        return block(caller)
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

    private fun JsonObject?.string(key: String): String? = try {
        this?.get(key)?.jsonPrimitive?.contentOrNull
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun JsonObject?.email(): String? = string("email")?.trim()?.lowercase()?.takeIf { EMAIL.matches(it) }

    private fun JsonObject?.deviceId(): String = string("device_id") ?: "unknown"

    private fun String?.quoted() = if (this == null) "null" else "\"" + replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun ok(request: Request, body: String) = respond(request, 200, body)

    private fun validation(request: Request, message: String) = error(request, 400, "VALIDATION_ERROR", message)

    private fun empty(request: Request) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(204).message("No Content")
        .body("".toResponseBody(null)).build()

    private fun error(request: Request, status: Int, code: String, message: String) =
        respond(request, status, """{"error":{"code":"$code","message":"$message"}}""")

    private fun respond(request: Request, status: Int, body: String) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(status).message("Mock")
        .body(body.toResponseBody(JSON)).build()

    companion object {
        /** Every one-time code the mock accepts. */
        const val OTP = "123456"
        const val TEST_PASSWORD = "password123"
        private const val ACCESS = "mock-access"
        private const val REFRESH = "mock-refresh"
        private const val AUTO = "auto"
        private val LOCATIONS = listOf(
            Triple("SG", "Singapore", 3),
            Triple("IN", "India", 2),
            Triple("DE", "Germany", 2),
            Triple("NL", "Netherlands", 1),
            Triple("US", "United States", 2),
        )
        private val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
        private val JSON = "application/json".toMediaType()
    }
}
