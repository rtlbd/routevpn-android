/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import java.util.Locale

/** How a connect or region change reached the engine. */
enum class ConnectPath {
    /** Local connect (a region or Auto): a server of the network profile answered, no Core call. */
    LOCAL,

    /** Local switch after the forced profile refresh (every server had failed once). */
    LOCAL_AFTER_REFRESH,

    /** `POST /vpn/connect` (and polling), the config the Core sent. */
    CORE,
}

/** Why a connect went to the Core ([ConnectPath.CORE]). */
enum class CoreReason {
    /** AUTO is chosen and the profile has no order for it (`auto_rank`): the Core picks the server. */
    AUTO,

    /** `features.local_switching` is off and no profile is stored. */
    DISABLED,

    /** AUTO is chosen and the phone has no network: no server was tried. */
    NO_NETWORK,

    /** No usable profile (none yet, e.g. the device's first connect, expired, or not confirmed). */
    NO_PROFILE,

    /** The profile has no server in the chosen region. */
    NO_SERVER_IN_REGION,

    /** The device key could not be read. */
    NO_DEVICE_KEY,

    /** No candidate server could be turned into a config. */
    NO_USABLE_SERVER,

    /** The config saved before cannot be read, so it could not be put back: no server was tried. */
    SAVED_CONFIG_UNREADABLE,

    /**
     * The engine refused a local config, or could not look up the names of two servers (the Core path
     * will show its own error if it fails too).
     */
    ENGINE_ERROR,

    /**
     * Every server tried timed out: a region's also after the forced refresh, AUTO's once (or the
     * network went away while they were tried).
     */
    LOCAL_FAILED,
}

/**
 * One connect or region change, for measuring (ADR-0048 Phase 4): the path, how many fleet
 * servers were tried and timed out, and the times from the tap. In memory only; no region,
 * address, key, endpoint or obfuscation value.
 *
 * @property tapToUpMillis tap → config applied and the tunnel up (monotonic clock).
 * @property tapToHandshakeMillis tap → first handshake with the new server: for a local switch the
 *   handshake check itself (±[LocalSwitchPolicy.pollIntervalMillis]); for the Core path the
 *   tunnel's CONNECTED status (the engine checks once a second). Null if none was seen before the
 *   next connect or disconnect.
 */
data class SwitchRecord(
    val path: ConnectPath,
    val coreReason: CoreReason?,
    val fromDown: Boolean,
    val serversTried: Int,
    val timeouts: Int,
    val refreshed: Boolean,
    val tapToUpMillis: Long?,
    val tapToHandshakeMillis: Long?,
) {
    /** The log line (`AmneziaWG/VpnController`); counts and times only. */
    fun logLine(): String = buildString {
        append("Connect: path=").append(path.name.lowercase(Locale.ROOT))
        coreReason?.let { append(" reason=").append(it.name.lowercase(Locale.ROOT)) }
        append(" from=").append(if (fromDown) "down" else "up")
        append(" servers_tried=").append(serversTried)
        append(" timeouts=").append(timeouts)
        append(" refreshed=").append(refreshed)
        append(" tap_to_up_ms=").append(tapToUpMillis ?: "none")
        append(" tap_to_handshake_ms=").append(tapToHandshakeMillis ?: "none")
    }
}

/** The last [capacity] [SwitchRecord]s of this process, newest last. Thread-safe. */
class SwitchHistory(private val capacity: Int = 20) {
    private val records = ArrayDeque<SwitchRecord>()

    @Synchronized
    fun add(record: SwitchRecord) {
        records.addLast(record)
        while (records.size > capacity) records.removeFirst()
    }

    /** A copy, oldest first. */
    val recent: List<SwitchRecord>
        @Synchronized get() = records.toList()
}

/**
 * Timing of the local switch.
 *
 * @property handshakeTimeoutMillis how long each server gets, after the tunnel is up, to complete
 *   a handshake before the next one is tried.
 * @property pollIntervalMillis how often the engine's statistics are read while waiting.
 * @property maxAutoServers how many servers a connect with AUTO tries before it asks the Core.
 */
data class LocalSwitchPolicy(
    val handshakeTimeoutMillis: Long = 3_000L,
    val pollIntervalMillis: Long = 100L,
    val maxAutoServers: Int = 3,
)
