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
import org.amnezia.awg.Application
import org.amnezia.awg.BuildConfig
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiConfig
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ApiTokenRefresher
import org.amnezia.awg.account.mock.MockBackendInterceptor
import org.amnezia.awg.account.session.SessionManager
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
import org.amnezia.awg.splittunnel.SplitTunnelContainer
import java.util.Locale

/**
 * Builds the account layer (manual DI, see routevpn-architecture). One instance per process:
 * use [get] or `Application.getAccount()`.
 *
 * The API address comes from the Gradle properties `routevpnApiBaseUrl` and `routevpnApiPins`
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

    private val useMock = BuildConfig.DEBUG && BuildConfig.API_BASE_URL.isEmpty()

    val isAvailable: Boolean = useMock || BuildConfig.API_BASE_URL.isNotEmpty()

    private val box: SecretBox by lazy { secretBox() }

    /** This device's WireGuard key pair for RouteVPN (private key sealed in the account DataStore). */
    val deviceKeys: DeviceKeyStore by lazy { DeviceKeyStore(dataStore, box, log = ::warn) }

    /** The server location chosen on the VPN screen (AUTO by default). */
    val selectedLocation: SelectedLocationStore by lazy { SelectedLocationStore(dataStore) }

    /** Whether the "RouteVPN" tunnel in the tunnel list was created by the RouteVPN screens. */
    val tunnelOwnership: TunnelOwnershipStore by lazy { TunnelOwnershipStore(dataStore) }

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
        )
    }

    val repository: AccountRepository by lazy {
        check(isAvailable) { "this build has no RouteVPN API address" }
        val config = ApiConfig(
            baseUrl = if (useMock) MOCK_BASE_URL else BuildConfig.API_BASE_URL,
            pins = BuildConfig.API_PINS.split(',').map { it.trim() }.filter { it.isNotEmpty() },
            userAgent = userAgent(),
            testInterceptor = if (useMock) MockBackendInterceptor() else null,
        )
        val base = ApiClientFactory.baseClient(config)
        val store = DataStoreTokenStore(dataStore, box, ApiClientFactory.json, log = ::warn)
        val session = SessionManager(store, ApiTokenRefresher(ApiClientFactory.refreshApi(config, base)), ::warn)
        AccountRepository(
            ApiClientFactory.routeApi(config, session, base),
            session,
            ::deviceIdentity,
            deviceKeys,
            DataStoreCoreDeviceStore(dataStore),
            ApiClientFactory.json,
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
        private const val DATASTORE_NAME = "account"
        private const val MOCK_BASE_URL = "https://mock.routevpn.invalid/"

        @Volatile
        private var instance: AccountContainer? = null

        fun get(context: Context): AccountContainer =
            instance ?: synchronized(this) { instance ?: AccountContainer(context).also { instance = it } }
    }
}
