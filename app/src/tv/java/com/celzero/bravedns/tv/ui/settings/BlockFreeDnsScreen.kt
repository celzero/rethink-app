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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.data.BlockFreeDnsItem
import com.celzero.bravedns.data.BlockFreeDnsType
import com.celzero.bravedns.database.DoHEndpointDAO
import com.celzero.bravedns.database.DoTEndpointDAO
import com.celzero.bravedns.database.DnsCryptEndpointDAO
import com.celzero.bravedns.database.DnsProxyEndpointDAO
import com.celzero.bravedns.database.ODoHEndpointDAO
import com.celzero.bravedns.database.RethinkDnsEndpointDao
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun BlockFreeDnsScreen() {
    val rethinkDao = koinInject<RethinkDnsEndpointDao>()
    val dohDao = koinInject<DoHEndpointDAO>()
    val dotDao = koinInject<DoTEndpointDAO>()
    val dnsCryptDao = koinInject<DnsCryptEndpointDAO>()
    val odohDao = koinInject<ODoHEndpointDAO>()
    val dnsProxyDao = koinInject<DnsProxyEndpointDAO>()
    val persistentState = koinInject<PersistentState>()
    val scope = rememberCoroutineScope()
    var filter by remember { mutableStateOf<BlockFreeDnsType?>(null) }
    var reloadKey by remember { mutableStateOf(0) }

    val items by produceState<List<BlockFreeDnsItem>>(emptyList(), reloadKey) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val set = LinkedHashSet<BlockFreeDnsItem>()
                Constants.DEFAULT_DNS_LIST.forEach { def ->
                    val type = when (def.type.uppercase()) {
                        "RETHINK" -> BlockFreeDnsType.RETHINK
                        "DOH" -> BlockFreeDnsType.DOH
                        "DOT" -> BlockFreeDnsType.DOT
                        "DNSCRYPT" -> BlockFreeDnsType.DNSCRYPT
                        "ODOH" -> BlockFreeDnsType.ODOH
                        "DNS_PROXY" -> BlockFreeDnsType.DNS_PROXY
                        "SYSTEM", "NONE" -> BlockFreeDnsType.SYSTEM
                        else -> null
                    } ?: return@forEach
                    set.add(BlockFreeDnsItem(BlockFreeDnsType.buildKey(type, def.url), type, def.name, def.url))
                }
                rethinkDao.getAllForBlockFree().forEach { ep ->
                    set.add(
                        BlockFreeDnsItem(
                            BlockFreeDnsType.buildKey(BlockFreeDnsType.RETHINK, ep.url),
                            BlockFreeDnsType.RETHINK, ep.name, ep.url,
                        ),
                    )
                }
                dohDao.getAll().forEach { ep ->
                    set.add(
                        BlockFreeDnsItem(
                            BlockFreeDnsType.buildKey(BlockFreeDnsType.DOH, ep.dohURL),
                            BlockFreeDnsType.DOH, ep.dohName, ep.dohURL,
                        ),
                    )
                }
                dotDao.getAll().forEach { ep ->
                    set.add(
                        BlockFreeDnsItem(
                            BlockFreeDnsType.buildKey(BlockFreeDnsType.DOT, ep.url),
                            BlockFreeDnsType.DOT, ep.name, ep.url,
                        ),
                    )
                }
                dnsCryptDao.getAll().forEach { ep ->
                    set.add(
                        BlockFreeDnsItem(
                            BlockFreeDnsType.buildKey(BlockFreeDnsType.DNSCRYPT, ep.dnsCryptURL),
                            BlockFreeDnsType.DNSCRYPT, ep.dnsCryptName, ep.dnsCryptURL,
                        ),
                    )
                }
                odohDao.getAll().forEach { ep ->
                    set.add(
                        BlockFreeDnsItem(
                            key = odohCatalogKey(ep.proxy, ep.resolver),
                            type = BlockFreeDnsType.ODOH,
                            name = ep.name,
                            url = ep.resolver,
                            legacyKeys = setOf(BlockFreeDnsType.legacyOdohKey(ep.proxy)),
                        ),
                    )
                }
                dnsProxyDao.getAll().forEach { ep ->
                    val identifier = "${ep.proxyIP}:${ep.proxyPort}"
                    set.add(
                        BlockFreeDnsItem(
                            BlockFreeDnsType.buildKey(BlockFreeDnsType.DNS_PROXY, identifier),
                            BlockFreeDnsType.DNS_PROXY, ep.proxyName, identifier,
                        ),
                    )
                }
                set.distinctBy { it.key }
            }.getOrDefault(emptyList())
        }
    }

    val selectedKey = persistentState.blockFreeDns
    val visible = items.filter { filter == null || it.type == filter }
    val typesPresent = items.map { it.type }.distinct()

    TvScreenScaffold(
        title = "Block-free DNS",
        subtitle = "Pick the endpoint used when DNS is bypassed.",
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                modifier = Modifier.padding(bottom = TvSpacing.CardGap),
            ) {
                TvSelectableChip(
                    label = "All",
                    selected = filter == null,
                    onClick = { filter = null },
                )
                typesPresent.forEach { type ->
                    TvSelectableChip(
                        label = type.label,
                        selected = filter == type,
                        onClick = { filter = if (filter == type) null else type },
                    )
                }
            }

            if (visible.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "No endpoints found.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    contentPadding = PaddingValues(bottom = 24.dp, end = 24.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(visible, key = { it.key }) { item ->
                        BlockFreeRow(
                            item = item,
                            selected = item.matchesSelection(selectedKey),
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    persistentState.blockFreeDns = item.key
                                    withContext(Dispatchers.Main) { reloadKey++ }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

internal fun odohCatalogKey(proxy: String, resolver: String): String =
    BlockFreeDnsType.odohKey(proxy, resolver)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun BlockFreeRow(item: BlockFreeDnsItem, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            contentColor = if (selected) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            focusedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            focusedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            pressedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            pressedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = TvSpacing.ContentHorizontal,
                vertical = 14.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name.ifBlank { item.url },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.url.isNotBlank()) {
                    Text(
                        text = item.url,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                text = item.type.label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (selected) {
                Spacer(Modifier.width(TvSpacing.RowGap))
                Text(
                    text = stringResource(R.string.rt_filter_parent_selected),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}
