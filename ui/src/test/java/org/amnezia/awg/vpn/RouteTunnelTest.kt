/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.amnezia.awg.account.store.TunnelOwnershipStore
import org.amnezia.awg.backend.Statistics
import org.amnezia.awg.backend.Tunnel
import org.amnezia.awg.config.Config
import org.amnezia.awg.crypto.KeyPair
import org.amnezia.awg.databinding.ObservableSortedKeyedArrayList
import org.amnezia.awg.model.ObservableTunnel
import org.amnezia.awg.model.TunnelComparator
import org.amnezia.awg.model.TunnelOperations
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * [RouteTunnel] and [RouteTunnelGateway] over a manager without the engine: the lock, the tile's
 * "off" and what [RouteTunnel.putBack] leaves. (Reading a saved config needs Android's main thread.)
 */
class RouteTunnelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val ownership by lazy {
        TunnelOwnershipStore(PreferenceDataStoreFactory.create(scope = scope) { File(folder.root, "t.preferences_pb") })
    }
    private val manager = FakeManager()
    private val old = config()
    private val silent = config()

    @After
    fun stop() = scope.cancel()

    private fun config() = RouteConfig.build(SERVER_CONFIG, KeyPair().privateKey)

    /** The RouteVPN tunnel with [silent] saved, and up. */
    private suspend fun running(): ObservableTunnel {
        val tunnel = RouteTunnel.save(silent, manager, ownership)
        RouteTunnel.up(tunnel, manager)
        return tunnel
    }

    private suspend fun putBack(config: Config?) = RouteTunnel.putBack(config, manager, ownership)

    @Test
    fun onlyTheTilesOffCounts() = runBlocking {
        val before = RouteTunnel.switchedOff.value
        val tunnel = running()
        RouteTunnel.save(old, manager, ownership)
        RouteTunnel.reconnect(tunnel, 0, manager)
        assertEquals(listOf("up", "down", "up"), manager.calls.filter { it == "up" || it == "down" })
        RouteTunnel.down(manager, ownership)
        RouteTunnel.up(tunnel, manager)
        putBack(old)
        assertEquals(before, RouteTunnel.switchedOff.value)
        assertEquals(Tunnel.State.UP, RouteTunnel.toggle(tunnel, manager))
        assertEquals("on", before, RouteTunnel.switchedOff.value)
        assertEquals(Tunnel.State.DOWN, RouteTunnel.toggle(tunnel, manager))
        assertEquals("off", before + 1, RouteTunnel.switchedOff.value)
        assertEquals(Tunnel.State.DOWN, tunnel.state)
    }

    @Test
    fun theOffIsCountedBeforeTheEngineStops() = runBlocking {
        val tunnel = running()
        val before = RouteTunnel.switchedOff.value
        manager.onState = { assertEquals(before + 1, RouteTunnel.switchedOff.value) }
        RouteTunnel.toggle(tunnel, manager)
        assertEquals(Tunnel.State.DOWN, tunnel.state)
    }

    @Test
    fun aTileTapCannotStartATunnelThatIsBeingDeleted() = runBlocking {
        val tunnel = running()
        val before = RouteTunnel.switchedOff.value
        val deleting = CompletableDeferred<Unit>()
        manager.deleteGate = deleting
        val putBack = async { putBack(null) }
        while ("delete" !in manager.calls) yield()
        // Down and about to go: the tile shows "off", so this tap means "on".
        assertEquals(Tunnel.State.DOWN, tunnel.state)
        val tap = async { RouteTunnel.toggle(tunnel, manager) }
        repeat(20) { yield() }
        deleting.complete(Unit)
        assertTrue(putBack.await())
        assertEquals(Tunnel.State.DOWN, tap.await())
        assertEquals("only running()", 1, manager.calls.count { it == "up" })
        assertEquals(before, RouteTunnel.switchedOff.value)
    }

    @Test
    fun putBackStoresTheOldConfigOnTheStoppedTunnel() = runBlocking {
        val tunnel = running()
        assertTrue(putBack(old))
        assertEquals(Tunnel.State.DOWN, tunnel.state)
        assertSame(tunnel, manager.getTunnels()[RouteTunnel.NAME])
        assertEquals(old, tunnel.config)
        assertEquals("stopped first", listOf("down", "store"), manager.calls.takeLast(2))
    }

    @Test
    fun putBackWithoutAnOldConfigDeletesTheTunnel() = runBlocking {
        running()
        assertTrue(putBack(null))
        assertNull(manager.getTunnels()[RouteTunnel.NAME])
        // Sign-out may have been faster.
        assertTrue(putBack(old))
        assertNull("never created", manager.getTunnels()[RouteTunnel.NAME])
    }

    @Test
    fun putBackChangesNothingWhenTheTunnelStaysUp() = runBlocking {
        val tunnel = running()
        manager.onState = { throw IOException("engine") }
        assertFalse(putBack(old))
        assertFalse(putBack(null))
        assertSame(tunnel, manager.getTunnels()[RouteTunnel.NAME])
        assertEquals(silent, tunnel.config)
    }

    @Test
    fun aConfigThatCannotBeStoredTakesTheTunnelWithIt() = runBlocking {
        running()
        manager.storeError = IOException("no space")
        assertTrue(putBack(old))
        assertNull(manager.getTunnels()[RouteTunnel.NAME])
    }

    @Test
    fun putBackSaysWhenTheTunnelCannotBeDeletedEither() = runBlocking {
        running()
        manager.storeError = IOException("no space")
        manager.deleteError = IOException("read-only")
        try {
            putBack(old)
            fail("no exception")
        } catch (e: IOException) {
            assertEquals("read-only", e.message)
        }
    }

    @Test
    fun cancellationIsNoStoreFailure() = runBlocking {
        running()
        manager.storeError = CancellationException("cancelled")
        try {
            putBack(old)
            fail("no exception")
        } catch (e: CancellationException) {
            assertFalse("delete" in manager.calls)
        }
    }

    @Test
    fun theGatewayFollowsTheTunnel() = runBlocking {
        val gateway = RouteTunnelGateway(manager, ownership)
        gateway.refresh()
        assertEquals(TunnelStatus.DOWN, gateway.status.value)
        gateway.save(silent)
        gateway.up()
        assertEquals(TunnelStatus.CONNECTING, gateway.status.value)
        val first = manager.getTunnels()[RouteTunnel.NAME]!!
        assertTrue(gateway.putBack(null))
        assertEquals(TunnelStatus.DOWN, gateway.status.value)
        assertNull(manager.getTunnels()[RouteTunnel.NAME])
        first.onStateChanged(Tunnel.State.UP)
        assertEquals("the deleted tunnel is not followed", TunnelStatus.DOWN, gateway.status.value)

        // The next connect makes a new tunnel: that one counts, not the deleted one.
        gateway.save(silent)
        gateway.up()
        val second = manager.getTunnels()[RouteTunnel.NAME]!!
        assertNotSame(first, second)
        second.onConnectionStatusChanged(ObservableTunnel.ConnectionStatus.CONNECTED)
        assertEquals(TunnelStatus.CONNECTED, gateway.status.value)
        first.onStateChanged(Tunnel.State.DOWN)
        assertEquals(TunnelStatus.CONNECTED, gateway.status.value)

        assertTrue(gateway.putBack(old))
        assertEquals(TunnelStatus.DOWN, gateway.status.value)
        assertEquals(old, second.config)
        val off = gateway.switchedOff.value
        gateway.up()
        RouteTunnel.toggle(second, manager)
        assertEquals(TunnelStatus.DOWN, gateway.status.value)
        assertEquals(off + 1, gateway.switchedOff.value)
    }

    @Test
    fun theGatewaysStatusIsRightAfterAFailedPutBack() = runBlocking {
        val gateway = RouteTunnelGateway(manager, ownership)
        gateway.save(silent)
        gateway.up()
        manager.onState = { throw IOException("engine") }
        assertFalse(gateway.putBack(null))
        assertEquals("still up", TunnelStatus.CONNECTING, gateway.status.value)
        manager.onState = {}
        manager.deleteError = IOException("read-only")
        try {
            gateway.putBack(null)
            fail("no exception")
        } catch (e: IOException) {
            assertEquals(TunnelStatus.DOWN, gateway.status.value)
        }
    }

    /** `TunnelManager` without an engine or files; [calls] is what it was asked to do, in order. */
    private class FakeManager : TunnelOperations {
        private val tunnels = ObservableSortedKeyedArrayList<String, ObservableTunnel>(TunnelComparator)
        val calls = mutableListOf<String>()

        /** Runs before a state change; may throw. */
        var onState: () -> Unit = {}
        var storeError: Exception? = null
        var deleteError: Exception? = null
        var deleteGate: CompletableDeferred<Unit>? = null

        override suspend fun getTunnels() = tunnels

        override suspend fun create(name: String, config: Config?): ObservableTunnel {
            calls += "create"
            return ObservableTunnel(this, name, config, Tunnel.State.DOWN).also(tunnels::add)
        }

        override suspend fun delete(tunnel: ObservableTunnel) {
            calls += "delete"
            deleteGate?.await()
            deleteError?.let { throw it }
            tunnels.remove(tunnel)
        }

        override suspend fun setTunnelConfig(tunnel: ObservableTunnel, config: Config): Config {
            calls += "store"
            storeError?.let { throw it }
            return tunnel.onConfigChanged(config)!!
        }

        override suspend fun setTunnelState(tunnel: ObservableTunnel, state: Tunnel.State): Tunnel.State {
            onState()
            calls += if (state == Tunnel.State.UP) "up" else "down"
            return tunnel.onStateChanged(state)
        }

        override suspend fun getTunnelConfig(tunnel: ObservableTunnel): Config = tunnel.config!!

        override suspend fun setTunnelName(tunnel: ObservableTunnel, name: String): String = error("not used")

        override suspend fun getTunnelStatistics(tunnel: ObservableTunnel): Statistics = error("not used")

    }
}
