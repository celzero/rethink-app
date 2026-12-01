/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.dns

import android.content.Context
import android.net.Uri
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import com.celzero.bravedns.R
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvTabRow
import androidx.tv.material3.Text
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.rememberAsImmutableState
import com.celzero.bravedns.tv.ui.rules.RulesConfirmDialog
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

/**
 * DNS destination — encrypted-DNS resolver picker.
 *
 * Layout:
 *
 *  1. **Current resolver banner**: the live connected resolver name +
 *     protocol pill (derived from the connected-name stream, so it can
 *     not go stale).
 *  2. **Protocol tabs**: RDNS / DoH / DoT / DNSCrypt / DNS Proxy /
 *     ODoH / Smart DNS / System.
 *  3. **Endpoint list**: rows activate through [DnsEndpointStore];
 *     custom rows offer Edit and Delete (Delete refuses on the active
 *     row, and a proxy-lockdown conflict blocks DNS-proxy picks with
 *     the phone's message).
 *  4. **Header actions**: Refresh resolvers, restore DNS defaults,
 *     RDNS blocklist config and advanced view, DNSCrypt relays, SKY/MAX
 *     on the RDNS tab, and a System DNS panel on the System tab.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun DnsScreen(navController: NavController? = null) {
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val persistentState = koinInject<PersistentState>()
    val scope = rememberCoroutineScope()

    val tabSaver = Saver<DnsTab, Int>(save = { it.ordinal }, restore = { DnsTab.entries[it] })
    var activeTab by rememberSaveable(stateSaver = tabSaver) { mutableStateOf(DnsTab.RDNS) }

    var reloadKey by remember { mutableStateOf(0) }
    var pendingDelete by remember { mutableStateOf<DnsRow?>(null) }
    var inlineError by remember { mutableStateOf<String?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    val connectedDnsName by rememberAsImmutableState(
        liveData = appConfig.getConnectedDnsObservable(),
        initial = "—",
    ) { it.orEmpty().ifBlank { "—" } }

    // D13: derive the live type from the connected-name stream instead
    // of snapshotting; postConnectedDnsName always runs after the
    // dnsType pref is written, so this can not go stale.
    val activeType = remember(connectedDnsName) { appConfig.getDnsType() }

    fun showToast(msg: String) {
        Utilities.showToastUiCentered(context, msg, Toast.LENGTH_SHORT)
    }

    fun refreshResolvers() {
        if (refreshing) return
        refreshing = true
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { VpnController.refreshResolvers() }
            }
            delay(4000)
            refreshing = false
            notice = context.getString(R.string.dc_refresh_toast)
        }
    }

    fun restoreDefaults() {
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    val hadPeriodic = persistentState.periodicallyCheckBlocklistUpdate
                    persistentState.restoreDnsSettingsDefaults()
                    appConfig.enableRethinkDnsPlus()
                    if (hadPeriodic) {
                        androidx.work.WorkManager.getInstance(context).cancelAllWorkByTag(
                            com.celzero.bravedns.scheduler.WorkScheduler.BLOCKLIST_UPDATE_CHECK_JOB_TAG,
                        )
                    }
                }
            }
            withContext(Dispatchers.Main) {
                reloadKey++
                notice = context.getString(R.string.restore_defaults_success_toast)
            }
        }
    }

    TvScreenScaffold(
        title = "DNS",
        subtitle = "Pick the resolver Rethink sends all DNS through.",
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
            CurrentResolverBanner(name = connectedDnsName, type = activeType)
            Spacer(Modifier.height(TvSpacing.RowGap))

            // Header actions: refresh + restore on every tab; tab
            // specific buttons follow in the header row.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
            ) {
                HeaderButton(
                    label = if (refreshing) {
                        stringResource(R.string.dc_refresh_toast)
                    } else {
                        "Refresh"
                    },
                    icon = Icons.Filled.Autorenew,
                    enabled = !refreshing,
                    onClick = { refreshResolvers() },
                )
                HeaderButton(label = "Reset", icon = null, enabled = true) { confirmReset = true }
            }
            notice?.let {
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
            inlineError?.let {
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }

            DnsTabs(active = activeTab, onSelect = { activeTab = it; inlineError = null })
            Spacer(Modifier.height(4.dp))

            if (activeTab == DnsTab.RDNS) {
                SkyMaxRow(
                    onSwitch = { toMax ->
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    if (toMax) DnsEndpointStore.switchRdnsToMax()
                                    else DnsEndpointStore.switchRdnsToSky()
                                }
                            }
                            withContext(Dispatchers.Main) { reloadKey++ }
                        }
                    },
                    reloadKey = reloadKey,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingSectionHeader(
                    text = when (activeTab) {
                        DnsTab.SYSTEM -> stringResource(R.string.network_dns)
                        DnsTab.SMART -> "${activeTab.label} endpoints"
                        else -> "${activeTab.label} endpoints"
                    },
                    modifier = Modifier.weight(1f),
                )
                val addRoute = activeTab.addRoute
                val configRoute = activeTab.configRoute
                if (activeTab == DnsTab.DNSCRYPT) {
                    AddCustomButton(
                        label = "Relays",
                        showIcon = false,
                        onClick = { navController?.navigate("dns/dnscrypt/relays") },
                    )
                    Spacer(Modifier.width(TvSpacing.RowGap))
                }
                if (activeTab == DnsTab.RDNS) {
                    AddCustomButton(
                        label = "Configure blocklists",
                        showIcon = false,
                        onClick = { navController?.navigate(configRoute ?: "dns/rdns-plus") },
                    )
                    Spacer(Modifier.width(TvSpacing.RowGap))
                    AddCustomButton(
                        label = "Advanced",
                        showIcon = false,
                        onClick = { navController?.navigate("dns/rdns-plus/advanced") },
                    )
                } else if (configRoute != null) {
                    AddCustomButton(
                        label = "Configure blocklists",
                        showIcon = false,
                        onClick = { navController?.navigate(configRoute) },
                    )
                } else if (addRoute != null) {
                    AddCustomButton(onClick = { navController?.navigate(addRoute) })
                }
            }

            if (activeTab == DnsTab.SYSTEM) {
                SystemDnsPanel(
                    onError = { inlineError = it },
                    onDone = { reloadKey++ },
                )
            } else {
                key(activeTab) {
                    val rows by produceState(initialValue = emptyList<DnsRow>(), reloadKey, activeTab) {
                        value = withContext(Dispatchers.IO) { DnsEndpointStore.rows(activeTab) }
                    }

                    if (rows.isEmpty()) {
                        Text(
                            text = when (activeTab) {
                                DnsTab.RDNS -> "No RDNS endpoints found."
                                DnsTab.SMART -> "No Smart DNS endpoints found."
                                else -> "No ${activeTab.label} endpoints. Use + Add custom to add one."
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                        )
                    } else {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 24.dp),
                        ) {
                            items(rows, key = { it.key }) { row ->
                                DnsRowItem(
                                    row = row,
                                    onSelect = {
                                        val selectedTab = activeTab
                                        scope.launch(Dispatchers.IO) {
                                            val ok = DnsEndpointStore.activate(selectedTab, row.key)
                                            withContext(Dispatchers.Main) {
                                                if (ok) {
                                                    inlineError = null
                                                    reloadKey++
                                                } else {
                                                    inlineError =
                                                        context.getString(R.string.lockdown_check_setting_disabled)
                                                }
                                            }
                                        }
                                    },
                                    onEdit = if (row.isCustom &&
                                        (activeTab == DnsTab.RDNS || row.id > 0)
                                    ) {
                                        {
                                            if (activeTab == DnsTab.RDNS) {
                                                if (row.name == context.getString(R.string.rdns_plus)) {
                                                    if (VpnController.hasTunnel()) {
                                                        navController?.navigate("dns/rdns-plus")
                                                    } else {
                                                        showToast(
                                                            context.getString(R.string.ssv_toast_start_rethink),
                                                        )
                                                    }
                                                } else {
                                                    navController?.navigate(
                                                        "dns/rdns/edit?name=${Uri.encode(row.name)}" +
                                                            "&url=${Uri.encode(row.url)}",
                                                    )
                                                }
                                            } else {
                                                navController?.navigate(
                                                    "${activeTab.addRoute}?id=${row.id}",
                                                )
                                            }
                                        }
                                    } else {
                                        null
                                    },
                                    onDelete = if (row.isCustom && !row.isSelected) {
                                        { pendingDelete = row }
                                    } else {
                                        null
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { row ->
        val (titleRes, msgRes) = deleteDialogStrings(activeTab)
        RulesConfirmDialog(
            title = stringResource(titleRes),
            message = stringResource(msgRes),
            confirmLabel = stringResource(R.string.lbl_delete),
            onConfirm = {
                val keyToDelete = row.key
                pendingDelete = null
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { DnsEndpointStore.delete(activeTab, keyToDelete) }
                    withContext(Dispatchers.Main) {
                        if (ok) {
                            reloadKey++
                            showToast(context.getString(deleteSuccessRes(activeTab)))
                        } else {
                            inlineError = "Could not delete the endpoint."
                        }
                    }
                }
            },
            onDismiss = { pendingDelete = null },
        )
    }

    if (confirmReset) {
        RulesConfirmDialog(
            title = stringResource(R.string.restore_defaults_dialog_title),
            message = stringResource(R.string.restore_defaults_dialog_message),
            confirmLabel = stringResource(R.string.lbl_proceed),
            onConfirm = {
                confirmReset = false
                restoreDefaults()
            },
            onDismiss = { confirmReset = false },
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HeaderButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Pill),
        colors = TvSurfaceStyles.rowColors(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(imageVector = icon, contentDescription = null, modifier = Modifier.width(16.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** D6: RDNS SKY / MAX segmented switch with the phone's descriptions. */
@Composable
private fun SkyMaxRow(onSwitch: (Boolean) -> Unit, reloadKey: Int) {
    val isMax by produceState(false, reloadKey) {
        value = withContext(Dispatchers.IO) { runCatching { DnsEndpointStore.isRdnsMax() }.getOrDefault(false) }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        modifier = Modifier.padding(horizontal = 4.dp),
    ) {
        HeaderButton(label = "Sky", icon = null, enabled = isMax) { onSwitch(false) }
        HeaderButton(label = "Max", icon = null, enabled = !isMax) { onSwitch(true) }
        Text(
            text = stringResource(if (isMax) R.string.rethink_max_desc else R.string.rethink_sky_desc),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
    }
}

/** D1: the System DNS panel with the phone's lockdown guard. */
@Composable
private fun SystemDnsPanel(onError: (String) -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val persistentState = koinInject<PersistentState>()
    val scope = rememberCoroutineScope()
    val sysDns by produceState<String?>(null) {
        value = withContext(Dispatchers.IO) {
            runCatching { VpnController.getSystemDns() }.getOrDefault("")
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
    ) {
        Text(
            text = sysDns?.takeIf { it.isNotBlank() } ?: "Start Rethink to see the system DNS.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(start = 4.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
            PrimaryButton(label = "Use System DNS", enabled = sysDns != null) {
                if (persistentState.wgGlobalLockdown) {
                    onError(context.getString(R.string.lockdown_check_setting_disabled))
                } else {
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            runCatching { appConfig.enableSystemDns() }
                        }
                        onDone()
                    }
                }
            }
            sysDns?.takeIf { it.isNotBlank() }?.let { dns ->
                SecondaryButton(label = "Copy") {
                    val copied = UIUtils.clipboardCopy(context, dns, dns)
                    showToast(
                        context,
                        context.getString(
                            if (copied) R.string.info_dialog_url_copy_toast_msg else R.string.copy_failed_toast,
                        ),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CurrentResolverBanner(name: String, type: AppConfig.DnsType) {
    Surface(
        shape = TvShapes.Small,
        colors = androidx.tv.material3.SurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = TvSpacing.ContentHorizontal,
                vertical = TvSpacing.ContentVertical,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Currently connected",
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                    style = MaterialTheme.typography.labelLarge,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = name,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TypePill(type)
        }
    }
}

@Composable
private fun TypePill(type: AppConfig.DnsType) {
    val label = when (type) {
        AppConfig.DnsType.DOH -> "DoH"
        AppConfig.DnsType.DOT -> "DoT"
        AppConfig.DnsType.ODOH -> "ODoH"
        AppConfig.DnsType.DNSCRYPT -> "DNSCrypt"
        AppConfig.DnsType.DNS_PROXY -> "DNS Proxy"
        AppConfig.DnsType.RETHINK_REMOTE -> "RDNS"
        AppConfig.DnsType.SYSTEM_DNS -> "System"
        AppConfig.DnsType.SMART_DNS -> "Smart"
    }
    Box(
        modifier = Modifier
            .background(
                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.18f),
                TvShapes.Pill,
            )
            .padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

@Composable
private fun DnsTabs(active: DnsTab, onSelect: (DnsTab) -> Unit) {
    TvTabRow(
        tabs = DnsTab.entries.toList(),
        selected = active,
        label = { it.label },
        onSelect = onSelect,
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun DnsRowItem(
    row: DnsRow,
    onSelect: () -> Unit,
    onEdit: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    Surface(
        onClick = onSelect,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.rowColors(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = TvSpacing.ContentHorizontal,
                vertical = 14.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = row.name,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (row.isSelected) {
                        Spacer(Modifier.width(TvSpacing.GroupGap))
                        ActivePill()
                    }
                    if (row.isCustom) {
                        Spacer(Modifier.width(TvSpacing.RowGap))
                        TagPill("custom")
                    }
                }
                if (row.url.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = row.url,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (onEdit != null) {
                Spacer(Modifier.width(TvSpacing.RowGap))
                HeaderButton(label = "Edit", icon = null, enabled = true) { onEdit() }
            }
            if (onDelete != null) {
                Spacer(Modifier.width(TvSpacing.RowGap))
                HeaderButton(label = stringResource(R.string.lbl_delete), icon = null, enabled = true) {
                    onDelete()
                }
            }
        }
    }
}

/** Per-type delete dialog copy, mirroring the phone adapters. */
private fun deleteDialogStrings(tab: DnsTab): Pair<Int, Int> = when (tab) {
    DnsTab.DOH -> R.string.doh_custom_url_remove_dialog_title to R.string.doh_custom_url_remove_dialog_message
    DnsTab.DOT -> R.string.dot_custom_url_remove_dialog_title to R.string.dot_custom_url_remove_dialog_message
    DnsTab.ODOH -> R.string.dot_custom_url_remove_dialog_title to R.string.dot_custom_url_remove_dialog_message
    DnsTab.DNSCRYPT ->
        R.string.dns_crypt_custom_url_remove_dialog_title to R.string.dns_crypt_url_remove_dialog_message
    DnsTab.DNS_PROXY -> R.string.dns_proxy_remove_dialog_title to R.string.dns_proxy_remove_dialog_message
    else -> R.string.doh_custom_url_remove_dialog_title to R.string.doh_custom_url_remove_dialog_message
}

private fun deleteSuccessRes(tab: DnsTab): Int = when (tab) {
    DnsTab.DNSCRYPT -> R.string.dns_crypt_url_remove_success
    DnsTab.DNS_PROXY -> R.string.dns_proxy_remove_success
    else -> R.string.doh_custom_url_remove_success
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ActivePill() {
    Box(
        modifier = Modifier
            .background(TvColors.Success, TvShapes.Pill)
            .padding(horizontal = 10.dp, vertical = 2.dp),
    ) {
        Text(
            "Active",
            color = TvColors.OnSuccess,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TagPill(label: String) {
    Box(
        modifier = Modifier
            .background(MaterialTheme.colorScheme.secondaryContainer, TvShapes.Pill)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(
            label,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AddCustomButton(
    label: String = "Add custom",
    showIcon: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Pill),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            focusedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            focusedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            pressedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            pressedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showIcon) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = null,
                    modifier = Modifier.width(18.dp),
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

private fun showToast(context: Context, msg: String) {
    Utilities.showToastUiCentered(context, msg, Toast.LENGTH_SHORT)
}
