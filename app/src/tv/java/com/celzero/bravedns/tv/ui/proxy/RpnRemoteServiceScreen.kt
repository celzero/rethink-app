/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.proxy

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.database.CountryConfig
import com.celzero.bravedns.database.RemoteServiceLogRepository
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.net.go.RemoteServicePortPair
import com.celzero.bravedns.net.go.RemoteServiceStartResult
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.rpnproxy.RpnProxyManager.AUTO_SERVER_ID
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.PillSeverity
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.tv.ui.common.TvStatusPill
import com.celzero.bravedns.tv.ui.common.collectAsImmutableState
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

private const val STATUS_POLL_MS = 1_500L

private enum class RemoteServiceMode(
    val types: List<GoVpnAdapter.RemoteServiceType>,
    val labelRes: Int,
    val captionRes: Int,
) {
    SOCKS5(
        types = listOf(GoVpnAdapter.RemoteServiceType.SOCKS5),
        labelRes = R.string.lbl_socks5,
        captionRes = R.string.rpn_remote_service_caption_socks5,
    ),
    HTTP(
        types = listOf(GoVpnAdapter.RemoteServiceType.HTTP),
        labelRes = R.string.lbl_http,
        captionRes = R.string.rpn_remote_service_caption_http,
    ),
    BOTH(
        types = listOf(GoVpnAdapter.RemoteServiceType.SOCKS5, GoVpnAdapter.RemoteServiceType.HTTP),
        labelRes = R.string.rpn_remote_service_mode_both,
        captionRes = R.string.rpn_remote_service_caption_both,
    ),
}

private data class TvProbeSnapshot(
    val hasTunnel: Boolean,
    val isRpnActive: Boolean,
    val servers: List<CountryConfig>,
    val activeServices: Map<GoVpnAdapter.RemoteServiceKey, Pair<Int, GoVpnAdapter.RemoteServiceInfo>>,
    val lanIp: String,
)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnRemoteServiceScreen(navController: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val persistentState = koinInject<PersistentState>()
    val remoteServiceLogRepository = koinInject<RemoteServiceLogRepository>()
    val activeCountLiveData = remember(remoteServiceLogRepository) {
        remoteServiceLogRepository.activeCount()
    }
    val activeLogCount by activeCountLiveData.collectAsImmutableState(0)

    var servers by remember { mutableStateOf<List<CountryConfig>>(emptyList()) }
    var modes by remember { mutableStateOf<Map<String, RemoteServiceMode>>(emptyMap()) }
    var runningByServer by remember {
        mutableStateOf<Map<String, Map<GoVpnAdapter.RemoteServiceType, Int?>>>(emptyMap())
    }
    var addressesByServer by remember {
        mutableStateOf<Map<String, Map<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>>>(
            emptyMap(),
        )
    }
    var failedByServer by remember {
        mutableStateOf<Map<String, Set<GoVpnAdapter.RemoteServiceType>>>(emptyMap())
    }
    var transitioningServers by remember { mutableStateOf<Set<String>>(emptySet()) }
    var stoppingServers by remember { mutableStateOf<Set<String>>(emptySet()) }
    var isStoppingAll by remember { mutableStateOf(false) }
    var hasTunnel by remember { mutableStateOf(false) }
    var isRpnActive by remember { mutableStateOf(true) }
    var lanIp by remember { mutableStateOf("") }

    var editingPortsTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showGlobalAuth by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableIntStateOf(0) }

    fun keyOf(config: CountryConfig): String =
        RemoteServiceConfig.normalizeServerKey(config.key.ifBlank { config.id })

    fun titleOf(config: CountryConfig): String {
        val k = keyOf(config)
        return if (RemoteServiceConfig.isAutoServerKey(k)) {
            context.getString(R.string.server_settings_config_mode_auto)
        } else {
            config.countryName.ifBlank { config.name.ifBlank { k } }
        }
    }

    fun anyRunning(): Boolean = runningByServer.values.any { it.isNotEmpty() }
    fun totalListeners(): Int = runningByServer.values.sumOf { it.size }
    fun totalRunningServers(): Int = runningByServer.values.count { it.isNotEmpty() }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                reloadKey++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(reloadKey) {
        val snapshot = withContext(Dispatchers.IO) {
            runCatching {
                val tunnel = VpnController.hasTunnel()
                val rpn = RpnProxyManager.isRpnActive()
                val loadedServers = loadTvDisplayServers()
                val active = if (tunnel) VpnController.getActiveRemoteServices() else emptyMap()
                val ip = VpnController.getRemoteServiceLanIp().orEmpty()
                TvProbeSnapshot(tunnel, rpn, loadedServers, active, ip)
            }.getOrNull()
        } ?: return@LaunchedEffect

        hasTunnel = snapshot.hasTunnel
        isRpnActive = snapshot.isRpnActive
        servers = snapshot.servers
        lanIp = snapshot.lanIp

        val nextRun = linkedMapOf<String, MutableMap<GoVpnAdapter.RemoteServiceType, Int?>>()
        val nextAddr =
            linkedMapOf<String, MutableMap<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>>()
        snapshot.activeServices.forEach { (key, pair) ->
            val normKey = RemoteServiceConfig.normalizeServerKey(key.serverKey)
            nextRun.getOrPut(normKey) { linkedMapOf() }[key.type] = pair.first
            nextAddr.getOrPut(normKey) { linkedMapOf() }[key.type] = pair.second
        }
        runningByServer = nextRun
        addressesByServer = nextAddr

        val nextModes = modes.toMutableMap()
        snapshot.servers.forEach { srv ->
            val key = keyOf(srv)
            val activeTypes = nextRun[key]?.keys.orEmpty()
            if (activeTypes.isNotEmpty()) {
                nextModes[key] = when {
                    activeTypes.contains(GoVpnAdapter.RemoteServiceType.SOCKS5) &&
                        activeTypes.contains(GoVpnAdapter.RemoteServiceType.HTTP) -> RemoteServiceMode.BOTH
                    activeTypes.contains(GoVpnAdapter.RemoteServiceType.HTTP) -> RemoteServiceMode.HTTP
                    else -> RemoteServiceMode.SOCKS5
                }
            } else if (!nextModes.containsKey(key)) {
                nextModes[key] = RemoteServiceMode.SOCKS5
            }
        }
        modes = nextModes
        failedByServer = failedByServer.mapValues { (k, failedSet) ->
            failedSet - nextRun[k]?.keys.orEmpty()
        }.filterValues { it.isNotEmpty() }
    }

    val activeKeySignature = runningByServer.entries.joinToString(";") { (k, v) ->
        "$k:${v.keys.joinToString(",")}"
    }

    LaunchedEffect(activeKeySignature) {
        if (!anyRunning()) return@LaunchedEffect
        while (isActive) {
            delay(STATUS_POLL_MS)
            if (transitioningServers.isNotEmpty() || isStoppingAll) continue
            val polled = withContext(Dispatchers.IO) {
                runCatching {
                    val ip = VpnController.getRemoteServiceLanIp().orEmpty()
                    val active = VpnController.getActiveRemoteServices()
                    ip to active
                }.getOrNull()
            } ?: continue
            val (currentIp, activeMap) = polled
            lanIp = currentIp
            if (currentIp.isEmpty()) {
                runningByServer = emptyMap()
                addressesByServer = emptyMap()
                failedByServer = emptyMap()
                hasTunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
                isRpnActive = withContext(Dispatchers.IO) { RpnProxyManager.isRpnActive() }
                return@LaunchedEffect
            }
            val nextRun = linkedMapOf<String, MutableMap<GoVpnAdapter.RemoteServiceType, Int?>>()
            val nextAddr =
                linkedMapOf<String, MutableMap<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>>()
            activeMap.forEach { (key, pair) ->
                val normKey = RemoteServiceConfig.normalizeServerKey(key.serverKey)
                nextRun.getOrPut(normKey) { linkedMapOf() }[key.type] = pair.first
                nextAddr.getOrPut(normKey) { linkedMapOf() }[key.type] = pair.second
            }
            runningByServer = nextRun
            addressesByServer = nextAddr
            if (nextRun.isEmpty()) {
                hasTunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
                isRpnActive = withContext(Dispatchers.IO) { RpnProxyManager.isRpnActive() }
                if (!hasTunnel || !isRpnActive) {
                    failedByServer = emptyMap()
                }
                return@LaunchedEffect
            }
        }
    }

    fun resolveConflictTitle(serverKey: String): String {
        val norm = RemoteServiceConfig.normalizeServerKey(serverKey)
        if (norm == RemoteServiceConfig.AUTO_KEY) return context.getString(R.string.server_settings_config_mode_auto)
        val match = servers.firstOrNull { keyOf(it) == norm }
        return if (match != null) titleOf(match) else norm
    }

    fun applyGlobalAbortResult(res: RemoteServiceStartResult) {
        runningByServer = emptyMap()
        addressesByServer = emptyMap()
        failedByServer = emptyMap()
        when (res) {
            RemoteServiceStartResult.NoTunnel -> {
                hasTunnel = false
                tvToast(context, context.getString(R.string.settings_socks5_vpn_disabled_error))
            }
            RemoteServiceStartResult.RpnInactive -> {
                isRpnActive = false
                tvToast(context, context.getString(R.string.rpn_remote_service_no_rpn))
            }
            RemoteServiceStartResult.NoWifi -> {
                lanIp = ""
                tvToast(context, context.getString(R.string.tv_remote_svc_no_lan))
            }
            is RemoteServiceStartResult.Started,
            RemoteServiceStartResult.ServerUnavailable,
            RemoteServiceStartResult.Failed -> Unit
        }
    }

    fun startServer(
        config: CountryConfig,
        targetMode: RemoteServiceMode,
        stopFirst: Boolean,
    ) {
        val serverKey = keyOf(config)
        if (!hasTunnel || !isRpnActive || isStoppingAll || serverKey in transitioningServers) return
        if (lanIp.isBlank()) {
            tvToast(context, context.getString(R.string.tv_remote_svc_no_lan))
            return
        }

        val resolved = linkedMapOf<GoVpnAdapter.RemoteServiceType, RemoteServiceConfig>()
        for (type in targetMode.types) {
            val cfg = persistentState.buildRemoteServiceConfig(serverKey, type)
            if (cfg == null) {
                tvToast(context, context.getString(R.string.rpn_remote_service_failed))
                return
            }
            resolved[type] = cfg
        }
        if (targetMode == RemoteServiceMode.BOTH) {
            val socks = resolved.getValue(GoVpnAdapter.RemoteServiceType.SOCKS5)
            val http = resolved.getValue(GoVpnAdapter.RemoteServiceType.HTTP)
            if (RemoteServiceConfig.hasPortConflict(socks.port, http.port)) {
                tvToast(context, context.getString(R.string.rpn_remote_service_error_same_port))
                return
            }
        }

        transitioningServers = transitioningServers + serverKey
        stoppingServers = stoppingServers - serverKey

        scope.launch {
            val conflictMessage = withContext(Dispatchers.IO) {
                val runningPorts = linkedMapOf<GoVpnAdapter.RemoteServiceKey, Int>()
                VpnController.getActiveRemoteServices().forEach { (k, pair) ->
                    if (stopFirst && RemoteServiceConfig.normalizeServerKey(k.serverKey) == serverKey) {
                        return@forEach
                    }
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
                    val conflict = RemoteServiceConfig.findPortConflict(
                        targetServerKey = serverKey,
                        targetType = type,
                        port = resolved.getValue(type).port,
                        configuredPorts = configured,
                        runningPorts = runningPorts,
                    )
                    if (conflict != null) {
                        val title = resolveConflictTitle(conflict.serverKey)
                        val typeLabel = context.getString(
                            if (conflict.type == GoVpnAdapter.RemoteServiceType.SOCKS5) {
                                R.string.lbl_socks5
                            } else {
                                R.string.lbl_http
                            },
                        )
                        return@withContext context.getString(
                            R.string.two_argument_colon,
                            context.getString(R.string.settings_http_proxy_error_text2),
                            context.getString(R.string.two_argument_parenthesis, title, typeLabel),
                        )
                    }
                }
                null
            }

            if (conflictMessage != null) {
                transitioningServers = transitioningServers - serverKey
                tvToast(context, conflictMessage)
                return@launch
            }

            modes = modes + (serverKey to targetMode)
            failedByServer = failedByServer - serverKey
            if (stopFirst) {
                runningByServer = runningByServer - serverKey
                addressesByServer = addressesByServer - serverKey
                withContext(Dispatchers.IO) {
                    runCatching { VpnController.stopRemoteServicesForServer(serverKey) }
                }
            }

            val started = linkedMapOf<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>()
            val failedTypes = linkedSetOf<GoVpnAdapter.RemoteServiceType>()
            var abortResult: RemoteServiceStartResult? = null
            var verifiedLan = ""
            for (type in targetMode.types) {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        VpnController.startRemoteService(type, resolved.getValue(type), serverKey)
                    }.getOrDefault(RemoteServiceStartResult.Failed)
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
                withContext(Dispatchers.IO) {
                    runCatching { VpnController.stopRemoteServicesForServer(serverKey) }
                }
            } else if (abortResult != null) {
                withContext(Dispatchers.IO) {
                    runCatching { VpnController.stopAllRemoteServices() }
                }
            }

            transitioningServers = transitioningServers - serverKey
            when (val abort = abortResult) {
                RemoteServiceStartResult.NoTunnel,
                RemoteServiceStartResult.RpnInactive,
                RemoteServiceStartResult.NoWifi -> applyGlobalAbortResult(abort)
                RemoteServiceStartResult.ServerUnavailable -> {
                    runningByServer = runningByServer - serverKey
                    addressesByServer = addressesByServer - serverKey
                    failedByServer = failedByServer - serverKey
                    tvToast(context, context.getString(R.string.rpn_remote_service_not_ok))
                }
                null,
                is RemoteServiceStartResult.Started,
                RemoteServiceStartResult.Failed -> {
                    hasTunnel = true
                    isRpnActive = true
                    if (verifiedLan.isNotEmpty()) lanIp = verifiedLan
                    runningByServer = if (started.isNotEmpty()) {
                        runningByServer + (serverKey to started.keys.associateWith { null })
                    } else {
                        runningByServer - serverKey
                    }
                    addressesByServer = if (started.isNotEmpty()) {
                        addressesByServer + (serverKey to started)
                    } else {
                        addressesByServer - serverKey
                    }
                    failedByServer = if (failedTypes.isNotEmpty()) {
                        tvToast(context, context.getString(R.string.rpn_remote_service_failed))
                        failedByServer + (serverKey to failedTypes)
                    } else {
                        failedByServer - serverKey
                    }
                }
            }
            reloadKey++
        }
    }

    fun stopServer(serverKey: String) {
        if (isStoppingAll || serverKey in transitioningServers) return
        transitioningServers = transitioningServers + serverKey
        stoppingServers = stoppingServers + serverKey
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { VpnController.stopRemoteServicesForServer(serverKey) }
            }
            transitioningServers = transitioningServers - serverKey
            stoppingServers = stoppingServers - serverKey
            runningByServer = runningByServer - serverKey
            addressesByServer = addressesByServer - serverKey
            failedByServer = failedByServer - serverKey
            reloadKey++
        }
    }

    fun stopAll() {
        if (isStoppingAll || transitioningServers.isNotEmpty() || stoppingServers.isNotEmpty() || !anyRunning()) return
        isStoppingAll = true
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { VpnController.stopAllRemoteServices() }
            }
            isStoppingAll = false
            transitioningServers = emptySet()
            stoppingServers = emptySet()
            runningByServer = emptyMap()
            addressesByServer = emptyMap()
            failedByServer = emptyMap()
            reloadKey++
        }
    }

    val autoConfig = servers.firstOrNull { RemoteServiceConfig.isAutoServerKey(keyOf(it)) } ?: syntheticTvAutoServer()
    val addedServers = servers.filterNot { RemoteServiceConfig.isAutoServerKey(keyOf(it)) }
    val totalServers = servers.size.coerceAtLeast(1)
    val activeListeners = totalListeners()
    val addedListeners = addedServers.sumOf { runningByServer[keyOf(it)]?.size ?: 0 }
    val ready = hasTunnel && isRpnActive
    val hasRealWifi = RemoteServiceConfig.hasRealWifiIp(lanIp)
    val canStartOnNetwork = lanIp.isNotBlank()
    val autoKey = AUTO_SERVER_ID
    val autoTitle = titleOf(autoConfig)
    val autoMode = modes[autoKey] ?: RemoteServiceMode.SOCKS5
    val autoRunMap = runningByServer[autoKey].orEmpty()
    val autoAddrMap = addressesByServer[autoKey].orEmpty()
    val autoFailed = failedByServer[autoKey].orEmpty()
    val autoRunning = autoRunMap.isNotEmpty()
    val autoBusy = isStoppingAll || autoKey in transitioningServers
    val autoStopping = isStoppingAll || autoKey in stoppingServers

    val heroStatusText = when {
        !hasTunnel && !autoRunning && !anyRunning() -> stringResource(R.string.settings_socks5_vpn_disabled_error)
        !isRpnActive && !autoRunning && !anyRunning() -> stringResource(R.string.rpn_remote_service_no_rpn)
        autoBusy && autoStopping -> stringResource(R.string.rpn_remote_service_hero_stopping)
        autoBusy -> stringResource(R.string.rpn_remote_service_hero_starting)
        autoRunning || anyRunning() -> {
            val runningCount = totalRunningServers()
            if (runningCount > 1 || !autoRunning) {
                stringResource(
                    R.string.two_argument_dot,
                    stringResource(R.string.rpn_remote_service_hero_listening),
                    stringResource(R.string.two_argument, runningCount.toString(), totalServers.toString()),
                )
            } else {
                stringResource(R.string.rpn_remote_service_hero_listening)
            }
        }
        !hasRealWifi -> stringResource(R.string.tv_remote_svc_no_lan)
        else -> stringResource(R.string.rpn_remote_service_hero_stopped)
    }
    val heroStatusSeverity = when {
        (!hasTunnel || !isRpnActive) && !autoRunning && !anyRunning() -> PillSeverity.ERROR
        isStoppingAll || autoBusy -> PillSeverity.WARNING
        autoRunning || anyRunning() -> PillSeverity.SUCCESS
        !hasRealWifi -> PillSeverity.ERROR
        else -> PillSeverity.NEUTRAL
    }
    val heroHint = when {
        !hasTunnel && !autoRunning && !anyRunning() -> stringResource(R.string.tv_remote_svc_no_tunnel_hint)
        !isRpnActive && !autoRunning && !anyRunning() -> stringResource(R.string.tv_remote_svc_no_rpn_hint)
        autoRunning -> stringResource(R.string.tv_remote_svc_listening_hint)
        !hasRealWifi -> stringResource(R.string.tv_remote_svc_no_lan_hint)
        else -> stringResource(autoMode.captionRes)
    }

    fun copyEndpointUrl(serverKey: String, type: GoVpnAdapter.RemoteServiceType) {
        scope.launch {
            val freshLan = withContext(Dispatchers.IO) {
                runCatching { VpnController.getRemoteServiceLanIp().orEmpty() }.getOrDefault("")
            }
            if (freshLan.isNotEmpty()) lanIp = freshLan
            val url = displayUrl(type, addressesByServer[serverKey]?.get(type), lanIp)
            if (url.isBlank()) {
                tvToast(context, context.getString(R.string.copy_failed_toast))
            } else {
                val copied = UIUtils.clipboardCopy(context, url, url)
                tvToast(
                    context,
                    context.getString(
                        if (copied) R.string.copied_clipboard else R.string.copy_failed_toast,
                    ),
                )
            }
        }
    }

    TvScreenScaffold(
        title = stringResource(
            R.string.two_argument_space,
            stringResource(R.string.rpn_remote_service_title),
            stringResource(R.string.lbl_experimental),
        ),
        subtitle = stringResource(R.string.tv_remote_svc_subtitle),
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 940.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
            ) {
                TvAutoSpotlightHero(
                    heroStatusText = heroStatusText,
                    heroStatusSeverity = heroStatusSeverity,
                    heroHint = heroHint,
                    ready = ready,
                    hasRealWifi = hasRealWifi,
                    canStartOnNetwork = canStartOnNetwork,
                    lanIp = lanIp,
                    autoTitle = autoTitle,
                    autoMode = autoMode,
                    autoRunning = autoRunning,
                    autoBusy = autoBusy,
                    autoStopping = autoStopping,
                    isStoppingAll = isStoppingAll,
                    transitioningAny = transitioningServers.isNotEmpty() || stoppingServers.isNotEmpty(),
                    activeListeners = activeListeners,
                    addedListeners = addedListeners,
                    portsSummary = tvPortsSummary(context, persistentState, autoKey, autoMode),
                    running = autoRunMap,
                    addresses = autoAddrMap,
                    failed = autoFailed,
                    onSelectMode = { nextMode ->
                        if (!ready || autoBusy || nextMode == autoMode) return@TvAutoSpotlightHero
                        if (autoRunning) {
                            startServer(autoConfig, nextMode, stopFirst = true)
                        } else {
                            modes = modes + (autoKey to nextMode)
                        }
                    },
                    onEditPorts = {
                        if (autoRunning) {
                            tvToast(context, context.getString(R.string.rpn_remote_service_settings_locked_hint))
                        } else {
                            editingPortsTarget = autoKey to autoTitle
                        }
                    },
                    onStartStop = {
                        if (autoRunning) {
                            stopServer(autoKey)
                        } else {
                            startServer(autoConfig, autoMode, stopFirst = false)
                        }
                    },
                    onStopAll = { stopAll() },
                    onCopyEndpoint = { type -> copyEndpointUrl(autoKey, type) },
                )

                val authLocked = anyRunning()
                val authClickable = ready && !isStoppingAll && transitioningServers.isEmpty()
                val globalUser = persistentState.getRemoteServiceGlobalUser()
                val hasGlobalAuth = persistentState.hasRemoteServiceGlobalAuth()
                Row(
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val authSummary = if (hasGlobalAuth) globalUser else stringResource(R.string.lbl_off)
                    val authBaseLabel = stringResource(
                        R.string.two_argument_colon,
                        stringResource(R.string.socks5_auth_title),
                        authSummary,
                    )
                    TvButton(
                        text = if (authLocked) {
                            stringResource(
                                R.string.two_argument_space,
                                stringResource(R.string.symbol_lock),
                                authBaseLabel,
                            )
                        } else {
                            authBaseLabel
                        },
                        onClick = {
                            if (authLocked) {
                                tvToast(context, context.getString(R.string.rpn_remote_service_settings_locked_hint))
                            } else {
                                showGlobalAuth = true
                            }
                        },
                        enabled = authClickable,
                        containerColor = TvColors.SurfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    )
                    TvButton(
                        text = if (activeLogCount > 0) {
                            "${stringResource(R.string.lbl_logs)} ($activeLogCount)"
                        } else {
                            stringResource(R.string.lbl_logs)
                        },
                        onClick = { navController.navigate("proxy/rpn-remote-service/logs") },
                        containerColor = TvColors.SurfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    )
                    TvButton(
                        text = stringResource(R.string.rpn_remote_service_info_action),
                        onClick = { showInfo = true },
                        containerColor = TvColors.SurfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    )
                }

                SettingSectionHeader(
                    pluralStringResource(R.plurals.server_count, addedServers.size, addedServers.size),
                )

                addedServers.forEach { config ->
                    val serverKey = keyOf(config)
                    val title = titleOf(config)
                    val subtitle = config.city.ifBlank { config.name.ifBlank { config.cc } }
                    val mode = modes[serverKey] ?: RemoteServiceMode.SOCKS5
                    val runMap = runningByServer[serverKey].orEmpty()
                    val addrMap = addressesByServer[serverKey].orEmpty()
                    val failedSet = failedByServer[serverKey].orEmpty()
                    val serverRunning = runMap.isNotEmpty()
                    val serverBusy = isStoppingAll || serverKey in transitioningServers
                    val serverStopping = isStoppingAll || serverKey in stoppingServers

                    TvServerRemoteCard(
                        flag = config.flagEmoji,
                        title = title,
                        subtitle = subtitle,
                        relayEnabled = config.hopEnabled,
                        mode = mode,
                        running = runMap,
                        addresses = addrMap,
                        failed = failedSet,
                        lanIp = lanIp,
                        portsSummary = tvPortsSummary(context, persistentState, serverKey, mode),
                        ready = ready,
                        busy = serverBusy,
                        stopping = serverStopping,
                        canStartOnNetwork = canStartOnNetwork,
                        onSelectMode = { nextMode ->
                            if (!ready || serverBusy || nextMode == mode) return@TvServerRemoteCard
                            if (serverRunning) {
                                startServer(config, nextMode, stopFirst = true)
                            } else {
                                modes = modes + (serverKey to nextMode)
                            }
                        },
                        onStartStop = {
                            if (serverRunning) {
                                stopServer(serverKey)
                            } else {
                                startServer(config, mode, stopFirst = false)
                            }
                        },
                        onEditPorts = {
                            if (serverRunning) {
                                tvToast(context, context.getString(R.string.rpn_remote_service_settings_locked_hint))
                            } else {
                                editingPortsTarget = serverKey to title
                            }
                        },
                        onCopyEndpoint = { type -> copyEndpointUrl(serverKey, type) },
                    )
                }

                if (addedServers.isEmpty()) {
                    Text(
                        text = stringResource(R.string.server_selection_max_info),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Spacer(Modifier.height(24.dp))
            }
        }
    }

    editingPortsTarget?.let { (targetKey, targetTitle) ->
        RemoteServicePortsDialog(
            context = context,
            persistentState = persistentState,
            serverKey = targetKey,
            serverTitle = targetTitle,
            servers = servers,
            initialType = (modes[targetKey] ?: RemoteServiceMode.SOCKS5).types.first(),
            onDismiss = {
                editingPortsTarget = null
                reloadKey++
            },
        )
    }

    if (showGlobalAuth) {
        RemoteServiceGlobalAuthDialog(
            context = context,
            persistentState = persistentState,
            onDismiss = {
                showGlobalAuth = false
                reloadKey++
            },
        )
    }

    if (showInfo) {
        TvSheetDialog(
            title = stringResource(R.string.rpn_remote_service_info_title),
            onDismiss = { showInfo = false },
            dismissLabel = stringResource(R.string.lbl_dismiss),
        ) {
            Text(
                text = stringResource(R.string.rpn_remote_service_info_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvAutoSpotlightHero(
    heroStatusText: String,
    heroStatusSeverity: PillSeverity,
    heroHint: String,
    ready: Boolean,
    hasRealWifi: Boolean,
    canStartOnNetwork: Boolean,
    lanIp: String,
    autoTitle: String,
    autoMode: RemoteServiceMode,
    autoRunning: Boolean,
    autoBusy: Boolean,
    autoStopping: Boolean,
    isStoppingAll: Boolean,
    transitioningAny: Boolean,
    activeListeners: Int,
    addedListeners: Int,
    portsSummary: String,
    running: Map<GoVpnAdapter.RemoteServiceType, Int?>,
    addresses: Map<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>,
    failed: Set<GoVpnAdapter.RemoteServiceType>,
    onSelectMode: (RemoteServiceMode) -> Unit,
    onEditPorts: () -> Unit,
    onStartStop: () -> Unit,
    onStopAll: () -> Unit,
    onCopyEndpoint: (GoVpnAdapter.RemoteServiceType) -> Unit,
) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Hero,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Hero),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        TvStatusPill(
                            text = heroStatusText,
                            active = heroStatusSeverity != PillSeverity.NEUTRAL,
                            severity = heroStatusSeverity,
                        )
                    }
                    if (ready) {
                        TvStatusPill(
                            text = if (hasRealWifi) {
                                stringResource(
                                    R.string.two_argument_dot,
                                    stringResource(R.string.tv_remote_svc_lan_label),
                                    lanIp,
                                )
                            } else {
                                stringResource(R.string.tv_remote_svc_no_lan)
                            },
                            active = hasRealWifi,
                            severity = if (hasRealWifi) PillSeverity.SUCCESS else PillSeverity.ERROR,
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = "\uD83C\uDF10", style = MaterialTheme.typography.headlineMedium)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = autoTitle,
                            style = MaterialTheme.typography.headlineSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val autoStatusLabel = when {
                            autoBusy && autoStopping -> stringResource(R.string.rpn_remote_service_hero_stopping)
                            autoBusy -> stringResource(R.string.rpn_remote_service_hero_starting)
                            autoRunning -> stringResource(R.string.rpn_remote_service_hero_listening)
                            else -> stringResource(R.string.lbl_stopped)
                        }
                        Text(
                            text = "${stringResource(R.string.lbl_default)} · $autoStatusLabel · $portsSummary",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TvButton(
                        text = if (autoRunning) {
                            stringResource(
                                R.string.two_argument_space,
                                stringResource(R.string.symbol_lock),
                                stringResource(R.string.settings_socks5_dialog_hint_port),
                            )
                        } else {
                            stringResource(R.string.settings_socks5_dialog_hint_port)
                        },
                        onClick = onEditPorts,
                        enabled = ready && !autoBusy,
                        containerColor = TvColors.SurfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RemoteServiceMode.entries.forEach { m ->
                        TvSelectableChip(
                            label = stringResource(m.labelRes),
                            selected = autoMode == m,
                            enabled = ready && !autoBusy,
                            onClick = { onSelectMode(m) },
                        )
                    }
                }

                Text(
                    text = heroHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                TvRemoteEndpointsBox(
                    running = running,
                    addresses = addresses,
                    failed = failed,
                    lanIp = lanIp,
                    onCopyEndpoint = onCopyEndpoint,
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TvButton(
                        text = when {
                            autoBusy && autoStopping -> stringResource(R.string.rpn_remote_service_hero_stopping)
                            autoBusy -> stringResource(R.string.rpn_remote_service_hero_starting)
                            autoRunning -> stringResource(R.string.always_on_dialog_positive)
                            else -> stringResource(R.string.rpn_remote_service_start)
                        },
                        onClick = onStartStop,
                        enabled = !autoBusy && !transitioningAny && (autoRunning || (ready && canStartOnNetwork)),
                        destructive = autoRunning,
                    )
                    if (addedListeners > 0) {
                        TvButton(
                            text = stringResource(
                                R.string.two_argument_parenthesis,
                                stringResource(
                                    R.string.two_argument_space,
                                    stringResource(R.string.always_on_dialog_positive),
                                    stringResource(R.string.lbl_all),
                                ),
                                activeListeners.toString(),
                            ),
                            onClick = onStopAll,
                            enabled = !isStoppingAll && !transitioningAny,
                            destructive = true,
                        )
                    }
                }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvServerRemoteCard(
    flag: String,
    title: String,
    subtitle: String,
    relayEnabled: Boolean,
    mode: RemoteServiceMode,
    running: Map<GoVpnAdapter.RemoteServiceType, Int?>,
    addresses: Map<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>,
    failed: Set<GoVpnAdapter.RemoteServiceType>,
    lanIp: String,
    portsSummary: String,
    ready: Boolean,
    busy: Boolean,
    stopping: Boolean,
    canStartOnNetwork: Boolean,
    onSelectMode: (RemoteServiceMode) -> Unit,
    onStartStop: () -> Unit,
    onEditPorts: () -> Unit,
    onCopyEndpoint: (GoVpnAdapter.RemoteServiceType) -> Unit,
) {
    val isRunning = running.isNotEmpty()
    androidx.tv.material3.Surface(
        shape = TvShapes.Large,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Large),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = flag, style = MaterialTheme.typography.headlineSmall)
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (relayEnabled) {
                            TvStatusPill(
                                text = stringResource(R.string.cd_dns_crypt_relay_heading),
                                active = true,
                                severity = PillSeverity.NEUTRAL,
                            )
                        }
                    }
                    Text(
                        text = "$subtitle · $portsSummary",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TvStatusPill(
                    text = when {
                        busy && stopping -> stringResource(R.string.rpn_remote_service_hero_stopping)
                        busy -> stringResource(R.string.rpn_remote_service_hero_starting)
                        isRunning -> stringResource(R.string.rpn_remote_service_hero_listening)
                        else -> stringResource(R.string.rpn_remote_service_hero_stopped)
                    },
                    active = isRunning || busy,
                    severity = when {
                        busy -> PillSeverity.WARNING
                        isRunning && failed.isEmpty() -> PillSeverity.SUCCESS
                        failed.isNotEmpty() -> PillSeverity.ERROR
                        else -> PillSeverity.NEUTRAL
                    },
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    modifier = Modifier.weight(1f),
                ) {
                    RemoteServiceMode.entries.forEach { m ->
                        TvSelectableChip(
                            label = stringResource(m.labelRes),
                            selected = mode == m,
                            enabled = ready && !busy,
                            onClick = { onSelectMode(m) },
                        )
                    }
                }
                TvButton(
                    text = if (isRunning) {
                        stringResource(
                            R.string.two_argument_space,
                            stringResource(R.string.symbol_lock),
                            stringResource(R.string.settings_socks5_dialog_hint_port),
                        )
                    } else {
                        stringResource(R.string.settings_socks5_dialog_hint_port)
                    },
                    onClick = onEditPorts,
                    enabled = ready && !busy,
                    containerColor = TvColors.SurfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
                TvButton(
                    text = stringResource(
                        if (isRunning) R.string.always_on_dialog_positive else R.string.rpn_remote_service_start,
                    ),
                    onClick = onStartStop,
                    enabled = !busy && (isRunning || (ready && canStartOnNetwork)),
                    destructive = isRunning,
                )
            }

            TvRemoteEndpointsBox(
                running = running,
                addresses = addresses,
                failed = failed,
                lanIp = lanIp,
                onCopyEndpoint = onCopyEndpoint,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvRemoteEndpointsBox(
    running: Map<GoVpnAdapter.RemoteServiceType, Int?>,
    addresses: Map<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>,
    failed: Set<GoVpnAdapter.RemoteServiceType>,
    lanIp: String,
    onCopyEndpoint: (GoVpnAdapter.RemoteServiceType) -> Unit,
) {
    val displayedTypes = GoVpnAdapter.RemoteServiceType.entries.filter {
        running.containsKey(it) || it in failed
    }
    if (displayedTypes.isEmpty()) return

    androidx.tv.material3.Surface(
        shape = TvShapes.Medium,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            displayedTypes.forEach { displayedType ->
                val isFailed = displayedType in failed
                val status = running[displayedType]
                val url = displayUrl(displayedType, addresses[displayedType], lanIp)
                val typeLabel = stringResource(
                    if (displayedType == GoVpnAdapter.RemoteServiceType.SOCKS5) {
                        R.string.lbl_socks5
                    } else {
                        R.string.lbl_http
                    },
                )
                val statusText = when {
                    isFailed -> stringResource(R.string.rpn_remote_service_failed)
                    status == GoVpnAdapter.SVC_OK -> stringResource(R.string.dns_connected)
                    status == GoVpnAdapter.SVC_NOT_OK -> stringResource(R.string.rpn_remote_service_not_ok)
                    else -> stringResource(R.string.rpn_remote_service_waiting)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = typeLabel,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (isFailed) TvColors.Error else TvColors.Primary,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = url.ifBlank { stringResource(R.string.rpn_remote_service_no_addr) },
                            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!isFailed) {
                        TvButton(
                            text = stringResource(R.string.dns_info_neutral),
                            onClick = { onCopyEndpoint(displayedType) },
                            containerColor = TvColors.SurfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RemoteServicePortsDialog(
    context: Context,
    persistentState: PersistentState,
    serverKey: String,
    serverTitle: String,
    servers: List<CountryConfig>,
    initialType: GoVpnAdapter.RemoteServiceType,
    onDismiss: () -> Unit,
) {
    var selected by remember { mutableStateOf(initialType) }
    var socksPort by rememberSaveable(serverKey) {
        mutableStateOf(portText(persistentState.getRemoteServicePort(serverKey, GoVpnAdapter.RemoteServiceType.SOCKS5)))
    }
    var httpPort by rememberSaveable(serverKey) {
        mutableStateOf(portText(persistentState.getRemoteServicePort(serverKey, GoVpnAdapter.RemoteServiceType.HTTP)))
    }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun parseOrReport(type: GoVpnAdapter.RemoteServiceType): Int? {
        val raw = if (type == GoVpnAdapter.RemoteServiceType.SOCKS5) socksPort.trim() else httpPort.trim()
        val parsed = RemoteServiceConfig.parsePort(raw)
        if (parsed == null) {
            error = context.getString(
                if (raw.toIntOrNull() == null) {
                    R.string.settings_http_proxy_error_text2
                } else {
                    R.string.settings_http_proxy_error_text1
                },
            )
            selected = type
        }
        return parsed
    }

    fun resolveConflictTitle(conflictKey: String): String {
        val norm = RemoteServiceConfig.normalizeServerKey(conflictKey)
        if (norm == RemoteServiceConfig.AUTO_KEY) return context.getString(R.string.server_settings_config_mode_auto)
        val match = servers.firstOrNull {
            RemoteServiceConfig.normalizeServerKey(it.key.ifBlank { it.id }) == norm
        }
        return match?.countryName?.ifBlank { match.name.ifBlank { norm } } ?: norm
    }

    fun save() {
        if (saving) return
        val active = selected
        val other = if (active == GoVpnAdapter.RemoteServiceType.SOCKS5) {
            GoVpnAdapter.RemoteServiceType.HTTP
        } else {
            GoVpnAdapter.RemoteServiceType.SOCKS5
        }
        val activePort = parseOrReport(active) ?: return
        val otherPort = parseOrReport(other) ?: return
        val s5 = if (active == GoVpnAdapter.RemoteServiceType.SOCKS5) activePort else otherPort
        val h = if (active == GoVpnAdapter.RemoteServiceType.HTTP) activePort else otherPort

        if (RemoteServiceConfig.hasPortConflict(s5, h)) {
            error = context.getString(R.string.rpn_remote_service_error_same_port)
            return
        }

        saving = true
        scope.launch {
            val conflictError = withContext(Dispatchers.IO) {
                val enabledKeys = RpnProxyManager.getEnabledConfigs()
                    .map { RemoteServiceConfig.normalizeServerKey(it.key) }
                    .toSet()
                val activeServerKeys = enabledKeys + RemoteServiceConfig.AUTO_KEY + serverKey
                val configured = persistentState.getAllRemoteServicePorts()
                    .filterKeys { it in activeServerKeys }
                    .toMutableMap()
                configured[serverKey] = RemoteServicePortPair(s5, h)

                val runningPorts = linkedMapOf<GoVpnAdapter.RemoteServiceKey, Int>()
                VpnController.getActiveRemoteServices().forEach { (k, pair) ->
                    val bound = pair.second.port.toIntOrNull()
                    if (bound != null && bound in RemoteServiceConfig.MIN_PORT..RemoteServiceConfig.MAX_PORT) {
                        runningPorts[k] = bound
                    }
                }

                for (checkType in listOf(active, other)) {
                    val candidate = if (checkType == GoVpnAdapter.RemoteServiceType.SOCKS5) s5 else h
                    val conflict = RemoteServiceConfig.findPortConflict(
                        targetServerKey = serverKey,
                        targetType = checkType,
                        port = candidate,
                        configuredPorts = configured,
                        runningPorts = runningPorts,
                    )
                    if (conflict != null) {
                        val title = resolveConflictTitle(conflict.serverKey)
                        val typeLabel = context.getString(
                            if (conflict.type == GoVpnAdapter.RemoteServiceType.SOCKS5) {
                                R.string.lbl_socks5
                            } else {
                                R.string.lbl_http
                            },
                        )
                        val msg = context.getString(
                            R.string.two_argument_colon,
                            context.getString(R.string.settings_http_proxy_error_text2),
                            context.getString(R.string.two_argument_parenthesis, title, typeLabel),
                        )
                        return@withContext checkType to msg
                    }
                }
                null
            }
            saving = false
            if (conflictError != null) {
                selected = conflictError.first
                error = conflictError.second
                return@launch
            }
            withContext(Dispatchers.IO) {
                persistentState.setRemoteServicePorts(serverKey, s5, h)
            }
            onDismiss()
        }
    }

    TvSheetDialog(
        title = stringResource(
            R.string.two_argument_dot,
            serverTitle,
            stringResource(R.string.lbl_listen_port),
        ),
        onDismiss = onDismiss,
        confirmLabel = stringResource(R.string.lbl_save),
        onConfirm = { save() },
        dismissLabel = stringResource(R.string.lbl_cancel),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
            GoVpnAdapter.RemoteServiceType.entries.forEach { type ->
                TvSelectableChip(
                    label = stringResource(
                        if (type == GoVpnAdapter.RemoteServiceType.SOCKS5) {
                            R.string.lbl_socks5
                        } else {
                            R.string.lbl_http
                        },
                    ),
                    selected = selected == type,
                    onClick = {
                        selected = type
                        error = null
                    },
                )
            }
        }
        Text(
            text = stringResource(R.string.lbl_optional),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val isSocks = selected == GoVpnAdapter.RemoteServiceType.SOCKS5
        androidx.compose.material3.OutlinedTextField(
            value = if (isSocks) socksPort else httpPort,
            onValueChange = {
                if (isSocks) socksPort = it else httpPort = it
                error = null
            },
            label = {
                Text(
                    stringResource(
                        R.string.two_argument_space,
                        stringResource(R.string.settings_socks5_dialog_hint_port),
                        stringResource(R.string.lbl_auto),
                    ),
                )
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            isError = error != null,
            colors = TvSurfaceStyles.outlinedTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        val globalUser = persistentState.getRemoteServiceGlobalUser()
        Text(
            text = if (globalUser.isNotBlank() && persistentState.hasRemoteServiceGlobalAuth()) {
                stringResource(
                    R.string.two_argument_dot,
                    stringResource(R.string.dc_global_heading),
                    stringResource(R.string.socks5_auth_user, globalUser),
                )
            } else {
                stringResource(R.string.socks5_auth_none)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        error?.let {
            Text(text = it, color = TvColors.Error, style = MaterialTheme.typography.bodySmall)
        }
        TvButton(
            text = stringResource(R.string.lbl_reset),
            onClick = {
                if (isSocks) socksPort = "" else httpPort = ""
                error = null
            },
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RemoteServiceGlobalAuthDialog(
    context: Context,
    persistentState: PersistentState,
    onDismiss: () -> Unit,
) {
    var authEnabled by rememberSaveable { mutableStateOf(persistentState.hasRemoteServiceGlobalAuth()) }
    var user by rememberSaveable { mutableStateOf(persistentState.getRemoteServiceGlobalUser()) }
    var password by remember { mutableStateOf(persistentState.getRemoteServiceGlobalPassword()) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun save() {
        val trimmedUser = user.trim()
        val cfg = RemoteServiceConfig(
            port = RemoteServiceConfig.AUTO_PORT,
            userName = if (authEnabled) trimmedUser else "",
            password = if (authEnabled) password else "",
        )
        if (!cfg.isAuthValid(authEnabled)) {
            error = context.getString(R.string.rpn_remote_service_error_credentials)
            return
        }
        scope.launch {
            withContext(Dispatchers.IO) {
                if (authEnabled) {
                    persistentState.setRemoteServiceGlobalAuth(trimmedUser, password)
                } else {
                    persistentState.setRemoteServiceGlobalAuth("", "")
                }
            }
            onDismiss()
        }
    }

    TvSheetDialog(
        title = stringResource(R.string.socks5_auth_title),
        onDismiss = onDismiss,
        confirmLabel = stringResource(R.string.lbl_save),
        onConfirm = { save() },
        dismissLabel = stringResource(R.string.lbl_cancel),
    ) {
        Text(
            text = stringResource(R.string.dc_global_heading),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SettingToggleRow(
            title = stringResource(R.string.socks5_auth_title),
            description = stringResource(R.string.dc_global_heading),
            checked = authEnabled,
            onCheckedChange = { on ->
                authEnabled = on
                if (!on) {
                    user = ""
                    password = ""
                }
                error = null
            },
            modifier = Modifier.fillMaxWidth(),
        )
        if (authEnabled) {
            androidx.compose.material3.OutlinedTextField(
                value = user,
                onValueChange = {
                    user = it
                    error = null
                },
                label = { Text(stringResource(R.string.settings_dns_proxy_dialog_username)) },
                singleLine = true,
                isError = error != null,
                colors = TvSurfaceStyles.outlinedTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            androidx.compose.material3.OutlinedTextField(
                value = password,
                onValueChange = {
                    password = it
                    error = null
                },
                label = { Text(stringResource(R.string.settings_dns_proxy_dialog_password)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                isError = error != null,
                colors = TvSurfaceStyles.outlinedTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        error?.let {
            Text(text = it, color = TvColors.Error, style = MaterialTheme.typography.bodySmall)
        }
        TvButton(
            text = stringResource(R.string.lbl_reset),
            onClick = {
                authEnabled = false
                user = ""
                password = ""
                error = null
            },
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun syntheticTvAutoServer(): CountryConfig = CountryConfig(
    id = AUTO_SERVER_ID,
    cc = AUTO_SERVER_ID,
    name = AUTO_SERVER_ID,
    address = AUTO_SERVER_ID,
    city = AUTO_SERVER_ID,
    key = AUTO_SERVER_ID,
    isActive = true,
    isEnabled = true,
)

private suspend fun loadTvDisplayServers(): List<CountryConfig> {
    val auto = RpnProxyManager.getAutoServer() ?: syntheticTvAutoServer()
    val added = RpnProxyManager.getEnabledConfigs()
        .asSequence()
        .filter { it.isActive && !RemoteServiceConfig.isAutoServerKey(it.key) }
        .distinctBy { RemoteServiceConfig.normalizeServerKey(it.key) }
        .sortedBy { it.countryName }
        .take(RpnProxyManager.MAX_WIN_SERVERS)
        .toList()
    return listOf(auto) + added
}

private fun portText(port: Int): String =
    if (port == RemoteServiceConfig.AUTO_PORT) "" else port.toString()

private fun tvPortsSummary(
    context: Context,
    persistentState: PersistentState,
    serverKey: String,
    mode: RemoteServiceMode,
): String {
    val socksPort = persistentState.getRemoteServicePort(serverKey, GoVpnAdapter.RemoteServiceType.SOCKS5)
    val httpPort = persistentState.getRemoteServicePort(serverKey, GoVpnAdapter.RemoteServiceType.HTTP)
    fun fmt(p: Int): String =
        if (p == RemoteServiceConfig.AUTO_PORT) context.getString(R.string.lbl_auto) else ":$p"

    return when (mode) {
        RemoteServiceMode.SOCKS5 -> context.getString(
            R.string.two_argument_colon,
            context.getString(R.string.lbl_socks5),
            if (socksPort == RemoteServiceConfig.AUTO_PORT) {
                context.getString(R.string.lbl_auto)
            } else {
                socksPort.toString()
            },
        )
        RemoteServiceMode.HTTP -> context.getString(
            R.string.two_argument_colon,
            context.getString(R.string.lbl_http),
            if (httpPort == RemoteServiceConfig.AUTO_PORT) {
                context.getString(R.string.lbl_auto)
            } else {
                httpPort.toString()
            },
        )
        RemoteServiceMode.BOTH -> context.getString(
            R.string.two_argument_dot,
            context.getString(R.string.two_argument_space, context.getString(R.string.lbl_socks5), fmt(socksPort)),
            context.getString(R.string.two_argument_space, context.getString(R.string.lbl_http), fmt(httpPort)),
        )
    }
}

private fun displayUrl(
    type: GoVpnAdapter.RemoteServiceType,
    info: GoVpnAdapter.RemoteServiceInfo?,
    lanIp: String,
): String {
    if (info == null || info.port.isEmpty() || lanIp.isBlank()) return ""
    val scheme = if (type == GoVpnAdapter.RemoteServiceType.SOCKS5) "socks5" else "http"
    return RemoteServiceConfig.displayUrl(scheme, info.addr, info.port, lanIp)
}

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx, msg, Toast.LENGTH_LONG)
}
