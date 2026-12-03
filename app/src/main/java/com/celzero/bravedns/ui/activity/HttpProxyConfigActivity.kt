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
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import android.widget.CompoundButton
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.ProxyEndpoint
import com.celzero.bravedns.database.ProxyEndpoint.Companion.DEFAULT_PROXY_TYPE
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.databinding.ActivityHttpProxyConfigBinding
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.ProxyManager.ID_HTTP_BASE
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager.WG_UPTIME_THRESHOLD
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.ui.activity.NetworkLogsActivity.Companion.RULES_SEARCH_ID_RPN
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_PROXY
import com.celzero.bravedns.util.SnackbarHelper.applySystemBarEdgeInsets
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.UIUtils.fetchColor
import com.celzero.bravedns.util.UIUtils.fetchToggleBtnColors
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.Utilities.showToastUiCentered
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import com.celzero.firestack.backend.RouterStats
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.androidbroadcast.vbpd.viewBinding
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

/**
 * Custom HTTP(S) CONNECT proxy screen, opened from proxy settings alongside WireGuard and SOCKS5.
 * Holds the on/off state, per-app picker + route-all-apps toggle, server endpoint, and forwarder
 * app options.
 */
class HttpProxyConfigActivity : BaseActivity(R.layout.activity_http_proxy_config) {
    private val b by viewBinding(ActivityHttpProxyConfigBinding::bind)

    private val persistentState by inject<PersistentState>()
    private val appConfig by inject<AppConfig>()
    private val eventLogger by inject<EventLogger>()
    private val rdb by inject<RefreshDatabase>()

    private var endpoint: ProxyEndpoint? = null
    private var selectedHttps: Boolean = false
    private var statsJob: Job? = null

    private val discardCallback =
        object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                showDiscardDialog()
            }
        }

    private val enableListener =
        CompoundButton.OnCheckedChangeListener { _, checked -> onEnableToggled(checked) }

    private val allAppsListener =
        CompoundButton.OnCheckedChangeListener { _, checked -> onAllAppsToggled(checked) }

    private val loopbackListener =
        CompoundButton.OnCheckedChangeListener { _, checked -> onLoopbackToggled(checked) }

    data class ParsedHttpEndpoint(
        val isHttps: Boolean,
        val host: String,
        val port: String,
        val userName: String,
        val password: String,
    )

    companion object {
        private const val STATS_POLL_MS = 2_000L
        private const val DEFAULT_HTTP_HOST = "127.0.0.1"
        private const val DEFAULT_HTTP_PORT = 8118

        fun newIntent(context: Context): Intent =
            Intent(context, HttpProxyConfigActivity::class.java)

        fun redactEndpointDisplay(ep: ProxyEndpoint): String {
            val raw = ep.proxyIP?.trim().orEmpty()
            if (raw.isEmpty()) return ""
            return try {
                if (raw.contains("://")) {
                    val uri = URI(raw)
                    val scheme = uri.scheme?.lowercase() ?: "http"
                    val host = uri.host ?: raw
                    val port = if (uri.port > 0) ":${uri.port}" else ""
                    "$scheme://$host$port"
                } else if (ep.proxyPort > 0) {
                    "http://$raw:${ep.proxyPort}"
                } else {
                    raw
                }
            } catch (_: Exception) {
                raw.substringAfter("@", raw)
            }
        }
    }

    private fun Context.isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        theme.applyStyle(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme), true)
        super.onCreate(savedInstanceState)

        handleFrostEffectIfNeeded(persistentState.theme)
        b.root.applySystemBarEdgeInsets()

        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars =
                Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }

        onBackPressedDispatcher.addCallback(this, discardCallback)
        setupClickListeners()
        loadEndpoint(fillForm = savedInstanceState == null)
    }

    override fun onResume() {
        super.onResume()
        refreshStateUi()
        startStatsPolling()
    }

    override fun onPause() {
        super.onPause()
        statsJob?.cancel()
        statsJob = null
    }

    private fun loadEndpoint(fillForm: Boolean) {
        io {
            val ep = appConfig.getHttpProxyDetails() ?: defaultEndpoint()
            val fwdrName = forwarderAppName(ep)
            uiCtx {
                endpoint = ep
                if (fillForm) fillForm(ep)
                updateEndpointUi(ep, fwdrName)
                updateDirtyState()
            }
        }
    }

    private fun defaultEndpoint(): ProxyEndpoint {
        return ProxyEndpoint(
            0,
            ProxyManager.ProxyMode.HTTP.name,
            ProxyManager.ProxyMode.HTTP.value,
            proxyType = DEFAULT_PROXY_TYPE,
            proxyAppName = "",
            proxyIP = "",
            proxyPort = 0,
            userName = "",
            password = "",
            isSelected = true,
            isCustom = true,
            isUDP = false,
            modifiedDataTime = 0L,
            latency = 0,
        )
    }

    private fun parseEndpointFields(ep: ProxyEndpoint): ParsedHttpEndpoint {
        val raw = ep.proxyIP?.trim().orEmpty()
        if (raw.isEmpty()) {
            return ParsedHttpEndpoint(
                isHttps = false,
                host = DEFAULT_HTTP_HOST,
                port = DEFAULT_HTTP_PORT.toString(),
                userName = ep.userName.orEmpty(),
                password = ep.password.orEmpty(),
            )
        }

        if (raw.contains("://")) {
            try {
                val uri = URI(raw)
                val isHttps = uri.scheme.equals("https", ignoreCase = true)
                val host = uri.host?.removeSurrounding("[", "]") ?: DEFAULT_HTTP_HOST
                val defaultPort = if (isHttps) 443 else DEFAULT_HTTP_PORT
                val port = (if (uri.port > 0) uri.port else defaultPort).toString()
                var user = ep.userName.orEmpty()
                var pass = ep.password.orEmpty()
                val rawUserInfo = uri.rawUserInfo
                if (!rawUserInfo.isNullOrEmpty() && user.isEmpty()) {
                    val parts = rawUserInfo.split(":", limit = 2)
                    user = URLDecoder.decode(parts[0], "UTF-8")
                    if (parts.size > 1 && pass.isEmpty()) {
                        pass = URLDecoder.decode(parts[1], "UTF-8")
                    }
                }
                return ParsedHttpEndpoint(isHttps, host, port, user, pass)
            } catch (_: Exception) {
                // fall through to plain host/port fallback
            }
        }

        val port = if (ep.proxyPort > 0) ep.proxyPort else DEFAULT_HTTP_PORT
        return ParsedHttpEndpoint(
            isHttps = false,
            host = raw,
            port = port.toString(),
            userName = ep.userName.orEmpty(),
            password = ep.password.orEmpty(),
        )
    }

    private fun fillForm(ep: ProxyEndpoint) {
        val parsed = parseEndpointFields(ep)
        setProtocolSelection(parsed.isHttps)
        b.hostEdit.setText(parsed.host)
        b.portEdit.setText(parsed.port)
        b.usernameEdit.setText(parsed.userName)
        b.passwordEdit.setText(parsed.password)
        clearFieldErrors()
    }

    private fun setProtocolSelection(isHttps: Boolean) {
        selectedHttps = isHttps
        if (isHttps) {
            selectToggleBtnUi(b.httpsToggleBtn)
            unselectToggleBtnUi(b.httpToggleBtn)
        } else {
            selectToggleBtnUi(b.httpToggleBtn)
            unselectToggleBtnUi(b.httpsToggleBtn)
        }
    }

    private fun selectToggleBtnUi(btn: MaterialButton) {
        btn.backgroundTintList =
            ColorStateList.valueOf(fetchToggleBtnColors(this, R.color.accentGood))
        btn.setTextColor(fetchColor(this, R.attr.homeScreenHeaderTextColor))
    }

    private fun unselectToggleBtnUi(btn: MaterialButton) {
        btn.backgroundTintList =
            ColorStateList.valueOf(fetchToggleBtnColors(this, R.color.defaultToggleBtnBg))
        btn.setTextColor(fetchColor(this, R.attr.primaryTextColor))
    }

    private fun updateEndpointUi(ep: ProxyEndpoint, fwdrName: String?) {
        val parsed = parseEndpointFields(ep)
        b.titleText.text =
            if (parsed.isHttps) getString(R.string.lbl_https) else getString(R.string.lbl_http)
        val displayUrl = redactEndpointDisplay(ep)
        b.endpointText.text =
            displayUrl.ifBlank { getString(R.string.settings_app_list_default_app) }
        b.authText.text =
            if (parsed.userName.isBlank()) {
                getString(R.string.socks5_auth_none)
            } else {
                getString(R.string.socks5_auth_user, parsed.userName)
            }
        if (fwdrName == null) {
            b.forwarderText.visibility = View.GONE
            b.forwarderValueText.text = getString(R.string.settings_app_list_default_app)
        } else {
            b.forwarderText.visibility = View.VISIBLE
            b.forwarderText.text = getString(R.string.socks5_forwarder_value, fwdrName)
            b.forwarderValueText.text = fwdrName
        }
    }

    private fun refreshStateUi() {
        setEnableSwitch(appConfig.isCustomHttpProxyEnabled())
        showAllAppsState(persistentState.customHttpAllApps)

        val vpnLockdown = VpnController.isVpnLockdown()
        b.loopbackSwitch.setOnCheckedChangeListener(null)
        b.loopbackSwitch.isChecked = vpnLockdown || !persistentState.excludeAppsInProxy
        b.loopbackSwitch.setOnCheckedChangeListener(loopbackListener)
        b.loopbackSwitch.isEnabled = !vpnLockdown
        b.loopbackRl.alpha = if (vpnLockdown) 0.5f else 1f
        b.lockdownDesc.visibility = if (vpnLockdown) View.VISIBLE else View.GONE

        b.forwarderRl.alpha = if (persistentState.wgGlobalLockdown) 0.5f else 1f

        refreshAppCount()
    }

    private fun refreshAppCount() {
        io {
            ProxyManager.ensureLoaded()
            val count = ProxyManager.getAppCountForProxy(ID_HTTP_BASE)
            uiCtx {
                val allApps = persistentState.customHttpAllApps
                b.appsLabel.text =
                    if (allApps) {
                        getString(R.string.lbl_all_apps)
                    } else {
                        getString(R.string.settings_socks5_apps_btn, count.toString())
                    }
                val noApps =
                    count == 0 &&
                        appConfig.isCustomHttpProxyEnabled() &&
                        !allApps
                b.noAppsHint.visibility = if (noApps) View.VISIBLE else View.GONE
            }
        }
    }

    private fun showAllAppsState(allApps: Boolean) {
        b.allAppsSwitch.setOnCheckedChangeListener(null)
        b.allAppsSwitch.isChecked = allApps
        b.allAppsSwitch.setOnCheckedChangeListener(allAppsListener)
        b.appsBtn.isEnabled = !allApps
        b.appsBtn.alpha = if (allApps) 0.5f else 1f
        b.appsDescText.text =
            if (allApps) {
                getString(R.string.http_proxy_all_apps_desc)
            } else {
                getString(R.string.http_proxy_apps_desc)
            }
    }

    private fun onAllAppsToggled(allApps: Boolean) {
        if (allApps == persistentState.customHttpAllApps) {
            showAllAppsState(allApps)
            return
        }
        persistentState.customHttpAllApps = allApps
        showAllAppsState(allApps)
        refreshAppCount()
        logEvent("Custom HTTP all-apps toggled", "custom HTTP all apps: $allApps")
    }

    private fun setEnableSwitch(checked: Boolean) {
        b.enableSwitch.setOnCheckedChangeListener(null)
        b.enableSwitch.isChecked = checked
        b.enableSwitch.setOnCheckedChangeListener(enableListener)
    }

    private fun setupClickListeners() {
        b.enableSwitch.setOnCheckedChangeListener(enableListener)

        b.httpToggleBtn.setOnClickListener {
            if (selectedHttps) {
                setProtocolSelection(false)
                onFieldEdited()
            }
        }
        b.httpsToggleBtn.setOnClickListener {
            if (!selectedHttps) {
                setProtocolSelection(true)
                onFieldEdited()
            }
        }

        b.appsBtn.setOnClickListener { openAppsPicker() }
        b.logsBtn.setOnClickListener { openLogs() }

        b.hostEdit.doAfterTextChanged { onFieldEdited() }
        b.portEdit.doAfterTextChanged { onFieldEdited() }
        b.usernameEdit.doAfterTextChanged { onFieldEdited() }
        b.passwordEdit.doAfterTextChanged { onFieldEdited() }

        b.saveBtn.setOnClickListener { saveForm(enable = false) }
        b.revertBtn.setOnClickListener { endpoint?.let { fillForm(it) } }

        b.allAppsRl.setOnClickListener {
            b.allAppsSwitch.isChecked = !b.allAppsSwitch.isChecked
        }
        b.allAppsSwitch.setOnCheckedChangeListener(allAppsListener)

        b.forwarderRl.setOnClickListener { openForwarderPicker() }

        b.loopbackRl.setOnClickListener {
            if (b.loopbackSwitch.isEnabled) b.loopbackSwitch.isChecked = !b.loopbackSwitch.isChecked
        }
        b.loopbackSwitch.setOnCheckedChangeListener(loopbackListener)

        b.lockdownDesc.setOnClickListener { UIUtils.openVpnProfile(this) }
    }

    private fun onLoopbackToggled(checked: Boolean) {
        if (persistentState.excludeAppsInProxy == !checked) return
        persistentState.excludeAppsInProxy = !checked
        logEvent(
            "loopback proxy forwarder apps HTTP Proxy toggled",
            "loopback proxy forwarder apps in HTTP proxy: $checked",
        )
    }

    private fun onEnableToggled(checked: Boolean) {
        if (!checked) {
            appConfig.removeProxy(AppConfig.ProxyType.HTTP, AppConfig.ProxyProvider.CUSTOM)
            logEvent("Custom HTTP Proxy disabled", "disabled custom HTTP proxy")
            afterStateChange()
            return
        }

        if (!appConfig.canEnableHttpProxy()) {
            showToastUiCentered(
                this,
                getString(R.string.settings_lock_down_proxy_desc),
                Toast.LENGTH_SHORT,
            )
            setEnableSwitch(false)
            return
        }

        saveForm(enable = true)
    }

    private fun afterStateChange() {
        refreshAppCount()
        startStatsPolling()
    }

    private fun onFieldEdited() {
        clearFieldErrors()
        updateDirtyState()
    }

    private fun isFormDirty(): Boolean {
        val ep = endpoint ?: return false
        val parsed = parseEndpointFields(ep)
        return selectedHttps != parsed.isHttps ||
            b.hostEdit.text.toString().trim() != parsed.host ||
            b.portEdit.text.toString().trim() != parsed.port ||
            b.usernameEdit.text.toString() != parsed.userName ||
            b.passwordEdit.text.toString() != parsed.password
    }

    private fun updateDirtyState() {
        val dirty = isFormDirty()
        b.saveBtn.isEnabled = dirty
        b.revertBtn.isEnabled = dirty
        b.unsavedText.visibility = if (dirty) View.VISIBLE else View.INVISIBLE
        discardCallback.isEnabled = dirty
    }

    private fun clearFieldErrors() {
        b.hostLayout.error = null
        b.portLayout.error = null
    }

    private fun validateForm(): Triple<Boolean, String, Int>? {
        var rawHost = b.hostEdit.text.toString().trim()
        var isHttps = selectedHttps
        var rawPort = b.portEdit.text.toString().trim()

        // If user pasted a full http(s)://host:port URL into the hostname box, normalize it
        if (rawHost.startsWith("http://", ignoreCase = true) ||
            rawHost.startsWith("https://", ignoreCase = true)
        ) {
            try {
                val uri = URI(rawHost)
                isHttps = uri.scheme.equals("https", ignoreCase = true)
                setProtocolSelection(isHttps)
                rawHost = uri.host?.removeSurrounding("[", "]").orEmpty()
                if (uri.port > 0) {
                    rawPort = uri.port.toString()
                    b.portEdit.setText(rawPort)
                }
                b.hostEdit.setText(rawHost)
            } catch (_: Exception) {
                b.hostLayout.error = getString(R.string.settings_http_proxy_error_text4)
                return null
            }
        }

        val cleanHost = rawHost.removeSurrounding("[", "]")
        if (cleanHost.isBlank() || cleanHost.contains(" ") || cleanHost.contains("/")) {
            b.hostLayout.error = getString(R.string.settings_http_proxy_error_text3)
            return null
        }

        val port = rawPort.toIntOrNull()
        if (port == null) {
            b.portLayout.error = getString(R.string.settings_http_proxy_error_text2)
            return null
        }

        val isValid =
            if (Utilities.isLanIpv4(cleanHost)) {
                Utilities.isValidLocalPort(port)
            } else {
                Utilities.isValidPort(port)
            }
        if (!isValid || !Utilities.isValidPort(port)) {
            b.portLayout.error = getString(R.string.settings_http_proxy_error_text1)
            return null
        }

        return Triple(isHttps, cleanHost, port)
    }

    private fun buildEndpointUrl(
        isHttps: Boolean,
        host: String,
        port: Int,
        userName: String,
        password: String,
    ): String {
        val scheme = if (isHttps) "https" else "http"
        val hostPart = if (host.contains(":")) "[$host]" else host
        val authPart =
            if (userName.isNotEmpty()) {
                val encodedUser = URLEncoder.encode(userName, "UTF-8").replace("+", "%20")
                val encodedPass =
                    if (password.isNotEmpty()) {
                        ":" + URLEncoder.encode(password, "UTF-8").replace("+", "%20")
                    } else {
                        ""
                    }
                "$encodedUser$encodedPass@"
            } else {
                ""
            }
        return "$scheme://$authPart$hostPart:$port"
    }

    private fun saveForm(enable: Boolean) {
        val ep = endpoint ?: return
        val validated = validateForm()
        if (validated == null) {
            if (enable) setEnableSwitch(false)
            return
        }
        val (isHttps, host, port) = validated
        val userName = b.usernameEdit.text.toString().trim()
        val password = b.passwordEdit.text.toString()
        val fullUrl = buildEndpointUrl(isHttps, host, port, userName, password)
        val updated =
            copyOf(
                ep,
                url = fullUrl,
                userName = userName,
                password = password,
                fwdrPkg = ep.proxyAppName.orEmpty(),
            )
        persist(updated, enable)
        val scheme = if (isHttps) "https" else "http"
        logEvent("Custom HTTP Proxy set", "custom HTTP proxy to $scheme://$host:$port, enable: $enable")
    }

    private fun persist(updated: ProxyEndpoint, enable: Boolean) {
        b.enableSwitch.isEnabled = false
        b.enableProgress.visibility = View.VISIBLE
        io {
            if (enable) {
                appConfig.updateCustomHttpProxy(updated)
            } else {
                appConfig.saveCustomHttpEndpoint(updated)
            }
            val saved = appConfig.getHttpProxyDetails() ?: updated
            val fwdrName = forwarderAppName(saved)
            ProxyManager.ensureLoaded()
            val noApps = ProxyManager.getAppCountForProxy(ID_HTTP_BASE) == 0
            uiCtx {
                endpoint = saved
                b.enableSwitch.isEnabled = true
                b.enableProgress.visibility = View.GONE
                updateEndpointUi(saved, fwdrName)
                updateDirtyState()
                afterStateChange()
                if (!enable) {
                    showToastUiCentered(
                        this,
                        getString(R.string.http_proxy_saved_toast),
                        Toast.LENGTH_SHORT,
                    )
                }
                if (enable && noApps && !persistentState.customHttpAllApps) openAppsPicker()
            }
        }
    }

    private fun copyOf(
        ep: ProxyEndpoint,
        url: String?,
        userName: String?,
        password: String?,
        fwdrPkg: String,
    ): ProxyEndpoint {
        return ProxyEndpoint(
            ep.id,
            ProxyManager.ProxyMode.HTTP.name,
            ProxyManager.ProxyMode.HTTP.value,
            proxyType = DEFAULT_PROXY_TYPE,
            fwdrPkg,
            url,
            0,
            userName,
            password,
            isSelected = true,
            isCustom = true,
            isUDP = ep.isUDP,
            modifiedDataTime = System.currentTimeMillis(),
            latency = 0,
        )
    }

    private suspend fun forwarderAppName(ep: ProxyEndpoint): String? {
        return ep.proxyAppName
            ?.takeUnless { it.isBlank() || it == getString(R.string.settings_app_list_default_app) }
            ?.let { FirewallManager.getAppInfoByPackage(it)?.appName ?: it }
    }

    private fun openForwarderPicker() {
        if (persistentState.wgGlobalLockdown) {
            showToastUiCentered(
                this,
                getString(R.string.lockdown_check_setting_disabled),
                Toast.LENGTH_SHORT,
            )
            return
        }
        val ep = endpoint ?: return
        io {
            rdb.refresh(RefreshDatabase.ACTION_REFRESH_FORCE)
            val none = getString(R.string.settings_app_list_default_app)
            val names = listOf(none) + FirewallManager.getAllAppNamesSortedByVpnPermission(this)
            val current = forwarderAppName(ep) ?: none
            uiCtx { showForwarderDialog(names, names.indexOf(current).coerceAtLeast(0)) }
        }
    }

    private fun showForwarderDialog(names: List<String>, checked: Int) {
        MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
            .setTitle(R.string.socks5_forwarder_title)
            .setSingleChoiceItems(names.toTypedArray(), checked) { dialog, which ->
                dialog.dismiss()
                if (which != checked) onForwarderPicked(names[which], isNone = which == 0)
            }
            .setNegativeButton(R.string.lbl_cancel, null)
            .show()
    }

    private fun onForwarderPicked(appName: String, isNone: Boolean) {
        val ep = endpoint ?: return
        io {
            val pkg = if (isNone) "" else FirewallManager.getPackageNameByAppName(appName).orEmpty()
            val updated = copyOf(ep, ep.proxyIP, ep.userName, ep.password, pkg)
            uiCtx { persist(updated, enable = false) }
            logEvent("Custom HTTP forwarder set", "custom HTTP forwarder app: $pkg")
        }
    }

    private fun openAppsPicker() {
        startActivity(
            WgIncludeAppsActivity.newIntent(this, ID_HTTP_BASE, AppConfig.ProxyType.HTTP.name)
        )
    }

    private fun openLogs() {
        val intent = Intent(this, NetworkLogsActivity::class.java)
        intent.putExtra(Constants.SEARCH_QUERY, RULES_SEARCH_ID_RPN + ID_HTTP_BASE)
        startActivity(intent)
    }

    private fun showDiscardDialog() {
        MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
            .setTitle(R.string.socks5_discard_title)
            .setPositiveButton(R.string.socks5_discard) { _, _ ->
                discardCallback.isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
            .setNegativeButton(R.string.lbl_cancel, null)
            .show()
    }

    private fun startStatsPolling() {
        statsJob?.cancel()
        statsJob = io {
            while (true) {
                try {
                    updateStatusUi()
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_PROXY, "http status poll err: ${e.message}")
                }
                if (!appConfig.isCustomHttpProxyEnabled()) break
                delay(STATS_POLL_MS.milliseconds)
            }
        }
    }

    private suspend fun updateStatusUi() {
        if (!appConfig.isCustomHttpProxyEnabled()) {
            uiCtx {
                b.statusCard.strokeWidth = 0
                b.statusText.text =
                    getString(R.string.lbl_disabled).replaceFirstChar(Char::titlecase)
            }
            return
        }
        if (!VpnController.isOn()) {
            uiCtx {
                b.statusCard.strokeWidth = 0
                b.statusText.text = getString(R.string.settings_socks5_vpn_disabled_error)
            }
            return
        }

        val statusPair = VpnController.getProxyStatusById(ID_HTTP_BASE)
        val stats = VpnController.getProxyStats(ID_HTTP_BASE)
        val ps = UIUtils.ProxyStatus.entries.find { it.id == statusPair.first }
        val text = getStatusText(ps, stats, statusPair.second)
        val color = getStrokeColorForStatus(ps, stats)
        uiCtx {
            b.statusText.text = text
            b.statusCard.strokeWidth = 2
            b.statusCard.strokeColor = fetchColor(this, color)
        }
    }

    private fun getStatusText(
        status: UIUtils.ProxyStatus?,
        stats: RouterStats?,
        errMsg: String?,
    ): String {
        if (status == null) {
            val txt =
                if (!errMsg.isNullOrEmpty()) {
                    getString(R.string.status_waiting) + " ($errMsg)"
                } else {
                    getString(R.string.status_waiting)
                }
            return txt.replaceFirstChar(Char::titlecase)
        }

        val baseText =
            getString(UIUtils.getProxyStatusStringRes(status.id)).replaceFirstChar(Char::titlecase)
        val since = stats?.since ?: 0L
        val upMs = System.currentTimeMillis() - since
        if (since <= 0L || upMs < 0L) return baseText

        val uptime = DateUtils.formatElapsedTime(upMs / DateUtils.SECOND_IN_MILLIS)
        return getString(R.string.socks5_uptime, baseText, uptime)
    }

    private fun getStrokeColorForStatus(status: UIUtils.ProxyStatus?, stats: RouterStats?): Int {
        val now = System.currentTimeMillis()
        val lastOk = stats?.lastOK ?: 0L
        val since = stats?.since ?: 0L
        val isFailing = now - since > WG_UPTIME_THRESHOLD && lastOk == 0L
        return when (status) {
            UIUtils.ProxyStatus.TOK -> if (isFailing) R.attr.chipTextNeutral else R.attr.accentGood
            UIUtils.ProxyStatus.TUP,
            UIUtils.ProxyStatus.TZZ,
            UIUtils.ProxyStatus.TPU -> R.attr.chipTextNeutral
            else -> R.attr.accentBad
        }
    }

    private fun logEvent(msg: String, details: String) {
        eventLogger.log(
            EventType.PROXY_SWITCH,
            Severity.LOW,
            msg,
            EventSource.UI,
            true,
            details,
        )
    }

    private fun io(f: suspend () -> Unit): Job =
        lifecycleScope.launch(Dispatchers.IO) { f() }

    private suspend fun uiCtx(f: suspend () -> Unit) {
        withContext(Dispatchers.Main) { f() }
    }
}
