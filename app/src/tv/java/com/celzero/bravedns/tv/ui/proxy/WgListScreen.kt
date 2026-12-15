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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.database.WgConfigFilesImmutable
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.rules.RulesConfirmDialog
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * WireGuard tunnel list — supports creating a blank tunnel (`wg/edit?id=-1`),
 * importing a `.conf` file or clipboard config (`wg/import`), opening tunnel
 * details (`wg/{id}`), and deleting all tunnels (`WireguardManager.deleteAllConfigs`).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun WgListScreen(navController: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val backStackEntry by navController.currentBackStackEntryAsState()
    var reloadKey by remember { mutableStateOf(0) }
    var confirmDeleteAll by remember { mutableStateOf(false) }

    LaunchedEffect(backStackEntry) {
        if (backStackEntry?.destination?.route == "wg/list") {
            withContext(Dispatchers.IO) {
                WireguardManager.load(false)
            }
            reloadKey++
        }
    }

    val tunnels by produceState(
        initialValue = emptyList<WgConfigFilesImmutable>(),
        reloadKey,
    ) {
        value = loadTunnels()
    }

    TvScreenScaffold(
        title = stringResource(R.string.tv_wg_list_title),
        subtitle = stringResource(R.string.tv_wg_list_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingSectionHeader(
                    text = stringResource(R.string.tv_wg_list_header_fmt, tunnels.size),
                    modifier = Modifier.weight(1f),
                )
                TvButton(
                    text = stringResource(R.string.lbl_create),
                    onClick = { navController.navigate("wg/edit?id=-1") },
                )
                TvButton(
                    text = stringResource(R.string.lbl_import),
                    onClick = { navController.navigate("wg/import") },
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
                if (tunnels.isNotEmpty()) {
                    TvButton(
                        text = stringResource(R.string.univ_ip_delete_dialog_positive),
                        destructive = true,
                        onClick = { confirmDeleteAll = true },
                    )
                }
            }
            if (tunnels.isEmpty()) {
                Text(
                    text = stringResource(R.string.wireguard_no_config_msg),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                )
            } else {
                tunnels.forEach { wg ->
                    TunnelCard(
                        wg = wg,
                        onClick = { navController.navigate("wg/${wg.id}") },
                    )
                }
            }

            Spacer(Modifier.height(TvSpacing.SectionGap))
        }
    }

    if (confirmDeleteAll) {
        RulesConfirmDialog(
            title = stringResource(R.string.tv_wg_list_delete_all_title),
            message = stringResource(R.string.tv_wg_list_delete_all_msg_fmt, tunnels.size),
            confirmLabel = stringResource(R.string.univ_ip_delete_dialog_positive),
            onConfirm = {
                confirmDeleteAll = false
                scope.launch(Dispatchers.IO) {
                    WireguardManager.deleteAllConfigs()
                    withContext(Dispatchers.Main) {
                        reloadKey++
                        Utilities.showToastUiCentered(
                            context,
                            context.getString(R.string.tv_wg_list_deleted_toast),
                            Toast.LENGTH_SHORT,
                        )
                    }
                }
            },
            onDismiss = { confirmDeleteAll = false },
        )
    }
}

// Drop a row only when it matches the WARP/SEC_WARP id+name residue
// predicate deleteResidueWgs() uses; a user tunnel merely named
// "WARP" with a different id stays visible.
internal fun WgConfigFilesImmutable.isWarpResidue(): Boolean {
    val warpId = id == WireguardManager.SEC_WARP_ID || id == WireguardManager.WARP_ID
    val warpName = name == WireguardManager.SEC_WARP_NAME || name == WireguardManager.WARP_NAME
    return warpId && warpName
}

internal suspend fun loadTunnels(): List<WgConfigFilesImmutable> {
    return withContext(Dispatchers.IO) {
        WireguardManager.getAllMappings()
            .filter { !it.isWarpResidue() }
            .sortedWith(
                compareByDescending<WgConfigFilesImmutable> { it.isActive }
                    .thenBy { it.name.lowercase() },
            )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TunnelCard(wg: WgConfigFilesImmutable, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.rowColors(),
        border = TvSurfaceStyles.interactiveBorder(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = TvSpacing.ContentHorizontal,
                vertical = TvSpacing.ContentVertical,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ActiveTile(active = wg.isActive)
            Spacer(Modifier.width(TvSpacing.IconTextGap))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = wg.name.ifBlank { stringResource(R.string.tv_wg_tunnel_fallback_fmt, wg.id) },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val hasTags = wg.isCatchAll || wg.isLockdown || wg.oneWireGuard || wg.useOnlyOnMetered
                if (hasTags) {
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (wg.isCatchAll) TagPill(stringResource(R.string.catch_all_wg_dialog_title))
                        if (wg.isLockdown) TagPill(stringResource(R.string.firewall_rule_global_lockdown))
                        if (wg.oneWireGuard) TagPill(stringResource(R.string.tv_wg_tag_one_wg))
                        if (wg.useOnlyOnMetered) TagPill(stringResource(R.string.ada_app_metered))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ActiveTile(active: Boolean) {
    val container = if (active) TvColors.SuccessContainer else TvColors.SurfaceContainerHighest
    val content = if (active) TvColors.Success else MaterialTheme.colorScheme.onSurfaceVariant
    val text = stringResource(if (active) R.string.lbl_on else R.string.lbl_off).uppercase()
    Box(
        modifier = Modifier
            .background(container, TvShapes.ExtraSmall)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Text(
            text = text,
            color = content,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TagPill(label: String) {
    Box(
        modifier = Modifier
            .background(TvColors.SurfaceContainerHighest, TvShapes.ExtraSmall)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(
            label,
            color = TvColors.OnSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}
