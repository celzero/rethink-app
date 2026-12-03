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
import androidx.compose.material3.OutlinedTextFieldDefaults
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
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    fun generateKeyPair() {
        runCatching {
            val key = Backend.newWgPrivateKey()
            privateKey = key.base64().orEmpty()
            publicKey = key.mult().base64().orEmpty()
            error = null
        }.onFailure { e ->
            error = e.message ?: "Failed to generate WireGuard keypair."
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
        title = if (isEditing) "Edit WireGuard interface" else "Create WireGuard tunnel",
        subtitle = if (!loaded) {
            "Loading tunnel configuration…"
        } else if (isEditing) {
            "Update interface keys, addresses, DNS, or MTU. Existing peers are preserved."
        } else {
            "Generate or enter interface keys and addresses, then add peers on the next screen."
        },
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
                    text = "Generate new keypair",
                    onClick = { generateKeyPair() },
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
                if (publicKey.isNotBlank()) {
                    TvButton(
                        text = "Copy public key",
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
                            text = "Derived public key",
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
                label = "Tunnel name",
                value = tunnelName,
                onValueChange = { tunnelName = it },
                hint = "e.g. home-wg0",
            )
            WgField(
                label = "Private key (Base64)",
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
                hint = "44-character Base64 Curve25519 private key",
            )
            WgField(
                label = "Addresses (CIDR, comma-separated)",
                value = addresses,
                onValueChange = { addresses = it },
                hint = "e.g. 10.0.0.2/32, fd00::2/128",
            )
            WgField(
                label = "DNS servers (optional, comma-separated)",
                value = dnsServers,
                onValueChange = { dnsServers = it },
                hint = "Defaults to ${WgInterface.DEFAULT_DNS} when blank",
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
                modifier = Modifier.fillMaxWidth(),
            ) {
                WgField(
                    label = "Listen port (optional)",
                    value = listenPort,
                    onValueChange = { v -> listenPort = v.filter { it.isDigit() }.take(5) },
                    hint = "Automatic",
                    keyboardType = KeyboardType.Number,
                    modifier = Modifier.weight(1f),
                )
                WgField(
                    label = "MTU (optional)",
                    value = mtu,
                    onValueChange = { v -> mtu = v.filter { it.isDigit() }.take(4) },
                    hint = "Auto",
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
                            text = "AmneziaWG obfuscation parameters (preserved)",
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
                    text = if (saving) "Saving…" else if (isEditing) "Save interface" else "Create tunnel",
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
                                val parsedInterface = WgInterface.Builder()
                                    .parsePrivateKey(cleanPriv)
                                    .parseAddresses(cleanAddresses)
                                    .parseListenPort(cleanPort)
                                    .parseDnsServers(cleanDns)
                                    .parseMtu(cleanMtu)
                                    .build()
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
                                        error = "Could not save WireGuard interface."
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
                    text = "Cancel",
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
            keyboardOptions = KeyboardOptions(
                keyboardType = keyboardType,
                imeAction = imeAction,
            ),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = MaterialTheme.colorScheme.onSurface,
                unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                cursorColor = MaterialTheme.colorScheme.primary,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.border,
                focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
