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

import android.content.Context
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
import com.celzero.bravedns.database.DnsCryptEndpoint
import com.celzero.bravedns.database.DnsCryptEndpointDAO
import com.celzero.bravedns.database.DnsCryptRelayEndpoint
import com.celzero.bravedns.database.DnsCryptRelayEndpointDAO
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import androidx.compose.material3.Text as M3Text

/**
 * Custom DNSCrypt add screen (`dns/dnscrypt/add`).
 *
 * Mirrors the phone's `DnsCryptListFragment` dialog: name + stamp +
 * description with a Server | Relay segmented choice. A server is
 * inserted into `DNSCryptEndpoint` and activated via
 * [AppConfig.handleDnscryptChanges]; a relay only lands in
 * `DNSCryptRelayEndpoint` (relay selection stays out of scope) and
 * is never activated. Activation re-reads the inserted row first —
 * the auto-generated id is not written back onto the entity.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun DnscryptAddScreen(
    navController: NavController? = null,
    endpointId: Int = -1,
    initialRelay: Boolean = false,
) {
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val dnscryptDao = koinInject<DnsCryptEndpointDAO>()
    val relayDao = koinInject<DnsCryptRelayEndpointDAO>()
    val scope = rememberCoroutineScope()

    val defaultRelayName = stringResource(R.string.tv_dns_dnsrelay_default_name)
    val defaultServerName = stringResource(R.string.cd_dns_crypt_name_default)
    var name by remember { mutableStateOf(if (initialRelay) defaultRelayName else defaultServerName) }
    var stamp by remember { mutableStateOf("") }
    var desc by remember { mutableStateOf("") }
    var relayMode by remember { mutableStateOf(initialRelay) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<DnsCryptEndpoint?>(null) }

    LaunchedEffect(endpointId) {
        if (endpointId <= 0) return@LaunchedEffect
        val ep = withContext(Dispatchers.IO) {
            runCatching { dnscryptDao.getEndpointById(endpointId) }.getOrNull()
        }
        if (ep != null) {
            editing = ep
            name = ep.dnsCryptName
            stamp = ep.dnsCryptURL
            desc = ep.dnsCryptExplanation.orEmpty()
            relayMode = false
        }
    }

    TvScreenScaffold(
        title = stringResource(
            if (editing != null) R.string.tv_dns_dnscrypt_edit_title else R.string.cd_dns_crypt_dialog_title,
        ),
        subtitle = stringResource(R.string.tv_dns_dnscrypt_subtitle),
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
                label = stringResource(R.string.cd_dns_crypt_dialog_stamp),
                value = stamp,
                onValueChange = { stamp = it },
                hint = stringResource(R.string.tv_dns_dnscrypt_stamp_hint),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next,
                ),
                allowPaste = true,
            )
            FormField(
                label = stringResource(R.string.cd_dns_crypt_dialog_desc),
                value = desc,
                onValueChange = { desc = it },
                hint = stringResource(R.string.tv_dns_dnscrypt_desc_hint),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            )
            SegmentedChoice(
                label = stringResource(R.string.fapps_filter_filter_heading),
                options = listOf(
                    stringResource(R.string.socks5_server_title),
                    stringResource(R.string.cd_dns_crypt_relay_heading),
                ),
                selectedIndex = if (relayMode) 1 else 0,
                onSelect = { index ->
                    val nextRelay = index == 1
                    if (editing == null && nextRelay != relayMode) {
                        relayMode = nextRelay
                        name = defaultDnsCryptName(context, name, nextRelay)
                    }
                },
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
                            editing != null || relayMode -> R.string.lbl_save
                            else -> R.string.proxy_editor_save_activate
                        },
                    ),
                    enabled = !saving && stamp.isNotBlank(),
                    onClick = {
                        val trimmedStamp = stamp.trim()
                        if (!trimmedStamp.startsWith("sdns://") || trimmedStamp.length <= 7) {
                            saveError = context.getString(R.string.tv_dns_dnscrypt_err_stamp)
                            return@PrimaryButton
                        }
                        saving = true
                        saveError = null
                        val asRelay = relayMode
                        val epName = name.trim()
                        val epDesc = desc.trim()
                        scope.launch {
                            var saved = false
                            try {
                                val err = withContext(Dispatchers.IO) {
                                    val existing = editing
                                    if (existing != null && !asRelay) {
                                        val finalName = epName.ifBlank { existing.dnsCryptName }
                                        val exists = dnscryptDao.getAll().any {
                                            it.id != existing.id &&
                                                it.dnsCryptName == finalName &&
                                                it.dnsCryptURL == trimmedStamp
                                        }
                                        if (exists) {
                                            context.getString(R.string.tv_dns_err_exists)
                                        } else {
                                            existing.dnsCryptName = finalName
                                            existing.dnsCryptURL = trimmedStamp
                                            existing.dnsCryptExplanation = epDesc
                                            if (existing.isSelected && appConfig.getDnsType() == AppConfig.DnsType.DNSCRYPT) {
                                                appConfig.handleDnscryptChanges(existing)
                                            } else {
                                                dnscryptDao.update(existing)
                                            }
                                            null
                                        }
                                    } else {
                                        persistDnsCrypt(
                                            context,
                                            appConfig,
                                            dnscryptDao,
                                            relayDao,
                                            asRelay,
                                            epName,
                                            trimmedStamp,
                                            epDesc,
                                        )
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

// Keep the mode's default label unless the user typed their own name.
private fun defaultDnsCryptName(context: Context, current: String, relay: Boolean): String {
    val defaultServer = context.getString(R.string.cd_dns_crypt_name_default)
    val defaultRelay = context.getString(R.string.tv_dns_dnsrelay_default_name)
    if (current.isNotBlank() && current != defaultServer && current != defaultRelay) return current
    return if (relay) defaultRelay else defaultServer
}

private suspend fun persistDnsCrypt(
    context: Context,
    appConfig: AppConfig,
    dnscryptDao: DnsCryptEndpointDAO,
    relayDao: DnsCryptRelayEndpointDAO,
    asRelay: Boolean,
    rawName: String,
    stamp: String,
    desc: String,
): String? {
    val finalName = rawName.ifBlank {
        context.getString(
            if (asRelay) R.string.tv_dns_dnsrelay_default_name else R.string.cd_dns_crypt_name_default,
        )
    }
    if (asRelay) {
        val duplicateRelay = relayDao.getAll().any {
            it.dnsCryptRelayName == finalName && it.dnsCryptRelayURL == stamp
        }
        if (duplicateRelay) return context.getString(R.string.tv_dns_err_relay_exists)
        val relay = DnsCryptRelayEndpoint(
            id = 0,
            dnsCryptRelayName = finalName,
            dnsCryptRelayURL = stamp,
            dnsCryptRelayExplanation = desc,
            isSelected = false,
            isCustom = true,
            modifiedDataTime = 0,
            latency = 0,
        )
        appConfig.insertDnscryptRelayEndpoint(relay)
        return null
    }
    val duplicate = dnscryptDao.getAll().any {
        it.dnsCryptName == finalName && it.dnsCryptURL == stamp
    }
    if (duplicate) return context.getString(R.string.tv_dns_err_exists)
    val server = DnsCryptEndpoint(
        id = 0,
        dnsCryptName = finalName,
        dnsCryptURL = stamp,
        dnsCryptExplanation = desc,
        isSelected = false,
        isCustom = true,
        modifiedDataTime = 0,
        latency = 0,
    )
    val inserted = dnscryptDao.getEndpointById(appConfig.insertDnscryptEndpoint(server).toInt())
        ?: return context.getString(R.string.tv_dns_err_save_failed)
    inserted.isSelected = true
    appConfig.handleDnscryptChanges(inserted)
    return null
}
