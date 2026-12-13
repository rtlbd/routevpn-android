/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.amnezia.awg.vpn.SplitTunnelSource

/** What [SplitTunnelTarget.apply] did to the RouteVPN tunnel. */
enum class TunnelAppsUpdate {
    /** No RouteVPN tunnel yet (signed out or never connected): the next connect uses the setting. */
    NO_TUNNEL,

    /** The saved config already had these apps. */
    UNCHANGED,

    /** The tunnel is down; its saved config now has the new apps. */
    SAVED,

    /** The tunnel was up and reconnected once with the new apps. */
    RECONNECTED,
}

/** The saved RouteVPN tunnel as the applier changes it; the app's is `RouteTunnel.setApps`. */
fun interface SplitTunnelTarget {
    /** Rewrites the saved RouteVPN config to carry [apps]. Throws on failure (old config kept). */
    suspend fun apply(apps: TunnelApps): TunnelAppsUpdate
}

/** The result of one apply, for the split-tunnelling screen. */
sealed class SplitTunnelApplyOutcome {
    /** The VPN was on and reconnected with the new apps. */
    object Reconnected : SplitTunnelApplyOutcome() {
        override fun toString() = "Reconnected"
    }

    /**
     * Stored for later: the VPN is off ([TunnelAppsUpdate.SAVED]) or there is no RouteVPN tunnel
     * yet ([TunnelAppsUpdate.NO_TUNNEL]). The next connect (and the tile, Always-on) uses it.
     */
    data class Saved(val update: TunnelAppsUpdate) : SplitTunnelApplyOutcome()

    /** The tunnel already had these apps (e.g. a change undone within the delay). Show nothing. */
    object Unchanged : SplitTunnelApplyOutcome() {
        override fun toString() = "Unchanged"
    }

    /**
     * Could not apply: show `ErrorMessages[error]`. The setting itself is stored; the tunnel keeps
     * its previous config (the engine restores it after a failed reconnect when it can).
     */
    data class Failed(val error: Throwable) : SplitTunnelApplyOutcome() {
        override fun toString() = "Failed(${error.javaClass.simpleName})"
    }

    /** A change ([SplitTunnelApplies.change]) could not be stored, so nothing was applied. */
    data class SaveFailed(val error: Throwable) : SplitTunnelApplyOutcome() {
        override fun toString() = "SaveFailed(${error.javaClass.simpleName})"
    }
}

/**
 * What the split-tunnelling screen needs from [SplitTunnelApplier] (a port, so the screen's logic
 * is tested with a fake).
 */
interface SplitTunnelApplies {
    /** One outcome per apply and per failed write, as it finishes. No replay. */
    val outcomes: Flow<SplitTunnelApplyOutcome>

    /**
     * Stores [transform] of the setting, then applies it after the debounce delay. Runs in the
     * application scope, so a screen that goes away right after a tap cannot leave a change stored
     * but never applied. A failed write is reported as [SplitTunnelApplyOutcome.SaveFailed].
     */
    fun change(transform: (SplitTunnelSetting) -> SplitTunnelSetting)

    /**
     * The screen stops: finishes the writes in flight and runs a waiting apply now. Returns the
     * result of that apply, or of the one already running, for a screen that can no longer collect
     * [outcomes]; null if nothing is pending.
     */
    fun flush(): Deferred<SplitTunnelApplyOutcome>?

    /** Applies the current setting now (Retry). */
    suspend fun applyNow(): SplitTunnelApplyOutcome
}

/**
 * Stores split-tunnelling changes and applies the setting to the saved RouteVPN tunnel. Plain
 * Kotlin, JVM-tested with fakes; one per process (`AccountContainer.splitTunnel.applier`), running
 * in the application scope so a change made on the screen is stored and applied after the screen
 * is gone.
 *
 * - [change]: the screen changed the setting. Writes it to [store], then [schedule]s the apply.
 * - [schedule]: the apply runs [debounceMillis] after the last call, so a burst of taps reconnects
 *   once.
 * - [flush]: the screen stops; writes in flight finish and a scheduled apply runs now instead of
 *   after the delay. Hands back the result of that apply, or of the one already running.
 * - [applyNow]: apply at once and return the outcome (start-up cleanup, Retry).
 *
 * Each apply reads the current setting through [source] (uninstalled apps and RouteVPN itself
 * left out) and hands it to [target], which rebuilds the saved config under `RouteTunnel`'s lock
 * and saves it through `TunnelManager`: a tunnel that is up reconnects once, one that is down is
 * only saved. Applies never overlap; an apply that has started is not cancelled. Every outcome
 * is emitted on [outcomes]; nothing here throws into the caller's scope.
 *
 * Logs fixed text, counts and exception class names only, never package names or configs.
 *
 * @param wait the debounce delay; replaceable in tests.
 */
class SplitTunnelApplier(
    private val scope: CoroutineScope,
    private val store: SplitTunnelSettingStore,
    private val source: SplitTunnelSource,
    private val target: SplitTunnelTarget,
    private val debounceMillis: Long = DEBOUNCE_MILLIS,
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) : SplitTunnelApplies {
    private val lock = Any()
    private val applyMutex = Mutex()

    /** Writes started by [change] that have not scheduled their apply (or failed) yet. */
    private val writes = LinkedHashSet<Job>()

    /** The newest failed write; cleared by a write that succeeds. */
    private var saveFailure: SplitTunnelApplyOutcome.SaveFailed? = null

    /** The scheduled apply while it waits for the delay; null once it started or was flushed. */
    private var waiting: Job? = null

    /** Applies counted (queued or running) and not finished. */
    private var running = 0

    /** The result of the newest counted apply, until it has finished. */
    private var latest: CompletableDeferred<SplitTunnelApplyOutcome>? = null

    private val _busy = MutableStateFlow(false)

    /** True while a change is being stored, waits for the delay or is being applied. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _outcomes = MutableSharedFlow<SplitTunnelApplyOutcome>(extraBufferCapacity = 16)

    /** One outcome per apply and failed write, as it finishes. No replay. */
    override val outcomes: SharedFlow<SplitTunnelApplyOutcome> = _outcomes.asSharedFlow()

    override fun change(transform: (SplitTunnelSetting) -> SplitTunnelSetting) {
        // Recorded in [writes] before it starts and removed only once it has scheduled its apply,
        // so [flush] always sees the change, either here or as [waiting].
        val write = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withContext(NonCancellable) { store.update(transform) }
                synchronized(lock) { saveFailure = null }
                schedule()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Could not save the split tunnelling setting", e)
                val failed = SplitTunnelApplyOutcome.SaveFailed(e)
                synchronized(lock) { saveFailure = failed }
                _outcomes.tryEmit(failed)
            }
        }
        synchronized(lock) {
            writes += write
            updateBusy()
        }
        write.invokeOnCompletion {
            synchronized(lock) {
                writes -= write
                updateBusy()
            }
        }
        write.start()
    }

    /** The setting changed: apply it [debounceMillis] after the last call. */
    fun schedule() {
        // Started only once it is recorded as [waiting], so it always finds itself there.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            wait(debounceMillis)
            val me = coroutineContext.job
            val result = synchronized(lock) {
                if (waiting !== me) return@launch // Flushed meanwhile: the flush runs it.
                waiting = null
                countLocked()
            }
            run(result)
        }
        synchronized(lock) {
            waiting?.cancel()
            waiting = job
            updateBusy()
        }
        job.start()
    }

    @OptIn(DelicateCoroutinesApi::class) // CoroutineStart.ATOMIC, see below.
    override fun flush(): Deferred<SplitTunnelApplyOutcome>? {
        val inFlight: List<Job>
        synchronized(lock) {
            inFlight = writes.toList()
            if (inFlight.isEmpty()) {
                // A waiting apply runs now; without one, the running apply's result (or null).
                val result = takeWaitingLocked() ?: return latest
                // ATOMIC: counted above, so it must run even if the scope is being cancelled.
                scope.launch(start = CoroutineStart.ATOMIC) { run(result) }
                return result
            }
        }
        // Writes still in flight: each schedules its apply when it is stored; run that one now.
        return scope.async(start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) {
                inFlight.joinAll()
                val result = synchronized(lock) { takeWaitingLocked() }
                when {
                    result != null -> run(result)
                    else -> synchronized(lock) { latest }?.await()
                        ?: synchronized(lock) { saveFailure }
                        ?: SplitTunnelApplyOutcome.Unchanged
                }
            }
        }
    }

    /** Applies the current setting now and returns the outcome (also emitted on [outcomes]). */
    override suspend fun applyNow(): SplitTunnelApplyOutcome = run(synchronized(lock) { countLocked() })

    /** Counts one apply as started and makes it [latest]. Call holding [lock]. */
    private fun countLocked(): CompletableDeferred<SplitTunnelApplyOutcome> {
        running++
        val result = CompletableDeferred<SplitTunnelApplyOutcome>()
        latest = result
        updateBusy()
        return result
    }

    /** Takes the waiting apply (its delay is cancelled) and counts it; null if none waits. */
    private fun takeWaitingLocked(): CompletableDeferred<SplitTunnelApplyOutcome>? {
        val job = waiting ?: return null
        waiting = null
        job.cancel()
        return countLocked()
    }

    /** Runs one counted apply to its end (not cancellable once started) and completes [result]. */
    private suspend fun run(result: CompletableDeferred<SplitTunnelApplyOutcome>): SplitTunnelApplyOutcome =
        withContext(NonCancellable) {
            try {
                applyMutex.withLock { applyOnce() }.also { result.complete(it) }
            } catch (e: Throwable) {
                result.completeExceptionally(e)
                throw e
            } finally {
                synchronized(lock) {
                    running--
                    if (latest === result) latest = null
                    updateBusy()
                }
            }
        }

    private suspend fun applyOnce(): SplitTunnelApplyOutcome {
        val outcome = try {
            val apps = source.tunnelApps()
            when (val update = target.apply(apps)) {
                TunnelAppsUpdate.RECONNECTED -> SplitTunnelApplyOutcome.Reconnected
                TunnelAppsUpdate.SAVED, TunnelAppsUpdate.NO_TUNNEL -> SplitTunnelApplyOutcome.Saved(update)
                TunnelAppsUpdate.UNCHANGED -> SplitTunnelApplyOutcome.Unchanged
            }.also { log("Split tunnelling applied: ${it.javaClass.simpleName}, ${apps.count} app(s)", null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("Could not apply split tunnelling", e)
            SplitTunnelApplyOutcome.Failed(e)
        }
        _outcomes.tryEmit(outcome)
        return outcome
    }

    private fun updateBusy() {
        _busy.value = writes.isNotEmpty() || waiting != null || running > 0
    }

    companion object {
        /** Changes apply this long after the last one (or at once when the screen stops). */
        const val DEBOUNCE_MILLIS = 1_500L
    }
}
