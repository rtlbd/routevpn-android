/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.pages

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import org.amnezia.awg.account.api.ApiResult

/**
 * The single owner of `GET /app/pages/{page}` (no session needed). A page is fetched only while
 * there is no stored copy or `GET /app/config` names another version than the stored one; every
 * failure keeps the stored copy. Plain Kotlin, JVM-tested.
 *
 * @param fetch the raw call (`AccountRepository.appPage`): the answer's `data`.
 * @param versions the versions the Core names now (null for a page it does not name), brought up
 *   to date first when that needs no more than the shared `/app/config` call.
 */
class PageRepository(
    private val fetch: suspend (AppPage) -> ApiResult<JsonElement>,
    private val versions: suspend () -> Map<AppPage, Long>,
    private val store: PageStore,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    /** One call at a time per page; a caller that waited finds the new copy and does not call again. */
    private val locks = AppPage.entries.associateWith { Mutex() }

    /** The stored copy, null for none. */
    fun page(page: AppPage): Flow<PageContent?> = store.page(page)

    /**
     * Fetches [page] if needed. Null when the stored copy is the current one or was just replaced;
     * otherwise what went wrong. Never throws (except cancellation).
     */
    suspend fun refresh(page: AppPage): ApiResult<*>? = locks.getValue(page).withLock {
        try {
            val stored = store.get(page)
            if (stored != null) {
                val current = versions()[page]
                if (current == null || current == stored.version) return@withLock null
            }
            load(page)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not load a page", e)
            ApiResult.UnexpectedResponse(null, e)
        }
    }

    private suspend fun load(page: AppPage): ApiResult<*>? {
        val result = fetch(page)
        if (result !is ApiResult.Success) return result
        val content = PageParser.page(page, result.value)
        if (content == null) {
            log("A page cannot be shown as the server wrote it", null)
            return ApiResult.UnexpectedResponse(null, null)
        }
        store.save(page, content)
        return null
    }
}
