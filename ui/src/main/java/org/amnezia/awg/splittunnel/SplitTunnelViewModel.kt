/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The split-tunnelling screen: a thin wrapper that runs [SplitTunnelScreenController] (the logic)
 * in the ViewModel's scope with the app's parts from [SplitTunnelContainer]. Holds no Context.
 * Writes and applies run in the application scope ([SplitTunnelApplier]), so they finish after
 * the screen is gone. Also keeps the app icons ([icons], [iconSizePx] px) across rotations.
 */
class SplitTunnelViewModel(container: SplitTunnelContainer, iconSizePx: Int) : ViewModel() {
    private val controller = SplitTunnelScreenController(
        scope = viewModelScope,
        store = container.store,
        applies = container.applier,
        catalog = container.catalog,
        log = { message, error -> SplitTunnelContainer.log(message, error) },
    )

    /** The list's icon cache: lives as long as the screen, not as one Activity instance. */
    val icons: AppIconLoader = container.iconLoader(iconSizePx)

    val state: StateFlow<SplitTunnelScreenState> = controller.state
    val notices: Flow<SplitTunnelNotice> = controller.notices

    fun toggleEnabled() = controller.toggleEnabled()
    fun setMode(mode: SplitTunnelMode) = controller.setMode(mode)
    fun toggleApp(packageName: String) = controller.toggleApp(packageName)
    fun setQuery(text: String) = controller.setQuery(text)
    fun toggleShowSystem() = controller.toggleShowSystem()
    fun reloadApps() = controller.reloadApps()
    fun retry() = controller.retry()

    /** From `onStop`: pending changes are applied now; the result for a screen that is going away. */
    fun leave(): Deferred<SplitTunnelApplyOutcome>? = controller.leave()

    /** From `onStart`: notices are shown on the screen again. */
    fun back() = controller.back()

    companion object {
        fun factory(container: SplitTunnelContainer, iconSizePx: Int): ViewModelProvider.Factory = viewModelFactory {
            initializer { SplitTunnelViewModel(container, iconSizePx) }
        }
    }
}
