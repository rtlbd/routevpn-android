/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.model

import org.amnezia.awg.backend.Statistics
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.config.Config
import org.amnezia.awg.databinding.ObservableSortedKeyedArrayList

/**
 * What `RouteTunnel` and the tunnels themselves need of [TunnelManager], its only implementation in
 * the app. The manager needs a running `Application`; JVM tests put a fake here.
 */
interface TunnelOperations {
    suspend fun getTunnels(): ObservableSortedKeyedArrayList<String, ObservableTunnel>

    suspend fun create(name: String, config: Config?): ObservableTunnel

    suspend fun delete(tunnel: ObservableTunnel)

    suspend fun getTunnelConfig(tunnel: ObservableTunnel): Config

    suspend fun setTunnelConfig(tunnel: ObservableTunnel, config: Config): Config

    suspend fun setTunnelName(tunnel: ObservableTunnel, name: String): String

    suspend fun setTunnelState(tunnel: ObservableTunnel, state: Tunnel.State): Tunnel.State

    suspend fun getTunnelStatistics(tunnel: ObservableTunnel): Statistics
}
