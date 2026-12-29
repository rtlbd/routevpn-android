/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.mock

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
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
import okio.ByteString.Companion.toByteString
import org.amnezia.awg.account.CardNumber
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.crypto.KeyPair
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * A fake RouteVPN Core API for debug builds without a backend URL: answers every request the app
 * makes in memory, following docs/api/core-api.md (the `{"data": …}` envelope, the Core's error
 * codes), so the screens can be tried without a server. Debug builds only (see AccountContainer);
 * R8 removes it from release.
 *
 * State (registrations, devices, deleted accounts) lives in this object only and is lost when
 * the app process stops. All values below are samples, not real credentials.
 *
 * Accounts (password `password123` unless stated):
 * - `rahim@example.com`: active monthly subscription, 2 other devices, limit 3.
 * - `expired@example.com`: subscription that has ended (connecting answers `subscription_required`).
 * - `unverified@example.com`: registered, e-mail not confirmed (identify sends it to the code step).
 * - `staff@example.com`: has two-factor authentication (login answers `mfa_required`).
 * - Any other well-formed e-mail: no account. `/auth/register` creates one, unconfirmed and without
 *   a subscription; every one-time code is [OTP] (`123456`), for confirmation and password reset.
 * - Card numbers: any 12-digit number with a valid check digit signs in (30-day plan), e.g.
 *   4000 0000 0003; one starting with 0000 or 9 cannot be used (`invalid_card`), and a card
 *   redeemed by an e-mail account answers `card_in_use`.
 *
 * Regions: sg, in, de, nl, us, us-west. `us` answers `no_server_available` (to try the "use AUTO"
 * message); `nl` is not in the plan (`allowed: false`). AUTO picks Singapore. A new connection is
 * `provisioning` until it is read once; one made with `prepare: true` is active for the next normal
 * connect (`200`, the same connection). The config is a valid AmneziaWG config without
 * `PrivateKey` (the app adds its own); its server and preshared keys are generated at run time and
 * the endpoint is 203.0.113.1:51820 (TEST-NET-3), so the tunnel comes up but never completes a
 * handshake.
 *
 * `/app/config` sends sample `links` (all six, `https://example.com/…`, see [SAMPLE_LINKS]) and
 * `about` (an English and a Bengali tagline, company "Route Technologies"), so debug builds and the
 * emulator show the full account menu, `login` (a maintenance notice and an offer, [SAMPLE_LOGIN]),
 * `home` (an offer on the VPN screen, [SAMPLE_HOME]), `pages` (FAQ, privacy and terms written,
 * [SAMPLE_PAGES], answered by `/app/pages/{page}`) and `features` with `local_switching` and `prepare_connect` on.
 *
 * `GET /devices/{id}/network` (fleet network profile, ADR-0048) answers `404` until the device's
 * first connect, and while the subscription is not current; then a fixed profile: address
 * `10.200.0.<n>/32`, the plan's regions except `us` (no server) and `nl` (not in the plan), two
 * Singapore servers ([NETWORK_SERVERS]), sample obfuscation values, endpoints on TEST-NET-3 and
 * server keys derived from fixed text (no real server), each with its `auto_rank` (a Singapore server
 * first): as none of them completes a handshake, Auto tries three of them for 3 s each before it
 * asks `POST /vpn/connect`. It sends an `ETag` (quoted SHA-256 of the body) and answers `304` to a
 * matching `If-None-Match`.
 *
 * @param keyFactory makes a random Base64 key (server public key, preshared key).
 * @param minVersionCode the `min_version_code` that `/app/config` reports.
 * @param appInfo false makes `/app/config` answer like a Core older than `links`/`about` (no such keys).
 */
class MockBackendInterceptor(
    private val latencyMillis: Long = 400,
    private val keyFactory: () -> String = { KeyPair().publicKey.toBase64() },
    private val minVersionCode: Int = 0,
    private val appInfo: Boolean = true,
) : Interceptor {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val serverPublicKey by lazy { keyFactory() }

    private class MockSubscription(var active: Boolean, var plan: String?, var endsAt: Instant?, val deviceLimit: Int = 3)

    private class MockDevice(val id: String, val name: String, val publicKey: String?, var lastSeenAt: Instant?, val ip: Int) {
        /** Set by the first connect: the device then has a fleet address and a network profile. */
        var fleetAddress = false
    }

    private class MockConnection(val id: String, val device: MockDevice, val region: Region, var status: String, val prepared: Boolean)

    private class MockUser(
        val id: String,
        val kind: String,
        val email: String?,
        var name: String?,
        val last4: String?,
        var password: String?,
        var verified: Boolean,
        val subscription: MockSubscription,
        val twoFactor: Boolean = false,
    ) {
        val devices = mutableListOf<MockDevice>()
        val redeemed = mutableSetOf<String>()
    }

    private data class Region(val code: String, val country: String, val city: String, val allowed: Boolean = true, val load: String = "low")

    private val users = mutableMapOf<String, MockUser>()
    private val cardOwners = mutableMapOf<String, MockUser>()
    private val usedKeys = mutableSetOf<String>()
    private val connections = mutableMapOf<String, MockConnection>()
    private val revokedSessions = mutableSetOf<String>()
    private var nextDevice = 1

    init {
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val rahim = emailUser("user-rahim", "rahim@example.com", "Rahim", verified = true,
            MockSubscription(true, "Monthly", now.plus(30, ChronoUnit.DAYS)))
        rahim.devices += MockDevice(newDeviceId(), "Galaxy A54", null, now.minus(2, ChronoUnit.DAYS), ip = 2)
        rahim.devices += MockDevice(newDeviceId(), "Windows laptop", null, now.minus(9, ChronoUnit.DAYS), ip = 3)
        emailUser("user-expired", "expired@example.com", "Karim", verified = true,
            MockSubscription(false, "Monthly", now.minus(10, ChronoUnit.DAYS)))
        emailUser("user-unverified", "unverified@example.com", null, verified = false, MockSubscription(false, null, null))
        users["staff@example.com"] = MockUser("user-staff", "email", "staff@example.com", "Staff", null, TEST_PASSWORD,
            verified = true, MockSubscription(false, null, null), twoFactor = true)
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (latencyMillis > 0) Thread.sleep(latencyMillis)
        val path = request.url.encodedPath.substringAfter("/api/v1/", missingDelimiterValue = "")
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
                password == null || password.codePointCount(0, password.length) < 12 -> validation(request, "Use at least 12 characters.")
                else -> {
                    // Like the Core: the same answer whether or not the address is registered.
                    if (users[email] == null) {
                        emailUser("user-${UUID.randomUUID()}", email, null, verified = false, MockSubscription(false, null, null))
                            .password = password
                    }
                    empty(request, 202)
                }
            }
        }
        "POST auth/resend-code", "POST auth/forgot-password" -> empty(request, 202)
        "POST auth/verify-email/code" -> {
            // Like the Core: a code confirms only an unconfirmed address, and whoever confirms it
            // owns the account, with the password sent along or none.
            val user = body.email()?.let { users[it] }
            val password = body.string("password")
            when {
                body.string("code") != OTP || user == null || user.verified -> invalidCode(request)
                password != null && password.codePointCount(0, password.length) < 12 -> validation(request, "Use at least 12 characters.")
                else -> {
                    user.password = password
                    user.verified = true
                    ok(request, tokenPair(user))
                }
            }
        }
        "POST auth/reset-password/code" -> {
            val user = body.email()?.let { users[it] }
            val password = body.string("new_password")
            when {
                body.string("code") != OTP || user == null -> invalidCode(request)
                password == null || password.codePointCount(0, password.length) < 12 -> validation(request, "Use at least 12 characters.")
                else -> {
                    user.password = password
                    user.verified = true
                    empty(request)
                }
            }
        }
        "POST auth/login" -> {
            val user = body.email()?.let { users[it] }
            when {
                user == null || user.password != body.string("password") ->
                    error(request, 401, "invalid_credentials", "invalid e-mail address or password")
                user.twoFactor -> ok(request, """{"mfa_required":true,"mfa":{"challenge_token":"mock-challenge"}}""")
                else -> ok(request, """{"mfa_required":false,"tokens":${tokenPair(user)}}""")
            }
        }
        "POST auth/refresh" -> {
            val caller = body.string("refresh_token")?.let { callerFromToken(it, REFRESH) }
            if (caller == null) error(request, 400, "invalid_token", "the refresh token is invalid, expired or revoked")
            else ok(request, tokenPair(caller.first, caller.second))
        }
        "POST auth/logout" -> withSession(request) { _, session ->
            revokedSessions += session
            empty(request)
        }
        "POST cards/activate" -> activateCard(request, body)
        "GET profile" -> withCaller(request) { ok(request, profileJson(it)) }
        "PATCH profile" -> withCaller(request) { user ->
            user.name = body.string("display_name")?.trim()?.ifEmpty { null }
            ok(request, profileJson(user))
        }
        "POST profile/delete" -> withCaller(request) { user -> deleteAccount(request, user, body) }
        "GET subscriptions/current" -> withCaller(request) { user ->
            ok(request, if (user.subscription.isCurrent()) subscriptionJson(user, withDevices = true) else "null")
        }
        "GET subscriptions" -> withCaller(request) { user ->
            ok(request, if (user.subscription.plan == null) "[]" else "[${subscriptionJson(user, withDevices = false)}]")
        }
        "POST cards/redeem" -> withCaller(request) { user -> redeem(request, user, body) }
        "GET devices" -> withCaller(request) { user ->
            ok(request, user.devices.joinToString(",", "[", "]") { deviceJson(it) })
        }
        "POST devices" -> withCaller(request) { user -> registerDevice(request, user, body) }
        "GET vpn/servers" -> withCaller(request) {
            ok(request, REGIONS.joinToString(",", "[", "]") { region ->
                """{"region_code":"${region.code}","country_code":"${region.country}","cities":["${region.city}"],""" +
                    """"load":"${region.load}","allowed":${region.allowed}}"""
            })
        }
        "POST vpn/connect" -> withCaller(request) { user -> connect(request, user, body) }
        "GET app/config" -> ok(request, appConfigJson())
        "GET app/pages/faq", "GET app/pages/privacy", "GET app/pages/terms" -> {
            val page = SAMPLE_PAGES[route.substringAfterLast('/')].takeIf { appInfo }
            if (page == null) error(request, 404, "not_found", "resource not found") else ok(request, page)
        }
        else -> when {
            route.startsWith("DELETE devices/") -> withCaller(request) { user ->
                val id = route.removePrefix("DELETE devices/")
                if (user.devices.removeAll { it.id == id }) empty(request)
                else error(request, 404, "not_found", "resource not found")
            }
            route.startsWith("GET devices/") && route.endsWith("/network") -> withCaller(request) { user ->
                networkProfile(request, user, route.removePrefix("GET devices/").removeSuffix("/network"))
            }
            route.startsWith("GET vpn/connections/") -> withCaller(request) { user ->
                val connection = connections[route.removePrefix("GET vpn/connections/")]
                    ?.takeIf { it.device in user.devices }
                if (connection == null) {
                    error(request, 404, "not_found", "resource not found")
                } else {
                    val json = connectionJson(connection)
                    // Confirmed by the "server" once the app has looked at it.
                    connection.status = STATUS_ACTIVE
                    ok(request, json)
                }
            }
            else -> error(request, 404, "not_found", "The mock API does not implement $route.")
        }
    }

    private fun activateCard(request: Request, body: JsonObject?): Response {
        val digits = body.string("code")?.let(CardNumber::normalize)
        val device = try {
            body?.get("device")?.jsonObject
        } catch (e: IllegalArgumentException) {
            null
        }
        val publicKey = device.string("public_key")
        return when {
            digits == null || digits.startsWith("0000") || digits.startsWith("9") ->
                error(request, 422, "invalid_card", "the card number is not valid")
            device != null && (!validKey(publicKey) || device.string("name").isNullOrBlank()) -> validation(request, "device is not valid")
            cardOwners[digits]?.kind == "email" ->
                error(request, 409, "card_in_use", "this card belongs to an e-mail account; sign in to that account")
            else -> {
                val existing = cardOwners[digits]
                val user = existing ?: cardUser(digits)
                // Like the Core: the account keeps its devices; a new one only if one was sent and fits the plan.
                val created = if (publicKey == null || user.devices.size >= user.subscription.deviceLimit) null
                else MockDevice(newDeviceId(), device.string("name") ?: "Android", publicKey, null, ip = nextIp(user)).also {
                    user.devices += it
                    usedKeys += publicKey
                }
                respond(
                    request,
                    if (existing == null) 201 else 200,
                    """{"data":{"tokens":${tokenPair(user)},"device":${created?.let { deviceJson(it) }},""" +
                        """"subscription":${subscriptionJson(user, withDevices = false)},"rebound":${existing != null}}}""",
                )
            }
        }
    }

    private fun redeem(request: Request, user: MockUser, body: JsonObject?): Response {
        val digits = body.string("code")?.let(CardNumber::normalize)
        return when {
            digits == null || digits.startsWith("0000") || digits.startsWith("9") || cardOwners[digits] != null ->
                error(request, 422, "invalid_card", "the card number is not valid")
            else -> {
                cardOwners[digits] = user
                user.redeemed += digits
                val sub = user.subscription
                val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
                val from = sub.endsAt?.takeIf { it.isAfter(now) } ?: now
                sub.endsAt = from.plus(30, ChronoUnit.DAYS)
                sub.active = true
                if (sub.plan == null) sub.plan = "Monthly"
                ok(request, """{"card_id":"${UUID.randomUUID()}","created":true,"subscription":${subscriptionJson(user, withDevices = false)}}""")
            }
        }
    }

    private fun deleteAccount(request: Request, user: MockUser, body: JsonObject?): Response {
        if (user.kind == "card") {
            val digits = body.string("card_code")?.let(CardNumber::normalize)
            if (digits == null || digits !in user.redeemed) return error(request, 422, "invalid_card", "the card number is not valid")
        } else if (body.string("password") == null || body.string("password") != user.password) {
            return error(request, 401, "invalid_credentials", "the password is incorrect")
        }
        users.remove(user.email ?: user.id)
        cardOwners.values.removeAll { it === user }
        return empty(request)
    }

    private fun registerDevice(request: Request, user: MockUser, body: JsonObject?): Response {
        val publicKey = body.string("public_key")
        val sub = user.subscription
        return when {
            !validKey(publicKey) || body.string("name").isNullOrBlank() || body.string("platform") != "android" ->
                validation(request, "name, platform and public_key are required")
            !sub.isCurrent() -> error(request, 403, "subscription_required", "an active subscription is required")
            publicKey in usedKeys -> error(request, 409, "conflict", "this public key is already registered; generate a new key pair")
            user.devices.size >= sub.deviceLimit ->
                error(request, 409, "device_limit_reached", "the subscription's device limit (${sub.deviceLimit}) is reached; revoke a device first")
            else -> {
                val device = MockDevice(newDeviceId(), body.string("name") ?: "Android", publicKey, null, ip = nextIp(user))
                user.devices += device
                usedKeys += publicKey!!
                respond(request, 201, """{"data":${deviceJson(device)}}""")
            }
        }
    }

    private fun connect(request: Request, user: MockUser, body: JsonObject?): Response {
        val device = user.devices.firstOrNull { it.id == body.string("device_id") }
        val code = body.string("region_code")?.lowercase()
        val region = if (code == null) REGIONS.first() else REGIONS.firstOrNull { it.code == code }
        val prepare = body?.get("prepare")?.jsonPrimitive?.booleanOrNull == true
        val ready = connections.values.firstOrNull { it.device === device && it.prepared && it.region == region }
        return when {
            device == null -> error(request, 404, "not_found", "resource not found")
            !user.subscription.isCurrent() -> error(request, 403, "subscription_required", "an active subscription is required")
            region == null || !region.allowed -> error(request, 403, "forbidden", "the region is not included in your plan")
            region.code == "us" -> error(request, 503, "no_server_available", "no VPN server is available right now; retry later")
            ready != null -> {
                ready.status = STATUS_ACTIVE
                respond(request, 200, """{"data":${connectionJson(ready)}}""")
            }
            else -> {
                if (!prepare) device.lastSeenAt = Instant.now().truncatedTo(ChronoUnit.SECONDS)
                device.fleetAddress = true
                val connection = MockConnection("conn-${UUID.randomUUID()}", device, region, STATUS_PROVISIONING, prepare)
                connections.values.removeAll { it.device === device }
                connections[connection.id] = connection
                respond(request, 201, """{"data":${connectionJson(connection)}}""")
            }
        }
    }

    private fun appConfigJson(): String {
        val versions = """{"platform":"android","min_version_code":$minVersionCode,"latest_version_code":$minVersionCode,"update_url":null"""
        if (!appInfo) return "$versions}"
        val links = SAMPLE_LINKS.entries.joinToString(",", "{", "}") { (key, url) -> "\"$key\":${url.quoted()}" }
        val about = """{"tagline":{"en":${SAMPLE_TAGLINE_EN.quoted()},"bn":${SAMPLE_TAGLINE_BN.quoted()}},""" +
            """"company":${SAMPLE_COMPANY.quoted()}}"""
        return """$versions,"links":$links,"about":$about,"login":$SAMPLE_LOGIN,"home":$SAMPLE_HOME,"pages":$SAMPLE_PAGE_VERSIONS,"features":{"local_switching":true,"prepare_connect":true}}"""
    }

    /**
     * Like the Core: one `404` for every "no profile" case (another account's device, no connect
     * yet, no current subscription); otherwise the profile with its `ETag`, or `304`.
     */
    private fun networkProfile(request: Request, user: MockUser, deviceId: String): Response {
        val device = user.devices.firstOrNull { it.id == deviceId }
        val endsAt = user.subscription.endsAt
        if (device == null || !device.fleetAddress || !user.subscription.isCurrent() || endsAt == null) {
            return error(request, 404, "not_found", "resource not found")
        }
        val servers = NETWORK_SERVERS.joinToString(",", "[", "]") { server ->
            val region = REGIONS.first { it.code == server.region }
            val obfuscation = server.obfuscation.joinToString(",", "[", "]") { (key, value) -> """{"key":"$key","value":"$value"}""" }
            """{"region_code":"${region.code}","country_code":"${region.country}","city":"${region.city}",""" +
                """"endpoint":"${server.endpoint}","server_public_key":"${mockServerKey(server.endpoint)}","obfuscation":$obfuscation,"auto_rank":${server.autoRank}}"""
        }
        val data = """{"device_id":"${device.id}","address":"10.200.0.${device.ip}/32","address_v6":null,""" +
            """"dns":["1.1.1.1","1.0.0.1"],"mtu":1280,"persistent_keepalive":25,"allowed_ips":["0.0.0.0/0","::/0"],""" +
            """"expires_at":"$endsAt","servers":$servers}"""
        val etag = "\"" + MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).joinToString("") { "%02x".format(it) } + "\""
        val sent = request.header("If-None-Match")
        val matches = sent != null && sent.split(',').map { it.trim().removePrefix("W/") }.any { it == "*" || it == etag }
        val builder = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).message("Mock")
            .header("ETag", etag).header("Cache-Control", "private, no-store").header("Vary", "Authorization")
        return if (matches) {
            builder.code(304).body("".toResponseBody(null)).build()
        } else {
            builder.code(200).body("""{"data":$data}""".toResponseBody(JSON)).build()
        }
    }

    /** A fixed, valid-looking server public key for [seed] (SHA-256 of it): no real server holds it. */
    private fun mockServerKey(seed: String): String =
        MessageDigest.getInstance("SHA-256").digest("routevpn-mock-server:$seed".toByteArray()).toByteString().base64()

    private fun connectionJson(connection: MockConnection): String {
        val region = connection.region
        val config = if (connection.status != STATUS_ACTIVE) "null" else {
            val ip = connection.device.ip
            val text = listOf(
                "[Interface]",
                "Address = 10.8.0.$ip/32, fd00::$ip/128",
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
            """{"text":"$text"}"""
        }
        return """{"id":"${connection.id}","device_id":"${connection.device.id}","status":"${connection.status}",""" +
            """"server":{"region_code":"${region.code}","country_code":"${region.country}","city":"${region.city}"},""" +
            """"config":$config}"""
    }

    private fun MockSubscription.isCurrent() = active && endsAt?.isAfter(Instant.now()) == true

    private fun subscriptionJson(user: MockUser, withDevices: Boolean): String {
        val sub = user.subscription
        val status = if (sub.isCurrent()) "active" else "expired"
        val devices = if (withDevices) ""","devices_used":${user.devices.size}""" else ""
        return """{"id":"sub-${user.id}","status":"$status","plan":{"id":"plan-1","code":"monthly","name":${sub.plan.quoted()}},""" +
            """"device_limit":${sub.deviceLimit},"ends_at":${sub.endsAt?.toString().quoted()}$devices}"""
    }

    private fun profileJson(user: MockUser): String =
        """{"id":"${user.id}","kind":"${user.kind}","email":${(user.email ?: "${user.id}@cards.invalid").quoted()},""" +
            """"email_verified":${user.verified},"card_last4":${user.last4.quoted()},""" +
            """"status":"${if (user.verified || user.kind == "card") "active" else "pending_verification"}",""" +
            """"display_name":${user.name.quoted()}}"""

    private fun deviceJson(device: MockDevice): String =
        """{"id":"${device.id}","name":${device.name.quoted()},"platform":"android","status":"active",""" +
            """"last_seen_at":${device.lastSeenAt?.toString().quoted()},"created_at":"2026-01-01T00:00:00Z","public_key":${device.publicKey.quoted()}}"""

    private fun emailUser(id: String, email: String, name: String?, verified: Boolean, subscription: MockSubscription): MockUser {
        val user = MockUser(id, "email", email, name, null, TEST_PASSWORD, verified, subscription)
        users[email] = user
        return user
    }

    private fun cardUser(digits: String): MockUser {
        val user = MockUser("card-${digits.takeLast(4)}-${UUID.randomUUID()}", "card", null, null, digits.takeLast(4), null,
            verified = false, MockSubscription(true, "Card 30 days", Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(30, ChronoUnit.DAYS), deviceLimit = 1))
        users[user.id] = user
        cardOwners[digits] = user
        user.redeemed += digits
        return user
    }

    private fun nextIp(user: MockUser) = (2..250).first { candidate -> user.devices.none { it.ip == candidate } }

    private fun newDeviceId() = "00000000-0000-4000-8000-${(nextDevice++).toString().padStart(12, '0')}"

    private fun validKey(key: String?) = key != null && key.decodeBase64()?.size == Key.Format.BINARY.getLength()

    // Mock tokens name their user and session: "mock-<access|refresh>.<user id>.<session>".
    private fun tokenPair(user: MockUser, session: String = UUID.randomUUID().toString()): String =
        """{"token_type":"Bearer","access_token":"$ACCESS.${user.id}.$session","expires_in":900,""" +
            """"refresh_token":"$REFRESH.${user.id}.$session","session_id":"$session"}"""

    private fun callerFromToken(token: String, kind: String): Pair<MockUser, String>? {
        val parts = token.split('.')
        if (parts.size != 3 || parts[0] != kind || parts[2] in revokedSessions) return null
        val user = users.values.firstOrNull { it.id == parts[1] } ?: return null
        return user to parts[2]
    }

    private fun withSession(request: Request, block: (MockUser, String) -> Response): Response {
        val token = request.header("Authorization")?.removePrefix("Bearer ")
        val caller = token?.let { callerFromToken(it, ACCESS) }
            ?: return error(request, 401, "unauthenticated", "authentication required")
        return block(caller.first, caller.second)
    }

    private fun withCaller(request: Request, block: (MockUser) -> Response): Response =
        withSession(request) { user, _ -> block(user) }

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

    /** `{"data": …}` with status 200. */
    private fun ok(request: Request, data: String) = respond(request, 200, """{"data":$data}""")

    private fun validation(request: Request, message: String) = error(request, 422, "validation_failed", message)

    private fun invalidCode(request: Request) = error(request, 401, "invalid_login_code", "the code is invalid or expired; ask for a new one")

    private fun empty(request: Request, status: Int = 204) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(status).message("Mock")
        .body("".toResponseBody(null)).build()

    private fun error(request: Request, status: Int, code: String, message: String) =
        respond(request, status, """{"error":{"code":"$code","message":"$message","request_id":"mock"}}""")

    private fun respond(request: Request, status: Int, body: String) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(status).message("Mock")
        .body(body.toResponseBody(JSON)).build()

    companion object {
        /** Every one-time code the mock accepts. */
        const val OTP = "123456"

        /** `/app/config` `links`: samples on example.com (not real pages). */
        val SAMPLE_LINKS: Map<String, String> = mapOf(
            "renew" to "https://example.com/renew",
            "support" to "https://example.com/support",
            "faq" to "https://example.com/faq",
            "privacy" to "https://example.com/privacy",
            "terms" to "https://example.com/terms",
            "website" to "https://example.com/",
        )
        const val SAMPLE_TAGLINE_EN = "Fast, private internet wherever you are"
        const val SAMPLE_TAGLINE_BN = "যেখানেই থাকুন, দ্রুত ও নিরাপদ ইন্টারনেট"
        const val SAMPLE_COMPANY = "Route Technologies"

        /** The login screen's notice and banner, as in the approved design. */
        const val SAMPLE_LOGIN = """{"notice":{"text":{"en":"Maintenance tonight, 2–3 AM","bn":"আজ রাত ২টা–৩টা মেইনটেন্যান্স"},""" +
            """"url":null,"ends_at":null},""" +
            """"banner":{"style":"offer","icon":"moon","country_code":null,"title":{"en":"Eid offer","bn":"ঈদ অফার"},""" +
            """"text":{"en":"20% off all plans","bn":"সব প্ল্যানে ২০% ছাড়"},"url":"https://example.com/offer","ends_at":null}}"""

        /** The VPN screen's banner, as in the approved design. */
        const val SAMPLE_HOME = """{"banner":{"style":"offer","icon":"moon","country_code":null,""" +
            """"title":{"en":"Eid offer","bn":"ঈদ অফার"},"text":{"en":"20% off when you renew","bn":"রিনিউ করলে ২০% ছাড়"},""" +
            """"url":"https://example.com/offer","ends_at":null}}"""

        const val SAMPLE_PAGE_VERSIONS = """{"faq":4,"privacy":3,"terms":2}"""

        /** `/app/pages/{page}` by name. Samples, not RouteVPN's real policy. */
        val SAMPLE_PAGES: Map<String, String> = mapOf(
            "faq" to page(
                "faq", 4,
                Section(
                    "It does not connect. What can I do?", "কানেক্ট হচ্ছে না, কী করব?",
                    "Choose another location and connect again.\nIf that does not help:\n- check the phone's internet\n- restart the phone",
                    "অন্য একটা লোকেশন বেছে আবার কানেক্ট করুন।\nতাতেও না হলে:\n- ফোনের ইন্টারনেট ঠিক আছে কি না দেখুন\n- ফোনটা একবার রিস্টার্ট দিন",
                ),
                Section(
                    "How many devices can I use at once?", "একসাথে কয়টা ডিভাইসে চলবে?",
                    "As many as your plan includes. Devices in the menu shows them.",
                    "আপনার প্ল্যানে যতটা আছে ততটা। মেনুর ডিভাইস পাতায় দেখা যায়।",
                ),
                Section(
                    "Which server should I choose?", "কোন সার্ভার বেছে নেব?",
                    "Auto picks a fast one for you.", "অটো নিজে থেকেই দ্রুত সার্ভার বেছে নেয়।",
                ),
                Section(
                    "Can some apps stay outside the VPN, for example my bank's app or a game that needs the local network?",
                    "কিছু অ্যাপ, যেমন ব্যাংকের অ্যাপ বা লোকাল নেটওয়ার্ক লাগে এমন গেম, কি VPN ছাড়া চালানো যায়?",
                    "Yes: Split tunnelling in the menu.", "হ্যাঁ, মেনুর স্প্লিট টানেলিং থেকে।",
                ),
                Section("I forgot my password.", null, "Tap \"Forgot password?\" on the login screen.", null),
            ),
            "privacy" to page(
                "privacy", 3,
                Section(
                    "What we keep", "আমরা যা রাখি",
                    "- Your name, email address and plan\n- Login and connection times, IP address, country and city\n- The device's name and how much data it used",
                    "- নাম, ইমেইল ঠিকানা আর প্ল্যান\n- লগইন ও কানেক্টের সময়, IP ঠিকানা, দেশ ও শহর\n- ডিভাইসের নাম আর কত ডেটা লেগেছে",
                ),
                Section(
                    "What we do not keep", "আমরা যা রাখি না",
                    "Any record of the websites or apps you use.", "আপনি কোন ওয়েবসাইট বা অ্যাপ ব্যবহার করেন, তার কোনো রেকর্ড।",
                ),
                Section(
                    "To delete your data", "তথ্য মুছতে চাইলে",
                    "You can delete your account from the menu.", "মেনু থেকে অ্যাকাউন্ট মুছতে পারবেন।",
                ),
            ),
            "terms" to page(
                "terms", 2,
                Section(
                    "1. Account", "১. অ্যাকাউন্ট",
                    "Give a correct email. Do not share your password or card number.",
                    "সঠিক ইমেইল দিন। পাসওয়ার্ড বা কার্ড নম্বর কাউকে দেবেন না।",
                ),
                Section(
                    "2. Devices", "২. ডিভাইস",
                    "It works on as many devices at once as your plan includes.",
                    "আপনার প্ল্যানে যতটা ডিভাইস আছে, একসাথে ততটাতেই চলবে।",
                ),
            ),
        )

        private fun String?.quoted() =
            if (this == null) "null" else "\"" + replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

        private class Section(val titleEn: String, val titleBn: String?, val textEn: String, val textBn: String?)

        private fun page(name: String, version: Int, vararg sections: Section): String {
            val list = sections.joinToString(",", "[", "]") {
                """{"title":{"en":${it.titleEn.quoted()},"bn":${it.titleBn.quoted()}},""" +
                    """"text":{"en":${it.textEn.quoted()},"bn":${it.textBn.quoted()}}}"""
            }
            return """{"page":"$name","version":$version,"updated_at":"2026-12-20T10:00:00Z","sections":$list}"""
        }

        const val TEST_PASSWORD = "password123"
        private const val ACCESS = "mock-access"
        private const val REFRESH = "mock-refresh"
        private const val STATUS_ACTIVE = "active"
        private const val STATUS_PROVISIONING = "provisioning"
        private val REGIONS = listOf(
            Region("sg", "SG", "Singapore"),
            Region("in", "IN", "Mumbai", load = "medium"),
            Region("de", "DE", "Frankfurt"),
            Region("nl", "NL", "Amsterdam", allowed = false),
            Region("us", "US", "New York", load = "high"),
            Region("us-west", "US", "Los Angeles", load = "medium"),
        )
        private class NetworkServer(
            val region: String,
            val endpoint: String,
            val autoRank: Int,
            val obfuscation: List<Pair<String, String>>,
        )

        private fun obfuscation(jc: Int, s1: Int, h: Long) = listOf(
            "Jc" to "$jc", "Jmin" to "40", "Jmax" to "70", "S1" to "$s1", "S2" to "88",
            "H1" to "${h + 1}", "H2" to "${h + 2}", "H3" to "${h + 3}", "H4" to "${h + 4}",
        )

        /** The mock's fleet: two Singapore servers, then one in each other region the plan includes (not `us`). */
        private val NETWORK_SERVERS = listOf(
            NetworkServer("sg", "203.0.113.1:51820", 2, obfuscation(4, 52, 1_418_453_080L)),
            NetworkServer("sg", "203.0.113.2:51820", 1, obfuscation(5, 60, 1_518_453_080L)),
            NetworkServer("in", "203.0.113.3:51820", 3, obfuscation(4, 52, 1_618_453_080L)),
            NetworkServer("de", "203.0.113.4:51820", 5, obfuscation(6, 44, 1_718_453_080L)),
            NetworkServer("us-west", "203.0.113.5:51820", 4, obfuscation(4, 52, 1_818_453_080L)),
        )
        private val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
        private val JSON = "application/json".toMediaType()
    }
}
