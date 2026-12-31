/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.amnezia.awg.Application
import org.amnezia.awg.BuildConfig
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiConfig
import org.amnezia.awg.account.api.ApiHosts
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ApiTokenRefresher
import org.amnezia.awg.account.api.RouteApi
import org.amnezia.awg.account.mock.MockBackendInterceptor
import org.amnezia.awg.account.network.NetworkProfileApi
import org.amnezia.awg.account.network.NetworkProfileRefresher
import org.amnezia.awg.account.network.NetworkProfileRepository
import org.amnezia.awg.account.network.NetworkProfileStore
import org.amnezia.awg.account.network.RouteTunnelLink
import org.amnezia.awg.account.session.SessionManager
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.account.store.AccountSnapshotStore
import org.amnezia.awg.account.store.DataStoreCoreDeviceStore
import org.amnezia.awg.account.store.DataStoreTokenStore
import org.amnezia.awg.account.store.DeviceKeyStore
import org.amnezia.awg.account.store.KeystoreSecretBox
import org.amnezia.awg.account.store.SecretBox
import org.amnezia.awg.account.store.SelectedLocationStore
import org.amnezia.awg.account.store.TunnelOwnershipStore
import org.amnezia.awg.account.store.UnencryptedSecretBox
import org.amnezia.awg.appinfo.AppInfoRepository
import org.amnezia.awg.appinfo.AppInfoStore
import org.amnezia.awg.appinfo.GooglePlayRule
import org.amnezia.awg.dns.DnsContainer
import org.amnezia.awg.pages.PageRepository
import org.amnezia.awg.pages.PageStore
import org.amnezia.awg.splittunnel.SplitTunnelContainer
import java.io.IOException
import java.util.Locale

/**
 * Builds the account layer (manual DI, see routevpn-architecture). One instance per process:
 * use [get] or `Application.getAccount()`.
 *
 * The API addresses (one or more, comma-separated) come from the Gradle properties `routevpnApiBaseUrl` and `routevpnApiPins`
 * (BuildConfig). A debug build without an address talks to [MockBackendInterceptor]; a release
 * build without one has no account features ([isAvailable] is false).
 */
class AccountContainer private constructor(context: Context) {
    private val appContext = context.applicationContext

    private val dataStore: DataStore<Preferences> =
        PreferenceDataStoreFactory.create { appContext.preferencesDataStoreFile(DATASTORE_NAME) }

    /**
     * Its own file: sign-out clears the account DataStore's values but must keep the app links. A
     * damaged file is replaced (public values only), so later answers can still be stored.
     */
    private val appInfoDataStore: DataStore<Preferences> =
        PreferenceDataStoreFactory.create(corruptionHandler = AppInfoStore.corruptionHandler(log = ::warn)) {
            appContext.preferencesDataStoreFile(AppInfoStore.DATASTORE_NAME)
        }

    /**
     * Its own file: the fleet network profile is a cache of server data (cleared on sign-out, by a
     * `404` and when the device id changes). A damaged file is replaced; the next refresh fetches
     * the profile again.
     */
    private val networkProfileDataStore: DataStore<Preferences> =
        PreferenceDataStoreFactory.create(corruptionHandler = NetworkProfileStore.corruptionHandler(log = ::warn)) {
            appContext.preferencesDataStoreFile(NetworkProfileStore.DATASTORE_NAME)
        }

    /**
     * Its own file: what the screens showed last for the signed-in account (plan, regions, last
     * server), shown again at once and offline. Cleared by the repository on sign-in and sign-out.
     * A damaged file is replaced; the next answers fill it again.
     */
    private val snapshotDataStore: DataStore<Preferences> =
        PreferenceDataStoreFactory.create(corruptionHandler = AccountSnapshotStore.corruptionHandler(log = ::warn)) {
            appContext.preferencesDataStoreFile(AccountSnapshotStore.DATASTORE_NAME)
        }

    /** Its own file: the FAQ, privacy policy and terms read so far. Public texts, kept after sign-out. */
    private val pagesDataStore: DataStore<Preferences> =
        PreferenceDataStoreFactory.create(corruptionHandler = PageStore.corruptionHandler(log = ::warn)) {
            appContext.preferencesDataStoreFile(PageStore.DATASTORE_NAME)
        }

    private val useMock = BuildConfig.DEBUG && BuildConfig.API_BASE_URL.isEmpty()

    val isAvailable: Boolean = useMock || BuildConfig.API_BASE_URL.isNotEmpty()

    private val box: SecretBox by lazy { secretBox() }

    /** This device's WireGuard key pair for RouteVPN (private key sealed in the account DataStore). */
    val deviceKeys: DeviceKeyStore by lazy { DeviceKeyStore(dataStore, box, log = ::warn) }

    /** The server location chosen on the VPN screen (AUTO by default). */
    val selectedLocation: SelectedLocationStore by lazy { SelectedLocationStore(dataStore) }

    /** Whether the "RouteVPN" tunnel in the tunnel list was created by the RouteVPN screens. */
    val tunnelOwnership: TunnelOwnershipStore by lazy { TunnelOwnershipStore(dataStore) }

    /** This phone's Core device id (registered soon after sign-in or at the first connect), in the account DataStore. */
    private val coreDevices: DataStoreCoreDeviceStore by lazy { DataStoreCoreDeviceStore(dataStore) }

    /** The stored fleet network profile (its own DataStore `network_profile`). */
    val networkProfileStore: NetworkProfileStore by lazy { NetworkProfileStore(networkProfileDataStore, log = ::warn) }

    /** The last links and about texts from `GET /app/config` (kept across sign-out). */
    val appInfoStore: AppInfoStore by lazy { AppInfoStore(appInfoDataStore, log = ::warn) }

    /**
     * Split tunnelling (which apps use the VPN): store, connect source, applier and removed-app
     * handling. Its setting lives in the app's `settings` DataStore, not the account one, so
     * sign-out keeps it. Usable in every build (no API involved).
     */
    val splitTunnel: SplitTunnelContainer by lazy {
        SplitTunnelContainer(appContext, Application.getPreferencesDataStore(), Application.getCoroutineScope())
    }

    private val dnsLazy = lazy { DnsContainer(Application.getPreferencesDataStore(), Application.getCoroutineScope()) }

    /** The DNS setting (Settings > DNS), kept in the same DataStore as split tunnelling. */
    val dns: DnsContainer by dnsLazy

    /**
     * The only path to `GET /app/config`: version checks and links (see [AppInfoRepository]).
     * Usable in every build; without an API address its calls fail and the stored copy stays.
     */
    val appInfoRepository: AppInfoRepository by lazy {
        AppInfoRepository(
            fetch = { if (isAvailable) repository.appConfig() else ApiResult.UnexpectedResponse(null, null) },
            store = appInfoStore,
            clock = SystemClock::elapsedRealtime,
            log = ::warn,
            rule = if (BuildConfig.GOOGLE_PLAY) GooglePlayRule else null,
            onApiHosts = { apiHosts.learn(it) },
        )
    }

    /** The FAQ, privacy policy and terms as written in the Core. Usable in every build, signed in or out. */
    val pages: PageRepository by lazy {
        PageRepository(
            fetch = { if (isAvailable) repository.appPage(it.key) else ApiResult.UnexpectedResponse(null, null) },
            versions = {
                appInfoRepository.refresh()
                appInfoRepository.get().pages
            },
            store = PageStore(pagesDataStore, log = ::warn),
            log = ::warn,
        )
    }

    /** The API client and its session, shared by [repository] and [networkProfiles]. */
    private class Client(val api: RouteApi, val session: SessionManager, val http: OkHttpClient, val config: ApiConfig)

    private val apiPins = BuildConfig.API_PINS.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** The API's domains: the built-in ones and those the Core named (see [ApiHosts]). */
    private val apiHosts: ApiHosts by lazy {
        val builtIn = if (useMock) listOf(MOCK_BASE_URL) else BuildConfig.API_BASE_URL.split(',')
        ApiHosts(
            builtIn,
            canLearn = builtIn.size > 1 && apiPins.isEmpty(),
            load = appInfoStore::apiHosts,
            save = { hosts ->
                Application.getCoroutineScope().launch {
                    try {
                        appInfoStore.setApiHosts(hosts::stored)
                    } catch (e: IOException) {
                        warn("Could not store the API domains", e)
                    }
                }
            },
        )
    }

    private val clientLazy = lazy {
        check(isAvailable) { "this build has no RouteVPN API address" }
        val config = ApiConfig(
            baseUrl = if (useMock) MOCK_BASE_URL else BuildConfig.API_BASE_URL.substringBefore(','),
            pins = apiPins,
            userAgent = userAgent(),
            testInterceptor = if (useMock) MockBackendInterceptor() else null,
            hosts = apiHosts,
            log = ::warn,
        )
        val base = ApiClientFactory.baseClient(config)
        val store = DataStoreTokenStore(dataStore, box, ApiClientFactory.json, log = ::warn)
        val session = SessionManager(store, ApiTokenRefresher(ApiClientFactory.refreshApi(config, base)), SystemClock::elapsedRealtime, ::warn)
        Client(ApiClientFactory.routeApi(config, session, base), session, base, config)
    }

    private val client: Client by clientLazy

    /**
     * Closes the API's pooled connections and the encrypted DNS server's. Called when the network or the RouteVPN tunnel changes:
     * a connection opened on the previous network would fail the next request although the phone
     * is online. What was learned about blocked API domains is forgotten too. Cheap; does nothing before the first API call.
     */
    fun dropApiConnections() {
        if (clientLazy.isInitialized()) {
            client.http.connectionPool.evictAll()
            client.config.hosts.networkChanged()
            client.config.dns.forgetAll()
        }
        if (dnsLazy.isInitialized()) dns.proxy.dropConnections()
    }

    val repository: AccountRepository by lazy {
        AccountRepository(
            client.api,
            client.session,
            ::deviceIdentity,
            deviceKeys,
            coreDevices,
            ApiClientFactory.json,
            snapshot = AccountSnapshotStore(snapshotDataStore, log = ::warn),
            log = ::warn,
        )
    }

    /** Sets this phone up on the Core's servers right after sign-in (see [ConnectPreparer]). */
    val connectPreparer: ConnectPreparer by lazy {
        ConnectPreparer(
            repository,
            enabled = appInfoRepository::prepareConnect,
            onPrepared = { networkProfileRefresher?.onPrepared() },
            elapsedClock = SystemClock::elapsedRealtime,
            log = ::warn,
        )
    }

    /**
     * The fleet network profile for local switching (ADR-0048): read with `current()`/`profile`,
     * refreshed only through `refresh()`. Needs an API address ([isAvailable]).
     */
    val networkProfiles: NetworkProfileRepository by lazy {
        NetworkProfileRepository(
            fetch = NetworkProfileApi(client.api, ApiClientFactory.json)::fetch,
            cache = networkProfileStore,
            deviceId = coreDevices.deviceId,
            signedIn = { client.session.state.value is SessionState.SignedIn },
            localSwitching = appInfoRepository.localSwitching,
            elapsedClock = SystemClock::elapsedRealtime,
            wallClock = System::currentTimeMillis,
            log = ::warn,
        )
    }

    /**
     * The refresh triggers of [networkProfiles] (app start, sign-in and registration, prepared
     * after sign-in, tunnel connected, every 15 minutes while it is up, network change). Started
     * once by `Application`; null in a build without an API address.
     */
    val networkProfileRefresher: NetworkProfileRefresher? by lazy {
        if (!isAvailable) return@lazy null
        val session = client.session
        NetworkProfileRefresher(
            repository = networkProfiles,
            // The device id while signed in; nothing until the stored session has been read.
            account = combine(session.state, coreDevices.deviceId) { state, id -> state to id }
                .filter { (state, _) -> state !is SessionState.Unknown }
                .map { (state, id) -> if (state is SessionState.SignedIn) id else null },
            tunnel = RouteTunnelLink.flow(Application.getTunnelManager()),
            restore = { repository.restoreIfNeeded() },
            localSwitching = appInfoRepository.localSwitching,
            log = ::warn,
        )
    }

    private fun secretBox(): SecretBox =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) KeystoreSecretBox() else UnencryptedSecretBox()

    /** The model name and app version this phone registers with (no hardware identifier). */
    private fun deviceIdentity() = DeviceIdentity(deviceName(), appVersion())

    /** VERSION_NAME as the Core accepts it (`[0-9A-Za-z.+_-]{1,32}`), or null. */
    private fun appVersion(): String? =
        BuildConfig.VERSION_NAME.filter { it.isLetterOrDigit() && it.code < 128 || it in ".+_-" }.take(32).ifEmpty { null }

    private fun deviceName(): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val name = if (model.startsWith(manufacturer, ignoreCase = true)) model else "$manufacturer $model"
        // The Core allows 1-64 characters.
        return name.trim().replaceFirstChar { it.titlecase(Locale.ENGLISH) }.take(64).trim().ifEmpty { "Android" }
    }

    // Deliberately shorter than Application.USER_AGENT: no build fingerprint, board or ABI.
    private fun userAgent() = String.format(
        Locale.ENGLISH, "RouteVPN/%s (Android %s; SDK %d)",
        BuildConfig.VERSION_NAME, Build.VERSION.RELEASE, Build.VERSION.SDK_INT,
    )

    private fun warn(message: String, throwable: Throwable?) {
        // Messages are fixed text; the throwable's class tells what failed without any secret.
        Log.w(TAG, if (throwable == null) message else "$message: ${throwable.javaClass.simpleName}")
    }

    companion object {
        private const val TAG = "AmneziaWG/Account"
        internal const val DATASTORE_NAME = "account"
        private const val MOCK_BASE_URL = "https://mock.routevpn.invalid/"

        @Volatile
        private var instance: AccountContainer? = null

        fun get(context: Context): AccountContainer =
            instance ?: synchronized(this) { instance ?: AccountContainer(context).also { instance = it } }
    }
}
