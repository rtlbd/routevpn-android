/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the process's one [VpnController] while a VPN screen uses it or a connect runs in it.
 *
 * Someone who taps Connect and leaves the screen expects the VPN to connect, so the attempt goes on
 * to its normal end without a screen (next server, the Core, the old config back). A screen opened
 * meanwhile gets the same controller: it shows the attempt, can cancel it and cannot start a second
 * one. What the attempt had to say (a notice) is shown by that screen, or lost if there is none.
 * There is no foreground service: an attempt takes seconds, and Android lets an app that has just
 * left the screen start its VPN service. If the process is killed, the attempt is gone; if it was
 * frozen and runs again much later, the attempt stops ([VpnController.UNATTENDED_MILLIS]).
 *
 * A controller whose session has ended is never handed out again: the next screen gets a new one.
 * Main thread only. Plain Kotlin, JVM-tested.
 *
 * @param parent the application's scope; each controller runs in a child of it.
 */
class VpnControllerHost<T : Any>(
    private val parent: CoroutineScope,
    private val controllerOf: (T) -> VpnController,
    private val close: (T) -> Unit,
    private val create: (CoroutineScope) -> T,
) {
    private inner class Held(val item: T, val scope: CoroutineScope) {
        var users = 0
        var closed = false
    }

    private val all = mutableListOf<Held>()

    /** The controller (with what belongs to it) for a new screen, which must [release] it. */
    fun acquire(): T {
        val held = all.firstOrNull { !controllerOf(it.item).ended } ?: run {
            val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
            Held(create(scope), scope).also { all += it }
        }
        held.users++
        controllerOf(held.item).onScreenOpened()
        return held.item
    }

    /** The screen is gone. The controller goes too once no connect or disconnect runs in it. */
    fun release(item: T) {
        val held = all.first { it.item === item }
        held.users--
        if (held.users > 0) return
        parent.launch {
            controllerOf(item).awaitIdle()
            if (held.users > 0 || held.closed) return@launch
            held.closed = true
            all -= held
            held.scope.cancel()
            close(item)
        }
    }
}
