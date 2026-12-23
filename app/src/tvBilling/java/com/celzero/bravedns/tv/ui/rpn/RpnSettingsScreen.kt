/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.rpn

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.TvChipRow
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastR
import com.celzero.bravedns.viewmodel.ServerSelectionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

/** The port choices the phone sheet offers; 0 lets Go pick a free port. */
private val PORT_VALUES = intArrayOf(0, 80, 443, 53, 123, 1194, 65142)

/**
 * TV port of `ServerSettingsBottomSheet`: RPN DNS filters, manual
 * configuration (identity, port, permanent config), the auto-exclude
 * countries entry, server refresh and the restore-defaults reset.
 * Every change applies immediately and ends with the same
 * `VpnController.onRpnOptsChange()` call the phone makes on dismissal.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnSettingsScreen(navController: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val persistentState = koinInject<PersistentState>()
    val vm: ServerSelectionViewModel = viewModel()

    var reloadKey by remember { mutableStateOf(0) }
    var proxyStopped by remember { mutableStateOf(false) }
    var splitDns by remember { mutableStateOf(persistentState.splitDns) }
    var selectedModes by remember {
        mutableStateOf(
            RpnProxyManager.DnsMode.setFromCsv(persistentState.rpnDnsTunTypes)
                .filter { it != RpnProxyManager.DnsMode.DEFAULT }.toSet(),
        )
    }
    var manual by remember { mutableStateOf(persistentState.rpnConfigHandlingManual) }
    var alwaysChangeIdentity by remember { mutableStateOf(persistentState.rpnAlwaysChangeIdentity) }
    var port by remember { mutableStateOf(persistentState.rpnPort) }
    var excludedCount by remember { mutableStateOf(persistentState.rpnAutoExcludedCcs.split(',').count { it.isNotBlank() }) }
    var showPortPicker by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var resetInProgress by remember { mutableStateOf(false) }

    val backStackEntry by navController.currentBackStackEntryAsState()
    LaunchedEffect(backStackEntry) {
        excludedCount = persistentState.rpnAutoExcludedCcs.split(',').count { it.isNotBlank() }
    }

    val isStopped by produceState(false, reloadKey) {
        value = withContext(Dispatchers.IO) { RpnProxyManager.isRpnActive().not() }
    }
    LaunchedEffect(isStopped) { proxyStopped = isStopped }

    fun applyOpts() {
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { VpnController.onRpnOptsChange() }
            }
        }
    }

    LaunchedEffect(Unit) {
        vm.resetState.collect { st ->
            when (st) {
                is ServerSelectionViewModel.ResetState.InProgress -> resetInProgress = true
                is ServerSelectionViewModel.ResetState.Done -> {
                    vm.onResetConsumed()
                    resetInProgress = false
                    when (val result = st.result) {
                        is RpnProxyManager.ResetResult.Success -> {
                            tvToast(context, context.getString(R.string.rpn_restore_success))
                            splitDns = persistentState.splitDns
                            selectedModes = RpnProxyManager.DnsMode.setFromCsv(persistentState.rpnDnsTunTypes)
                                .filter { it != RpnProxyManager.DnsMode.DEFAULT }.toSet()
                            manual = persistentState.rpnConfigHandlingManual
                            alwaysChangeIdentity = persistentState.rpnAlwaysChangeIdentity
                            port = persistentState.rpnPort
                            excludedCount = persistentState.rpnAutoExcludedCcs.split(',').count { it.isNotBlank() }
                            reloadKey++
                        }
                        is RpnProxyManager.ResetResult.Failure ->
                            tvToast(context, context.getString(R.string.rpn_restore_failure, result.reason))
                    }
                }
                is ServerSelectionViewModel.ResetState.NoTunnel -> {
                    vm.onResetConsumed()
                    resetInProgress = false
                    tvToast(context, context.getString(R.string.ssv_toast_start_rethink))
                }
                is ServerSelectionViewModel.ResetState.Idle -> {}
            }
        }
    }
    LaunchedEffect(Unit) {
        vm.refreshState.collect { st ->
            when (st) {
                is ServerSelectionViewModel.RefreshState.Done -> {
                    vm.onRefreshConsumed()
                    tvToast(context, context.getString(R.string.dc_refresh_toast))
                }
                is ServerSelectionViewModel.RefreshState.NoTunnel -> {
                    vm.onRefreshConsumed()
                    tvToast(context, context.getString(R.string.ssv_toast_start_rethink))
                }
                is ServerSelectionViewModel.RefreshState.NeedsLoading -> {
                    vm.onRefreshConsumed()
                    tvToast(context, context.getString(R.string.something_went_wrong))
                }
                else -> {}
            }
        }
    }

    val dnsDesc = if (selectedModes.isEmpty()) {
        stringResource(R.string.server_settings_dns_no_filters)
    } else {
        stringResource(
            R.string.server_settings_dns_desc_includes,
            selectedModes.sortedBy { it.id }.joinToString(", ") { mode ->
                context.getString(
                    when (mode) {
                        RpnProxyManager.DnsMode.PRIVACY -> R.string.rbl_privacy
                        RpnProxyManager.DnsMode.PARENTAL -> R.string.server_settings_dns_family
                        RpnProxyManager.DnsMode.SECURITY -> R.string.rbl_security
                        else -> R.string.rbl_privacy
                    },
                )
            },
        )
    }

    TvScreenScaffold(
        title = stringResource(R.string.server_settings_title),
        subtitle = stringResource(R.string.server_settings_sheet_subtitle),
        compactHeader = true,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 940.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
            SettingSectionHeader(stringResource(R.string.server_settings_dns_section))
            if (!splitDns) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.server_settings_split_dns_disabled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TvSelectableChip(
                        label = stringResource(R.string.server_settings_enable_split_dns),
                        selected = false,
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    if (!isAtleastR()) persistentState.enableDnsAlg = true
                                    persistentState.splitDns = true
                                }
                                splitDns = true
                                applyOpts()
                            }
                        },
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RpnProxyManager.DnsMode.entries
                    .filter { it != RpnProxyManager.DnsMode.DEFAULT }
                    .forEach { mode ->
                        TvSelectableChip(
                            label = context.getString(
                                when (mode) {
                                    RpnProxyManager.DnsMode.PRIVACY -> R.string.rbl_privacy
                                    RpnProxyManager.DnsMode.PARENTAL -> R.string.server_settings_dns_family
                                    RpnProxyManager.DnsMode.SECURITY -> R.string.rbl_security
                                    else -> R.string.rbl_privacy
                                },
                            ),
                            selected = mode in selectedModes,
                            enabled = splitDns && !proxyStopped,
                            onClick = {
                                val next = if (mode in selectedModes) {
                                    selectedModes - mode
                                } else {
                                    selectedModes + mode
                                }
                                selectedModes = next
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        persistentState.rpnDnsTunTypes =
                                            RpnProxyManager.DnsMode.tunTypesFromSet(next)
                                    }
                                    applyOpts()
                                }
                            },
                        )
                    }
            }
            Text(
                text = dnsDesc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            SettingSectionHeader(stringResource(R.string.server_settings_config_handling_section))
            TvChipRow(
                options = listOf(false, true),
                selected = manual,
                label = { isManual ->
                    context.getString(
                        if (isManual) R.string.server_settings_config_mode_manual
                        else R.string.server_settings_config_mode_auto,
                    )
                },
                onSelect = { next ->
                    manual = next
                    scope.launch {
                        withContext(Dispatchers.IO) { persistentState.rpnConfigHandlingManual = next }
                        applyOpts()
                    }
                },
            )
            Text(
                text = context.getString(
                    if (manual) R.string.server_settings_config_manual_hint
                    else R.string.server_settings_config_auto_hint,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            SettingToggleRow(
                title = stringResource(R.string.server_settings_identity_title),
                description = stringResource(R.string.server_settings_identity_desc),
                checked = alwaysChangeIdentity,
                enabled = manual,
                onCheckedChange = { next ->
                    alwaysChangeIdentity = next
                    scope.launch {
                        withContext(Dispatchers.IO) { persistentState.rpnAlwaysChangeIdentity = next }
                        applyOpts()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            RpnActionRow(
                label = stringResource(R.string.server_settings_port_title),
                support = stringResource(R.string.server_settings_port_desc),
                trailing = portLabel(context, port),
                enabled = manual,
                onClick = { showPortPicker = true },
            )

            SettingSectionHeader(stringResource(R.string.tv_rpn_settings_routing_section))
            RpnActionRow(
                label = stringResource(R.string.fapps_bypass_block_dialog_title),
                support = stringResource(R.string.tv_rpn_settings_bypass_desc),
                onClick = { navController.navigate("proxy/rpn-bypass") },
            )
            RpnActionRow(
                label = stringResource(
                    R.string.two_argument_space,
                    stringResource(R.string.tv_rpn_dash_remote_service),
                    stringResource(R.string.lbl_experimental),
                ),
                support = stringResource(R.string.tv_rpn_settings_remote_desc),
                onClick = { navController.navigate("proxy/rpn-remote-service") },
            )

            SettingSectionHeader(stringResource(R.string.auto_exclude_cc_row_title))
            RpnActionRow(
                label = stringResource(R.string.auto_exclude_cc_title),
                support = if (excludedCount == 0) {
                    stringResource(R.string.auto_exclude_cc_none)
                } else {
                    context.getString(R.string.auto_exclude_cc_count, excludedCount)
                },
                onClick = { navController.navigate("rpn/exclude-countries") },
            )

            SettingSectionHeader(stringResource(R.string.lbl_reset))
            RpnActionRow(
                label = stringResource(R.string.server_settings_refresh_servers),
                icon = Icons.Filled.Autorenew,
                enabled = !proxyStopped,
                onClick = {
                    if (!VpnController.hasTunnel()) {
                        tvToast(context, context.getString(R.string.ssv_toast_start_rethink))
                    } else {
                        vm.refresh()
                    }
                },
            )
            RpnActionRow(
                label = stringResource(R.string.rpn_restore_confirm_title),
                support = stringResource(R.string.rpn_restore_dialog_hint),
                enabled = !resetInProgress,
                onClick = {
                    if (!VpnController.hasTunnel()) {
                        tvToast(context, context.getString(R.string.ssv_toast_start_rethink))
                    } else {
                        confirmReset = true
                    }
                },
            )
            Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (showPortPicker) {
        TvSheetDialog(
            title = stringResource(R.string.server_settings_port_dialog_title),
            onDismiss = { showPortPicker = false },
            dismissLabel = stringResource(R.string.lbl_cancel),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(2.dp),
            ) {
                PORT_VALUES.forEach { p ->
                    TvSelectableChip(
                        label = portLabel(context, p),
                        selected = p == port,
                        onClick = {
                            port = p
                            showPortPicker = false
                            scope.launch {
                                withContext(Dispatchers.IO) { persistentState.rpnPort = p }
                                applyOpts()
                            }
                        },
                    )
                }
            }
        }
    }

    if (confirmReset) {
        TvMessageDialog(
            title = stringResource(R.string.rpn_restore_confirm_title),
            message = stringResource(R.string.rpn_restore_confirm_message),
            onDismiss = { confirmReset = false },
            confirmLabel = stringResource(R.string.brbs_restore_dialog_positive),
            onConfirm = {
                confirmReset = false
                vm.reset()
            },
            dismissLabel = stringResource(R.string.lbl_cancel),
        )
    }

    if (resetInProgress) {
        TvMessageDialog(
            title = stringResource(R.string.rpn_restore_dialog_title),
            message = stringResource(R.string.rpn_restore_dialog_hint) + "\n" +
                stringResource(R.string.rpn_restore_dialog_status_registering),
            onDismiss = {},
            confirmLabel = "",
            onConfirm = null,
            spinner = true,
        )
    }
}

/** Phone parity: 0 renders as the localised "(random)" label. */
private fun portLabel(context: Context, port: Int): String =
    if (port == 0) {
        context.getString(R.string.lbl_random).removeSurrounding("(", ")")
            .replaceFirstChar { it.uppercase() }
    } else {
        port.toString()
    }

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx, msg, Toast.LENGTH_LONG)
}
