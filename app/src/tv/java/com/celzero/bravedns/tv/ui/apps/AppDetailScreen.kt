/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.apps

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.database.CustomDomainDAO
import com.celzero.bravedns.database.CustomIpDao
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.rememberAsImmutableState
import com.celzero.bravedns.tv.ui.rules.DomainRuleCard
import com.celzero.bravedns.tv.ui.rules.DomainRuleRow
import com.celzero.bravedns.tv.ui.rules.IpRuleCard
import com.celzero.bravedns.tv.ui.rules.IpRuleRow
import com.celzero.bravedns.tv.ui.rules.PendingRuleDelete
import com.celzero.bravedns.tv.ui.rules.RulesConfirmDialog
import com.celzero.bravedns.tv.ui.rules.applyDomainStatus
import com.celzero.bravedns.tv.ui.rules.applyIpStatus
import com.celzero.bravedns.tv.ui.rules.displayAddress
import com.celzero.bravedns.tv.ui.rules.nextDomainStatus
import com.celzero.bravedns.tv.ui.rules.nextIpStatus
import com.celzero.bravedns.tv.ui.rules.toEntity
import com.celzero.bravedns.tv.ui.rules.toRow
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * Detail screen for a single app — the equivalent of upstream's
 * `AppInfoActivity`:
 *
 *  * **Firewall rule** — Allow / Block, Bypass universal, Bypass DNS & Firewall,
 *    Isolate, Exclude from VPN.
 *  * **Rule explanation** — Crisp one-liner directly above Connection class
 *    describing what the active (or currently focused) firewall rule does.
 *  * **Connection class** — Allow, Block all, Block metered, Block Wi-Fi.
 *    Disabled when Firewall rule is anything other than NONE.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun AppDetailScreen(uid: Int, navController: NavController? = null) {
    val scope = rememberCoroutineScope()
    val customDomainDao = koinInject<CustomDomainDAO>()
    val customIpDao = koinInject<CustomIpDao>()

    // Backed by the app-list LiveData so rule writes (which post a fresh
    // snapshot via informObservers) re-project this row and refresh the UI.
    val rowState = rememberAsImmutableState(
        liveData = FirewallManager.getApplistObserver(),
        initial = null as AppRow?,
    ) { apps -> apps.orEmpty().firstOrNull { it.uid == uid }?.toRow() }
    val row = rowState.value

    if (row == null) {
        TvScreenScaffold(
            title = stringResource(R.string.settings_dns_proxy_dialog_app),
            subtitle = stringResource(R.string.loading),
        ) {
            Text(
                stringResource(R.string.tv_app_detail_not_found_fmt, uid),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val domainRows by produceState(initialValue = emptyList<DomainRuleRow>(), uid, customDomainDao) {
        customDomainDao.observeDomainsByUID(uid)
            .map { list -> list.map { it.toRow() } }
            .flowOn(Dispatchers.IO)
            .collect { value = it }
    }

    val ipRows by produceState(initialValue = emptyList<IpRuleRow>(), uid, customIpDao) {
        customIpDao.observeRulesByUid(uid)
            .map { list -> list.map { it.toRow() } }
            .flowOn(Dispatchers.IO)
            .collect { value = it }
    }

    var focusedFirewallRule by remember { mutableStateOf<FirewallManager.FirewallStatus?>(null) }
    val previewedRule = focusedFirewallRule ?: row.firewallStatus
    var activeRuleKind by rememberSaveable { mutableStateOf(AppRuleKind.DOMAINS) }
    var pendingDelete by remember { mutableStateOf<PendingRuleDelete?>(null) }

    val appDisplayName = row.appName.ifBlank { row.packageName }
    val systemSuffix = stringResource(R.string.fapps_filter_parent_system).lowercase()
    TvScreenScaffold(
        title = appDisplayName,
        subtitle = buildString {
            append(row.packageName)
            if (row.isSystemApp) append(" · ").append(systemSuffix)
            if (row.appCategory.isNotBlank()) append(" · ").append(row.appCategory)
        },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (pendingDelete != null) {
                        Modifier.focusProperties { canFocus = false }
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.TopCenter,
        ) {
            LazyColumn(
                modifier = Modifier
                    .widthIn(max = 1040.dp)
                    .fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
                contentPadding = PaddingValues(bottom = 32.dp),
            ) {
                item(key = "identity-header", contentType = "identity") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AppIcon(packageName = row.packageName, size = 96)
                        Spacer(Modifier.width(TvSpacing.ContentHorizontal))
                        Column {
                            StatusPill(row.firewallStatus, row.connectionStatus)
                            Spacer(Modifier.height(TvSpacing.RowGap))
                            Text(
                                text = stringResource(R.string.app_id_uid_only, row.uid),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }

                item(key = "firewall-policy", contentType = "policy") {
                    Spacer(Modifier.height(8.dp))
                    AppFirewallPolicySection(
                        firewallStatus = row.firewallStatus,
                        connectionStatus = row.connectionStatus,
                        excludeEnabled = !row.isUnknownPackage,
                        previewedRule = previewedRule,
                        onFocusRule = { focusedRule ->
                            focusedFirewallRule = focusedRule
                        },
                        onSelectFirewallStatus = { selected ->
                            scope.launch(Dispatchers.IO) {
                                FirewallManager.updateFirewallStatus(
                                    uid = uid,
                                    firewallStatus = selected,
                                    connectionStatus = row.connectionStatus,
                                )
                            }
                        },
                        onSelectConnectionStatus = { selected ->
                            scope.launch(Dispatchers.IO) {
                                FirewallManager.updateFirewallStatus(
                                    uid = uid,
                                    firewallStatus = FirewallManager.FirewallStatus.NONE,
                                    connectionStatus = selected,
                                )
                            }
                        },
                    )
                }

                appCustomRulesItems(
                    activeKind = activeRuleKind,
                    domainRows = domainRows,
                    ipRows = ipRows,
                    onSelectKind = { activeRuleKind = it },
                    onAddRule = navController?.let { nav ->
                        {
                            val route = when (activeRuleKind) {
                                AppRuleKind.DOMAINS -> "rules/add/domain?uid=$uid"
                                AppRuleKind.IPS -> "rules/add/ip?uid=$uid"
                            }
                            nav.navigate(route)
                        }
                    },
                    onToggleDomain = { domainRow ->
                        scope.launch(Dispatchers.IO) {
                            applyDomainStatus(domainRow, nextDomainStatus(domainRow.status))
                        }
                    },
                    onDeleteDomain = { domainRow ->
                        pendingDelete = PendingRuleDelete.DomainRule(domainRow)
                    },
                    onToggleIp = { ipRow ->
                        scope.launch(Dispatchers.IO) {
                            applyIpStatus(ipRow, nextIpStatus(ipRow.status, universal = false))
                        }
                    },
                    onDeleteIp = { ipRow ->
                        pendingDelete = PendingRuleDelete.IpRule(ipRow)
                    },
                )
            }
        }

        pendingDelete?.let { pending ->
            RulesConfirmDialog(
                title = stringResource(R.string.tv_rules_delete_title),
                message = when (pending) {
                    is PendingRuleDelete.DomainRule -> stringResource(
                        R.string.tv_rules_delete_domain_scope_msg_fmt,
                        pending.row.domain,
                        appDisplayName,
                    )
                    is PendingRuleDelete.IpRule -> stringResource(
                        R.string.tv_rules_delete_ip_scope_msg_fmt,
                        displayAddress(pending.row),
                        appDisplayName,
                    )
                },
                confirmLabel = stringResource(R.string.lbl_delete),
                onConfirm = {
                    pendingDelete = null
                    scope.launch(Dispatchers.IO) {
                        when (pending) {
                            is PendingRuleDelete.DomainRule ->
                                DomainRulesManager.deleteRules(listOf(pending.row.toEntity()))
                            is PendingRuleDelete.IpRule ->
                                IpRulesManager.deleteRules(listOf(pending.row.toEntity()))
                        }
                    }
                },
                onDismiss = { pendingDelete = null },
            )
        }
    }
}

internal enum class AppRuleKind {
    DOMAINS,
    IPS,
}

internal fun LazyListScope.appCustomRulesItems(
    activeKind: AppRuleKind,
    domainRows: List<DomainRuleRow>,
    ipRows: List<IpRuleRow>,
    onSelectKind: (AppRuleKind) -> Unit,
    onAddRule: (() -> Unit)?,
    onToggleDomain: (DomainRuleRow) -> Unit,
    onDeleteDomain: (DomainRuleRow) -> Unit,
    onToggleIp: (IpRuleRow) -> Unit,
    onDeleteIp: (IpRuleRow) -> Unit,
) {
    item(key = "custom-rules-header", contentType = "custom_rules_header") {
        Spacer(Modifier.height(4.dp))
        AppCustomRulesHeader(
            activeKind = activeKind,
            domainCount = domainRows.size,
            ipCount = ipRows.size,
            onSelectKind = onSelectKind,
            onAddRule = onAddRule,
        )
    }

    when (activeKind) {
        AppRuleKind.DOMAINS -> {
            if (domainRows.isEmpty()) {
                item(key = "custom-rules-empty-domains", contentType = "custom_rules_empty") {
                    AppCustomRulesEmptyCard(stringResource(R.string.tv_app_detail_no_domain_rules))
                }
            } else {
                items(
                    items = domainRows,
                    key = { "app-domain-${it.key}" },
                    contentType = { "domain_rule" },
                ) { domainRow ->
                    DomainRuleCard(
                        row = domainRow,
                        next = nextDomainStatus(domainRow.status),
                        onSelect = { onToggleDomain(domainRow) },
                        onDelete = { onDeleteDomain(domainRow) },
                    )
                }
            }
        }
        AppRuleKind.IPS -> {
            if (ipRows.isEmpty()) {
                item(key = "custom-rules-empty-ips", contentType = "custom_rules_empty") {
                    AppCustomRulesEmptyCard(stringResource(R.string.tv_app_detail_no_ip_rules))
                }
            } else {
                items(
                    items = ipRows,
                    key = { "app-ip-${it.key}" },
                    contentType = { "ip_rule" },
                ) { ipRow ->
                    IpRuleCard(
                        row = ipRow,
                        next = nextIpStatus(ipRow.status, universal = false),
                        onSelect = { onToggleIp(ipRow) },
                        onDelete = { onDeleteIp(ipRow) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AppCustomRulesHeader(
    activeKind: AppRuleKind,
    domainCount: Int,
    ipCount: Int,
    onSelectKind: (AppRuleKind) -> Unit,
    onAddRule: (() -> Unit)?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionLabel(stringResource(R.string.tv_app_detail_section_custom_rules))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier
                    .background(TvColors.SurfaceContainerLow, TvShapes.Pill)
                    .border(1.dp, TvColors.BorderVariant, TvShapes.Pill)
                    .padding(5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TvSelectableChip(
                    label = stringResource(R.string.tv_app_detail_domains_tab_fmt, domainCount),
                    selected = activeKind == AppRuleKind.DOMAINS,
                    onClick = { onSelectKind(AppRuleKind.DOMAINS) },
                )
                TvSelectableChip(
                    label = stringResource(R.string.tv_app_detail_ips_tab_fmt, ipCount),
                    selected = activeKind == AppRuleKind.IPS,
                    onClick = { onSelectKind(AppRuleKind.IPS) },
                )
            }
            if (onAddRule != null) {
                TvButton(
                    text = stringResource(R.string.tv_rules_add_btn),
                    onClick = onAddRule,
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AppCustomRulesEmptyCard(text: String) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Medium,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Medium),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
        )
    }
}

@Composable
internal fun AppFirewallPolicySection(
    firewallStatus: FirewallManager.FirewallStatus,
    connectionStatus: FirewallManager.ConnectionStatus,
    excludeEnabled: Boolean,
    previewedRule: FirewallManager.FirewallStatus,
    onFocusRule: (FirewallManager.FirewallStatus?) -> Unit,
    onSelectFirewallStatus: (FirewallManager.FirewallStatus) -> Unit,
    onSelectConnectionStatus: (FirewallManager.ConnectionStatus) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionLabel(stringResource(R.string.tv_app_detail_section_firewall))
        FirewallStatusRow(
            current = firewallStatus,
            excludeEnabled = excludeEnabled,
            onFocusRule = onFocusRule,
            onSelect = onSelectFirewallStatus,
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(TvColors.SurfaceContainer, TvShapes.Medium)
                .border(1.dp, TvColors.BorderVariant, TvShapes.Medium)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            AnimatedContent(
                targetState = firewallRuleSummaryRes(previewedRule, connectionStatus),
                transitionSpec = { fadeIn(TvMotion.quick()) togetherWith fadeOut(TvMotion.quick()) },
                label = "firewallRuleSummary",
            ) { summaryRes ->
                Text(
                    text = stringResource(summaryRes),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        Spacer(Modifier.height(4.dp))
        SectionLabel(stringResource(R.string.tv_app_detail_section_conn_class))
        val classDisabled = firewallStatus != FirewallManager.FirewallStatus.NONE
        ConnectionStatusRow(
            current = connectionStatus,
            enabled = !classDisabled,
            onSelect = onSelectConnectionStatus,
        )
        if (classDisabled) {
            Spacer(Modifier.height(TvSpacing.RowGap))
            Text(
                stringResource(R.string.tv_app_detail_conn_class_hint),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** One-line summary of the active firewall and connection rules for an app. */
@StringRes
internal fun firewallRuleSummaryRes(
    firewallStatus: FirewallManager.FirewallStatus,
    connectionStatus: FirewallManager.ConnectionStatus,
): Int = when (firewallStatus) {
    FirewallManager.FirewallStatus.NONE -> when (connectionStatus) {
        FirewallManager.ConnectionStatus.ALLOW -> R.string.tv_app_summary_allow
        FirewallManager.ConnectionStatus.BOTH -> R.string.tv_app_summary_block_both
        FirewallManager.ConnectionStatus.METERED -> R.string.tv_app_summary_block_metered
        FirewallManager.ConnectionStatus.UNMETERED -> R.string.tv_app_summary_block_unmetered
    }
    FirewallManager.FirewallStatus.BYPASS_UNIVERSAL -> R.string.tv_app_summary_bypass_universal
    FirewallManager.FirewallStatus.BYPASS_DNS_FIREWALL -> R.string.tv_app_summary_bypass_dns_fw
    FirewallManager.FirewallStatus.ISOLATE -> R.string.tv_app_summary_isolate
    FirewallManager.FirewallStatus.EXCLUDE -> R.string.tv_app_summary_exclude
}

internal fun firewallRuleOptionRes(): List<Pair<FirewallManager.FirewallStatus, Int>> = listOf(
    FirewallManager.FirewallStatus.NONE to R.string.tv_app_rule_allow_block,
    FirewallManager.FirewallStatus.BYPASS_UNIVERSAL to R.string.bypass_universal,
    FirewallManager.FirewallStatus.BYPASS_DNS_FIREWALL to R.string.bypass_dns_firewall,
    FirewallManager.FirewallStatus.ISOLATE to R.string.isolate,
    FirewallManager.FirewallStatus.EXCLUDE to R.string.tv_app_rule_exclude,
)

internal fun firewallRuleSummary(
    firewallStatus: FirewallManager.FirewallStatus,
    connectionStatus: FirewallManager.ConnectionStatus,
): String = when (firewallStatus) {
    FirewallManager.FirewallStatus.NONE -> when (connectionStatus) {
        FirewallManager.ConnectionStatus.ALLOW ->
            "Allowed on Wi-Fi and metered networks; universal DNS and firewall rules apply."
        FirewallManager.ConnectionStatus.BOTH ->
            "Blocked on all networks (Wi-Fi and metered)."
        FirewallManager.ConnectionStatus.METERED ->
            "Blocked on metered networks; allowed on Wi-Fi with universal DNS and firewall rules."
        FirewallManager.ConnectionStatus.UNMETERED ->
            "Blocked on Wi-Fi; allowed on metered networks with universal DNS and firewall rules."
    }
    FirewallManager.FirewallStatus.BYPASS_UNIVERSAL ->
        "Bypasses universal firewall rules; encrypted DNS and DNS blocklists still apply."
    FirewallManager.FirewallStatus.BYPASS_DNS_FIREWALL ->
        "Bypasses both DNS filtering and all firewall rules while staying inside the VPN tunnel."
    FirewallManager.FirewallStatus.ISOLATE ->
        "Lockdown mode: blocks all connections except domains and IPs explicitly trusted for this app."
    FirewallManager.FirewallStatus.EXCLUDE ->
        "Excluded from the VPN tunnel completely; traffic goes directly over the system network."
}

internal fun firewallRuleOptions(): List<Pair<FirewallManager.FirewallStatus, String>> = listOf(
    FirewallManager.FirewallStatus.NONE to "Allow / Block",
    FirewallManager.FirewallStatus.BYPASS_UNIVERSAL to "Bypass universal",
    FirewallManager.FirewallStatus.BYPASS_DNS_FIREWALL to "Bypass DNS & Firewall",
    FirewallManager.FirewallStatus.ISOLATE to "Isolate",
    FirewallManager.FirewallStatus.EXCLUDE to "Exclude from VPN",
)

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text.uppercase(),
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.padding(top = 4.dp, bottom = 4.dp, start = 2.dp),
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun FirewallStatusRow(
    current: FirewallManager.FirewallStatus,
    excludeEnabled: Boolean,
    onFocusRule: (FirewallManager.FirewallStatus?) -> Unit,
    onSelect: (FirewallManager.FirewallStatus) -> Unit,
) {
    val optionRes = remember { firewallRuleOptionRes() }
    val options = optionRes.map { (status, resId) -> status to stringResource(resId) }
    SegmentedButtons(
        options = options,
        current = current,
        enabled = true,
        // updateFirewallStatus silently ignores EXCLUDE for unknown/synthetic
        // packages, so grey the option out instead of showing a dead button.
        enabledFor = { it != FirewallManager.FirewallStatus.EXCLUDE || excludeEnabled },
        onFocusItem = onFocusRule,
        onSelect = onSelect,
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ConnectionStatusRow(
    current: FirewallManager.ConnectionStatus,
    enabled: Boolean,
    onSelect: (FirewallManager.ConnectionStatus) -> Unit,
) {
    val optionRes = remember {
        listOf(
            FirewallManager.ConnectionStatus.ALLOW to R.string.allow,
            FirewallManager.ConnectionStatus.BOTH to R.string.tv_app_conn_block_all,
            FirewallManager.ConnectionStatus.METERED to R.string.fapps_metered_block_dialog_title,
            FirewallManager.ConnectionStatus.UNMETERED to R.string.tv_app_conn_block_wifi,
        )
    }
    val options = optionRes.map { (status, resId) -> status to stringResource(resId) }
    SegmentedButtons(
        options = options,
        current = current,
        enabled = enabled,
        onSelect = onSelect,
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun <T> SegmentedButtons(
    options: List<Pair<T, String>>,
    current: T,
    enabled: Boolean,
    enabledFor: (T) -> Boolean = { true },
    onFocusItem: ((T?) -> Unit)? = null,
    onSelect: (T) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onFocusItem != null) {
                    Modifier.onFocusChanged { if (!it.hasFocus) onFocusItem(null) }
                } else {
                    Modifier
                },
            )
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
    ) {
        options.forEach { (value, label) ->
            TvSelectableChip(
                label = label,
                selected = value == current,
                onClick = { onSelect(value) },
                enabled = enabled && enabledFor(value),
                modifier = if (onFocusItem != null) {
                    Modifier.onFocusChanged { state ->
                        if (state.isFocused) {
                            onFocusItem(value)
                        }
                    }
                } else {
                    Modifier
                },
            )
        }
    }
}
