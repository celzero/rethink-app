/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.celzero.bravedns.R
import androidx.paging.LoadState
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import androidx.tv.material3.Text
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.database.ConsoleLog
import com.celzero.bravedns.database.ConsoleLogDAO
import com.celzero.bravedns.database.ConsoleLogRepository
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Console-log destination — TV port of `ConsoleLogActivity`.
 *
 * Rolling app log captured by upstream's `Logger` (writes via
 * [com.celzero.bravedns.service.ConsoleLogManager] into the
 * [com.celzero.bravedns.database.ConsoleLog] room table). Used to
 * diagnose tunnel issues without `adb logcat` — important on TV
 * where USB debugging is rarely available.
 *
 * The screen shows a paged list ordered newest-first plus a level
 * filter (ALL / INFO+ / WARN+ / ERROR only) and a Clear button.
 *
 * Bug-report / share-zip flows from upstream are omitted from v1 —
 * they require WorkManager + FileProvider plumbing that's better
 * landed as its own follow-up.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun ConsoleLogScreen() {
    val dao = koinInject<ConsoleLogDAO>()
    val repository = koinInject<ConsoleLogRepository>()
    val scope = rememberCoroutineScope()

    var minLevel by remember { mutableStateOf(LogLevelFilter.ALL) }
    // Bumping this key recreates the Pager — the Clear button uses
    // it to force the list to redraw from an empty Room state.
    var refreshKey by remember { mutableStateOf(0) }

    val pager = remember(minLevel, refreshKey) {
        Pager(
            config = PagingConfig(
                pageSize = 80,
                enablePlaceholders = false,
                initialLoadSize = 200,
            ),
        ) {
            dao.getLogs(input = "%", minLevel = minLevel.threshold)
        }
    }
    val items: LazyPagingItems<ConsoleLog> = pager.flow.collectAsLazyPagingItems()

    TvScreenScaffold(
        title = stringResource(R.string.console_log_title),
        subtitle = stringResource(R.string.tv_console_subtitle),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = TvSpacing.GroupGap),
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LogLevelFilter.entries.forEach { f ->
                        TvSelectableChip(
                            label = stringResource(f.labelRes),
                            selected = minLevel == f,
                            onClick = { minLevel = f },
                        )
                    }
                }
                ClearButton(
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { repository.deleteAllLogs() }
                            refreshKey += 1
                        }
                    },
                )
            }

            LogList(items = items)
        }
    }
}

/**
 * Mirrors the levels in upstream's `Logger.LoggerLevel`. Filter
 * values are the inclusive lower bound — picking `WARN` shows WARN
 * and ERROR. The DAO query uses `level >= :minLevel`.
 */
private enum class LogLevelFilter(@androidx.annotation.StringRes val labelRes: Int, val threshold: Int) {
    ALL(R.string.lbl_all, Logger.LoggerLevel.VERY_VERBOSE.id.toInt()),
    INFO(R.string.tv_console_filter_info, Logger.LoggerLevel.INFO.id.toInt()),
    WARN(R.string.tv_console_filter_warn, Logger.LoggerLevel.WARN.id.toInt()),
    ERROR(R.string.tv_console_filter_error, Logger.LoggerLevel.ERROR.id.toInt()),
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ClearButton(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = TvSurfaceStyles.destructiveButtonColors(),
        border = TvSurfaceStyles.primaryButtonBorder(shape = TvShapes.Small),
    ) {
        Box(modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)) {
            Text(
                text = stringResource(R.string.tv_console_clear),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun LogList(items: LazyPagingItems<ConsoleLog>) {
    val isLoading = items.loadState.refresh is LoadState.Loading
    if (items.itemCount == 0 && !isLoading) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.tv_console_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        return
    } else if (items.itemCount == 0) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.tv_console_loading),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(
            count = items.itemCount,
            key = items.itemKey { it.id },
        ) { i ->
            items[i]?.let { LogRow(it) }
        }
    }
}

private val LogTimeFormat = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat =
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun LogRow(log: ConsoleLog) {
    val (levelText, levelColor) = when (log.level.toInt()) {
        in Int.MIN_VALUE..Logger.LoggerLevel.VERBOSE.id.toInt() ->
            "VERB" to MaterialTheme.colorScheme.onSurfaceVariant
        Logger.LoggerLevel.DEBUG.id.toInt() ->
            "DBG" to MaterialTheme.colorScheme.onSurfaceVariant
        Logger.LoggerLevel.INFO.id.toInt() ->
            "INFO" to TvColors.Success
        Logger.LoggerLevel.WARN.id.toInt() ->
            "WARN" to TvColors.Warning
        Logger.LoggerLevel.ERROR.id.toInt(),
        Logger.LoggerLevel.STACKTRACE.id.toInt() ->
            "ERROR" to MaterialTheme.colorScheme.error
        Logger.LoggerLevel.USR.id.toInt() ->
            "USR" to TvColors.Info
        else -> "?" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        onClick = {},
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = TvSurfaceStyles.rowColors(
            container = TvColors.SurfaceContainerLow,
            content = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Small),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Text(
                text = requireNotNull(LogTimeFormat.get()).format(Date(log.timestamp)),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.width(110.dp),
            )
            Box(
                modifier = Modifier
                    .width(64.dp)
                    .padding(end = 8.dp)
                    .background(levelColor.copy(alpha = 0.16f), TvShapes.ExtraSmall)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = levelText,
                    color = levelColor,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                text = log.message,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth(),
                overflow = TextOverflow.Ellipsis,
                maxLines = 4,
            )
        }
    }
}
