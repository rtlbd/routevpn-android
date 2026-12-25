/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.pages

import android.os.Bundle
import androidx.activity.viewModels
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.databinding.ActivityPageBinding
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.ui.ApiErrorMessages
import org.amnezia.awg.ui.ContentColumn
import org.amnezia.awg.ui.RouteVpnActivity
import org.amnezia.awg.vpn.VpnTexts

/**
 * The FAQ (questions that open and close), the privacy policy or the terms, as an admin wrote them
 * in the Core. Works signed out (from the registration form) and offline once a page was read.
 */
class PageActivity : RouteVpnActivity() {
    private lateinit var binding: ActivityPageBinding
    private lateinit var page: AppPage

    private val viewModel: PageViewModel by viewModels { PageViewModel.factory(page, Application.getAccount()) }

    private val adapter by lazy {
        PageAdapter(VpnTexts.locale(this), onQuestion = viewModel::toggle, onSupport = ::openSupport)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page = AppPage.of(intent.getStringExtra(Navigation.EXTRA_PAGE)) ?: run {
            finish()
            return
        }
        binding = ActivityPageBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(binding.pageRoot)
        val title = when (page) {
            AppPage.FAQ -> R.string.account_faq
            AppPage.PRIVACY -> R.string.account_privacy
            AppPage.TERMS -> R.string.account_terms
        }
        setTitle(title)
        binding.pageToolbar.setTitle(title)
        // Centred, the title has only the width that two buttons leave: too little for large text.
        binding.pageToolbar.isTitleCentered = resources.configuration.fontScale < LARGE_FONT_SCALE
        binding.pageToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        val side = ContentColumn.sidePadding(this)
        binding.pageList.updatePadding(left = side, right = side)
        binding.pageList.layoutManager = LinearLayoutManager(this)
        binding.pageList.adapter = adapter
        // A question opens in place; the default cross-fade would flash its whole row.
        (binding.pageList.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.pageErrorContent.updatePadding(left = side, right = side)
        binding.pageErrorRetry.setOnClickListener { viewModel.load() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { if (it != null) render(it) }
            }
        }
    }

    private fun render(state: PageViewModel.State) {
        val screen = PageScreen.of(page, state.content, state.failure, state.open, state.supportUrl != null, VpnTexts.locale(this))
        binding.pageProgress.isVisible = screen is PageScreen.Loading
        binding.pageList.isVisible = screen is PageScreen.Rows
        binding.pageError.isVisible = screen is PageScreen.Failed
        when (screen) {
            PageScreen.Loading -> Unit
            is PageScreen.Rows -> adapter.submitList(screen.rows)
            is PageScreen.Failed -> binding.pageErrorText.text =
                if (screen.result is ApiResult.NetworkError) getString(R.string.page_error_offline) else ApiErrorMessages.message(this, screen.result)
        }
    }

    private fun openSupport() {
        if (!Navigation.openSupport(this, viewModel.state.value?.supportUrl)) {
            Snackbar.make(binding.root, R.string.routevpn_open_link_failed, Snackbar.LENGTH_LONG).show()
        }
    }

    private companion object {
        const val LARGE_FONT_SCALE = 1.5f
    }
}
