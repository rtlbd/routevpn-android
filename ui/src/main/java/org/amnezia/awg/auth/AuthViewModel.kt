/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.BuildConfig
import org.amnezia.awg.appinfo.LoginInfo
import org.amnezia.awg.pages.AppPage
import org.amnezia.awg.pages.PageTarget
import org.amnezia.awg.ui.AppUpdateCheck
import org.amnezia.awg.ui.UpdateRequired

/**
 * Holds the login [AuthFlow] across rotation. Thin: every rule lives in [AuthFlow]; this only
 * launches its calls in [viewModelScope] (OkHttp does the network IO off the main thread).
 * Passwords and codes are passed through, never stored.
 */
class AuthViewModel : ViewModel() {
    private val account = Application.getAccount()
    private val repository = account.repository
    private val flow = AuthFlow(RepositoryAuthBackend(repository), SystemClock::elapsedRealtime)

    val state: StateFlow<AuthState> = flow.state

    private val _updateRequired = MutableStateFlow<UpdateRequired?>(null)

    /** Non-null when `/app/config` says this build is too old (checked once per screen). */
    val updateRequired: StateFlow<UpdateRequired?> = _updateRequired.asStateFlow()

    /** The notice and the banner to show now: the stored copy, then what [updateRequired]'s call brings. */
    val loginInfo: Flow<LoginInfo> = account.appInfoRepository.appInfo
        .map { it.login.at(System.currentTimeMillis()) }
        .distinctUntilChanged()

    /** The terms and the privacy policy to name below "Create account"; null for one that opens nowhere. */
    val legal: Flow<Pair<PageTarget?, PageTarget?>> = account.appInfoRepository.appInfo
        .map { PageTarget.of(it, AppPage.TERMS) to PageTarget.of(it, AppPage.PRIVACY) }
        .distinctUntilChanged()

    init {
        viewModelScope.launch {
            _updateRequired.value = AppUpdateCheck.check(account.appInfoRepository::appConfig, BuildConfig.VERSION_CODE)
        }
    }

    fun start(email: String?, reason: String?) = flow.start(email, reason)

    fun submitIdentifier(input: String) = perform { flow.submitIdentifier(input) }

    fun submitPassword(password: String) = perform { flow.submitPassword(password) }

    fun submitRegistration(name: String, email: String, password: String, confirmation: String) =
        perform { flow.submitRegistration(name, email, password, confirmation) }

    fun submitCode(code: String) = perform { flow.submitCode(code) }

    fun resendCode() = perform { flow.resendCode() }

    fun submitForgot(email: String) = perform { flow.submitForgot(email) }

    fun submitReset(code: String, password: String, confirmation: String) =
        perform { flow.submitReset(code, password, confirmation) }

    fun resendSecondsLeft(): Int = flow.resendSecondsLeft()

    fun openRegister() = flow.openRegister()

    fun openForgot() = flow.openForgot()

    fun changeEmail() = flow.changeEmail()

    fun back(): Boolean = flow.back()

    fun clearError(field: AuthField) = flow.clearError(field)

    private fun perform(block: suspend () -> Unit) {
        viewModelScope.launch { block() }
    }
}
