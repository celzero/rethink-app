/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.TvChipRow
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.util.ResourceRecordTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

/**
 * TV port of `DnsRecordTypesBottomSheet`: Auto mode allows every
 * record type; Manual mode lets the user allow-list individual DNS
 * resource record types, written through
 * [PersistentState.setAllowedDnsRecordTypes].
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun DnsRecordTypesScreen() {
    val persistentState = koinInject<PersistentState>()
    val scope = rememberCoroutineScope()

    var autoMode by remember { mutableStateOf(persistentState.dnsRecordTypesAutoMode) }
    var selected by remember { mutableStateOf(persistentState.getAllowedDnsRecordTypes()) }

    TvScreenScaffold(
        title = stringResource(R.string.cd_allowed_dns_record_types_heading),
        subtitle = stringResource(R.string.cd_allowed_dns_record_types_desc),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SettingSectionHeader(stringResource(R.string.tv_dns_records_mode))
            val autoLabel = stringResource(R.string.settings_ip_text_ipv46)
            val manualLabel = stringResource(R.string.lbl_manual)
            TvChipRow(
                options = listOf(false, true),
                selected = autoMode,
                label = { if (it) autoLabel else manualLabel },
                onSelect = { next ->
                    autoMode = next
                    scope.launch {
                        val refreshed = withContext(Dispatchers.IO) {
                            persistentState.dnsRecordTypesAutoMode = next
                            persistentState.getAllowedDnsRecordTypes()
                        }
                        selected = refreshed
                    }
                },
            )
            Text(
                text = if (autoMode) {
                    stringResource(R.string.dns_record_types_auto_mode_status)
                } else {
                    stringResource(R.string.cd_allowed_dns_record_types_desc)
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )

            SettingSectionHeader(stringResource(R.string.tv_dns_records_header))
            ResourceRecordTypes.entries
                .filter { it != ResourceRecordTypes.UNKNOWN }
                .sortedBy { it.name }
                .forEach { type ->
                    key(type.name) {
                        SettingToggleRow(
                            title = type.name,
                            description = type.desc,
                            checked = type.name in selected,
                            enabled = !autoMode,
                            onCheckedChange = { on ->
                                val nextSelected = if (on) selected + type.name else selected - type.name
                                selected = nextSelected
                                scope.launch(Dispatchers.IO) {
                                    persistentState.setAllowedDnsRecordTypes(nextSelected)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
        }
    }
}
