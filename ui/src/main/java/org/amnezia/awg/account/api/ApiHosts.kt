/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.api

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * What is kept of [ApiHosts] on the phone.
 *
 * @property names the domains of the last `GET /app/config`, in its order.
 * @property used the address in use when that is not the first one, else null.
 * @property usedSince when the first one was last seen to fail (epoch milliseconds).
 */
data class StoredApiHosts(val names: List<String> = emptyList(), val used: String? = null, val usedSince: Long = 0)

/**
 * The domains of the RouteVPN API, all of them the same Core, and which one to try first. A network
 * that blocks one leaves the others ([ApiHostInterceptor]).
 *
 * The list is what `GET /app/config` names in `api.hosts` ([learn]), then the domains built into
 * the app that it does not name: the Core can add domains and change the order, never take a built-in
 * one away. A build with one address (tests, a staging Core) uses only that one, and so does a build
 * with certificate pins, which exist for the built-in domains only.
 *
 * The domain that answered last stays in use, also after a restart; the first one gets another try
 * after an hour. A domain counts as failed only once another one has answered, so a phone without
 * internet changes nothing here.
 *
 * Plain Kotlin, JVM-tested, thread-safe. Domain names never reach a log.
 *
 * @param builtIn the built-in addresses, the first one preferred.
 * @param load the stored copy, read once before the first request (off the main thread).
 * @param save called after every change; stores [stored] without blocking.
 */
class ApiHosts(
    builtIn: List<String>,
    private val canLearn: Boolean = builtIn.size > 1,
    private val load: suspend () -> StoredApiHosts = { StoredApiHosts() },
    private val save: (ApiHosts) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    val builtIn: List<HttpUrl> = builtIn.map { origin(ApiClientFactory.apiUrl(it)) }

    private var state = StoredApiHosts()
    private val failedAt = HashMap<HttpUrl, Long>()

    /** Where a call that ran out of time stopped: the next one goes on there. */
    private var resumeAt: HttpUrl? = null

    private val loaded: Unit by lazy {
        val stored = runBlocking { load() }
        synchronized(this) { state = stored.copy(names = if (canLearn) valid(stored.names) else emptyList()) }
    }

    /** Every domain, the first one being the main one. */
    fun all(): List<HttpUrl> {
        loaded
        return synchronized(this) {
            val learned = state.names.map { HttpUrl.Builder().scheme("https").host(it).build() }
            learned + (builtIn - learned.toSet())
        }
    }

    /** Every domain in the order to try them now. */
    fun order(): List<HttpUrl> {
        val all = all()
        return synchronized(this) {
            val age = now() - state.usedSince
            val used = all.find { it.toString() == state.used }?.takeIf { age in 0 until MAIN_RETRY_MILLIS }
            val first = resumeAt?.takeIf { it in all } ?: used ?: all.first()
            listOf(first) + (all - first).sortedBy { failedRecently(it) }
        }
    }

    /** [url] answered after [failed] did not. */
    fun answered(url: HttpUrl, failed: Collection<HttpUrl>) {
        val main = all().first()
        synchronized(this) {
            for (other in failed) failedAt[other] = now()
            failedAt.remove(url)
            resumeAt = null
            val next = when {
                url == main -> state.copy(used = null, usedSince = 0)
                main in failed || state.used != url.toString() -> state.copy(used = url.toString(), usedSince = now())
                else -> state
            }
            if (next == state) return
            state = next
        }
        save(this)
    }

    /** A call ended without an answer before it could finish with [url]. */
    fun ranOut(url: HttpUrl) = synchronized(this) { resumeAt = url }

    /** Another network may let through what the last one blocked. */
    fun networkChanged() = synchronized(this) {
        failedAt.clear()
        resumeAt = null
    }

    /** Takes over the `api` block of `GET /app/config`; anything without a usable name changes nothing. */
    fun learn(block: JsonElement?) {
        if (!canLearn) return
        val hosts = (block as? JsonObject)?.get("hosts") as? JsonArray ?: return
        val names = valid(hosts.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content })
        if (names.isEmpty()) return
        loaded
        synchronized(this) {
            if (names == state.names) return
            state = state.copy(names = names)
        }
        save(this)
    }

    fun stored(): StoredApiHosts = synchronized(this) { state }

    private fun failedRecently(url: HttpUrl) = failedAt[url]?.let { now() - it in 0 until FAILED_MILLIS } ?: false

    companion object {
        /** How long a domain that failed is tried last. */
        const val FAILED_MILLIS = 10 * 60 * 1000L

        /** How long another domain is used before the main one gets another try. */
        const val MAIN_RETRY_MILLIS = 60 * 60 * 1000L

        private const val MAX_NAMES = 10

        // The last label starts with a letter, so an IP address is not a name.
        private const val LABEL = "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?"
        private val NAME = Regex("($LABEL\\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])")

        private fun valid(names: List<String>) =
            names.filter { it.length <= 253 && NAME.matches(it) }.distinct().take(MAX_NAMES)

        private fun origin(url: HttpUrl): HttpUrl = "${url.scheme}://${url.host}:${url.port}/".toHttpUrl()
    }
}
