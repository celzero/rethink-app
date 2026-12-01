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
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.tv.ui.common.TvStatusDot
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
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
 * Debug-only TV port of `RpnRemoteServiceBottomSheet`: runs a SOCKS5 or
 * HTTP listener bridged to the RPN WIN proxy so another device on the
 * LAN can proxy through this one. The entry card and this screen are
 * gated on the same [com.celzero.bravedns.RethinkDnsApplication.DEBUG]
 * flag the backend checks (`startRemoteService` is a no-op outside
 * debug builds).
 *
 * Lives in `tv/` (not `tvBilling`): it needs no billing classes and is
 * useful on every TV variant in debug builds.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnRemoteServiceScreen(navController: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val persistentState = koinInject<PersistentState>()

    var mode by remember { mutableStateOf(GoVpnAdapter.RemoteServiceType.SOCKS5) }
    var runningType by remember { mutableStateOf<GoVpnAdapter.RemoteServiceType?>(null) }
    var runningStatus by remember { mutableStateOf<Int?>(null) }
    var runningInfo by remember { mutableStateOf<GoVpnAdapter.RemoteServiceInfo?>(null) }
    var hasTunnel by remember { mutableStateOf(false) }
    var transitioning by remember { mutableStateOf(false) }
    var lanIp by remember { mutableStateOf("") }
    var failedType by remember { mutableStateOf<GoVpnAdapter.RemoteServiceType?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableStateOf(0) }

    fun anyRunning(): Boolean = runningType != null

    // probe(): tunnel, active service status, LAN IP. Runs on entry and after
    // settings or start/stop transitions.
    LaunchedEffect(Unit, reloadKey) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val tunnel = VpnController.hasTunnel()
                var activeType: GoVpnAdapter.RemoteServiceType? = null
                var activeStatus: Int? = null
                for (type in GoVpnAdapter.RemoteServiceType.entries) {
                    val status = VpnController.remoteServiceStatus(type)
                    if (status != null && !GoVpnAdapter.isRemoteServiceStopped(status)) {
                        activeType = type
                        activeStatus = status
                        break
                    }
                }
                val info = activeType?.let { VpnController.remoteServiceInfo(it) }
                Triple(tunnel, activeType to activeStatus, info)
            }.getOrNull()
        }
        if (result != null) {
            hasTunnel = result.first
            runningType = result.second.first
            runningStatus = result.second.second
            runningInfo = result.third
            result.second.first?.let { mode = it }
            lanIp = Utilities.getLanIpv4().orEmpty()
        }
    }

    // pollStatus(): a null or stopped/ended status is cleared (and stopped
    // on the backend); when nothing runs and the tunnel is gone, reset.
    LaunchedEffect(runningType) {
        val activeType = runningType ?: return@LaunchedEffect
        while (isActive) {
            delay(STATUS_POLL_MS)
            val status = withContext(Dispatchers.IO) {
                runCatching { VpnController.remoteServiceStatus(activeType) }.getOrNull()
            }
            if (status == null || GoVpnAdapter.isRemoteServiceStopped(status)) {
                if (GoVpnAdapter.isRemoteServiceStopped(status)) {
                    withContext(Dispatchers.IO) {
                        runCatching { VpnController.stopRemoteService(activeType) }
                    }
                }
                runningType = null
                runningStatus = null
                runningInfo = null
                hasTunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
                if (!hasTunnel) {
                    failedType = null
                }
                return@LaunchedEffect
            }
            runningStatus = status
        }
    }

    fun configFor(selectedMode: GoVpnAdapter.RemoteServiceType = mode): RemoteServiceConfig? {
        val isSocks5 = selectedMode == GoVpnAdapter.RemoteServiceType.SOCKS5
        val config = RemoteServiceConfig(
            port = if (isSocks5) persistentState.remoteSvcSocks5Port else persistentState.remoteSvcHttpPort,
            userName = (if (isSocks5) persistentState.remoteSvcSocks5User else persistentState.remoteSvcHttpUser).trim(),
            password = if (isSocks5) persistentState.remoteSvcSocks5Password else persistentState.remoteSvcHttpPassword,
        )
        return if (config.isValid) config else null
    }

    fun startService(target: GoVpnAdapter.RemoteServiceType = mode) {
        if (transitioning || !hasTunnel) return
        val config = configFor(target)
        if (config == null) {
            tvToast(context, context.getString(R.string.rpn_remote_service_start_failure))
            return
        }
        transitioning = true
        failedType = null
        scope.launch {
            val info = withContext(Dispatchers.IO) {
                runCatching { VpnController.startRemoteService(target, config) }.getOrNull()
            }
            transitioning = false
            if (info != null) {
                runningType = target
                runningStatus = null
                runningInfo = info
                failedType = null
            } else {
                runningType = null
                runningStatus = null
                runningInfo = null
                failedType = target
                tvToast(context, context.getString(R.string.rpn_remote_service_start_failure))
            }
            reloadKey++
        }
    }

    fun stopAll() {
        if (transitioning) return
        transitioning = true
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { VpnController.stopAllRemoteServices() }
            }
            transitioning = false
            runningType = null
            runningStatus = null
            runningInfo = null
            failedType = null
            reloadKey++
        }
    }

    fun onModeClicked(next: GoVpnAdapter.RemoteServiceType) {
        if (transitioning || !hasTunnel || next == mode) return
        if (anyRunning()) {
            // validate the new type's config before stopping a running service
            val config = configFor(next)
            if (config == null) {
                tvToast(context, context.getString(R.string.rpn_remote_service_start_failure))
                return
            }
            mode = next
            transitioning = true
            runningType = null
            runningStatus = null
            runningInfo = null
            failedType = null
            scope.launch {
                val info = withContext(Dispatchers.IO) {
                    runCatching { VpnController.stopAllRemoteServices() }
                    runCatching { VpnController.startRemoteService(next, config) }.getOrNull()
                }
                transitioning = false
                if (info != null) {
                    runningType = next
                    runningStatus = null
                    runningInfo = info
                    failedType = null
                } else {
                    failedType = next
                    tvToast(context, context.getString(R.string.rpn_remote_service_start_failure))
                }
                reloadKey++
            }
        } else {
            mode = next
        }
    }

    val heroTitle = when {
        !hasTunnel -> stringResource(R.string.rpn_remote_service_no_tunnel)
        transitioning -> stringResource(R.string.rpn_remote_service_hero_starting)
        anyRunning() -> stringResource(R.string.rpn_remote_service_hero_listening)
        else -> stringResource(R.string.rpn_remote_service_hero_stopped)
    }
    val heroHint = when {
        !hasTunnel -> stringResource(R.string.rpn_remote_service_hero_stopped_hint)
        transitioning || anyRunning() -> stringResource(R.string.rpn_remote_service_hero_listening_hint)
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
                        !hasTunnel -> MaterialTheme.colorScheme.onSurfaceVariant
                        anyRunning() && failedType == null -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.error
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
                GoVpnAdapter.RemoteServiceType.entries.forEach { m ->
                    TvSelectableChip(
                        label = modeLabel(context, m),
                        selected = mode == m,
                        enabled = hasTunnel && !transitioning,
                        onClick = { onModeClicked(m) },
                    )
                }
            }

            // Settings row: locked while the service runs or there is no
            // tunnel, mirroring the phone sheet.
            val settingsLocked = !hasTunnel || transitioning || anyRunning()
            val settingsSummary = if (settingsLocked) {
                if (!hasTunnel) {
                    stringResource(R.string.rpn_remote_service_no_tunnel)
                } else {
                    stringResource(R.string.rpn_remote_service_settings_locked_hint)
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
            if (!settingsLocked) {
                TvButton(
                    text = "Edit settings",
                    onClick = { showSettings = true },
                )
            }

            if (hasTunnel) {
                TvButton(
                    text = if (anyRunning()) {
                        stringResource(R.string.rpn_remote_service_stop)
                    } else {
                        stringResource(R.string.rpn_remote_service_start)
                    },
                    onClick = { if (anyRunning()) stopAll() else startService() },
                    enabled = !transitioning,
                    destructive = anyRunning(),
                )
            }

            SettingSectionHeader("Endpoint")
            val displayedType = runningType ?: failedType
            if (displayedType != null) {
                val isFailed = failedType == displayedType
                val status = if (runningType == displayedType) runningStatus else null
                val info = if (runningType == displayedType) runningInfo else null
                val url = displayUrl(displayedType, info, lanIp)
                val statusText = when {
                    isFailed -> stringResource(R.string.rpn_remote_service_failed)
                    status == GoVpnAdapter.SVC_OK -> stringResource(R.string.rpn_remote_service_connected)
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
                                    when {
                                        copied && displayedType == GoVpnAdapter.RemoteServiceType.SOCKS5 ->
                                            R.string.rpn_remote_service_copied_socks5
                                        copied -> R.string.rpn_remote_service_copied_http
                                        else -> R.string.copy_failed_toast
                                    },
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
            initialType = mode,
            onDismiss = {
                showSettings = false
                reloadKey++
            },
        )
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
                text = stringResource(R.string.rpn_remote_service_copy_desc),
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

    fun validate(): Boolean {
        val active = selected
        val activeConfig = draft(active)
        val portText = if (active == GoVpnAdapter.RemoteServiceType.SOCKS5) socksPort else httpPort
        if (RemoteServiceConfig.parsePort(portText.trim()) == null) {
            error = context.getString(
                if (portText.trim().toIntOrNull() == null) {
                    R.string.settings_http_proxy_error_text2
                } else {
                    R.string.settings_http_proxy_error_text1
                },
            )
            return false
        }
        if (!activeConfig.isAuthComplete) {
            error = context.getString(R.string.rpn_remote_service_error_credentials)
            return false
        }
        val authEnabled = if (active == GoVpnAdapter.RemoteServiceType.SOCKS5) {
            socksAuthEnabled
        } else {
            httpAuthEnabled
        }
        if (authEnabled && (activeConfig.userName.isBlank() || activeConfig.password.isBlank())) {
            error = context.getString(R.string.rpn_remote_service_error_credentials)
            return false
        }
        val other = if (active == GoVpnAdapter.RemoteServiceType.SOCKS5) {
            GoVpnAdapter.RemoteServiceType.HTTP
        } else {
            GoVpnAdapter.RemoteServiceType.SOCKS5
        }
        val otherConfig = draft(other)
        val otherAuthEnabled = if (other == GoVpnAdapter.RemoteServiceType.SOCKS5) {
            socksAuthEnabled
        } else {
            httpAuthEnabled
        }
        if (!otherConfig.isValid ||
            (otherAuthEnabled &&
                (otherConfig.userName.isBlank() || otherConfig.password.isBlank()))
        ) {
            error = context.getString(R.string.rpn_remote_service_error_credentials)
            selected = other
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

private fun modeLabel(context: Context, mode: GoVpnAdapter.RemoteServiceType): String = context.getString(
    when (mode) {
        GoVpnAdapter.RemoteServiceType.SOCKS5 -> R.string.rpn_remote_service_mode_socks5
        GoVpnAdapter.RemoteServiceType.HTTP -> R.string.rpn_remote_service_mode_http
    },
)

private fun settingsSummaryText(
    context: Context,
    persistentState: PersistentState,
    mode: GoVpnAdapter.RemoteServiceType,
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
    val isSocks5 = mode == GoVpnAdapter.RemoteServiceType.SOCKS5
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

/** Phone parity: prefer the LAN IP; fall back to the bind host. */
private fun displayUrl(
    type: GoVpnAdapter.RemoteServiceType,
    info: GoVpnAdapter.RemoteServiceInfo?,
    lanIp: String,
): String {
    if (info == null || info.addr.isEmpty() || info.port.isEmpty()) return ""
    val scheme = if (type == GoVpnAdapter.RemoteServiceType.SOCKS5) "socks5" else "http"
    val bindHost = info.addr.substringBeforeLast(':', missingDelimiterValue = "")
    val host = when {
        lanIp.isNotEmpty() -> lanIp
        bindHost.isNotEmpty() && bindHost != "0.0.0.0" -> bindHost
        else -> ""
    }
    if (host.isBlank()) return ""
    return "$scheme://$host:${info.port}"
}

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx, msg, Toast.LENGTH_LONG)
}
