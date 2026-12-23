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
import org.amnezia.awg.splittunnel.TunnelAppsUpdate
import org.amnezia.awg.vpn.DnsSource

/** How the last DNS change went, until the screen has shown it ([DnsApplier.shown]). */
sealed interface DnsOutcome {
    /** The VPN was on and reconnected with the new servers. */
    data object Reconnected : DnsOutcome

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

/**
 * Stores DNS changes and applies them to the saved RouteVPN tunnel; also the [DnsSource] every
 * connect goes through. One per process, in the application scope, so a change made right before
 * leaving the screen is still applied. Plain Kotlin, JVM-tested.
 *
 * A change is stored at once and applied [debounceMillis] after the last one, so trying a few
 * choices reconnects once. An apply that has started is never cancelled.
 *
 * Logs fixed text and exception class names only, never addresses.
 */
class DnsApplier(
    private val scope: CoroutineScope,
    private val store: DnsStore,
    private val target: DnsTarget,
    private val debounceMillis: Long = DEBOUNCE_MILLIS,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : DnsSource {
    private val mutex = Mutex()
    private var pending: Job? = null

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
            val stored = withContext(NonCancellable) {
                mutex.withLock {
                    try {
                        store.set(setting)
                        true
                    } catch (e: Exception) {
                        log("Could not save the DNS setting", e)
                        _outcome.value = DnsOutcome.SaveFailed(e)
                        false
                    }
                }
            }
            if (!stored) return@launch
            delay(debounceMillis)
            withContext(NonCancellable) { applyStored() }
        }
    }

    /** Retry after [DnsOutcome.Failed]. */
    fun retry() {
        scope.launch { withContext(NonCancellable) { applyStored() } }
    }

    private suspend fun applyStored() = mutex.withLock {
        try {
            val update = target.rewrite { current ->
                // First change since the app has this setting: the saved line is still RouteVPN's own.
                val server = store.serverDns() ?: DnsRules.of(current).also { store.setServerDns(it) }
                DnsRules.apply(current, store.get().servers ?: server)
            }
            when (update) {
                TunnelAppsUpdate.RECONNECTED -> _outcome.value = DnsOutcome.Reconnected
                TunnelAppsUpdate.SAVED, TunnelAppsUpdate.NO_TUNNEL -> _outcome.value = DnsOutcome.Saved
                TunnelAppsUpdate.UNCHANGED -> Unit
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
        store.setServerDns(DnsRules.of(config))
        return store.get().servers?.let { DnsRules.apply(config, it) } ?: config
    }

    companion object {
        const val DEBOUNCE_MILLIS = 700L
    }
}
