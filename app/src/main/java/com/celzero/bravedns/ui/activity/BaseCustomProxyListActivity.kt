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
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.celzero.bravedns.R
import com.celzero.bravedns.adapter.CustomProxyListAdapter
import com.celzero.bravedns.adapter.CustomProxyUiItem
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.ProxyEndpoint
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.databinding.ActivityCustomProxyListBinding
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.ui.activity.NetworkLogsActivity.Companion.RULES_SEARCH_ID_PROXY
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.CustomProxyHelper
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.Utilities.showToastUiCentered
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import com.celzero.bravedns.util.restoreFrost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

abstract class BaseCustomProxyListActivity : BaseActivity() {

    private lateinit var b: ActivityCustomProxyListBinding
    private val persistentState by inject<PersistentState>()
    private val appConfig by inject<AppConfig>()
    private val eventLogger by inject<EventLogger>()

    private lateinit var adapter: CustomProxyListAdapter
    private var latestEndpoints: List<ProxyEndpoint> = emptyList()
    private var toggleInProgress = false
    private var refreshJob: Job? = null

    protected abstract val proxyMode: ProxyManager.ProxyMode

    private val isHttp: Boolean
        get() = proxyMode == ProxyManager.ProxyMode.HTTP

    private val firestackProxyId: String
        get() = if (isHttp) ProxyManager.ID_HTTP_BASE else ProxyManager.ID_S5_BASE

    private fun Context.isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        theme.applyStyle(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme), true)
        super.onCreate(savedInstanceState)
        b = ActivityCustomProxyListBinding.inflate(layoutInflater)
        setContentView(b.root)

        handleFrostEffectIfNeeded(persistentState.theme)
        applyEdgeToEdgeInsets()

        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars =
                Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }

        setupViews()
        observeEndpoints()
    }

    override fun onResume() {
        super.onResume()
        restoreFrost(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme))
        adapter.resumePolling(b.proxyListRecycler)
        refreshUiItems()
    }

    override fun onPause() {
        super.onPause()
        adapter.pausePolling()
    }

    override fun onDestroy() {
        refreshJob?.cancel()
        refreshJob = null
        super.onDestroy()
    }

    private fun applyEdgeToEdgeInsets() {
        val rootLeft = b.proxyListRoot.paddingLeft
        val rootRight = b.proxyListRoot.paddingRight
        val topBarTop = b.proxyListTopBar.paddingTop
        val recyclerBottom = b.proxyListRecycler.paddingBottom
        val emptyBottom = b.proxyListEmptyState.paddingBottom
        val fabBottomMargin =
            (b.proxyListAddFab.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0

        ViewCompat.setOnApplyWindowInsetsListener(b.proxyListRoot) { _, insets ->
            val bars =
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
            b.proxyListRoot.updatePadding(
                left = rootLeft + bars.left,
                right = rootRight + bars.right,
            )
            b.proxyListTopBar.updatePadding(top = topBarTop + bars.top)
            b.proxyListRecycler.updatePadding(bottom = recyclerBottom + bars.bottom)
            b.proxyListEmptyState.updatePadding(bottom = emptyBottom + bars.bottom)
            b.proxyListAddFab.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = fabBottomMargin + bars.bottom
            }
            insets
        }
        ViewCompat.requestApplyInsets(b.proxyListRoot)
    }

    private fun setupViews() {
        b.proxyListTitle.text =
            getString(
                if (isHttp) R.string.settings_https_heading else R.string.settings_socks5_heading
            )
        b.proxyListEmptyIcon.setImageResource(
            if (isHttp) R.drawable.ic_http else R.drawable.ic_socks5
        )
        b.proxyListEmptyTitle.text =
            getString(
                R.string.proxy_list_empty_title,
                getString(if (isHttp) R.string.lbl_http else R.string.lbl_socks5),
            )

        adapter =
            CustomProxyListAdapter(
                context = this,
                lifecycleOwner = this,
                firestackProxyId = firestackProxyId,
                onItemClick = { item -> openEditor(item.endpoint.id) },
                onToggleActive = { item, checked -> onToggleEndpoint(item, checked) },
            )
        b.proxyListRecycler.layoutManager = LinearLayoutManager(this)
        b.proxyListRecycler.itemAnimator = null
        b.proxyListRecycler.adapter = adapter

        b.proxyListBack.setOnClickListener { finish() }
        b.proxyListLogsBtn.setOnClickListener { openLogs() }
        b.proxyListAddFab.setOnClickListener { openCreateEditor() }
        b.proxyListEmptyAddBtn.setOnClickListener { openCreateEditor() }
    }

    private fun observeEndpoints() {
        val liveData =
            if (isHttp) {
                appConfig.getCustomHttpEndpointsLiveData()
            } else {
                appConfig.getCustomSocks5EndpointsLiveData()
            }
        liveData.observe(this) { list ->
            latestEndpoints = filterDisplayableEndpoints(list.orEmpty())
            refreshUiItems()
        }
    }

    private fun filterDisplayableEndpoints(raw: List<ProxyEndpoint>): List<ProxyEndpoint> {
        return raw.filter { !it.proxyIP.isNullOrBlank() }
    }

    private fun refreshUiItems() {
        val snapshot = latestEndpoints
        val defaultFwdrApp = getString(R.string.settings_app_list_default_app)
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                appConfig.migrateMultiProxyIfNeeded()
                ProxyManager.ensureLoaded()

                val protocolEnabled =
                    if (isHttp) {
                        appConfig.isCustomHttpProxyEnabled()
                    } else {
                        appConfig.isCustomSocks5Enabled()
                    }

                val hasSelected = snapshot.any { it.isSelected }
                val fallbackActiveId =
                    if (protocolEnabled && !hasSelected) snapshot.firstOrNull()?.id else null

                snapshot.map { ep ->
                    val profilePid = ProxyManager.customProxyId(ep.proxyMode, ep.id)
                    val isActive =
                        protocolEnabled && (ep.isSelected || ep.id == fallbackActiveId)
                    val allApps = appConfig.isAllAppsForProxyProfile(profilePid)
                    val appCount = ProxyManager.getAppCountForProxy(profilePid)
                    val fwdrName =
                        ep.proxyAppName
                            ?.takeUnless {
                                it.isBlank() || it == defaultFwdrApp
                            }
                            ?.let { FirewallManager.getAppInfoByPackage(it)?.appName ?: it }
                    CustomProxyUiItem(
                        endpoint = ep,
                        isActive = isActive,
                        allApps = allApps,
                        appCount = appCount,
                        forwarderAppName = fwdrName,
                    )
                }
            }

            if (isFinishing || isDestroyed) return@launch
            adapter.submitList(items)
            val empty = items.isEmpty()
            b.proxyListEmptyState.isVisible = empty
            b.proxyListRecycler.isVisible = !empty
            b.proxyListAddFab.isVisible = !empty
        }
    }

    private fun resetToggleUi(endpointId: Int) {
        val idx = adapter.currentList.indexOfFirst { it.endpoint.id == endpointId }
        if (idx >= 0) {
            adapter.notifyItemChanged(idx)
        } else {
            refreshUiItems()
        }
    }

    private fun onToggleEndpoint(item: CustomProxyUiItem, checked: Boolean) {
        if (toggleInProgress) {
            resetToggleUi(item.endpoint.id)
            return
        }

        if (checked) {
            val canEnable =
                if (isHttp) appConfig.canEnableHttpProxy() else appConfig.canEnableSocks5Proxy()
            if (!canEnable) {
                showToastUiCentered(
                    this,
                    getString(R.string.settings_lock_down_proxy_desc),
                    Toast.LENGTH_SHORT,
                )
                resetToggleUi(item.endpoint.id)
                return
            }
        }

        toggleInProgress = true
        lifecycleScope.launch(Dispatchers.IO) {
            var switchedFromOther = false
            var openAppsAfterEnable = false
            try {
                if (checked) {
                    val wasEnabled =
                        if (isHttp) {
                            appConfig.isCustomHttpProxyEnabled()
                        } else {
                            appConfig.isCustomSocks5Enabled()
                        }
                    val prevActiveId =
                        if (isHttp) {
                            appConfig.getConnectedHttpProxy()?.id
                        } else {
                            appConfig.getConnectedSocks5Proxy()?.id
                        }
                    switchedFromOther =
                        wasEnabled && prevActiveId != null && prevActiveId != item.endpoint.id

                    appConfig.activateCustomProxyEndpoint(item.endpoint)
                    ProxyManager.ensureLoaded()
                    val profilePid =
                        ProxyManager.customProxyId(item.endpoint.proxyMode, item.endpoint.id)
                    val appCount = ProxyManager.getAppCountForProxy(profilePid)
                    openAppsAfterEnable = !item.allApps && appCount == 0

                    logEvent(
                        if (isHttp) "Custom HTTP Proxy enabled" else "Custom SOCKS5 Proxy enabled",
                        "id=${item.endpoint.id}, endpoint=${CustomProxyHelper.displayEndpoint(item.endpoint)}",
                    )
                } else {
                    appConfig.deactivateCustomProxy(proxyMode.value)
                    logEvent(
                        if (isHttp) "Custom HTTP Proxy disabled" else "Custom SOCKS5 Proxy disabled",
                        "id=${item.endpoint.id}",
                    )
                }
            } finally {
                withContext(Dispatchers.Main) {
                    toggleInProgress = false
                    if (!isFinishing && !isDestroyed) {
                        refreshUiItems()
                        if (checked && switchedFromOther) {
                            showToastUiCentered(
                                this@BaseCustomProxyListActivity,
                                getString(
                                    R.string.proxy_list_switched_toast,
                                    CustomProxyHelper.displayTitle(item.endpoint),
                                ),
                                Toast.LENGTH_SHORT,
                            )
                        }
                        if (checked && openAppsAfterEnable) {
                            openAppsPicker(item.endpoint)
                        }
                    }
                }
            }
        }
    }

    private fun openAppsPicker(ep: ProxyEndpoint) {
        val profilePid = ProxyManager.customProxyId(ep.proxyMode, ep.id)
        val name = CustomProxyHelper.displayTitle(ep)
        startActivity(WgIncludeAppsActivity.newIntent(this, profilePid, name))
    }

    private fun openCreateEditor() {
        startActivity(CustomProxyEditorActivity.newCreateIntent(this, proxyMode.value))
    }

    private fun openEditor(endpointId: Int) {
        startActivity(CustomProxyEditorActivity.newEditIntent(this, proxyMode.value, endpointId))
    }

    private fun openLogs() {
        val intent = Intent(this, NetworkLogsActivity::class.java)
        intent.putExtra(Constants.SEARCH_QUERY, RULES_SEARCH_ID_PROXY + firestackProxyId)
        startActivity(intent)
    }

    private fun logEvent(msg: String, details: String) {
        eventLogger.log(EventType.PROXY_SWITCH, Severity.LOW, msg, EventSource.UI, true, details)
    }
}
