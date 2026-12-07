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

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.rememberAsImmutableState
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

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

    // Backed by the app-list LiveData so rule writes (which post a fresh
    // snapshot via informObservers) re-project this row and refresh the UI.
    val rowState = rememberAsImmutableState(
        liveData = FirewallManager.getApplistObserver(),
        initial = null as AppRow?,
    ) { apps -> apps.orEmpty().firstOrNull { it.uid == uid }?.toRow() }
    val row = rowState.value

    if (row == null) {
        TvScreenScaffold(title = "App", subtitle = "Loading…") {
            Text(
                "Couldn't find app with uid $uid. It may have been uninstalled while you were navigating.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    var focusedFirewallRule by remember { mutableStateOf<FirewallManager.FirewallStatus?>(null) }
    val previewedRule = focusedFirewallRule ?: row.firewallStatus

    TvScreenScaffold(
        title = row.appName.ifBlank { row.packageName },
        subtitle = buildString {
            append(row.packageName)
            if (row.isSystemApp) append(" · system")
            if (row.appCategory.isNotBlank()) append(" · ").append(row.appCategory)
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
        ) {
            // Identity header: large icon + current status pill.
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(packageName = row.packageName, size = 96)
                Spacer(Modifier.width(TvSpacing.ContentHorizontal))
                Column {
                    StatusPill(row.firewallStatus, row.connectionStatus)
                    Spacer(Modifier.height(TvSpacing.RowGap))
                    Text(
                        text = "uid · ${row.uid}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            AppFirewallPolicySection(
                firewallStatus = row.firewallStatus,
                connectionStatus = row.connectionStatus,
                excludeEnabled = !row.isUnknownPackage,
                previewedRule = previewedRule,
                onFocusRule = { focusedFirewallRule = it },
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
        SectionLabel("Firewall rule")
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
                targetState = firewallRuleSummary(previewedRule, connectionStatus),
                transitionSpec = { fadeIn(TvMotion.quick()) togetherWith fadeOut(TvMotion.quick()) },
                label = "firewallRuleSummary",
            ) { summary ->
                Text(
                    text = summary,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        Spacer(Modifier.height(4.dp))
        SectionLabel("Connection class")
        val classDisabled = firewallStatus != FirewallManager.FirewallStatus.NONE
        ConnectionStatusRow(
            current = connectionStatus,
            enabled = !classDisabled,
            onSelect = onSelectConnectionStatus,
        )
        if (classDisabled) {
            Spacer(Modifier.height(TvSpacing.RowGap))
            Text(
                "Connection class applies only when Firewall rule is set to \"Allow / Block\".",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** One-line summary of the active firewall and connection rules for an app. */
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
    val options = remember { firewallRuleOptions() }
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
    val options = remember {
        listOf(
            FirewallManager.ConnectionStatus.ALLOW to "Allow",
            FirewallManager.ConnectionStatus.BOTH to "Block all",
            FirewallManager.ConnectionStatus.METERED to "Block metered",
            FirewallManager.ConnectionStatus.UNMETERED to "Block Wi-Fi",
        )
    }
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
        modifier = Modifier.fillMaxWidth(),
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
                        if (state.isFocused) onFocusItem(value) else onFocusItem(null)
                    }
                } else {
                    Modifier
                },
            )
        }
    }
}
