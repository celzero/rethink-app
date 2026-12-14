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
import android.content.Intent
import android.net.Uri
import java.io.BufferedReader
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import com.celzero.bravedns.R
import com.celzero.bravedns.tv.ui.common.Surface
import androidx.tv.material3.Text
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.wireguard.Config
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.canResolveNonStubActivity
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.StringReader

/**
 * WireGuard tunnel import screen.
 *
 * Phone build supports three sources: QR code, file picker, paste.
 * On TV we expose paste + SAF file picker (no camera). Both paths
 * funnel into [Config.parse] and then
 * [WireguardManager.addConfig].
 *
 * Paste flow:
 *  * Edit-field where the user pastes a `wg0.conf`-style multiline
 *    blob (Interface + Peer sections). Compose's
 *    `OutlinedTextField` handles this — Bluetooth keyboards on TV
 *    can paste with the standard shortcut, and remote-clipboard
 *    apps inject text the same way.
 *  * Optional name field — defaults to upstream's `${WG}{id}`.
 *
 * SAF flow:
 *  * Tap "Open .conf file" — fires an `ACTION_OPEN_DOCUMENT` intent.
 *    The TV-side Files app fulfills it and returns a content URI we
 *    open via `ContentResolver`.
 *
 * Save calls `addConfig(parsed, name)`. On success we pop back to
 * Proxy; on parse / save error we render the message inline.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun WgImportScreen(navController: NavController? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var tunnelName by remember { mutableStateOf("") }
    var configText by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    val openDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        error = null
        scope.launch(Dispatchers.IO) {
            try {
                val text = readUri(context, uri)
                withContext(Dispatchers.Main) { configText = text }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    error = e.message ?: context.getString(R.string.tv_wg_import_err_read)
                }
            }
        }
    }

    TvScreenScaffold(
        title = stringResource(R.string.tv_wg_import_title),
        subtitle = stringResource(R.string.tv_wg_import_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
        ) {
            // Source row — paste-from-clipboard + open-file shortcuts.
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap)) {
                SecondaryButton(
                    label = stringResource(R.string.tv_wg_import_paste),
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val pasted = cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                        if (pasted.isNotBlank()) {
                            configText = pasted
                            error = null
                        } else {
                            error = context.getString(R.string.tv_wg_import_err_clipboard)
                        }
                    },
                )
                SecondaryButton(
                    label = stringResource(R.string.tv_wg_import_open_file),
                    onClick = {
                        // Accept */* because the WireGuard MIME isn't
                        // standardised — letting the user pick any file
                        // and parsing the contents is more reliable on
                        // TV than filtering by extension.
                        val openDocIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                        if (!canResolveNonStubActivity(context, openDocIntent)) {
                            error = context.getString(R.string.brbs_no_file_picker_restore)
                            return@SecondaryButton
                        }
                        runCatching {
                            openDocLauncher.launch(arrayOf("*/*"))
                        }.onFailure {
                            error = context.getString(R.string.brbs_no_file_picker_restore)
                        }
                    },
                )
            }

            // Name + body fields.
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.tv_wg_import_name_label),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                )
                OutlinedTextField(
                    value = tunnelName,
                    onValueChange = { tunnelName = it },
                    placeholder = {
                        Text(
                            text = stringResource(R.string.tv_wg_import_name_hint),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    singleLine = true,
                    colors = TvSurfaceStyles.outlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.tv_wg_import_config_label),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                )
                OutlinedTextField(
                    value = configText,
                    onValueChange = { configText = it },
                    placeholder = {
                        Text(
                            text = "[Interface]\nPrivateKey = …\nAddress = 10.0.0.2/32\n\n[Peer]\nPublicKey = …\nEndpoint = host:port\nAllowedIPs = 0.0.0.0/0",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = TvSurfaceStyles.outlinedTextFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 220.dp, max = 360.dp),
                )
            }

            error?.let { msg ->
                Text(
                    text = msg,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            Spacer(Modifier.height(TvSpacing.RowGap))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap)) {
                PrimaryButton(
                    label = stringResource(if (saving) R.string.lbl_saving else R.string.tv_wg_import_btn),
                    enabled = !saving && configText.isNotBlank(),
                    onClick = {
                        saving = true
                        error = null
                        scope.launch(Dispatchers.IO) {
                            try {
                                WireguardManager.load(false)
                                val parsed = Config.parse(BufferedReader(StringReader(configText)))
                                WireguardManager.addConfig(parsed, name = tunnelName.trim())
                                withContext(Dispatchers.Main) {
                                    navController?.popBackStack()
                                }
                            } catch (e: Exception) {
                                withContext(Dispatchers.Main) {
                                    error = e.message ?: context.getString(R.string.tv_wg_import_err_failed)
                                }
                            } finally {
                                withContext(Dispatchers.Main) { saving = false }
                            }
                        }
                    },
                )
                SecondaryButton(
                    label = stringResource(R.string.lbl_cancel),
                    onClick = { navController?.popBackStack() },
                )
            }

            Spacer(Modifier.height(20.dp))
        }
    }
}

private const val MAX_WG_IMPORT_BYTES = 256 * 1024

private fun readUri(context: Context, uri: Uri): String {
    val stream = context.contentResolver.openInputStream(uri)
        ?: throw IllegalStateException(context.getString(R.string.tv_wg_import_err_open))
    stream.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > MAX_WG_IMPORT_BYTES) {
                throw IllegalArgumentException(context.getString(R.string.tv_wg_import_err_too_large))
            }
            out.write(buf, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PrimaryButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.primaryButtonColors(),
        border = TvSurfaceStyles.primaryButtonBorder(),
    ) {
        Box(modifier = Modifier.padding(horizontal = 28.dp, vertical = 14.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SecondaryButton(label: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.secondaryButtonColors(),
        border = TvSurfaceStyles.interactiveBorder(),
    ) {
        Box(modifier = Modifier.padding(horizontal = 22.dp, vertical = 12.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall)
        }
    }
}
