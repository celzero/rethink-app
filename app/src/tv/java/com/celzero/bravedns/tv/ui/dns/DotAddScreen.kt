/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.dns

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
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.DoTEndpoint
import com.celzero.bravedns.database.DoTEndpointDAO
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import inet.ipaddr.IPAddressString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.util.Locale
import androidx.compose.material3.Text as M3Text

/**
 * Custom DoT endpoint add screen (`dns/dot/add`).
 *
 * Mirrors the phone's `DoTListFragment` dialog: name + URL + a
 * "skip TLS validation" toggle. Unlike the phone (insert only, no
 * validation), activation is gated on a hostname-shape check.
 * Saving checks for an existing endpoint by identity (name, URL,
 * TLS) before inserting with `isCustom = true`, re-reads the row by
 * its insertion id and activates it via [AppConfig.handleDoTChanges].
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun DotAddScreen(navController: NavController? = null, endpointId: Int = -1) {
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val dotDao = koinInject<DoTEndpointDAO>()
    val scope = rememberCoroutineScope()

    val defaultName = stringResource(R.string.lbl_dot)
    var name by remember { mutableStateOf(defaultName) }
    var url by remember { mutableStateOf("") }
    var skipTlsValidation by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<DoTEndpoint?>(null) }

    LaunchedEffect(endpointId) {
        if (endpointId <= 0) return@LaunchedEffect
        val ep = withContext(Dispatchers.IO) {
            runCatching { dotDao.getAll().firstOrNull { it.id == endpointId } }.getOrNull()
        }
        if (ep != null) {
            editing = ep
            name = ep.name
            url = ep.url
            skipTlsValidation = !ep.isSecure
        }
    }

    TvScreenScaffold(
        title = stringResource(if (editing != null) R.string.tv_dns_dot_edit_title else R.string.tv_dns_dot_add_title),
        subtitle = stringResource(R.string.tv_dns_dot_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
        ) {
            FormField(
                label = stringResource(R.string.cd_dns_crypt_dialog_name),
                value = name,
                onValueChange = { name = it },
                hint = stringResource(R.string.cd_doh_dialog_resolver_name),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            )
            FormField(
                label = stringResource(R.string.copy_clipboard_label),
                value = url,
                onValueChange = { url = it },
                hint = stringResource(R.string.tv_dns_dot_url_hint),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Done,
                ),
                allowPaste = true,
            )
            SettingToggleRow(
                title = stringResource(R.string.cd_doh_dialog_checkbox_desc),
                description = null,
                checked = skipTlsValidation,
                onCheckedChange = { skipTlsValidation = it },
            )

            saveError?.let { msg ->
                M3Text(
                    text = msg,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            Spacer(Modifier.height(TvSpacing.RowGap))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap)) {
                PrimaryButton(
                    label = stringResource(
                        when {
                            saving -> R.string.lbl_saving
                            editing != null -> R.string.lbl_save
                            else -> R.string.proxy_editor_save_activate
                        },
                    ),
                    enabled = !saving && url.isNotBlank(),
                    onClick = {
                        val normalizedUrl = normalizeDotEndpointUrl(url)
                        if (normalizedUrl == null) {
                            saveError = context.getString(R.string.tv_dns_dot_err_url)
                            return@PrimaryButton
                        }
                        saving = true
                        saveError = null
                        val epName = name.trim()
                        val secure = !skipTlsValidation
                        scope.launch {
                            var saved = false
                            try {
                                val err = withContext(Dispatchers.IO) {
                                    val existing = editing
                                    if (existing != null) {
                                        val finalName = epName.ifBlank { existing.name }
                                        val exists = dotDao.getAll().any {
                                            it.id != existing.id &&
                                                it.name == finalName &&
                                                it.url == normalizedUrl &&
                                                it.isSecure == secure
                                        }
                                        if (exists) {
                                            context.getString(R.string.tv_dns_err_exists)
                                        } else {
                                            existing.name = finalName
                                            existing.url = normalizedUrl
                                            existing.isSecure = secure
                                            if (existing.isSelected && appConfig.getDnsType() == AppConfig.DnsType.DOT) {
                                                appConfig.handleDoTChanges(existing)
                                            } else {
                                                dotDao.update(existing)
                                            }
                                            null
                                        }
                                    } else {
                                        val finalName = epName.ifBlank {
                                            context.getString(
                                                R.string.tv_dns_dot_auto_name_fmt,
                                                appConfig.getDoTCount() + 1,
                                            )
                                        }
                                        val exists = dotDao.getAll().any {
                                            it.name == finalName &&
                                                it.url == normalizedUrl &&
                                                it.isSecure == secure
                                        }
                                        if (exists) {
                                            context.getString(R.string.tv_dns_err_exists)
                                        } else {
                                            val endpoint = DoTEndpoint(
                                                id = 0,
                                                name = finalName,
                                                url = normalizedUrl,
                                                desc = "",
                                                isSelected = false,
                                                isCustom = true,
                                                isSecure = secure,
                                                modifiedDataTime = 0,
                                                latency = 0,
                                            )
                                            val inserted = appConfig.insertDoTEndpoint(endpoint).let { id ->
                                                if (id > 0) dotDao.getById(id.toInt()) else null
                                            }
                                            if (inserted == null) {
                                                context.getString(R.string.tv_dns_err_exists)
                                            } else {
                                                inserted.isSelected = true
                                                appConfig.handleDoTChanges(inserted)
                                                null
                                            }
                                        }
                                    }
                                }
                                if (err == null) saved = true else saveError = err
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                saveError = e.message ?: context.getString(R.string.tv_dns_err_save_failed)
                            } finally {
                                saving = false
                            }
                            if (saved) {
                                navController?.popBackStack()
                            }
                        }
                    },
                )
                SecondaryButton(
                    label = stringResource(R.string.lbl_cancel),
                    onClick = { navController?.popBackStack() },
                )
            }
        }
    }
}

internal fun normalizeDotEndpointUrl(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val hasTlsScheme = trimmed.startsWith("tls://", ignoreCase = true)
    val withoutScheme = if (hasTlsScheme) {
        trimmed.substring(6)
    } else {
        trimmed
    }
    // Reject double schemes like tls://https:// or non-tls schemes.
    if (withoutScheme.contains("://")) return null
    if (withoutScheme.contains('/') || withoutScheme.contains('?') || withoutScheme.contains('#')) {
        return null
    }
    val hostOnly: String
    var portPart = ""
    if (withoutScheme.startsWith('[')) {
        val close = withoutScheme.indexOf(']')
        if (close <= 1) return null
        val portSuffix = withoutScheme.substring(close + 1)
        if (portSuffix.isNotEmpty()) {
            val portInt = portSuffix.removePrefix(":").takeIf { portSuffix.startsWith(':') }?.toIntOrNull()
            if (portInt == null || portInt !in 1..65535) return null
            portPart = ":$portInt"
        }
        hostOnly = withoutScheme.substring(1, close)
    } else {
        val lastColon = withoutScheme.lastIndexOf(':')
        val firstColon = withoutScheme.indexOf(':')
        if (lastColon != firstColon) {
            // Bare IPv6 without brackets; validate directly as IP without port.
            hostOnly = withoutScheme
        } else if (lastColon > 0) {
            val portInt = withoutScheme.substring(lastColon + 1).toIntOrNull()
            if (portInt == null || portInt !in 1..65535) return null
            portPart = ":$portInt"
            hostOnly = withoutScheme.substring(0, lastColon)
        } else {
            hostOnly = withoutScheme
        }
    }
    val parsedIp = IPAddressString(hostOnly)
    val isIp = parsedIp.isIPAddress && !parsedIp.isPrefixed
    val validHost = isIp || DomainRulesManager.isValidDomain(hostOnly)
    if (!validHost) return null
    val normalizedHost = if (isIp && hostOnly.contains(':')) {
        "[$hostOnly]$portPart"
    } else if (isIp) {
        "$hostOnly$portPart"
    } else {
        "${hostOnly.lowercase(Locale.ROOT)}$portPart"
    }
    return if (hasTlsScheme) "tls://$normalizedHost" else normalizedHost
}
