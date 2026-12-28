/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiConfig
import org.amnezia.awg.account.api.ApiTokenRefresher
import org.amnezia.awg.account.network.CachedNetworkProfile
import org.amnezia.awg.account.network.NetworkProfileCache
import org.amnezia.awg.account.network.RefreshLimits
import org.amnezia.awg.account.session.SessionManager
import org.amnezia.awg.account.session.StoredSession
import org.amnezia.awg.account.session.TokenStore
import org.amnezia.awg.account.store.AccountSnapshot
import org.amnezia.awg.account.store.AccountSnapshotCache
import org.amnezia.awg.account.store.SecretBox
import org.amnezia.awg.crypto.KeyPair
import java.security.ProviderException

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

/** The phone's key pair in memory; counts new pairs. */
class MemoryDeviceKeys(var pair: KeyPair? = null) : DeviceKeys {
    var replaced = 0

    override suspend fun current() = pair

    override suspend fun replace(): KeyPair = KeyPair().also {
        pair = it
        replaced++
    }
}

class MemoryCoreDeviceStore(@Volatile var device: CoreDevice? = null) : CoreDeviceStore {
    @Volatile
    var prepare: String? = null

    override suspend fun prepareAccount() = prepare

    override suspend fun setPrepareAccount(accountId: String?) {
        prepare = accountId
    }

    @Volatile
    var registering: String? = null

    override suspend fun registeringKey() = registering

    override suspend fun setRegisteringKey(publicKey: String?) {
        registering = publicKey
    }

    /** Runs once, just before the next [get] answers (something else happens at that moment). */
    @Volatile
    var beforeGet: (suspend () -> Unit)? = null

    override suspend fun get(): CoreDevice? {
        beforeGet?.let {
            beforeGet = null
            it()
        }
        return device
    }

    override suspend fun set(device: CoreDevice) {
        this.device = device
        registering = null
        earlier = earlier - device.publicKey
    }

    @Volatile
    var earlier: List<String> = emptyList()

    override suspend fun earlierKeys() = earlier

    override suspend fun forgetEarlierKey(publicKey: String) {
        earlier = earlier - publicKey
    }

    /** Nothing stored, as after an installation. */
    fun newPhone() {
        device = null
        prepare = null
        registering = null
        earlier = emptyList()
    }

    override suspend fun clear(leftKey: String?) {
        device = null
        prepare = null
        registering = null
        if (leftKey != null) earlier = CoreDeviceStore.withNewest(leftKey, earlier)
    }
}

/** A box whose key store has trouble: the next [failures] calls of [open] throw [error]. */
class TroubledBox(var error: Exception = ProviderException("Keystore busy")) : SecretBox {
    @Volatile
    var failures = 0

    /** [seal] throws [error] too. */
    @Volatile
    var sealFails = false
    var opens = 0

    override fun seal(plain: ByteArray): ByteArray {
        if (sealFails) throw error
        return byteArrayOf(7) + plain.map { (it.toInt() xor 0x5a).toByte() }
    }

    override fun open(sealed: ByteArray): ByteArray {
        opens++
        if (failures > 0) {
            failures--
            throw error
        }
        return sealed.copyOfRange(1, sealed.size).map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }
}

/** The stored network profile in memory; counts writes. */
class MemoryNetworkProfileCache(initial: CachedNetworkProfile? = null) : NetworkProfileCache {
    private val state = MutableStateFlow(initial)
    var saves = 0
    var clears = 0

    var entry: CachedNetworkProfile?
        get() = state.value
        set(value) {
            state.value = value
        }

    override val cached: Flow<CachedNetworkProfile?> = state

    override suspend fun get() = state.value

    override suspend fun save(entry: CachedNetworkProfile) {
        saves++
        state.value = entry
    }

    override suspend fun clear() {
        clears++
        state.value = null
    }

    /** The stored refresh limits; [clear] keeps them, as the DataStore does. */
    var storedLimits: RefreshLimits? = null

    override suspend fun limits() = storedLimits

    override suspend fun saveLimits(limits: RefreshLimits) {
        storedLimits = limits
    }
}

class TestAccount(
    baseUrl: String,
    val store: TokenStore = MemoryTokenStore(),
    testInterceptor: Interceptor? = null,
    device: DeviceIdentity = DeviceIdentity("Pixel 8", "1.0.0"),
    val keys: MemoryDeviceKeys = MemoryDeviceKeys(),
    val devices: MemoryCoreDeviceStore = MemoryCoreDeviceStore(),
    pollTimeoutMillis: Long = 1_000,
    val snapshot: MemorySnapshotCache = MemorySnapshotCache(),
    wallClock: () -> Long = { 1_800_000_000_000L },
    pollIntervalMillis: Long = 10,
    registrationWaitMillis: Long = AccountRepository.REGISTRATION_WAIT_MILLIS,
    sleep: suspend (Long) -> Unit = { delay(it) },
    log: (String, Throwable?) -> Unit = { _, _ -> },
    client: OkHttpClient.Builder.() -> Unit = {},
    elapsedClock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val config = ApiConfig(baseUrl = baseUrl, userAgent = "RouteVPN/test", testInterceptor = testInterceptor)
    private val base = ApiClientFactory.baseClient(config).newBuilder().apply(client).build()
    val session = SessionManager(store, ApiTokenRefresher(ApiClientFactory.refreshApi(config, base)), elapsedClock)
    val api = ApiClientFactory.routeApi(config, session, base)
    val repository = AccountRepository(
        api,
        session,
        { device },
        keys,
        devices,
        ApiClientFactory.json,
        pollIntervalMillis = pollIntervalMillis,
        pollTimeoutMillis = pollTimeoutMillis,
        snapshot = snapshot,
        wallClock = wallClock,
        registrationWaitMillis = registrationWaitMillis,
        sleep = sleep,
        log = log,
    )
}

/** The account snapshot in memory; [failing] makes every call throw (a broken store). */
class MemorySnapshotCache(var stored: AccountSnapshot? = null) : AccountSnapshotCache {
    var failing = false
    var clears = 0

    override suspend fun get(): AccountSnapshot? {
        if (failing) throw java.io.IOException("broken store")
        return stored
    }

    override suspend fun update(accountId: String, change: (AccountSnapshot) -> AccountSnapshot) {
        if (failing) throw java.io.IOException("broken store")
        val current = stored?.takeIf { it.accountId == accountId } ?: AccountSnapshot(accountId)
        stored = change(current).copy(accountId = accountId)
    }

    override suspend fun clear() {
        if (failing) throw java.io.IOException("broken store")
        clears++
        stored = null
    }
}

/** `{"data": …}`, as every Core success body. */
fun data(json: String) = """{"data":$json}"""

fun tokensJson(access: String, refresh: String) =
    """{"token_type":"Bearer","access_token":"$access","expires_in":900,"access_token_expires_at":"2027-01-01T00:15:00Z",""" +
        """"refresh_token":"$refresh","refresh_token_expires_at":"2027-01-31T00:00:00Z","session_id":"s-$access"}"""

/** `POST /auth/refresh` answer. */
fun tokenPairJson(access: String, refresh: String) = data(tokensJson(access, refresh))

/** `POST /auth/login` answer with tokens. */
fun loginJson(access: String, refresh: String) = data("""{"mfa_required":false,"tokens":${tokensJson(access, refresh)}}""")

/** `GET /profile` answer. */
fun profileJson(kind: String = "email", last4: String? = null, name: String? = null): String {
    val email = if (kind == "email") "rahim@example.com" else "card-0003@cards.invalid"
    val card = if (last4 == null) "null" else "\"$last4\""
    val display = if (name == null) "null" else "\"$name\""
    return data(
        """{"id":"u1","kind":"$kind","email":"$email","email_verified":true,"card_last4":$card,"status":"active",""" +
            """"display_name":$display,"locale":"en","timezone":"UTC","mfa_enabled":false,"roles":["customer"],""" +
            """"permissions":[],"created_at":"2026-01-01T00:00:00Z","last_login_at":null}""",
    )
}

/** A Core device. */
fun deviceJson(id: String, name: String = "Pixel 8", lastSeen: String? = null): String {
    val seen = if (lastSeen == null) "null" else "\"$lastSeen\""
    return """{"id":"$id","name":"$name","platform":"android","app_version":"1.0.0","status":"active","public_key":null,""" +
        """"key_id":null,"key_created_at":null,"private_key_stored":false,"last_seen_at":$seen,"revoked_at":null,""" +
        """"revoked_reason":null,"created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"}"""
}

/** A Core subscription; [devicesUsed] only for `/subscriptions/current`. */
fun subscriptionJson(status: String = "active", endsAt: String = "2027-01-11T00:00:00Z", devicesUsed: Int? = 1): String {
    val used = if (devicesUsed == null) "" else ""","devices_used":$devicesUsed"""
    return """{"id":"sub1","status":"$status","plan":{"id":"p1","code":"monthly","name":"Monthly"},"duration_days":30,""" +
        """"device_limit":3,"bandwidth_limit_bytes":null,"tier":"standard","allowed_regions":[],""" +
        """"starts_at":"2026-12-12T00:00:00Z","ends_at":"$endsAt","cancel_at_period_end":false,"suspended_at":null,""" +
        """"ended_at":null,"end_reason":null,"created_at":"2026-12-12T00:00:00Z"$used}"""
}

/** A Core connection; [active] ones carry the config (no PrivateKey). */
fun connectionJson(id: String, active: Boolean, region: String = "sg", country: String = "SG"): String {
    val config = if (!active) "null" else """{"address":"10.8.0.5/32","dns":["1.1.1.1"],"mtu":1280,"obfuscation":[],""" +
        """"server_public_key":"$TEST_PUBLIC_KEY","endpoint":"192.0.2.1:51820","allowed_ips":["0.0.0.0/0"],""" +
        """"persistent_keepalive":25,"text":"[Interface]\nAddress = 10.8.0.5/32\n"}"""
    return """{"id":"$id","device_id":"d1","status":"${if (active) "active" else "provisioning"}","address":"10.8.0.5/32",""" +
        """"address_v6":null,"server":{"region_code":"$region","country_code":"$country","city":"City"},""" +
        """"created_at":"2026-12-12T00:00:00Z","activated_at":null,"revoked_at":null,"config":$config}"""
}

/** A throw-away Curve25519 public key (Base64), not used anywhere real. */
const val TEST_PUBLIC_KEY = "vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg="

/** `GET /subscriptions/current` with an active plan. */
val SUBSCRIPTION_JSON = data(subscriptionJson())
