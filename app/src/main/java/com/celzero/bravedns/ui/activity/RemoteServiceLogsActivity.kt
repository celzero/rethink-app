/*
 * Copyright 2026 RethinkDNS and its authors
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
package com.celzero.bravedns.ui.activity

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.appcompat.widget.SearchView
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.celzero.bravedns.R
import com.celzero.bravedns.adapter.RemoteServiceLogsAdapter
import com.celzero.bravedns.database.RemoteServiceLog
import com.celzero.bravedns.database.RemoteServiceLogFormatter
import com.celzero.bravedns.databinding.ActivityRemoteServiceLogsBinding
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.util.SnackbarHelper.applySystemBarEdgeInsets
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import com.celzero.bravedns.util.restoreFrost
import com.celzero.bravedns.viewmodel.RemoteServiceLogsViewModel
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel

class RemoteServiceLogsActivity :
    BaseActivity(),
    SearchView.OnQueryTextListener {

    private lateinit var b: ActivityRemoteServiceLogsBinding
    private val persistentState by inject<PersistentState>()
    private val viewModel: RemoteServiceLogsViewModel by viewModel()

    private lateinit var recyclerAdapter: RemoteServiceLogsAdapter

    private fun Context.isDarkThemeOn(): Boolean {
        return (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        theme.applyStyle(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme), true)
        super.onCreate(savedInstanceState)
        b = ActivityRemoteServiceLogsBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.root.applySystemBarEdgeInsets()

        handleFrostEffectIfNeeded(persistentState.theme)

        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars =
                Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }

        setupRecyclerView()
        setupSearchAndFilters()
        observeViewModel()
    }

    override fun onResume() {
        super.onResume()
        val themeId = Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme)
        restoreFrost(themeId)

        b.rmtLogsSearch.clearFocus()
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.restartInput(b.rmtLogsSearch)
        b.rmtLogsRoot.requestFocus()
    }

    private fun setupRecyclerView() {
        b.rmtLogsRecycler.setHasFixedSize(true)
        b.rmtLogsRecycler.itemAnimator = null
        b.rmtLogsRecycler.layoutManager = LinearLayoutManager(this)

        recyclerAdapter = RemoteServiceLogsAdapter(this) { log ->
            showConnectionDetailsDialog(log)
        }
        recyclerAdapter.stateRestorationPolicy =
            RecyclerView.Adapter.StateRestorationPolicy.PREVENT_WHEN_EMPTY
        b.rmtLogsRecycler.adapter = recyclerAdapter

        recyclerAdapter.addLoadStateListener { loadState ->
            val isEmpty = recyclerAdapter.itemCount < 1
            if (loadState.refresh is androidx.paging.LoadState.NotLoading && isEmpty) {
                b.rmtLogsEmptyState.visibility = View.VISIBLE
                b.rmtLogsRecycler.visibility = View.GONE
                b.rmtLogsEmptyDesc.text = if (!persistentState.logsEnabled) {
                    getString(R.string.rpn_remote_service_logs_disabled_hint)
                } else {
                    getString(R.string.rpn_remote_service_logs_empty_desc)
                }
            } else if (!isEmpty) {
                b.rmtLogsEmptyState.visibility = View.GONE
                if (!b.rmtLogsRecycler.isVisible) {
                    b.rmtLogsRecycler.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun setupSearchAndFilters() {
        b.rmtLogsSearch.setOnQueryTextListener(this)
        b.rmtLogsSearch.setOnClickListener {
            b.rmtLogsSearch.requestFocus()
        }

        b.rmtLogsFilterChips.setOnCheckedStateChangeListener { _, checkedIds ->
            val filter = when (checkedIds.firstOrNull()) {
                R.id.rmt_logs_chip_connected -> RemoteServiceLogsViewModel.Filter.CONNECTED
                R.id.rmt_logs_chip_socks5 -> RemoteServiceLogsViewModel.Filter.SOCKS5
                R.id.rmt_logs_chip_http -> RemoteServiceLogsViewModel.Filter.HTTP
                else -> RemoteServiceLogsViewModel.Filter.ALL
            }
            viewModel.setFilter(filter)
        }

        b.rmtLogsDeleteIcon.setOnClickListener { showClearDialog() }
    }

    private fun observeViewModel() {
        viewModel.logs.observe(this) { pagingData ->
            recyclerAdapter.submitData(lifecycle, pagingData)
        }

        viewModel.activeCount.observe(this) { count ->
            if (count > 0) {
                b.rmtLogsActiveBadge.text =
                    getString(R.string.rpn_remote_service_logs_active_badge, count)
                b.rmtLogsActiveBadge.visibility = View.VISIBLE
            } else {
                b.rmtLogsActiveBadge.visibility = View.GONE
            }
        }

        viewModel.totalCount.observe(this) { total ->
            val hasLogs = total > 0L
            b.rmtLogsDeleteIcon.isEnabled = hasLogs
            b.rmtLogsDeleteIcon.alpha = if (hasLogs) 1f else 0.4f
        }
    }

    override fun onQueryTextSubmit(query: String?): Boolean {
        viewModel.setSearchQuery(query.orEmpty())
        return true
    }

    override fun onQueryTextChange(newText: String?): Boolean {
        viewModel.setSearchQuery(newText.orEmpty())
        return true
    }

    private fun showClearDialog() {
        MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
            .setTitle(R.string.rpn_remote_service_logs_clear_title)
            .setMessage(R.string.rpn_remote_service_logs_clear_desc)
            .setCancelable(true)
            .setPositiveButton(R.string.lbl_delete) { _, _ ->
                viewModel.clearLogs()
            }
            .setNegativeButton(R.string.lbl_cancel) { dialog, _ ->
                dialog.dismiss()
            }
            .create()
            .show()
    }

    private fun showConnectionDetailsDialog(log: RemoteServiceLog) {
        val details = RemoteServiceLogFormatter.detailText(this, log)
        MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
            .setTitle(R.string.rpn_remote_service_logs_detail_title)
            .setMessage(details)
            .setPositiveButton(R.string.close) { dialog, _ -> dialog.dismiss() }
            .setNeutralButton(R.string.dns_info_neutral) { _, _ ->
                val copied = UIUtils.clipboardCopy(this, details, log.connId)
                Utilities.showToastUiCentered(
                    this,
                    getString(
                        if (copied) R.string.copied_clipboard
                        else R.string.copy_failed_toast,
                    ),
                    Toast.LENGTH_SHORT,
                )
            }
            .create()
            .show()
    }
}
