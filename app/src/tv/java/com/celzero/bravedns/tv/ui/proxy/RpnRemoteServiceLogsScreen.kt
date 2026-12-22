/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.celzero.bravedns.tv.ui.proxy

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.RethinkDnsApplication.Companion.DEBUG
import com.celzero.bravedns.database.RemoteServiceLog
import com.celzero.bravedns.database.RemoteServiceLogFormatter
import com.celzero.bravedns.database.RemoteServiceLogRepository
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.tv.ui.common.PillSeverity
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.tv.ui.common.TvStatusDot
import com.celzero.bravedns.tv.ui.common.TvStatusPill
import com.celzero.bravedns.tv.ui.common.collectAsImmutableState
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Constants.Companion.LIVEDATA_PAGE_SIZE
import com.celzero.bravedns.util.Constants.Companion.TIME_FORMAT_1
import com.celzero.bravedns.util.Constants.Companion.TIME_FORMAT_5
import com.celzero.bravedns.util.Protocol
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

private enum class TvRemoteServiceLogFilter(
    val labelRes: Int,
    val onlyActive: Boolean = false,
    val servicePattern: String = "",
) {
    ALL(R.string.lbl_all),
    CONNECTED(R.string.dns_connected, onlyActive = true),
    SOCKS5(R.string.lbl_socks5, servicePattern = "%socks%"),
    HTTP(R.string.lbl_http, servicePattern = "%http%"),
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnRemoteServiceLogsScreen() {
    val context = LocalContext.current
    val repository = koinInject<RemoteServiceLogRepository>()
    val persistentState = koinInject<PersistentState>()
    val scope = rememberCoroutineScope()

    var filter by rememberSaveable { mutableStateOf(TvRemoteServiceLogFilter.ALL) }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedLog by remember { mutableStateOf<RemoteServiceLog?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }

    val activeCountLiveData = remember(repository) { repository.activeCount() }
    val totalCountLiveData = remember(repository) { repository.logsCount() }
    val activeCount by activeCountLiveData.collectAsImmutableState(0)
    val totalCount by totalCountLiveData.collectAsImmutableState(0L)

    var debouncedQuery by remember { mutableStateOf(query.trim()) }
    LaunchedEffect(query) {
        delay(250)
        debouncedQuery = query.trim()
    }

    val pagedFlow = remember(filter, debouncedQuery) {
        Pager(
            config = PagingConfig(
                pageSize = LIVEDATA_PAGE_SIZE,
                enablePlaceholders = false,
            ),
        ) {
            repository.getLogs(
                query = debouncedQuery,
                onlyActive = filter.onlyActive,
                servicePattern = filter.servicePattern,
            )
        }.flow
    }
    val items: LazyPagingItems<RemoteServiceLog> = pagedFlow.collectAsLazyPagingItems()
    val overlayVisible = selectedLog != null || showClearConfirm

    TvScreenScaffold(
        title = stringResource(R.string.rpn_remote_service_logs_screen_title),
        subtitle = stringResource(R.string.rpn_remote_service_logs_subtitle),
        compactHeader = true,
        headerTrailing = if (activeCount > 0) {
            {
                TvStatusPill(
                    text = stringResource(R.string.rpn_remote_service_logs_active_badge, activeCount),
                    active = true,
                    severity = PillSeverity.SUCCESS,
                )
            }
        } else {
            null
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (overlayVisible) {
                        Modifier.focusProperties { canFocus = false }
                    } else {
                        Modifier
                    },
                ),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = {
                        Text(
                            text = stringResource(R.string.rpn_remote_service_logs_search_hint),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Search,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    shape = TvShapes.Small,
                    colors = TvSurfaceStyles.outlinedTextFieldColors(),
                    modifier = Modifier.weight(1f),
                )
                TvButton(
                    text = stringResource(R.string.ada_delete_logs_dialog_title),
                    destructive = true,
                    enabled = totalCount > 0L,
                    onClick = { showClearConfirm = true },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TvRemoteServiceLogFilter.entries.forEach { option ->
                    TvSelectableChip(
                        label = stringResource(option.labelRes),
                        selected = filter == option,
                        onClick = { filter = option },
                    )
                }
            }

            RemoteServiceLogList(
                items = items,
                logsEnabled = persistentState.logsEnabled,
                onRowClick = { selectedLog = it },
            )
        }
    }

    if (showClearConfirm) {
        TvSheetDialog(
            title = stringResource(R.string.rpn_remote_service_logs_clear_title),
            onDismiss = { showClearConfirm = false },
            confirmLabel = stringResource(R.string.lbl_delete),
            onConfirm = {
                showClearConfirm = false
                scope.launch(Dispatchers.IO) {
                    repository.clearAllData()
                }
            },
            dismissLabel = stringResource(R.string.lbl_cancel),
        ) {
            Text(
                text = stringResource(R.string.rpn_remote_service_logs_clear_desc),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    selectedLog?.let { log ->
        val detailText = remember(log) { RemoteServiceLogFormatter.detailText(context, log) }
        TvSheetDialog(
            title = stringResource(R.string.rpn_remote_service_logs_detail_title),
            onDismiss = { selectedLog = null },
            confirmLabel = stringResource(R.string.dns_info_neutral),
            onConfirm = {
                val copied = UIUtils.clipboardCopy(context, detailText, log.connId)
                Utilities.showToastUiCentered(
                    context,
                    context.getString(
                        if (copied) {
                            R.string.copied_clipboard
                        } else {
                            R.string.copy_failed_toast
                        },
                    ),
                    Toast.LENGTH_SHORT,
                )
                selectedLog = null
            },
            dismissLabel = stringResource(R.string.close),
        ) {
            Text(
                text = detailText,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun RemoteServiceLogList(
    items: LazyPagingItems<RemoteServiceLog>,
    logsEnabled: Boolean,
    onRowClick: (RemoteServiceLog) -> Unit,
) {
    val isEmpty = items.loadState.refresh is LoadState.NotLoading && items.itemCount == 0
    if (isEmpty) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.rpn_remote_service_logs_empty),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(
                        if (!logsEnabled) {
                            R.string.rpn_remote_service_logs_disabled_hint
                        } else {
                            R.string.rpn_remote_service_logs_empty_desc
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
    ) {
        items(
            count = items.itemCount,
            key = items.itemKey { it.id },
        ) { index ->
            items[index]?.let { log ->
                RemoteServiceLogRow(log = log, onClick = { onRowClick(log) })
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RemoteServiceLogRow(
    log: RemoteServiceLog,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val serviceLabel = remember(log.serviceType, log.serviceId) {
        RemoteServiceLogFormatter.serviceLabel(context, log)
    }
    val protoLabel = remember(log.protocol, log.network) {
        RemoteServiceLogFormatter.protocolLabel(log)
    }
    val targetLabel = remember(log.targetHost, log.targetPort) {
        RemoteServiceLogFormatter.endpoint(log.targetHost, log.targetPort)
            .ifEmpty { context.getString(R.string.rpn_remote_service_logs_unknown_target) }
    }
    val clientLabel = remember(log.clientIp, log.clientPort) {
        val ep = RemoteServiceLogFormatter.endpoint(log.clientIp, log.clientPort)
            .ifEmpty { context.getString(R.string.rpn_remote_service_logs_unknown_client) }
        context.getString(R.string.rpn_remote_service_logs_client_fmt, ep)
    }
    val timeLabel = remember(log.timeStamp) {
        Utilities.convertLongToTime(log.timeStamp, if (DEBUG) TIME_FORMAT_5 else TIME_FORMAT_1)
    }
    val summaryLabel = remember(log.downloadBytes, log.uploadBytes, log.durationMs, log.isCompleted) {
        RemoteServiceLogFormatter.summary(context, log)
    }

    val isActive = !log.isCompleted
    val statusColor = when {
        log.isBlocked -> TvColors.Error
        isActive -> TvColors.Success
        else -> TvColors.Warning
    }
    val statusText = remember(log.isBlocked, log.isCompleted) {
        RemoteServiceLogFormatter.statusLabel(context, log)
    }

    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
        colors = TvSurfaceStyles.rowColors(),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Medium),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TvStatusDot(color = statusColor)
            Spacer(Modifier.width(14.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .background(TvColors.PrimaryContainer, TvShapes.ExtraSmall)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = serviceLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = TvColors.OnPrimaryContainer,
                        )
                    }
                    Text(
                        text = protoLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (log.proxyId.isNotEmpty()) {
                        Text(
                            text = log.proxyId,
                            style = MaterialTheme.typography.labelMedium,
                            color = TvColors.Secondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Text(
                    text = targetLabel,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = clientLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (log.message.isNotEmpty()) {
                    Text(
                        text = log.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(16.dp))
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = statusColor,
                )
                if (summaryLabel.isNotEmpty()) {
                    Text(
                        text = summaryLabel,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = timeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Preview(widthDp = 960, heightDp = 540, showBackground = true)
@Composable
private fun RpnRemoteServiceLogsScreenPreview() {
    val samples = listOf(
        RemoteServiceLog(
            id = 1,
            connId = "svc-1",
            serviceId = "svcsocks51",
            serviceType = "socks5",
            proxyId = "win-de",
            network = "tcp",
            protocol = Protocol.TCP.protocolType,
            clientIp = "192.168.1.42",
            clientPort = 54321,
            targetHost = "example.com",
            targetPort = 443,
            isBlocked = false,
            timeStamp = 1_700_000_000_000L,
            downloadBytes = 0L,
            uploadBytes = 0L,
            durationMs = 0L,
            message = "",
            isCompleted = false,
        ),
        RemoteServiceLog(
            id = 2,
            connId = "svc-2",
            serviceId = "svchttp1",
            serviceType = "http",
            proxyId = "win",
            network = "tcp",
            protocol = Protocol.TCP.protocolType,
            clientIp = "192.168.1.18",
            clientPort = 49152,
            targetHost = "api.rethinkdns.com",
            targetPort = 443,
            isBlocked = false,
            timeStamp = 1_699_999_940_000L,
            downloadBytes = 24_576L,
            uploadBytes = 3_072L,
            durationMs = 420L,
            message = "eof",
            isCompleted = true,
        ),
    )
    RethinkTvTheme {
        TvScreenScaffold(
            title = stringResource(R.string.rpn_remote_service_logs_screen_title),
            subtitle = stringResource(R.string.rpn_remote_service_logs_subtitle),
            compactHeader = true,
            headerTrailing = {
                TvStatusPill(
                    text = stringResource(R.string.rpn_remote_service_logs_active_badge, 1),
                    active = true,
                    severity = PillSeverity.SUCCESS,
                )
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                samples.forEach { sample ->
                    RemoteServiceLogRow(log = sample, onClick = {})
                }
            }
        }
    }
}
