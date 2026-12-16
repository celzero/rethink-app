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
import android.graphics.Rect
import android.os.Bundle
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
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
import com.celzero.bravedns.databinding.ActivityCustomProxyEditorBinding
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager.WG_UPTIME_THRESHOLD
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.util.CustomProxyHelper
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_PROXY
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.UIUtils.fetchColor
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.Utilities.showToastUiCentered
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import com.celzero.bravedns.util.restoreFrost
import com.celzero.firestack.backend.RouterStats
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import dev.androidbroadcast.vbpd.viewBinding
import java.net.URI
import java.net.URLDecoder
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

class CustomProxyEditorActivity : BaseActivity(R.layout.activity_custom_proxy_editor) {

    private val b by viewBinding(ActivityCustomProxyEditorBinding::bind)
    private val persistentState by inject<PersistentState>()
    private val appConfig by inject<AppConfig>()
    private val eventLogger by inject<EventLogger>()
    private val rdb by inject<RefreshDatabase>()

    private var proxyModeValue: Int = ProxyManager.ProxyMode.SOCKS5.value
    private var endpointId: Int = 0
    private var loadedEndpoint: ProxyEndpoint? = null

    private var preservedHttpScheme: String = CustomProxyHelper.SCHEME_HTTP
    private var baselineName: String = ""
    private var baselineHost: String = ""
    private var baselinePort: String = ""
    private var baselineUser: String = ""
    private var baselinePass: String = ""
    private var baselineFwdrPkg: String = ""
    private var baselineAllApps: Boolean = false

    private var currentFwdrPkg: String = ""
    private var currentAllApps: Boolean = false
    private var currentAppCount: Int = 0
    private var isCurrentlyActive: Boolean = false
    private var authExpanded: Boolean = false
    private var saveInProgress: Boolean = false
    private var suppressDirtyCallbacks: Boolean = false

    private var statsJob: Job? = null

    private val isHttp: Boolean
        get() = proxyModeValue == ProxyManager.ProxyMode.HTTP.value

    private val isEditMode: Boolean
        get() = endpointId > 0

    private val firestackProxyId: String
        get() = if (isHttp) ProxyManager.ID_HTTP_BASE else ProxyManager.ID_S5_BASE

    private val discardCallback =
        object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                showDiscardDialog()
            }
        }

    private val allAppsListener =
        CompoundButton.OnCheckedChangeListener { _, checked ->
            currentAllApps = checked
            updateRoutingUi()
            updateDirtyState()
        }

    private val loopbackListener =
        CompoundButton.OnCheckedChangeListener { _, checked -> onLoopbackToggled(checked) }

    companion object {
        private const val EXTRA_PROXY_MODE = "extra_proxy_mode"
        private const val EXTRA_ENDPOINT_ID = "extra_endpoint_id"
        private const val STATE_ENDPOINT_ID = "state_endpoint_id"
        private const val STATE_HTTP_SCHEME = "state_http_scheme"
        private const val STATE_FWDR_PKG = "state_fwdr_pkg"
        private const val STATE_ALL_APPS = "state_all_apps"
        private const val STATE_AUTH_EXPANDED = "state_auth_expanded"
        private const val STATS_POLL_MS = 2_000L

        fun newCreateIntent(context: Context, proxyMode: Int): Intent {
            return Intent(context, CustomProxyEditorActivity::class.java).apply {
                putExtra(EXTRA_PROXY_MODE, proxyMode)
                putExtra(EXTRA_ENDPOINT_ID, 0)
            }
        }

        fun newEditIntent(context: Context, proxyMode: Int, endpointId: Int): Intent {
            return Intent(context, CustomProxyEditorActivity::class.java).apply {
                putExtra(EXTRA_PROXY_MODE, proxyMode)
                putExtra(EXTRA_ENDPOINT_ID, endpointId)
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
        applyEdgeToEdgeAndImeInsets()

        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars =
                Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }

        proxyModeValue =
            intent.getIntExtra(EXTRA_PROXY_MODE, ProxyManager.ProxyMode.SOCKS5.value)
        val initialEndpointId = intent.getIntExtra(EXTRA_ENDPOINT_ID, 0)
        endpointId = savedInstanceState?.getInt(STATE_ENDPOINT_ID, initialEndpointId) ?: initialEndpointId

        if (savedInstanceState != null) {
            preservedHttpScheme =
                savedInstanceState.getString(STATE_HTTP_SCHEME, CustomProxyHelper.SCHEME_HTTP)
            currentFwdrPkg = savedInstanceState.getString(STATE_FWDR_PKG).orEmpty()
            currentAllApps = savedInstanceState.getBoolean(STATE_ALL_APPS, false)
            authExpanded = savedInstanceState.getBoolean(STATE_AUTH_EXPANDED, false)
        }

        onBackPressedDispatcher.addCallback(this, discardCallback)
        setupStaticUi()
        setupListeners()
        loadInitialState(fillForm = savedInstanceState == null)
    }

    override fun onResume() {
        super.onResume()
        restoreFrost(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme))
        refreshDynamicState()
        startStatsPollingIfActive()
    }

    override fun onPause() {
        super.onPause()
        statsJob?.cancel()
        statsJob = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_ENDPOINT_ID, endpointId)
        outState.putString(STATE_HTTP_SCHEME, preservedHttpScheme)
        outState.putString(STATE_FWDR_PKG, currentFwdrPkg)
        outState.putBoolean(STATE_ALL_APPS, currentAllApps)
        outState.putBoolean(STATE_AUTH_EXPANDED, authExpanded)
    }

    private fun applyEdgeToEdgeAndImeInsets() {
        val rootLeft = b.editorRoot.paddingLeft
        val rootRight = b.editorRoot.paddingRight
        val topBarTop = b.editorTopBar.paddingTop
        val bottomBarBottom = b.editorBottomBar.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(b.editorRoot) { _, insets ->
            val bars =
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            b.editorRoot.updatePadding(
                left = rootLeft + bars.left,
                right = rootRight + bars.right,
            )
            b.editorTopBar.updatePadding(top = topBarTop + bars.top)
            b.editorBottomBar.updatePadding(
                bottom = bottomBarBottom + maxOf(bars.bottom, ime.bottom)
            )
            insets
        }
        ViewCompat.requestApplyInsets(b.editorRoot)
    }

    private fun setupStaticUi() {
        b.editorSubtitle.text =
            getString(if (isHttp) R.string.lbl_http else R.string.lbl_socks5)
        b.nameLayout.hint =
            getString(
                R.string.two_argument_space,
                getString(R.string.cd_dns_crypt_dialog_name),
                getString(R.string.lbl_optional),
            )
        b.portLayout.placeholderText =
            if (isHttp) CustomProxyHelper.DEFAULT_HTTP_PORT.toString() else "9050"
        b.allAppsDesc.text = getString(R.string.proxy_route_all_apps_desc)
        b.forwarderDesc.text = getString(R.string.proxy_forwarder_desc)
        updateTitleAndButtons()
    }

    private fun updateTitleAndButtons() {
        val actionLabel =
            getString(if (isEditMode) R.string.rt_edit_dialog_positive else R.string.lbl_add)
        val typeLabel =
            getString(
                if (isHttp) R.string.settings_https_heading else R.string.settings_socks5_heading
            )
        b.editorTitle.text = getString(R.string.two_argument_space, actionLabel, typeLabel)
        b.editorDeleteBtn.isVisible = isEditMode
        b.hostLayout.prefixText =
            if (isHttp) "$preservedHttpScheme://" else "socks5://"

        if (isCurrentlyActive) {
            b.editorSecondaryBtn.text = getString(R.string.socks5_revert)
            b.editorPrimaryBtn.text = getString(R.string.lbl_save)
        } else {
            b.editorSecondaryBtn.text = getString(R.string.lbl_save)
            b.editorPrimaryBtn.text = getString(R.string.proxy_editor_save_activate)
        }
    }

    private fun setupListeners() {
        b.editorBackBtn.setOnClickListener {
            if (isFormDirty()) {
                showDiscardDialog()
            } else {
                finish()
            }
        }
        b.editorDeleteBtn.setOnClickListener { confirmDelete() }
        b.editorCopyBtn.setOnClickListener { copyCurrentEndpoint() }

        b.nameEdit.doAfterTextChanged { if (!suppressDirtyCallbacks) updateDirtyState() }
        b.hostEdit.doAfterTextChanged {
            if (!suppressDirtyCallbacks) {
                clearFieldError(b.hostLayout)
                updateDirtyState()
            }
        }
        b.portEdit.doAfterTextChanged {
            if (!suppressDirtyCallbacks) {
                clearFieldError(b.portLayout)
                updateDirtyState()
            }
        }
        b.usernameEdit.doAfterTextChanged {
            updateAuthPill()
            if (!suppressDirtyCallbacks) updateDirtyState()
        }
        b.passwordEdit.doAfterTextChanged {
            updateAuthPill()
            if (!suppressDirtyCallbacks) updateDirtyState()
        }

        b.authHeaderRow.setOnClickListener { setAuthExpanded(!authExpanded) }

        b.allAppsRow.setOnClickListener {
            b.allAppsSwitch.isChecked = !b.allAppsSwitch.isChecked
        }
        b.allAppsSwitch.setOnCheckedChangeListener(allAppsListener)

        b.appsRow.setOnClickListener { onSelectAppsClicked() }
        b.forwarderRow.setOnClickListener { openForwarderPicker() }

        b.loopbackRow.setOnClickListener {
            if (b.loopbackSwitch.isEnabled) {
                b.loopbackSwitch.isChecked = !b.loopbackSwitch.isChecked
            }
        }
        b.loopbackSwitch.setOnCheckedChangeListener(loopbackListener)
        b.lockdownDesc.setOnClickListener { UIUtils.openVpnProfile(this) }

        b.editorSecondaryBtn.setOnClickListener {
            if (isCurrentlyActive) {
                revertForm()
            } else {
                saveProfile(activate = false)
            }
        }
        b.editorPrimaryBtn.setOnClickListener {
            saveProfile(activate = !isCurrentlyActive)
        }
    }

    private fun loadInitialState(fillForm: Boolean) {
        val fwdrPkgOverride = if (fillForm) null else currentFwdrPkg
        lifecycleScope.launch(Dispatchers.IO) {
            appConfig.migrateMultiProxyIfNeeded()
            ProxyManager.ensureLoaded()

            val ep =
                if (endpointId > 0) {
                    appConfig.getProxyEndpointById(endpointId)
                } else {
                    null
                }
            if (endpointId > 0 && ep == null) {
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        showToastUiCentered(
                            this@CustomProxyEditorActivity,
                            getString(R.string.blocklist_update_check_failure),
                            Toast.LENGTH_SHORT,
                        )
                        finish()
                    }
                }
                return@launch
            }

            val protocolEnabled =
                if (isHttp) appConfig.isCustomHttpProxyEnabled() else appConfig.isCustomSocks5Enabled()
            val activeEpId =
                if (isHttp) appConfig.getHttpProxyDetails()?.id else appConfig.getSocks5ProxyDetails()?.id
            val active =
                ep != null && protocolEnabled && (ep.isSelected || ep.id == activeEpId)

            val parsedName: String
            val parsedHost: String
            val parsedPort: String
            val parsedUser: String
            val parsedPass: String
            val scheme: String
            if (ep == null) {
                scheme = CustomProxyHelper.SCHEME_HTTP
                parsedName = ""
                parsedHost = ""
                parsedPort = ""
                parsedUser = ""
                parsedPass = ""
            } else if (isHttp) {
                val parsed = CustomProxyHelper.parseHttpEndpoint(ep)
                scheme = parsed.scheme
                parsedName = meaningfulNameOrBlank(ep)
                parsedHost = parsed.host
                parsedPort = parsed.port
                parsedUser = parsed.userName
                parsedPass = parsed.password
            } else {
                scheme = CustomProxyHelper.SCHEME_HTTP
                parsedName = meaningfulNameOrBlank(ep)
                parsedHost = ep.proxyIP.orEmpty()
                parsedPort = if (ep.proxyPort > 0) ep.proxyPort.toString() else ""
                parsedUser = ep.userName.orEmpty()
                parsedPass = ep.password.orEmpty()
            }

            val profilePid =
                if (ep != null) ProxyManager.customProxyId(proxyModeValue, ep.id) else ""
            val allApps =
                if (profilePid.isNotEmpty()) appConfig.isAllAppsForProxyProfile(profilePid) else false
            val appCount =
                if (profilePid.isNotEmpty()) ProxyManager.getAppCountForProxy(profilePid) else 0
            val fwdrPkg = ep?.proxyAppName.orEmpty()
            val fwdrDisplay = resolveForwarderAppName(fwdrPkgOverride ?: fwdrPkg)

            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                loadedEndpoint = ep
                isCurrentlyActive = active
                baselineName = parsedName
                baselineHost = parsedHost
                baselinePort = parsedPort
                baselineUser = parsedUser
                baselinePass = parsedPass
                baselineFwdrPkg = fwdrPkg
                baselineAllApps = allApps
                currentAppCount = appCount

                if (fillForm) {
                    preservedHttpScheme = scheme
                    currentFwdrPkg = fwdrPkg
                    currentAllApps = allApps
                    applyBaselineToForm()
                    setAuthExpanded(parsedUser.isNotEmpty() || parsedPass.isNotEmpty())
                } else {
                    setAuthExpanded(authExpanded)
                }
                updateAuthPill()
                updateForwarderUi(fwdrDisplay)
                updateRoutingUi()
                updateTitleAndButtons()
                updateStatusBannerUi()
                updateDirtyState()
                startStatsPollingIfActive()
            }
        }
    }

    private fun meaningfulNameOrBlank(ep: ProxyEndpoint): String {
        val raw = ep.proxyName.trim()
        if (raw.equals(ProxyManager.ProxyMode.SOCKS5.name, ignoreCase = true) ||
            raw.equals(ProxyManager.ProxyMode.HTTP.name, ignoreCase = true) ||
            raw == CustomProxyHelper.displayEndpoint(ep)
        ) {
            return ""
        }
        return raw
    }

    private fun applyBaselineToForm() {
        suppressDirtyCallbacks = true
        try {
            b.nameEdit.setText(baselineName)
            b.hostEdit.setText(baselineHost)
            b.portEdit.setText(baselinePort)
            b.usernameEdit.setText(baselineUser)
            b.passwordEdit.setText(baselinePass)
            currentFwdrPkg = baselineFwdrPkg
            currentAllApps = baselineAllApps
            clearFieldErrors()
        } finally {
            suppressDirtyCallbacks = false
        }
    }

    private fun revertForm() {
        applyBaselineToForm()
        lifecycleScope.launch(Dispatchers.IO) {
            val fwdrName = resolveForwarderAppName(currentFwdrPkg)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                updateForwarderUi(fwdrName)
                updateRoutingUi()
                updateAuthPill()
                updateDirtyState()
            }
        }
    }

    private fun refreshDynamicState() {
        val vpnLockdown = VpnController.isVpnLockdown()
        b.loopbackSwitch.setOnCheckedChangeListener(null)
        b.loopbackSwitch.isChecked = vpnLockdown || !persistentState.excludeAppsInProxy
        b.loopbackSwitch.setOnCheckedChangeListener(loopbackListener)
        b.loopbackSwitch.isEnabled = !vpnLockdown
        b.loopbackRow.alpha = if (vpnLockdown) 0.5f else 1f
        b.lockdownDesc.isVisible = vpnLockdown

        b.forwarderRow.alpha = if (persistentState.wgGlobalLockdown) 0.5f else 1f

        if (endpointId > 0) {
            lifecycleScope.launch(Dispatchers.IO) {
                ProxyManager.ensureLoaded()
                val profilePid = ProxyManager.customProxyId(proxyModeValue, endpointId)
                val count = ProxyManager.getAppCountForProxy(profilePid)
                val protocolEnabled =
                    if (isHttp) appConfig.isCustomHttpProxyEnabled() else appConfig.isCustomSocks5Enabled()
                val activeId =
                    if (isHttp) appConfig.getHttpProxyDetails()?.id else appConfig.getSocks5ProxyDetails()?.id
                val ep = appConfig.getProxyEndpointById(endpointId)
                val active =
                    ep != null && protocolEnabled && (ep.isSelected || ep.id == activeId)

                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    currentAppCount = count
                    isCurrentlyActive = active
                    updateRoutingUi()
                    updateTitleAndButtons()
                    updateStatusBannerUi()
                    updateDirtyState()
                }
            }
        }
    }

    private fun setAuthExpanded(expanded: Boolean) {
        authExpanded = expanded
        b.authFieldsContainer.isVisible = expanded
        b.authExpandIcon.setImageResource(
            if (expanded) R.drawable.ic_expand_less_24 else R.drawable.ic_expand_more_24
        )
    }

    private fun updateAuthPill() {
        val hasCreds =
            b.usernameEdit.text?.toString()?.isNotBlank() == true ||
                b.passwordEdit.text?.toString()?.isNotEmpty() == true
        b.authStatusPill.text =
            getString(
                if (hasCreds) R.string.settings_dns_proxy_dialog_positive_btn
                else R.string.settings_app_list_default_app
            )
    }

    private fun updateRoutingUi() {
        b.allAppsSwitch.setOnCheckedChangeListener(null)
        b.allAppsSwitch.isChecked = currentAllApps
        b.allAppsSwitch.setOnCheckedChangeListener(allAppsListener)

        b.appsRow.isEnabled = !currentAllApps
        b.appsRow.alpha = if (currentAllApps) 0.5f else 1f

        b.appsSubtitle.text =
            if (currentAllApps) {
                getString(R.string.one_wg_apps_added)
            } else {
                getString(R.string.add_remove_apps, currentAppCount.toString())
            }

        b.noAppsWarning.isVisible = isCurrentlyActive && !currentAllApps && currentAppCount == 0
    }

    private fun updateForwarderUi(fwdrName: String?) {
        b.forwarderValue.text =
            fwdrName ?: getString(R.string.settings_app_list_default_app)
    }

    private fun updateStatusBannerUi() {
        b.editorStatusCard.isVisible = isCurrentlyActive
        if (!isCurrentlyActive) return

        val ep = loadedEndpoint
        b.editorEndpointPreview.text =
            if (ep != null) CustomProxyHelper.displayEndpoint(ep) else ""
    }

    private fun setFieldError(layout: TextInputLayout, message: String) {
        layout.isErrorEnabled = true
        layout.error = message
    }

    private fun clearFieldError(layout: TextInputLayout) {
        layout.error = null
        layout.isErrorEnabled = false
    }

    private fun clearFieldErrors() {
        clearFieldError(b.hostLayout)
        clearFieldError(b.portLayout)
    }

    private fun focusFirstError(layout: TextInputLayout, editText: View) {
        editText.requestFocus()
        b.editorScroll.post {
            val content = b.editorScroll.getChildAt(0) as? ViewGroup ?: return@post
            val rect = Rect(0, 0, layout.width, layout.height)
            content.offsetDescendantRectToMyCoords(layout, rect)
            val marginPx = (16 * resources.displayMetrics.density).toInt()
            b.editorScroll.smoothScrollTo(0, (rect.top - marginPx).coerceAtLeast(0))
        }
    }

    private fun isFormDirty(): Boolean {
        val nameNow = b.nameEdit.text?.toString()?.trim().orEmpty()
        val hostNow = b.hostEdit.text?.toString()?.trim().orEmpty()
        val portNow = b.portEdit.text?.toString()?.trim().orEmpty()
        val userNow = b.usernameEdit.text?.toString().orEmpty()
        val passNow = b.passwordEdit.text?.toString().orEmpty()

        return nameNow != baselineName ||
            hostNow != baselineHost ||
            portNow != baselinePort ||
            userNow != baselineUser ||
            passNow != baselinePass ||
            currentFwdrPkg != baselineFwdrPkg ||
            currentAllApps != baselineAllApps
    }

    private fun updateDirtyState() {
        val dirty = isFormDirty()
        discardCallback.isEnabled = dirty
        if (isCurrentlyActive) {
            val canAct = dirty && !saveInProgress
            b.editorSecondaryBtn.isEnabled = canAct
            b.editorPrimaryBtn.isEnabled = canAct
        } else {
            val canSubmit = !saveInProgress
            b.editorSecondaryBtn.isEnabled = canSubmit
            b.editorPrimaryBtn.isEnabled = canSubmit
        }
        b.editorSecondaryBtn.alpha = if (b.editorSecondaryBtn.isEnabled) 1f else 0.45f
        b.editorPrimaryBtn.alpha = if (b.editorPrimaryBtn.isEnabled) 1f else 0.45f
    }

    private fun validateAndNormalizeForm(): NormalizedForm? {
        clearFieldErrors()

        var rawHost = b.hostEdit.text?.toString()?.trim().orEmpty()
        var rawPort = b.portEdit.text?.toString()?.trim().orEmpty()
        var userName = b.usernameEdit.text?.toString()?.trim().orEmpty()
        var password = b.passwordEdit.text?.toString().orEmpty()
        var scheme = preservedHttpScheme

        var hostError: String? = null
        var cleanHost = ""

        if (rawHost.isEmpty()) {
            hostError = getString(R.string.settings_http_proxy_error_text3)
        } else if (rawHost.contains("://")) {
            try {
                val uri = URI(rawHost)
                val parsedScheme = uri.scheme?.lowercase().orEmpty()
                val schemeOk =
                    if (isHttp) {
                        when (parsedScheme) {
                            CustomProxyHelper.SCHEME_HTTPS -> {
                                if (preservedHttpScheme != CustomProxyHelper.SCHEME_HTTPS) {
                                    hostError = getString(R.string.proxy_editor_https_not_supported)
                                    false
                                } else {
                                    scheme = CustomProxyHelper.SCHEME_HTTPS
                                    true
                                }
                            }
                            CustomProxyHelper.SCHEME_HTTP, "" -> {
                                scheme = CustomProxyHelper.SCHEME_HTTP
                                true
                            }
                            else -> {
                                hostError = getString(R.string.proxy_editor_err_host_invalid)
                                false
                            }
                        }
                    } else if (parsedScheme.isNotEmpty() && parsedScheme != "socks5" && parsedScheme != "socks") {
                        hostError = getString(R.string.proxy_editor_err_host_invalid)
                        false
                    } else {
                        true
                    }

                if (schemeOk) {
                    val parsedHost = uri.host?.removeSurrounding("[", "]").orEmpty()
                    if (parsedHost.isBlank() || parsedHost.contains(" ") || parsedHost.contains("/")) {
                        hostError = getString(R.string.proxy_editor_err_host_invalid)
                    } else {
                        rawHost = parsedHost
                        cleanHost = parsedHost
                        if (uri.port > 0) {
                            rawPort = uri.port.toString()
                        }
                        val rawUserInfo = uri.rawUserInfo
                        if (!rawUserInfo.isNullOrEmpty() && userName.isEmpty()) {
                            val parts = rawUserInfo.split(":", limit = 2)
                            userName = URLDecoder.decode(parts[0], "UTF-8")
                            if (parts.size > 1 && password.isEmpty()) {
                                password = URLDecoder.decode(parts[1], "UTF-8")
                            }
                        }
                        suppressDirtyCallbacks = true
                        try {
                            b.hostEdit.setText(rawHost)
                            if (rawPort.isNotEmpty()) {
                                b.portEdit.setText(rawPort)
                            }
                            if (userName.isNotEmpty() && b.usernameEdit.text.isNullOrEmpty()) {
                                b.usernameEdit.setText(userName)
                            }
                            if (password.isNotEmpty() && b.passwordEdit.text.isNullOrEmpty()) {
                                b.passwordEdit.setText(password)
                            }
                        } finally {
                            suppressDirtyCallbacks = false
                        }
                    }
                }
            } catch (_: Exception) {
                hostError = getString(R.string.proxy_editor_err_host_invalid)
            }
        } else {
            cleanHost = rawHost.removeSurrounding("[", "]")
            if (cleanHost.isBlank() || cleanHost.contains(" ") || cleanHost.contains("/")) {
                hostError = getString(R.string.proxy_editor_err_host_invalid)
            }
        }

        var portError: String? = null
        var validPort = 0
        if (rawPort.isEmpty()) {
            portError = getString(R.string.settings_http_proxy_error_text2)
        } else {
            val parsedPort = rawPort.toIntOrNull()
            if (parsedPort == null || parsedPort !in 1..65535) {
                portError = getString(R.string.settings_http_proxy_error_text2)
            } else if (cleanHost.isNotBlank() && !CustomProxyHelper.isValidProxyPort(cleanHost, parsedPort)) {
                portError =
                    getString(
                        if (Utilities.isLanIpv4(cleanHost)) {
                            R.string.settings_http_proxy_error_text1
                        } else {
                            R.string.settings_http_proxy_error_text2
                        }
                    )
            } else {
                validPort = parsedPort
            }
        }

        if (hostError != null) {
            setFieldError(b.hostLayout, hostError)
        }
        if (portError != null) {
            setFieldError(b.portLayout, portError)
        }
        if (hostError != null) {
            focusFirstError(b.hostLayout, b.hostEdit)
            return null
        }
        if (portError != null) {
            focusFirstError(b.portLayout, b.portEdit)
            return null
        }

        val rawName = b.nameEdit.text?.toString()?.trim().orEmpty()
        val displayEndpoint =
            if (isHttp) "$scheme://$cleanHost:$validPort" else "$cleanHost:$validPort"
        val finalName = rawName.ifBlank { displayEndpoint }

        return NormalizedForm(
            name = finalName,
            baselineNameInput = rawName,
            scheme = scheme,
            host = cleanHost,
            port = validPort,
            userName = userName,
            password = password,
        )
    }

    private data class NormalizedForm(
        val name: String,
        val baselineNameInput: String,
        val scheme: String,
        val host: String,
        val port: Int,
        val userName: String,
        val password: String,
    )

    private fun buildEndpointEntity(form: NormalizedForm, activate: Boolean): ProxyEndpoint {
        val storedIp =
            if (isHttp) {
                CustomProxyHelper.buildHttpEndpointUrl(
                    form.scheme,
                    form.host,
                    form.port,
                    form.userName,
                    form.password,
                )
            } else {
                form.host
            }
        val storedPort = if (isHttp) 0 else form.port
        val storedSelected = if (activate) true else isCurrentlyActive
        return ProxyEndpoint(
            id = endpointId,
            proxyName = form.name,
            proxyMode = proxyModeValue,
            proxyType = DEFAULT_PROXY_TYPE,
            proxyAppName = currentFwdrPkg,
            proxyIP = storedIp,
            proxyPort = storedPort,
            userName = form.userName,
            password = form.password,
            isSelected = storedSelected,
            isCustom = true,
            isUDP = loadedEndpoint?.isUDP ?: false,
            modifiedDataTime = System.currentTimeMillis(),
            latency = loadedEndpoint?.latency ?: 0,
        )
    }

    private fun saveProfile(activate: Boolean, openAppsAfterSave: Boolean = false) {
        if (saveInProgress) return
        val form = validateAndNormalizeForm()
        if (form == null) {
            if (openAppsAfterSave) {
                showToastUiCentered(
                    this,
                    getString(R.string.proxy_editor_save_before_apps),
                    Toast.LENGTH_SHORT,
                )
            }
            return
        }

        if (activate) {
            val canEnable =
                if (isHttp) appConfig.canEnableHttpProxy() else appConfig.canEnableSocks5Proxy()
            if (!canEnable) {
                showToastUiCentered(
                    this,
                    getString(R.string.settings_lock_down_proxy_desc),
                    Toast.LENGTH_SHORT,
                )
                return
            }
        }

        saveInProgress = true
        updateDirtyState()

        val candidate = buildEndpointEntity(form, activate = false)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // For existing (potentially active) profiles, sync per-profile allApps before saving
                // so notifyCustomProxyUpdated reads the updated allApps flag.
                if (candidate.id > 0) {
                    appConfig.setAllAppsForProxyProfile(proxyModeValue, candidate.id, currentAllApps)
                }
                val savedDraft = appConfig.saveCustomProxyEndpoint(candidate, activate = false)
                if (candidate.id <= 0) {
                    appConfig.setAllAppsForProxyProfile(proxyModeValue, savedDraft.id, currentAllApps)
                }
                val profilePid = ProxyManager.customProxyId(proxyModeValue, savedDraft.id)
                ProxyManager.updateProxyNameForProxyId(profilePid, savedDraft.proxyName)

                val finalSaved =
                    if (activate) {
                        appConfig.activateCustomProxyEndpoint(savedDraft)
                    } else {
                        savedDraft
                    }

                ProxyManager.ensureLoaded()
                val appCount = ProxyManager.getAppCountForProxy(profilePid)
                val shouldOpenApps =
                    openAppsAfterSave || (activate && !currentAllApps && appCount == 0)

                logEvent(
                    if (isHttp) "Custom HTTP Proxy saved" else "Custom SOCKS5 Proxy saved",
                    "id=${finalSaved.id}, name=${finalSaved.proxyName}, activate=$activate",
                )

                withContext(Dispatchers.Main) {
                    saveInProgress = false
                    if (isFinishing || isDestroyed) return@withContext

                    endpointId = finalSaved.id
                    loadedEndpoint = finalSaved
                    preservedHttpScheme = form.scheme
                    baselineName = form.baselineNameInput
                    baselineHost = form.host
                    baselinePort = form.port.toString()
                    baselineUser = form.userName
                    baselinePass = form.password
                    baselineFwdrPkg = currentFwdrPkg
                    baselineAllApps = currentAllApps
                    currentAppCount = appCount
                    if (activate) {
                        isCurrentlyActive = true
                    }

                    updateTitleAndButtons()
                    updateRoutingUi()
                    updateStatusBannerUi()
                    updateDirtyState()

                    if (shouldOpenApps) {
                        openAppsPicker(profilePid, CustomProxyHelper.displayTitle(finalSaved))
                    } else {
                        showToastUiCentered(
                            this@CustomProxyEditorActivity,
                            getString(R.string.proxy_saved_toast),
                            Toast.LENGTH_SHORT,
                        )
                        finish()
                    }
                }
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "failed saving proxy profile: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    saveInProgress = false
                    if (!isFinishing && !isDestroyed) {
                        updateDirtyState()
                        showToastUiCentered(
                            this@CustomProxyEditorActivity,
                            getString(R.string.blocklist_update_check_failure),
                            Toast.LENGTH_SHORT,
                        )
                    }
                }
            }
        }
    }

    private fun onSelectAppsClicked() {
        if (currentAllApps) return
        if (endpointId > 0) {
            val profilePid = ProxyManager.customProxyId(proxyModeValue, endpointId)
            val title =
                loadedEndpoint?.let { CustomProxyHelper.displayTitle(it) }
                    ?: b.nameEdit.text?.toString()?.trim().orEmpty()
            openAppsPicker(profilePid, title.ifBlank { getString(R.string.lbl_socks5) })
        } else {
            saveProfile(activate = false, openAppsAfterSave = true)
        }
    }

    private fun openAppsPicker(profilePid: String, proxyTitle: String) {
        startActivity(WgIncludeAppsActivity.newIntent(this, profilePid, proxyTitle))
    }

    private fun onLoopbackToggled(checked: Boolean) {
        if (persistentState.excludeAppsInProxy == !checked) return
        persistentState.excludeAppsInProxy = !checked
        logEvent(
            "loopback proxy forwarder apps toggled",
            "excludeAppsInProxy=${!checked}, mode=$proxyModeValue",
        )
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
        lifecycleScope.launch(Dispatchers.IO) {
            rdb.refresh(RefreshDatabase.ACTION_REFRESH_FORCE)
            val none = getString(R.string.settings_app_list_default_app)
            val names =
                listOf(none) + FirewallManager.getAllAppNamesSortedByVpnPermission(this@CustomProxyEditorActivity)
            val currentName = resolveForwarderAppName(currentFwdrPkg) ?: none
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                showForwarderDialog(names, names.indexOf(currentName).coerceAtLeast(0))
            }
        }
    }

    private fun showForwarderDialog(names: List<String>, checked: Int) {
        val dialog =
            MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
                .setTitle(R.string.socks5_forwarder_title)
                .setSingleChoiceItems(names.toTypedArray(), checked) { d, which ->
                    d.dismiss()
                    if (which != checked) {
                        onForwarderPicked(names[which], isNone = which == 0)
                    }
                }
                .setNegativeButton(R.string.lbl_cancel, null)
                .create()
        dialog.show()
        UIUtils.capDialogWidth(dialog)
    }

    private fun onForwarderPicked(appName: String, isNone: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            val pkg = if (isNone) "" else FirewallManager.getPackageNameByAppName(appName).orEmpty()
            val display = if (isNone) null else appName
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                currentFwdrPkg = pkg
                updateForwarderUi(display)
                updateDirtyState()
            }
        }
    }

    private suspend fun resolveForwarderAppName(pkg: String?): String? {
        return pkg
            ?.takeUnless { it.isBlank() || it == getString(R.string.settings_app_list_default_app) }
            ?.let { FirewallManager.getAppInfoByPackage(it)?.appName ?: it }
    }

    private fun confirmDelete() {
        val ep = loadedEndpoint ?: return
        val title = CustomProxyHelper.displayTitle(ep)
        val msgRes =
            if (isCurrentlyActive) R.string.proxy_editor_delete_msg_active
            else R.string.proxy_editor_delete_msg
        val dialog =
            MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
                .setTitle(getString(R.string.wg_ssid_delete_confirmation, title))
                .setMessage(msgRes)
                .setPositiveButton(R.string.lbl_delete) { _, _ -> deleteProfile(ep) }
                .setNegativeButton(R.string.lbl_cancel, null)
                .create()
        dialog.show()
        UIUtils.capDialogWidth(dialog)
    }

    private fun deleteProfile(ep: ProxyEndpoint) {
        if (saveInProgress) return
        saveInProgress = true
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                appConfig.deleteCustomProxyEndpoint(ep)
                logEvent(
                    if (isHttp) "Custom HTTP Proxy deleted" else "Custom SOCKS5 Proxy deleted",
                    "id=${ep.id}, name=${ep.proxyName}",
                )
                withContext(Dispatchers.Main) {
                    saveInProgress = false
                    if (isFinishing || isDestroyed) return@withContext
                    showToastUiCentered(
                        this@CustomProxyEditorActivity,
                        getString(R.string.hsf_proxy_chip_removed_toast),
                        Toast.LENGTH_SHORT,
                    )
                    finish()
                }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    saveInProgress = false
                }
            }
        }
    }

    private fun showDiscardDialog() {
        val dialog =
            MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
                .setTitle(R.string.socks5_discard_title)
                .setPositiveButton(R.string.notif_dialog_pause_dialog_negative) { _, _ ->
                    discardCallback.isEnabled = false
                    finish()
                }
                .setNegativeButton(R.string.lbl_cancel, null)
                .create()
        dialog.show()
        UIUtils.capDialogWidth(dialog)
    }

    private fun copyCurrentEndpoint() {
        val ep = loadedEndpoint ?: return
        val text = CustomProxyHelper.displayEndpoint(ep)
        if (text.isBlank()) return
        val copied = UIUtils.clipboardCopy(this, text, CustomProxyHelper.displayTitle(ep))
        showToastUiCentered(
            this,
            getString(if (copied) R.string.copied_clipboard else R.string.copy_failed_toast),
            Toast.LENGTH_SHORT,
        )
    }

    private fun startStatsPollingIfActive() {
        statsJob?.cancel()
        if (!isCurrentlyActive) return
        statsJob =
            lifecycleScope.launch(Dispatchers.IO) {
                while (true) {
                    try {
                        pollActiveStatus()
                    } catch (e: Exception) {
                        Logger.w(LOG_TAG_PROXY, "editor status poll err: ${e.message}")
                    }
                    delay(STATS_POLL_MS.milliseconds)
                }
            }
    }

    private suspend fun pollActiveStatus() {
        if (!isCurrentlyActive) return
        if (!VpnController.hasTunnel()) {
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                val neutral = fetchColor(this@CustomProxyEditorActivity, R.attr.chipTextNeutral)
                applyStatusCardColors(neutral)
                b.editorStatusText.text = getString(R.string.settings_socks5_vpn_disabled_error)
            }
            return
        }
        val statusPair = VpnController.getProxyStatusById(firestackProxyId)
        val stats = VpnController.getProxyStats(firestackProxyId)
        val ps = UIUtils.ProxyStatus.entries.find { it.id == statusPair.first }
        val text = formatStatusText(ps, stats, statusPair.second)
        val attr = strokeColorAttr(ps, stats)
        withContext(Dispatchers.Main) {
            if (isFinishing || isDestroyed) return@withContext
            val color = fetchColor(this@CustomProxyEditorActivity, attr)
            applyStatusCardColors(color)
            b.editorStatusText.text = text
        }
    }

    private fun applyStatusCardColors(color: Int) {
        val strokePx =
            TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    1.5f,
                    resources.displayMetrics,
                )
                .toInt()
                .coerceAtLeast(1)
        b.editorStatusCard.strokeWidth = strokePx
        b.editorStatusCard.strokeColor = color
        b.editorStatusDot.backgroundTintList = ColorStateList.valueOf(color)
    }

    private fun formatStatusText(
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
        val base =
            getString(UIUtils.getProxyStatusStringRes(status.id)).replaceFirstChar(Char::titlecase)
        val since = stats?.since ?: 0L
        val upMs = System.currentTimeMillis() - since
        if (since <= 0L || upMs < 0L) return base
        val uptime = DateUtils.formatElapsedTime(upMs / DateUtils.SECOND_IN_MILLIS)
        return getString(R.string.socks5_uptime, base, uptime)
    }

    private fun strokeColorAttr(status: UIUtils.ProxyStatus?, stats: RouterStats?): Int {
        val now = System.currentTimeMillis()
        val lastOk = stats?.lastOK ?: 0L
        val since = stats?.since ?: 0L
        val isFailing = now - since > WG_UPTIME_THRESHOLD && lastOk == 0L
        return when (status) {
            UIUtils.ProxyStatus.TOK -> if (isFailing) R.attr.chipTextNeutral else R.attr.accentGood
            UIUtils.ProxyStatus.TUP,
            UIUtils.ProxyStatus.TZZ,
            UIUtils.ProxyStatus.TPU,
            null -> R.attr.chipTextNeutral
            else -> R.attr.accentBad
        }
    }

    private fun logEvent(msg: String, details: String) {
        eventLogger.log(EventType.PROXY_SWITCH, Severity.LOW, msg, EventSource.UI, true, details)
    }
}
