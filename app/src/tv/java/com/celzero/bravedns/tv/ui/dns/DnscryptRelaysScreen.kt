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
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.DnsCryptRelayEndpoint
import com.celzero.bravedns.database.DnsCryptRelayEndpointDAO
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.rules.RulesConfirmDialog
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

/**
 * TV port of `DnsCryptRelaysDialog`: lists every stored DNSCrypt
 * relay, toggles selection through `AppConfig.handleDnsrelayChanges`
 * with the same no-resolver guard, and deletes custom relays through
 * `AppConfig.deleteDnscryptRelayEndpoint`.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun DnscryptRelaysScreen(navController: NavController? = null) {
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val relayDao = koinInject<DnsCryptRelayEndpointDAO>()
    val scope = rememberCoroutineScope()

    var reloadKey by remember { mutableIntStateOf(0) }
    var pendingDelete by remember { mutableStateOf<DnsCryptRelayEndpoint?>(null) }
    var relayError by remember { mutableStateOf<String?>(null) }
    var canSelect by remember { mutableStateOf(false) }

    val relays by produceState<List<DnsCryptRelayEndpoint>>(emptyList(), reloadKey) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val all = relayDao.getAll()
                canSelect = appConfig.isDnscryptRelaySelectable()
                all
            }.getOrDefault(emptyList())
        }
    }

    fun toggle(relay: DnsCryptRelayEndpoint) {
        val next = !relay.isSelected
        scope.launch {
            val ok: Boolean = withContext(Dispatchers.IO) {
                if (next && !appConfig.isDnscryptRelaySelectable()) {
                    false
                } else {
                    relay.isSelected = next
                    appConfig.handleDnsrelayChanges(relay)
                    true
                }
            }
            withContext(Dispatchers.Main) {
                if (ok) {
                    relayError = null
                    reloadKey++
                } else {
                    relayError = context.getString(R.string.dns_crypt_relay_error_toast)
                }
            }
        }
    }

    fun delete(relay: DnsCryptRelayEndpoint) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { appConfig.deleteDnscryptRelayEndpoint(relay.id) }.isSuccess
            }
            withContext(Dispatchers.Main) {
                if (ok) {
                    showToast(context, context.getString(R.string.dns_crypt_relay_remove_success))
                }
                reloadKey++
            }
        }
    }

    TvScreenScaffold(
        title = "DNSCrypt relays",
        subtitle = "Route DNSCrypt queries through a relay. Select a resolver first.",
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            relayError?.let {
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
                )
            }
            if (relays.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "No relays stored. Add one from the DNSCrypt tab.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    contentPadding = PaddingValues(bottom = 24.dp, end = 24.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(relays, key = { it.id }) { relay ->
                        RelayRow(
                            relay = relay,
                            onToggle = { toggle(relay) },
                            onDelete = if (relay.isCustom && !relay.isSelected) {
                                { pendingDelete = relay }
                            } else {
                                null
                            },
                        )
                    }
                }
            }
        }
    }

    pendingDelete?.let { relay ->
        RulesConfirmDialog(
            title = stringResource(R.string.dns_crypt_relay_remove_dialog_title),
            message = stringResource(R.string.dns_crypt_relay_remove_dialog_message),
            confirmLabel = stringResource(R.string.lbl_delete),
            onConfirm = {
                pendingDelete = null
                delete(relay)
            },
            onDismiss = { pendingDelete = null },
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RelayRow(
    relay: DnsCryptRelayEndpoint,
    onToggle: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    Surface(
        onClick = onToggle,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (relay.isSelected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            contentColor = if (relay.isSelected) {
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
                    text = relay.dnsCryptRelayName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = relay.dnsCryptRelayURL,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = if (relay.isSelected) {
                    stringResource(R.string.rt_filter_parent_selected)
                } else {
                    stringResource(R.string.lbl_inactive)
                },
                style = MaterialTheme.typography.labelLarge,
            )
            if (onDelete != null) {
                Spacer(Modifier.width(TvSpacing.RowGap))
                SecondaryButton(label = stringResource(R.string.lbl_delete), onClick = onDelete)
            }
        }
    }
}

private fun showToast(context: android.content.Context, msg: String) {
    Utilities.showToastUiCentered(context, msg, Toast.LENGTH_SHORT)
}
