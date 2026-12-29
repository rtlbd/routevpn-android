/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.amnezia.awg.account.MemoryDeviceKeys
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.api.VpnConfigDto
import org.amnezia.awg.account.network.NetworkProfileRefresher
import org.amnezia.awg.account.network.NetworkProfileRepository
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.appinfo.AppInfo
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.crypto.KeyPair
import org.amnezia.awg.splittunnel.TunnelApps

/** Server config as the Core sends it (`config.text`): no PrivateKey. Documentation addresses, throw-away key. */
val SERVER_CONFIG = """
    [Interface]
    Address = 10.8.0.5/32, fd00::5/128
    DNS = 192.0.2.53
    MTU = 1280
    Jc = 4
    Jmin = 40
    Jmax = 70
    H1 = 1
    H2 = 2
    H3 = 3
    H4 = 4

    [Peer]
    PublicKey = vBN7qyUTb5lJtWYJ8LhbPio1Z4RcyBPGnqFBGn6O6Qg=
    Endpoint = 192.0.2.1:51820
    AllowedIPs = 0.0.0.0/0, ::/0
    PersistentKeepalive = 25
""".trimIndent()

val ACTIVE_SUBSCRIPTION = SubscriptionDto(true, "monthly", "2027-01-11T00:00:00Z", 3, 1)

class FakeAccount : VpnAccountSource {
    override val session = MutableStateFlow<SessionState>(
        SessionState.SignedIn(AccountUser("u1", AccountKind.EMAIL, "user@example.com")),
    )
    var restores = 0
    var subscription: ApiResult<SubscriptionDto> = ApiResult.Success(ACTIVE_SUBSCRIPTION)
    var locations: ApiResult<List<LocationDto>> =
        ApiResult.Success(listOf(LocationDto("sg", "SG", listOf("Singapore")), LocationDto("de", "DE", listOf("Frankfurt"))))
    var appConfig: ApiResult<AppConfigDto> = ApiResult.Success(AppConfigDto(1, 1, null))

    /** Answer of a connect per location; default: a good config for the asked region. */
    var vpnConfig: suspend (String) -> ApiResult<VpnConfigDto> = { location ->
        val region = if (location == "auto") "sg" else location
        ApiResult.Success(VpnConfigDto(ServerDto(region, region.take(2).uppercase(), "City"), SERVER_CONFIG))
    }
    val configCalls = mutableListOf<String>()
    var subscriptionCalls = 0

    /** Runs before [subscription] answers (e.g. the session manager signing out on a rejected refresh). */
    var onSubscription: () -> Unit = {}

    /** While set, [restoreSession] waits for it. */
    var restoreGate: CompletableDeferred<Unit>? = null

    override suspend fun restoreSession() {
        restores++
        restoreGate?.await()
    }

    /** While set, [subscription] waits for it (the Core has not answered yet). */
    var subscriptionGate: CompletableDeferred<Unit>? = null

    override suspend fun subscription(): ApiResult<SubscriptionDto> {
        subscriptionCalls++
        onSubscription()
        subscriptionGate?.await()
        return subscription
    }

    override suspend fun locations() = locations

    override suspend fun vpnConfig(location: String): ApiResult<VpnConfigDto> {
        configCalls += location
        // The property, not this function.
        return vpnConfig.invoke(location)
    }

    override suspend fun appConfig() = appConfig

    /** The background preparation (`ConnectPreparer.run` in the app). */
    var onPrepare: suspend () -> Unit = {}
    var prepareCalls = 0

    override suspend fun prepare() {
        prepareCalls++
        onPrepare()
    }

    /** The stored copies (`AccountRepository.cached*`); none unless a test sets them. */
    var storedSubscription: SubscriptionDto? = null
    var storedLocations: List<LocationDto>? = null
    var storedServer: ServerDto? = null
    val rememberedServers = mutableListOf<ServerDto?>()

    override suspend fun cachedSubscription() = storedSubscription

    override suspend fun cachedLocations() = storedLocations

    override suspend fun lastServer() = storedServer

    override suspend fun rememberServer(server: ServerDto?) {
        rememberedServers += server
        storedServer = server
    }
}

class FakeTunnel(initial: TunnelStatus = TunnelStatus.DOWN) : TunnelGateway {
    private var real = initial
    override val status = MutableStateFlow<TunnelStatus?>(null)
    var saved: Config? = null

    /** Every config saved, in order. */
    val savedConfigs = mutableListOf<Config>()
    var saves = 0
    var ups = 0
    var downs = 0
    var upError: Exception? = null

    /** What [up] reports: CONNECTED if the server answers at once, else CONNECTING. */
    var afterUp = TunnelStatus.CONNECTING

    override suspend fun refresh() {
        status.value = real
    }

    override suspend fun hasSavedConfig() = saved != null && savedError == null

    /** The stored config exists but cannot be read. */
    var savedError: Exception? = null

    override suspend fun savedConfig(): Config? {
        savedError?.let { throw it }
        return saved
    }

    override val switchedOff = MutableStateFlow(0)

    /** The Quick Settings tile ([RouteTunnel.toggle]). */
    fun tileOff() {
        switchedOff.value++
        set(TunnelStatus.DOWN)
    }

    override suspend fun putBack(config: Config?): Boolean {
        if (!down()) return false
        storeGate?.await()
        if (saved == null) return true
        try {
            if (config != null) save(config) else saved = null
        } catch (e: Exception) {
            saved = null // As [RouteTunnel.putBack].
        }
        return true
    }

    /** Runs before a config is stored; may throw (a full disk). */
    var beforeSave: (Config) -> Unit = {}

    override suspend fun save(config: Config) {
        beforeSave(config)
        saves++
        saved = config
        savedConfigs += config
    }

    /** Runs before [up] starts the saved config; may throw. */
    var beforeUp: () -> Unit = {}

    override suspend fun up() {
        beforeUp()
        upError?.let { throw it }
        ups++
        set(afterUp)
    }

    /** While set, [down] waits for it. */
    var downGate: CompletableDeferred<Unit>? = null

    /** While set, [putBack] waits for it with the tunnel down and nothing stored yet. */
    var storeGate: CompletableDeferred<Unit>? = null

    /** [down] fails (returns false, the tunnel stays as it is). */
    var downFails = false

    override suspend fun down(): Boolean {
        downs++
        downGate?.await()
        if (downFails) return false
        set(TunnelStatus.DOWN)
        return true
    }

    fun set(value: TunnelStatus) {
        real = value
        status.value = value
    }
}

/**
 * The engine's per-peer handshakes for the local switch: a peer answers if its key (Base64) is in
 * [answering] and the tunnel runs a config with that peer; [stale] peers only have a handshake
 * from long before any switch.
 */
class FakeHandshakes(private val tunnel: FakeTunnel, private val wall: () -> Long) : HandshakeProbe {
    val answering = mutableSetOf<String>()
    val stale = mutableSetOf<String>()
    var probes = 0

    /** While set, a probe waits for it (to cancel a switch halfway). */
    var gate: CompletableDeferred<Unit>? = null

    override suspend fun latestHandshakeMillis(peer: Key): Long {
        probes++
        gate?.await()
        val running = tunnel.saved?.peers?.singleOrNull()?.publicKey
        if ((tunnel.status.value ?: TunnelStatus.DOWN) == TunnelStatus.DOWN || running != peer) return 0L
        val key = peer.toBase64()
        return when (key) {
            in answering -> wall()
            in stale -> 1L
            else -> 0L
        }
    }
}

class FakeLocationPreference(var value: String = LocationOption.AUTO_CODE) : LocationPreference {
    var recentValue: List<String> = emptyList()

    override suspend fun get() = value

    override suspend fun set(code: String) {
        value = code
        recentValue = LocationPreference.pushRecent(recentValue, code)
    }

    override suspend fun recent() = recentValue
}

class Harness(val scope: CoroutineScope) {
    val account = FakeAccount()
    val tunnel = FakeTunnel()
    val keyPair = KeyPair()
    val preference = FakeLocationPreference()
    val memory = VpnSessionMemory()
    var clock = 1_000L
    var versionCode = 5
    val effects = mutableListOf<VpnEffect>()
    var keys = DeviceKeySource { keyPair }
    var appInfo: Flow<AppInfo> = emptyFlow()

    /** Wall clock (epoch ms) for the local switch; the monotonic one is [clock]. */
    var wall = 1_800_000_000_000L

    /** Local switching; off unless a test sets it. */
    var localSwitch: LocalSwitchSource = LocalSwitchSource.OFF
    val handshakes = FakeHandshakes(tunnel) { wall }
    val logs = mutableListOf<String>()

    /** Whether the phone has a network; counts the reads. */
    var hasNetwork: () -> Boolean = { true }
    var networkReads = 0

    /** Split tunnelling as the controller reads it at each connect; counts the reads. */
    var tunnelApps: suspend () -> TunnelApps = { TunnelApps.All }
    var tunnelAppsReads = 0

    /** The DNS choice; RouteVPN's own servers unless a test sets it. */
    var dns: DnsSource = DnsSource.DEFAULT

    val controller by lazy {
        newController(scope).also { controller -> scope.launch { controller.effects.collect { effects += it } } }
    }

    fun newController(scope: CoroutineScope) =
        VpnController(
            account = account,
            keys = keys,
            tunnel = tunnel,
            locationPreference = preference,
            scope = scope,
            versionCode = versionCode,
            memory = memory,
            now = { clock },
            appInfo = appInfo,
            splitTunnel = SplitTunnelSource {
                tunnelAppsReads++
                tunnelApps()
            },
            dns = object : DnsSource {
                override suspend fun apply(config: Config) = dns.apply(config)
                override suspend fun sent() = dns.sent()
                override suspend fun restore(config: Config, sent: List<String>?) = dns.restore(config, sent)
            },
            localSwitch = localSwitch,
            handshakes = handshakes,
            network = NetworkPresence {
                networkReads++
                hasNetwork()
            },
            wallClock = { wall },
            // A test clock: waiting moves both clocks on at once.
            sleep = { millis ->
                clock += millis
                wall += millis
                yield()
            },
            log = { logs += it },
        )

    val state: VpnUiState
        get() = controller.state.value

    val notices: List<VpnNotice>
        get() = effects.filterIsInstance<VpnEffect.Notice>().map { it.notice }

    /** Starts the controller and waits until the first load is done. */
    suspend fun start() {
        controller.onVisible()
        until { !it.loading }
        settle()
    }

    suspend fun until(predicate: (VpnUiState) -> Boolean): VpnUiState =
        withTimeout(5_000) { controller.state.first(predicate) }

    /** Lets every queued coroutine run (single-threaded test dispatcher). */
    suspend fun settle() = repeat(50) { yield() }
}

/**
 * The app's source for these tests, with the real [NetworkProfileRefresher] in the harness's scope,
 * which stands for the application's.
 */
fun Harness.profileSource(repository: NetworkProfileRepository): ProfileLocalSwitchSource {
    val refresher = NetworkProfileRefresher(repository, account = emptyFlow(), tunnel = emptyFlow())
    refresher.start(scope)
    return ProfileLocalSwitchSource(repository, MemoryDeviceKeys(keyPair), refresher::onConnectRefused)
}

/** Runs [block] with a fresh [Harness] whose coroutines are cancelled at the end. */
fun vpnTest(block: suspend Harness.() -> Unit) = runBlocking {
    val job = SupervisorJob()
    val scope = CoroutineScope(coroutineContext + job)
    try {
        Harness(scope).block()
    } finally {
        job.cancel()
    }
}
