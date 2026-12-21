/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.account.network.NetworkProfile
import org.amnezia.awg.account.network.NetworkProfileParser
import org.amnezia.awg.account.network.NetworkServer
import org.amnezia.awg.config.BadConfigException
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.splittunnel.TunnelApps
import java.io.IOException

/** A fleet server whose values cannot become a tunnel config. The message names no value. */
class UnusableServerException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The tunnel config for one fleet server of the device's network profile (local switch, ADR-0048
 * Phase 4), built without asking the Core.
 *
 * It renders the same kind of text the Core sends as `config.text` and passes it through
 * [RouteConfig.build], so the device's private key, the split-tunnelling line and the engine's own
 * parser apply exactly as for a Core connection:
 *
 * ```
 * [Interface]
 * Address = <profile address>[, <profile IPv6 address>]
 * DNS = <profile DNS servers>
 * MTU = <profile MTU>            (left out: the engine's default)
 * <the server's own obfuscation parameters, in the Core's order>
 * [Peer]
 * PublicKey = <server public key>
 * Endpoint = <server endpoint>
 * AllowedIPs = <profile routes>
 * PersistentKeepalive = <profile keepalive>   (left out when 0)
 * ```
 *
 * No `PresharedKey`: fleet peers have none. Every value is checked again here (the profile model's
 * constructor checks nothing): a value that could add a line or a section, a `#`, or an obfuscation
 * key outside [NetworkProfileParser.ENGINE_PARAMS] (for example `Address` or `PrivateKey` sent as
 * "obfuscation") makes the server unusable, so it is skipped rather than half-applied.
 *
 * Neither the text nor the result may be logged: they hold the private key, the endpoint and the
 * obfuscation values. Plain Kotlin, JVM-tested.
 */
object LocalTunnelConfig {
    /**
     * The config for [server] of [profile] with [privateKey] and [apps]. Throws
     * [UnusableServerException] when the server's values cannot be used (the engine parser's
     * [BadConfigException] is wrapped in it).
     */
    @Throws(UnusableServerException::class)
    fun build(profile: NetworkProfile, server: NetworkServer, privateKey: Key, apps: TunnelApps = TunnelApps.All): Config {
        val text = text(profile, server)
        return try {
            RouteConfig.build(text, privateKey, apps)
        } catch (e: BadConfigException) {
            throw UnusableServerException("the engine parser refused the server's config (${e.reason})", e)
        } catch (e: IOException) {
            throw UnusableServerException("the server's config could not be read", e)
        }
    }

    /** The config text for [server] without a private key (see the class comment). */
    @Throws(UnusableServerException::class)
    fun text(profile: NetworkProfile, server: NetworkServer): String {
        val addresses = listOfNotNull(profile.address, profile.addressV6)
        val out = StringBuilder()
        out.append("[Interface]\n")
        out.line("Address", list("address", addresses))
        out.line("DNS", list("DNS", profile.dns))
        profile.mtu?.let { mtu ->
            if (mtu !in NetworkProfileParser.MIN_MTU..NetworkProfileParser.MAX_MTU) throw UnusableServerException("MTU out of range")
            out.line("MTU", mtu.toString())
        }
        val seen = HashSet<String>()
        for (param in server.obfuscation) {
            if (param.key !in NetworkProfileParser.ENGINE_PARAMS) throw UnusableServerException("unknown obfuscation key")
            if (!seen.add(param.key)) throw UnusableServerException("obfuscation key repeated")
            out.line(param.key, value("obfuscation", param.value))
        }
        out.append("\n[Peer]\n")
        out.line("PublicKey", value("public key", server.serverPublicKey))
        out.line("Endpoint", value("endpoint", server.endpoint))
        out.line("AllowedIPs", list("routes", profile.allowedIps))
        if (profile.persistentKeepalive > 0) out.line("PersistentKeepalive", profile.persistentKeepalive.toString())
        return out.toString()
    }

    private fun StringBuilder.line(key: String, value: String) {
        append(key).append(" = ").append(value).append('\n')
    }

    private fun list(what: String, values: List<String>): String {
        if (values.isEmpty()) throw UnusableServerException("no $what")
        return values.joinToString(", ") { value(what, it) }
    }

    /** One value: printable ASCII, no `#` (the parser would cut the line there), not blank. */
    private fun value(what: String, value: String): String {
        val text = value.trim()
        if (text.isEmpty() || text.any { it !in ' '..'~' || it == '#' }) throw UnusableServerException("unusable $what")
        return text
    }
}
