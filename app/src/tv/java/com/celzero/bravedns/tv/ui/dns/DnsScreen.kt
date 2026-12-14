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
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Shield
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.tv.material3.Border
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.ui.activity.AutomationActivity
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSectionHeader
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvStatusDot
import com.celzero.bravedns.tv.ui.common.rememberAsImmutableState
import com.celzero.bravedns.tv.ui.rules.RulesConfirmDialog
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

/**
 * DNS destination — 3-tier structured console for TV:
 *
 *  * **Header trailing**: Global maintenance actions (`Refresh`, `Reset defaults`)
 *    stay tucked in the top-right corner rather than competing with protocols.
 *  * **Tier 1 — Active Resolver Bar**: Slim telemetry capsule showing the
 *    currently connected resolver and transport badge.
 *  * **Tier 2 — Framed Protocol Selector Track**: Recessed capsule grouping
 *    `RDNS`, `Smart DNS`, `DoH`, `DoT`, `DNSCrypt`, `DNS Proxy`, `ODoH`, `System`.
 *  * **Tier 3 — Context Console & Compact 2-Column Resolver Grid**:
 *    - On `RDNS`: Dedicated `RdnsConsoleCard` pairing Upstream Engine
 *      (`Sky` vs `Max`) with On-Server Blocklists (`Configure blocklists`).
 *    - On custom protocols: Inline `+ Add custom` / `Relays` actions on the
 *      section header row above a crisp 2-column endpoint grid.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun DnsScreen(navController: NavController? = null) {
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val persistentState = koinInject<PersistentState>()
    val scope = rememberCoroutineScope()

    val tabSaver = Saver<DnsTab, String>(
        save = { it.name },
        restore = { saved -> DnsTab.entries.firstOrNull { it.name == saved } ?: DnsTab.RDNS },
    )
    var activeTab by rememberSaveable(stateSaver = tabSaver) { mutableStateOf(DnsTab.RDNS) }

    var reloadKey by remember { mutableIntStateOf(0) }
    var pendingDelete by remember { mutableStateOf<Pair<DnsTab, DnsRow>?>(null) }
    var inlineError by remember { mutableStateOf<String?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    val backStackEntry = navController?.currentBackStackEntryAsState()?.value
    LaunchedEffect(backStackEntry) {
        if (backStackEntry != null) {
            reloadKey++
        }
    }

    val connectedDnsName by rememberAsImmutableState(
        liveData = appConfig.getConnectedDnsObservable(),
        initial = "—",
    ) { it.orEmpty().ifBlank { "—" } }

    val activeType = remember(connectedDnsName, reloadKey) { appConfig.getDnsType() }

    val rows by produceState(initialValue = emptyList<DnsRow>(), reloadKey, activeTab, connectedDnsName) {
        value = if (activeTab == DnsTab.SYSTEM) {
            emptyList()
        } else {
            withContext(Dispatchers.IO) { DnsEndpointStore.rows(activeTab) }
        }
    }

    val rdnsBlocklistCount by produceState(initialValue = 0, reloadKey, connectedDnsName) {
        value = withContext(Dispatchers.IO) {
            runCatching { appConfig.getRethinkPlusEndpoint()?.blocklistCount ?: 0 }.getOrDefault(0)
        }
    }

    fun showToast(msg: String) {
        Utilities.showToastUiCentered(context, msg, Toast.LENGTH_SHORT)
    }

    fun refreshResolvers() {
        if (refreshing) return
        if (!VpnController.hasTunnel()) {
            showToast(context.getString(R.string.ssv_toast_start_rethink))
            return
        }
        inlineError = null
        notice = null
        refreshing = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { VpnController.refreshResolvers() }
            }
            if (res.isFailure) {
                refreshing = false
                val err = res.exceptionOrNull()?.message ?: context.getString(R.string.tv_dns_err_refresh)
                inlineError = err
                showToast(err)
                return@launch
            }
            delay(4000)
            refreshing = false
            val msg = context.getString(R.string.dc_refresh_toast)
            notice = msg
            showToast(msg)
        }
    }

    fun restoreDefaults() {
        inlineError = null
        notice = null
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val hadPeriodic = persistentState.periodicallyCheckBlocklistUpdate
                    persistentState.restoreDnsSettingsDefaults()
                    persistentState.rdnsPlusApplyPending = false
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
                if (res.isSuccess) {
                    val msg = context.getString(R.string.restore_defaults_success_toast)
                    notice = msg
                    showToast(msg)
                } else {
                    val err = res.exceptionOrNull()?.message ?: context.getString(R.string.tv_dns_err_restore_defaults)
                    inlineError = err
                    showToast(err)
                }
            }
        }
    }

    TvScreenScaffold(
        title = stringResource(R.string.dns_mode_info_title),
        subtitle = stringResource(R.string.tv_dns_subtitle),
        compactHeader = true,
        headerTrailing = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeaderUtilityPill(
                    icon = Icons.Filled.Autorenew,
                    label = stringResource(if (refreshing) R.string.tv_refreshing else R.string.tv_refresh),
                    enabled = !refreshing,
                    onClick = ::refreshResolvers,
                )
                HeaderUtilityPill(
                    icon = Icons.Filled.RestartAlt,
                    label = stringResource(R.string.rpn_restore_confirm_title),
                    onClick = { confirmReset = true },
                )
            }
        },
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            LazyColumn(
                modifier = Modifier
                    .widthIn(max = 1040.dp)
                    .fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap + 2.dp),
                contentPadding = PaddingValues(top = 2.dp, bottom = 36.dp),
            ) {
                item(key = "current-resolver", contentType = "banner") {
                    CurrentResolverBanner(name = connectedDnsName, type = activeType)
                }

                if (persistentState.dnsTaskerAutomationEnabled) {
                    item(key = "dns-automation-warning", contentType = "warning") {
                        val hasAllowedApps = AutomationActivity.parsePackages(persistentState.appTriggerPackages).isNotEmpty()
                        DnsAutomationWarningBanner(hasAllowedApps = hasAllowedApps)
                    }
                }

                if (notice != null) {
                    item(key = "notice", contentType = "notice") {
                        Text(
                            text = notice!!,
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }

                if (inlineError != null) {
                    item(key = "inline-error", contentType = "error") {
                        Text(
                            text = inlineError!!,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }

                item(key = "protocol-track", contentType = "tabs") {
                    DnsProtocolTrack(
                        active = activeTab,
                        activeDnsType = activeType,
                        onSelect = {
                            activeTab = it
                            inlineError = null
                        },
                    )
                }

                item(key = "section-header-${activeTab.name}", contentType = "header") {
                    TvSectionHeader(
                        text = when (activeTab) {
                            DnsTab.SYSTEM -> stringResource(R.string.network_dns)
                            DnsTab.RDNS -> stringResource(R.string.tv_dns_section_rdns_profiles)
                            else -> stringResource(
                                R.string.tv_dns_section_resolvers_fmt,
                                stringResource(activeTab.labelRes),
                                rows.size,
                            )
                        },
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (activeTab == DnsTab.DNSCRYPT) {
                                HeaderUtilityPill(
                                    icon = Icons.Filled.Hub,
                                    label = stringResource(R.string.cd_dnscrypt_relay_heading),
                                    onClick = { navController?.navigate("dns/dnscrypt/relays") },
                                )
                            }
                            val addRoute = activeTab.addRoute
                            if (addRoute != null && activeTab != DnsTab.RDNS) {
                                HeaderUtilityPill(
                                    icon = Icons.Filled.Add,
                                    label = stringResource(R.string.tv_dns_add_custom),
                                    highlighted = true,
                                    onClick = { navController?.navigate(addRoute) },
                                )
                            }
                        }
                    }
                }

                if (activeTab == DnsTab.SYSTEM) {
                    item(key = "system-panel", contentType = "system_panel") {
                        SystemDnsPanel(
                            isSelected = activeType == AppConfig.DnsType.SYSTEM_DNS,
                            reloadKey = reloadKey,
                            connectedDnsName = connectedDnsName,
                            onError = { inlineError = it },
                            onDone = {
                                reloadKey++
                                showToast(context.getString(R.string.network_dns))
                            },
                        )
                    }
                } else if (activeTab == DnsTab.RDNS) {
                    if (rows.isEmpty()) {
                        item(key = "empty-rdns", contentType = "empty") {
                            Text(
                                text = stringResource(R.string.tv_dns_empty_rdns),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 6.dp, top = 8.dp),
                            )
                        }
                    } else {
                        val orderedRdns = rows.sortedByDescending { it.name == Constants.RETHINK_DNS_PLUS }
                        items(
                            items = orderedRdns,
                            key = { row -> "rdns-${row.key}" },
                            contentType = { "rdns_profile_card" },
                        ) { row ->
                            val isPlus = row.name == Constants.RETHINK_DNS_PLUS
                            RdnsProfileCard(
                                row = row,
                                isPlus = isPlus,
                                blocklistCount = rdnsBlocklistCount,
                                onSelect = {
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            DnsEndpointStore.activate(DnsTab.RDNS, row.key)
                                        }
                                        when (res) {
                                            ActivateResult.SUCCESS -> {
                                                inlineError = null
                                                reloadKey++
                                                if (!row.isSelected) {
                                                    showToast(
                                                        context,
                                                        context.getString(R.string.tv_dns_switched_toast_fmt, row.name),
                                                    )
                                                }
                                            }
                                            ActivateResult.LOCKDOWN_CONFLICT -> {
                                                inlineError = context.getString(R.string.lockdown_check_setting_disabled)
                                            }
                                            ActivateResult.NOT_FOUND -> {
                                                inlineError = context.getString(R.string.tv_dns_err_activate)
                                            }
                                        }
                                    }
                                },
                                onConfigureBlocklists = if (isPlus) {
                                    { navController?.navigate("dns/rdns-plus") }
                                } else {
                                    null
                                },
                            )
                        }
                    }
                    item(key = "rdns-upstream-strip", contentType = "rdns_upstream") {
                        Spacer(Modifier.height(TvSpacing.RowGap))
                        RdnsUpstreamStrip(
                            reloadKey = reloadKey,
                            onSwitchEngine = { toMax ->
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
                        )
                    }
                } else if (rows.isEmpty()) {
                    item(key = "empty-${activeTab.name}", contentType = "empty") {
                        Text(
                            text = when (activeTab) {
                                DnsTab.SMART -> stringResource(R.string.tv_dns_empty_smart)
                                else -> stringResource(
                                    R.string.tv_dns_empty_tab_fmt,
                                    stringResource(activeTab.labelRes),
                                )
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 6.dp, top = 8.dp),
                        )
                    }
                } else {
                    val rowPairs = rows.chunked(2)
                    items(
                        items = rowPairs,
                        key = { pair -> "${activeTab.name}-${pair.first().key}" },
                        contentType = { "dns_row_pair" },
                    ) { pair ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            pair.forEach { row ->
                                Box(modifier = Modifier.weight(1f)) {
                                    DnsRowItem(
                                        row = row,
                                        onSelect = {
                                            val selectedTab = activeTab
                                            scope.launch {
                                                val res = withContext(Dispatchers.IO) {
                                                    DnsEndpointStore.activate(selectedTab, row.key)
                                                }
                                                when (res) {
                                                    ActivateResult.SUCCESS -> {
                                                        inlineError = null
                                                        reloadKey++
                                                        if (!row.isSelected) {
                                                            showToast(
                                                                context,
                                                                context.getString(R.string.tv_dns_switched_toast_fmt, row.name),
                                                            )
                                                        }
                                                    }
                                                    ActivateResult.LOCKDOWN_CONFLICT -> {
                                                        inlineError = context.getString(R.string.lockdown_check_setting_disabled)
                                                    }
                                                    ActivateResult.NOT_FOUND -> {
                                                        inlineError = context.getString(R.string.tv_dns_err_activate)
                                                    }
                                                }
                                            }
                                        },
                                        onEdit = if (row.isCustom && row.id > 0) {
                                            { navController?.navigate("${activeTab.addRoute}?id=${row.id}") }
                                        } else {
                                            null
                                        },
                                        onDelete = if (row.isCustom && !row.isSelected) {
                                            { pendingDelete = activeTab to row }
                                        } else {
                                            null
                                        },
                                    )
                                }
                            }
                            if (pair.size == 1) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { (tab, row) ->
        val (titleRes, msgRes) = deleteDialogStrings(tab)
        RulesConfirmDialog(
            title = stringResource(titleRes),
            message = stringResource(msgRes),
            confirmLabel = stringResource(R.string.lbl_delete),
            onConfirm = {
                val keyToDelete = row.key
                pendingDelete = null
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { DnsEndpointStore.delete(tab, keyToDelete) }
                    withContext(Dispatchers.Main) {
                        if (ok) {
                            reloadKey++
                            showToast(context.getString(deleteSuccessRes(tab)))
                        } else {
                            inlineError = context.getString(R.string.tv_dns_err_delete)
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
private fun HeaderUtilityPill(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Pill),
        colors = if (highlighted) {
            TvSurfaceStyles.railItemColors(selected = true)
        } else {
            TvSurfaceStyles.rowColors(
                container = TvColors.SurfaceContainerHigh,
                content = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Pill),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/**
 * Tier 2 — Recessed segmented track for DNS transport selection.
 * Visually separates protocol tabs from action buttons and engine controls.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun DnsProtocolTrack(
    active: DnsTab,
    activeDnsType: AppConfig.DnsType,
    onSelect: (DnsTab) -> Unit,
) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Pill,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Pill),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DnsTab.entries.forEach { tab ->
                key(tab) {
                    TvSelectableChip(
                        label = stringResource(tab.labelRes),
                        selected = tab == active,
                        statusDotColor = if (tab.matchesDnsType(activeDnsType)) TvColors.Success else null,
                        onClick = { onSelect(tab) },
                    )
                }
            }
        }
    }
}

/** Rethink DNS profile card with blocklist configuration action for Rethink Plus. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun RdnsProfileCard(
    row: DnsRow,
    isPlus: Boolean,
    blocklistCount: Int,
    onSelect: () -> Unit,
    onConfigureBlocklists: (() -> Unit)?,
) {
    val fallbackDesc = stringResource(
        if (isPlus) R.string.tv_dns_rdns_plus_desc else R.string.tv_dns_rdns_default_desc,
    )
    val baseDesc = row.desc.ifBlank { fallbackDesc }
    val description = if (isPlus && blocklistCount > 0) {
        stringResource(R.string.tv_dns_rdns_active_desc_fmt, blocklistCount, baseDesc)
    } else {
        baseDesc
    }
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
    ) {
        Surface(
            onClick = onSelect,
            shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Large),
            colors = TvSurfaceStyles.selectableRowColors(selected = row.isSelected),
            border = TvSurfaceStyles.interactiveBorder(
                shape = TvShapes.Large,
                restingColor = if (row.isSelected) TvColors.Primary else TvColors.BorderVariant,
            ),
            interactionSource = interactionSource,
            modifier = Modifier
                .weight(1f)
                .semantics {
                    role = Role.RadioButton
                    selected = row.isSelected
                },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DnsSelectionIndicator(selected = row.isSelected, focused = focused)
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = row.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = if (row.isSelected) FontWeight.Bold else FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (isPlus && blocklistCount > 0) {
                            Spacer(Modifier.width(8.dp))
                            TagPill(stringResource(R.string.blocklist_count_home_screen, blocklistCount.toString()))
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = description,
                        color = if (row.isSelected) {
                            LocalContentColor.current.copy(alpha = 0.8f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (row.isSelected) {
                    Spacer(Modifier.width(12.dp))
                    ActivePill(focused = focused)
                } else if (focused) {
                    Spacer(Modifier.width(12.dp))
                    SelectPromptPill()
                }
            }
        }
        if (onConfigureBlocklists != null) {
            TvButton(
                text = stringResource(R.string.tv_dns_configure_blocklists),
                leadingIcon = Icons.Filled.Shield,
                onClick = onConfigureBlocklists,
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
            )
        }
    }
}

/** Secondary upstream infrastructure selector (`Sky` vs `Max`). */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RdnsUpstreamStrip(
    reloadKey: Int,
    onSwitchEngine: (Boolean) -> Unit,
) {
    val isMax by produceState(false, reloadKey) {
        value = withContext(Dispatchers.IO) {
            runCatching { DnsEndpointStore.isRdnsMax() }.getOrDefault(false)
        }
    }
    RdnsUpstreamStripContent(isMax = isMax, onSwitchEngine = onSwitchEngine)
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun RdnsUpstreamStripContent(
    isMax: Boolean,
    onSwitchEngine: (Boolean) -> Unit,
) {

    androidx.tv.material3.Surface(
        shape = TvShapes.Medium,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Medium),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.tv_dns_upstream_network),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = if (isMax) {
                        stringResource(R.string.tv_dns_upstream_max_desc_fmt, stringResource(R.string.rethink_max_desc))
                    } else {
                        stringResource(R.string.tv_dns_upstream_sky_desc_fmt, stringResource(R.string.rethink_sky_desc))
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TvSelectableChip(
                    label = stringResource(R.string.radio_sky_btn),
                    selected = !isMax,
                    onClick = { if (isMax) onSwitchEngine(false) },
                )
                TvSelectableChip(
                    label = stringResource(R.string.radio_max_btn),
                    selected = isMax,
                    onClick = { if (!isMax) onSwitchEngine(true) },
                )
            }
        }
    }
}

/** System DNS panel with the phone's lockdown guard. */
@Composable
private fun SystemDnsPanel(
    isSelected: Boolean,
    reloadKey: Int,
    connectedDnsName: String,
    onError: (String) -> Unit,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val persistentState = koinInject<PersistentState>()
    val scope = rememberCoroutineScope()
    val sysDns by produceState<String?>(null, reloadKey, connectedDnsName) {
        value = withContext(Dispatchers.IO) {
            runCatching { VpnController.getSystemDns() }.getOrDefault("")
        }
    }
    androidx.tv.material3.Surface(
        shape = TvShapes.Medium,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Medium),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(TvSpacing.ContentHorizontal),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TvStatusDot(
                    color = if (isSelected) TvColors.Success else TvColors.DisabledContent,
                )
                Text(
                    text = sysDns?.takeIf { it.isNotBlank() } ?: stringResource(R.string.tv_dns_system_start_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                if (isSelected) {
                    ActivePill()
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                PrimaryButton(
                    label = stringResource(if (isSelected) R.string.tv_dns_system_using else R.string.lbl_enable),
                    enabled = sysDns != null && !isSelected,
                ) {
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
                    SecondaryButton(label = stringResource(R.string.dns_info_neutral)) {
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
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun DnsAutomationWarningBanner(hasAllowedApps: Boolean) {
    val title = stringResource(
        R.string.two_argument_dot,
        stringResource(R.string.tasker_dns_automation_title),
        stringResource(if (hasAllowedApps) R.string.lbl_active else R.string.lbl_inactive)
    )
    val descRes = if (hasAllowedApps) {
        R.string.dns_automation_warning_desc_active
    } else {
        R.string.dns_automation_warning_desc_no_apps
    }
    androidx.tv.material3.Surface(
        shape = TvShapes.Large,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainer,
            contentColor = TvColors.OnSurface,
        ),
        border = Border(
            border = BorderStroke(1.dp, TvColors.Warning.copy(alpha = 0.65f)),
            shape = TvShapes.Large,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Info,
                contentDescription = null,
                tint = TvColors.Warning,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = TvColors.Warning,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(descRes),
                    color = TvColors.OnSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CurrentResolverBanner(name: String, type: AppConfig.DnsType) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Large,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Large),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .background(TvColors.PrimaryContainer, TvShapes.Small),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.tv_rail_dns),
                    contentDescription = null,
                    tint = TvColors.OnPrimaryContainer,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            TvStatusDot(
                color = if (name == "—") TvColors.Warning else TvColors.Success,
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = stringResource(R.string.tv_dns_connected_via),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.width(8.dp))
            AnimatedContent(
                targetState = name,
                transitionSpec = { fadeIn(TvMotion.quick()) togetherWith fadeOut(TvMotion.quick()) },
                label = "connectedDnsName",
                modifier = Modifier.weight(1f),
            ) { currentName ->
                Text(
                    text = currentName,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(TvSpacing.CardGap))
            key(type) {
                TypePill(type)
            }
        }
    }
}

@Composable
private fun TypePill(type: AppConfig.DnsType) {
    val label = stringResource(
        when (type) {
            AppConfig.DnsType.DOH -> R.string.other_dns_list_tab1
            AppConfig.DnsType.DOT -> R.string.lbl_dot
            AppConfig.DnsType.ODOH -> R.string.lbl_odoh
            AppConfig.DnsType.DNSCRYPT -> R.string.cd_dns_crypt_name_default
            AppConfig.DnsType.DNS_PROXY -> R.string.configure_dns_connected_dns_proxy_status
            AppConfig.DnsType.RETHINK_REMOTE -> R.string.lbl_rdns
            AppConfig.DnsType.SYSTEM_DNS -> R.string.fapps_filter_parent_system
            AppConfig.DnsType.SMART_DNS -> R.string.tv_dns_pill_smart
        },
    )
    Box(
        modifier = Modifier
            .background(TvColors.PrimaryContainer, TvShapes.Pill)
            .border(1.dp, TvColors.OnPrimaryContainer.copy(alpha = 0.24f), TvShapes.Pill)
            .padding(horizontal = 14.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            color = TvColors.OnPrimaryContainer,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * Compact endpoint card with optional sibling Edit / Delete pills so
 * D-pad Left/Right moves deterministically without nested focusables.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun DnsRowItem(
    row: DnsRow,
    onSelect: () -> Unit,
    onEdit: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Surface(
            onClick = onSelect,
            shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
            colors = TvSurfaceStyles.selectableRowColors(selected = row.isSelected),
            border = TvSurfaceStyles.interactiveBorder(
                shape = TvShapes.Medium,
                restingColor = if (row.isSelected) TvColors.Primary else TvColors.BorderVariant,
            ),
            interactionSource = interactionSource,
            modifier = Modifier
                .weight(1f)
                .height(68.dp)
                .semantics {
                    role = Role.RadioButton
                    selected = row.isSelected
                },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DnsSelectionIndicator(selected = row.isSelected, focused = focused)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = row.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = if (row.isSelected) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (row.isCustom) {
                            Spacer(Modifier.width(8.dp))
                            TagPill(stringResource(R.string.tv_dns_tag_custom))
                        }
                    }
                    if (row.url.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = row.url,
                            color = if (row.isSelected) {
                                LocalContentColor.current.copy(alpha = 0.8f)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (row.isSelected) {
                    Spacer(Modifier.width(10.dp))
                    ActivePill(focused = focused)
                } else if (focused) {
                    Spacer(Modifier.width(10.dp))
                    SelectPromptPill()
                }
            }
        }
        if (onEdit != null) {
            RowActionPill(label = stringResource(R.string.rt_edit_dialog_positive), onClick = onEdit)
        }
        if (onDelete != null) {
            RowActionPill(
                label = stringResource(R.string.lbl_delete),
                destructive = true,
                onClick = onDelete,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RowActionPill(
    label: String,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Pill),
        colors = if (destructive) {
            TvSurfaceStyles.destructiveButtonColors()
        } else {
            TvSurfaceStyles.secondaryButtonColors()
        },
        border = if (destructive) {
            TvSurfaceStyles.primaryButtonBorder(shape = TvShapes.Pill)
        } else {
            TvSurfaceStyles.interactiveBorder(shape = TvShapes.Pill)
        },
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

/** Per-type delete dialog copy, mirroring the phone adapters. */
private fun deleteDialogStrings(tab: DnsTab): Pair<Int, Int> = when (tab) {
    DnsTab.DOH -> R.string.doh_custom_url_remove_dialog_title to R.string.doh_custom_url_remove_dialog_message
    DnsTab.DOT -> R.string.dot_custom_url_remove_dialog_title to R.string.dot_custom_url_remove_dialog_message
    DnsTab.ODOH -> R.string.tv_odoh_remove_title to R.string.tv_odoh_remove_message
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

@Composable
private fun DnsSelectionIndicator(
    selected: Boolean,
    focused: Boolean,
) {
    val size = 22.dp
    if (selected) {
        val circleFill = if (focused) TvColors.OnPrimary else TvColors.Success
        val checkTint = if (focused) TvColors.Primary else TvColors.OnSuccess
        Box(
            modifier = Modifier
                .size(size)
                .background(circleFill, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = checkTint,
                modifier = Modifier.size(14.dp),
            )
        }
    } else {
        val ringColor = if (focused) {
            TvColors.PrimaryBright
        } else {
            TvColors.OnSurfaceVariant.copy(alpha = 0.72f)
        }
        Box(
            modifier = Modifier
                .size(size)
                .border(2.dp, ringColor, CircleShape),
        )
    }
}

@Composable
private fun ActivePill(focused: Boolean = false) {
    val bg = if (focused) TvColors.OnPrimary.copy(alpha = 0.16f) else TvColors.SuccessContainer
    val fg = if (focused) TvColors.OnPrimary else TvColors.Success
    Box(
        modifier = Modifier
            .background(bg, TvShapes.Pill)
            .then(
                if (focused) {
                    Modifier.border(1.dp, TvColors.OnPrimary.copy(alpha = 0.3f), TvShapes.Pill)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(
            stringResource(R.string.lbl_active),
            color = fg,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun SelectPromptPill() {
    Box(
        modifier = Modifier
            .background(TvColors.PrimaryContainer, TvShapes.Pill)
            .border(1.dp, TvColors.Primary.copy(alpha = 0.45f), TvShapes.Pill)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    ) {
        Text(
            text = stringResource(R.string.tv_dns_action_select),
            color = TvColors.OnPrimaryContainer,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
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
            maxLines = 1,
            softWrap = false,
        )
    }
}

private fun showToast(context: Context, msg: String) {
    Utilities.showToastUiCentered(context, msg, Toast.LENGTH_SHORT)
}
