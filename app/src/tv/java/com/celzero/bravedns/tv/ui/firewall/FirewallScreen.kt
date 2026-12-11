/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.firewall

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Gavel
import androidx.compose.material.icons.filled.Http
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.NewReleases
import androidx.compose.material.icons.filled.NoEncryption
import androidx.compose.material.icons.filled.PhonelinkLock
import androidx.compose.material.icons.filled.SignalCellular4Bar
import androidx.compose.material.icons.filled.Speed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.rememberAsImmutableState
import com.celzero.bravedns.tv.ui.nav.TvDestination
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * Firewall destination — universal-firewall toggles.
 *
 * Mirrors [com.celzero.bravedns.ui.activity.UniversalFirewallSettingsActivity].
 */
@Composable
fun FirewallScreen(navController: NavController? = null) {
    val persistentState = koinInject<PersistentState>()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var udpBlocked by remember { mutableStateOf(persistentState.getUdpBlocked()) }
    var blockHttp by remember { mutableStateOf(persistentState.getBlockHttpConnections()) }
    var blockMetered by remember { mutableStateOf(persistentState.getBlockMeteredConnections()) }
    var blockUnknown by remember { mutableStateOf(persistentState.getBlockUnknownConnections()) }
    var disallowDnsBypass by remember { mutableStateOf(persistentState.getDisallowDnsBypass()) }
    var blockWhenLocked by remember { mutableStateOf(persistentState.getBlockWhenDeviceLocked()) }
    var blockNewlyInstalled by remember { mutableStateOf(persistentState.getBlockNewlyInstalledApp()) }
    var universalLockdown by remember { mutableStateOf(persistentState.getUniversalLockdown()) }

    DisposableEffect(lifecycleOwner, persistentState) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                udpBlocked = persistentState.getUdpBlocked()
                blockHttp = persistentState.getBlockHttpConnections()
                blockMetered = persistentState.getBlockMeteredConnections()
                blockUnknown = persistentState.getBlockUnknownConnections()
                disallowDnsBypass = persistentState.getDisallowDnsBypass()
                blockWhenLocked = persistentState.getBlockWhenDeviceLocked()
                blockNewlyInstalled = persistentState.getBlockNewlyInstalledApp()
                universalLockdown = persistentState.getUniversalLockdown()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val rulesCount by rememberAsImmutableState(
        persistentState.universalRulesCount,
        initial = 0,
    ) { it ?: 0 }

    TvScreenScaffold(
        title = stringResource(R.string.firewall_mode_info_title),
        subtitle = if (rulesCount > 0) {
            stringResource(R.string.tv_fw_subtitle_active_fmt, rulesCount)
        } else {
            stringResource(R.string.tv_fw_subtitle_none)
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (navController != null) {
                SettingSectionHeader(stringResource(R.string.tv_fw_section_apps_rules))
                Spacer(Modifier.height(TvSpacing.RowGap))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    FirewallNavCard(
                        icon = Icons.Filled.Apps,
                        title = stringResource(R.string.apps_info_title),
                        description = stringResource(R.string.tv_firewall_apps_desc),
                        accent = TvColors.OnSuccessContainer,
                        accentContainer = TvColors.SuccessContainer,
                        onClick = { navController.navigate(TvDestination.Apps.route) },
                        modifier = Modifier.weight(1f),
                    )
                    FirewallNavCard(
                        icon = Icons.Filled.Gavel,
                        title = stringResource(R.string.dc_block_heading),
                        description = stringResource(R.string.tv_firewall_rules_desc),
                        accent = TvColors.OnTertiaryContainer,
                        accentContainer = TvColors.TertiaryContainer,
                        onClick = { navController.navigate(TvDestination.Rules.route) },
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(TvSpacing.GroupGap))
            }
            SettingSectionHeader(stringResource(R.string.tv_fw_section_conn_types))
            SettingToggleRow(
                title = stringResource(R.string.bubble_fix_udp),
                description = stringResource(R.string.univ_firewall_rule_4),
                leadingIcon = Icons.Filled.Speed,
                checked = udpBlocked,
                onCheckedChange = { next ->
                    udpBlocked = next
                    scope.launch(Dispatchers.IO) { persistentState.setUdpBlocked(next) }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.univ_firewall_rule_8),
                description = stringResource(R.string.tv_fw_block_http_desc),
                leadingIcon = Icons.Filled.Http,
                checked = blockHttp,
                onCheckedChange = { next ->
                    blockHttp = next
                    scope.launch(Dispatchers.IO) { persistentState.setBlockHttpConnections(next) }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.fapps_metered_block_dialog_title),
                description = stringResource(R.string.tv_fw_block_metered_desc),
                leadingIcon = Icons.Filled.SignalCellular4Bar,
                checked = blockMetered,
                onCheckedChange = { next ->
                    blockMetered = next
                    scope.launch(Dispatchers.IO) { persistentState.setBlockMeteredConnections(next) }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.univ_firewall_rule_3),
                description = stringResource(R.string.tv_fw_block_unknown_desc),
                leadingIcon = Icons.AutoMirrored.Filled.HelpOutline,
                checked = blockUnknown,
                onCheckedChange = { next ->
                    blockUnknown = next
                    scope.launch(Dispatchers.IO) { persistentState.setBlockUnknownConnections(next) }
                },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader(stringResource(R.string.tour_step_dns_title))
            SettingToggleRow(
                title = stringResource(R.string.univ_firewall_rule_5),
                description = stringResource(R.string.tv_fw_disallow_dns_bypass_desc),
                leadingIcon = Icons.Filled.NoEncryption,
                checked = disallowDnsBypass,
                onCheckedChange = { next ->
                    disallowDnsBypass = next
                    scope.launch(Dispatchers.IO) { persistentState.setDisallowDnsBypass(next) }
                },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader(stringResource(R.string.tv_fw_section_lifecycle))
            SettingToggleRow(
                title = stringResource(R.string.univ_firewall_rule_1),
                description = stringResource(R.string.tv_fw_block_screen_off_desc),
                leadingIcon = Icons.Filled.PhonelinkLock,
                checked = blockWhenLocked,
                onCheckedChange = { next ->
                    blockWhenLocked = next
                    scope.launch(Dispatchers.IO) { persistentState.setBlockWhenDeviceLocked(next) }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.univ_firewall_rule_6),
                description = stringResource(R.string.tv_fw_block_new_apps_desc),
                leadingIcon = Icons.Filled.NewReleases,
                checked = blockNewlyInstalled,
                onCheckedChange = { next ->
                    blockNewlyInstalled = next
                    scope.launch(Dispatchers.IO) { persistentState.setBlockNewlyInstalledApp(next) }
                },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader(stringResource(R.string.firewall_rule_global_lockdown))
            SettingToggleRow(
                title = stringResource(R.string.bubble_fix_lockdown),
                description = stringResource(R.string.univ_firewall_rule_10),
                leadingIcon = Icons.Filled.Lock,
                checked = universalLockdown,
                onCheckedChange = { next ->
                    universalLockdown = next
                    scope.launch(Dispatchers.IO) { persistentState.setUniversalLockdown(next) }
                },
            )

            Spacer(Modifier.height(TvSpacing.SectionGap))
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun FirewallNavCard(
    icon: ImageVector,
    title: String,
    description: String,
    accent: Color,
    accentContainer: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Panel),
        colors = TvSurfaceStyles.rowColors(
            container = TvColors.SurfaceContainer,
            content = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Panel),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(accentContainer, TvShapes.Medium),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(22.dp),
                )
            }
            Spacer(Modifier.width(TvSpacing.CardGap))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(TvSpacing.RowGap))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
