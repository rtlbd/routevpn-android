/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

/**
 * The fleet servers that did not complete a handshake in time lately, so that the next connect with
 * Auto starts with one that worked ([ServerOrder.auto]). In memory only, by server public key.
 *
 * A mark lasts [keepMillis]. A handshake with the server removes it, and [forgetAll] removes every
 * mark: another network may reach servers this one could not. An attempt that began before
 * [forgetAll] leaves no mark either ([Attempt]). Only a handshake timeout is marked, never a
 * cancelled attempt or a config the engine refused. Thread-safe.
 */
class SilentServers(private val keepMillis: Long = KEEP_MILLIS) {
    /** One wait for a server's handshake, from [begin]. */
    class Attempt internal constructor(internal val serverPublicKey: String, internal val generation: Long)

    private val marks = HashMap<String, Long>()
    private var generation = 0L

    @Synchronized
    fun begin(serverPublicKey: String) = Attempt(serverPublicKey, generation)

    /** The server of [attempt] stayed silent; [now] is the monotonic clock. */
    @Synchronized
    fun timedOut(attempt: Attempt, now: Long) {
        if (attempt.generation == generation) marks[attempt.serverPublicKey] = now
    }

    /** The server completed a handshake. */
    @Synchronized
    fun answered(serverPublicKey: String) {
        marks.remove(serverPublicKey)
    }

    @Synchronized
    fun isSilent(serverPublicKey: String, now: Long): Boolean {
        val at = marks[serverPublicKey] ?: return false
        if (now - at < keepMillis) return true
        marks.remove(serverPublicKey)
        return false
    }

    /** The phone's network changed or was lost, or the user signed out. */
    @Synchronized
    fun forgetAll() {
        generation++
        marks.clear()
    }

    companion object {
        const val KEEP_MILLIS = 60 * 60_000L
    }
}
