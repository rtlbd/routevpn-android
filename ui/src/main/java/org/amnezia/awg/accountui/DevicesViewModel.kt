/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.amnezia.awg.account.AccountContainer
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.vpn.ConnectErrorRouting

/** The devices of the account (Devices design): list from `/devices`, usage from `/subscription`, Remove. */
class DevicesViewModel(account: AccountContainer) : ViewModel() {
    sealed interface ListState {
        data object Loading : ListState
        data class Loaded(val devices: List<DeviceItem>) : ListState
        data class Failed(val result: ApiResult<*>) : ListState
    }

    data class UiState(
        val list: ListState = ListState.Loading,
        /** From `/subscription`; null until loaded or if it failed (the bar is then hidden). */
        val subscription: SubscriptionSummary? = null,
        /** Ids being removed right now. */
        val removing: Set<String> = emptySet(),
    )

    sealed interface Event {
        data class Removed(val name: String) : Event
        data class RemoveFailed(val result: ApiResult<*>) : Event

        /** The session ended on the server: open login, keep the VPN running. */
        data object SessionExpired : Event
    }

    private val repository = account.repository

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events: Flow<Event> = _events.receiveAsFlow()

    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            repository.restoreIfNeeded()
            load()
            repository.state.collect { if (it is SessionState.SignedOut) _events.send(Event.SessionExpired) }
        }
    }

    /** Loads (or reloads) the list and the plan's device limit together. */
    fun load(showProgress: Boolean = true) {
        if (loadJob?.isActive == true) return
        if (showProgress) _state.update { it.copy(list = ListState.Loading) }
        loadJob = viewModelScope.launch {
            val devices = async { repository.devices() }
            val subscription = async { repository.subscription() }
            val devicesResult = devices.await()
            val subscriptionResult = subscription.await()
            _state.update {
                it.copy(
                    list = if (devicesResult is ApiResult.Success) ListState.Loaded(DeviceItem.list(devicesResult.value))
                    else ListState.Failed(shown(devicesResult)),
                    subscription = (subscriptionResult as? ApiResult.Success)?.let { ok -> SubscriptionSummary.of(ok.value) },
                )
            }
        }
    }

    /** Removes another device of this account (frees a slot). This phone cannot be removed here. */
    fun remove(device: DeviceItem) {
        if (!device.removable || device.id in _state.value.removing) return
        _state.update { it.copy(removing = it.removing + device.id) }
        viewModelScope.launch {
            val result = repository.removeDevice(device.id)
            _state.update { it.copy(removing = it.removing - device.id) }
            if (result is ApiResult.Success) {
                _state.update { current ->
                    val list = current.list
                    current.copy(
                        list = if (list is ListState.Loaded) ListState.Loaded(list.devices.filterNot { it.id == device.id }) else list,
                        subscription = current.subscription?.let { sub ->
                            sub.copy(usage = sub.usage.copy(used = (sub.usage.used - 1).coerceAtLeast(0)))
                        },
                    )
                }
                _events.send(Event.Removed(device.name))
                load(showProgress = false)
            } else {
                _events.send(Event.RemoveFailed(shown(result)))
            }
        }
    }

    /** Never "session ended" while the user is still signed in (the token refresh failed for now). */
    private fun shown(result: ApiResult<*>): ApiResult<*> =
        ConnectErrorRouting.shown(result, signedOut = repository.state.value is SessionState.SignedOut)

    companion object {
        fun factory(account: AccountContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { DevicesViewModel(account) }
        }
    }
}
