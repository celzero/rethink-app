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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.Http
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.NewReleases
import androidx.compose.material.icons.filled.NoEncryption
import androidx.compose.material.icons.filled.PhonelinkLock
import androidx.compose.material.icons.filled.SignalCellular4Bar
import androidx.compose.material.icons.filled.Speed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.rememberAsImmutableState
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * Firewall destination — universal-firewall toggles.
 *
 * Mirrors [com.celzero.bravedns.ui.activity.UniversalFirewallSettingsActivity].
 */
@Composable
fun FirewallScreen() {
    val persistentState = koinInject<PersistentState>()
    val scope = rememberCoroutineScope()

    var udpBlocked by remember { mutableStateOf(persistentState.getUdpBlocked()) }
    var blockHttp by remember { mutableStateOf(persistentState.getBlockHttpConnections()) }
    var blockMetered by remember { mutableStateOf(persistentState.getBlockMeteredConnections()) }
    var blockUnknown by remember { mutableStateOf(persistentState.getBlockUnknownConnections()) }
    var disallowDnsBypass by remember { mutableStateOf(persistentState.getDisallowDnsBypass()) }
    var blockWhenLocked by remember { mutableStateOf(persistentState.getBlockWhenDeviceLocked()) }
    var blockNewlyInstalled by remember { mutableStateOf(persistentState.getBlockNewlyInstalledApp()) }
    var universalLockdown by remember { mutableStateOf(persistentState.getUniversalLockdown()) }

    val rulesCount by rememberAsImmutableState(
        persistentState.universalRulesCount,
        initial = 0,
    ) { it ?: 0 }

    TvScreenScaffold(
        title = "Firewall",
        subtitle = if (rulesCount > 0) {
            "Universal rules apply to every app. $rulesCount active."
        } else {
            "Universal rules apply to every app. None active yet."
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            SettingSectionHeader("Connection types")
            SettingToggleRow(
                title = "Block UDP",
                description = "Drops all UDP except DNS (port 53). Breaks QUIC, gaming, voice — useful for forcing TCP.",
                leadingIcon = Icons.Filled.Speed,
                checked = udpBlocked,
                onCheckedChange = { next ->
                    udpBlocked = next
                    scope.launch(Dispatchers.IO) { persistentState.setUdpBlocked(next) }
                },
            )
            SettingToggleRow(
                title = "Block HTTP",
                description = "Drops plain-text HTTP. Apps fall back to HTTPS or fail.",
                leadingIcon = Icons.Filled.Http,
                checked = blockHttp,
                onCheckedChange = { next ->
                    blockHttp = next
                    scope.launch(Dispatchers.IO) { persistentState.setBlockHttpConnections(next) }
                },
            )
            SettingToggleRow(
                title = "Block metered connections",
                description = "Stops traffic on cellular / hot-spotted networks. On Android TV this also matches Ethernet flagged metered.",
                leadingIcon = Icons.Filled.SignalCellular4Bar,
                checked = blockMetered,
                onCheckedChange = { next ->
                    blockMetered = next
                    scope.launch(Dispatchers.IO) { persistentState.setBlockMeteredConnections(next) }
                },
            )
            SettingToggleRow(
                title = "Block unknown / unsolicited",
                description = "Drops connections Rethink can't tie to any installed app (rare on TV but possible with sideloaded services).",
                leadingIcon = Icons.AutoMirrored.Filled.HelpOutline,
                checked = blockUnknown,
                onCheckedChange = { next ->
                    blockUnknown = next
                    scope.launch(Dispatchers.IO) { persistentState.setBlockUnknownConnections(next) }
                },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader("DNS protection")
            SettingToggleRow(
                title = "Disallow DNS bypass",
                description = "Forces all DNS through Rethink. Apps using hard-coded resolvers (e.g. 8.8.8.8) will fail.",
                leadingIcon = Icons.Filled.NoEncryption,
                checked = disallowDnsBypass,
                onCheckedChange = { next ->
                    disallowDnsBypass = next
                    scope.launch(Dispatchers.IO) { persistentState.setDisallowDnsBypass(next) }
                },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader("App lifecycle")
            SettingToggleRow(
                title = "Block when screen is off",
                description = "Stops all network traffic while the TV display is off / standby.",
                leadingIcon = Icons.Filled.PhonelinkLock,
                checked = blockWhenLocked,
                onCheckedChange = { next ->
                    blockWhenLocked = next
                    scope.launch(Dispatchers.IO) { persistentState.setBlockWhenDeviceLocked(next) }
                },
            )
            SettingToggleRow(
                title = "Block newly installed apps",
                description = "Any app sideloaded after this toggle is enabled starts in the firewalled state.",
                leadingIcon = Icons.Filled.NewReleases,
                checked = blockNewlyInstalled,
                onCheckedChange = { next ->
                    blockNewlyInstalled = next
                    scope.launch(Dispatchers.IO) { persistentState.setBlockNewlyInstalledApp(next) }
                },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader("Lockdown")
            SettingToggleRow(
                title = "Universal lockdown",
                description = "Drops every connection except DNS to Rethink. Use as an emergency kill-switch.",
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
