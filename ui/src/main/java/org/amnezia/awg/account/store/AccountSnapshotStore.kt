/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.store

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import java.io.IOException

/**
 * What the screens showed last for one account, so they can show it again at once and without a
 * network: the plan ([subscription]), the regions the plan includes ([locations]) and the server
 * of the config the tunnel was last given ([lastServer]). A copy for display only: the Core still
 * decides every connect. Null fields were never stored.
 *
 * @property accountId the account it belongs to; another account never reads it.
 * @property subscriptionAtMillis wall clock (epoch milliseconds) of the answer [subscription] came from.
 */
data class AccountSnapshot(
    val accountId: String,
    val subscription: SubscriptionDto? = null,
    val subscriptionAtMillis: Long? = null,
    val locations: List<LocationDto>? = null,
    val lastServer: ServerDto? = null,
)

/** Where the [AccountSnapshot] is kept: [AccountSnapshotStore] in the app, memory in tests. */
interface AccountSnapshotCache {
    /** The stored snapshot (any account), or null. */
    suspend fun get(): AccountSnapshot?

    /**
     * Changes the snapshot of [accountId] with [change], in one write. A snapshot of another account
     * is dropped first, so [change] starts from an empty one.
     */
    suspend fun update(accountId: String, change: (AccountSnapshot) -> AccountSnapshot)

    suspend fun clear()

    companion object {
        /** Keeps nothing. */
        val NONE: AccountSnapshotCache = object : AccountSnapshotCache {
            override suspend fun get(): AccountSnapshot? = null

            override suspend fun update(accountId: String, change: (AccountSnapshot) -> AccountSnapshot) = Unit

            override suspend fun clear() = Unit
        }
    }
}

/**
 * [AccountSnapshotCache] in its own private DataStore file (`account_snapshot`, created once in
 * `AccountContainer` with [corruptionHandler]). Nothing in it is a secret: plan name and end date,
 * device count, region and country codes, city names. App-private (no backup), read only for the
 * signed-in account, and cleared on sign-out, account deletion and every new sign-in
 * (`AccountRepository`).
 *
 * The value is one versioned JSON string (`{"v":1,"account":…,"subscription":{…},…}`); an unknown
 * version or an unreadable value reads as none, and a damaged file is replaced by an empty one.
 */
class AccountSnapshotStore(
    private val dataStore: DataStore<Preferences>,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : AccountSnapshotCache {
    @Serializable
    private class StoredSubscription(
        val active: Boolean,
        val plan: String? = null,
        @SerialName("expires_at") val expiresAt: String? = null,
        @SerialName("device_limit") val deviceLimit: Int = 0,
        @SerialName("devices_used") val devicesUsed: Int = 0,
    )

    @Serializable
    private class StoredLocation(
        val code: String,
        val country: String,
        val cities: List<String> = emptyList(),
        val load: String? = null,
    )

    @Serializable
    private class StoredServer(
        val region: String,
        val country: String,
        val city: String? = null,
    )

    @Serializable
    private class Stored(
        val v: Int,
        val account: String,
        val subscription: StoredSubscription? = null,
        @SerialName("subscription_at") val subscriptionAt: Long? = null,
        val locations: List<StoredLocation>? = null,
        @SerialName("last_server") val lastServer: StoredServer? = null,
    )

    override suspend fun get(): AccountSnapshot? {
        val value = try {
            dataStore.data.first()[KEY]
        } catch (e: IOException) {
            log("Could not read the account snapshot", e)
            null
        }
        return decode(value)
    }

    override suspend fun update(accountId: String, change: (AccountSnapshot) -> AccountSnapshot) {
        dataStore.edit { prefs ->
            val current = decode(prefs[KEY])?.takeIf { it.accountId == accountId } ?: AccountSnapshot(accountId)
            val next = change(current).copy(accountId = accountId)
            prefs[KEY] = encode(next)
        }
    }

    override suspend fun clear() {
        dataStore.edit { it.remove(KEY) }
    }

    private fun encode(snapshot: AccountSnapshot): String = JSON.encodeToString(
        Stored.serializer(),
        Stored(
            v = VERSION,
            account = snapshot.accountId,
            subscription = snapshot.subscription?.let {
                StoredSubscription(it.active, it.plan, it.expiresAt, it.deviceLimit, it.devicesUsed)
            },
            subscriptionAt = snapshot.subscriptionAtMillis,
            locations = snapshot.locations?.take(MAX_LOCATIONS)?.map { StoredLocation(it.code, it.countryCode, it.cities, it.load) },
            lastServer = snapshot.lastServer?.let { StoredServer(it.regionCode, it.countryCode, it.city) },
        ),
    )

    private fun decode(value: String?): AccountSnapshot? {
        if (value == null) return null
        val stored = try {
            JSON.decodeFromString(Stored.serializer(), value)
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }?.takeIf { it.v == VERSION && it.account.isNotBlank() }
        if (stored == null) {
            log("Stored account snapshot is unreadable; ignoring it", null)
            return null
        }
        return AccountSnapshot(
            accountId = stored.account,
            subscription = stored.subscription?.let {
                SubscriptionDto(it.active, it.plan, it.expiresAt, it.deviceLimit, it.devicesUsed)
            },
            subscriptionAtMillis = stored.subscriptionAt,
            locations = stored.locations
                ?.filter { it.code.isNotBlank() && it.country.isNotBlank() }
                ?.take(MAX_LOCATIONS)
                ?.map { LocationDto(it.code, it.country, it.cities, it.load) },
            lastServer = stored.lastServer
                ?.takeIf { it.region.isNotBlank() && it.country.isNotBlank() }
                ?.let { ServerDto(it.region, it.country, it.city) },
        )
    }

    companion object {
        /** Name of the DataStore file (`datastore/account_snapshot.preferences_pb`). */
        const val DATASTORE_NAME = "account_snapshot"

        /**
         * The corruption handler the `account_snapshot` DataStore must be created with: a damaged
         * file is replaced by an empty one (the next answers fill it again).
         */
        fun corruptionHandler(log: (String, Throwable?) -> Unit = { _, _ -> }): ReplaceFileCorruptionHandler<Preferences> =
            ReplaceFileCorruptionHandler { e ->
                log("Stored account snapshot file is damaged; replacing it", e)
                emptyPreferences()
            }

        /** Preference key of the JSON value. Visible for tests. */
        internal val KEY = stringPreferencesKey("account_snapshot")

        private const val VERSION = 1
        private const val MAX_LOCATIONS = 200
        private val JSON = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }
    }
}
