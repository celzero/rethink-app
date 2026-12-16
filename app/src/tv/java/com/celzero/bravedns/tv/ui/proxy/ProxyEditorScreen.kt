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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.ProxyEndpoint
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * TV editor for custom SOCKS5 and HTTP proxy endpoints.
 *
 * Engine contract (`GoVpnAdapter`):
 *  * **SOCKS5** reads `proxyIP`, `proxyPort`, `userName`, and `password` as separate fields.
 *  * **HTTP** reads `endpoint.proxyIP` directly as the complete proxy URL
 *    (`http://[user:pass@]host:port` or `https://...`) with `proxyPort = 0`, matching
 *    `ProxySettingsActivity.insertHttpProxyEndpointDB`.
 */
enum class ProxyEditorKind { SOCKS5, HTTP }

internal data class ParsedHttpProxyUrl(
    val scheme: String = "http",
    val host: String = "",
    val port: String = "",
    val user: String = "",
    val pass: String = "",
)

internal fun parseHttpProxyEndpoint(ep: ProxyEndpoint?): ParsedHttpProxyUrl {
    if (ep == null) return ParsedHttpProxyUrl()
    val raw = ep.proxyIP.orEmpty().trim()
    if (raw.contains("://")) {
        val parsed = runCatching {
            val uri = URI(raw)
            val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: "http"
            val host = uri.host?.removeSurrounding("[", "]").orEmpty()
            val port = uri.port.takeIf { it > 0 }?.toString().orEmpty()
            val userInfo = uri.rawUserInfo.orEmpty()
            val (u, p) = if (':' in userInfo) {
                val idx = userInfo.indexOf(':')
                URLDecoder.decode(userInfo.substring(0, idx), "UTF-8") to
                    URLDecoder.decode(userInfo.substring(idx + 1), "UTF-8")
            } else if (userInfo.isNotEmpty()) {
                URLDecoder.decode(userInfo, "UTF-8") to ""
            } else {
                "" to ""
            }
            if (host.isNotBlank()) ParsedHttpProxyUrl(scheme, host, port, u, p) else null
        }.getOrNull()
        if (parsed != null) return parsed
    }
    // Backward-compatible fallback for legacy rows stored as separate host + port.
    return ParsedHttpProxyUrl(
        scheme = "http",
        host = raw,
        port = ep.proxyPort.takeIf { it > 0 }?.toString().orEmpty(),
        user = ep.userName.orEmpty(),
        pass = ep.password.orEmpty(),
    )
}

internal fun buildHttpProxyUrl(
    scheme: String,
    host: String,
    port: Int,
    user: String,
    pass: String,
): String {
    val cleanScheme = if (scheme.equals("https", ignoreCase = true)) "https" else "http"
    val cleanHost = host.trim().removeSurrounding("[", "]")
    val hostPart = if (':' in cleanHost) "[$cleanHost]" else cleanHost
    val authPart = if (user.isNotBlank()) {
        val encUser = URLEncoder.encode(user, "UTF-8").replace("+", "%20")
        if (pass.isNotEmpty()) {
            "$encUser:${URLEncoder.encode(pass, "UTF-8").replace("+", "%20")}@"
        } else {
            "$encUser@"
        }
    } else {
        ""
    }
    return "$cleanScheme://$authPart$hostPart:$port"
}

internal fun formatHttpProxySummary(ep: ProxyEndpoint?): String? {
    if (ep == null) return null
    val raw = ep.proxyIP.orEmpty().trim()
    if (raw.isBlank()) return null
    if (raw.contains("://")) {
        return runCatching {
            val uri = URI(raw)
            val scheme = uri.scheme ?: "http"
            val host = uri.host ?: return@runCatching raw
            val portPart = if (uri.port > 0) ":${uri.port}" else ""
            "$scheme://$host$portPart"
        }.getOrDefault(raw)
    }
    return if (ep.proxyPort > 0) "$raw:${ep.proxyPort}" else raw
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun ProxyEditorScreen(kind: ProxyEditorKind) {
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val scope = rememberCoroutineScope()

    var scheme by remember { mutableStateOf("http") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var existing by remember { mutableStateOf<ProxyEndpoint?>(null) }
    var enabled by remember { mutableStateOf(false) }

    LaunchedEffect(kind) {
        val ep = withContext(Dispatchers.IO) {
            when (kind) {
                ProxyEditorKind.SOCKS5 -> appConfig.getSocks5ProxyDetails()
                ProxyEditorKind.HTTP -> appConfig.getHttpProxyDetails()
            }
        }
        existing = ep
        if (kind == ProxyEditorKind.HTTP) {
            val parsed = parseHttpProxyEndpoint(ep)
            scheme = parsed.scheme
            host = parsed.host
            port = parsed.port
            user = parsed.user
            pass = parsed.pass
        } else {
            host = ep?.proxyIP.orEmpty()
            port = ep?.proxyPort?.takeIf { it > 0 }?.toString() ?: ""
            user = ep?.userName.orEmpty()
            pass = ep?.password.orEmpty()
        }
        enabled = when (kind) {
            ProxyEditorKind.SOCKS5 -> appConfig.isCustomSocks5Enabled()
            ProxyEditorKind.HTTP -> appConfig.isCustomHttpProxyEnabled()
        }
        loaded = true
    }

    val title = stringResource(
        when (kind) {
            ProxyEditorKind.SOCKS5 -> R.string.socks5_proxy_toast_parameter
            ProxyEditorKind.HTTP -> R.string.settings_https_heading
        },
    )
    val subtitle = stringResource(
        if (enabled) R.string.tv_proxy_subtitle_active else R.string.tv_proxy_subtitle_inactive,
    )

    val fieldColors = TvSurfaceStyles.outlinedTextFieldColors()

    TvScreenScaffold(
        title = title,
        subtitle = if (loaded) subtitle else stringResource(R.string.loading),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
        ) {
            OutlinedTextField(
                value = host,
                onValueChange = { rawInput ->
                    val trimmed = rawInput.trim()
                    if (kind == ProxyEditorKind.HTTP && trimmed.contains("://")) {
                        val parsed = runCatching { URI(trimmed) }.getOrNull()
                        if (parsed?.host != null) {
                            scheme =
                                parsed.scheme?.lowercase()?.takeIf {
                                    it == "http" || it == "https"
                                } ?: scheme
                            host = parsed.host.removeSurrounding("[", "]")
                            if (parsed.port > 0) port = parsed.port.toString()
                            return@OutlinedTextField
                        }
                    }
                    host = trimmed
                },
                label = { Text(stringResource(R.string.tv_proxy_host_label)) },
                singleLine = true,
                shape = TvShapes.Medium,
                colors = fieldColors,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = port,
                onValueChange = { v -> port = v.filter { it.isDigit() }.take(5) },
                label = { Text(stringResource(R.string.settings_socks5_dialog_hint_port)) },
                singleLine = true,
                shape = TvShapes.Medium,
                colors = fieldColors,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Next,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = user,
                onValueChange = { user = it },
                label = { Text(stringResource(R.string.settings_socks5_dialog_hint_username)) },
                singleLine = true,
                shape = TvShapes.Medium,
                colors = fieldColors,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = pass,
                onValueChange = { pass = it },
                label = { Text(stringResource(R.string.settings_socks5_dialog_hint_password)) },
                singleLine = true,
                shape = TvShapes.Medium,
                colors = fieldColors,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap)) {
                TvButton(
                    text = stringResource(if (enabled) R.string.lbl_save else R.string.proxy_editor_save_activate),
                    onClick = {
                        val p = port.toIntOrNull() ?: 0
                        if (host.isBlank() || p <= 0 || p > 65535) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.tv_proxy_err_host_port),
                                Toast.LENGTH_SHORT,
                            ).show()
                            return@TvButton
                        }
                        scope.launch(Dispatchers.IO) {
                            val storedIp = when (kind) {
                                ProxyEditorKind.SOCKS5 -> host
                                ProxyEditorKind.HTTP -> buildHttpProxyUrl(scheme, host, p, user, pass)
                            }
                            val storedPort = when (kind) {
                                ProxyEditorKind.SOCKS5 -> p
                                ProxyEditorKind.HTTP -> 0
                            }
                            val storedUser = if (kind == ProxyEditorKind.SOCKS5) user.ifBlank { null } else null
                            val storedPass = if (kind == ProxyEditorKind.SOCKS5) pass.ifBlank { null } else null

                            val ep = existing?.also {
                                it.proxyIP = storedIp
                                it.proxyPort = storedPort
                                it.userName = storedUser
                                it.password = storedPass
                                it.isSelected = true
                                it.modifiedDataTime = System.currentTimeMillis()
                            } ?: ProxyEndpoint(
                                id = 0,
                                proxyName = when (kind) {
                                    ProxyEditorKind.SOCKS5 -> Constants.SOCKS
                                    ProxyEditorKind.HTTP -> Constants.HTTP
                                },
                                proxyMode = when (kind) {
                                    ProxyEditorKind.SOCKS5 -> ProxyManager.ProxyMode.SOCKS5.value
                                    ProxyEditorKind.HTTP -> ProxyManager.ProxyMode.HTTP.value
                                },
                                proxyType = ProxyEndpoint.DEFAULT_PROXY_TYPE,
                                proxyAppName = "",
                                proxyIP = storedIp,
                                proxyPort = storedPort,
                                userName = storedUser,
                                password = storedPass,
                                isSelected = existing?.isSelected ?: false,
                                isCustom = true,
                                isUDP = false,
                                modifiedDataTime = System.currentTimeMillis(),
                                latency = 0,
                            )
                            val mode = when (kind) {
                                ProxyEditorKind.SOCKS5 -> ProxyManager.ProxyMode.SOCKS5.value
                                ProxyEditorKind.HTTP -> ProxyManager.ProxyMode.HTTP.value
                            }
                            val savedDraft = appConfig.saveCustomProxyEndpoint(ep, activate = false)
                            appConfig.setAllAppsForProxyProfile(mode, savedDraft.id, true)
                            val finalSaved = appConfig.activateCustomProxyEndpoint(savedDraft)
                            withContext(Dispatchers.Main) {
                                existing = finalSaved
                                enabled = true
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.tv_proxy_saved_active),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    },
                )
                if (enabled) {
                    TvButton(
                        text = stringResource(R.string.firewall_bubble_action_disable),
                        destructive = true,
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                val mode = when (kind) {
                                    ProxyEditorKind.SOCKS5 -> ProxyManager.ProxyMode.SOCKS5.value
                                    ProxyEditorKind.HTTP -> ProxyManager.ProxyMode.HTTP.value
                                }
                                appConfig.deactivateCustomProxy(mode)
                                withContext(Dispatchers.Main) {
                                    enabled = false
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.lbl_disabled),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                        },
                    )
                }
            }
            Spacer(Modifier.height(TvSpacing.SectionGap))
        }
    }
}
