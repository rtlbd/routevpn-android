/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.about

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.amnezia.awg.R
import org.amnezia.awg.databinding.ActivityLicencesBinding
import org.amnezia.awg.ui.RouteVpnActivity

/**
 * The open-source licences of the components the app ships (`res/raw/third_party_licences.txt`),
 * opened from About. The file is read off the main thread and shown paragraph by paragraph, so a
 * long text scrolls smoothly on old phones.
 */
class LicencesActivity : RouteVpnActivity() {
    private lateinit var binding: ActivityLicencesBinding
    private val adapter = ParagraphAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLicencesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(binding.licencesRoot)

        binding.licencesToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.licencesList.layoutManager = LinearLayoutManager(this)
        binding.licencesList.adapter = adapter

        lifecycleScope.launch {
            val paragraphs = try {
                withContext(Dispatchers.IO) {
                    val text = resources.openRawResource(R.raw.third_party_licences).bufferedReader(Charsets.UTF_8).use { it.readText() }
                    LicenceText.paragraphs(text)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not read the licences: ${e.javaClass.simpleName}")
                emptyList()
            }
            binding.licencesProgress.isVisible = false
            adapter.submit(paragraphs)
        }
    }

    private class ParagraphAdapter : RecyclerView.Adapter<ParagraphAdapter.Holder>() {
        private var paragraphs: List<String> = emptyList()

        class Holder(val text: TextView) : RecyclerView.ViewHolder(text)

        @android.annotation.SuppressLint("NotifyDataSetChanged") // Set once, when the file is read.
        fun submit(items: List<String>) {
            paragraphs = items
            notifyDataSetChanged()
        }

        override fun getItemCount() = paragraphs.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.licences_item, parent, false) as TextView)

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.text.text = paragraphs[position]
        }
    }

    private companion object {
        const val TAG = "AmneziaWG/Licences"
    }
}
