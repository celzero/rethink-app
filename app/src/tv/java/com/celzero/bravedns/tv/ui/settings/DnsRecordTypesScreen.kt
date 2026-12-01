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
        title = "Allowed DNS record types",
        subtitle = stringResource(R.string.cd_allowed_dns_record_types_desc),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SettingSectionHeader("Mode")
            TvChipRow(
                options = listOf(false, true),
                selected = autoMode,
                label = { if (it) "Auto" else "Manual" },
                onSelect = { next ->
                    autoMode = next
                    scope.launch(Dispatchers.IO) { persistentState.dnsRecordTypesAutoMode = next }
                },
            )
            Text(
                text = if (autoMode) {
                    stringResource(R.string.dns_record_types_auto_mode_status)
                } else {
                    "Choose which DNS resource record types to allow."
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )

            SettingSectionHeader("Record types")
            ResourceRecordTypes.entries
                .filter { it != ResourceRecordTypes.UNKNOWN }
                .sortedWith(compareByDescending<ResourceRecordTypes> { it.name in selected }.thenBy { it.name })
                .forEach { type ->
                    SettingToggleRow(
                        title = type.name,
                        description = type.desc,
                        checked = type.name in selected,
                        enabled = !autoMode,
                        onCheckedChange = { on ->
                            selected = if (on) selected + type.name else selected - type.name
                            scope.launch(Dispatchers.IO) {
                                persistentState.setAllowedDnsRecordTypes(selected)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
        }
    }
}
