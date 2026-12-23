/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.rules

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon as M3Icon
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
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
import com.celzero.bravedns.tv.ui.apps.AppIcon
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.rememberAsImmutableState
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

private enum class RulesTab(@StringRes val labelRes: Int) {
    DOMAINS(R.string.ssv_filter_domains),
    IPS(R.string.ssv_filter_ips),
}

internal enum class RulesScope(@StringRes val labelRes: Int) {
    ALL(R.string.lbl_all),
    UNIVERSAL(R.string.firewall_act_universal_tab),
    PER_APP(R.string.lbl_app_wise),
}

internal data class AppRuleIdentity(
    val uid: Int,
    val appName: String,
    val packageName: String,
)

internal data class AppRuleGroup<T>(
    val uid: Int,
    val appName: String,
    val packageName: String,
    val rules: List<T>,
)

internal data class PartitionedRules<T>(
    val universal: List<T>,
    val perAppGroups: List<AppRuleGroup<T>>,
) {
    val perAppTotalCount: Int get() = perAppGroups.sumOf { it.rules.size }
    val isEmpty: Boolean get() = universal.isEmpty() && perAppGroups.isEmpty()
}

internal fun <T> partitionAndGroupRules(
    rows: List<T>,
    scope: RulesScope,
    query: String,
    appsByUid: Map<Int, AppRuleIdentity>,
    fallbackUnknownApp: String,
    uidOf: (T) -> Int,
    matchesText: (T, String) -> Boolean,
): PartitionedRules<T> {
    val q = query.trim()

    fun resolveAppName(uid: Int): String =
        appsByUid[uid]?.appName?.ifBlank { appsByUid[uid]?.packageName.orEmpty() }
            ?.ifBlank { "$fallbackUnknownApp ($uid)" }
            ?: "$fallbackUnknownApp ($uid)"

    val includeUniversal = scope == RulesScope.ALL || scope == RulesScope.UNIVERSAL
    val includePerApp = scope == RulesScope.ALL || scope == RulesScope.PER_APP

    val universal = if (!includeUniversal) {
        emptyList()
    } else {
        rows.filter { row ->
            uidOf(row) == Constants.UID_EVERYBODY &&
                (q.isEmpty() || matchesText(row, q))
        }
    }

    val perAppGroups = if (!includePerApp) {
        emptyList()
    } else {
        rows.asSequence()
            .filter { row -> uidOf(row) != Constants.UID_EVERYBODY }
            .filter { row ->
                if (q.isEmpty()) return@filter true
                val uid = uidOf(row)
                val app = appsByUid[uid]
                matchesText(row, q) ||
                    (app?.appName?.contains(q, ignoreCase = true) == true) ||
                    (app?.packageName?.contains(q, ignoreCase = true) == true) ||
                    "uid $uid".contains(q, ignoreCase = true)
            }
            .groupBy(uidOf)
            .entries
            .map { (uid, groupRows) ->
                AppRuleGroup(
                    uid = uid,
                    appName = resolveAppName(uid),
                    packageName = appsByUid[uid]?.packageName.orEmpty(),
                    rules = groupRows,
                )
            }
            .sortedWith(compareBy({ it.appName.lowercase() }, { it.uid }))
    }

    return PartitionedRules(universal = universal, perAppGroups = perAppGroups)
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RulesScreen(navController: NavController) {
    val scope = rememberCoroutineScope()
    val customDomainDao = koinInject<CustomDomainDAO>()
    val customIpDao = koinInject<CustomIpDao>()

    var activeTab by rememberSaveable { mutableStateOf(RulesTab.DOMAINS) }
    var activeScope by rememberSaveable { mutableStateOf(RulesScope.ALL) }
    var domainQuery by rememberSaveable { mutableStateOf("") }
    var ipQuery by rememberSaveable { mutableStateOf("") }
    var confirmDeleteAll by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<PendingRuleDelete?>(null) }

    val universalUid = Constants.UID_EVERYBODY
    val addRoute = when (activeTab) {
        RulesTab.DOMAINS -> "rules/add/domain?uid=$universalUid"
        RulesTab.IPS -> "rules/add/ip?uid=$universalUid"
    }

    val appsByUid by rememberAsImmutableState(
        liveData = FirewallManager.getApplistObserver(),
        initial = emptyMap<Int, AppRuleIdentity>(),
    ) { apps ->
        apps.orEmpty().associate { app ->
            app.uid to AppRuleIdentity(
                uid = app.uid,
                appName = app.appName,
                packageName = app.packageName,
            )
        }
    }

    val allDomainRows by produceState(initialValue = emptyList<DomainRuleRow>(), customDomainDao) {
        customDomainDao.observeAllDomains()
            .map { list -> list.map { it.toRow() } }
            .flowOn(Dispatchers.IO)
            .collect { value = it }
    }

    val allIpRows by produceState(initialValue = emptyList<IpRuleRow>(), customIpDao) {
        customIpDao.observeAllActiveRules()
            .map { list -> list.map { it.toRow() } }
            .flowOn(Dispatchers.IO)
            .collect { value = it }
    }

    val unknownAppLabel = stringResource(R.string.tv_rules_unknown_app)

    val partitionedDomains = remember(allDomainRows, activeScope, domainQuery, appsByUid, unknownAppLabel) {
        partitionAndGroupRules(
            rows = allDomainRows,
            scope = activeScope,
            query = domainQuery,
            appsByUid = appsByUid,
            fallbackUnknownApp = unknownAppLabel,
            uidOf = { it.uid },
            matchesText = { row, q -> row.domain.contains(q, ignoreCase = true) },
        )
    }

    val partitionedIps = remember(allIpRows, activeScope, ipQuery, appsByUid, unknownAppLabel) {
        partitionAndGroupRules(
            rows = allIpRows,
            scope = activeScope,
            query = ipQuery,
            appsByUid = appsByUid,
            fallbackUnknownApp = unknownAppLabel,
            uidOf = { it.uid },
            matchesText = { row, q -> displayAddress(row).contains(q, ignoreCase = true) },
        )
    }

    val hasRulesInScope = when (activeTab) {
        RulesTab.DOMAINS -> when (activeScope) {
            RulesScope.ALL -> allDomainRows.isNotEmpty()
            RulesScope.UNIVERSAL -> allDomainRows.any { it.uid == universalUid }
            RulesScope.PER_APP -> allDomainRows.any { it.uid != universalUid }
        }
        RulesTab.IPS -> when (activeScope) {
            RulesScope.ALL -> allIpRows.isNotEmpty()
            RulesScope.UNIVERSAL -> allIpRows.any { it.uid == universalUid }
            RulesScope.PER_APP -> allIpRows.any { it.uid != universalUid }
        }
    }

    TvScreenScaffold(
        title = stringResource(R.string.dc_block_heading),
        subtitle = stringResource(R.string.tv_rules_subtitle),
        compactHeader = true,
        headerTrailing = {
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                TvButton(
                    text = stringResource(R.string.tv_rules_add_btn),
                    onClick = { navController.navigate(addRoute) },
                )
                TvButton(
                    text = stringResource(R.string.univ_ip_delete_dialog_positive),
                    enabled = hasRulesInScope,
                    destructive = true,
                    onClick = { confirmDeleteAll = true },
                )
            }
        },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (confirmDeleteAll || pendingDelete != null) {
                        Modifier.focusProperties { canFocus = false }
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 1040.dp)
                    .fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
                ) {
                    RulesSegmentedTabs(active = activeTab, onSelect = { activeTab = it })
                    val query = if (activeTab == RulesTab.DOMAINS) domainQuery else ipQuery
                    RulesSearchField(
                        query = query,
                        placeholder = stringResource(
                            when (activeTab) {
                                RulesTab.DOMAINS -> if (activeScope == RulesScope.UNIVERSAL) {
                                    R.string.tv_rules_search_domains
                                } else {
                                    R.string.tv_rules_search_domains_all
                                }
                                RulesTab.IPS -> if (activeScope == RulesScope.UNIVERSAL) {
                                    R.string.tv_rules_search_ips
                                } else {
                                    R.string.tv_rules_search_ips_all
                                }
                            },
                        ),
                        onQueryChange = { value ->
                            if (activeTab == RulesTab.DOMAINS) domainQuery = value else ipQuery = value
                        },
                        modifier = Modifier.weight(1f),
                    )
                }

                RulesScopeSegmentedTabs(active = activeScope, onSelect = { activeScope = it })

                when (activeTab) {
                    RulesTab.DOMAINS -> DomainRulesFeed(
                        partitioned = partitionedDomains,
                        hasAnyStoredInScope = hasRulesInScope,
                        scopeFilter = activeScope,
                        query = domainQuery,
                        onToggleStatus = { row ->
                            scope.launch(Dispatchers.IO) {
                                applyDomainStatus(row, nextDomainStatus(row.status))
                            }
                        },
                        onDeleteRequest = { pendingDelete = PendingRuleDelete.DomainRule(it) },
                        onAddForApp = { uid -> navController.navigate("rules/add/domain?uid=$uid") },
                        onOpenApp = { uid -> navController.navigate("apps/$uid") },
                    )
                    RulesTab.IPS -> IpRulesFeed(
                        partitioned = partitionedIps,
                        hasAnyStoredInScope = hasRulesInScope,
                        scopeFilter = activeScope,
                        query = ipQuery,
                        onToggleStatus = { row ->
                            val isUniversal = row.uid == universalUid
                            scope.launch(Dispatchers.IO) {
                                applyIpStatus(row, nextIpStatus(row.status, isUniversal))
                            }
                        },
                        onDeleteRequest = { pendingDelete = PendingRuleDelete.IpRule(it) },
                        onAddForApp = { uid -> navController.navigate("rules/add/ip?uid=$uid") },
                        onOpenApp = { uid -> navController.navigate("apps/$uid") },
                    )
                }
            }
        }

        if (confirmDeleteAll) {
            val tabLabel = stringResource(
                if (activeTab == RulesTab.DOMAINS) R.string.tv_rules_noun_domain else R.string.lbl_ip,
            )
            val confirmMessage = when (activeScope) {
                RulesScope.UNIVERSAL -> stringResource(R.string.tv_rules_delete_all_msg_fmt, tabLabel)
                RulesScope.PER_APP -> stringResource(R.string.tv_rules_delete_all_scope_app_msg_fmt, tabLabel)
                RulesScope.ALL -> stringResource(R.string.tv_rules_delete_all_scope_all_msg_fmt, tabLabel)
            }
            RulesConfirmDialog(
                title = stringResource(R.string.tv_rules_delete_all_title_fmt, tabLabel),
                message = confirmMessage,
                confirmLabel = stringResource(R.string.univ_ip_delete_dialog_positive),
                onConfirm = {
                    confirmDeleteAll = false
                    val tab = activeTab
                    val scopeAtConfirm = activeScope
                    val perAppDomainUids = allDomainRows
                        .asSequence()
                        .map { it.uid }
                        .filter { it != universalUid }
                        .toSet()
                    val perAppIpUids = allIpRows
                        .asSequence()
                        .map { it.uid }
                        .filter { it != universalUid }
                        .toSet()
                    scope.launch(Dispatchers.IO) {
                        when (tab) {
                            RulesTab.DOMAINS -> when (scopeAtConfirm) {
                                RulesScope.UNIVERSAL -> RulesScopeOps.deleteAllDomainRules(universalUid)
                                RulesScope.PER_APP -> RulesScopeOps.deleteDomainRulesForUids(perAppDomainUids)
                                RulesScope.ALL -> RulesScopeOps.deleteAllUniversalAndAppDomainRules()
                            }
                            RulesTab.IPS -> when (scopeAtConfirm) {
                                RulesScope.UNIVERSAL -> RulesScopeOps.deleteAllIpRules(universalUid)
                                RulesScope.PER_APP -> RulesScopeOps.deleteIpRulesForUids(perAppIpUids)
                                RulesScope.ALL -> RulesScopeOps.deleteAllUniversalAndAppIpRules()
                            }
                        }
                    }
                },
                onDismiss = { confirmDeleteAll = false },
            )
        }

        pendingDelete?.let { pending ->
            val ruleUid = when (pending) {
                is PendingRuleDelete.DomainRule -> pending.row.uid
                is PendingRuleDelete.IpRule -> pending.row.uid
            }
            val scopeName = if (ruleUid == universalUid) {
                stringResource(R.string.firewall_act_universal_tab)
            } else {
                appsByUid[ruleUid]?.appName?.ifBlank { appsByUid[ruleUid]?.packageName.orEmpty() }
                    ?.ifBlank { stringResource(R.string.app_id_uid_only, ruleUid) }
                    ?: stringResource(R.string.app_id_uid_only, ruleUid)
            }
            RulesConfirmDialog(
                title = stringResource(R.string.tv_rules_delete_title),
                message = when (pending) {
                    is PendingRuleDelete.DomainRule -> if (ruleUid == universalUid) {
                        stringResource(R.string.tv_rules_delete_domain_msg_fmt, pending.row.domain)
                    } else {
                        stringResource(
                            R.string.tv_rules_delete_domain_scope_msg_fmt,
                            pending.row.domain,
                            scopeName,
                        )
                    }
                    is PendingRuleDelete.IpRule -> if (ruleUid == universalUid) {
                        stringResource(R.string.tv_rules_delete_ip_msg_fmt, pending.row.ipAddress)
                    } else {
                        stringResource(
                            R.string.tv_rules_delete_ip_scope_msg_fmt,
                            displayAddress(pending.row),
                            scopeName,
                        )
                    }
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

@Composable
private fun DomainRulesFeed(
    partitioned: PartitionedRules<DomainRuleRow>,
    hasAnyStoredInScope: Boolean,
    scopeFilter: RulesScope,
    query: String,
    onToggleStatus: (DomainRuleRow) -> Unit,
    onDeleteRequest: (DomainRuleRow) -> Unit,
    onAddForApp: (Int) -> Unit,
    onOpenApp: (Int) -> Unit,
) {
    if (partitioned.isEmpty) {
        val emptyMsg = when {
            query.isNotBlank() && hasAnyStoredInScope ->
                stringResource(R.string.tv_rules_domain_empty_search_fmt, query)
            scopeFilter == RulesScope.PER_APP ->
                stringResource(R.string.tv_rules_per_app_empty)
            else ->
                stringResource(R.string.cd_no_rules_text)
        }
        EmptyRulesState(emptyMsg)
        return
    }

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        contentPadding = PaddingValues(bottom = 24.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        if (scopeFilter == RulesScope.ALL || scopeFilter == RulesScope.UNIVERSAL) {
            item(key = "domain-header-universal", contentType = "section_header") {
                SettingSectionHeader(
                    stringResource(R.string.tv_rules_section_universal_fmt, partitioned.universal.size),
                )
            }
            if (partitioned.universal.isEmpty()) {
                item(key = "domain-universal-inline-empty", contentType = "inline_empty") {
                    InlineEmptyNote(stringResource(R.string.tv_rules_universal_empty_inline))
                }
            } else {
                items(
                    items = partitioned.universal,
                    key = { "domain-u-${it.key}" },
                    contentType = { "domain_rule" },
                ) { row ->
                    DomainRuleCard(
                        row = row,
                        next = nextDomainStatus(row.status),
                        onSelect = { onToggleStatus(row) },
                        onDelete = { onDeleteRequest(row) },
                    )
                }
            }
        }

        if (scopeFilter == RulesScope.ALL || scopeFilter == RulesScope.PER_APP) {
            item(key = "domain-header-per-app", contentType = "section_header") {
                if (scopeFilter == RulesScope.ALL) {
                    Spacer(Modifier.height(TvSpacing.RowGap))
                }
                SettingSectionHeader(
                    stringResource(R.string.tv_rules_section_per_app_fmt, partitioned.perAppTotalCount),
                )
            }
            if (partitioned.perAppGroups.isEmpty()) {
                item(key = "domain-per-app-inline-empty", contentType = "inline_empty") {
                    InlineEmptyNote(stringResource(R.string.tv_rules_per_app_empty_inline))
                }
            } else {
                partitioned.perAppGroups.forEach { group ->
                    item(key = "domain-app-hdr-${group.uid}", contentType = "app_group_header") {
                        AppRulesGroupHeader(
                            uid = group.uid,
                            appName = group.appName,
                            packageName = group.packageName,
                            ruleCount = group.rules.size,
                            onAddRule = { onAddForApp(group.uid) },
                            onOpenApp = if (group.packageName.isNotBlank()) {
                                { onOpenApp(group.uid) }
                            } else {
                                null
                            },
                        )
                    }
                    items(
                        items = group.rules,
                        key = { "domain-app-${it.key}" },
                        contentType = { "domain_rule" },
                    ) { row ->
                        DomainRuleCard(
                            row = row,
                            next = nextDomainStatus(row.status),
                            onSelect = { onToggleStatus(row) },
                            onDelete = { onDeleteRequest(row) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun IpRulesFeed(
    partitioned: PartitionedRules<IpRuleRow>,
    hasAnyStoredInScope: Boolean,
    scopeFilter: RulesScope,
    query: String,
    onToggleStatus: (IpRuleRow) -> Unit,
    onDeleteRequest: (IpRuleRow) -> Unit,
    onAddForApp: (Int) -> Unit,
    onOpenApp: (Int) -> Unit,
) {
    if (partitioned.isEmpty) {
        val emptyMsg = when {
            query.isNotBlank() && hasAnyStoredInScope ->
                stringResource(R.string.tv_rules_ip_empty_search_fmt, query)
            scopeFilter == RulesScope.PER_APP ->
                stringResource(R.string.tv_rules_per_app_empty)
            else ->
                stringResource(R.string.ci_no_rules_text)
        }
        EmptyRulesState(emptyMsg)
        return
    }

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        contentPadding = PaddingValues(bottom = 24.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        if (scopeFilter == RulesScope.ALL || scopeFilter == RulesScope.UNIVERSAL) {
            item(key = "ip-header-universal", contentType = "section_header") {
                SettingSectionHeader(
                    stringResource(R.string.tv_rules_section_universal_fmt, partitioned.universal.size),
                )
            }
            if (partitioned.universal.isEmpty()) {
                item(key = "ip-universal-inline-empty", contentType = "inline_empty") {
                    InlineEmptyNote(stringResource(R.string.tv_rules_universal_empty_inline))
                }
            } else {
                items(
                    items = partitioned.universal,
                    key = { "ip-u-${it.key}" },
                    contentType = { "ip_rule" },
                ) { row ->
                    IpRuleCard(
                        row = row,
                        next = nextIpStatus(row.status, universal = true),
                        onSelect = { onToggleStatus(row) },
                        onDelete = { onDeleteRequest(row) },
                    )
                }
            }
        }

        if (scopeFilter == RulesScope.ALL || scopeFilter == RulesScope.PER_APP) {
            item(key = "ip-header-per-app", contentType = "section_header") {
                if (scopeFilter == RulesScope.ALL) {
                    Spacer(Modifier.height(TvSpacing.RowGap))
                }
                SettingSectionHeader(
                    stringResource(R.string.tv_rules_section_per_app_fmt, partitioned.perAppTotalCount),
                )
            }
            if (partitioned.perAppGroups.isEmpty()) {
                item(key = "ip-per-app-inline-empty", contentType = "inline_empty") {
                    InlineEmptyNote(stringResource(R.string.tv_rules_per_app_empty_inline))
                }
            } else {
                partitioned.perAppGroups.forEach { group ->
                    item(key = "ip-app-hdr-${group.uid}", contentType = "app_group_header") {
                        AppRulesGroupHeader(
                            uid = group.uid,
                            appName = group.appName,
                            packageName = group.packageName,
                            ruleCount = group.rules.size,
                            onAddRule = { onAddForApp(group.uid) },
                            onOpenApp = if (group.packageName.isNotBlank()) {
                                { onOpenApp(group.uid) }
                            } else {
                                null
                            },
                        )
                    }
                    items(
                        items = group.rules,
                        key = { "ip-app-${it.key}" },
                        contentType = { "ip_rule" },
                    ) { row ->
                        IpRuleCard(
                            row = row,
                            next = nextIpStatus(row.status, universal = false),
                            onSelect = { onToggleStatus(row) },
                            onDelete = { onDeleteRequest(row) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun AppRulesGroupHeader(
    uid: Int,
    appName: String,
    packageName: String,
    ruleCount: Int,
    onAddRule: (() -> Unit)?,
    onOpenApp: (() -> Unit)?,
) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Medium,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Medium),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AppIcon(packageName = packageName, size = 32)
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = appName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    RuleTag(label = pluralStringResource(R.plurals.tv_rules_count_pill, ruleCount, ruleCount))
                }
                Text(
                    text = if (packageName.isNotBlank()) {
                        "$packageName · ${stringResource(R.string.app_id_uid_only, uid)}"
                    } else {
                        stringResource(R.string.app_id_uid_only, uid)
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onAddRule != null) {
                HeaderPillAction(
                    label = stringResource(R.string.tv_rules_add_short),
                    onClick = onAddRule,
                )
            }
            if (onOpenApp != null) {
                HeaderPillAction(
                    label = stringResource(R.string.tv_rules_open_app),
                    onClick = onOpenApp,
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HeaderPillAction(
    label: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = TvSurfaceStyles.secondaryButtonColors(),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Small),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun InlineEmptyNote(text: String) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(start = 6.dp, top = 2.dp, bottom = 4.dp),
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RulesSegmentedTabs(active: RulesTab, onSelect: (RulesTab) -> Unit) {
    Row(
        modifier = Modifier
            .background(TvColors.SurfaceContainerLow, TvShapes.Medium)
            .border(1.dp, TvColors.BorderVariant, TvShapes.Medium)
            .padding(5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RulesTab.entries.forEach { tab ->
            TvSelectableChip(
                label = stringResource(tab.labelRes),
                selected = tab == active,
                onClick = { onSelect(tab) },
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RulesScopeSegmentedTabs(active: RulesScope, onSelect: (RulesScope) -> Unit) {
    Row(
        modifier = Modifier
            .background(TvColors.SurfaceContainerLow, TvShapes.Medium)
            .border(1.dp, TvColors.BorderVariant, TvShapes.Medium)
            .padding(5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RulesScope.entries.forEach { scopeOption ->
            TvSelectableChip(
                label = stringResource(scopeOption.labelRes),
                selected = scopeOption == active,
                onClick = { onSelect(scopeOption) },
            )
        }
    }
}

@Composable
private fun RulesSearchField(
    query: String,
    placeholder: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        shape = TvShapes.Small,
        leadingIcon = {
            M3Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
            )
        },
        placeholder = {
            Text(
                text = placeholder,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = TvSurfaceStyles.outlinedTextFieldColors(),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        modifier = modifier,
    )
}
