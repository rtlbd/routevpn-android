/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.amnezia.awg.config.Config
import org.amnezia.awg.dns.proxy.DnsProxy
import org.amnezia.awg.dns.proxy.EncryptedDns
import org.amnezia.awg.splittunnel.TunnelAppsUpdate
import org.amnezia.awg.vpn.DnsSource
import java.io.IOException

/** How the last DNS change went, until the screen has shown it ([DnsApplier.shown]). */
sealed interface DnsOutcome {
    /** The VPN was on and reconnected with the new servers. */
    data object Reconnected : DnsOutcome

    /** The VPN was on and uses the new server already: the app asks it, so nothing had to reconnect. */
    data object Changed : DnsOutcome

    /** The VPN is off (or was never used): the next connect uses the new servers. */
    data object Saved : DnsOutcome

    /** Stored, but the tunnel kept its old servers. */
    data class Failed(val error: Throwable) : DnsOutcome

    /** Not even stored. */
    data class SaveFailed(val error: Throwable) : DnsOutcome
}

/** The saved RouteVPN tunnel; the app's is `RouteTunnel.setDns`. */
fun interface DnsTarget {
    /** Saves the config [transform] makes of the saved one; the same object means no change. */
    suspend fun rewrite(transform: suspend (Config) -> Config): TunnelAppsUpdate
}

/** Where the queries of a tunnel with encrypted DNS go; the app's is `DnsProxy.use`. */
fun interface EncryptedDnsSink {
    fun use(server: EncryptedDns)
}

/**
 * Stores DNS changes and applies them to the saved RouteVPN tunnel; also the [DnsSource] every
 * connect goes through. One per process, in the application scope, so a change made right before
 * leaving the screen is still applied. Plain Kotlin, JVM-tested.
 *
 * A change is stored at once and applied [debounceMillis] after the last one, so trying a few
 * choices reconnects once. An apply that has started is never cancelled. Changes that leave the server
 * in use as it is (the user's list) are only stored.
 *
 * Logs fixed text and exception class names only, never addresses.
 */
class DnsApplier(
    private val scope: CoroutineScope,
    private val store: DnsStore,
    private val target: DnsTarget,
    private val proxy: EncryptedDnsSink,
    private val debounceMillis: Long = DEBOUNCE_MILLIS,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : DnsSource {
    private val mutex = Mutex()
    private var pending: Job? = null

    /** The server in use changed since the last apply. Guarded by [mutex]. */
    private var changed = false

    private val _outcome = MutableStateFlow<DnsOutcome?>(null)

    /** Kept until [shown], so a failure after the screen closed is seen when it opens again. */
    val outcome: StateFlow<DnsOutcome?> = _outcome.asStateFlow()

    fun shown(outcome: DnsOutcome) {
        _outcome.compareAndSet(outcome, null)
    }

    /** The user chose [setting]. Call on the main thread. */
    fun change(setting: DnsSetting) {
        pending?.cancel()
        pending = scope.launch {
            val apply = withContext(NonCancellable) {
                mutex.withLock {
                    try {
                        val before = store.get().upstream
                        store.set(setting)
                        if (before != setting.upstream) changed = true
                        changed
                    } catch (e: Exception) {
                        log("Could not save the DNS setting", e)
                        _outcome.value = DnsOutcome.SaveFailed(e)
                        false
                    }
                }
            }
            if (!apply) return@launch
            delay(debounceMillis)
            withContext(NonCancellable) { applyStored() }
        }
    }

    /** Retry after [DnsOutcome.Failed]. */
    fun retry() {
        scope.launch { withContext(NonCancellable) { applyStored() } }
    }

    /** For the start of the app: the saved tunnel may use an encrypted server already. */
    suspend fun start() {
        store.active()?.let(proxy::use)
    }

    /**
     * For the start of the app, once its tunnels are loaded: applies a stored change that never
     * reached the saved tunnel (the app was killed right after it, or applying it failed). Nothing
     * happens, and nothing reconnects, if they agree.
     */
    suspend fun reconcile() = withContext(NonCancellable) { applyStored(quiet = true) }

    private suspend fun applyStored(quiet: Boolean = false) = mutex.withLock {
        changed = false
        try {
            var switched = false
            val upstream = store.get().upstream
            val update = target.rewrite { current ->
                // First change since the app has this setting: the saved line is still RouteVPN's own.
                val server = store.serverDns() ?: DnsRules.of(current).also { store.setServerDns(it) }
                switched = DnsRules.isEncrypted(current) && upstream is DnsUpstream.Encrypted && store.active() != upstream.server
                DnsRules.apply(current, entries(upstream) ?: server)
            }
            // Only now: until here the tunnel still sent its queries to the old one.
            if (upstream !is DnsUpstream.Encrypted) store.setActive(null)
            if (!quiet) when (update) {
                TunnelAppsUpdate.RECONNECTED -> _outcome.value = DnsOutcome.Reconnected
                TunnelAppsUpdate.SAVED, TunnelAppsUpdate.NO_TUNNEL -> _outcome.value = DnsOutcome.Saved
                TunnelAppsUpdate.UNCHANGED -> if (switched) _outcome.value = DnsOutcome.Changed
            }
            log("DNS applied: $update", null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("Could not apply the DNS setting", e)
            _outcome.value = DnsOutcome.Failed(e)
        }
    }

    /** For a config RouteVPN just sent: remembers its `DNS` line and puts the user's in its place. */
    override suspend fun apply(config: Config): Config {
        // A saved config that is used again already carries the user's choice.
        if (!DnsRules.isEncrypted(config)) keep { store.setServerDns(DnsRules.of(config)) }
        return entries(store.get().upstream)?.let { DnsRules.apply(config, it) } ?: config
    }

    override suspend fun sent(): List<String>? = store.serverDns()

    override suspend fun restore(config: Config, sent: List<String>?): Config {
        if (sent != null) keep { store.setServerDns(sent) }
        return (entries(store.get().upstream) ?: sent)?.let { DnsRules.apply(config, it) } ?: config
    }

    /** A connect must not lose the user's choice because these notes could not be written (storage full). */
    private suspend fun keep(write: suspend () -> Unit) = try {
        write()
    } catch (e: IOException) {
        log("Could not store the DNS servers in use", e)
    }

    /** The `DNS` line for [upstream], which answers from now on if it is encrypted; null for RouteVPN's own. */
    private suspend fun entries(upstream: DnsUpstream): List<String>? = when (upstream) {
        DnsUpstream.Server -> null
        is DnsUpstream.Plain -> upstream.servers
        is DnsUpstream.Encrypted -> {
            keep { store.setActive(upstream.server) }
            proxy.use(upstream.server)
            listOf(DnsProxy.ADDRESS)
        }
    }

    companion object {
        const val DEBOUNCE_MILLIS = 700L
    }
}
