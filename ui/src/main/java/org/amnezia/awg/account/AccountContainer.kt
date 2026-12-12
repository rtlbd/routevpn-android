/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.flow.first
import org.amnezia.awg.BuildConfig
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiConfig
import org.amnezia.awg.account.api.ApiTokenRefresher
import org.amnezia.awg.account.mock.MockBackendInterceptor
import org.amnezia.awg.account.session.SessionManager
import org.amnezia.awg.account.store.DataStoreTokenStore
import org.amnezia.awg.account.store.DeviceKeyStore
import org.amnezia.awg.account.store.KeystoreSecretBox
import org.amnezia.awg.account.store.SecretBox
import org.amnezia.awg.account.store.SelectedLocationStore
import org.amnezia.awg.account.store.TunnelOwnershipStore
import org.amnezia.awg.account.store.UnencryptedSecretBox
import java.util.Locale
import java.util.UUID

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

    private val useMock = BuildConfig.DEBUG && BuildConfig.API_BASE_URL.isEmpty()

    val isAvailable: Boolean = useMock || BuildConfig.API_BASE_URL.isNotEmpty()

    private val box: SecretBox by lazy { secretBox() }

    /** This device's WireGuard key pair for RouteVPN (private key sealed in the account DataStore). */
    val deviceKeys: DeviceKeyStore by lazy { DeviceKeyStore(dataStore, box, log = ::warn) }

    /** The server location chosen on the VPN screen (AUTO by default). */
    val selectedLocation: SelectedLocationStore by lazy { SelectedLocationStore(dataStore) }

    /** Whether the "RouteVPN" tunnel in the tunnel list was created by the RouteVPN screens. */
    val tunnelOwnership: TunnelOwnershipStore by lazy { TunnelOwnershipStore(dataStore) }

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
        AccountRepository(ApiClientFactory.routeApi(config, session, base), session, ::deviceIdentity, ApiClientFactory.json)
    }

    private fun secretBox(): SecretBox =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) KeystoreSecretBox() else UnencryptedSecretBox()

    /** A random id created once per installation (not a hardware identifier), and the model name. */
    private suspend fun deviceIdentity(): DeviceIdentity {
        val id = dataStore.data.first()[DEVICE_ID] ?: UUID.randomUUID().toString().also { fresh ->
            dataStore.edit { if (it[DEVICE_ID] == null) it[DEVICE_ID] = fresh }
        }
        return DeviceIdentity(dataStore.data.first()[DEVICE_ID] ?: id, deviceName())
    }

    private fun deviceName(): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val name = if (model.startsWith(manufacturer, ignoreCase = true)) model else "$manufacturer $model"
        return name.trim().replaceFirstChar { it.titlecase(Locale.ENGLISH) }.ifEmpty { "Android" }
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
        private val DEVICE_ID = stringPreferencesKey("device_id")

        @Volatile
        private var instance: AccountContainer? = null

        fun get(context: Context): AccountContainer =
            instance ?: synchronized(this) { instance ?: AccountContainer(context).also { instance = it } }
    }
}
