/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Locale

/** What the split-tunnelling screen tells the user after a change (snackbar). */
sealed interface SplitTunnelNotice {
    /** The VPN was on and reconnected with the new app list. */
    data object Reconnected : SplitTunnelNotice

    /** Saved; the VPN is off (or has never connected), so it applies at the next connect. */
    data object Saved : SplitTunnelNotice

    /** Saved, but applying it to the tunnel failed: show `ErrorMessages[error]` and offer Retry. */
    data class ApplyFailed(val error: Throwable) : SplitTunnelNotice

    /** The change could not be stored at all. */
    data object SaveFailed : SplitTunnelNotice

    companion object {
        /** The notice for an apply [outcome]; null for [SplitTunnelApplyOutcome.Unchanged] (say nothing). */
        fun of(outcome: SplitTunnelApplyOutcome): SplitTunnelNotice? = when (outcome) {
            SplitTunnelApplyOutcome.Reconnected -> Reconnected
            is SplitTunnelApplyOutcome.Saved -> Saved
            is SplitTunnelApplyOutcome.Failed -> ApplyFailed(outcome.error)
            is SplitTunnelApplyOutcome.SaveFailed -> SaveFailed
            SplitTunnelApplyOutcome.Unchanged -> null
        }
    }
}

/**
 * The split-tunnelling screen's logic, plain Kotlin behind small ports (JVM-tested with fakes);
 * `SplitTunnelViewModel` runs it in its scope.
 *
 * - [state] combines the stored setting, the app list, the search and "Show system apps" through
 *   [SplitTunnelScreen.state].
 * - Every change goes to [applies], which writes it to the store at once (the screen then follows
 *   [store]) and applies it to the tunnel after its debounce delay, so several taps reconnect
 *   once. Both happen in the application scope: leaving the screen right after a tap cannot cut a
 *   change off between the write and the apply. [leave] runs a waiting apply now. Switches toggle
 *   what is stored, so two quick taps on the same switch always end where they started.
 * - [notices] reports the result of each apply and failed writes. They are kept while the screen
 *   is being re-created (rotation) and dropped while it is away ([leave] to [back]): the screen
 *   then shows the result of [leave] as a toast instead.
 *
 * The app list is read once (launcher apps, plus the stored choices of both modes so a chosen app
 * without a launcher icon still shows); the apps without a launcher icon are read the first time
 * "Show system apps" is turned on. Package names are never logged.
 */
class SplitTunnelScreenController(
    private val scope: CoroutineScope,
    private val store: SplitTunnelSettingStore,
    private val applies: SplitTunnelApplies,
    private val catalog: AppCatalog,
    private val locale: () -> Locale = Locale::getDefault,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val setting = MutableStateFlow<SplitTunnelSetting?>(null)
    private val apps = MutableStateFlow<LoadedApps?>(null)
    private val query = MutableStateFlow("")
    private val showSystem = MutableStateFlow(false)
    private val pendingNotices = Channel<SplitTunnelNotice>(Channel.BUFFERED)
    private var loadJob: Job? = null

    /** Between [leave] and [back]: the screen reports results as toasts, so notices are dropped. */
    @Volatile
    private var away = false

    val state: StateFlow<SplitTunnelScreenState> =
        combine(setting, apps, query, showSystem) { setting, apps, query, showSystem ->
            SplitTunnelScreen.state(setting, apps, query, showSystem, locale())
        }.stateIn(scope, SharingStarted.Eagerly, SplitTunnelScreenState())

    /**
     * One notice per finished apply (none for "unchanged") and per failed write, each delivered
     * once. Buffered while nobody collects (the screen is being re-created), except while away.
     */
    val notices: Flow<SplitTunnelNotice> = pendingNotices.receiveAsFlow()

    init {
        scope.launch {
            applies.outcomes.collect { outcome ->
                val notice = SplitTunnelNotice.of(outcome) ?: return@collect
                if (!away) pendingNotices.trySend(notice)
            }
        }
        scope.launch {
            store.setting
                .catch { e ->
                    log("Could not read the split tunnelling setting", e)
                    emit(SplitTunnelSetting.DEFAULT)
                }
                .collect { setting.value = it }
        }
        reloadApps()
    }

    /** Reads the app list again (the screen came back: apps may have been installed or removed). */
    fun reloadApps() {
        load(includeSystem = apps.value?.withSystem == true || showSystem.value)
    }

    fun toggleEnabled() = change { it.copy(enabled = !it.enabled) }

    /**
     * Not checked against [setting]: that follows the store, which lags the radio on screen until
     * a write is stored. Writes run in tap order and storing the mode that is already on changes
     * nothing, so a quick tap back to the old mode is never lost.
     */
    fun setMode(mode: SplitTunnelMode) {
        change { if (it.mode == mode) it else it.copy(mode = mode) }
    }

    /**
     * Adds the app to, or removes it from, the list of the mode on screen: the stored mode when
     * the write runs, after any mode tap before it (writes run in tap order), not the mode
     * [setting] showed at the tap, which may not have caught up with that mode tap yet.
     */
    fun toggleApp(packageName: String) {
        if (setting.value == null) return
        change { current ->
            val list = current.packagesFor(current.mode)
            current.withPackages(current.mode, if (packageName in list) list - packageName else list + packageName)
        }
    }

    fun setQuery(text: String) {
        query.value = text
    }

    fun toggleShowSystem() {
        val show = !showSystem.value
        showSystem.value = show
        if (show && apps.value?.withSystem != true) load(includeSystem = true)
    }

    /**
     * The screen stops (not for a rotation): pending changes are applied now. Returns the result
     * of the apply that carries them (or of the one already running) for a screen that is going
     * away and can no longer show [notices]; null if nothing is pending. Until [back], notices are
     * dropped, so the result is not shown twice.
     */
    fun leave(): Deferred<SplitTunnelApplyOutcome>? {
        away = true
        while (pendingNotices.tryReceive().isSuccess) Unit
        return applies.flush()
    }

    /** The screen is visible again: notices are shown again. */
    fun back() {
        away = false
    }

    /** Retry after [SplitTunnelNotice.ApplyFailed]; the result arrives on [notices]. */
    fun retry() {
        scope.launch {
            try {
                applies.applyNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Could not apply split tunnelling", e)
            }
        }
    }

    /** The screen follows the store's flow; the applier writes and later reads the stored setting. */
    private fun change(transform: (SplitTunnelSetting) -> SplitTunnelSetting) = applies.change(transform)

    private fun load(includeSystem: Boolean) {
        val previous = loadJob
        loadJob = scope.launch {
            previous?.join()
            try {
                // The stored choices of both modes, so a chosen app without a launcher icon is listed.
                val stored = setting.filterNotNull().first()
                val list = catalog.load(includeSystem, stored.excluded + stored.included)
                apps.value = LoadedApps(list, withSystem = includeSystem)
                log("Split tunnelling app list read: ${list.size} app(s)", null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Could not read the app list", e)
                if (apps.value == null) apps.value = LoadedApps(emptyList(), withSystem = includeSystem)
            }
        }
    }
}
