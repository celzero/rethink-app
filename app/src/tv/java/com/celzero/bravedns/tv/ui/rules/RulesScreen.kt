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

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon as M3Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Retained for source compatibility with [AppPickerScreen]; TV [RulesScreen]
 * currently scopes custom rules strictly to [Constants.UID_EVERYBODY] (Universal).
 */
internal const val PICKED_UID_KEY = "rulesPickedUid"

private enum class RulesTab(val label: String) {
    DOMAINS("Domains"),
    IPS("IPs"),
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RulesScreen(navController: NavController) {
    val scope = rememberCoroutineScope()
    var activeTab by rememberSaveable { mutableStateOf(RulesTab.DOMAINS) }
    var domainQuery by rememberSaveable { mutableStateOf("") }
    var ipQuery by rememberSaveable { mutableStateOf("") }
    var confirmDeleteAll by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<PendingRuleDelete?>(null) }

    val universalUid = Constants.UID_EVERYBODY
    val addRoute = when (activeTab) {
        RulesTab.DOMAINS -> "rules/add/domain?uid=$universalUid"
        RulesTab.IPS -> "rules/add/ip?uid=$universalUid"
    }

    TvScreenScaffold(
        title = "Rules",
        subtitle = "Add, search, and manage universal custom domain and IP rules.",
        compactHeader = true,
        headerTrailing = {
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                TvButton(
                    text = "+ Add rule",
                    onClick = { navController.navigate(addRoute) },
                )
                TvButton(
                    text = "Delete all",
                    destructive = true,
                    onClick = { confirmDeleteAll = true },
                )
            }
        },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                // trap D-pad focus away from the background while a
                // delete confirmation is up (dialog buttons stay focusable)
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
                    .fillMaxSize()
                    .widthIn(max = 1040.dp),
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
                        placeholder = when (activeTab) {
                            RulesTab.DOMAINS -> "Search universal domain rules…"
                            RulesTab.IPS -> "Search universal IP rules…"
                        },
                        onQueryChange = { value ->
                            if (activeTab == RulesTab.DOMAINS) domainQuery = value else ipQuery = value
                        },
                        modifier = Modifier.weight(1f),
                    )
                }

                SettingSectionHeader(
                    when (activeTab) {
                        RulesTab.DOMAINS -> "Universal domain rules"
                        RulesTab.IPS -> "Universal IP rules"
                    },
                )
                Spacer(Modifier.height(2.dp))
                when (activeTab) {
                    RulesTab.DOMAINS ->
                        CustomDomainRulesList(
                            uid = universalUid,
                            query = domainQuery,
                            appName = null,
                            onDeleteRequest = { pendingDelete = PendingRuleDelete.DomainRule(it) },
                        )
                    RulesTab.IPS ->
                        CustomIpRulesList(
                            uid = universalUid,
                            query = ipQuery,
                            appName = null,
                            onDeleteRequest = { pendingDelete = PendingRuleDelete.IpRule(it) },
                        )
                }
            }
        }

        // delete confirmations render in the scaffold's content Box so
        // they overlay the full content area instead of a list's bounds
        if (confirmDeleteAll) {
            val tabLabel = if (activeTab == RulesTab.DOMAINS) "domain" else "IP"
            RulesConfirmDialog(
                title = "Delete all $tabLabel rules?",
                message =
                    "This removes every universal custom $tabLabel rule. This cannot be undone.",
                confirmLabel = "Delete all",
                onConfirm = {
                    confirmDeleteAll = false
                    val tab = activeTab
                    scope.launch(Dispatchers.IO) {
                        when (tab) {
                            RulesTab.DOMAINS -> RulesScopeOps.deleteAllDomainRules(universalUid)
                            RulesTab.IPS -> RulesScopeOps.deleteAllIpRules(universalUid)
                        }
                    }
                },
                onDismiss = { confirmDeleteAll = false },
            )
        }

        pendingDelete?.let { pending ->
            RulesConfirmDialog(
                title = "Delete rule?",
                message = when (pending) {
                    is PendingRuleDelete.DomainRule ->
                        "Remove \"${pending.row.domain}\" from universal custom domain rules?"
                    is PendingRuleDelete.IpRule ->
                        "Remove \"${pending.row.ipAddress}\" from universal custom IP rules?"
                },
                confirmLabel = "Delete",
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

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RulesSegmentedTabs(active: RulesTab, onSelect: (RulesTab) -> Unit) {
    Row(
        modifier = Modifier
            .background(TvColors.SurfaceContainerLow, TvShapes.Pill)
            .border(1.dp, TvColors.BorderVariant, TvShapes.Pill)
            .padding(5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RulesTab.entries.forEach { tab ->
            TvSelectableChip(
                label = tab.label,
                selected = tab == active,
                onClick = { onSelect(tab) },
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
        shape = TvShapes.Pill,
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
