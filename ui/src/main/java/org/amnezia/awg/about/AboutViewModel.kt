/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.about

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.amnezia.awg.account.AccountContainer
import org.amnezia.awg.appinfo.AppInfo
import org.amnezia.awg.appinfo.AppInfoRepository

/**
 * State of the About screen: the stored links and texts from `GET /app/config` (works offline and
 * in builds without an API, then [AppInfo.EMPTY]). Asks for a fresh copy once; that is usually
 * answered from the menu's recent call.
 */
class AboutViewModel(private val repository: AppInfoRepository) : ViewModel() {
    val appInfo: StateFlow<AppInfo> = repository.appInfo
        .catch { }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), AppInfo.EMPTY)

    init {
        viewModelScope.launch { repository.refresh() }
    }

    companion object {
        private const val STOP_TIMEOUT_MILLIS = 5_000L

        fun factory(account: AccountContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { AboutViewModel(account.appInfoRepository) }
        }
    }
}
