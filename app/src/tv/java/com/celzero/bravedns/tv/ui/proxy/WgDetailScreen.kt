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

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text as M3Text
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.database.WgConfigFilesImmutable
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.tv.ui.rules.RulesConfirmDialog
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.wireguard.Config
import com.celzero.bravedns.wireguard.Peer
import com.celzero.bravedns.wireguard.util.ErrorMessages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

private data class PeerEditorState(
    val existing: Peer? = null,
)

/**
 * Per-tunnel WireGuard detail screen.
 *
 * Supports:
 *  * Editing interface (`wg/edit?id=$configId`) & deleting the tunnel (`deleteConfig`).
 *  * Adding, editing, and deleting peers (`WireguardManager.addPeer` / `deletePeer`).
 *  * Enabling/disabling the tunnel and its Catch-all, Lockdown, Exclusive
 *    (one-WireGuard), and Metered-only modes with full phone-parity validation
 *    (`WgConfigAdapter` / `OneWgConfigAdapter` / `WgConfigDetailActivity`).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun WgDetailScreen(configId: Int, navController: NavController? = null) {
    val context = LocalContext.current
    val persistentState = koinInject<PersistentState>()
    val scope = rememberCoroutineScope()
    val backStackEntry = navController?.currentBackStackEntryAsState()?.value

    var reloadKey by remember { mutableStateOf(0) }
    var confirmDeleteTunnel by remember { mutableStateOf(false) }
    var peerEditorState by remember { mutableStateOf<PeerEditorState?>(null) }
    var peerPendingDelete by remember { mutableStateOf<Peer?>(null) }
    var duplicateKeysAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    fun toast(msg: String) {
        Utilities.showToastUiCentered(context, msg, Toast.LENGTH_LONG)
    }

    LaunchedEffect(configId, backStackEntry) {
        withContext(Dispatchers.IO) { WireguardManager.load(false) }
        reloadKey++
    }

    val mapping by produceState<WgConfigFilesImmutable?>(initialValue = null, configId, reloadKey) {
        value = withContext(Dispatchers.IO) {
            WireguardManager.getConfigFilesById(configId)
        }
    }
    val config by produceState<Config?>(initialValue = null, configId, reloadKey) {
        value = withContext(Dispatchers.IO) {
            WireguardManager.getConfigById(configId)
        }
    }

    val fallbackTunnelName = stringResource(R.string.tv_wg_tunnel_fallback_fmt, configId)
    val name = mapping?.name?.ifBlank { fallbackTunnelName } ?: fallbackTunnelName
    val active = mapping?.isActive == true

    fun handleEnableToggle(targetActive: Boolean, m: WgConfigFilesImmutable) {
        scope.launch(Dispatchers.IO) {
            if (!VpnController.hasTunnel()) {
                withContext(Dispatchers.Main) {
                    toast(context.getString(R.string.settings_socks5_vpn_disabled_error))
                }
                return@launch
            }

            if (targetActive) {
                if (!WireguardManager.canEnableProxy()) {
                    withContext(Dispatchers.Main) {
                        toast(context.getString(R.string.wireguard_dns_mode_conflict))
                    }
                    return@launch
                }
                if (WireguardManager.oneWireGuardEnabled() && !m.oneWireGuard) {
                    withContext(Dispatchers.Main) {
                        toast(context.getString(R.string.wireguard_one_wg_active_conflict))
                    }
                    return@launch
                }
                if (!WireguardManager.isValidConfig(configId)) {
                    withContext(Dispatchers.Main) {
                        toast(context.getString(R.string.wireguard_invalid_config_message))
                    }
                    return@launch
                }
                if (!WireguardManager.canEnableProxy(configId)) {
                    withContext(Dispatchers.Main) {
                        duplicateKeysAction = {
                            scope.launch(Dispatchers.IO) {
                                WireguardManager.enableConfig(m)
                                withContext(Dispatchers.Main) { reloadKey++ }
                            }
                        }
                    }
                    return@launch
                }
                WireguardManager.enableConfig(m)
                withContext(Dispatchers.Main) { reloadKey++ }
            } else {
                if (m.oneWireGuard) {
                    WireguardManager.updateOneWireGuardConfig(configId, false)
                    val refreshed = WireguardManager.getConfigFilesById(configId) ?: m
                    WireguardManager.disableConfig(refreshed)
                    withContext(Dispatchers.Main) { reloadKey++ }
                } else if (WireguardManager.canDisableConfig(m)) {
                    WireguardManager.disableConfig(m)
                    withContext(Dispatchers.Main) { reloadKey++ }
                } else {
                    val errRes = if (m.isCatchAll) {
                        R.string.wireguard_disable_failure
                    } else {
                        R.string.wireguard_disable_failure_relay
                    }
                    withContext(Dispatchers.Main) {
                        toast(context.getString(errRes))
                    }
                }
            }
        }
    }

    fun handleCatchAllToggle(targetCatchAll: Boolean) {
        scope.launch(Dispatchers.IO) {
            if (!VpnController.hasTunnel()) {
                withContext(Dispatchers.Main) {
                    toast(context.getString(R.string.settings_socks5_vpn_disabled_error))
                }
                return@launch
            }
            if (!WireguardManager.canEnableProxy()) {
                withContext(Dispatchers.Main) {
                    toast(context.getString(R.string.wireguard_dns_mode_conflict))
                }
                return@launch
            }
            if (WireguardManager.oneWireGuardEnabled()) {
                withContext(Dispatchers.Main) {
                    toast(context.getString(R.string.wireguard_one_wg_active_conflict))
                }
                return@launch
            }
            if (targetCatchAll && WireguardManager.isSocks5AllAppsOn()) {
                withContext(Dispatchers.Main) {
                    toast(context.getString(R.string.wireguard_socks5_all_apps_conflict))
                }
                return@launch
            }
            if (targetCatchAll && !WireguardManager.isValidConfig(configId)) {
                withContext(Dispatchers.Main) {
                    toast(context.getString(R.string.wireguard_invalid_config_message))
                }
                return@launch
            }
            if (targetCatchAll && !WireguardManager.canEnableProxy(configId)) {
                withContext(Dispatchers.Main) {
                    duplicateKeysAction = {
                        scope.launch(Dispatchers.IO) {
                            WireguardManager.updateCatchAllConfig(configId, true)
                            withContext(Dispatchers.Main) { reloadKey++ }
                        }
                    }
                }
                return@launch
            }
            WireguardManager.updateCatchAllConfig(configId, targetCatchAll)
            withContext(Dispatchers.Main) { reloadKey++ }
        }
    }

    fun handleOneWgToggle(targetOneWg: Boolean, m: WgConfigFilesImmutable) {
        scope.launch(Dispatchers.IO) {
            if (!VpnController.hasTunnel()) {
                withContext(Dispatchers.Main) {
                    toast(context.getString(R.string.settings_socks5_vpn_disabled_error))
                }
                return@launch
            }
            if (targetOneWg) {
                if (!WireguardManager.canEnableProxy()) {
                    withContext(Dispatchers.Main) {
                        toast(context.getString(R.string.wireguard_dns_mode_conflict))
                    }
                    return@launch
                }
                if (WireguardManager.isSocks5AllAppsOn()) {
                    withContext(Dispatchers.Main) {
                        toast(context.getString(R.string.wireguard_socks5_all_apps_conflict))
                    }
                    return@launch
                }
                if (!WireguardManager.isValidConfig(configId)) {
                    withContext(Dispatchers.Main) {
                        toast(context.getString(R.string.wireguard_invalid_config_message))
                    }
                    return@launch
                }
                val replacedOthers = WireguardManager.isAnyOtherOneWgEnabled(configId)
                if (replacedOthers) {
                    WireguardManager.disableOtherOneWireGuardConfigs(configId)
                }
                WireguardManager.updateOneWireGuardConfig(configId, true)
                val updated = WireguardManager.getConfigFilesById(configId) ?: m
                WireguardManager.enableConfig(updated)
                withContext(Dispatchers.Main) {
                    reloadKey++
                    if (replacedOthers) {
                        toast(context.getString(R.string.wireguard_replaced_active_config))
                    }
                }
            } else {
                WireguardManager.updateOneWireGuardConfig(configId, false)
                val updated = WireguardManager.getConfigFilesById(configId) ?: m
                WireguardManager.disableConfig(updated)
                withContext(Dispatchers.Main) { reloadKey++ }
            }
        }
    }

    TvScreenScaffold(
        title = name,
        subtitle = stringResource(
            if (active) R.string.tv_wg_active_subtitle else R.string.tv_wg_inactive_subtitle,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val m = mapping
            if (m == null) {
                Text(
                    text = stringResource(R.string.tv_wg_not_found),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }

            InterfaceCard(
                config = config,
                mapping = m,
                onEditInterface = { navController?.navigate("wg/edit?id=$configId") },
                onCopyPublicKey = { pubKey ->
                    val copied = UIUtils.clipboardCopy(
                        context,
                        pubKey,
                        context.getString(R.string.lbl_public_key),
                    )
                    toast(
                        context.getString(
                            if (copied) R.string.public_key_copy_toast_msg else R.string.copy_failed_toast,
                        ),
                    )
                },
                onDeleteTunnel = { confirmDeleteTunnel = true },
            )

            SettingSectionHeader(stringResource(R.string.tv_wg_section_status))
            SettingToggleRow(
                title = stringResource(R.string.lbl_active),
                description = stringResource(
                    if (config?.getPeers().isNullOrEmpty()) {
                        R.string.tv_wg_status_need_peer
                    } else {
                        R.string.tv_wg_status_route_desc
                    },
                ),
                checked = m.isActive,
                onCheckedChange = { v -> handleEnableToggle(v, m) },
            )

            Spacer(Modifier.height(12.dp))
            SettingSectionHeader(stringResource(R.string.tv_wg_section_behaviour))
            SettingToggleRow(
                title = stringResource(R.string.catch_all_wg_dialog_title),
                description = stringResource(R.string.catch_all_wg_dialog_desc),
                checked = m.isCatchAll,
                enabled = !m.oneWireGuard,
                onCheckedChange = { v -> handleCatchAllToggle(v) },
            )
            SettingToggleRow(
                title = stringResource(R.string.firewall_rule_global_lockdown),
                description = stringResource(R.string.lockdown_wg_dialog_desc),
                checked = m.isLockdown,
                enabled = !m.oneWireGuard,
                onCheckedChange = { v ->
                    scope.launch(Dispatchers.IO) {
                        WireguardManager.updateLockdownConfig(configId, v)
                        withContext(Dispatchers.Main) { reloadKey++ }
                    }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.tv_wg_one_wg_title),
                description = stringResource(R.string.one_wg_dialog_desc),
                checked = m.oneWireGuard,
                onCheckedChange = { v -> handleOneWgToggle(v, m) },
            )
            val taskerOwned = persistentState.wgTaskerAutomationEnabled
            SettingToggleRow(
                title = stringResource(R.string.tv_wg_metered_title),
                description = stringResource(
                    if (taskerOwned) R.string.wg_automation_tasker_managed else R.string.tv_wg_metered_desc,
                ),
                checked = m.useOnlyOnMetered,
                enabled = !m.oneWireGuard && !taskerOwned,
                onCheckedChange = { v ->
                    scope.launch(Dispatchers.IO) {
                        WireguardManager.updateUseOnMobileNetworkConfig(configId, v)
                        if (v) persistentState.enableStabilityDependentSettings()
                        withContext(Dispatchers.Main) { reloadKey++ }
                    }
                },
            )

            Spacer(Modifier.height(12.dp))
            if (navController != null) {
                val allAppsForced = m.isCatchAll || m.oneWireGuard
                IncludedAppsRow(
                    allAppsForced = allAppsForced,
                    onClick = { navController.navigate("wg/$configId/apps") },
                )
            }

            Spacer(Modifier.height(12.dp))
            val peers = config?.getPeers().orEmpty()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingSectionHeader(
                    text = stringResource(R.string.tv_wg_peers_header_fmt, peers.size),
                    modifier = Modifier.weight(1f),
                )
                TvButton(
                    text = stringResource(R.string.add_peer),
                    onClick = { peerEditorState = PeerEditorState(existing = null) },
                )
            }
            if (peers.isEmpty()) {
                Text(
                    text = stringResource(R.string.tv_wg_peers_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, top = 4.dp),
                )
            } else {
                peers.forEachIndexed { i, peer ->
                    PeerCard(
                        index = i + 1,
                        peer = peer,
                        onEdit = { peerEditorState = PeerEditorState(existing = peer) },
                        onDelete = { peerPendingDelete = peer },
                    )
                }
            }

            Spacer(Modifier.height(TvSpacing.SectionGap))
        }
    }

    if (confirmDeleteTunnel) {
        RulesConfirmDialog(
            title = stringResource(
                R.string.two_argument_space,
                stringResource(R.string.config_delete_dialog_title),
                stringResource(R.string.lbl_wireguard),
            ),
            message = stringResource(R.string.config_delete_dialog_desc),
            confirmLabel = stringResource(R.string.lbl_delete),
            onConfirm = {
                confirmDeleteTunnel = false
                scope.launch(Dispatchers.IO) {
                    WireguardManager.deleteConfig(configId)
                    withContext(Dispatchers.Main) {
                        toast(context.getString(R.string.config_add_success_toast))
                        navController?.popBackStack()
                    }
                }
            },
            onDismiss = { confirmDeleteTunnel = false },
        )
    }

    peerPendingDelete?.let { targetPeer ->
        RulesConfirmDialog(
            title = stringResource(R.string.tv_wg_delete_peer_title),
            message = stringResource(
                R.string.tv_wg_delete_peer_msg_fmt,
                targetPeer.getPublicKey().base64().take(16),
            ),
            confirmLabel = stringResource(R.string.lbl_delete),
            onConfirm = {
                peerPendingDelete = null
                scope.launch(Dispatchers.IO) {
                    WireguardManager.deletePeer(configId, targetPeer)
                    withContext(Dispatchers.Main) {
                        reloadKey++
                        toast(context.getString(R.string.config_add_success_toast))
                    }
                }
            },
            onDismiss = { peerPendingDelete = null },
        )
    }

    duplicateKeysAction?.let { proceed ->
        RulesConfirmDialog(
            title = stringResource(R.string.wireguard_duplicate_keys_warning_title),
            message = stringResource(R.string.wireguard_duplicate_keys_warning),
            confirmLabel = stringResource(R.string.lbl_proceed),
            onConfirm = {
                duplicateKeysAction = null
                proceed()
            },
            onDismiss = { duplicateKeysAction = null },
        )
    }

    peerEditorState?.let { editor ->
        WgPeerEditorDialog(
            configId = configId,
            existingPeer = editor.existing,
            onSaved = {
                peerEditorState = null
                reloadKey++
            },
            onDismiss = { peerEditorState = null },
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun WgPeerEditorDialog(
    configId: Int,
    existingPeer: Peer?,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var publicKey by remember(existingPeer) {
        mutableStateOf(existingPeer?.getPublicKey()?.base64().orEmpty())
    }
    var preSharedKey by remember(existingPeer) {
        mutableStateOf(
            if (existingPeer?.getPreSharedKey()?.isPresent == true) {
                existingPeer.getPreSharedKey().get().base64().orEmpty()
            } else {
                ""
            },
        )
    }
    var allowedIps by remember(existingPeer) {
        mutableStateOf(
            existingPeer?.getAllowedIps()?.joinToString(", ") { it.toString() }
                ?: "0.0.0.0/0, ::/0",
        )
    }
    var endpoint by remember(existingPeer) {
        mutableStateOf(existingPeer?.getEndpoint()?.orElse("").orEmpty())
    }
    var keepalive by remember(existingPeer) {
        mutableStateOf(
            if (existingPeer?.persistentKeepalive?.isPresent == true) {
                existingPeer.persistentKeepalive.get().toString()
            } else {
                ""
            },
        )
    }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    TvSheetDialog(
        title = stringResource(
            if (existingPeer != null) R.string.tv_wg_edit_peer_title else R.string.add_peer,
        ),
        onDismiss = onDismiss,
        confirmLabel = stringResource(if (saving) R.string.lbl_saving else R.string.tv_wg_save_peer),
        dismissLabel = stringResource(R.string.lbl_cancel),
        onConfirm = {
            if (saving) return@TvSheetDialog
            error = null
            try {
                val builder = Peer.Builder()
                if (publicKey.trim().isNotEmpty()) builder.parsePublicKey(publicKey.trim())
                if (allowedIps.trim().isNotEmpty()) builder.parseAllowedIPs(allowedIps.trim())
                if (endpoint.trim().isNotEmpty()) builder.parseEndpoint(endpoint.trim())
                if (keepalive.trim().isNotEmpty()) builder.parsePersistentKeepalive(keepalive.trim())
                if (preSharedKey.trim().isNotEmpty()) builder.parsePreSharedKey(preSharedKey.trim())
                val newPeer = builder.build()

                saving = true
                scope.launch(Dispatchers.IO) {
                    try {
                        WireguardManager.addPeer(configId, newPeer)
                        if (existingPeer != null && existingPeer != newPeer) {
                            WireguardManager.deletePeer(configId, existingPeer)
                        }
                        withContext(Dispatchers.Main) {
                            saving = false
                            Utilities.showToastUiCentered(
                                context,
                                context.getString(R.string.config_add_success_toast),
                                Toast.LENGTH_SHORT,
                            )
                            onSaved()
                        }
                    } catch (e: Throwable) {
                        val msg = ErrorMessages[context, e]
                        withContext(Dispatchers.Main) {
                            saving = false
                            error = msg
                        }
                    }
                }
            } catch (e: Throwable) {
                error = ErrorMessages[context, e]
            }
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
            TvSelectableChip(
                label = stringResource(R.string.tv_wg_paste_pubkey),
                selected = false,
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val pasted = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                    if (pasted.isNotEmpty()) {
                        publicKey = pasted
                        error = null
                    } else {
                        error = context.getString(R.string.tv_clipboard_empty)
                    }
                },
            )
            TvSelectableChip(
                label = stringResource(R.string.tv_wg_all_ips_chip),
                selected = allowedIps.trim() == "0.0.0.0/0, ::/0",
                onClick = { allowedIps = "0.0.0.0/0, ::/0" },
            )
            TvSelectableChip(
                label = stringResource(R.string.tv_wg_ipv4_only_chip),
                selected = allowedIps.trim() == "0.0.0.0/0",
                onClick = { allowedIps = "0.0.0.0/0" },
            )
        }

        WgField(
            label = stringResource(R.string.tv_wg_peer_pubkey_label),
            value = publicKey,
            onValueChange = { publicKey = it.trim() },
            hint = stringResource(R.string.tv_wg_peer_pubkey_hint),
        )
        WgField(
            label = stringResource(R.string.tv_wg_peer_endpoint_label),
            value = endpoint,
            onValueChange = { endpoint = it.trim() },
            hint = stringResource(R.string.tv_wg_peer_endpoint_hint),
        )
        WgField(
            label = stringResource(R.string.tv_wg_peer_allowed_ips_label),
            value = allowedIps,
            onValueChange = { allowedIps = it },
            hint = "0.0.0.0/0, ::/0",
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
            modifier = Modifier.fillMaxWidth(),
        ) {
            WgField(
                label = stringResource(R.string.lbl_preshared_key),
                value = preSharedKey,
                onValueChange = { preSharedKey = it.trim() },
                hint = stringResource(R.string.tv_wg_peer_psk_hint),
                modifier = Modifier.weight(1f),
            )
            WgField(
                label = stringResource(R.string.lbl_persistent_keepalive),
                value = keepalive,
                onValueChange = { v -> keepalive = v.filter { it.isDigit() }.take(5) },
                hint = stringResource(R.string.tv_wg_peer_keepalive_hint),
                keyboardType = KeyboardType.Number,
                imeAction = ImeAction.Done,
                modifier = Modifier.weight(0.7f),
            )
        }

        error?.let { msg ->
            M3Text(
                text = msg,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun IncludedAppsRow(allAppsForced: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = !allAppsForced,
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
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.tv_wg_included_apps_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(
                        if (allAppsForced) R.string.tv_wg_included_apps_all_desc else R.string.tv_wg_included_apps_pick_desc,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Spacer(Modifier.width(TvSpacing.IconTextGap))
            Text(
                text = stringResource(
                    if (allAppsForced) R.string.socks5_all_apps_label else R.string.tv_open_action,
                ),
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun InterfaceCard(
    config: Config?,
    mapping: WgConfigFilesImmutable,
    onEditInterface: () -> Unit,
    onCopyPublicKey: (String) -> Unit,
    onDeleteTunnel: () -> Unit,
) {
    val iface = config?.getInterface()
    val pubKey = iface?.getKeyPair()?.getPublicKey()?.base64().orEmpty()

    Surface(
        shape = TvShapes.Medium,
        colors = SurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Medium),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                ActiveTile(active = mapping.isActive)
                Spacer(Modifier.width(12.dp))
                Text(
                    text = stringResource(R.string.tv_wg_iface_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                ) {
                    TvButton(
                        text = stringResource(R.string.tv_wg_edit_iface),
                        onClick = onEditInterface,
                        containerColor = TvColors.SurfaceContainerHigh,
                        contentColor = TvColors.OnSurface,
                    )
                    if (pubKey.isNotBlank()) {
                        TvButton(
                            text = stringResource(R.string.tv_wg_editor_copy_pubkey),
                            onClick = { onCopyPublicKey(pubKey) },
                            containerColor = TvColors.SurfaceContainerHigh,
                            contentColor = TvColors.OnSurface,
                        )
                    }
                    TvButton(
                        text = stringResource(R.string.tv_wg_delete_tunnel),
                        destructive = true,
                        onClick = onDeleteTunnel,
                    )
                }
            }
            if (iface == null) {
                Text(
                    text = stringResource(R.string.tv_wg_config_not_loaded),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                return@Column
            }
            val addrs = iface.getAddresses().joinToString(", ") { it.toString() }
            val dns = iface.dnsServers.joinToString(", ") { it.hostAddress ?: it.toString() }
            InfoLine(stringResource(R.string.lbl_addresses), addrs.ifBlank { "—" })
            if (dns.isNotBlank()) InfoLine(stringResource(R.string.dns_mode_info_title), dns)
            if (iface.mtu.isPresent) InfoLine(stringResource(R.string.lbl_mtu), iface.mtu.get().toString())
            if (iface.listenPort.isPresent && iface.listenPort.get() > 1) {
                InfoLine(stringResource(R.string.lbl_listen_port), iface.listenPort.get().toString())
            }
            InfoLine(stringResource(R.string.lbl_public_key), pubKey, monospace = true)
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PeerCard(
    index: Int,
    peer: Peer,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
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
            modifier = Modifier.padding(horizontal = TvSpacing.ContentHorizontal, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.tv_wg_peer_index_fmt, index),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.height(2.dp))
                InfoLine(stringResource(R.string.lbl_public_key), peer.getPublicKey().base64(), monospace = true)
                val allowed = peer.getAllowedIps().joinToString(", ") { it.toString() }
                InfoLine(stringResource(R.string.lbl_allowed_ips), allowed.ifBlank { "—" })
                val endpoint = peer.getEndpoint().orElse(null) ?: "—"
                InfoLine(stringResource(R.string.parse_error_inet_endpoint), endpoint)
                if (peer.persistentKeepalive.isPresent) {
                    InfoLine(
                        stringResource(R.string.lbl_persistent_keepalive),
                        stringResource(R.string.tv_wg_keepalive_secs_fmt, peer.persistentKeepalive.get()),
                    )
                }
            }
            Spacer(Modifier.width(TvSpacing.GroupGap))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                TvButton(
                    text = stringResource(R.string.rt_edit_dialog_positive),
                    onClick = onEdit,
                    containerColor = TvColors.SurfaceContainerHigh,
                    contentColor = TvColors.OnSurface,
                )
                TvButton(
                    text = stringResource(R.string.lbl_delete),
                    destructive = true,
                    onClick = onDelete,
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun InfoLine(label: String, value: String, monospace: Boolean = false) {
    Row {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(120.dp),
        )
        Text(
            text = value,
            style = if (monospace) {
                MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
            } else {
                MaterialTheme.typography.bodyMedium
            },
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ActiveTile(active: Boolean) {
    val container = if (active) TvColors.SuccessContainer else TvColors.SurfaceContainerHighest
    val content = if (active) TvColors.Success else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = Modifier
            .background(container, TvShapes.ExtraSmall)
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Text(
            text = stringResource(if (active) R.string.lbl_on else R.string.lbl_off).uppercase(),
            color = content,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}
