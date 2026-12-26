/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex

/**
 * "Prepare at sign-in": right after a sign-in with an active plan the Core sets this phone up on
 * its servers ([AccountRepository.prepare]), so that the first Connect finds everything ready. It
 * never starts the tunnel, stores no config and shows nothing; a failure only means that the
 * connect does the work itself, as before.
 *
 * The VPN screen calls [run] after every live answer with an active plan. One run at a time, only
 * while the sign-in still has to be prepared and [enabled] (`features.prepare_connect`), and not
 * for [pauseMillis] after a failure of the same sign-in. One instance per process
 * (`AccountContainer`), so the pause outlives the screen. Plain Kotlin, JVM-tested.
 *
 * @param onPrepared starts the refresh of the network profile
 *   (`NetworkProfileRefresher.onPrepared`); must not block.
 * @param elapsedClock monotonic milliseconds (`SystemClock.elapsedRealtime`).
 */
class ConnectPreparer(
    private val repository: AccountRepository,
    private val enabled: suspend () -> Boolean,
    private val onPrepared: () -> Unit,
    private val elapsedClock: () -> Long,
    private val pauseMillis: Long = PAUSE_MILLIS,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val running = Mutex()

    private class Failure(val signIn: Any, val at: Long)

    /** Read and written while holding [running]. */
    private var failure: Failure? = null

    /** Never throws, except for cancellation (which is not a failure: the next call tries again). */
    suspend fun run() {
        if (!running.tryLock()) return
        val signIn = repository.signIn
        try {
            failure?.let { if (it.signIn === signIn && elapsedClock() - it.at < pauseMillis) return }
            if (!repository.prepareWanted() || !enabled()) return
            when (repository.prepare()) {
                PrepareOutcome.DONE -> onPrepared()
                PrepareOutcome.FAILED -> failure = Failure(signIn, elapsedClock())
                PrepareOutcome.DROPPED -> Unit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = Failure(signIn, elapsedClock())
            log("Prepare: failed", e)
        } finally {
            running.unlock()
        }
    }

    companion object {
        const val PAUSE_MILLIS = 15 * 60_000L
    }
}
