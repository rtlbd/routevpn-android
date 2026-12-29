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
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.amnezia.awg.account.AccountContainer
import org.amnezia.awg.account.StoredPlan
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.appinfo.AppInfo
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.util.applicationScope
import org.amnezia.awg.vpn.ConnectErrorRouting

/**
 * State of the menu (AccountActivity): who is signed in, the subscription, the server's links,
 * and log out / delete account. The plan stored at the last load is shown at once (also offline)
 * and replaced by the Core's answer; a failed refresh keeps it instead of showing an error. The
 * profile (name, e-mail) is stored with the session and refreshed quietly in the background.
 * Sign-out and deletion run on the application scope so the cleanup finishes even if the screen
 * goes away; the screen only waits for them to navigate.
 */
class AccountViewModel(private val account: AccountContainer) : ViewModel() {
    sealed interface SubscriptionState {
        data object Loading : SubscriptionState
        data class Loaded(val summary: SubscriptionSummary) : SubscriptionState
        data class Failed(val result: ApiResult<*>) : SubscriptionState
    }

    enum class Busy { NONE, SIGNING_OUT, DELETING }

    data class UiState(
        val header: AccountHeader? = null,
        val kind: AccountKind? = null,
        val subscription: SubscriptionState = SubscriptionState.Loading,
        val busy: Busy = Busy.NONE,
        /** Links from `GET /app/config` (Renew, FAQ, Support, Privacy Policy, Terms of Service); a null link hides its entry. */
        val appInfo: AppInfo = AppInfo.EMPTY,
    )

    sealed interface Event {
        /** Open the login screen as a new task; [reason] is one of the `Navigation.REASON_*` values. */
        data class OpenAuth(val reason: String) : Event

        /** The server refused or could not be reached; show it in the delete dialog. */
        data class DeleteFailed(val result: ApiResult<*>) : Event
    }

    private val repository = account.repository
    private val signOutUseCase = RouteSignOutSteps.useCase(account)
    private val deleteUseCase = DeleteAccountUseCase(repository::deleteAccount, signOutUseCase)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events: Flow<Event> = _events.receiveAsFlow()

    /** True while this screen itself ends the session, so SignedOut is not a "session expired". */
    @Volatile
    private var endingSession = false
    private var subscriptionJob: Job? = null

    init {
        viewModelScope.launch {
            account.appInfoRepository.appInfo.catch { }.collect { info -> _state.update { it.copy(appInfo = info) } }
        }
        // Usually answered from the VPN screen's recent call (TTL); failures keep the stored links.
        viewModelScope.launch { account.appInfoRepository.refresh() }
        viewModelScope.launch {
            repository.restoreIfNeeded()
            loadSubscription()
            // Name or e-mail changed elsewhere (web dashboard): the stored copy follows. Failures
            // keep it; the header updates through the session state.
            launch { repository.refreshProfile() }
            repository.state.collect { session -> onSession(session) }
        }
    }

    private suspend fun onSession(session: SessionState) {
        when (session) {
            is SessionState.SignedIn -> _state.update {
                it.copy(header = AccountHeader.of(session.user), kind = session.user.kind)
            }
            SessionState.SignedOut -> {
                // Refresh token rejected: back to login, the VPN keeps running (product rule).
                if (!endingSession) _events.send(Event.OpenAuth(Navigation.REASON_SESSION_EXPIRED))
            }
            SessionState.Unknown -> Unit
        }
    }

    /**
     * Shows the stored plan (or a progress bar when there is none), then the Core's answer. When
     * the Core cannot be reached and a plan is shown, it stays; the error shows only with nothing
     * else to show.
     */
    fun loadSubscription() {
        if (subscriptionJob?.isActive == true) return
        subscriptionJob = viewModelScope.launch {
            if (_state.value.subscription !is SubscriptionState.Loaded) {
                val stored = storedSummary()
                _state.update {
                    it.copy(subscription = stored?.let(SubscriptionState::Loaded) ?: SubscriptionState.Loading)
                }
            }
            val result = repository.subscription()
            _state.update {
                when {
                    result is ApiResult.Success -> it.copy(subscription = SubscriptionState.Loaded(SubscriptionSummary.of(result.value)))
                    it.subscription is SubscriptionState.Loaded -> it
                    else -> it.copy(subscription = SubscriptionState.Failed(shown(result)))
                }
            }
        }
    }

    /** Never "session ended" while the user is still signed in (the token refresh failed for now). */
    private fun shown(result: ApiResult<*>): ApiResult<*> =
        ConnectErrorRouting.shown(result, signedOut = repository.state.value is SessionState.SignedOut)

    /** The plan stored at the last load, as it reads now; null if none or unreadable. */
    private suspend fun storedSummary(): SubscriptionSummary? {
        val stored = repository.cachedSubscription() ?: return null
        return SubscriptionSummary.of(StoredPlan.asOf(stored, System.currentTimeMillis()))
    }

    /** Tunnel down, server logout, local cleanup, then the login screen. */
    fun signOut() {
        if (_state.value.busy != Busy.NONE) return
        endingSession = true
        _state.update { it.copy(busy = Busy.SIGNING_OUT) }
        val work = applicationScope.async { signOutUseCase.signOut() }
        viewModelScope.launch {
            work.await()
            _events.send(Event.OpenAuth(Navigation.REASON_SIGNED_OUT))
        }
    }

    /** [confirmation] is the password (email account) or the card number (card account). */
    fun deleteAccount(confirmation: String) {
        if (_state.value.busy != Busy.NONE) return
        endingSession = true
        _state.update { it.copy(busy = Busy.DELETING) }
        val work = applicationScope.async { deleteUseCase(confirmation) }
        viewModelScope.launch {
            val result = work.await()
            if (result is ApiResult.Success) {
                _events.send(Event.OpenAuth(Navigation.REASON_ACCOUNT_DELETED))
                return@launch
            }
            endingSession = false
            _state.update { it.copy(busy = Busy.NONE) }
            // The session may have ended while the request ran (refresh token rejected).
            if (repository.state.value is SessionState.SignedOut) {
                _events.send(Event.OpenAuth(Navigation.REASON_SESSION_EXPIRED))
            } else {
                _events.send(Event.DeleteFailed(shown(result)))
            }
        }
    }

    companion object {
        fun factory(account: AccountContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { AccountViewModel(account) }
        }
    }
}
