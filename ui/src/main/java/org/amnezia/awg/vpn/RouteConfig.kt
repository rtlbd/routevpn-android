/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.amnezia.awg.config.BadConfigException
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.splittunnel.SplitTunnelRules
import org.amnezia.awg.splittunnel.TunnelApps
import java.io.IOException

/**
 * Turns the config text of a Core connection (`config.text` of `GET /vpn/connections/{id}`) into a
 * [Config] for this device.
 *
 * The server never sends a `PrivateKey` (docs/api/core-api.md): the device adds its own,
 * from `DeviceKeyStore`. Any `PrivateKey` line the server sends anyway is dropped. The result is
 * parsed by the engine's own parser, so a broken server config fails here with
 * [BadConfigException] instead of reaching the tunnel. Plain Kotlin, JVM-testable.
 *
 * Split tunnelling: per-app lines the server sends are dropped too, and [apps] (from the phone's
 * setting, see [SplitTunnelRules]) adds at most one `ExcludedApplications` or
 * `IncludedApplications` line to `[Interface]`.
 *
 * Neither the text nor the result may be logged: they contain the private key.
 */
object RouteConfig {
    @Throws(BadConfigException::class, IOException::class)
    fun build(serverConfig: String, privateKey: Key, apps: TunnelApps = TunnelApps.All): Config =
        Config.parse(SplitTunnelRules.apply(withPrivateKey(serverConfig, privateKey.toBase64()), apps).byteInputStream())

    /** [serverConfig] with `PrivateKey = [privateKeyBase64]` as the first line of `[Interface]`. */
    fun withPrivateKey(serverConfig: String, privateKeyBase64: String): String {
        val out = StringBuilder()
        var inInterface = false
        var inserted = false
        for (rawLine in serverConfig.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            if (trimmed.startsWith("[")) {
                inInterface = trimmed.equals("[Interface]", ignoreCase = true)
                out.append(line).append('\n')
                if (inInterface && !inserted) {
                    out.append("PrivateKey = ").append(privateKeyBase64).append('\n')
                    inserted = true
                }
                continue
            }
            if (inInterface && trimmed.substringBefore('=').trim().equals("PrivateKey", ignoreCase = true)) continue
            out.append(line).append('\n')
        }
        return out.toString()
    }
}
