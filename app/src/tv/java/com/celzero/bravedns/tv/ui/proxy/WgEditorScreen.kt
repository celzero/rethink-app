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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text as M3Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.wireguard.WgInterface
import com.celzero.bravedns.wireguard.util.ErrorMessages
import com.celzero.firestack.backend.Backend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val DEFAULT_MTU = "-1"
private const val DEFAULT_LISTEN_PORT = "0"
private const val CLIPBOARD_PUBLIC_KEY_LBL = "Public Key"

/**
 * TV WireGuard interface creator & editor — mirrors `WgConfigEditorActivity`.
 *
 * When [configId] <= 0, creates a new WireGuard tunnel pre-populated with a
 * freshly generated Curve25519 keypair via [Backend.newWgPrivateKey] and opens
 * its detail screen so peers can be added immediately.
 * When [configId] > 0, edits the existing tunnel's interface while preserving
 * all configured peers via [WireguardManager.addOrUpdateInterface].
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun WgEditorScreen(configId: Int, navController: NavController? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isEditing = configId > 0

    var loaded by remember { mutableStateOf(false) }
    var tunnelName by remember { mutableStateOf("") }
    var privateKey by remember { mutableStateOf("") }
    var publicKey by remember { mutableStateOf("") }
    var addresses by remember { mutableStateOf("") }
    var dnsServers by remember { mutableStateOf("") }
    var listenPort by remember { mutableStateOf("") }
    var mtu by remember { mutableStateOf("") }
    var amneziaProps by remember { mutableStateOf<String?>(null) }
    var existingInterface by remember { mutableStateOf<WgInterface?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    fun generateKeyPair() {
        runCatching {
            val key = Backend.newWgPrivateKey()
            privateKey = key.base64().orEmpty()
            publicKey = key.mult().base64().orEmpty()
            error = null
        }.onFailure { e ->
            error = e.message ?: context.getString(R.string.tv_wg_editor_err_keygen)
        }
    }

    LaunchedEffect(configId) {
        val existing = withContext(Dispatchers.IO) {
            WireguardManager.load(false)
            if (isEditing) WireguardManager.getConfigById(configId) else null
        }
        if (existing != null) {
            tunnelName = existing.getName()
            existing.getInterface()?.let { iface ->
                existingInterface = iface
                privateKey = iface.getKeyPair().getPrivateKey().base64().orEmpty()
                publicKey = iface.getKeyPair().getPublicKey().base64().orEmpty()
                addresses = iface.getAddresses().joinToString(", ") { it.toString() }
                val dnsList = buildList {
                    addAll(iface.dnsServers.mapNotNull { it.hostAddress })
                    addAll(iface.dnsSearchDomains)
                }
                dnsServers = dnsList.joinToString(", ")
                listenPort = if (iface.listenPort.isPresent && iface.listenPort.get() > 1) {
                    iface.listenPort.get().toString()
                } else {
                    ""
                }
                mtu = if (iface.mtu.isPresent) iface.mtu.get().toString() else ""
                amneziaProps = if (iface.isAmnezia()) iface.getAmzProps() else null
            }
        } else if (!isEditing) {
            generateKeyPair()
        }
        loaded = true
    }

    TvScreenScaffold(
        title = stringResource(
            if (isEditing) R.string.tv_wg_editor_edit_title else R.string.tv_wg_editor_create_title,
        ),
        subtitle = stringResource(
            when {
                !loaded -> R.string.tv_wg_editor_loading
                isEditing -> R.string.tv_wg_editor_edit_subtitle
                else -> R.string.tv_wg_editor_create_subtitle
            },
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TvButton(
                    text = stringResource(R.string.tv_wg_editor_gen_keypair),
                    onClick = { generateKeyPair() },
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
                if (publicKey.isNotBlank()) {
                    TvButton(
                        text = stringResource(R.string.tv_wg_editor_copy_pubkey),
                        onClick = {
                            val copied = UIUtils.clipboardCopy(
                                context,
                                publicKey,
                                CLIPBOARD_PUBLIC_KEY_LBL,
                            )
                            Utilities.showToastUiCentered(
                                context,
                                context.getString(
                                    if (copied) R.string.public_key_copy_toast_msg
                                    else R.string.copy_failed_toast,
                                ),
                                Toast.LENGTH_SHORT,
                            )
                        },
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }

            if (publicKey.isNotBlank()) {
                Surface(
                    shape = TvShapes.Small,
                    colors = SurfaceDefaults.colors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                    border = TvSurfaceStyles.cardBorder(TvShapes.Small),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.tv_wg_editor_derived_pubkey),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Text(
                            text = publicKey,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        )
                    }
                }
            }

            WgField(
                label = stringResource(R.string.tv_wg_editor_tunnel_name),
                value = tunnelName,
                onValueChange = { tunnelName = it },
                hint = stringResource(R.string.tv_wg_editor_tunnel_name_hint),
            )
            WgField(
                label = stringResource(R.string.lbl_private_key),
                value = privateKey,
                onValueChange = { next ->
                    privateKey = next.trim()
                    val derived = runCatching {
                        WgInterface.Builder()
                            .parsePrivateKey(next.trim())
                            .build()
                            .getKeyPair()
                            .getPublicKey()
                            .base64()
                    }.getOrNull()
                    if (!derived.isNullOrBlank()) {
                        publicKey = derived
                    }
                },
                hint = stringResource(R.string.tv_wg_editor_privkey_hint),
            )
            WgField(
                label = stringResource(R.string.lbl_addresses),
                value = addresses,
                onValueChange = { addresses = it },
                hint = stringResource(R.string.tv_wg_editor_addresses_hint),
            )
            WgField(
                label = stringResource(R.string.lbl_dns_servers),
                value = dnsServers,
                onValueChange = { dnsServers = it },
                hint = stringResource(R.string.tv_wg_editor_dns_hint_fmt, WgInterface.DEFAULT_DNS),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
                modifier = Modifier.fillMaxWidth(),
            ) {
                WgField(
                    label = stringResource(R.string.lbl_listen_port),
                    value = listenPort,
                    onValueChange = { v -> listenPort = v.filter { it.isDigit() }.take(5) },
                    hint = stringResource(R.string.bfdm_option_auto_label),
                    keyboardType = KeyboardType.Number,
                    modifier = Modifier.weight(1f),
                )
                WgField(
                    label = stringResource(R.string.lbl_mtu),
                    value = mtu,
                    onValueChange = { v -> mtu = v.filter { it.isDigit() }.take(4) },
                    hint = stringResource(R.string.settings_ip_text_ipv46),
                    keyboardType = KeyboardType.Number,
                    modifier = Modifier.weight(1f),
                )
            }

            amneziaProps?.takeIf { it.isNotBlank() }?.let { props ->
                Surface(
                    shape = TvShapes.Small,
                    colors = SurfaceDefaults.colors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                    border = TvSurfaceStyles.cardBorder(TvShapes.Small),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.tv_wg_editor_amnezia_preserved),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Text(
                            text = props,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        )
                    }
                }
            }

            error?.let { msg ->
                M3Text(
                    text = msg,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            Spacer(Modifier.height(TvSpacing.RowGap))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap)) {
                TvButton(
                    text = stringResource(
                        when {
                            saving -> R.string.lbl_saving
                            isEditing -> R.string.tv_wg_editor_save_iface
                            else -> R.string.tv_wg_editor_create_btn
                        },
                    ),
                    enabled = !saving && privateKey.isNotBlank(),
                    onClick = {
                        saving = true
                        error = null
                        val cleanName = tunnelName.trim()
                        val cleanAddresses = addresses.trim()
                        val cleanMtu = mtu.trim().ifEmpty { DEFAULT_MTU }
                        val cleanPort = listenPort.trim().ifEmpty { DEFAULT_LISTEN_PORT }
                        val cleanDns = dnsServers.trim().ifEmpty { WgInterface.DEFAULT_DNS }
                        val cleanPriv = privateKey.trim()

                        scope.launch(Dispatchers.IO) {
                            try {
                                val ifaceBuilder = WgInterface.Builder()
                                    .parsePrivateKey(cleanPriv)
                                    .parseAddresses(cleanAddresses)
                                    .parseListenPort(cleanPort)
                                    .parseDnsServers(cleanDns)
                                    .parseMtu(cleanMtu)
                                existingInterface?.let { prev ->
                                    if (prev.getClientId().isPresent) {
                                        ifaceBuilder.setClientId(prev.getClientId())
                                    }
                                    prev.getJc().ifPresent { ifaceBuilder.setJc(it) }
                                    prev.getJmin().ifPresent { ifaceBuilder.setJmin(it) }
                                    prev.getJmax().ifPresent { ifaceBuilder.setJmax(it) }
                                    prev.getS1().ifPresent { ifaceBuilder.setS1(it) }
                                    prev.getS2().ifPresent { ifaceBuilder.setS2(it) }
                                    prev.getH1().ifPresent { ifaceBuilder.setH1(it) }
                                    prev.getH2().ifPresent { ifaceBuilder.setH2(it) }
                                    prev.getH3().ifPresent { ifaceBuilder.setH3(it) }
                                    prev.getH4().ifPresent { ifaceBuilder.setH4(it) }
                                }
                                val parsedInterface = ifaceBuilder.build()
                                val saved = WireguardManager.addOrUpdateInterface(
                                    configId = configId,
                                    configName = cleanName,
                                    wgInterface = parsedInterface,
                                )
                                withContext(Dispatchers.Main) {
                                    saving = false
                                    if (saved != null) {
                                        Utilities.showToastUiCentered(
                                            context,
                                            context.getString(R.string.config_add_success_toast),
                                            Toast.LENGTH_SHORT,
                                        )
                                        if (isEditing) {
                                            navController?.popBackStack()
                                        } else {
                                            navController?.navigate("wg/${saved.getId()}") {
                                                popUpTo("wg/edit?id={id}") { inclusive = true }
                                            }
                                        }
                                    } else {
                                        error = context.getString(R.string.tv_wg_editor_err_save)
                                    }
                                }
                            } catch (e: Throwable) {
                                val msg = ErrorMessages[context, e]
                                withContext(Dispatchers.Main) {
                                    saving = false
                                    error = msg
                                }
                            }
                        }
                    },
                )
                TvButton(
                    text = stringResource(R.string.lbl_cancel),
                    onClick = { navController?.popBackStack() },
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
internal fun WgField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    hint: String,
    keyboardType: KeyboardType = KeyboardType.Ascii,
    imeAction: ImeAction = ImeAction.Next,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier,
    ) {
        M3Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = { M3Text(hint, style = MaterialTheme.typography.bodyMedium) },
            singleLine = true,
            shape = TvShapes.Medium,
            keyboardOptions = KeyboardOptions(
                keyboardType = keyboardType,
                imeAction = imeAction,
            ),
            colors = TvSurfaceStyles.outlinedTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
