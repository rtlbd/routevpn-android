/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

/**
 * The fleet servers that did not complete a handshake in time lately while another server did, so
 * that the next connect with Auto starts with one that worked ([ServerOrder.auto]). In memory only,
 * by server public key.
 *
 * Silence counts against a server only once the network is known to work: when another server
 * answers in the same connect ([answered]). If nobody answered, nobody is marked: the phone may
 * simply have had no connection. A mark lasts [keepMillis]. A handshake with the server removes it,
 * and [forgetAll] removes every mark: another network may reach servers this one could not. An
 * attempt that began before [forgetAll] leaves no mark either ([Attempt]). A cancelled attempt and a
 * config the engine refused never count. Thread-safe.
 */
class SilentServers(private val keepMillis: Long = KEEP_MILLIS) {
    /** One wait for a server's handshake, from [begin]. */
    class Attempt internal constructor(internal val serverPublicKey: String, internal val generation: Long)

    private val marks = HashMap<String, Long>()
    private var generation = 0L

    @Synchronized
    fun begin(serverPublicKey: String) = Attempt(serverPublicKey, generation)

    /**
     * The server completed a handshake, after the servers of [silent] had not in the same connect:
     * those are marked. [now] is the monotonic clock.
     */
    @Synchronized
    fun answered(serverPublicKey: String, silent: List<Attempt>, now: Long) {
        for (attempt in silent) if (attempt.generation == generation) marks[attempt.serverPublicKey] = now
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
