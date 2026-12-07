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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.database.RemoteServiceLogRepository
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.net.go.RemoteServiceStartResult
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.tv.ui.common.TvStatusDot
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

/** Statuses are polled at the same cadence as the phone sheet. */
private const val STATUS_POLL_MS = 1_500L

/**
 * TV port of `RpnRemoteServiceBottomSheet`: runs SOCKS5, HTTP, or both
 * listeners bridged to the RPN WIN proxy so another device on the same
 * Wi-Fi network can proxy through this device.
 *
 * Lives in `tv/` (not `tvBilling`): it needs no billing classes.
 */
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

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnRemoteServiceScreen(navController: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val persistentState = koinInject<PersistentState>()
    val remoteServiceLogRepository = koinInject<RemoteServiceLogRepository>()
    val activeLogCount by remoteServiceLogRepository.activeCount().collectAsImmutableState(0)

    var mode by remember { mutableStateOf(RemoteServiceMode.SOCKS5) }
    var running by remember { mutableStateOf<Map<GoVpnAdapter.RemoteServiceType, Int?>>(emptyMap()) }
    var addresses by remember {
        mutableStateOf<Map<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>>(emptyMap())
    }
    var failed by remember { mutableStateOf<Set<GoVpnAdapter.RemoteServiceType>>(emptySet()) }
    var hasTunnel by remember { mutableStateOf(false) }
    var isRpnActive by remember { mutableStateOf(true) }
    var transitioning by remember { mutableStateOf(false) }
    var lanIp by remember { mutableStateOf("") }
    var showSettings by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableStateOf(0) }

    fun anyRunning(): Boolean = running.isNotEmpty()

    // probe(): tunnel, RPN state, active service statuses, Wi-Fi LAN IP. Runs on entry
    // and after settings or start/stop transitions.
    LaunchedEffect(Unit, reloadKey) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val tunnel = VpnController.hasTunnel()
                val rpn = RpnProxyManager.isRpnActive()
                val live = linkedMapOf<GoVpnAdapter.RemoteServiceType, Int?>()
                for (type in GoVpnAdapter.RemoteServiceType.entries) {
                    val status = VpnController.remoteServiceStatus(type)
                    if (status != null && !GoVpnAdapter.isRemoteServiceStopped(status)) {
                        live[type] = status
                    }
                }
                val infos = live.keys.mapNotNull { type ->
                    VpnController.remoteServiceInfo(type)?.let { type to it }
                }.toMap()
                val ip = VpnController.getRemoteServiceLanIp().orEmpty()
                listOf(tunnel, rpn, live, infos, ip)
            }.getOrNull()
        }
        if (result != null) {
            hasTunnel = result[0] as Boolean
            isRpnActive = result[1] as Boolean
            @Suppress("UNCHECKED_CAST")
            val live = result[2] as Map<GoVpnAdapter.RemoteServiceType, Int?>
            @Suppress("UNCHECKED_CAST")
            val infos = result[3] as Map<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>
            running = live
            addresses = infos
            when {
                live.containsKey(GoVpnAdapter.RemoteServiceType.SOCKS5) &&
                    live.containsKey(GoVpnAdapter.RemoteServiceType.HTTP) -> mode = RemoteServiceMode.BOTH
                live.containsKey(GoVpnAdapter.RemoteServiceType.HTTP) -> mode = RemoteServiceMode.HTTP
                live.containsKey(GoVpnAdapter.RemoteServiceType.SOCKS5) -> mode = RemoteServiceMode.SOCKS5
            }
            failed = emptySet()
            lanIp = result[4] as String
        }
    }

    // pollStatus(): a null/stopped status or lost Wi-Fi clears running state;
    // when nothing runs and prerequisites are missing, reset.
    LaunchedEffect(running.keys.toSet()) {
        if (running.isEmpty()) return@LaunchedEffect
        while (isActive) {
            delay(STATUS_POLL_MS)
            val keys = running.keys.toList()
            if (keys.isEmpty()) return@LaunchedEffect
            val polled = withContext(Dispatchers.IO) {
                runCatching {
                    val ip = VpnController.getRemoteServiceLanIp().orEmpty()
                    val states = keys.associateWith { type ->
                        VpnController.remoteServiceStatus(type) to VpnController.remoteServiceInfo(type)
                    }
                    ip to states
                }.getOrNull()
            } ?: continue
            val (currentIp, states) = polled
            lanIp = currentIp
            if (currentIp.isEmpty()) {
                withContext(Dispatchers.IO) {
                    runCatching { VpnController.stopAllRemoteServices() }
                }
                running = emptyMap()
                addresses = emptyMap()
                failed = emptySet()
                hasTunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
                isRpnActive = withContext(Dispatchers.IO) { RpnProxyManager.isRpnActive() }
                return@LaunchedEffect
            }
            val nextRunning = running.toMutableMap()
            val nextAddresses = addresses.toMutableMap()
            for ((type, pair) in states) {
                val (status, info) = pair
                if (status == null || GoVpnAdapter.isRemoteServiceStopped(status)) {
                    if (GoVpnAdapter.isRemoteServiceStopped(status)) {
                        withContext(Dispatchers.IO) {
                            runCatching { VpnController.stopRemoteService(type) }
                        }
                    }
                    nextRunning.remove(type)
                    nextAddresses.remove(type)
                } else {
                    nextRunning[type] = status
                    if (info != null) {
                        nextAddresses[type] = info
                    }
                }
            }
            running = nextRunning
            addresses = nextAddresses
            if (nextRunning.isEmpty()) {
                hasTunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
                isRpnActive = withContext(Dispatchers.IO) { RpnProxyManager.isRpnActive() }
                if (!hasTunnel || !isRpnActive) {
                    failed = emptySet()
                }
                return@LaunchedEffect
            }
        }
    }

    fun configFor(type: GoVpnAdapter.RemoteServiceType): RemoteServiceConfig? {
        val isSocks5 = type == GoVpnAdapter.RemoteServiceType.SOCKS5
        val config = RemoteServiceConfig(
            port = if (isSocks5) persistentState.remoteSvcSocks5Port else persistentState.remoteSvcHttpPort,
            userName = (if (isSocks5) persistentState.remoteSvcSocks5User else persistentState.remoteSvcHttpUser).trim(),
            password = if (isSocks5) persistentState.remoteSvcSocks5Password else persistentState.remoteSvcHttpPassword,
        )
        return if (config.isValid) config else null
    }

    fun validateConfigsFor(
        targetMode: RemoteServiceMode,
    ): Map<GoVpnAdapter.RemoteServiceType, RemoteServiceConfig>? {
        val resolved = linkedMapOf<GoVpnAdapter.RemoteServiceType, RemoteServiceConfig>()
        for (type in targetMode.types) {
            val config = configFor(type)
            if (config == null) {
                tvToast(context, context.getString(R.string.rpn_remote_service_failed))
                return null
            }
            resolved[type] = config
        }
        if (targetMode == RemoteServiceMode.BOTH) {
            val socks = resolved.getValue(GoVpnAdapter.RemoteServiceType.SOCKS5)
            val http = resolved.getValue(GoVpnAdapter.RemoteServiceType.HTTP)
            if (RemoteServiceConfig.hasPortConflict(socks.port, http.port)) {
                tvToast(context, context.getString(R.string.rpn_remote_service_error_same_port))
                return null
            }
        }
        return resolved
    }

    fun applyAbortResult(res: RemoteServiceStartResult) {
        running = emptyMap()
        addresses = emptyMap()
        failed = emptySet()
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
                tvToast(context, context.getString(R.string.rpn_remote_service_no_wifi))
            }
            is RemoteServiceStartResult.Started,
            RemoteServiceStartResult.Failed -> Unit
        }
    }

    fun launchStart(
        targetMode: RemoteServiceMode,
        configs: Map<GoVpnAdapter.RemoteServiceType, RemoteServiceConfig>,
        stopFirst: Boolean,
    ) {
        transitioning = true
        if (stopFirst) {
            running = emptyMap()
            addresses = emptyMap()
            failed = emptySet()
            mode = targetMode
        } else {
            failed = emptySet()
        }
        scope.launch {
            if (stopFirst) {
                withContext(Dispatchers.IO) {
                    runCatching { VpnController.stopAllRemoteServices() }
                }
            }
            val started = linkedMapOf<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>()
            val failedTypes = linkedSetOf<GoVpnAdapter.RemoteServiceType>()
            var abortResult: RemoteServiceStartResult? = null
            var verifiedLan = ""
            for (type in targetMode.types) {
                val res = withContext(Dispatchers.IO) {
                    runCatching { VpnController.startRemoteService(type, configs.getValue(type)) }
                        .getOrDefault(RemoteServiceStartResult.Failed)
                }
                when (res) {
                    is RemoteServiceStartResult.Started -> {
                        started[type] = res.info
                        verifiedLan = res.lanIp
                    }
                    RemoteServiceStartResult.Failed -> failedTypes.add(type)
                    RemoteServiceStartResult.NoTunnel,
                    RemoteServiceStartResult.RpnInactive,
                    RemoteServiceStartResult.NoWifi -> {
                        abortResult = res
                        break
                    }
                }
            }
            if (abortResult != null) {
                withContext(Dispatchers.IO) {
                    runCatching { VpnController.stopAllRemoteServices() }
                }
            }
            transitioning = false
            if (abortResult != null) {
                applyAbortResult(abortResult)
            } else {
                hasTunnel = true
                isRpnActive = true
                if (verifiedLan.isNotEmpty()) {
                    lanIp = verifiedLan
                }
                running = started.keys.associateWith { null }
                addresses = started
                failed = failedTypes
                if (failedTypes.isNotEmpty()) {
                    tvToast(context, context.getString(R.string.rpn_remote_service_failed))
                }
            }
            reloadKey++
        }
    }

    fun startService(targetMode: RemoteServiceMode = mode) {
        if (transitioning || !hasTunnel || !isRpnActive) return
        if (lanIp.isBlank()) {
            tvToast(context, context.getString(R.string.rpn_remote_service_no_wifi))
            return
        }
        val configs = validateConfigsFor(targetMode) ?: return
        launchStart(targetMode, configs, stopFirst = false)
    }

    fun stopAll() {
        if (transitioning) return
        transitioning = true
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { VpnController.stopAllRemoteServices() }
            }
            transitioning = false
            running = emptyMap()
            addresses = emptyMap()
            failed = emptySet()
            reloadKey++
        }
    }

    fun onModeClicked(next: RemoteServiceMode) {
        if (transitioning || !hasTunnel || !isRpnActive || next == mode) return
        if (anyRunning()) {
            // validate the new mode's configs before stopping running services
            val configs = validateConfigsFor(next) ?: return
            launchStart(next, configs, stopFirst = true)
        } else {
            mode = next
        }
    }

    val heroTitle = when {
        !hasTunnel -> stringResource(R.string.settings_socks5_vpn_disabled_error)
        !isRpnActive -> stringResource(R.string.rpn_remote_service_no_rpn)
        transitioning -> stringResource(R.string.rpn_remote_service_hero_starting)
        anyRunning() -> stringResource(R.string.rpn_remote_service_hero_listening)
        lanIp.isBlank() -> stringResource(R.string.rpn_remote_service_no_wifi)
        else -> stringResource(R.string.rpn_remote_service_hero_stopped)
    }
    val heroHint = when {
        !hasTunnel -> stringResource(R.string.rpn_remote_service_no_tunnel_hint)
        !isRpnActive -> stringResource(R.string.rpn_remote_service_no_rpn_hint)
        transitioning || anyRunning() -> stringResource(R.string.rpn_remote_service_hero_listening_hint)
        lanIp.isBlank() -> stringResource(R.string.rpn_remote_service_no_wifi_hint)
        else -> stringResource(R.string.rpn_remote_service_hero_stopped_hint)
    }

    TvScreenScaffold(
        title = stringResource(R.string.rpn_remote_service_title),
        subtitle = stringResource(R.string.rpn_remote_service_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
            ) {
                TvStatusDot(
                    color = when {
                        !hasTunnel || !isRpnActive || lanIp.isBlank() -> MaterialTheme.colorScheme.error
                        anyRunning() && failed.isEmpty() -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Column {
                    Text(text = heroTitle, style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = heroHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SettingSectionHeader(stringResource(R.string.rpn_remote_service_section_proxy_type))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                RemoteServiceMode.entries.forEach { m ->
                    TvSelectableChip(
                        label = stringResource(m.labelRes),
                        selected = mode == m,
                        enabled = hasTunnel && isRpnActive && !transitioning,
                        onClick = { onModeClicked(m) },
                    )
                }
            }
            Text(
                text = stringResource(mode.captionRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Settings row: locked while the service runs or prerequisites are
            // missing, mirroring the phone sheet.
            val settingsLocked = !hasTunnel || !isRpnActive || transitioning || anyRunning()
            val settingsSummary = if (settingsLocked) {
                when {
                    !hasTunnel -> stringResource(R.string.settings_socks5_vpn_disabled_error)
                    !isRpnActive -> stringResource(R.string.rpn_remote_service_no_rpn)
                    else -> stringResource(R.string.rpn_remote_service_settings_locked_hint)
                }
            } else {
                settingsSummaryText(context, persistentState, mode)
            }
            SettingToggleRow(
                title = stringResource(R.string.title_settings),
                description = settingsSummary,
                checked = false,
                enabled = false,
                onCheckedChange = {},
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasTunnel && isRpnActive) {
                    TvButton(
                        text = if (anyRunning()) {
                            stringResource(R.string.always_on_dialog_positive)
                        } else {
                            stringResource(R.string.rpn_remote_service_start)
                        },
                        onClick = { if (anyRunning()) stopAll() else startService() },
                        enabled = !transitioning && (anyRunning() || lanIp.isNotBlank()),
                        destructive = anyRunning(),
                    )
                }
                if (!settingsLocked) {
                    TvButton(
                        text = "Edit settings",
                        onClick = { showSettings = true },
                    )
                }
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

            SettingSectionHeader("Endpoint")
            val displayedTypes = GoVpnAdapter.RemoteServiceType.entries.filter {
                running.containsKey(it) || it in failed
            }
            displayedTypes.forEach { displayedType ->
                val isFailed = displayedType in failed
                val status = if (displayedType in running) running[displayedType] else null
                val info = if (displayedType in running) addresses[displayedType] else null
                val url = displayUrl(displayedType, info, lanIp)
                val statusText = when {
                    isFailed -> stringResource(R.string.rpn_remote_service_failed)
                    status == GoVpnAdapter.SVC_OK -> stringResource(R.string.dns_connected)
                    status == GoVpnAdapter.SVC_NOT_OK -> stringResource(R.string.rpn_remote_service_not_ok)
                    else -> stringResource(R.string.rpn_remote_service_waiting)
                }
                val curlHint = context.getString(
                    if (displayedType == GoVpnAdapter.RemoteServiceType.SOCKS5) {
                        R.string.rpn_remote_service_hint_socks5
                    } else {
                        R.string.rpn_remote_service_hint_http
                    },
                    url.ifBlank { "<address>" },
                )
                EndpointCard(
                    label = displayedType.name,
                    url = url,
                    statusText = statusText,
                    failed = isFailed,
                    onCopy = {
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
                    },
                    curlHint = curlHint,
                )
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (showSettings) {
        RemoteServiceSettingsDialog(
            context = context,
            persistentState = persistentState,
            initialType = mode.types.first(),
            onDismiss = {
                showSettings = false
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
private fun EndpointCard(
    label: String,
    url: String,
    statusText: String,
    failed: Boolean,
    onCopy: () -> Unit,
    curlHint: String,
) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Medium,
        colors = SurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text = label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = url.ifBlank { stringResource(R.string.rpn_remote_service_no_addr) },
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = curlHint,
                style = MaterialTheme.typography.bodySmall,
            )
            TvButton(
                text = stringResource(R.string.dns_info_neutral),
                onClick = onCopy,
            )
        }
    }
}

/**
 * TV equivalent of `RpnRemoteServiceSettingsBottomSheet`: per-type
 * port and credentials drafts, validated on save with the phone's
 * rules; dismissing without Save discards.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RemoteServiceSettingsDialog(
    context: Context,
    persistentState: PersistentState,
    initialType: GoVpnAdapter.RemoteServiceType,
    onDismiss: () -> Unit,
) {
    var selected by remember { mutableStateOf(initialType) }
    var socksPort by rememberSaveable { mutableStateOf(portText(persistentState.remoteSvcSocks5Port)) }
    var socksUser by rememberSaveable { mutableStateOf(persistentState.remoteSvcSocks5User) }
    var socksPassword by rememberSaveable { mutableStateOf(persistentState.remoteSvcSocks5Password) }
    var socksAuthEnabled by rememberSaveable {
        mutableStateOf(socksUser.isNotBlank() || socksPassword.isNotBlank())
    }
    var httpPort by rememberSaveable { mutableStateOf(portText(persistentState.remoteSvcHttpPort)) }
    var httpUser by rememberSaveable { mutableStateOf(persistentState.remoteSvcHttpUser) }
    var httpPassword by rememberSaveable { mutableStateOf(persistentState.remoteSvcHttpPassword) }
    var httpAuthEnabled by rememberSaveable {
        mutableStateOf(httpUser.isNotBlank() || httpPassword.isNotBlank())
    }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun draft(type: GoVpnAdapter.RemoteServiceType): RemoteServiceConfig = when (type) {
        GoVpnAdapter.RemoteServiceType.SOCKS5 -> RemoteServiceConfig(
            port = RemoteServiceConfig.parsePort(socksPort.trim()) ?: -1,
            userName = socksUser.trim(),
            password = socksPassword,
        )
        GoVpnAdapter.RemoteServiceType.HTTP -> RemoteServiceConfig(
            port = RemoteServiceConfig.parsePort(httpPort.trim()) ?: -1,
            userName = httpUser.trim(),
            password = httpPassword,
        )
    }

    fun validateType(type: GoVpnAdapter.RemoteServiceType): Boolean {
        val portInput = if (type == GoVpnAdapter.RemoteServiceType.SOCKS5) socksPort else httpPort
        if (RemoteServiceConfig.parsePort(portInput.trim()) == null) {
            error = context.getString(
                if (portInput.trim().toIntOrNull() == null) {
                    R.string.settings_http_proxy_error_text2
                } else {
                    R.string.settings_http_proxy_error_text1
                },
            )
            selected = type
            return false
        }
        val config = draft(type)
        val authEnabled = if (type == GoVpnAdapter.RemoteServiceType.SOCKS5) {
            socksAuthEnabled
        } else {
            httpAuthEnabled
        }
        if (!config.isAuthComplete ||
            (authEnabled && (config.userName.isBlank() || config.password.isBlank()))
        ) {
            error = context.getString(R.string.rpn_remote_service_error_credentials)
            selected = type
            return false
        }
        return true
    }

    fun validate(): Boolean {
        val active = selected
        val other = if (active == GoVpnAdapter.RemoteServiceType.SOCKS5) {
            GoVpnAdapter.RemoteServiceType.HTTP
        } else {
            GoVpnAdapter.RemoteServiceType.SOCKS5
        }
        if (!validateType(active) || !validateType(other)) {
            return false
        }
        val socksConfig = draft(GoVpnAdapter.RemoteServiceType.SOCKS5)
        val httpConfig = draft(GoVpnAdapter.RemoteServiceType.HTTP)
        if (RemoteServiceConfig.hasPortConflict(socksConfig.port, httpConfig.port)) {
            error = context.getString(R.string.rpn_remote_service_error_same_port)
            return false
        }
        return true
    }

    fun save() {
        if (!validate()) return
        scope.launch {
            withContext(Dispatchers.IO) {
                val socks = draft(GoVpnAdapter.RemoteServiceType.SOCKS5)
                val http = draft(GoVpnAdapter.RemoteServiceType.HTTP)
                persistentState.remoteSvcSocks5Port = socks.port
                persistentState.remoteSvcSocks5User = socks.userName
                persistentState.remoteSvcSocks5Password = socks.password
                persistentState.remoteSvcHttpPort = http.port
                persistentState.remoteSvcHttpUser = http.userName
                persistentState.remoteSvcHttpPassword = http.password
            }
            onDismiss()
        }
    }

    TvSheetDialog(
        title = stringResource(R.string.title_settings),
        onDismiss = onDismiss,
        confirmLabel = stringResource(R.string.lbl_save),
        onConfirm = { save() },
        dismissLabel = stringResource(R.string.lbl_cancel),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
            GoVpnAdapter.RemoteServiceType.entries.forEach { type ->
                TvSelectableChip(
                    label = type.name,
                    selected = selected == type,
                    onClick = { selected = type },
                )
            }
        }
        Text(
            text = stringResource(R.string.lbl_optional),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val isSocks = selected == GoVpnAdapter.RemoteServiceType.SOCKS5
        val port = if (isSocks) socksPort else httpPort
        val user = if (isSocks) socksUser else httpUser
        val password = if (isSocks) socksPassword else httpPassword
        val authEnabled = if (isSocks) socksAuthEnabled else httpAuthEnabled
        SettingToggleRow(
            title = stringResource(R.string.socks5_auth_title),
            description = "",
            checked = authEnabled,
            onCheckedChange = { on ->
                if (isSocks) {
                    socksAuthEnabled = on
                    if (!on) {
                        socksUser = ""
                        socksPassword = ""
                    }
                } else {
                    httpAuthEnabled = on
                    if (!on) {
                        httpUser = ""
                        httpPassword = ""
                    }
                }
                error = null
            },
            modifier = Modifier.fillMaxWidth(),
        )
        androidx.compose.material3.OutlinedTextField(
            value = port,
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
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
            ),
            isError = error != null,
            colors = TvSurfaceStyles.outlinedTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        if (authEnabled) {
            androidx.compose.material3.OutlinedTextField(
                value = user,
                onValueChange = {
                    if (isSocks) socksUser = it else httpUser = it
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
                    if (isSocks) socksPassword = it else httpPassword = it
                    error = null
                },
                label = { Text(stringResource(R.string.settings_dns_proxy_dialog_password)) },
                singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                isError = error != null,
                colors = TvSurfaceStyles.outlinedTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        error?.let {
            Text(text = it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        TvButton(
            text = stringResource(R.string.lbl_reset),
            onClick = {
                if (isSocks) {
                    socksPort = portText(RemoteServiceConfig.AUTO_PORT)
                    socksAuthEnabled = false
                    socksUser = ""
                    socksPassword = ""
                } else {
                    httpPort = portText(RemoteServiceConfig.AUTO_PORT)
                    httpAuthEnabled = false
                    httpUser = ""
                    httpPassword = ""
                }
                error = null
            },
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun portText(port: Int): String = if (port == RemoteServiceConfig.AUTO_PORT) "" else port.toString()

private fun settingsSummaryText(
    context: Context,
    persistentState: PersistentState,
    mode: RemoteServiceMode,
): String {
    fun portSummary(port: Int): String = if (port == RemoteServiceConfig.AUTO_PORT) {
        context.getString(
            R.string.two_argument_space,
            context.getString(R.string.settings_socks5_dialog_hint_port),
            context.getString(R.string.lbl_auto),
        )
    } else {
        context.getString(
            R.string.two_argument_colon,
            context.getString(R.string.settings_socks5_dialog_hint_port),
            port.toString(),
        )
    }
    fun typeSummary(type: GoVpnAdapter.RemoteServiceType): String {
        val isSocks5 = type == GoVpnAdapter.RemoteServiceType.SOCKS5
        val port = if (isSocks5) persistentState.remoteSvcSocks5Port else persistentState.remoteSvcHttpPort
        val user = if (isSocks5) persistentState.remoteSvcSocks5User else persistentState.remoteSvcHttpUser
        val pass = if (isSocks5) persistentState.remoteSvcSocks5Password else persistentState.remoteSvcHttpPassword
        val portPart = portSummary(port)
        val authPart = if (user.isNotBlank() && pass.isNotBlank()) {
            context.getString(R.string.socks5_auth_user, user)
        } else {
            context.getString(R.string.socks5_auth_none)
        }
        return context.getString(R.string.two_argument_dot, portPart, authPart)
    }
    return when (mode) {
        RemoteServiceMode.SOCKS5 -> typeSummary(GoVpnAdapter.RemoteServiceType.SOCKS5)
        RemoteServiceMode.HTTP -> typeSummary(GoVpnAdapter.RemoteServiceType.HTTP)
        RemoteServiceMode.BOTH -> {
            val socksSummary = context.getString(
                R.string.two_argument_colon,
                context.getString(R.string.lbl_socks5),
                portSummary(persistentState.remoteSvcSocks5Port),
            )
            val httpSummary = context.getString(
                R.string.two_argument_colon,
                context.getString(R.string.lbl_http),
                portSummary(persistentState.remoteSvcHttpPort),
            )
            context.getString(R.string.two_argument_dot, socksSummary, httpSummary)
        }
    }
}

/** Returns scheme://<wifi-ip>:<port> when Wi-Fi is active; empty otherwise. */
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
