/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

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
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.AppConfigDto
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.api.VpnConfigDto
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.appinfo.AppInfo
import org.amnezia.awg.config.Config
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

    override suspend fun restoreSession() {
        restores++
    }

    override suspend fun subscription(): ApiResult<SubscriptionDto> {
        subscriptionCalls++
        onSubscription()
        return subscription
    }

    override suspend fun locations() = locations

    override suspend fun vpnConfig(location: String): ApiResult<VpnConfigDto> {
        configCalls += location
        // The property, not this function.
        return vpnConfig.invoke(location)
    }

    override suspend fun appConfig() = appConfig
}

class FakeTunnel(initial: TunnelStatus = TunnelStatus.DOWN) : TunnelGateway {
    private var real = initial
    override val status = MutableStateFlow<TunnelStatus?>(null)
    var saved: Config? = null
    var saves = 0
    var ups = 0
    var downs = 0
    var upError: Exception? = null

    /** What [up] reports: CONNECTED if the server answers at once, else CONNECTING. */
    var afterUp = TunnelStatus.CONNECTING

    override suspend fun refresh() {
        status.value = real
    }

    override suspend fun hasSavedConfig() = saved != null

    override suspend fun save(config: Config) {
        saves++
        saved = config
    }

    override suspend fun up() {
        upError?.let { throw it }
        ups++
        set(afterUp)
    }

    override suspend fun down(): Boolean {
        downs++
        set(TunnelStatus.DOWN)
        return true
    }

    fun set(value: TunnelStatus) {
        real = value
        status.value = value
    }
}

class FakeLocationPreference(var value: String = LocationOption.AUTO_CODE) : LocationPreference {
    override suspend fun get() = value

    override suspend fun set(code: String) {
        value = code
    }
}

class Harness(scope: CoroutineScope) {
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

    /** Split tunnelling as the controller reads it at each connect; counts the reads. */
    var tunnelApps: suspend () -> TunnelApps = { TunnelApps.All }
    var tunnelAppsReads = 0

    val controller by lazy {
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
        ).also { controller -> scope.launch { controller.effects.collect { effects += it } } }
    }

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
