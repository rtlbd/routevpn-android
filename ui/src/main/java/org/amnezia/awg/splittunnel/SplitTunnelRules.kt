/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import org.amnezia.awg.BuildConfig
import org.amnezia.awg.config.BadConfigException
import org.amnezia.awg.config.Config
import java.io.IOException
import java.util.Locale

/**
 * Split-tunnelling rules for RouteVPN configs. Plain Kotlin, JVM-tested.
 *
 * The engine applies the lines itself: `GoBackend` calls `VpnService.Builder.addDisallowedApplication`
 * for every `ExcludedApplications` entry and `addAllowedApplication` for every
 * `IncludedApplications` entry. Both throw `PackageManager.NameNotFoundException` for an app that is
 * not installed (or not visible to RouteVPN on API 30+), and GoBackend does not catch it, so the
 * tunnel would not come up. GoBackend does nothing special for RouteVPN's own package either. That
 * is why [resolve] keeps only installed apps and never lists RouteVPN itself:
 *
 * - in EXCLUDE mode RouteVPN's own traffic (account API) keeps using the VPN, as the
 *   vpn-lifecycle rule "never exclude the app itself" asks;
 * - in INCLUDE mode RouteVPN is not added either, so its own API calls go outside the tunnel, as
 *   they do while the VPN is off. The exception is encrypted DNS, which RouteVPN sends for every
 *   app: `DnsRules.withOwnApp` adds RouteVPN when such a config is saved.
 *
 * Server lines: the RouteVPN Core does not send per-app lines, and any it sends anyway are dropped
 * ([apply]), like a `PrivateKey` in `RouteConfig.withPrivateKey`: only this phone's setting decides.
 *
 * Neither the config text nor the package names may be logged (the text holds the private key).
 */
object SplitTunnelRules {
    const val EXCLUDED_KEY = "ExcludedApplications"
    const val INCLUDED_KEY = "IncludedApplications"

    private val APP_KEYS = setOf(EXCLUDED_KEY.lowercase(Locale.ROOT), INCLUDED_KEY.lowercase(Locale.ROOT))

    /** An Android package name: dot-separated Java identifiers (ASCII), as the platform allows. */
    private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")

    /** Longest package name accepted (the platform limit is 255 characters per file name). */
    private const val MAX_PACKAGE_LENGTH = 255

    /** True if [name] is a well-formed package name, so it can never break a config line. */
    fun isValidPackageName(name: String): Boolean = name.length <= MAX_PACKAGE_LENGTH && PACKAGE_NAME.matches(name)

    /**
     * What the tunnel should carry for [setting]:
     * - off, or nothing usable left in the current mode's list: [TunnelApps.All];
     * - otherwise the current mode's list without malformed names, without [ownPackage] and
     *   without apps [isInstalled] says are missing (an [isInstalled] that throws counts as
     *   missing), sorted.
     *
     * [isInstalled] may block (PackageManager): call this off the main thread.
     */
    fun resolve(setting: SplitTunnelSetting, isInstalled: (String) -> Boolean, ownPackage: String): TunnelApps {
        if (!setting.enabled) return TunnelApps.All
        val packages = setting.selected.asSequence()
            .filter { isValidPackageName(it) && it != ownPackage }
            .distinct()
            .filter { installed(isInstalled, it) }
            .sorted()
            .toList()
        return appsOf(setting.mode, packages)
    }

    /**
     * [configText] with every `ExcludedApplications`/`IncludedApplications` line of `[Interface]`
     * removed and, unless [apps] is [TunnelApps.All], one line for [apps] added as the first line
     * of the first `[Interface]` section. Everything else is kept as it is (comments too); the
     * result is meant for `Config.parse`.
     */
    fun apply(configText: String, apps: TunnelApps): String {
        val appLine = line(apps)
        val out = StringBuilder()
        var inInterface = false
        var inserted = false
        for (rawLine in configText.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            // The engine's parser drops everything after '#' before it reads a line; so does this.
            val content = line.substringBefore('#').trim()
            if (content.startsWith("[")) {
                inInterface = content.equals("[Interface]", ignoreCase = true)
                out.append(line).append('\n')
                if (inInterface && !inserted) {
                    if (appLine != null) out.append(appLine).append('\n')
                    inserted = true
                }
                continue
            }
            if (inInterface && content.substringBefore('=').trim().lowercase(Locale.ROOT) in APP_KEYS) continue
            out.append(line).append('\n')
        }
        return out.toString()
    }

    /**
     * [config] rebuilt with [apps] (the saved RouteVPN config after a settings change). Goes
     * through the engine's own serialiser and parser, the same round trip `FileConfigStore` makes
     * on every save and load.
     */
    @Throws(BadConfigException::class, IOException::class)
    fun apply(config: Config, apps: TunnelApps): Config =
        Config.parse(apply(config.toAwgQuickString(), apps).byteInputStream())

    /** The per-app lines [config] carries now, as [TunnelApps] (sorted). */
    fun appsOf(config: Config): TunnelApps {
        val iface = config.`interface`
        if (iface.excludedApplications.isNotEmpty()) return appsOf(SplitTunnelMode.EXCLUDE, iface.excludedApplications.sorted())
        return appsOf(SplitTunnelMode.INCLUDE, iface.includedApplications.sorted())
    }

    /**
     * [config] without the apps [isInstalled] says are missing, or [config] itself when every
     * listed app is installed (or none is listed). An include list that ends up empty becomes
     * "every app uses the VPN", like an empty choice in [resolve]; so does one with only
     * [ownPackage] left, which is there for encrypted DNS.
     */
    @Throws(BadConfigException::class, IOException::class)
    fun withoutMissingApps(
        config: Config,
        ownPackage: String = BuildConfig.APPLICATION_ID,
        isInstalled: (String) -> Boolean,
    ): Config {
        val current = appsOf(config)
        val filtered = when (current) {
            TunnelApps.All -> return config
            is TunnelApps.Excluded -> appsOf(SplitTunnelMode.EXCLUDE, current.packages.filter { installed(isInstalled, it) })
            is TunnelApps.Included -> appsOf(
                SplitTunnelMode.INCLUDE,
                current.packages.filter { installed(isInstalled, it) }.takeIf { it != listOf(ownPackage) }.orEmpty(),
            )
        }
        return if (filtered == current) config else apply(config, filtered)
    }

    /** The `[Interface]` line for [apps], or null for [TunnelApps.All]. */
    fun line(apps: TunnelApps): String? = when (apps) {
        TunnelApps.All -> null
        is TunnelApps.Excluded -> apps.packages.takeIf { it.isNotEmpty() }?.let { "$EXCLUDED_KEY = ${it.joinToString(", ")}" }
        is TunnelApps.Included -> apps.packages.takeIf { it.isNotEmpty() }?.let { "$INCLUDED_KEY = ${it.joinToString(", ")}" }
    }

    private fun appsOf(mode: SplitTunnelMode, packages: List<String>): TunnelApps = when {
        packages.isEmpty() -> TunnelApps.All
        mode == SplitTunnelMode.EXCLUDE -> TunnelApps.Excluded(packages)
        else -> TunnelApps.Included(packages)
    }

    private fun installed(isInstalled: (String) -> Boolean, packageName: String): Boolean = try {
        isInstalled(packageName)
    } catch (e: Exception) {
        false
    }
}
