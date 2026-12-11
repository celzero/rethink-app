/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.rpn

import android.content.Context
import android.widget.Toast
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.rpnproxy.RpnProxyManager.AUTO_SERVER_ID
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

/** Debug builds may exclude all but one; release keeps five available. */
private val MIN_AVAILABLE: Int = if (com.celzero.bravedns.RethinkDnsApplication.DEBUG) 1 else 5

private data class CountryItem(
    val cc: String,
    val countryName: String,
    val flagEmoji: String,
    val isExcluded: Boolean,
)

/**
 * TV port of `AutoExcludeCountriesBottomSheet`: pick the countries AUTO
 * server selection should avoid, with the same minimum-available rule
 * and the same `rpnAutoExcludedCcs` persistence. Nothing is written
 * until Done (matching the phone sheet); dismissing via BACK discards.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnExcludeCountriesScreen(navController: NavController?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val persistentState = koinInject<PersistentState>()

    var reloadKey by remember { mutableIntStateOf(0) }
    var listLoaded by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf(false) }
    var localItems by remember { mutableStateOf<List<CountryItem>?>(null) }

    val loadedResult by produceState<Result<List<CountryItem>>?>(null, reloadKey) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val servers = RpnProxyManager.getWinServers()
                val excluded = persistentState.rpnAutoExcludedCcs
                    .split(',').filter { it.isNotBlank() }.toSet()
                servers
                    .filter { !it.id.equals(AUTO_SERVER_ID, true) && it.isActive }
                    .distinctBy { it.cc }
                    .sortedBy { it.countryName.lowercase() }
                    .map {
                        CountryItem(
                            cc = it.cc,
                            countryName = it.countryName,
                            flagEmoji = it.flagEmoji,
                            isExcluded = it.cc in excluded,
                        )
                    }
            }
        }
        value = result
    }
    // Seed the editable mirror on Main when the loader finishes; later edits are local.
    LaunchedEffect(loadedResult) {
        val res = loadedResult ?: return@LaunchedEffect
        res.onSuccess { items ->
            loadError = false
            listLoaded = true
            if (localItems == null) localItems = items
        }.onFailure {
            loadError = true
            listLoaded = false
        }
    }

    fun onToggle(item: CountryItem) {
        val current = localItems ?: return
        val currentlyExcluded = current.count { it.isExcluded }
        val maxAllowed = current.size - MIN_AVAILABLE
        if (!item.isExcluded && (maxAllowed <= 0 || currentlyExcluded >= maxAllowed)) {
            tvToast(context, context.getString(R.string.auto_exclude_cc_limit_reached, MIN_AVAILABLE))
            return
        }
        localItems = current.map {
            if (it.cc == item.cc) it.copy(isExcluded = !it.isExcluded) else it
        }
    }

    fun onDone() {
        if (!listLoaded || localItems.isNullOrEmpty() || loadError) return
        scope.launch {
            withContext(Dispatchers.IO) {
                persistentState.rpnAutoExcludedCcs = localItems.orEmpty()
                    .filter { it.isExcluded }
                    .joinToString(",") { it.cc }
                runCatching { VpnController.onRpnOptsChange() }
            }
            navController?.popBackStack()
        }
    }

    TvScreenScaffold(
        title = stringResource(R.string.auto_exclude_cc_title),
        subtitle = stringResource(R.string.auto_exclude_cc_subtitle),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Text(
                text = stringResource(R.string.auto_exclude_cc_min_info, MIN_AVAILABLE),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(TvSpacing.CardGap))

            when {
                loadError -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
                        ) {
                            Text(stringResource(R.string.blocklist_update_check_failure))
                            TvButton(
                                text = stringResource(R.string.retry),
                                onClick = {
                                    loadError = false
                                    listLoaded = false
                                    localItems = null
                                    reloadKey++
                                },
                            )
                        }
                    }
                }
                localItems == null && !listLoaded -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(stringResource(R.string.auto_exclude_cc_loading))
                    }
                }
                localItems?.isEmpty() == true -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(stringResource(R.string.auto_exclude_cc_no_servers))
                    }
                }
                else -> {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                        contentPadding = PaddingValues(bottom = 32.dp, end = 24.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f),
                    ) {
                        items(localItems.orEmpty(), key = { it.cc }) { item ->
                            CountryRowItem(item = item, onToggle = { onToggle(item) })
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                TvButton(
                    text = stringResource(R.string.lbl_save),
                    enabled = listLoaded && !localItems.isNullOrEmpty() && !loadError,
                    onClick = { onDone() },
                )
                TvButton(
                    text = stringResource(R.string.lbl_cancel),
                    onClick = { navController?.popBackStack() },
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CountryRowItem(item: CountryItem, onToggle: () -> Unit) {
    Surface(
        onClick = onToggle,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.selectableRowColors(selected = item.isExcluded),
        border = TvSurfaceStyles.interactiveBorder(),
        modifier = Modifier
            .fillMaxWidth()
            .height(72.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = TvSpacing.ContentHorizontal),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = item.flagEmoji, style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.width(TvSpacing.IconTextGap))
            Text(
                text = item.countryName,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = if (item.isExcluded) {
                    stringResource(R.string.fapps_firewall_filter_excluded)
                } else {
                    stringResource(R.string.tv_wg_inc_filter_included)
                },
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx, msg, Toast.LENGTH_LONG)
}
