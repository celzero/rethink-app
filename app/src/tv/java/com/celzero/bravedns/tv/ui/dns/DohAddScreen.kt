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
import com.celzero.bravedns.database.DoHEndpoint
import com.celzero.bravedns.database.DoHEndpointDAO
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import inet.ipaddr.IPAddressString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import androidx.compose.material3.Text as M3Text

/**
 * Custom DoH endpoint add screen (`dns/doh/add`).
 *
 * Mirrors the phone's `DohListFragment` dialog: name + URL + optional
 * IP + a "skip TLS validation" toggle. The URL must be a plausible
 * DoH server (https, host, path, no query/fragment). Saving checks
 * for an existing endpoint by identity (name, URL, IP, TLS) before
 * inserting with `isCustom = true`, re-reads the row by its insertion
 * id and activates it via [AppConfig.handleDoHChanges].
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun DohAddScreen(navController: NavController? = null, endpointId: Int = -1) {
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val dohDao = koinInject<DoHEndpointDAO>()
    val scope = rememberCoroutineScope()

    val defaultName = stringResource(R.string.cd_custom_doh_url_name_default)
    var name by remember { mutableStateOf(defaultName) }
    var url by remember { mutableStateOf("") }
    var ip by remember { mutableStateOf("") }
    var skipTlsValidation by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<DoHEndpoint?>(null) }

    LaunchedEffect(endpointId) {
        if (endpointId <= 0) return@LaunchedEffect
        val ep = withContext(Dispatchers.IO) {
            runCatching { dohDao.getById(endpointId) }.getOrNull()
        }
        if (ep != null) {
            editing = ep
            name = ep.dohName
            url = ep.dohURL
            ip = ep.dohIp.orEmpty()
            skipTlsValidation = !ep.isSecure
        }
    }

    TvScreenScaffold(
        title = stringResource(if (editing != null) R.string.tv_dns_doh_edit_title else R.string.cd_doh_dialog_heading),
        subtitle = stringResource(R.string.tv_dns_doh_subtitle),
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
                hint = stringResource(R.string.tv_dns_doh_url_hint),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next,
                ),
                allowPaste = true,
            )
            FormField(
                label = stringResource(R.string.cd_doh_dialog_resolver_ip),
                value = ip,
                onValueChange = { ip = it },
                hint = stringResource(R.string.tv_dns_doh_ip_hint),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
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
                        val trimmedUrl = url.trim()
                        val epIpList = ip.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                        val invalidIp = epIpList.firstOrNull { raw ->
                            val parsed = IPAddressString(raw)
                            !parsed.isIPAddress || parsed.isPrefixed
                        }
                        when {
                            !isValidHttpsDnsUrl(trimmedUrl) -> {
                                saveError = context.getString(R.string.tv_dns_odoh_err_resolver)
                            }
                            invalidIp != null -> {
                                saveError = context.getString(R.string.tv_dns_doh_err_ip_fmt, invalidIp)
                            }
                            else -> {
                                saving = true
                                saveError = null
                                val epName = name.trim()
                                val normalizedIp = epIpList.joinToString(",").ifEmpty { null }
                                val secure = !skipTlsValidation
                                scope.launch {
                                    var saved = false
                                    try {
                                        val outcome = withContext(Dispatchers.IO) {
                                            val existing = editing
                                            if (existing != null) {
                                                val finalName = epName.ifBlank { existing.dohName }
                                                val exists = dohDao.getAll().any {
                                                    it.id != existing.id &&
                                                        it.dohName == finalName &&
                                                        it.dohURL == trimmedUrl &&
                                                        it.dohIp == normalizedIp &&
                                                        it.isSecure == secure
                                                }
                                                if (exists) {
                                                    context.getString(R.string.tv_dns_err_exists)
                                                } else {
                                                    existing.dohName = finalName
                                                    existing.dohURL = trimmedUrl
                                                    existing.dohIp = normalizedIp
                                                    existing.isSecure = secure
                                                    if (existing.isSelected && appConfig.getDnsType() == AppConfig.DnsType.DOH) {
                                                        appConfig.handleDoHChanges(existing)
                                                    } else {
                                                        dohDao.update(existing)
                                                    }
                                                    null
                                                }
                                            } else {
                                                val finalName = epName.ifBlank {
                                                    context.getString(
                                                        R.string.cd_custom_doh_url_name,
                                                        (appConfig.getDohCount() + 1).toString(),
                                                    )
                                                }
                                                val exists = dohDao.getAll().any {
                                                    it.dohName == finalName &&
                                                        it.dohURL == trimmedUrl &&
                                                        it.dohIp == normalizedIp &&
                                                        it.isSecure == secure
                                                }
                                                if (exists) {
                                                    context.getString(R.string.tv_dns_err_exists)
                                                } else {
                                                    val endpoint = DoHEndpoint(
                                                        id = 0,
                                                        dohName = finalName,
                                                        dohURL = trimmedUrl,
                                                        dohIp = normalizedIp,
                                                        dohExplanation = "",
                                                        isSelected = false,
                                                        isCustom = true,
                                                        isSecure = secure,
                                                        modifiedDataTime = 0,
                                                        latency = 0,
                                                    )
                                                    val inserted = appConfig.insertDohEndpoint(endpoint)
                                                        .let { id -> if (id > 0) dohDao.getById(id.toInt()) else null }
                                                    if (inserted == null) {
                                                        context.getString(R.string.tv_dns_err_exists)
                                                    } else {
                                                        inserted.isSelected = true
                                                        appConfig.handleDoHChanges(inserted)
                                                        null
                                                    }
                                                }
                                            }
                                        }
                                        if (outcome == null) {
                                            saved = true
                                        } else {
                                            saveError = outcome
                                        }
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
