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
import com.celzero.bravedns.database.ODoHEndpoint
import com.celzero.bravedns.database.ODoHEndpointDAO
import com.celzero.bravedns.database.ODoHEndpointRepository
import com.celzero.bravedns.util.Constants.Companion.INIT_TIME_MS
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import androidx.compose.material3.Text as M3Text

/**
 * Custom ODoH endpoint add / edit screen (`dns/odoh/add`, edit via
 * `dns/odoh/add?id={id}`).
 *
 * Phone parity (`ODoHListFragment`): the resolver URL is validated
 * with `checkUrl` (https, host, path, no query/fragment), the proxy is
 * optional, a blank name falls back to the resolver URL, and saving
 * rejects duplicates. Edit mode reuses the same screen: fields are
 * pre-filled and saving updates the row (the duplicate check excludes
 * itself); an active endpoint is refreshed through [AppConfig.handleODoHChanges].
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun OdohAddScreen(navController: NavController? = null, endpointId: Int = -1) {
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val repository = koinInject<ODoHEndpointRepository>()
    val odohDao = koinInject<ODoHEndpointDAO>()
    val scope = rememberCoroutineScope()

    var editing by remember { mutableStateOf<ODoHEndpoint?>(null) }
    var name by remember { mutableStateOf("") }
    var proxy by remember { mutableStateOf("") }
    var resolver by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(endpointId) {
        if (endpointId <= 0) return@LaunchedEffect
        val ep = withContext(Dispatchers.IO) {
            runCatching { odohDao.getAllAsList().firstOrNull { it.id == endpointId } }.getOrNull()
        }
        if (ep != null) {
            editing = ep
            name = ep.name
            proxy = ep.proxy
            resolver = ep.resolver
        }
    }

    TvScreenScaffold(
        title = stringResource(if (editing != null) R.string.tv_dns_odoh_edit_title else R.string.tv_dns_odoh_add_title),
        subtitle = stringResource(R.string.tv_dns_odoh_subtitle),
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
                label = stringResource(R.string.tv_dns_odoh_proxy_label),
                value = proxy,
                onValueChange = { proxy = it },
                hint = stringResource(R.string.tv_dns_odoh_proxy_hint),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next,
                ),
                allowPaste = true,
            )
            FormField(
                label = stringResource(R.string.cd_doh_dialog_resolver_url),
                value = resolver,
                onValueChange = { resolver = it },
                hint = stringResource(R.string.tv_dns_odoh_resolver_hint),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Done,
                ),
                allowPaste = true,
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
                    enabled = !saving && resolver.isNotBlank(),
                    onClick = {
                        val epProxy = proxy.trim()
                        val epResolver = resolver.trim()
                        val epName = name.trim().ifBlank { epResolver }
                        when {
                            !isValidHttpsDnsUrl(epResolver) -> {
                                saveError = context.getString(R.string.tv_dns_odoh_err_resolver)
                            }
                            epProxy.isNotBlank() && !isValidHttpsDnsUrl(epProxy) -> {
                                saveError = context.getString(R.string.tv_dns_odoh_err_proxy)
                            }
                            else -> {
                                saving = true
                                saveError = null
                                scope.launch {
                                    var saved = false
                                    try {
                                        val err = withContext(Dispatchers.IO) {
                                            val existing = editing
                                            if (existing != null) {
                                                val duplicate = odohDao.getAllAsList().any {
                                                    it.id != existing.id && it.name == epName &&
                                                        it.proxy == epProxy && it.resolver == epResolver
                                                }
                                                if (duplicate) {
                                                    context.getString(R.string.tv_dns_err_exists)
                                                } else {
                                                    existing.name = epName
                                                    existing.proxy = epProxy
                                                    existing.resolver = epResolver
                                                    if (existing.isSelected && appConfig.getDnsType() == AppConfig.DnsType.ODOH) {
                                                        appConfig.handleODoHChanges(existing)
                                                    } else {
                                                        odohDao.update(existing)
                                                    }
                                                    null
                                                }
                                            } else {
                                                val endpoint = ODoHEndpoint(
                                                    id = 0,
                                                    name = epName,
                                                    proxy = epProxy,
                                                    resolver = epResolver,
                                                    proxyIps = "",
                                                    desc = null,
                                                    isSelected = false,
                                                    isCustom = true,
                                                    modifiedDataTime = INIT_TIME_MS,
                                                    latency = 0,
                                                )
                                                val duplicate = odohDao.getAllAsList().any {
                                                    it.name == epName && it.proxy == epProxy &&
                                                        it.resolver == epResolver
                                                }
                                                if (duplicate) {
                                                    context.getString(R.string.tv_dns_err_exists)
                                                } else {
                                                    repository.insertAsync(endpoint)
                                                    val inserted = odohDao.getAllAsList().firstOrNull {
                                                        it.name == epName && it.proxy == epProxy &&
                                                            it.resolver == epResolver
                                                    }
                                                    if (inserted != null) {
                                                        inserted.isSelected = true
                                                        appConfig.handleODoHChanges(inserted)
                                                        null
                                                    } else {
                                                        context.getString(R.string.tv_dns_err_save_failed)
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
