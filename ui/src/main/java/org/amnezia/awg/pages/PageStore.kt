/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.pages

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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException

/**
 * The pages read so far, so that they open at once and offline. Its own DataStore file
 * (`app_pages`, created once in `AccountContainer` with [corruptionHandler]), kept after sign-out:
 * public texts that belong to no account. One JSON value per page in the wire shape, checked again
 * by [PageParser] on every read; one that cannot be read counts as none and is fetched again.
 */
class PageStore(
    private val dataStore: DataStore<Preferences>,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    /** The stored copy of [page], null for none; emits on every change. */
    fun page(page: AppPage): Flow<PageContent?> = dataStore.data
        .catch { e ->
            if (e !is IOException) throw e
            log("Could not read the stored pages", e)
            emit(emptyPreferences())
        }
        .map { decode(page, it[key(page)]) }
        .distinctUntilChanged()

    suspend fun get(page: AppPage): PageContent? = page(page).first()

    /** Throws if the DataStore cannot be written. */
    suspend fun save(page: AppPage, content: PageContent) {
        dataStore.edit { it[key(page)] = PageParser.json(page, content).toString() }
    }

    private fun decode(page: AppPage, value: String?): PageContent? = try {
        value?.let { PageParser.page(page, Json.parseToJsonElement(it)) }
    } catch (e: SerializationException) {
        null
    }

    companion object {
        /** Name of the DataStore file (`datastore/app_pages.preferences_pb`). */
        const val DATASTORE_NAME = "app_pages"

        /** A damaged file is replaced by an empty one, or no page could be stored again. */
        fun corruptionHandler(log: (String, Throwable?) -> Unit = { _, _ -> }): ReplaceFileCorruptionHandler<Preferences> =
            ReplaceFileCorruptionHandler { e ->
                log("Stored pages file is damaged; replacing it", e)
                emptyPreferences()
            }

        internal fun key(page: AppPage) = stringPreferencesKey("page_${page.key}")
    }
}
