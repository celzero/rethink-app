/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.logs

import android.content.Context
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.navigation.NavController
import androidx.paging.LoadState
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import com.celzero.bravedns.tv.ui.common.Surface
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.R
import com.celzero.bravedns.database.AppInfo
import com.celzero.bravedns.database.ConnectionTracker
import com.celzero.bravedns.database.ConnectionTrackerDAO
import com.celzero.bravedns.database.DnsLog
import com.celzero.bravedns.database.DnsLogDAO
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvTabRow
import com.celzero.bravedns.tv.ui.common.rememberAsImmutableState
import com.celzero.bravedns.tv.ui.nav.TvDestination
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val ALL_APPS_UID = -1

internal fun normalizeLogSearchQuery(raw: String): String =
    raw.trim().removePrefix("RPN:").removePrefix("W:").trim()

private enum class LogTab(@androidx.annotation.StringRes val labelRes: Int) {
    CONNECTIONS(R.string.rpn_stats_connections),
    DNS(R.string.tv_logs_tab_dns),
}

private data class LogAppFilter(
    val uid: Int,
    val appName: String,
)

private fun AppInfo.toLogAppFilter(context: Context): LogAppFilter {
    val label = appName.ifBlank { packageName }.ifBlank { context.getString(R.string.app_id_uid_only, uid) }
    return LogAppFilter(uid = uid, appName = label)
}

/** Everything the rule sheet needs, captured at row-click time. */
private data class RuleSheetEntry(
    val title: String,
    val appName: String,
    val uid: Int,
    val domain: String?,
    val ip: String?,
    val port: Int,
)

private fun buildRuleSheetEntry(context: Context, c: ConnectionTracker): RuleSheetEntry {
    val domain = c.dnsQuery?.takeIf { it.isNotBlank() }
    val ip = c.ipAddress.takeIf { it.isNotBlank() }
    val fallbackUid = context.getString(R.string.app_id_uid_only, c.uid)
    return RuleSheetEntry(
        title = domain ?: ip ?: fallbackUid,
        appName = c.appName.ifBlank { fallbackUid },
        uid = c.uid,
        domain = domain,
        ip = ip,
        port = c.port,
    )
}

private fun buildRuleSheetEntry(context: Context, d: DnsLog): RuleSheetEntry {
    val domain = d.queryStr.takeIf { it.isNotBlank() }
    val ip = d.responseIps.split(",").firstOrNull { it.isNotBlank() }?.trim()
    return RuleSheetEntry(
        title = domain ?: ip ?: context.getString(R.string.tv_logs_empty_query),
        appName = d.appName.ifBlank { context.getString(R.string.app_id_uid_only, d.uid) },
        uid = d.uid,
        domain = domain,
        ip = ip,
        port = 0,
    )
}

/**
 * Logs destination — connection-level diagnostics.
 *
 * Powered by androidx.paging:paging-compose, which lets us hand the
 * existing upstream `PagingSource` from `ConnectionTrackerDAO` and
 * `DnsLogDAO` straight into Compose without recreating any of the
 * paging pipeline. Each row is focus-able as its own TV-material
 * surface, so D-pad navigation walks the list naturally.
 *
 * Two tabs:
 *
 *  * **Connections** — every TCP / UDP connection Rethink has seen,
 *    most-recent first (DAO orders DESC and caps at MAX_LOGS).
 *  * **DNS queries** — every DNS lookup Rethink resolved, with
 *    latency and resolver IP.
 *
 * An All/Blocked chip filter applies to whichever tab is active.
 * Search text and per-app filtering are lifted into this top-level
 * screen state so switching tabs preserves the current filter context.
 * Selecting a row opens a rule sheet to block/trust the row's
 * domain or IP.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun LogsScreen(
    initialQuery: String? = null,
    navController: NavController? = null,
) {
    val context = LocalContext.current
    var activeTab by rememberSaveable { mutableStateOf(LogTab.CONNECTIONS) }
    var query by rememberSaveable { mutableStateOf(normalizeLogSearchQuery(initialQuery.orEmpty())) }
    var selectedUid by rememberSaveable { mutableStateOf(ALL_APPS_UID) }
    LaunchedEffect(initialQuery) {
        val normalized = normalizeLogSearchQuery(initialQuery.orEmpty())
        if (normalized.isNotEmpty() && query != normalized) {
            query = normalized
        }
    }
    var blockedOnly by rememberSaveable { mutableStateOf(false) }
    var showAppPicker by rememberSaveable { mutableStateOf(false) }
    var sheetEntry by remember { mutableStateOf<RuleSheetEntry?>(null) }

    val allAppsLabel = stringResource(R.string.socks5_all_apps_label)
    val appFilters by rememberAsImmutableState(
        liveData = FirewallManager.getApplistObserver(),
        initial = listOf(LogAppFilter(uid = ALL_APPS_UID, appName = allAppsLabel)),
    ) { apps ->
        buildList {
            add(LogAppFilter(uid = ALL_APPS_UID, appName = allAppsLabel))
            val deduped = linkedMapOf<Int, LogAppFilter>()
            apps.orEmpty().forEach { app ->
                val option = app.toLogAppFilter(context)
                val existing = deduped[option.uid]
                if (existing == null || option.appName.lowercase(Locale.ROOT) < existing.appName.lowercase(Locale.ROOT)) {
                    deduped[option.uid] = option
                }
            }
            addAll(deduped.values.sortedBy { it.appName.lowercase(Locale.ROOT) })
        }
    }

    val selectedAppName = appFilters.firstOrNull { it.uid == selectedUid }?.appName
        ?: if (selectedUid == ALL_APPS_UID) allAppsLabel else stringResource(R.string.app_id_uid_only, selectedUid)

    val overlayVisible = showAppPicker || sheetEntry != null

    TvScreenScaffold(
        title = stringResource(R.string.bsct_meta_activity),
        subtitle = stringResource(R.string.tv_logs_subtitle),
        headerTrailing = if (navController != null) {
            {
                ActivityPaneSwitch(
                    selected = ActivityPane.LOGS,
                    onSelect = { pane ->
                        if (pane == ActivityPane.STATS) {
                            navController.navigate(TvDestination.Stats.route) {
                                popUpTo(TvDestination.Logs.route) {
                                    inclusive = true
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
                        }
                    },
                )
            }
        } else {
            null
        },
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    // trap D-pad focus away from the list while an overlay is up
                    .then(
                        if (overlayVisible) Modifier.focusProperties { canFocus = false }
                        else Modifier
                    ),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
            ) {
                SearchControls(
                    query = query,
                    blockedOnly = blockedOnly,
                    selectedAppName = selectedAppName,
                    onQueryChange = { query = it },
                    onBlockedOnlyChange = { blockedOnly = it },
                    onOpenAppPicker = { showAppPicker = true },
                )
                LogTabs(active = activeTab, onSelect = { activeTab = it })

                when (activeTab) {
                    LogTab.CONNECTIONS -> ConnectionsList(
                        blockedOnly = blockedOnly,
                        query = query,
                        selectedUid = selectedUid,
                        onRowClick = { sheetEntry = buildRuleSheetEntry(context, it) },
                    )
                    LogTab.DNS -> DnsList(
                        blockedOnly = blockedOnly,
                        query = query,
                        selectedUid = selectedUid,
                        onRowClick = { sheetEntry = buildRuleSheetEntry(context, it) },
                    )
                }
            }

            if (showAppPicker) {
                AppFilterPicker(
                    options = appFilters,
                    selectedUid = selectedUid,
                    onSelect = {
                        selectedUid = it
                        showAppPicker = false
                    },
                    onDismiss = { showAppPicker = false },
                )
            }

            sheetEntry?.let { entry ->
                LogRuleSheet(
                    entry = entry,
                    onDismiss = { sheetEntry = null },
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SearchControls(
    query: String,
    blockedOnly: Boolean,
    selectedAppName: String,
    onQueryChange: (String) -> Unit,
    onBlockedOnlyChange: (Boolean) -> Unit,
    onOpenAppPicker: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SearchField(
            query = query,
            onQueryChange = onQueryChange,
            modifier = Modifier.weight(1f),
        )
        TvSelectableChip(
            label = stringResource(R.string.lbl_all),
            selected = !blockedOnly,
            onClick = { onBlockedOnlyChange(false) },
        )
        TvSelectableChip(
            label = stringResource(R.string.lbl_blocked),
            selected = blockedOnly,
            onClick = { onBlockedOnlyChange(true) },
        )
        Surface(
            onClick = onOpenAppPicker,
            shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
            colors = TvSurfaceStyles.rowColors(),
            border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Medium),
            modifier = Modifier.width(260.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(
                    text = stringResource(R.string.tv_logs_app_filter),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = selectedAppName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var hasFocus by remember { mutableStateOf(false) }
    val containerColor by animateColorAsState(
        targetValue = if (hasFocus) TvColors.SurfaceFocused else TvColors.SurfaceContainerLow,
        animationSpec = TvMotion.quick(),
        label = "logSearchContainer",
    )
    val borderColor by animateColorAsState(
        targetValue = if (hasFocus) TvColors.FocusRing else TvColors.BorderVariant,
        animationSpec = TvMotion.quick(),
        label = "logSearchBorder",
    )
    Box(
        modifier = modifier
            .clip(TvShapes.Small)
            .background(containerColor, TvShapes.Small)
            .border(if (hasFocus) 2.dp else 1.dp, borderColor, TvShapes.Small),
    ) {
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            textStyle = MaterialTheme.typography.bodyLarge.copy(
                color = MaterialTheme.colorScheme.onSurface,
            ),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 54.dp)
                .onFocusChanged { hasFocus = it.isFocused }
                .padding(horizontal = 18.dp, vertical = 14.dp),
            decorationBox = { innerTextField ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        tint = if (hasFocus) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Box(modifier = Modifier.weight(1f)) {
                        if (query.isBlank()) {
                            Text(
                                text = stringResource(R.string.tv_logs_search_hint),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        innerTextField()
                    }
                }
            },
        )
    }
}

/**
 * Shared overlay chrome: scrim + centered card over the log list.
 * Callers place their own header/list inside [content]. D-pad focus
 * stays inside because the background column is made unfocusable via
 * focusProperties while any overlay is visible.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun OverlayBackdrop(
    onDismiss: () -> Unit,
    cardWidthFraction: Float = 0.62f,
    cardHeightFraction: Float? = 0.8f,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(TvColors.Scrim.copy(alpha = 0.76f))
                .padding(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            androidx.tv.material3.Surface(
                shape = TvShapes.ExtraLarge,
                colors = SurfaceDefaults.colors(
                    containerColor = TvColors.SurfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
                border = TvSurfaceStyles.cardBorder(TvShapes.ExtraLarge),
                modifier = Modifier
                    .fillMaxWidth(cardWidthFraction)
                    .then(
                        if (cardHeightFraction != null) Modifier.fillMaxHeight(cardHeightFraction)
                        else Modifier.heightIn(max = 720.dp)
                    ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        // unconstrained card scrolls; the fixed-height one fills
                        .then(
                            if (cardHeightFraction != null) Modifier.fillMaxSize()
                            else Modifier.verticalScroll(rememberScrollState())
                        )
                        .padding(24.dp),
                    content = content,
                )
            }
        }
    }
}

internal enum class ActivityPane(val labelRes: Int) {
    LOGS(R.string.tour_step_logs_title),
    STATS(R.string.title_statistics),
}

@Composable
internal fun ActivityPaneSwitch(
    selected: ActivityPane,
    onSelect: (ActivityPane) -> Unit,
) {
    val logsLabel = stringResource(ActivityPane.LOGS.labelRes)
    val statsLabel = stringResource(ActivityPane.STATS.labelRes)
    TvTabRow(
        tabs = ActivityPane.entries,
        selected = selected,
        label = { pane ->
            when (pane) {
                ActivityPane.LOGS -> logsLabel
                ActivityPane.STATS -> statsLabel
            }
        },
        onSelect = onSelect,
        fillMaxWidth = false,
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AppFilterPicker(
    options: List<LogAppFilter>,
    selectedUid: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val closeFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { closeFocusRequester.requestFocus() }
    }

    OverlayBackdrop(onDismiss = onDismiss) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.tv_logs_choose_app),
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.tv_logs_choose_app_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            Surface(
                onClick = onDismiss,
                shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
                colors = TvSurfaceStyles.rowColors(),
                border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Small),
                modifier = Modifier.focusRequester(closeFocusRequester),
            ) {
                Text(
                    text = stringResource(R.string.close),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        LazyColumn(
            modifier = Modifier.fillMaxSize().clip(TvShapes.Small),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
            items(
                items = options,
                key = { it.uid },
                contentType = { "app_filter_option" },
            ) { option ->
                val selected = option.uid == selectedUid
                Surface(
                    onClick = { onSelect(option.uid) },
                    shape = TvSurfaceStyles.interactiveShape(),
                    colors = TvSurfaceStyles.selectableRowColors(selected = selected),
                    border = TvSurfaceStyles.interactiveBorder(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (selected) "✓" else " ",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.width(24.dp),
                        )
                        Text(
                            text = option.appName,
                            style = MaterialTheme.typography.titleSmall.copy(
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun LogTabs(active: LogTab, onSelect: (LogTab) -> Unit) {
    val context = LocalContext.current
    TvTabRow(
        tabs = LogTab.entries.toList(),
        selected = active,
        label = { context.getString(it.labelRes) },
        onSelect = onSelect,
    )
}

@Composable
private fun ConnectionsList(
    blockedOnly: Boolean,
    query: String,
    selectedUid: Int,
    onRowClick: (ConnectionTracker) -> Unit,
) {
    val dao = koinInject<ConnectionTrackerDAO>()
    val searchTerm = remember(query) {
        normalizeLogSearchQuery(query).takeIf { it.isNotEmpty() }?.let { "%$it%" }
    }

    val pager = remember(blockedOnly, searchTerm, selectedUid) {
        Pager(
            config = PagingConfig(
                pageSize = 50,
                enablePlaceholders = false,
                initialLoadSize = 100,
            ),
        ) {
            when {
                blockedOnly && selectedUid != ALL_APPS_UID && searchTerm != null ->
                    dao.getBlockedConnections(searchTerm, selectedUid)
                blockedOnly && selectedUid != ALL_APPS_UID ->
                    dao.getBlockedConnections(selectedUid)
                blockedOnly && searchTerm != null ->
                    dao.getBlockedConnections(searchTerm)
                blockedOnly -> dao.getBlockedConnections()
                selectedUid != ALL_APPS_UID && searchTerm != null ->
                    dao.getConnectionTrackerByName(searchTerm, selectedUid)
                selectedUid != ALL_APPS_UID ->
                    dao.getConnectionTrackerByName(selectedUid)
                searchTerm != null ->
                    dao.getConnectionTrackerByName(searchTerm)
                else -> dao.getConnectionTrackerByName()
            }
        }
    }
    val items = pager.flow.collectAsLazyPagingItems()
    PagedList(
        items = items,
        emptyText = stringResource(
            when {
                blockedOnly -> R.string.tv_logs_empty_conn_blocked
                query.isBlank() && selectedUid == ALL_APPS_UID -> R.string.tv_logs_empty_conn_none
                else -> R.string.tv_logs_empty_conn_search
            },
        ),
    ) { row ->
        ConnectionRow(row, onClick = { onRowClick(row) })
    }
}

@Composable
private fun DnsList(
    blockedOnly: Boolean,
    query: String,
    selectedUid: Int,
    onRowClick: (DnsLog) -> Unit,
) {
    val dao = koinInject<DnsLogDAO>()
    val searchTerm = remember(query) {
        normalizeLogSearchQuery(query).takeIf { it.isNotEmpty() }?.let { "%$it%" }
    }
    val pager = remember(blockedOnly, searchTerm, selectedUid) {
        Pager(
            config = PagingConfig(
                pageSize = 50,
                enablePlaceholders = false,
                initialLoadSize = 100,
            ),
        ) {
            when {
                blockedOnly && selectedUid != ALL_APPS_UID && searchTerm != null ->
                    dao.getBlockedDnsLogsByName(searchTerm, selectedUid)
                blockedOnly && selectedUid != ALL_APPS_UID ->
                    dao.getBlockedDnsLogs(selectedUid)
                blockedOnly && searchTerm != null ->
                    dao.getBlockedDnsLogsByName(searchTerm)
                blockedOnly -> dao.getBlockedDnsLogs()
                selectedUid != ALL_APPS_UID && searchTerm != null ->
                    dao.getDnsLogsByName(searchTerm, selectedUid)
                selectedUid != ALL_APPS_UID ->
                    dao.getAllDnsLogs(selectedUid)
                searchTerm != null ->
                    dao.getDnsLogsByName(searchTerm)
                else -> dao.getAllDnsLogs()
            }
        }
    }
    val items = pager.flow.collectAsLazyPagingItems()
    PagedList(
        items = items,
        emptyText = stringResource(
            when {
                blockedOnly -> R.string.tv_logs_empty_dns_blocked
                query.isBlank() && selectedUid == ALL_APPS_UID -> R.string.tv_logs_empty_dns_none
                else -> R.string.tv_logs_empty_dns_search
            },
        ),
    ) { row ->
        DnsRow(row, onClick = { onRowClick(row) })
    }
}

@Composable
private fun <T : Any> PagedList(
    items: LazyPagingItems<T>,
    emptyText: String,
    row: @Composable (T) -> Unit,
) {
    val isLoading = items.loadState.refresh is LoadState.Loading
    val isEmpty = items.loadState.refresh is LoadState.NotLoading && items.itemCount == 0

    when {
        isLoading -> CenterLabel(stringResource(R.string.loading))
        isEmpty -> CenterLabel(emptyText)
        else -> LazyColumn(
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = TvSpacing.ScreenVertical),
        ) {
            items(
                count = items.itemCount,
                key = items.itemKey { keyFor(it) },
                contentType = { "log_row" },
            ) { index ->
                val item = items[index] ?: return@items
                row(item)
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CenterLabel(text: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 32.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Text(
            text = text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

private fun keyFor(item: Any): Any = when (item) {
    is ConnectionTracker -> "ct/${item.id}"
    is DnsLog -> "dns/${item.id}"
    else -> item.hashCode()
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ConnectionRow(c: ConnectionTracker, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
        colors = TvSurfaceStyles.rowColors(),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Medium),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BlockChip(blocked = c.isBlocked)
            Spacer(Modifier.width(TvSpacing.GroupGap))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = c.appName.ifBlank { stringResource(R.string.app_id_uid_only, c.uid) } +
                        "  →  " + c.ipAddress + (if (c.port > 0) ":${c.port}" else ""),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = buildString {
                        append(c.dnsQuery.orEmpty().ifBlank { protocolName(c.protocol) })
                        if (c.blockedByRule.isNotBlank()) {
                            append("  ·  ")
                            append(c.blockedByRule)
                        }
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(TvSpacing.GroupGap))
            Text(
                text = formatTs(c.timeStamp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun DnsRow(d: DnsLog, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
        colors = TvSurfaceStyles.rowColors(),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Medium),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BlockChip(blocked = d.isBlocked)
            Spacer(Modifier.width(TvSpacing.GroupGap))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = d.queryStr.ifBlank { stringResource(R.string.tv_logs_empty_query) },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = buildString {
                        append(d.typeName.ifBlank { "?" })
                        append("  ·  ")
                        append(d.resolver.ifBlank { d.serverIP.ifBlank { "—" } })
                        if (d.latency > 0) {
                            append("  ·  ")
                            append(d.latency).append(" ms")
                        }
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(TvSpacing.GroupGap))
            Text(
                text = formatTs(d.time),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun BlockChip(blocked: Boolean) {
    val container = if (blocked) TvColors.ErrorContainer else TvColors.SuccessContainer
    val onColor = if (blocked) TvColors.OnErrorContainer else TvColors.OnSuccessContainer
    val label = if (blocked) "BLK" else "OK"
    Box(
        modifier = Modifier
            .background(container, TvShapes.ExtraSmall)
            .border(1.dp, onColor.copy(alpha = 0.25f), TvShapes.ExtraSmall)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    ) {
        Text(
            label,
            color = onColor,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
        )
    }
}

/**
 * Overlay sheet to block/trust/clear the domain and IP of a log row.
 * Mirrors the phone's ConnTracker/DnsBlocklist bottom sheets with
 * explicit buttons instead of tap-to-cycle; state is read and written
 * through the in-memory rule managers.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun LogRuleSheet(
    entry: RuleSheetEntry,
    onDismiss: () -> Unit,
) {
    val eventLogger = koinInject<EventLogger>()
    val closeFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { closeFocusRequester.requestFocus() }
    }

    val realApp = entry.uid != Constants.INVALID_UID && entry.uid != Constants.UID_EVERYBODY

    OverlayBackdrop(onDismiss = onDismiss, cardWidthFraction = 0.72f, cardHeightFraction = null) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.tv_logs_app_uid_fmt, entry.appName, entry.uid),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            Surface(
                onClick = onDismiss,
                shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
                colors = TvSurfaceStyles.rowColors(),
                border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Small),
                modifier = Modifier.focusRequester(closeFocusRequester),
            ) {
                Text(
                    text = stringResource(R.string.close),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }

        entry.domain?.let { domain ->
            Spacer(Modifier.height(TvSpacing.GroupGap))
            SheetSectionLabel(stringResource(R.string.tv_logs_section_domain_rule))
            if (realApp) {
                DomainRuleRow(
                    domain = domain,
                    scopeUid = entry.uid,
                    scopeLabel = stringResource(R.string.tv_logs_scope_this_app),
                    eventLogger = eventLogger,
                )
                Spacer(Modifier.height(TvSpacing.RowGap))
            }
            DomainRuleRow(
                domain = domain,
                scopeUid = Constants.UID_EVERYBODY,
                scopeLabel = stringResource(R.string.socks5_all_apps_label),
                eventLogger = eventLogger,
            )
        }

        if (entry.ip != null && realApp) {
            Spacer(Modifier.height(TvSpacing.GroupGap))
            SheetSectionLabel(stringResource(R.string.tv_logs_section_ip_rule))
            IpRuleRow(
                ip = entry.ip,
                uid = entry.uid,
                port = entry.port,
                scopeLabel = stringResource(R.string.tv_logs_scope_this_app),
                eventLogger = eventLogger,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SheetSectionLabel(text: String) {
    Text(
        text = text,
        color = TvColors.OnSurfaceVariant,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(bottom = TvSpacing.HeaderGap),
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun DomainRuleRow(
    domain: String,
    scopeUid: Int,
    scopeLabel: String,
    eventLogger: EventLogger,
) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<DomainRulesManager.Status?>(null) }
    var pending by remember { mutableStateOf(false) }

    LaunchedEffect(domain, scopeUid) {
        status = withContext(Dispatchers.IO) {
            DomainRulesManager.getDomainRule(domain, scopeUid)
        }
    }

    fun apply(next: DomainRulesManager.Status) {
        if (pending || status == null || status == next) return
        pending = true
        scope.launch(Dispatchers.IO) {
            try {
                DomainRulesManager.addDomainRule(
                    domain,
                    next,
                    DomainRulesManager.DomainType.DOMAIN,
                    scopeUid,
                )
                eventLogger.log(
                    EventType.FW_RULE_MODIFIED,
                    Severity.LOW,
                    "Domain rule changed",
                    EventSource.UI,
                    true,
                    "Domain: $domain, UID: $scopeUid, DomainRuleStatus: ${next.name}",
                )
                val current = DomainRulesManager.getDomainRule(domain, scopeUid)
                withContext(Dispatchers.Main) { status = current }
            } finally {
                withContext(Dispatchers.Main) { pending = false }
            }
        }
    }

    val activeChoice = when (status) {
        DomainRulesManager.Status.BLOCK -> RuleChoice.BLOCK
        DomainRulesManager.Status.TRUST -> RuleChoice.TRUST
        else -> RuleChoice.NONE
    }

    RuleActionRow(
        scopeLabel = scopeLabel,
        identifier = domain,
        activeChoice = activeChoice,
        stateText = status?.let { domainStateLabel(it) } ?: "…",
        stateColor = status?.let { domainStateColor(it) }
            ?: MaterialTheme.colorScheme.onSurfaceVariant,
        buttonsEnabled = !pending && status != null,
        onBlock = { apply(DomainRulesManager.Status.BLOCK) },
        onTrust = { apply(DomainRulesManager.Status.TRUST) },
        onClear = { apply(DomainRulesManager.Status.NONE) },
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun IpRuleRow(
    ip: String,
    uid: Int,
    port: Int,
    scopeLabel: String,
    eventLogger: EventLogger,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<IpRulesManager.IpRuleStatus?>(null) }
    var pending by remember { mutableStateOf(false) }

    LaunchedEffect(ip, uid, port) {
        status = withContext(Dispatchers.IO) {
            IpRulesManager.hasRule(uid, ip, port)
        }
    }

    fun apply(next: IpRulesManager.IpRuleStatus) {
        if (pending || status == null || status == next) return
        pending = true
        scope.launch(Dispatchers.IO) {
            try {
                val ipPair = IpRulesManager.getIpNetPort(ip)
                val net = ipPair.first
                if (net == null || !IpRulesManager.isCidrEnforceable(net)) {
                    withContext(Dispatchers.Main) {
                        Utilities.showToastUiCentered(
                            context,
                            context.getString(R.string.ci_dialog_error_invalid_cidr),
                            Toast.LENGTH_SHORT,
                        )
                    }
                    return@launch
                }
                IpRulesManager.addIpRule(
                    uid,
                    net,
                    port,
                    next,
                    proxyId = "",
                    proxyCC = "",
                )
                eventLogger.log(
                    EventType.FW_RULE_MODIFIED,
                    Severity.LOW,
                    "IP rule changed",
                    EventSource.UI,
                    true,
                    "UID: $uid, IP: $net, Port: $port, IpRuleStatus: ${next.name}",
                )
                val current = IpRulesManager.hasRule(uid, ip, port)
                withContext(Dispatchers.Main) { status = current }
            } finally {
                withContext(Dispatchers.Main) { pending = false }
            }
        }
    }

    // bypass-universal is read-only here; the ip-rules screen owns it
    val bypass = status == IpRulesManager.IpRuleStatus.BYPASS_UNIVERSAL
    val activeChoice = when (status) {
        IpRulesManager.IpRuleStatus.BLOCK -> RuleChoice.BLOCK
        IpRulesManager.IpRuleStatus.TRUST -> RuleChoice.TRUST
        else -> RuleChoice.NONE
    }
    RuleActionRow(
        scopeLabel = scopeLabel,
        identifier = ip,
        activeChoice = activeChoice,
        stateText = status?.let { ipStateLabel(it) } ?: "…",
        stateColor = status?.let { ipStateColor(it) }
            ?: MaterialTheme.colorScheme.onSurfaceVariant,
        buttonsEnabled = !pending && status != null && !bypass,
        onBlock = { apply(IpRulesManager.IpRuleStatus.BLOCK) },
        onTrust = { apply(IpRulesManager.IpRuleStatus.TRUST) },
        onClear = { apply(IpRulesManager.IpRuleStatus.NONE) },
    )
}

internal enum class RuleChoice {
    NONE,
    BLOCK,
    TRUST,
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun RuleActionRow(
    scopeLabel: String,
    identifier: String,
    activeChoice: RuleChoice,
    stateText: String,
    stateColor: Color,
    buttonsEnabled: Boolean,
    onBlock: () -> Unit,
    onTrust: () -> Unit,
    onClear: () -> Unit,
) {
    val blockFocusRequester = remember { FocusRequester() }
    val rowBorder = when (activeChoice) {
        RuleChoice.BLOCK -> Border(
            border = BorderStroke(1.dp, TvColors.Error.copy(alpha = 0.45f)),
            shape = TvShapes.Medium,
        )
        RuleChoice.TRUST -> Border(
            border = BorderStroke(1.dp, TvColors.Success.copy(alpha = 0.45f)),
            shape = TvShapes.Medium,
        )
        RuleChoice.NONE -> TvSurfaceStyles.cardBorder(TvShapes.Medium)
    }

    androidx.tv.material3.Surface(
        shape = TvShapes.Medium,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = rowBorder,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = scopeLabel,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    RuleStateBadge(
                        text = stateText,
                        choice = activeChoice,
                        fallbackColor = stateColor,
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = identifier,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(TvSpacing.GroupGap))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier
                        .background(TvColors.SurfaceContainerLow, TvShapes.Small)
                        .border(1.dp, TvColors.BorderVariant, TvShapes.Small)
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RuleChoiceChip(
                        label = stringResource(R.string.block),
                        selected = activeChoice == RuleChoice.BLOCK,
                        semanticKind = RuleChoice.BLOCK,
                        enabled = buttonsEnabled,
                        onClick = onBlock,
                        modifier = Modifier.focusRequester(blockFocusRequester),
                    )
                    RuleChoiceChip(
                        label = stringResource(R.string.ci_trust_rule),
                        selected = activeChoice == RuleChoice.TRUST,
                        semanticKind = RuleChoice.TRUST,
                        enabled = buttonsEnabled,
                        onClick = onTrust,
                    )
                }
                Spacer(Modifier.width(10.dp))
                RuleClearButton(
                    label = stringResource(R.string.fapps_filter_clear_btn),
                    enabled = buttonsEnabled && activeChoice != RuleChoice.NONE,
                    onClick = {
                        runCatching { blockFocusRequester.requestFocus() }
                        onClear()
                    },
                )
            }
        }
    }
}

@Composable
private fun RuleStateBadge(
    text: String,
    choice: RuleChoice,
    fallbackColor: Color,
) {
    val (bg, fg) = when (choice) {
        RuleChoice.BLOCK -> TvColors.ErrorContainer to TvColors.OnErrorContainer
        RuleChoice.TRUST -> TvColors.SuccessContainer to TvColors.OnSuccessContainer
        RuleChoice.NONE -> TvColors.SurfaceContainerHighest to fallbackColor
    }
    Box(
        modifier = Modifier
            .background(bg, TvShapes.ExtraSmall)
            .border(1.dp, fg.copy(alpha = 0.25f), TvShapes.ExtraSmall)
            .padding(horizontal = 9.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RuleChoiceChip(
    label: String,
    selected: Boolean,
    semanticKind: RuleChoice,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeFill = if (semanticKind == RuleChoice.BLOCK) TvColors.Error else TvColors.Success
    val activeInk = if (semanticKind == RuleChoice.BLOCK) TvColors.OnError else TvColors.OnSuccess
    val hoverTint = if (semanticKind == RuleChoice.BLOCK) TvColors.ErrorContainer else TvColors.SuccessContainer
    val hoverInk = if (semanticKind == RuleChoice.BLOCK) TvColors.OnErrorContainer else TvColors.OnSuccessContainer

    val colors = if (selected) {
        ClickableSurfaceDefaults.colors(
            containerColor = activeFill,
            contentColor = activeInk,
            focusedContainerColor = activeFill,
            focusedContentColor = activeInk,
            pressedContainerColor = activeFill,
            pressedContentColor = activeInk,
            disabledContainerColor = TvColors.DisabledContainer,
            disabledContentColor = TvColors.DisabledContent,
        )
    } else {
        ClickableSurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainer,
            contentColor = hoverInk.copy(alpha = 0.85f),
            focusedContainerColor = hoverTint,
            focusedContentColor = hoverInk,
            pressedContainerColor = hoverTint,
            pressedContentColor = hoverInk,
            disabledContainerColor = TvColors.DisabledContainer,
            disabledContentColor = TvColors.DisabledContent,
        )
    }

    val border = if (selected) {
        TvSurfaceStyles.primaryButtonBorder(shape = TvShapes.Small)
    } else {
        TvSurfaceStyles.interactiveBorder(
            shape = TvShapes.Small,
            restingColor = TvColors.BorderVariant,
        )
    }

    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = colors,
        border = border,
        modifier = modifier
            .height(38.dp)
            .semantics {
                role = Role.RadioButton
                this.selected = selected
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxHeight()
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RuleClearButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = TvSurfaceStyles.rowColors(
            container = TvColors.SurfaceContainerLow,
            content = TvColors.OnSurfaceVariant,
        ),
        border = TvSurfaceStyles.interactiveBorder(
            shape = TvShapes.Small,
            restingColor = TvColors.BorderVariant,
        ),
        modifier = Modifier.height(38.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun domainStateLabel(status: DomainRulesManager.Status): String = stringResource(
    when (status) {
        DomainRulesManager.Status.NONE -> R.string.bsdl_rule_status_none
        DomainRulesManager.Status.BLOCK -> R.string.lbl_blocked
        DomainRulesManager.Status.TRUST -> R.string.bsdl_rule_status_trusted
    },
)

@Composable
private fun domainStateColor(status: DomainRulesManager.Status): Color = when (status) {
    DomainRulesManager.Status.NONE -> MaterialTheme.colorScheme.onSurfaceVariant
    DomainRulesManager.Status.BLOCK -> MaterialTheme.colorScheme.error
    DomainRulesManager.Status.TRUST -> TvColors.Success
}

@Composable
private fun ipStateLabel(status: IpRulesManager.IpRuleStatus): String = stringResource(
    when (status) {
        IpRulesManager.IpRuleStatus.NONE -> R.string.bsdl_rule_status_none
        IpRulesManager.IpRuleStatus.BLOCK -> R.string.lbl_blocked
        IpRulesManager.IpRuleStatus.TRUST -> R.string.bsdl_rule_status_trusted
        IpRulesManager.IpRuleStatus.BYPASS_UNIVERSAL -> R.string.bypass_universal
    },
)

@Composable
private fun ipStateColor(status: IpRulesManager.IpRuleStatus): Color = when (status) {
    IpRulesManager.IpRuleStatus.NONE -> MaterialTheme.colorScheme.onSurfaceVariant
    IpRulesManager.IpRuleStatus.BLOCK -> MaterialTheme.colorScheme.error
    IpRulesManager.IpRuleStatus.TRUST -> TvColors.Success
    IpRulesManager.IpRuleStatus.BYPASS_UNIVERSAL -> MaterialTheme.colorScheme.onSurfaceVariant
}

private val tsFmt: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
    SimpleDateFormat("HH:mm:ss", Locale.getDefault())
}

private fun formatTs(ms: Long): String = tsFmt.get()!!.format(Date(ms))

private fun protocolName(protocol: Int): String = when (protocol) {
    6 -> "TCP"
    17 -> "UDP"
    1 -> "ICMP"
    else -> "proto $protocol"
}
