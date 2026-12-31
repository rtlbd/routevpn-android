/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.appinfo

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.amnezia.awg.account.api.StoredApiHosts
import org.amnezia.awg.pages.PageParser
import java.io.IOException

/**
 * The last [AppInfo] the Core sent, so the links and texts show offline and before the first
 * answer. Kept in its own DataStore file (`app_info`, created once in `AccountContainer` with
 * [corruptionHandler]): not a secret, and **not** cleared on sign-out (the links do not belong to
 * an account).
 *
 * The value is one versioned JSON string, `{"v":1,"links":{…},"about":{…},"login":{…},"home":{…},"pages":{…}}`,
 * with the blocks in the wire shape. Every read checks the fields again with [AppInfoParser], so a value written by
 * an older build with looser rules, or damaged on disk, can never reach a screen; an unknown
 * version or unreadable value reads as [AppInfo.EMPTY]. `login`,
 * `home` and `pages` came later: a value stored without them has no notice, no banner and no page,
 * and an older build ignores them.
 *
 * A second key holds the [AppBanner.identity] of the VPN screen's banner the user closed last. Two
 * more hold the last answer's `features.local_switching` and when it came ([StoredFlag]); the Core
 * sends the same value to everybody, so sign-out keeps it like the rest. The last three hold the API's
 * domains ([StoredApiHosts]).
 *
 * Never used for the forced-update decision: it holds no version fields.
 */
class AppInfoStore(
    private val dataStore: DataStore<Preferences>,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    /** The stored info (validated), [AppInfo.EMPTY] when there is none; emits on every change. */
    val appInfo: Flow<AppInfo> = preferences().map { decode(it[KEY]) }.distinctUntilChanged()

    /** [AppBanner.identity] of the VPN screen's banner the user closed last, null for none. */
    val closedHomeBanner: Flow<String?> = preferences().map { it[CLOSED_HOME_BANNER] }.distinctUntilChanged()

    /** `features.local_switching` of the last answer, null when none was stored; emits on every change. */
    val localSwitching: Flow<StoredFlag?> = preferences().map { prefs ->
        val on = prefs[LOCAL_SWITCHING]
        val at = prefs[LOCAL_SWITCHING_AT]
        if (on == null || at == null) null else StoredFlag(on, at)
    }.distinctUntilChanged()

    suspend fun get(): AppInfo = appInfo.first()

    /** Stores [flag] in place of the one before. Throws if the DataStore cannot be written. */
    suspend fun setLocalSwitching(flag: StoredFlag) {
        dataStore.edit {
            it[LOCAL_SWITCHING] = flag.on
            it[LOCAL_SWITCHING_AT] = flag.atMillis
        }
    }

    /** The API's domains as last stored; none when there are none or they cannot be read. */
    suspend fun apiHosts(): StoredApiHosts = preferences().map { prefs ->
        StoredApiHosts(
            names = prefs[API_HOSTS].orEmpty().split(' ').filter(String::isNotEmpty),
            used = prefs[API_HOST_USED],
            usedSince = prefs[API_HOST_USED_SINCE] ?: 0,
        )
    }.first()

    /** Stores [hosts], read when it is this write's turn, so that the last change always wins. */
    suspend fun setApiHosts(hosts: () -> StoredApiHosts) {
        dataStore.edit {
            val value = hosts()
            it[API_HOSTS] = value.names.joinToString(" ")
            val used = value.used
            if (used == null) it.remove(API_HOST_USED) else it[API_HOST_USED] = used
            it[API_HOST_USED_SINCE] = value.usedSince
        }
    }

    /**
     * Applies one `GET /app/config` answer: each block that was sent replaces its stored fields (a
     * field null or invalid in the answer becomes null); a block that was not sent keeps them. No
     * write when no block was sent or nothing changed. Throws if the DataStore cannot be written.
     */
    suspend fun update(
        links: JsonElement?,
        about: JsonElement?,
        login: JsonElement? = null,
        home: JsonElement? = null,
        pages: JsonElement? = null,
    ) {
        if (listOf(links, about, login, home, pages).none(AppInfoParser::isBlock)) return
        dataStore.edit { prefs ->
            val stored = decode(prefs[KEY])
            val merged = AppInfoParser.merge(stored, links, about, login, home, pages)
            // DataStore skips the disk write when the value is unchanged.
            if (merged != stored) prefs[KEY] = encode(merged)
        }
    }

    /** Replaces the stored info with [info] (each field checked again first). */
    suspend fun save(info: AppInfo) {
        val value = encode(AppInfoParser.validated(info))
        dataStore.edit { it[KEY] = value }
    }

    /** Remembers the closed banner in place of the one before. Throws if the DataStore cannot be written. */
    suspend fun setClosedHomeBanner(identity: String) {
        dataStore.edit { it[CLOSED_HOME_BANNER] = identity }
    }

    private fun preferences(): Flow<Preferences> = dataStore.data.catch { e ->
        if (e !is IOException) throw e
        log("Could not read the stored app info", e)
        emit(emptyPreferences())
    }

    private fun encode(info: AppInfo): String = buildJsonObject {
        put(FIELD_VERSION, VERSION)
        put(FIELD_LINKS, AppInfoParser.linksJson(info))
        put(FIELD_ABOUT, AppInfoParser.aboutJson(info))
        put(FIELD_LOGIN, LoginInfoParser.json(info.login))
        put(FIELD_HOME, LoginInfoParser.homeJson(info.homeBanner))
        put(FIELD_PAGES, PageParser.versionsJson(info.pages))
    }.toString()

    private fun decode(value: String?): AppInfo {
        if (value == null) return AppInfo.EMPTY
        val root = try {
            Json.parseToJsonElement(value) as? JsonObject
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
        val version = (root?.get(FIELD_VERSION) as? JsonPrimitive)?.intOrNull
        if (root == null || version != VERSION) {
            log("Stored app info is unreadable; ignoring it", null)
            return AppInfo.EMPTY
        }
        return AppInfoParser.parse(root[FIELD_LINKS], root[FIELD_ABOUT], root[FIELD_LOGIN], root[FIELD_HOME], root[FIELD_PAGES])
    }

    companion object {
        /** Name of the DataStore file (`datastore/app_info.preferences_pb`). */
        const val DATASTORE_NAME = "app_info"

        /**
         * The corruption handler the `app_info` DataStore must be created with: a damaged file is
         * replaced by an empty one. Without it, reads come back empty but every later write throws
         * `CorruptionException`, so the links could never be stored again until the app's data is
         * cleared. The file holds only public values, which the next `/app/config` answer restores.
         */
        fun corruptionHandler(log: (String, Throwable?) -> Unit = { _, _ -> }): ReplaceFileCorruptionHandler<Preferences> =
            ReplaceFileCorruptionHandler { e ->
                log("Stored app info file is damaged; replacing it", e)
                emptyPreferences()
            }

        /** Preference key of the JSON value. Visible for tests. */
        internal val KEY = stringPreferencesKey("app_info")

        private val CLOSED_HOME_BANNER = stringPreferencesKey("closed_home_banner")

        private val LOCAL_SWITCHING = booleanPreferencesKey("local_switching")
        private val LOCAL_SWITCHING_AT = longPreferencesKey("local_switching_at")

        private val API_HOSTS = stringPreferencesKey("api_hosts")
        private val API_HOST_USED = stringPreferencesKey("api_host_used")
        private val API_HOST_USED_SINCE = longPreferencesKey("api_host_used_since")

        private const val VERSION = 1
        private const val FIELD_VERSION = "v"
        private const val FIELD_LINKS = "links"
        private const val FIELD_ABOUT = "about"
        private const val FIELD_LOGIN = "login"
        private const val FIELD_HOME = "home"
        private const val FIELD_PAGES = "pages"
    }
}
