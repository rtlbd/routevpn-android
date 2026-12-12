/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

/** Tunnel names for the RouteVPN tunnel. Plain Kotlin, JVM-tested. */
object RouteTunnelNames {
    /** Name of the RouteVPN tunnel; valid for `Tunnel.isNameInvalid` (at most 15 characters). */
    const val NAME = "RouteVPN"

    private const val MOVED_BASE = "RouteVPN-old"
    private const val MAX_SUFFIX = 99

    /**
     * A free name for a tunnel the user created as [NAME] in the classic list, so the RouteVPN
     * screens can use [NAME] without touching it: "RouteVPN-old", then "RouteVPN-old2" up to
     * "RouteVPN-old99" (all valid tunnel names). Null if every one is [taken].
     */
    fun nameForUserTunnel(taken: (String) -> Boolean): String? =
        sequenceOf(MOVED_BASE)
            .plus((2..MAX_SUFFIX).asSequence().map { "$MOVED_BASE$it" })
            .firstOrNull { !taken(it) }
}
