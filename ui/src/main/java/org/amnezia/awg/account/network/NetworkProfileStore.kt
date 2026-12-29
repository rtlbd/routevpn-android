/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.network

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.amnezia.awg.account.api.NetworkProfileDto
import java.io.IOException

/**
 * The stored network profile of one device, with what the refresh policy needs.
 *
 * @property profile the profile; [NetworkProfile.deviceId] is the device it belongs to.
 * @property etag the `ETag` it came with (sent back in `If-None-Match`), or null.
 * @property fetchedAtMillis wall clock of the last `200` or `304` (for display).
 * @property fetchedAtElapsedMillis monotonic clock (`SystemClock.elapsedRealtime`) of the same
 *   answer, for the refresh interval; it only means something until the phone restarts.
 * @property ownRanks the answer [etag] belongs to had an Auto order itself, so a `304` confirms the
 *   order too. False when the order was carried over ([NetworkProfile.withAutoRanksOf]) or is missing.
 * @property ranksAtElapsedMillis monotonic clock of the last answer that brought or confirmed the
 *   Auto order; carried-over ranks keep their time. Null without an order.
 */
data class CachedNetworkProfile(
    val profile: NetworkProfile,
    val etag: String?,
    val fetchedAtMillis: Long,
    val fetchedAtElapsedMillis: Long,
    val ownRanks: Boolean = false,
    val ranksAtElapsedMillis: Long? = null,
) {
    val deviceId: String
        get() = profile.deviceId

    override fun toString() = "CachedNetworkProfile(profile=$profile, fetchedAtMillis=$fetchedAtMillis)"
}

/**
 * The refresh limits of [NetworkProfileRepository] kept across process restarts (no profile data,
 * nothing secret). Wall-clock times are epoch milliseconds; [lastCallElapsedMillis] is the
 * monotonic clock of the same call, usable only within the same boot.
 *
 * @property lastCallWallMillis the last request (any outcome), or null.
 * @property retryNotBeforeWallMillis no request before this (`Retry-After`), or null.
 * @property callsWallMillis the requests of the last hour (the hourly budget).
 * @property lastWasNotAvailable the last answer was `404`.
 */
data class RefreshLimits(
    val lastCallWallMillis: Long?,
    val lastCallElapsedMillis: Long?,
    val retryNotBeforeWallMillis: Long?,
    val callsWallMillis: List<Long>,
    val lastWasNotAvailable: Boolean,
)

/** Where the profile is kept: [NetworkProfileStore] in the app, memory in tests. */
interface NetworkProfileCache {
    /** The stored entry (any device), null when there is none; emits on every change. */
    val cached: Flow<CachedNetworkProfile?>

    suspend fun get(): CachedNetworkProfile?

    suspend fun save(entry: CachedNetworkProfile)

    /** Removes the profile; the [RefreshLimits] stay. */
    suspend fun clear()

    /** The stored refresh limits, or null. Kept by [clear] (a `404`, sign-out). */
    suspend fun limits(): RefreshLimits? = null

    suspend fun saveLimits(limits: RefreshLimits) = Unit
}

/**
 * [NetworkProfileCache] in its own private DataStore file (`network_profile`, created once in
 * `AccountContainer` with [corruptionHandler]). App-private like the tunnel config, which holds the
 * same kind of values (endpoints, server keys, obfuscation parameters; never a private key).
 * Cleared on sign-out (`accountui/RouteSignOutSteps`), by a `404`, and when this phone gets another
 * Core device id. The refresh limits ([RefreshLimits]: last call, `Retry-After`, the hour's calls)
 * are a second key that [clear] keeps, so a restart cannot bypass them.
 *
 * The value is one versioned JSON string: `{"v":1,"etag":…,"fetched_at":…,"fetched_elapsed":…,
 * "profile":{…}}` with the profile in its wire shape. Every read checks it again with
 * [NetworkProfileParser], so a value from an older build or damaged on disk never reaches the
 * tunnel; an unknown version or an unreadable value reads as none. `"own_ranks"` and
 * `"ranks_elapsed"` are [CachedNetworkProfile.ownRanks] and its time. Without `"own_ranks"` the value
 * is from an app version that did not read `auto_rank`: the profile is used, but its `ETag` is not
 * sent again, because a `304` would keep a profile whose order that version left out.
 */
class NetworkProfileStore(
    private val dataStore: DataStore<Preferences>,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : NetworkProfileCache {
    @Serializable
    private class Stored(
        val v: Int,
        val etag: String? = null,
        @SerialName("fetched_at") val fetchedAt: Long = 0,
        @SerialName("fetched_elapsed") val fetchedElapsed: Long = 0,
        @SerialName("own_ranks") val ownRanks: Boolean? = null,
        @SerialName("ranks_elapsed") val ranksElapsed: Long? = null,
        val profile: NetworkProfileDto,
    )

    override val cached: Flow<CachedNetworkProfile?> = dataStore.data
        .catch { e ->
            if (e !is IOException) throw e
            log("Could not read the stored network profile", e)
            emit(emptyPreferences())
        }
        .map { decode(it[KEY]) }
        .distinctUntilChanged()

    override suspend fun get(): CachedNetworkProfile? = cached.first()

    override suspend fun save(entry: CachedNetworkProfile) {
        val value = JSON.encodeToString(
            Stored.serializer(),
            Stored(
                v = VERSION,
                etag = entry.etag?.takeIf(::isEtag),
                fetchedAt = entry.fetchedAtMillis,
                fetchedElapsed = entry.fetchedAtElapsedMillis,
                ownRanks = entry.ownRanks,
                ranksElapsed = entry.ranksAtElapsedMillis,
                profile = NetworkProfileParser.toDto(entry.profile),
            ),
        )
        dataStore.edit { it[KEY] = value }
    }

    override suspend fun clear() {
        dataStore.edit { it.remove(KEY) }
    }

    @Serializable
    private class StoredLimits(
        val v: Int,
        @SerialName("last_wall") val lastWall: Long? = null,
        @SerialName("last_elapsed") val lastElapsed: Long? = null,
        @SerialName("retry_wall") val retryWall: Long? = null,
        val calls: List<Long> = emptyList(),
        @SerialName("not_available") val notAvailable: Boolean = false,
    )

    override suspend fun limits(): RefreshLimits? {
        val value = try {
            dataStore.data.first()[LIMITS_KEY]
        } catch (e: IOException) {
            log("Could not read the stored refresh limits", e)
            null
        } ?: return null
        val stored = try {
            JSON.decodeFromString(StoredLimits.serializer(), value)
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }?.takeIf { it.v == VERSION } ?: return null
        return RefreshLimits(stored.lastWall, stored.lastElapsed, stored.retryWall, stored.calls.take(MAX_CALLS), stored.notAvailable)
    }

    override suspend fun saveLimits(limits: RefreshLimits) {
        val value = JSON.encodeToString(
            StoredLimits.serializer(),
            StoredLimits(
                v = VERSION,
                lastWall = limits.lastCallWallMillis,
                lastElapsed = limits.lastCallElapsedMillis,
                retryWall = limits.retryNotBeforeWallMillis,
                calls = limits.callsWallMillis.takeLast(MAX_CALLS),
                notAvailable = limits.lastWasNotAvailable,
            ),
        )
        dataStore.edit { it[LIMITS_KEY] = value }
    }

    private fun decode(value: String?): CachedNetworkProfile? {
        if (value == null) return null
        val stored = try {
            JSON.decodeFromString(Stored.serializer(), value)
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
        val profile = stored?.takeIf { it.v == VERSION }?.let { NetworkProfileParser.parse(it.profile, stored = true) }
        if (stored == null || profile == null) {
            log("Stored network profile is unreadable; ignoring it", null)
            return null
        }
        return CachedNetworkProfile(
            profile = profile,
            etag = stored.etag?.takeIf { stored.ownRanks != null && isEtag(it) },
            fetchedAtMillis = stored.fetchedAt,
            fetchedAtElapsedMillis = stored.fetchedElapsed,
            ownRanks = stored.ownRanks == true,
            ranksAtElapsedMillis = stored.ranksElapsed?.takeIf { profile.hasAutoRanks },
        )
    }

    companion object {
        /** Name of the DataStore file (`datastore/network_profile.preferences_pb`). */
        const val DATASTORE_NAME = "network_profile"

        /**
         * The corruption handler the `network_profile` DataStore must be created with: a damaged
         * file is replaced by an empty one (the next refresh fetches the profile again), so later
         * writes do not keep failing with `CorruptionException`.
         */
        fun corruptionHandler(log: (String, Throwable?) -> Unit = { _, _ -> }): ReplaceFileCorruptionHandler<Preferences> =
            ReplaceFileCorruptionHandler { e ->
                log("Stored network profile file is damaged; replacing it", e)
                emptyPreferences()
            }

        /** An entity tag as sent in `ETag`: quoted (optionally `W/`), printable ASCII, at most 256 characters. */
        fun isEtag(value: String): Boolean {
            val tag = value.removePrefix("W/")
            return value.length <= MAX_ETAG_LENGTH && tag.length >= 2 && tag.first() == '"' && tag.last() == '"' &&
                tag.substring(1, tag.length - 1).all { it in '!'..'~' && it != '"' }
        }

        /** Preference key of the JSON value. Visible for tests. */
        internal val KEY = stringPreferencesKey("network_profile")

        /** Preference key of the refresh limits ([RefreshLimits]); not removed by [clear]. */
        internal val LIMITS_KEY = stringPreferencesKey("network_profile_limits")

        private const val MAX_CALLS = 200

        private const val VERSION = 1
        private const val MAX_ETAG_LENGTH = 256
        private val JSON = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }
    }
}
