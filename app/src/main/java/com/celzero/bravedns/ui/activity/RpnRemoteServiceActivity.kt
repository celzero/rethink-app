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
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.androidbroadcast.vbpd.viewBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import kotlin.time.Duration.Companion.milliseconds

class RpnRemoteServiceActivity : BaseActivity(R.layout.activity_rpn_remote_service) {

    private val b by viewBinding(ActivityRpnRemoteServiceBinding::bind)
    private val persistentState by inject<PersistentState>()
    private val remoteServiceLogRepository by inject<RemoteServiceLogRepository>()

    private lateinit var serverAdapter: ServerAdapter

    private var servers: List<CountryConfig> = emptyList()
    private var autoConfig: CountryConfig = syntheticAutoServer()
    private val modes = linkedMapOf<String, Mode>()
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

    enum class Mode(val types: List<GoVpnAdapter.RemoteServiceType>) {
        SOCKS5(listOf(GoVpnAdapter.RemoteServiceType.SOCKS5)),
        HTTP(listOf(GoVpnAdapter.RemoteServiceType.HTTP)),
        BOTH(listOf(GoVpnAdapter.RemoteServiceType.SOCKS5, GoVpnAdapter.RemoteServiceType.HTTP))
    }

    companion object {
        private const val TAG = "RpnRemoteSvcAct"
        private const val STATUS_POLL_INTERVAL_MS = 1_500L
    }

    private fun Context.isDarkThemeOn(): Boolean =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES

    override fun onCreate(savedInstanceState: Bundle?) {
        theme.applyStyle(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme), true)
        super.onCreate(savedInstanceState)
        applyEdgeToEdgeInsets()

        handleFrostEffectIfNeeded(persistentState.theme)
        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars =
                Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }

        setupViews()
        observeLogs()
        listenForSheetResults()
    }

    override fun onResume() {
        super.onResume()
        val themeId = Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme)
        restoreFrost(themeId)
        probe()
    }

    override fun onStop() {
        stopPolling()
        super.onStop()
    }

    override fun onDestroy() {
        stopPolling()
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
        b.rmtAutoFlag.text = "\uD83C\uDF10"
        serverAdapter = ServerAdapter()
        b.rmtServersRecycler.layoutManager = LinearLayoutManager(this)
        b.rmtServersRecycler.itemAnimator = null
        b.rmtServersRecycler.adapter = serverAdapter

        b.rmtBack.setOnClickListener { finish() }
        b.rmtLogsBtn.setOnClickListener {
            startActivity(Intent(this, RemoteServiceLogsActivity::class.java))
        }
        b.rmtInfo.setOnClickListener { showInfoDialog() }
        b.rmtStopAll.setOnClickListener { stopAllServices() }
        b.rmtGlobalAuth.setOnClickListener { onGlobalAuthClicked() }
        b.rmtAutoPortsBtn.setOnClickListener { onPortsClicked(autoConfig) }
        b.rmtAutoCta.setOnClickListener {
            val running = isServerRunning(AUTO_SERVER_ID)
            onServerSwitchToggled(autoConfig, !running)
        }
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
        lifecycleScope.launch {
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
            autoConfig = result.servers.firstOrNull {
                RemoteServiceConfig.isAutoServerKey(serverKeyOf(it))
            } ?: syntheticAutoServer()
            lanIp = result.lanIp

            runningByServer.clear()
            addressesByServer.clear()
            failedByServer.clear()

            result.activeServices.forEach { (key, pair) ->
                val normKey = RemoteServiceConfig.normalizeServerKey(key.serverKey)
                runningByServer.getOrPut(normKey) { linkedMapOf() }[key.type] = pair.first
                addressesByServer.getOrPut(normKey) { linkedMapOf() }[key.type] = pair.second
            }

            servers.forEach { srv ->
                val key = serverKeyOf(srv)
                val activeTypes = runningByServer[key]?.keys.orEmpty()
                if (activeTypes.isNotEmpty()) {
                    modes[key] = when {
                        activeTypes.contains(GoVpnAdapter.RemoteServiceType.SOCKS5) &&
                            activeTypes.contains(GoVpnAdapter.RemoteServiceType.HTTP) -> Mode.BOTH
                        activeTypes.contains(GoVpnAdapter.RemoteServiceType.HTTP) -> Mode.HTTP
                        else -> Mode.SOCKS5
                    }
                } else if (!modes.containsKey(key)) {
                    modes[key] = Mode.SOCKS5
                }
            }

            Logger.v(
                LOG_TAG_UI,
                "$TAG: probed tunnel=$hasTunnel, rpn=$isRpnActive, servers=${servers.size}, active=${result.activeServices.keys}, lan=$lanIp"
            )
            render()
            if (hasAnyRunning()) pollStatus() else stopPolling()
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

    private fun modeFor(serverKey: String): Mode = modes[serverKey] ?: Mode.SOCKS5

    private fun isServerRunning(serverKey: String): Boolean =
        runningByServer[serverKey]?.isNotEmpty() == true

    private fun hasAnyRunning(): Boolean =
        runningByServer.values.any { it.isNotEmpty() }

    private fun totalRunningListeners(): Int =
        runningByServer.values.sumOf { it.size }

    private fun totalRunningServers(): Int =
        runningByServer.values.count { it.isNotEmpty() }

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
            serverTitle = serverTitleOf(config),
            type = modeFor(key).types.first()
        ).show(supportFragmentManager, RpnRemoteServiceSettingsBottomSheet.TAG)
    }

    private fun onServerSwitchToggled(config: CountryConfig, enable: Boolean) {
        val key = serverKeyOf(config)
        if (!hasTunnel || !isRpnActive || isStoppingAll || key in transitioningServers) {
            serverAdapter.notifyItemForKey(key)
            return
        }
        if (!enable) {
            stopServer(key)
            return
        }
        if (lanIp.isBlank()) {
            showToast(getString(R.string.rpn_remote_service_no_wifi))
            serverAdapter.notifyItemForKey(key)
            return
        }
        val targetMode = modeFor(key)
        startServerWithValidation(config, targetMode, stopFirst = false)
    }

    private fun onServerModeSelected(config: CountryConfig, newMode: Mode) {
        val key = serverKeyOf(config)
        if (!hasTunnel || !isRpnActive || isStoppingAll || key in transitioningServers) {
            serverAdapter.notifyItemForKey(key)
            return
        }
        val currentMode = modeFor(key)
        if (newMode == currentMode) return

        if (isServerRunning(key)) {
            startServerWithValidation(config, newMode, stopFirst = true)
        } else {
            modes[key] = newMode
            render()
        }
    }

    private fun startServerWithValidation(
        config: CountryConfig,
        targetMode: Mode,
        stopFirst: Boolean
    ) {
        val serverKey = serverKeyOf(config)
        val resolvedConfigs = linkedMapOf<GoVpnAdapter.RemoteServiceType, RemoteServiceConfig>()
        for (type in targetMode.types) {
            val cfg = persistentState.buildRemoteServiceConfig(serverKey, type)
            if (cfg == null) {
                Logger.w(LOG_TAG_UI, "$TAG: invalid persisted config for $serverKey/$type")
                showToast(getString(R.string.rpn_remote_service_failed))
                serverAdapter.notifyItemForKey(serverKey)
                return
            }
            resolvedConfigs[type] = cfg
        }
        if (targetMode == Mode.BOTH) {
            val socks = resolvedConfigs.getValue(GoVpnAdapter.RemoteServiceType.SOCKS5)
            val http = resolvedConfigs.getValue(GoVpnAdapter.RemoteServiceType.HTTP)
            if (RemoteServiceConfig.hasPortConflict(socks.port, http.port)) {
                showToast(getString(R.string.rpn_remote_service_error_same_port))
                serverAdapter.notifyItemForKey(serverKey)
                return
            }
        }

        transitioningServers.add(serverKey)
        stoppingServers.remove(serverKey)
        render()

        lifecycleScope.launch {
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
                val activeServerKeys = enabledKeys + RemoteServiceConfig.AUTO_KEY + serverKey
                val configured = persistentState.getAllRemoteServicePorts()
                    .filterKeys { it in activeServerKeys }
                for (type in targetMode.types) {
                    val port = resolvedConfigs.getValue(type).port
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
                null
            }

            if (isFinishing || isDestroyed) return@launch
            if (conflictMessage != null) {
                transitioningServers.remove(serverKey)
                showToast(conflictMessage)
                render()
                return@launch
            }

            modes[serverKey] = targetMode
            failedByServer.remove(serverKey)
            if (stopFirst) {
                runningByServer.remove(serverKey)
                addressesByServer.remove(serverKey)
                render()
                withContext(Dispatchers.IO) { VpnController.stopRemoteServicesForServer(serverKey) }
            }

            val started = linkedMapOf<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>()
            val failedTypes = linkedSetOf<GoVpnAdapter.RemoteServiceType>()
            var abortResult: RemoteServiceStartResult? = null
            var verifiedLan = ""
            for (type in targetMode.types) {
                val res = withContext(Dispatchers.IO) {
                    VpnController.startRemoteService(type, resolvedConfigs.getValue(type), serverKey)
                }
                when (res) {
                    is RemoteServiceStartResult.Started -> {
                        started[type] = res.info
                        verifiedLan = res.lanIp
                    }
                    RemoteServiceStartResult.Failed -> failedTypes.add(type)
                    RemoteServiceStartResult.ServerUnavailable -> {
                        abortResult = res
                        break
                    }
                    RemoteServiceStartResult.NoTunnel,
                    RemoteServiceStartResult.RpnInactive,
                    RemoteServiceStartResult.NoWifi -> {
                        abortResult = res
                        break
                    }
                }
            }

            if (abortResult == RemoteServiceStartResult.ServerUnavailable) {
                withContext(Dispatchers.IO) { VpnController.stopRemoteServicesForServer(serverKey) }
            } else if (abortResult != null) {
                withContext(Dispatchers.IO) { VpnController.stopAllRemoteServices() }
            }

            if (isFinishing || isDestroyed) return@launch
            transitioningServers.remove(serverKey)

            when (val abort = abortResult) {
                RemoteServiceStartResult.NoTunnel,
                RemoteServiceStartResult.RpnInactive,
                RemoteServiceStartResult.NoWifi -> applyGlobalAbortResult(abort)
                RemoteServiceStartResult.ServerUnavailable -> {
                    runningByServer.remove(serverKey)
                    addressesByServer.remove(serverKey)
                    failedByServer.remove(serverKey)
                    showToast(getString(R.string.rpn_remote_service_not_ok))
                }
                null,
                is RemoteServiceStartResult.Started,
                RemoteServiceStartResult.Failed -> {
                    hasTunnel = true
                    isRpnActive = true
                    if (verifiedLan.isNotEmpty()) {
                        lanIp = verifiedLan
                    }
                    if (started.isNotEmpty()) {
                        val runMap = runningByServer.getOrPut(serverKey) { linkedMapOf() }
                        runMap.clear()
                        val addrMap = addressesByServer.getOrPut(serverKey) { linkedMapOf() }
                        addrMap.clear()
                        started.forEach { (type, info) ->
                            runMap[type] = null
                            addrMap[type] = info
                        }
                    } else {
                        runningByServer.remove(serverKey)
                        addressesByServer.remove(serverKey)
                    }
                    if (failedTypes.isNotEmpty()) {
                        failedByServer[serverKey] = failedTypes
                        Logger.w(
                            LOG_TAG_UI,
                            "$TAG: startRemoteService failed for $serverKey/$failedTypes (mode=$targetMode)"
                        )
                        showToast(getString(R.string.rpn_remote_service_failed))
                    } else {
                        failedByServer.remove(serverKey)
                    }
                }
            }

            render()
            if (hasAnyRunning()) pollStatus() else stopPolling()
        }
    }

    private fun stopServer(serverKey: String) {
        transitioningServers.add(serverKey)
        stoppingServers.add(serverKey)
        render()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { VpnController.stopRemoteServicesForServer(serverKey) }
            if (isFinishing || isDestroyed) return@launch
            transitioningServers.remove(serverKey)
            stoppingServers.remove(serverKey)
            runningByServer.remove(serverKey)
            addressesByServer.remove(serverKey)
            failedByServer.remove(serverKey)
            if (!hasAnyRunning()) stopPolling()
            render()
        }
    }

    private fun stopAllServices() {
        if (isStoppingAll || !hasAnyRunning()) return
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
            while (isActive && !isFinishing && !isDestroyed && hasAnyRunning() && !isStoppingAll) {
                if (transitioningServers.isEmpty()) {
                    val (currentLan, activeMap) = withContext(Dispatchers.IO) {
                        val ip = VpnController.getRemoteServiceLanIp().orEmpty()
                        val live = VpnController.getActiveRemoteServices()
                        ip to live
                    }
                    if (isFinishing || isDestroyed) return@launch
                    lanIp = currentLan
                    if (currentLan.isEmpty()) {
                        withContext(Dispatchers.IO) { VpnController.stopAllRemoteServices() }
                        runningByServer.clear()
                        addressesByServer.clear()
                        failedByServer.clear()
                        hasTunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
                        isRpnActive = withContext(Dispatchers.IO) { RpnProxyManager.isRpnActive() }
                        stopPolling()
                        render()
                        return@launch
                    }

                    runningByServer.clear()
                    addressesByServer.clear()
                    activeMap.forEach { (key, pair) ->
                        val normKey = RemoteServiceConfig.normalizeServerKey(key.serverKey)
                        runningByServer.getOrPut(normKey) { linkedMapOf() }[key.type] = pair.first
                        addressesByServer.getOrPut(normKey) { linkedMapOf() }[key.type] = pair.second
                    }
                    if (!hasAnyRunning()) {
                        hasTunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
                        isRpnActive = withContext(Dispatchers.IO) { RpnProxyManager.isRpnActive() }
                        if (!hasTunnel || !isRpnActive) {
                            failedByServer.clear()
                        }
                        stopPolling()
                        render()
                        return@launch
                    }
                    render()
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
        val addedServers = servers.filterNot { RemoteServiceConfig.isAutoServerKey(serverKeyOf(it)) }
        val activeListeners = totalRunningListeners()
        val anyRunning = activeListeners > 0
        val anyTransitioning = isStoppingAll || transitioningServers.isNotEmpty()
        val addedCount = addedServers.size
        val addedListeners = addedServers.sumOf { runningByServer[serverKeyOf(it)]?.size ?: 0 }

        b.rmtProgress.isVisible = anyTransitioning

        renderHero(
            totalServers = servers.size.coerceAtLeast(1),
            addedListeners = addedListeners,
            anyRunning = anyRunning,
            anyTransitioning = anyTransitioning
        )
        renderGlobalAuthCard(anyRunning, anyTransitioning)

        b.rmtServersSectionLabel.text = resources.getQuantityString(R.plurals.server_count, addedCount, addedCount)
        b.rmtActiveListenersSummary.text = if (addedListeners > 0) {
            getString(
                R.string.two_argument_space,
                addedListeners.toString(),
                getString(R.string.lbl_active)
            )
        } else {
            getString(R.string.lbl_inactive)
        }

        b.rmtAutoOnlyHint.isVisible = addedCount == 0
        serverAdapter.submitItems(addedServers)
    }

    private fun captionForMode(mode: Mode): String = when (mode) {
        Mode.SOCKS5 -> getString(R.string.rpn_remote_service_caption_socks5)
        Mode.HTTP -> getString(R.string.rpn_remote_service_caption_http)
        Mode.BOTH -> getString(R.string.rpn_remote_service_caption_both)
    }

    private fun renderHero(
        totalServers: Int,
        addedListeners: Int,
        anyRunning: Boolean,
        anyTransitioning: Boolean
    ) {
        val autoKey = AUTO_SERVER_ID
        val autoMode = modeFor(autoKey)
        val autoRunMap = runningByServer[autoKey].orEmpty()
        val autoFailed = failedByServer[autoKey].orEmpty()
        val autoRunning = autoRunMap.isNotEmpty()
        val autoBusy = isStoppingAll || autoKey in transitioningServers
        val autoStopping = isStoppingAll || autoKey in stoppingServers
        val ready = hasTunnel && isRpnActive
        val hasRealWifi = RemoteServiceConfig.hasRealWifiIp(lanIp)
        val canStartOnNetwork = lanIp.isNotBlank()

        val dotRes: Int
        when {
            !hasTunnel -> {
                dotRes = R.drawable.dot_red
                b.rmtHeroStatusText.text = getString(R.string.settings_socks5_vpn_disabled_error)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_no_tunnel_hint)
            }
            !isRpnActive -> {
                dotRes = R.drawable.dot_red
                b.rmtHeroStatusText.text = getString(R.string.rpn_remote_service_no_rpn)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_no_rpn_hint)
            }
            isStoppingAll || (autoBusy && autoStopping) -> {
                dotRes = R.drawable.dot_yellow
                b.rmtHeroStatusText.text = getString(R.string.rpn_remote_service_hero_stopping)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_hero_listening_hint)
            }
            autoBusy -> {
                dotRes = R.drawable.dot_yellow
                b.rmtHeroStatusText.text = getString(R.string.rpn_remote_service_hero_starting)
                b.rmtHeroHint.text = captionForMode(autoMode)
            }
            autoRunning || anyRunning -> {
                val runningCount = totalRunningServers()
                dotRes = R.drawable.dot_green
                b.rmtHeroStatusText.text = if (runningCount > 1 || !autoRunning) {
                    getString(
                        R.string.two_argument_dot,
                        getString(R.string.rpn_remote_service_hero_listening),
                        getString(R.string.two_argument, runningCount.toString(), totalServers.toString())
                    )
                } else {
                    getString(R.string.rpn_remote_service_hero_listening)
                }
                b.rmtHeroHint.text = if (autoRunning) {
                    getString(R.string.rpn_remote_service_hero_listening_hint)
                } else {
                    captionForMode(autoMode)
                }
            }
            !hasRealWifi -> {
                dotRes = R.drawable.dot_red
                b.rmtHeroStatusText.text = getString(R.string.rpn_remote_service_no_wifi)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_no_wifi_hint)
            }
            else -> {
                dotRes = R.drawable.dot_yellow
                b.rmtHeroStatusText.text = getString(R.string.rpn_remote_service_hero_stopped)
                b.rmtHeroHint.text = captionForMode(autoMode)
            }
        }
        b.rmtHeroDot.setBackgroundResource(dotRes)
        b.rmtHeroStatusText.setTextColor(
            resolveAttrColor(
                when {
                    !hasTunnel || !isRpnActive -> R.attr.accentBad
                    autoRunning || anyRunning -> R.attr.accentGood
                    !hasRealWifi -> R.attr.accentBad
                    else -> R.attr.primaryTextColor
                }
            )
        )

        b.rmtAutoHeroCard.alpha = if (ready) 1f else 0.68f
        b.rmtAutoHeroCard.strokeColor = resolveAttrColor(
            if (autoRunning) R.attr.accentGood else R.attr.serverHeaderStrokeColor
        )
        b.rmtAutoHeroCard.strokeWidth = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            if (autoRunning) 1.5f else 1f,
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
                val fg = resolveAttrColor(R.attr.primaryTextColor)
                b.rmtWifiText.setTextColor(fg)
                b.rmtWifiIcon.imageTintList = ColorStateList.valueOf(resolveAttrColor(R.attr.accentGood))
            } else {
                b.rmtWifiText.text = getString(R.string.rpn_remote_service_no_wifi)
                val bad = resolveAttrColor(R.attr.accentBad)
                b.rmtWifiText.setTextColor(bad)
                b.rmtWifiIcon.imageTintList = ColorStateList.valueOf(bad)
            }
        }

        val autoStatusLabel = when {
            autoBusy && autoStopping -> getString(R.string.rpn_remote_service_hero_stopping)
            autoBusy -> getString(R.string.rpn_remote_service_hero_starting)
            autoRunning -> getString(R.string.rpn_remote_service_hero_listening)
            else -> getString(R.string.lbl_stopped)
        }
        b.rmtAutoSubtitle.text = getString(
            R.string.two_argument_dot,
            getString(R.string.lbl_default),
            autoStatusLabel
        )
        b.rmtAutoPortsSummary.text = portsSummaryFor(autoKey, autoMode)

        val autoPortsLocked = autoRunning || !ready || autoBusy
        b.rmtAutoPortsBtn.isEnabled = ready && !autoBusy
        b.rmtAutoPortsBtn.alpha = if (autoPortsLocked) 0.52f else 1f
        b.rmtAutoPortsBtn.text = if (autoRunning) {
            getString(
                R.string.two_argument_space,
                getString(R.string.symbol_lock),
                getString(R.string.settings_socks5_dialog_hint_port)
            )
        } else {
            getString(R.string.settings_socks5_dialog_hint_port)
        }
        b.rmtAutoPortsBtn.setIconResource(
            if (autoRunning) R.drawable.ic_device_lock else R.drawable.ic_settings
        )

        val autoChipsEnabled = ready && !autoBusy
        b.rmtAutoModeChips.setOnCheckedStateChangeListener(null)
        b.rmtAutoChipSocks5.isEnabled = autoChipsEnabled
        b.rmtAutoChipHttp.isEnabled = autoChipsEnabled
        b.rmtAutoChipBoth.isEnabled = autoChipsEnabled
        b.rmtAutoModeChips.alpha = if (autoChipsEnabled) 1f else 0.55f
        when (autoMode) {
            Mode.SOCKS5 -> b.rmtAutoChipSocks5.isChecked = true
            Mode.HTTP -> b.rmtAutoChipHttp.isChecked = true
            Mode.BOTH -> b.rmtAutoChipBoth.isChecked = true
        }
        b.rmtAutoModeChips.setOnCheckedStateChangeListener { _, checkedIds ->
            val nextMode = when (checkedIds.firstOrNull()) {
                R.id.rmt_auto_chip_http -> Mode.HTTP
                R.id.rmt_auto_chip_both -> Mode.BOTH
                else -> Mode.SOCKS5
            }
            onServerModeSelected(autoConfig, nextMode)
        }

        val showAutoSocks =
            autoRunMap.containsKey(GoVpnAdapter.RemoteServiceType.SOCKS5) ||
                GoVpnAdapter.RemoteServiceType.SOCKS5 in autoFailed
        val showAutoHttp =
            autoRunMap.containsKey(GoVpnAdapter.RemoteServiceType.HTTP) ||
                GoVpnAdapter.RemoteServiceType.HTTP in autoFailed
        b.rmtAutoEndpointsBox.isVisible = showAutoSocks || showAutoHttp
        bindEndpointRow(
            serverKey = autoKey,
            type = GoVpnAdapter.RemoteServiceType.SOCKS5,
            visible = showAutoSocks,
            status = autoRunMap[GoVpnAdapter.RemoteServiceType.SOCKS5],
            isFailed = GoVpnAdapter.RemoteServiceType.SOCKS5 in autoFailed,
            container = b.rmtAutoEpSocks5,
            addrView = b.rmtAutoSocks5Addr,
            dotView = b.rmtAutoSocks5Dot,
            statusView = b.rmtAutoSocks5Status,
            copyBtn = b.rmtAutoSocks5Copy
        )
        bindEndpointRow(
            serverKey = autoKey,
            type = GoVpnAdapter.RemoteServiceType.HTTP,
            visible = showAutoHttp,
            status = autoRunMap[GoVpnAdapter.RemoteServiceType.HTTP],
            isFailed = GoVpnAdapter.RemoteServiceType.HTTP in autoFailed,
            container = b.rmtAutoEpHttp,
            addrView = b.rmtAutoHttpAddr,
            dotView = b.rmtAutoHttpDot,
            statusView = b.rmtAutoHttpStatus,
            copyBtn = b.rmtAutoHttpCopy
        )

        when {
            autoBusy && autoStopping -> {
                b.rmtAutoCta.text = getString(R.string.rpn_remote_service_hero_stopping)
                b.rmtAutoCta.isEnabled = false
                b.rmtAutoCta.backgroundTintList = ColorStateList.valueOf(resolveAttrColor(R.attr.accentBad))
                b.rmtAutoCta.setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnError))
            }
            autoBusy -> {
                b.rmtAutoCta.text = getString(R.string.rpn_remote_service_hero_starting)
                b.rmtAutoCta.isEnabled = false
                b.rmtAutoCta.backgroundTintList = ColorStateList.valueOf(resolveAttrColor(R.attr.accentGood))
                b.rmtAutoCta.setTextColor(resolveAttrColor(R.attr.invertedPrimaryTextColor))
            }
            autoRunning -> {
                b.rmtAutoCta.text = getString(R.string.always_on_dialog_positive)
                b.rmtAutoCta.isEnabled = ready && !anyTransitioning
                b.rmtAutoCta.backgroundTintList = ColorStateList.valueOf(resolveAttrColor(R.attr.accentBad))
                b.rmtAutoCta.setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnError))
            }
            else -> {
                b.rmtAutoCta.text = getString(R.string.rpn_remote_service_start)
                b.rmtAutoCta.isEnabled = ready && canStartOnNetwork && !autoBusy
                b.rmtAutoCta.backgroundTintList = ColorStateList.valueOf(resolveAttrColor(R.attr.accentGood))
                b.rmtAutoCta.setTextColor(resolveAttrColor(R.attr.invertedPrimaryTextColor))
            }
        }
        b.rmtAutoCta.alpha = if (b.rmtAutoCta.isEnabled) 1f else 0.5f

        val activeListeners = totalRunningListeners()
        b.rmtStopAll.isVisible = ready && addedListeners > 0
        b.rmtStopAll.isEnabled = !anyTransitioning
        b.rmtStopAll.alpha = if (!anyTransitioning) 1f else 0.5f
        if (activeListeners > 0) {
            b.rmtStopAll.text = getString(
                R.string.two_argument_parenthesis,
                getString(
                    R.string.two_argument_space,
                    getString(R.string.always_on_dialog_positive),
                    getString(R.string.lbl_all)
                ),
                activeListeners.toString()
            )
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

        fun notifyItemForKey(serverKey: String) {
            val idx = items.indexOfFirst { serverKeyOf(it) == serverKey }
            if (idx >= 0) notifyItemChanged(idx)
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

                val mode = modeFor(key)
                val runMap = runningByServer[key].orEmpty()
                val failedSet = failedByServer[key].orEmpty()
                val isRunning = runMap.isNotEmpty()
                val isBusy = isStoppingAll || key in transitioningServers
                val isStopping = isStoppingAll || key in stoppingServers
                val ready = hasTunnel && isRpnActive
                val canStartOnNetwork = lanIp.isNotBlank()

                vb.rmtSrvCard.alpha = if (ready) 1f else 0.62f
                vb.rmtSrvCard.strokeColor = resolveAttrColor(
                    if (isRunning) R.attr.accentGood else R.attr.border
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
                val statusLabel = when {
                    isBusy && isStopping -> getString(R.string.rpn_remote_service_hero_stopping)
                    isBusy -> getString(R.string.rpn_remote_service_hero_starting)
                    isRunning -> getString(R.string.rpn_remote_service_hero_listening)
                    else -> getString(R.string.lbl_stopped)
                }
                vb.rmtSrvSubtitle.text = getString(R.string.two_argument_dot, cityOrAuto, statusLabel)

                vb.rmtSrvSwitch.setOnCheckedChangeListener(null)
                vb.rmtSrvSwitch.isChecked = isRunning
                vb.rmtSrvSwitch.isEnabled = ready && !isBusy && (isRunning || canStartOnNetwork)
                vb.rmtSrvSwitch.contentDescription = getString(
                    R.string.two_argument_dot,
                    title,
                    getString(R.string.rpn_remote_service_title)
                )
                vb.rmtSrvSwitch.setOnCheckedChangeListener { _, checked ->
                    onServerSwitchToggled(config, checked)
                }

                val chipsEnabled = ready && !isBusy
                vb.rmtSrvModeChips.setOnCheckedStateChangeListener(null)
                vb.rmtSrvChipSocks5.isEnabled = chipsEnabled
                vb.rmtSrvChipHttp.isEnabled = chipsEnabled
                vb.rmtSrvChipBoth.isEnabled = chipsEnabled
                vb.rmtSrvModeChips.alpha = if (chipsEnabled) 1f else 0.55f
                when (mode) {
                    Mode.SOCKS5 -> vb.rmtSrvChipSocks5.isChecked = true
                    Mode.HTTP -> vb.rmtSrvChipHttp.isChecked = true
                    Mode.BOTH -> vb.rmtSrvChipBoth.isChecked = true
                }
                vb.rmtSrvModeChips.setOnCheckedStateChangeListener { _, checkedIds ->
                    val nextMode = when (checkedIds.firstOrNull()) {
                        R.id.rmt_srv_chip_http -> Mode.HTTP
                        R.id.rmt_srv_chip_both -> Mode.BOTH
                        else -> Mode.SOCKS5
                    }
                    onServerModeSelected(config, nextMode)
                }

                val portsLocked = isRunning || !ready || isBusy
                vb.rmtSrvPortsBtn.isEnabled = ready && !isBusy
                vb.rmtSrvPortsBtn.alpha = if (portsLocked) 0.52f else 1f
                vb.rmtSrvPortsBtn.text = if (isRunning) {
                    getString(
                        R.string.two_argument_space,
                        getString(R.string.symbol_lock),
                        getString(R.string.settings_socks5_dialog_hint_port)
                    )
                } else {
                    getString(R.string.settings_socks5_dialog_hint_port)
                }
                vb.rmtSrvPortsBtn.setIconResource(
                    if (isRunning) R.drawable.ic_device_lock else R.drawable.ic_settings
                )
                vb.rmtSrvPortsBtn.setOnClickListener { onPortsClicked(config) }

                vb.rmtSrvPortsSummary.text = portsSummaryFor(key, mode)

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
        container: android.view.View,
        addrView: androidx.appcompat.widget.AppCompatTextView,
        dotView: android.view.View,
        statusView: androidx.appcompat.widget.AppCompatTextView,
        copyBtn: com.google.android.material.button.MaterialButton
    ) {
        container.isVisible = visible
        if (!visible) return

        copyBtn.isVisible = !isFailed
        val typeLabel = getString(
            if (type == GoVpnAdapter.RemoteServiceType.SOCKS5) {
                R.string.lbl_socks5
            } else {
                R.string.lbl_http
            }
        )
        copyBtn.contentDescription = getString(
            R.string.two_argument_space,
            getString(R.string.dns_info_neutral),
            typeLabel
        )
        copyBtn.setOnClickListener { onCopyClicked(serverKey, type) }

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

    private fun portsSummaryFor(serverKey: String, mode: Mode): String {
        val socksPort = persistentState.getRemoteServicePort(
            serverKey,
            GoVpnAdapter.RemoteServiceType.SOCKS5
        )
        val httpPort = persistentState.getRemoteServicePort(
            serverKey,
            GoVpnAdapter.RemoteServiceType.HTTP
        )
        fun fmt(port: Int): String =
            if (port == RemoteServiceConfig.AUTO_PORT) getString(R.string.lbl_auto) else ":$port"

        return when (mode) {
            Mode.SOCKS5 -> getString(
                R.string.two_argument_colon,
                getString(R.string.lbl_socks5),
                if (socksPort == RemoteServiceConfig.AUTO_PORT) getString(R.string.lbl_auto) else socksPort.toString()
            )
            Mode.HTTP -> getString(
                R.string.two_argument_colon,
                getString(R.string.lbl_http),
                if (httpPort == RemoteServiceConfig.AUTO_PORT) getString(R.string.lbl_auto) else httpPort.toString()
            )
            Mode.BOTH -> getString(
                R.string.two_argument_dot,
                getString(R.string.two_argument_space, getString(R.string.lbl_socks5), fmt(socksPort)),
                getString(R.string.two_argument_space, getString(R.string.lbl_http), fmt(httpPort))
            )
        }
    }
}
