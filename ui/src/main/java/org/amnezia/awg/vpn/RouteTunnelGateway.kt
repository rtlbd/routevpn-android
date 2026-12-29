/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.util.Log
import androidx.databinding.Observable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.amnezia.awg.BR
import org.amnezia.awg.account.store.TunnelOwnershipStore
import org.amnezia.awg.backend.Statistics
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.Key
import org.amnezia.awg.model.ObservableTunnel
import org.amnezia.awg.model.TunnelManager
import org.amnezia.awg.model.TunnelOperations

/**
 * [TunnelGateway] over the real "RouteVPN" tunnel: every change goes through [RouteTunnel] and so
 * through [TunnelManager] (engine calls on Dispatchers.IO, running set saved for Always-on and boot
 * restore). The status follows the tunnel's data-binding properties `state` and
 * `connectionStatus`, the same ones the classic tunnel list shows.
 *
 * It is also the local switch's [HandshakeProbe]: the engine's per-peer statistics, read the same
 * way as the handshake check in [refresh] (no lock: a read-only engine query).
 *
 * Call [close] when the owner goes away (ViewModel.onCleared) to drop the property callback.
 */
class RouteTunnelGateway(
    private val manager: TunnelOperations,
    private val ownership: TunnelOwnershipStore,
) : TunnelGateway, HandshakeProbe {
    private val _status = MutableStateFlow<TunnelStatus?>(null)
    override val status: StateFlow<TunnelStatus?> = _status.asStateFlow()

    @Volatile
    private var observed: ObservableTunnel? = null

    /** A handshake seen in the statistics while `connectionStatus` had not caught up (see [refresh]). */
    @Volatile
    private var handshakeSeen = false

    private val callback = object : Observable.OnPropertyChangedCallback() {
        override fun onPropertyChanged(sender: Observable?, propertyId: Int) {
            if (propertyId == BR.state || propertyId == BR.connectionStatus || propertyId == BR._all) publish()
        }
    }

    override suspend fun refresh() {
        val tunnel = RouteTunnel.find(manager, ownership)
        attach(tunnel)
        // A tunnel brought up before this process started (Always-on, boot) has no connection
        // status yet, and the engine reports the first handshake only once. Ask the engine once.
        handshakeSeen = tunnel != null && tunnel.state == Tunnel.State.UP &&
            tunnel.connectionStatus != ObservableTunnel.ConnectionStatus.CONNECTED &&
            hasHandshake(tunnel)
        publish()
    }

    override suspend fun hasSavedConfig(): Boolean {
        val tunnel = RouteTunnel.find(manager, ownership) ?: return false
        return try {
            tunnel.getConfigAsync()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No usable saved config: ${e.javaClass.simpleName}")
            false
        }
    }

    override suspend fun savedConfig(): Config? {
        val tunnel = RouteTunnel.find(manager, ownership) ?: return null
        return tunnel.getConfigAsync()
    }

    override val switchedOff: StateFlow<Int>
        get() = RouteTunnel.switchedOff

    override suspend fun putBack(config: Config?): Boolean = try {
        RouteTunnel.putBack(config, manager, ownership)
    } finally {
        attach(RouteTunnel.find(manager, ownership))
        publish()
    }

    override suspend fun latestHandshakeMillis(peer: Key): Long = try {
        val tunnel = RouteTunnel.find(manager, ownership)
        if (tunnel == null || tunnel.state != Tunnel.State.UP) {
            0L
        } else {
            manager.getTunnelStatistics(tunnel).peer(peer)?.latestHandshakeEpochMillis ?: 0L
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        0L
    }

    /** Bytes carried since the tunnel started, for [TrafficFeed]; null if it is down or the engine cannot say. */
    suspend fun trafficTotals(): TrafficTotals? = try {
        val tunnel = observed?.takeIf { it.state == Tunnel.State.UP }
        val statistics = tunnel?.let { manager.getTunnelStatistics(it) }
        // No peers: the engine is between two starts.
        if (statistics == null || statistics.peers().isEmpty()) null else TrafficTotals(statistics.totalRx(), statistics.totalTx())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    override suspend fun save(config: Config) {
        attach(RouteTunnel.save(config, manager, ownership))
        publish()
    }

    override suspend fun up() {
        val tunnel = RouteTunnel.find(manager, ownership) ?: throw IllegalStateException("no RouteVPN tunnel")
        attach(tunnel)
        try {
            RouteTunnel.up(tunnel, manager)
        } finally {
            publish()
        }
    }

    override suspend fun down(): Boolean {
        val result = try {
            RouteTunnel.down(manager, ownership)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Could not bring the tunnel down: ${e.javaClass.simpleName}")
            false
        }
        publish()
        return result
    }

    fun close() {
        observed?.removeOnPropertyChangedCallback(callback)
        observed = null
    }

    private fun attach(tunnel: ObservableTunnel?) {
        val previous = observed
        if (previous === tunnel) return
        previous?.removeOnPropertyChangedCallback(callback)
        tunnel?.addOnPropertyChangedCallback(callback)
        observed = tunnel
        handshakeSeen = false
    }

    private fun publish() {
        val tunnel = observed
        if (tunnel == null || tunnel.state != Tunnel.State.UP) {
            handshakeSeen = false
            _status.value = TunnelStatus.DOWN
            return
        }
        val connected = tunnel.connectionStatus == ObservableTunnel.ConnectionStatus.CONNECTED || handshakeSeen
        _status.value = if (connected) TunnelStatus.CONNECTED else TunnelStatus.CONNECTING
    }

    private suspend fun hasHandshake(tunnel: ObservableTunnel): Boolean = try {
        val statistics: Statistics = manager.getTunnelStatistics(tunnel)
        statistics.peers().any { key -> (statistics.peer(key)?.latestHandshakeEpochMillis ?: 0L) > 0L }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    private companion object {
        const val TAG = "AmneziaWG/RouteTunnelGateway"
    }
}
