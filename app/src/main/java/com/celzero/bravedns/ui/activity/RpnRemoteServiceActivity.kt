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
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.celzero.bravedns.R
import com.celzero.bravedns.database.CountryConfig
import com.celzero.bravedns.database.RemoteServiceLogRepository
import com.celzero.bravedns.databinding.ActivityRpnRemoteServiceBinding
import com.celzero.bravedns.databinding.ItemRpnRemoteServiceServerBinding
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.net.go.RemoteServiceStartResult
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.rpnproxy.RpnProxyManager.AUTO_SERVER_ID
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.ui.bottomsheet.RpnRemoteServiceAuthBottomSheet
import com.celzero.bravedns.ui.bottomsheet.RpnRemoteServiceSettingsBottomSheet
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import com.celzero.bravedns.util.restoreFrost
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import kotlin.time.Duration.Companion.milliseconds

class RpnRemoteServiceActivity : BaseActivity() {

    private lateinit var b: ActivityRpnRemoteServiceBinding
    private val persistentState by inject<PersistentState>()
    private val remoteServiceLogRepository by inject<RemoteServiceLogRepository>()

    private lateinit var serverAdapter: ServerAdapter

    private var servers: List<CountryConfig> = emptyList()
    private val selectedKeys = linkedSetOf(AUTO_SERVER_ID)
    private var selectionInitialized = false

    private val runningByServer =
        linkedMapOf<String, MutableMap<GoVpnAdapter.RemoteServiceType, Int?>>()
    private val addressesByServer =
        linkedMapOf<String, MutableMap<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>>()
    private val failedByServer = linkedMapOf<String, MutableSet<GoVpnAdapter.RemoteServiceType>>()
    private val transitioningServers = linkedSetOf<String>()
    private val stoppingServers = linkedSetOf<String>()

    private var hasTunnel = true
    private var isRpnActive = true
    private var isStoppingAll = false
    private var lanIp = ""
    private var statusPollJob: Job? = null
    private var probeJob: Job? = null

    companion object {
        private const val TAG = "RpnRemoteSvcAct"
        private const val STATUS_POLL_INTERVAL_MS = 1_500L
        private const val STATE_SELECTED_KEYS = "state_selected_keys"
        private const val STATE_SELECTION_INITIALIZED = "state_selection_initialized"

        private val SERVICE_TYPES = listOf(
            GoVpnAdapter.RemoteServiceType.SOCKS5,
            GoVpnAdapter.RemoteServiceType.HTTP
        )
    }

    private fun Context.isDarkThemeOn(): Boolean =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES

    override fun onCreate(savedInstanceState: Bundle?) {
        theme.applyStyle(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme), true)
        super.onCreate(savedInstanceState)
        b = ActivityRpnRemoteServiceBinding.inflate(layoutInflater)
        setContentView(b.root)
        applyEdgeToEdgeInsets()

        handleFrostEffectIfNeeded(persistentState.theme)
        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars =
                Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }

        if (savedInstanceState != null) {
            selectionInitialized = savedInstanceState.getBoolean(STATE_SELECTION_INITIALIZED, false)
            savedInstanceState.getStringArrayList(STATE_SELECTED_KEYS)?.let { restored ->
                selectedKeys.clear()
                selectedKeys.addAll(restored.map { RemoteServiceConfig.normalizeServerKey(it) })
            }
        }

        setupViews()
        observeLogs()
        listenForSheetResults()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_SELECTION_INITIALIZED, selectionInitialized)
        outState.putStringArrayList(STATE_SELECTED_KEYS, ArrayList(selectedKeys))
    }

    override fun onResume() {
        super.onResume()
        val themeId = Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme)
        restoreFrost(themeId)
        probe()
    }

    override fun onStop() {
        stopPolling()
        probeJob?.cancel()
        probeJob = null
        super.onStop()
    }

    override fun onDestroy() {
        stopPolling()
        probeJob?.cancel()
        probeJob = null
        super.onDestroy()
    }

    private fun applyEdgeToEdgeInsets() {
        val rootLeft = b.rmtRoot.paddingLeft
        val rootRight = b.rmtRoot.paddingRight
        val topBarTop = b.rmtTopBar.paddingTop
        val scrollBottom = b.rmtScroll.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(b.rmtRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            b.rmtRoot.updatePadding(left = rootLeft + bars.left, right = rootRight + bars.right)
            b.rmtTopBar.updatePadding(top = topBarTop + bars.top)
            b.rmtScroll.updatePadding(bottom = scrollBottom + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(b.rmtRoot)
    }

    private fun setupViews() {
        serverAdapter = ServerAdapter()
        b.rmtServersRecycler.layoutManager = LinearLayoutManager(this)
        b.rmtServersRecycler.itemAnimator = null
        b.rmtServersRecycler.adapter = serverAdapter

        b.rmtBack.setOnClickListener { finish() }
        b.rmtLogsBtn.setOnClickListener {
            startActivity(Intent(this, RemoteServiceLogsActivity::class.java))
        }
        b.rmtInfo.setOnClickListener { showInfoDialog() }
        b.rmtGlobalAuth.setOnClickListener { onGlobalAuthClicked() }
        b.rmtPrimaryCta.setOnClickListener { onPrimaryCtaClicked() }
        b.rmtServersAction.setOnClickListener { onSectionActionClicked() }
    }

    private fun observeLogs() {
        remoteServiceLogRepository.activeCount().observe(this) { activeCount ->
            val show = activeCount > 0
            b.rmtLogsBadge.isVisible = show
            if (show) {
                b.rmtLogsBadge.text = activeCount.toString()
            }
        }
    }

    private fun listenForSheetResults() {
        supportFragmentManager.setFragmentResultListener(
            RpnRemoteServiceSettingsBottomSheet.RESULT_KEY,
            this
        ) { _, _ -> render() }

        supportFragmentManager.setFragmentResultListener(
            RpnRemoteServiceAuthBottomSheet.RESULT_KEY,
            this
        ) { _, _ -> render() }
    }

    private fun probe() {
        probeJob?.cancel()
        probeJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val tunnel = VpnController.hasTunnel()
                val rpnActive = RpnProxyManager.isRpnActive()
                val loadedServers = loadDisplayServers()
                val activeMap = if (tunnel) {
                    VpnController.getActiveRemoteServices()
                } else {
                    emptyMap()
                }
                val lan = VpnController.getRemoteServiceLanIp().orEmpty()
                ProbeSnapshot(tunnel, rpnActive, loadedServers, activeMap, lan)
            }
            if (isFinishing || isDestroyed) return@launch

            hasTunnel = result.hasTunnel
            isRpnActive = result.isRpnActive
            servers = result.servers
            lanIp = result.lanIp

            runningByServer.clear()
            addressesByServer.clear()
            failedByServer.clear()

            result.activeServices.forEach { (key, pair) ->
                val normKey = RemoteServiceConfig.normalizeServerKey(key.serverKey)
                runningByServer.getOrPut(normKey) { linkedMapOf() }[key.type] = pair.first
                addressesByServer.getOrPut(normKey) { linkedMapOf() }[key.type] = pair.second
            }

            val validKeys = servers.map { serverKeyOf(it) }.toSet()
            selectedKeys.retainAll(validKeys)
            val activeKeys = runningByServer.keys.filter { it in validKeys }
            if (activeKeys.isNotEmpty()) {
                selectedKeys.clear()
                selectedKeys.addAll(activeKeys)
                selectionInitialized = true
            } else if (!selectionInitialized) {
                selectedKeys.clear()
                if (AUTO_SERVER_ID in validKeys) {
                    selectedKeys.add(AUTO_SERVER_ID)
                }
                selectionInitialized = true
            }

            Logger.v(
                LOG_TAG_UI,
                "$TAG: probed tunnel=$hasTunnel, rpn=$isRpnActive, servers=${servers.size}, active=${result.activeServices.keys}, lan=$lanIp"
            )
            render()
            if (hasAnyRunning() || !hasTunnel || !isRpnActive || lanIp.isBlank()) {
                pollStatus()
            } else {
                stopPolling()
            }
        }
    }

    private suspend fun loadDisplayServers(): List<CountryConfig> {
        val auto = RpnProxyManager.getAutoServer() ?: syntheticAutoServer()
        val added = RpnProxyManager.getEnabledConfigs()
            .asSequence()
            .filter { it.isActive && !RemoteServiceConfig.isAutoServerKey(it.key) }
            .distinctBy { RemoteServiceConfig.normalizeServerKey(it.key) }
            .sortedBy { it.countryName }
            .take(RpnProxyManager.MAX_WIN_SERVERS)
            .toList()
        return listOf(auto) + added
    }

    private fun syntheticAutoServer(): CountryConfig {
        return CountryConfig(
            id = AUTO_SERVER_ID,
            cc = AUTO_SERVER_ID,
            name = AUTO_SERVER_ID,
            address = AUTO_SERVER_ID,
            city = AUTO_SERVER_ID,
            key = AUTO_SERVER_ID,
            isActive = true,
            isEnabled = true
        )
    }

    private fun serverKeyOf(config: CountryConfig): String =
        RemoteServiceConfig.normalizeServerKey(config.key.ifBlank { config.id })

    private fun serverTitleOf(config: CountryConfig): String {
        val key = serverKeyOf(config)
        return if (RemoteServiceConfig.isAutoServerKey(key)) {
            getString(R.string.server_settings_config_mode_auto)
        } else {
            config.countryName.ifBlank { config.name.ifBlank { key } }
        }
    }

    private fun isServerRunning(serverKey: String): Boolean =
        runningByServer[serverKey]?.isNotEmpty() == true

    private fun hasAnyRunning(): Boolean =
        runningByServer.values.any { it.isNotEmpty() }

    private fun totalRunningServers(): Int =
        runningByServer.values.count { it.isNotEmpty() }

    private fun onPrimaryCtaClicked() {
        if (isStoppingAll || transitioningServers.isNotEmpty()) return
        if (hasAnyRunning()) {
            stopAllServices()
            return
        }
        if (!hasTunnel || !isRpnActive) return
        if (lanIp.isBlank()) {
            showToast(getString(R.string.rpn_remote_service_no_wifi))
            return
        }
        val targets = servers.filter { serverKeyOf(it) in selectedKeys }
        if (targets.isEmpty()) {
            showToast(getString(R.string.rpn_remote_service_select_prompt))
            return
        }
        startServers(targets)
    }

    private fun onSectionActionClicked() {
        if (!hasTunnel || !isRpnActive || isStoppingAll || transitioningServers.isNotEmpty()) return
        if (hasAnyRunning() || servers.size <= 1) return
        val allKeys = servers.map { serverKeyOf(it) }
        val allSelected = allKeys.all { it in selectedKeys }
        selectedKeys.clear()
        if (allSelected) {
            selectedKeys.add(AUTO_SERVER_ID)
        } else {
            selectedKeys.addAll(allKeys)
        }
        selectionInitialized = true
        render()
    }

    private fun onGlobalAuthClicked() {
        if (!hasTunnel || !isRpnActive || isStoppingAll || transitioningServers.isNotEmpty()) return
        if (hasAnyRunning()) {
            showToast(getString(R.string.rpn_remote_service_settings_locked_hint))
            return
        }
        if (supportFragmentManager.findFragmentByTag(RpnRemoteServiceAuthBottomSheet.TAG) != null) return
        RpnRemoteServiceAuthBottomSheet.newInstance()
            .show(supportFragmentManager, RpnRemoteServiceAuthBottomSheet.TAG)
    }

    private fun onPortsClicked(config: CountryConfig) {
        val key = serverKeyOf(config)
        if (!hasTunnel || !isRpnActive || isStoppingAll || key in transitioningServers) return
        if (isServerRunning(key)) {
            showToast(getString(R.string.rpn_remote_service_settings_locked_hint))
            return
        }
        if (supportFragmentManager.findFragmentByTag(RpnRemoteServiceSettingsBottomSheet.TAG) != null) return
        RpnRemoteServiceSettingsBottomSheet.newInstance(
            serverKey = key,
            serverTitle = serverTitleOf(config)
        ).show(supportFragmentManager, RpnRemoteServiceSettingsBottomSheet.TAG)
    }

    private fun onServerRowClicked(config: CountryConfig) {
        val key = serverKeyOf(config)
        if (isStoppingAll || transitioningServers.isNotEmpty()) return

        if (hasAnyRunning()) {
            if (isServerRunning(key)) {
                stopServer(key)
            } else {
                if (!hasTunnel || !isRpnActive) return
                if (lanIp.isBlank()) {
                    showToast(getString(R.string.rpn_remote_service_no_wifi))
                    return
                }
                selectedKeys.add(key)
                selectionInitialized = true
                startServers(listOf(config))
            }
            return
        }

        if (!selectedKeys.remove(key)) {
            selectedKeys.add(key)
        }
        selectionInitialized = true
        render()
    }

    private fun startServers(targets: List<CountryConfig>) {
        if (targets.isEmpty()) return

        val resolvedByServer =
            linkedMapOf<String, Map<GoVpnAdapter.RemoteServiceType, RemoteServiceConfig>>()
        for (config in targets) {
            val serverKey = serverKeyOf(config)
            val perServer = linkedMapOf<GoVpnAdapter.RemoteServiceType, RemoteServiceConfig>()
            for (type in SERVICE_TYPES) {
                val cfg = persistentState.buildRemoteServiceConfig(serverKey, type)
                if (cfg == null) {
                    Logger.w(LOG_TAG_UI, "$TAG: invalid persisted config for $serverKey/$type")
                    showToast(getString(R.string.rpn_remote_service_failed))
                    return
                }
                perServer[type] = cfg
            }
            val socks = perServer.getValue(GoVpnAdapter.RemoteServiceType.SOCKS5)
            val http = perServer.getValue(GoVpnAdapter.RemoteServiceType.HTTP)
            if (RemoteServiceConfig.hasPortConflict(socks.port, http.port)) {
                showToast(getString(R.string.rpn_remote_service_error_same_port))
                return
            }
            resolvedByServer[serverKey] = perServer
        }

        val targetKeys = resolvedByServer.keys.toList()
        transitioningServers.addAll(targetKeys)
        stoppingServers.removeAll(targetKeys.toSet())
        render()

        lifecycleScope.launch {
            try {
                val conflictMessage = withContext(Dispatchers.IO) {
                    val runningPorts = linkedMapOf<GoVpnAdapter.RemoteServiceKey, Int>()
                    VpnController.getActiveRemoteServices().forEach { (k, pair) ->
                        val bound = pair.second.port.toIntOrNull()
                        if (bound != null && bound in RemoteServiceConfig.MIN_PORT..RemoteServiceConfig.MAX_PORT) {
                            runningPorts[k] = bound
                        }
                    }
                    val enabledKeys = RpnProxyManager.getEnabledConfigs()
                        .map { RemoteServiceConfig.normalizeServerKey(it.key) }
                        .toSet()
                    val activeServerKeys = enabledKeys + RemoteServiceConfig.AUTO_KEY + targetKeys
                    val configured = persistentState.getAllRemoteServicePorts()
                        .filterKeys { it in activeServerKeys }

                    for ((serverKey, perServer) in resolvedByServer) {
                        for (type in SERVICE_TYPES) {
                            val port = perServer.getValue(type).port
                            val conflict = RemoteServiceConfig.findPortConflict(
                                targetServerKey = serverKey,
                                targetType = type,
                                port = port,
                                configuredPorts = configured,
                                runningPorts = runningPorts
                            )
                            if (conflict != null) {
                                val conflictTitle = resolveServerTitle(conflict.serverKey)
                                val typeLabel = getString(
                                    if (conflict.type == GoVpnAdapter.RemoteServiceType.SOCKS5) {
                                        R.string.lbl_socks5
                                    } else {
                                        R.string.lbl_http
                                    }
                                )
                                return@withContext getString(
                                    R.string.two_argument_colon,
                                    getString(R.string.settings_http_proxy_error_text2),
                                    getString(R.string.two_argument_parenthesis, conflictTitle, typeLabel)
                                )
                            }
                        }
                    }
                    null
                }

                if (isFinishing || isDestroyed) return@launch
                if (conflictMessage != null) {
                    showToast(conflictMessage)
                    return@launch
                }

                targetKeys.forEach { failedByServer.remove(it) }

                val startedByTarget =
                    linkedMapOf<String, LinkedHashMap<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>>()
                val failedByTarget = linkedMapOf<String, LinkedHashSet<GoVpnAdapter.RemoteServiceType>>()
                var globalAbort: RemoteServiceStartResult? = null
                var sawServerUnavailable = false
                var verifiedLan = ""

                for ((serverKey, perServer) in resolvedByServer) {
                    val startedMap = linkedMapOf<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>()
                    val failedSet = linkedSetOf<GoVpnAdapter.RemoteServiceType>()
                    var unavailable = false

                    for (type in SERVICE_TYPES) {
                        val res = withContext(Dispatchers.IO) {
                            VpnController.startRemoteService(type, perServer.getValue(type), serverKey)
                        }
                        when (res) {
                            is RemoteServiceStartResult.Started -> {
                                startedMap[type] = res.info
                                if (res.lanIp.isNotEmpty()) verifiedLan = res.lanIp
                            }
                            RemoteServiceStartResult.Failed -> failedSet.add(type)
                            RemoteServiceStartResult.ServerUnavailable -> {
                                unavailable = true
                                sawServerUnavailable = true
                                break
                            }
                            RemoteServiceStartResult.NoTunnel,
                            RemoteServiceStartResult.RpnInactive,
                            RemoteServiceStartResult.NoWifi -> {
                                globalAbort = res
                                break
                            }
                        }
                    }

                    if (globalAbort != null) break

                    if (unavailable) {
                        withContext(Dispatchers.IO) { VpnController.stopRemoteServicesForServer(serverKey) }
                        failedByTarget[serverKey] = linkedSetOf<GoVpnAdapter.RemoteServiceType>().apply {
                            addAll(SERVICE_TYPES)
                        }
                    } else {
                        if (startedMap.isNotEmpty()) {
                            startedByTarget[serverKey] = startedMap
                        }
                        if (failedSet.isNotEmpty()) {
                            failedByTarget[serverKey] = failedSet
                        }
                    }
                }

                if (globalAbort != null) {
                    withContext(Dispatchers.IO) { VpnController.stopAllRemoteServices() }
                }

                if (isFinishing || isDestroyed) return@launch
                transitioningServers.removeAll(targetKeys.toSet())

                if (globalAbort != null) {
                    applyGlobalAbortResult(globalAbort)
                } else {
                    hasTunnel = true
                    isRpnActive = true
                    if (verifiedLan.isNotEmpty()) {
                        lanIp = verifiedLan
                    }
                    for (serverKey in targetKeys) {
                        val startedMap = startedByTarget[serverKey].orEmpty()
                        if (startedMap.isNotEmpty()) {
                            val runMap = runningByServer.getOrPut(serverKey) { linkedMapOf() }
                            runMap.clear()
                            val addrMap = addressesByServer.getOrPut(serverKey) { linkedMapOf() }
                            addrMap.clear()
                            startedMap.forEach { (type, info) ->
                                runMap[type] = null
                                addrMap[type] = info
                            }
                        } else {
                            runningByServer.remove(serverKey)
                            addressesByServer.remove(serverKey)
                        }

                        val failedSet = failedByTarget[serverKey].orEmpty()
                        if (failedSet.isNotEmpty()) {
                            failedByServer[serverKey] = failedSet.toMutableSet()
                            Logger.w(
                                LOG_TAG_UI,
                                "$TAG: startRemoteService failed for $serverKey/$failedSet"
                            )
                        } else {
                            failedByServer.remove(serverKey)
                        }
                    }

                    when {
                        sawServerUnavailable -> showToast(getString(R.string.rpn_remote_service_not_ok))
                        failedByTarget.isNotEmpty() -> showToast(getString(R.string.rpn_remote_service_failed))
                    }
                }
            } finally {
                transitioningServers.removeAll(targetKeys.toSet())
                if (!isFinishing && !isDestroyed) {
                    render()
                    if (
                        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                        (hasAnyRunning() || !hasTunnel || !isRpnActive || lanIp.isBlank())
                    ) {
                        pollStatus()
                    } else {
                        stopPolling()
                    }
                }
            }
        }
    }

    private fun stopServer(serverKey: String) {
        transitioningServers.add(serverKey)
        stoppingServers.add(serverKey)
        render()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { VpnController.stopRemoteServicesForServer(serverKey) }
                if (isFinishing || isDestroyed) return@launch
                runningByServer.remove(serverKey)
                addressesByServer.remove(serverKey)
                failedByServer.remove(serverKey)
                if (hasAnyRunning()) {
                    selectedKeys.remove(serverKey)
                } else {
                    selectedKeys.clear()
                    selectedKeys.add(serverKey)
                    stopPolling()
                }
            } finally {
                transitioningServers.remove(serverKey)
                stoppingServers.remove(serverKey)
                if (!isFinishing && !isDestroyed) {
                    render()
                }
            }
        }
    }

    private fun stopAllServices() {
        if (isStoppingAll || !hasAnyRunning()) return
        val lastRunning = runningByServer.keys.toList()
        isStoppingAll = true
        render()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { VpnController.stopAllRemoteServices() }
            if (isFinishing || isDestroyed) return@launch
            isStoppingAll = false
            transitioningServers.clear()
            stoppingServers.clear()
            runningByServer.clear()
            addressesByServer.clear()
            failedByServer.clear()
            if (lastRunning.isNotEmpty()) {
                val validKeys = servers.map { serverKeyOf(it) }.toSet()
                val retained = lastRunning.filter { it in validKeys }
                if (retained.isNotEmpty()) {
                    selectedKeys.clear()
                    selectedKeys.addAll(retained)
                }
            }
            stopPolling()
            render()
        }
    }

    private fun applyGlobalAbortResult(res: RemoteServiceStartResult) {
        runningByServer.clear()
        addressesByServer.clear()
        failedByServer.clear()
        when (res) {
            RemoteServiceStartResult.NoTunnel -> {
                hasTunnel = false
                showToast(getString(R.string.settings_socks5_vpn_disabled_error))
            }
            RemoteServiceStartResult.RpnInactive -> {
                isRpnActive = false
                showToast(getString(R.string.rpn_remote_service_no_rpn))
            }
            RemoteServiceStartResult.NoWifi -> {
                lanIp = ""
                showToast(getString(R.string.rpn_remote_service_no_wifi))
            }
            is RemoteServiceStartResult.Started,
            RemoteServiceStartResult.ServerUnavailable,
            RemoteServiceStartResult.Failed -> Unit
        }
    }

    private fun pollStatus() {
        stopPolling()
        statusPollJob = lifecycleScope.launch {
            while (
                isActive &&
                !isFinishing &&
                !isDestroyed &&
                !isStoppingAll &&
                (hasAnyRunning() || !hasTunnel || !isRpnActive || lanIp.isBlank())
            ) {
                if (transitioningServers.isEmpty() && !isStoppingAll) {
                    val snapshot = withContext(Dispatchers.IO) {
                        val tunnel = VpnController.hasTunnel()
                        val rpn = RpnProxyManager.isRpnActive()
                        val ip = VpnController.getRemoteServiceLanIp().orEmpty()
                        val live = if (tunnel) VpnController.getActiveRemoteServices() else emptyMap()
                        PollSnapshot(ip, live, tunnel, rpn)
                    }
                    if (
                        isFinishing ||
                        isDestroyed ||
                        !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                    ) {
                        return@launch
                    }
                    if (!isStoppingAll && transitioningServers.isEmpty()) {
                        lanIp = snapshot.lanIp
                        hasTunnel = snapshot.hasTunnel
                        isRpnActive = snapshot.isRpnActive

                        runningByServer.clear()
                        addressesByServer.clear()
                        snapshot.activeServices.forEach { (key, pair) ->
                            val normKey = RemoteServiceConfig.normalizeServerKey(key.serverKey)
                            runningByServer.getOrPut(normKey) { linkedMapOf() }[key.type] = pair.first
                            addressesByServer.getOrPut(normKey) { linkedMapOf() }[key.type] = pair.second
                        }
                        if (!hasAnyRunning()) {
                            if (!hasTunnel || !isRpnActive) {
                                failedByServer.clear()
                            }
                            if (selectedKeys.isEmpty()) selectedKeys.add(AUTO_SERVER_ID)
                        }
                        render()
                        if (!hasAnyRunning() && hasTunnel && isRpnActive && lanIp.isNotBlank()) {
                            stopPolling()
                            return@launch
                        }
                    }
                }
                delay(STATUS_POLL_INTERVAL_MS.milliseconds)
            }
        }
    }

    private fun stopPolling() {
        statusPollJob?.cancel()
        statusPollJob = null
    }

    private fun render() {
        val totalCount = servers.size.coerceAtLeast(1)
        val addedCount = servers.count { !RemoteServiceConfig.isAutoServerKey(serverKeyOf(it)) }
        val anyRunning = hasAnyRunning()
        val anyTransitioning = isStoppingAll || transitioningServers.isNotEmpty()

        b.rmtProgress.isVisible = anyTransitioning

        renderHero(
            totalServers = totalCount,
            anyRunning = anyRunning,
            anyTransitioning = anyTransitioning
        )
        renderSectionHeader(totalCount, anyRunning, anyTransitioning)
        renderGlobalAuthCard(anyRunning, anyTransitioning)

        b.rmtAutoOnlyHint.isVisible = addedCount == 0
        serverAdapter.submitItems(servers)
    }

    private fun renderHero(
        totalServers: Int,
        anyRunning: Boolean,
        anyTransitioning: Boolean
    ) {
        val ready = hasTunnel && isRpnActive
        val hasRealWifi = RemoteServiceConfig.hasRealWifiIp(lanIp)
        val canStartOnNetwork = lanIp.isNotBlank()
        val runningServers = totalRunningServers()
        val selectedCount = servers.count { serverKeyOf(it) in selectedKeys }
        val isStoppingOnly = isStoppingAll || (stoppingServers.isNotEmpty() && stoppingServers.size == transitioningServers.size)

        val selectionSummary = if (selectedCount > 0) {
            resources.getQuantityString(
                R.plurals.rpn_remote_service_selected_count,
                selectedCount,
                selectedCount
            )
        } else {
            getString(R.string.rpn_remote_service_select_prompt)
        }

        val dotRes: Int
        when {
            !hasTunnel && !anyRunning -> {
                dotRes = R.drawable.dot_red
                b.rmtHeroStatusText.text = getString(R.string.rpn_remote_service_hero_stopped)
                b.rmtHeroHeadline.text = getString(R.string.settings_socks5_vpn_disabled_error)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_no_tunnel_hint)
            }
            !isRpnActive && !anyRunning -> {
                dotRes = R.drawable.dot_red
                b.rmtHeroStatusText.text = getString(R.string.rpn_remote_service_hero_stopped)
                b.rmtHeroHeadline.text = getString(R.string.rpn_remote_service_no_rpn)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_no_rpn_hint)
            }
            anyTransitioning && isStoppingOnly -> {
                dotRes = R.drawable.dot_yellow
                b.rmtHeroStatusText.text = getString(R.string.rpn_remote_service_hero_stopping)
                b.rmtHeroHeadline.text = selectionSummary
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_hero_listening_hint)
            }
            anyTransitioning -> {
                dotRes = R.drawable.dot_yellow
                b.rmtHeroStatusText.text = getString(R.string.rpn_remote_service_hero_starting)
                b.rmtHeroHeadline.text = selectionSummary
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_hero_idle_hint)
            }
            anyRunning -> {
                dotRes = R.drawable.dot_green
                b.rmtHeroStatusText.text = getString(R.string.rpn_remote_service_hero_listening)
                b.rmtHeroHeadline.text = getString(
                    R.string.rpn_remote_service_sharing_count,
                    runningServers,
                    totalServers
                )
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_hero_listening_hint)
            }
            else -> {
                dotRes = R.drawable.dot_yellow
                b.rmtHeroStatusText.text = getString(R.string.rpn_remote_service_hero_stopped)
                b.rmtHeroHeadline.text = selectionSummary
                b.rmtHeroHint.text = getString(
                    if (hasRealWifi) {
                        R.string.rpn_remote_service_hero_idle_hint
                    } else {
                        R.string.rpn_remote_service_no_wifi_hint
                    }
                )
            }
        }
        b.rmtHeroDot.setBackgroundResource(dotRes)
        b.rmtHeroStatusChip.setBackgroundResource(
            if (anyRunning) R.drawable.bg_vpn_server_chip_positive else R.drawable.bg_tonal_surface
        )
        b.rmtHeroStatusText.setTextColor(
            resolveAttrColor(
                when {
                    !hasTunnel || !isRpnActive -> R.attr.accentBad
                    anyRunning -> R.attr.chipTextPositive
                    else -> R.attr.primaryTextColor
                }
            )
        )

        b.rmtHeroCard.alpha = if (ready) 1f else 0.72f
        b.rmtHeroCard.strokeColor = resolveAttrColor(
            if (anyRunning) R.attr.accentGood else R.attr.serverHeaderStrokeColor
        )
        b.rmtHeroCard.strokeWidth = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            if (anyRunning) 1.5f else 1f,
            resources.displayMetrics
        ).toInt()

        b.rmtWifiPill.isVisible = ready
        if (ready) {
            if (hasRealWifi) {
                b.rmtWifiText.text = getString(
                    R.string.two_argument_dot,
                    getString(R.string.logs_card_apps_legend_wifi),
                    lanIp
                )
                b.rmtWifiText.setTextColor(resolveAttrColor(R.attr.primaryTextColor))
                b.rmtWifiIcon.imageTintList = ColorStateList.valueOf(resolveAttrColor(R.attr.accentGood))
            } else {
                b.rmtWifiText.text = getString(R.string.rpn_remote_service_no_wifi)
                val bad = resolveAttrColor(R.attr.accentBad)
                b.rmtWifiText.setTextColor(bad)
                b.rmtWifiIcon.imageTintList = ColorStateList.valueOf(bad)
            }
        }

        when {
            anyTransitioning && isStoppingOnly -> {
                b.rmtPrimaryCta.text = getString(R.string.rpn_remote_service_hero_stopping)
                b.rmtPrimaryCta.isEnabled = false
                b.rmtPrimaryCta.backgroundTintList = ColorStateList.valueOf(resolveAttrColor(R.attr.accentBad))
                b.rmtPrimaryCta.setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnError))
            }
            anyTransitioning -> {
                b.rmtPrimaryCta.text = getString(R.string.rpn_remote_service_hero_starting)
                b.rmtPrimaryCta.isEnabled = false
                b.rmtPrimaryCta.backgroundTintList = ColorStateList.valueOf(resolveAttrColor(R.attr.accentGood))
                b.rmtPrimaryCta.setTextColor(resolveAttrColor(R.attr.invertedPrimaryTextColor))
            }
            anyRunning -> {
                b.rmtPrimaryCta.text = if (runningServers > 1) {
                    getString(R.string.rpn_remote_service_stop_all_count, runningServers)
                } else {
                    getString(R.string.always_on_dialog_positive)
                }
                b.rmtPrimaryCta.isEnabled = true
                b.rmtPrimaryCta.backgroundTintList = ColorStateList.valueOf(resolveAttrColor(R.attr.accentBad))
                b.rmtPrimaryCta.setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnError))
            }
            else -> {
                b.rmtPrimaryCta.text = if (selectedCount > 1) {
                    getString(R.string.rpn_remote_service_start_count, selectedCount)
                } else {
                    getString(R.string.rpn_remote_service_start)
                }
                b.rmtPrimaryCta.isEnabled = ready && canStartOnNetwork && selectedCount > 0
                b.rmtPrimaryCta.backgroundTintList = ColorStateList.valueOf(resolveAttrColor(R.attr.accentGood))
                b.rmtPrimaryCta.setTextColor(resolveAttrColor(R.attr.invertedPrimaryTextColor))
            }
        }
        b.rmtPrimaryCta.alpha = if (b.rmtPrimaryCta.isEnabled) 1f else 0.5f
    }

    private fun renderSectionHeader(
        totalCount: Int,
        anyRunning: Boolean,
        anyTransitioning: Boolean
    ) {
        b.rmtServersSectionLabel.text =
            resources.getQuantityString(R.plurals.server_count, totalCount, totalCount)

        val ready = hasTunnel && isRpnActive && !anyTransitioning
        if (!anyRunning && totalCount > 1) {
            val allSelected = servers.all { serverKeyOf(it) in selectedKeys }
            b.rmtServersAction.text = if (allSelected) {
                getString(R.string.rpn_remote_service_auto_only)
            } else {
                getString(R.string.lbl_select_all).replaceFirstChar(Char::titlecase)
            }
            b.rmtServersAction.setTextColor(resolveAttrColor(R.attr.accentGood))
            b.rmtServersAction.isClickable = ready
            b.rmtServersAction.isEnabled = ready
            b.rmtServersAction.alpha = if (ready) 1f else 0.45f
        } else {
            val runningCount = totalRunningServers()
            b.rmtServersAction.text = if (runningCount > 0) {
                getString(
                    R.string.two_argument_space,
                    runningCount.toString(),
                    getString(R.string.lbl_active)
                )
            } else {
                getString(R.string.lbl_inactive)
            }
            b.rmtServersAction.setTextColor(
                resolveAttrColor(
                    if (runningCount > 0) R.attr.accentGood else R.attr.primaryLightColorText
                )
            )
            b.rmtServersAction.isClickable = false
            b.rmtServersAction.isEnabled = false
            b.rmtServersAction.alpha = 1f
        }
    }

    private fun renderGlobalAuthCard(anyRunning: Boolean, anyTransitioning: Boolean) {
        val ready = hasTunnel && isRpnActive && !anyTransitioning
        val editable = ready && !anyRunning
        b.rmtGlobalAuth.isClickable = ready
        b.rmtGlobalAuth.isEnabled = ready
        b.rmtGlobalAuth.alpha = if (editable) 1f else 0.65f
        b.rmtGlobalAuthChevron.isVisible = editable
        b.rmtGlobalAuthLock.isVisible = !editable

        val user = persistentState.getRemoteServiceGlobalUser()
        val hasAuth = persistentState.hasRemoteServiceGlobalAuth()
        b.rmtGlobalAuthTag.setTextColor(
            resolveAttrColor(if (hasAuth) R.attr.accentGood else R.attr.primaryLightColorText)
        )
        b.rmtGlobalAuthSummary.text = when {
            !hasTunnel -> getString(R.string.settings_socks5_vpn_disabled_error)
            !isRpnActive -> getString(R.string.rpn_remote_service_no_rpn)
            anyRunning -> getString(R.string.rpn_remote_service_settings_locked_hint)
            hasAuth -> getString(R.string.socks5_auth_user, user)
            else -> getString(R.string.socks5_auth_none)
        }
    }

    private fun resolveServerTitle(serverKey: String): String {
        val norm = RemoteServiceConfig.normalizeServerKey(serverKey)
        if (norm == RemoteServiceConfig.AUTO_KEY) return getString(R.string.server_settings_config_mode_auto)
        val match = servers.firstOrNull { serverKeyOf(it) == norm }
        if (match != null) return serverTitleOf(match)
        return norm
    }

    private fun displayUrl(
        serverKey: String,
        type: GoVpnAdapter.RemoteServiceType
    ): String {
        val info = addressesByServer[serverKey]?.get(type) ?: return ""
        if (info.port.isEmpty() || lanIp.isBlank()) return ""
        val scheme = when (type) {
            GoVpnAdapter.RemoteServiceType.SOCKS5 -> "socks5"
            GoVpnAdapter.RemoteServiceType.HTTP -> "http"
        }
        return RemoteServiceConfig.displayUrl(scheme, info.addr, info.port, lanIp)
    }

    private fun onCopyClicked(serverKey: String, type: GoVpnAdapter.RemoteServiceType) {
        lifecycleScope.launch {
            val freshLan = withContext(Dispatchers.IO) {
                VpnController.getRemoteServiceLanIp().orEmpty()
            }
            if (isFinishing || isDestroyed) return@launch
            lanIp = freshLan
            val url = displayUrl(serverKey, type)
            if (url.isEmpty()) return@launch
            val copied = UIUtils.clipboardCopy(this@RpnRemoteServiceActivity, url, url)
            val toastRes = if (copied) R.string.copied_clipboard else R.string.copy_failed_toast
            showToast(getString(toastRes))
        }
    }

    private fun customPortsSummaryFor(serverKey: String): String? {
        val socksPort = persistentState.getRemoteServicePort(
            serverKey,
            GoVpnAdapter.RemoteServiceType.SOCKS5
        )
        val httpPort = persistentState.getRemoteServicePort(
            serverKey,
            GoVpnAdapter.RemoteServiceType.HTTP
        )
        val parts = buildList {
            if (socksPort != RemoteServiceConfig.AUTO_PORT) {
                add(getString(R.string.two_argument_space, getString(R.string.lbl_socks5), ":$socksPort"))
            }
            if (httpPort != RemoteServiceConfig.AUTO_PORT) {
                add(getString(R.string.two_argument_space, getString(R.string.lbl_http), ":$httpPort"))
            }
        }
        return when (parts.size) {
            0 -> null
            1 -> parts[0]
            else -> getString(R.string.two_argument_dot, parts[0], parts[1])
        }
    }

    private fun showInfoDialog() {
        MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
            .setTitle(R.string.rpn_remote_service_info_title)
            .setMessage(R.string.rpn_remote_service_info_body)
            .setPositiveButton(R.string.lbl_dismiss, null)
            .show()
    }

    private fun showToast(message: String) {
        Utilities.showToastUiCentered(this, message, Toast.LENGTH_SHORT)
    }

    private fun resolveAttrColor(attr: Int): Int {
        val typedValue = TypedValue()
        theme.resolveAttribute(attr, typedValue, true)
        return typedValue.data
    }

    private data class PollSnapshot(
        val lanIp: String,
        val activeServices: Map<GoVpnAdapter.RemoteServiceKey, Pair<Int, GoVpnAdapter.RemoteServiceInfo>>,
        val hasTunnel: Boolean,
        val isRpnActive: Boolean
    )

    private data class ProbeSnapshot(
        val hasTunnel: Boolean,
        val isRpnActive: Boolean,
        val servers: List<CountryConfig>,
        val activeServices: Map<GoVpnAdapter.RemoteServiceKey, Pair<Int, GoVpnAdapter.RemoteServiceInfo>>,
        val lanIp: String
    )

    private inner class ServerAdapter :
        RecyclerView.Adapter<ServerAdapter.ServerViewHolder>() {

        private var items: List<CountryConfig> = emptyList()

        init {
            setHasStableIds(true)
        }

        fun submitItems(newItems: List<CountryConfig>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getItemId(position: Int): Long {
            return serverKeyOf(items[position]).hashCode().toLong()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ServerViewHolder {
            val binding = ItemRpnRemoteServiceServerBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return ServerViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ServerViewHolder, position: Int) {
            holder.bind(items[position])
        }

        inner class ServerViewHolder(private val vb: ItemRpnRemoteServiceServerBinding) :
            RecyclerView.ViewHolder(vb.root) {

            fun bind(config: CountryConfig) {
                val key = serverKeyOf(config)
                val isAuto = RemoteServiceConfig.isAutoServerKey(key)
                val title = serverTitleOf(config)
                val cityOrAuto = if (isAuto) {
                    getString(R.string.lbl_default)
                } else {
                    config.city.ifBlank { config.name.ifBlank { config.cc } }
                }

                val runMap = runningByServer[key].orEmpty()
                val failedSet = failedByServer[key].orEmpty()
                val isRunning = runMap.isNotEmpty()
                val anySessionRunning = hasAnyRunning()
                val isSelected = if (anySessionRunning) isRunning else key in selectedKeys
                val isBusy = isStoppingAll || key in transitioningServers
                val isStopping = isStoppingAll || key in stoppingServers
                val ready = hasTunnel && isRpnActive
                val rowInteractive = !isBusy && ((anySessionRunning && isRunning) || (ready && (!anySessionRunning || lanIp.isNotBlank())))

                vb.rmtSrvCard.alpha = if (ready || isRunning) 1f else 0.62f
                val highlightCard = isRunning || (!anySessionRunning && isSelected)
                vb.rmtSrvCard.strokeColor = resolveAttrColor(
                    if (highlightCard) R.attr.accentGood else R.attr.border
                )
                vb.rmtSrvCard.strokeWidth = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    if (isRunning) 1.5f else 1f,
                    resources.displayMetrics
                ).toInt()

                vb.rmtSrvFlag.text = if (isAuto) "\uD83C\uDF10" else config.flagEmoji
                vb.rmtSrvTitle.text = title
                vb.rmtSrvRelayBadge.isVisible = !isAuto && config.hopEnabled

                val statusDotRes = when {
                    isBusy -> R.drawable.dot_yellow
                    isRunning && failedSet.isEmpty() -> R.drawable.dot_green
                    failedSet.isNotEmpty() -> R.drawable.dot_red
                    else -> R.drawable.dot_yellow
                }
                vb.rmtSrvStatusDot.setBackgroundResource(statusDotRes)
                vb.rmtSrvStatusDot.alpha = if (isRunning || isBusy || isSelected || failedSet.isNotEmpty()) 1f else 0.45f

                val statusLabel = when {
                    isBusy && isStopping -> getString(R.string.rpn_remote_service_hero_stopping)
                    isBusy -> getString(R.string.rpn_remote_service_hero_starting)
                    isRunning -> getString(R.string.rpn_remote_service_hero_listening)
                    isSelected -> getString(R.string.rt_filter_parent_selected)
                    else -> getString(R.string.lbl_stopped)
                }
                vb.rmtSrvSubtitle.text = getString(R.string.two_argument_dot, cityOrAuto, statusLabel)

                val customPorts = customPortsSummaryFor(key)
                vb.rmtSrvCustomPorts.isVisible = customPorts != null
                if (customPorts != null) {
                    vb.rmtSrvCustomPorts.text = customPorts
                }

                vb.rmtSrvCheck.isChecked = isSelected
                vb.rmtSrvCheck.alpha = if (rowInteractive) 1f else 0.45f

                vb.rmtSrvHeader.isEnabled = rowInteractive
                vb.rmtSrvHeader.isClickable = rowInteractive
                vb.rmtSrvHeader.contentDescription = getString(
                    R.string.two_argument_dot,
                    title,
                    vb.rmtSrvSubtitle.text
                )
                ViewCompat.setStateDescription(vb.rmtSrvHeader, statusLabel)
                vb.rmtSrvHeader.setOnClickListener { onServerRowClicked(config) }

                val portsEditable = ready && !isBusy && !isRunning
                vb.rmtSrvPortsBtn.isEnabled = ready && !isBusy
                vb.rmtSrvPortsBtn.alpha = if (portsEditable) 1f else 0.48f
                vb.rmtSrvPortsBtn.setIconResource(
                    if (isRunning) R.drawable.ic_device_lock else R.drawable.ic_settings
                )
                vb.rmtSrvPortsBtn.iconTint = ColorStateList.valueOf(
                    resolveAttrColor(
                        if (portsEditable && customPorts != null) {
                            R.attr.accentGood
                        } else {
                            R.attr.primaryLightColorText
                        }
                    )
                )
                vb.rmtSrvPortsBtn.contentDescription = getString(
                    R.string.two_argument_dot,
                    title,
                    getString(
                        if (isRunning) {
                            R.string.rpn_remote_service_settings_locked_hint
                        } else {
                            R.string.rpn_remote_service_custom_ports_action
                        }
                    )
                )
                vb.rmtSrvPortsBtn.setOnClickListener { onPortsClicked(config) }

                val showSocks =
                    runMap.containsKey(GoVpnAdapter.RemoteServiceType.SOCKS5) ||
                        GoVpnAdapter.RemoteServiceType.SOCKS5 in failedSet
                val showHttp =
                    runMap.containsKey(GoVpnAdapter.RemoteServiceType.HTTP) ||
                        GoVpnAdapter.RemoteServiceType.HTTP in failedSet
                vb.rmtSrvEndpointsBox.isVisible = showSocks || showHttp

                bindEndpointRow(
                    serverKey = key,
                    type = GoVpnAdapter.RemoteServiceType.SOCKS5,
                    visible = showSocks,
                    status = runMap[GoVpnAdapter.RemoteServiceType.SOCKS5],
                    isFailed = GoVpnAdapter.RemoteServiceType.SOCKS5 in failedSet,
                    container = vb.rmtSrvEpSocks5,
                    addrView = vb.rmtSrvSocks5Addr,
                    dotView = vb.rmtSrvSocks5Dot,
                    statusView = vb.rmtSrvSocks5Status,
                    copyBtn = vb.rmtSrvSocks5Copy
                )
                bindEndpointRow(
                    serverKey = key,
                    type = GoVpnAdapter.RemoteServiceType.HTTP,
                    visible = showHttp,
                    status = runMap[GoVpnAdapter.RemoteServiceType.HTTP],
                    isFailed = GoVpnAdapter.RemoteServiceType.HTTP in failedSet,
                    container = vb.rmtSrvEpHttp,
                    addrView = vb.rmtSrvHttpAddr,
                    dotView = vb.rmtSrvHttpDot,
                    statusView = vb.rmtSrvHttpStatus,
                    copyBtn = vb.rmtSrvHttpCopy
                )
            }
        }
    }

    private fun bindEndpointRow(
        serverKey: String,
        type: GoVpnAdapter.RemoteServiceType,
        visible: Boolean,
        status: Int?,
        isFailed: Boolean,
        container: View,
        addrView: androidx.appcompat.widget.AppCompatTextView,
        dotView: View,
        statusView: androidx.appcompat.widget.AppCompatTextView,
        copyBtn: MaterialButton
    ) {
        container.isVisible = visible
        if (!visible) return

        copyBtn.isVisible = !isFailed
        container.isClickable = !isFailed
        container.isEnabled = !isFailed
        val typeLabel = getString(
            if (type == GoVpnAdapter.RemoteServiceType.SOCKS5) {
                R.string.lbl_socks5
            } else {
                R.string.lbl_http
            }
        )
        val copyDesc = getString(
            R.string.two_argument_space,
            getString(R.string.dns_info_neutral),
            typeLabel
        )
        copyBtn.contentDescription = copyDesc
        if (!isFailed) {
            container.setOnClickListener { onCopyClicked(serverKey, type) }
            copyBtn.setOnClickListener { onCopyClicked(serverKey, type) }
        } else {
            container.setOnClickListener(null)
            copyBtn.setOnClickListener(null)
        }

        addrView.text = if (isFailed) {
            "—"
        } else {
            displayUrl(serverKey, type).ifEmpty {
                getString(R.string.rpn_remote_service_no_addr)
            }
        }

        when {
            isFailed -> {
                dotView.setBackgroundResource(R.drawable.dot_red)
                statusView.text = getString(R.string.rpn_remote_service_failed)
            }
            status == GoVpnAdapter.SVC_OK -> {
                dotView.setBackgroundResource(R.drawable.dot_green)
                statusView.text = getString(R.string.dns_connected)
            }
            status == GoVpnAdapter.SVC_NOT_OK -> {
                dotView.setBackgroundResource(R.drawable.dot_red)
                statusView.text = getString(R.string.rpn_remote_service_not_ok)
            }
            else -> {
                dotView.setBackgroundResource(R.drawable.dot_yellow)
                statusView.text = getString(R.string.rpn_remote_service_waiting)
            }
        }
    }
}
