/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

/** How the chosen apps are treated when split tunnelling is on. */
enum class SplitTunnelMode {
    /** Every app uses the VPN except the chosen ones (`ExcludedApplications`). */
    EXCLUDE,

    /** Only the chosen apps use the VPN (`IncludedApplications`). */
    INCLUDE,
}

/**
 * The user's split-tunnelling choice, as [SplitTunnelStore] keeps it. Each mode has its own list,
 * so switching modes never loses the other one. Package names only: no secrets, but still never
 * logged (they say which apps are installed); log counts.
 *
 * What the tunnel actually gets is [TunnelApps], computed by [SplitTunnelRules.resolve].
 */
data class SplitTunnelSetting(
    val enabled: Boolean = false,
    val mode: SplitTunnelMode = SplitTunnelMode.EXCLUDE,
    val excluded: Set<String> = emptySet(),
    val included: Set<String> = emptySet(),
) {
    /** The list of the current [mode]. */
    val selected: Set<String>
        get() = packagesFor(mode)

    fun packagesFor(mode: SplitTunnelMode): Set<String> = when (mode) {
        SplitTunnelMode.EXCLUDE -> excluded
        SplitTunnelMode.INCLUDE -> included
    }

    /** This setting with the list of [mode] replaced by [packages]. */
    fun withPackages(mode: SplitTunnelMode, packages: Set<String>): SplitTunnelSetting = when (mode) {
        SplitTunnelMode.EXCLUDE -> copy(excluded = packages)
        SplitTunnelMode.INCLUDE -> copy(included = packages)
    }

    /** This setting without [packages] in either list. */
    fun without(packages: Collection<String>): SplitTunnelSetting =
        copy(excluded = excluded - packages.toSet(), included = included - packages.toSet())

    override fun toString(): String =
        "SplitTunnelSetting(enabled=$enabled, mode=$mode, excluded=${excluded.size}, included=${included.size})"

    companion object {
        /** Split tunnelling off: every app uses the VPN. */
        val DEFAULT = SplitTunnelSetting()
    }
}

/**
 * Which apps use the tunnel, as one RouteVPN config carries it: nothing, one
 * `ExcludedApplications` line or one `IncludedApplications` line in `[Interface]` (the engine's
 * parser rejects both at once). The lists are sorted, never empty, and hold only installed apps
 * other than RouteVPN itself ([SplitTunnelRules.resolve]).
 */
sealed class TunnelApps {
    /** Every app uses the VPN (split tunnelling off, or nothing usable chosen). */
    object All : TunnelApps() {
        override fun toString() = "TunnelApps.All"
    }

    /** Every app except [packages] uses the VPN. */
    data class Excluded(val packages: List<String>) : TunnelApps() {
        override fun toString() = "TunnelApps.Excluded(${packages.size})"
    }

    /** Only [packages] use the VPN. */
    data class Included(val packages: List<String>) : TunnelApps() {
        override fun toString() = "TunnelApps.Included(${packages.size})"
    }

    /** Number of listed apps (0 for [All]); for logs, which never name the apps. */
    val count: Int
        get() = when (this) {
            All -> 0
            is Excluded -> packages.size
            is Included -> packages.size
        }
}
