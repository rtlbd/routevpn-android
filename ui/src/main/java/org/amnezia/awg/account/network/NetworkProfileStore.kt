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
 */
data class CachedNetworkProfile(
    val profile: NetworkProfile,
    val etag: String?,
    val fetchedAtMillis: Long,
    val fetchedAtElapsedMillis: Long,
) {
    val deviceId: String
        get() = profile.deviceId

    override fun toString() = "CachedNetworkProfile(profile=$profile, fetchedAtMillis=$fetchedAtMillis)"
}

/** Where the profile is kept: [NetworkProfileStore] in the app, memory in tests. */
interface NetworkProfileCache {
    /** The stored entry (any device), null when there is none; emits on every change. */
    val cached: Flow<CachedNetworkProfile?>

    suspend fun get(): CachedNetworkProfile?

    suspend fun save(entry: CachedNetworkProfile)

    suspend fun clear()
}

/**
 * [NetworkProfileCache] in its own private DataStore file (`network_profile`, created once in
 * `AccountContainer` with [corruptionHandler]). App-private like the tunnel config, which holds the
 * same kind of values (endpoints, server keys, obfuscation parameters; never a private key).
 * Cleared on sign-out (`accountui/RouteSignOutSteps`), by a `404`, and when this phone gets another
 * Core device id.
 *
 * The value is one versioned JSON string: `{"v":1,"etag":…,"fetched_at":…,"fetched_elapsed":…,
 * "profile":{…}}` with the profile in its wire shape. Every read checks it again with
 * [NetworkProfileParser], so a value from an older build or damaged on disk never reaches the
 * tunnel; an unknown version or an unreadable value reads as none.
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
                profile = NetworkProfileParser.toDto(entry.profile),
            ),
        )
        dataStore.edit { it[KEY] = value }
    }

    override suspend fun clear() {
        dataStore.edit { it.remove(KEY) }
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
        val profile = stored?.takeIf { it.v == VERSION }?.let { NetworkProfileParser.parse(it.profile) }
        if (stored == null || profile == null) {
            log("Stored network profile is unreadable; ignoring it", null)
            return null
        }
        return CachedNetworkProfile(profile, stored.etag?.takeIf(::isEtag), stored.fetchedAt, stored.fetchedElapsed)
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

        private const val VERSION = 1
        private const val MAX_ETAG_LENGTH = 256
        private val JSON = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }
    }
}
