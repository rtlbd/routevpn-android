/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.pages

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.amnezia.awg.account.AccountContainer
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.appinfo.AppInfo

/** State of [PageActivity]: the stored copy at once, then a newer one if there is any; and which questions are open. */
class PageViewModel(
    private val page: AppPage,
    private val repository: PageRepository,
    appInfo: Flow<AppInfo>,
    private val saved: SavedStateHandle,
) : ViewModel() {
    /** [failure] is the last failed load, null while one runs. */
    data class State(val content: PageContent?, val failure: ApiResult<*>?, val open: Set<Int>, val supportUrl: String?)

    private val failure = MutableStateFlow<ApiResult<*>?>(null)
    private var loading: Job? = null

    /** Null until the stored copy has been read, so that the spinner does not flash before it. */
    val state: StateFlow<State?> = combine(
        repository.page(page),
        failure,
        saved.getStateFlow(OPEN, intArrayOf(0)),
        appInfo.catch { emit(AppInfo.EMPTY) },
    ) { content, failure, open, info -> State(content, failure, open.toSet(), info.supportUrl) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), null)

    init {
        load()
    }

    fun load() {
        if (loading?.isActive == true) return
        failure.value = null
        loading = viewModelScope.launch { failure.value = repository.refresh(page) }
    }

    fun toggle(question: Int) {
        val open = saved.get<IntArray>(OPEN)?.toSet().orEmpty()
        saved[OPEN] = (if (question in open) open - question else open + question).toIntArray()
    }

    companion object {
        private const val OPEN = "open_questions"
        private const val STOP_TIMEOUT_MILLIS = 5_000L

        fun factory(page: AppPage, account: AccountContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { PageViewModel(page, account.pages, account.appInfoRepository.appInfo, createSavedStateHandle()) }
        }
    }
}
