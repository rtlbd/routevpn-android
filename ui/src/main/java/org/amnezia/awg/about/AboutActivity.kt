/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.about

import android.os.Bundle
import androidx.activity.viewModels
import androidx.core.os.ConfigurationCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.appinfo.AppInfo
import org.amnezia.awg.databinding.ActivityAboutBinding
import org.amnezia.awg.navigation.Navigation
import org.amnezia.awg.ui.MenuRowEnd
import org.amnezia.awg.ui.MenuRows
import org.amnezia.awg.ui.RouteVpnActivity
import org.amnezia.awg.ui.setUp
import java.util.Calendar
import java.util.Locale

/**
 * About RouteVPN, opened from the menu: logo and wordmark, the tagline from the server, Website
 * (only with a link) and Open-source licences, and "© <year> <company>". No version here (the
 * menu shows it).
 */
class AboutActivity : RouteVpnActivity() {
    private lateinit var binding: ActivityAboutBinding

    private val viewModel: AboutViewModel by viewModels { AboutViewModel.factory(Application.getAccount()) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(binding.aboutRoot)

        binding.aboutToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.aboutWebsiteRow.setUp(R.drawable.about_ic_website, R.string.about_website, MenuRowEnd.BROWSER) {
            if (!Navigation.openUrl(this, viewModel.appInfo.value.websiteUrl)) {
                Snackbar.make(binding.root, R.string.routevpn_open_link_failed, Snackbar.LENGTH_LONG).show()
            }
        }
        binding.aboutLicencesRow.setUp(
            R.drawable.about_ic_licences,
            R.string.about_licences,
            MenuRowEnd.CHEVRON,
            subtitle = R.string.about_licences_summary,
        ) { startActivity(Navigation.licences(this)) }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.appInfo.collect { render(it) }
            }
        }
    }

    private fun render(info: AppInfo) {
        val content = AboutContent.of(info, appLocale(), getString(R.string.about_company_default))
        binding.aboutTagline.text = content.tagline
        binding.aboutTagline.isVisible = content.tagline != null
        val website = content.websiteUrl != null
        binding.aboutWebsiteRow.root.isVisible = website
        binding.aboutLicencesDivider.isVisible = MenuRows.dividersAbove(listOf(website, true))[1]
        binding.aboutCopyright.text = getString(R.string.about_copyright, Calendar.getInstance().get(Calendar.YEAR), content.company)
    }

    /** The language the app's texts are shown in (English or Bengali resources). */
    private fun appLocale(): Locale = ConfigurationCompat.getLocales(resources.configuration)[0] ?: Locale.getDefault()
}
