/*
 * Copyright 2023 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.celzero.bravedns.ui.fragment

import android.content.res.Resources
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.paging.LoadState
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.celzero.bravedns.R
import com.celzero.bravedns.adapter.ODoHEndpointAdapter
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.ODoHEndpoint
import com.celzero.bravedns.databinding.DialogSetCustomOdohBinding
import com.celzero.bravedns.databinding.FragmentOdohListBinding
import com.celzero.bravedns.util.RecyclerViewSpacingDecoration
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.viewmodel.ODoHEndpointViewModel
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.androidbroadcast.vbpd.viewBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import java.net.MalformedURLException
import java.net.URL

class ODoHListFragment : Fragment(R.layout.fragment_odoh_list) {
    private val b by viewBinding(FragmentOdohListBinding::bind)

    private val appConfig by inject<AppConfig>()

    private var layoutManager: RecyclerView.LayoutManager? = null
    private var adapter: ODoHEndpointAdapter? = null
    private val viewModel: ODoHEndpointViewModel by viewModel()

    companion object {
        fun newInstance() = ODoHListFragment()

        private val dpToPx: Float by lazy {
            Resources.getSystem().displayMetrics.density
        }

        private val spacing4dp: Int by lazy { (4 * dpToPx).toInt() }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        initView()
        initClickListeners()
        applyEdgeToEdge()
    }

    private fun initView() {
        layoutManager = LinearLayoutManager(requireContext())
        b.recyclerOdoh.layoutManager = layoutManager
        b.recyclerOdoh.addItemDecoration(
            RecyclerViewSpacingDecoration(spacing4dp, spacing4dp)
        )

        adapter = ODoHEndpointAdapter(requireContext(), get())
        viewModel.dohEndpointList.observe(viewLifecycleOwner) {
            adapter!!.submitData(viewLifecycleOwner.lifecycle, it)
        }
        b.recyclerOdoh.adapter = adapter

        adapter!!.addLoadStateListener { loadStates ->
            val isEmpty = loadStates.source.refresh is LoadState.NotLoading &&
                    adapter!!.itemCount == 0
            val isLoading = loadStates.source.refresh is LoadState.Loading

            b.odohEmptyState.visibility = if (isEmpty) View.VISIBLE else View.GONE
            b.odohLoadingIndicator.visibility = if (isLoading && adapter!!.itemCount == 0) {
                View.VISIBLE
            } else {
                View.GONE
            }
            b.recyclerOdoh.visibility = if (isLoading && adapter!!.itemCount == 0) {
                View.GONE
            } else {
                View.VISIBLE
            }
        }
    }

    private fun initClickListeners() {
        // see CustomIpFragment#setupClickListeners#bringToFront()
        b.odohFabAdd.bringToFront()
        b.odohFabAdd.setOnClickListener { showAddDialog() }
    }

    private fun applyEdgeToEdge() {
        // absolute padding from a captured base so repeated inset dispatches stay idempotent
        val basePaddingBottom = b.recyclerOdoh.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(b.recyclerOdoh) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                v.paddingLeft,
                v.paddingTop,
                v.paddingRight,
                basePaddingBottom + systemBars.bottom
            )
            insets
        }
        // some OEMs skip the initial inset dispatch on attach
        ViewCompat.requestApplyInsets(b.recyclerOdoh)
    }

    private fun showAddDialog() {
        val dialogBinding = DialogSetCustomOdohBinding.inflate(layoutInflater)
        val builder = MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim).setView(dialogBinding.root)
        val lp = WindowManager.LayoutParams()
        val dialog = builder.create()
        dialog.show()
        lp.copyFrom(dialog.window?.attributes)
        lp.width = WindowManager.LayoutParams.MATCH_PARENT
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT

        dialog.setCancelable(true)
        // resize the dialog when the keyboard opens, so that the buttons
        // remain visible on smaller screens (instead of panning the window)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.window?.attributes = lp
        // keep the dialog within the app's max width on expanded windows (foldables/tablets)
        UIUtils.capDialogWidth(dialog)

        val heading = dialogBinding.dialogCustomUrlTop
        val applyURLBtn = dialogBinding.dialogCustomUrlOkBtn
        val cancelURLBtn = dialogBinding.dialogCustomUrlCancelBtn
        val customName = dialogBinding.dialogCustomNameEditText
        val customProxy = dialogBinding.dialogCustomProxyEditText
        val customResolver = dialogBinding.dialogCustomResolverEditText
        val progressBar = dialogBinding.dialogCustomUrlLoading
        val errorTxt = dialogBinding.dialogCustomUrlFailureText
        val hintInputLayout = dialogBinding.textInputLayout1

        val title =
            getString(
                R.string.two_argument_space,
                getString(R.string.lbl_add).replaceFirstChar(Char::uppercase),
                getString(R.string.lbl_odoh)
            )
        heading.text = title

        // fetch the count from repository and increment by 1 to show the
        // next doh name in the dialog
        io {
            val nextIndex = appConfig.getODoHCount().plus(1)
            uiCtx {
                customName.setText(
                    getString(R.string.lbl_odoh) + nextIndex.toString(),
                    TextView.BufferType.EDITABLE
                )
            }
        }

        hintInputLayout.hint =
            getString(R.string.settings_proxy_header).replaceFirstChar(Char::uppercase) +
                getString(R.string.lbl_optional)

        customName.setText(getString(R.string.lbl_odoh), TextView.BufferType.EDITABLE)
        applyURLBtn.setOnClickListener {
            val proxy = ensureHttpsScheme(customProxy.text.toString())
            val resolver = ensureHttpsScheme(customResolver.text.toString())
            val name = customName.text.toString()

            // Validate the resolver and any provided proxy.
            if (checkUrl(resolver) && (proxy.isEmpty() || checkHttpsUrl(proxy))) {
                insert(name, proxy, resolver)
                dialog.dismiss()
            } else {
                errorTxt.text = resources.getString(R.string.custom_url_error_invalid_url)
                errorTxt.visibility = View.VISIBLE
                cancelURLBtn.visibility = View.VISIBLE
                applyURLBtn.visibility = View.VISIBLE
                progressBar.visibility = View.INVISIBLE
            }
        }

        cancelURLBtn.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun ensureHttpsScheme(url: String): String {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) return ""

        val schemeSeparator = trimmedUrl.indexOf("://")
        val hasLeadingScheme =
            schemeSeparator > 0 &&
                trimmedUrl.substring(0, schemeSeparator)
                    .matches(Regex("[A-Za-z][A-Za-z0-9+.-]*"))
        if (!hasLeadingScheme) return "https://$trimmedUrl"

        val scheme = trimmedUrl.substring(0, schemeSeparator)
        return if (scheme.equals("http", ignoreCase = true) ||
            scheme.equals("https", ignoreCase = true)
        ) {
            "https://${trimmedUrl.substring(schemeSeparator + 3)}"
        } else {
            trimmedUrl
        }
    }

    private fun checkHttpsUrl(url: String): Boolean {
        return try {
            val parsed = URL(url)
            parsed.protocol == "https" && parsed.host.isNotEmpty()
        } catch (e: MalformedURLException) {
            false
        }
    }

    // Check that the URL is a plausible DOH server: https with a domain, a path (at least "/"),
    // and no query parameters or fragment.
    private fun checkUrl(url: String): Boolean {
        return try {
            val parsed = URL(url)
            parsed.protocol == "https" &&
                parsed.host.isNotEmpty() &&
                parsed.path.isNotEmpty() &&
                parsed.query == null &&
                parsed.ref == null
        } catch (e: MalformedURLException) {
            false
        }
    }

    private fun insert(name: String, proxy: String, resolver: String) {
        io {
            var odohName: String = name
            if (name.isBlank()) {
                odohName = resolver
            }
            val endpoint =
                ODoHEndpoint(
                    id = 0,
                    odohName,
                    proxy,
                    resolver,
                    proxyIps = "",
                    desc = "",
                    isSelected = false,
                    isCustom = true,
                    modifiedDataTime = 0,
                    latency = 0
                )
            appConfig.insertODoHEndpoint(endpoint)
        }
    }

    private fun io(f: suspend () -> Unit) {
        lifecycleScope.launch(Dispatchers.IO) { f() }
    }

    private suspend fun uiCtx(f: suspend () -> Unit) {
        withContext(Dispatchers.Main) {
            if (isAdded && view != null) {
                f()
            }
        }
    }
}
