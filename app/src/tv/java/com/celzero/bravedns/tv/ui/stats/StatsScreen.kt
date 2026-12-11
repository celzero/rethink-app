/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConnection
import com.celzero.bravedns.database.ConnectionTrackerDAO
import com.celzero.bravedns.database.StatsSummaryDao
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSectionHeader
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.logs.ActivityPane
import com.celzero.bravedns.tv.ui.logs.ActivityPaneSwitch
import com.celzero.bravedns.tv.ui.nav.TvDestination
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import kotlinx.coroutines.flow.Flow
import org.koin.compose.koinInject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Stats destination — structured network rankings over a selectable look-back
 * window (`1 hour`, `24 hours`, `7 days`) separated cleanly from the five
 * ranking categories (`Most Active Apps`, `Most Contacted Domains`,
 * `Most Contacted IPs`, `Most Blocked Apps`, `Most Blocked Domains`).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun StatsScreen(navController: NavController? = null) {
    val statsDao = koinInject<StatsSummaryDao>()
    val connDao = koinInject<ConnectionTrackerDAO>()

    var window by remember { mutableStateOf(StatsWindow.ONE_HOUR) }
    var tab by remember { mutableStateOf(StatsTab.TOP_APPS) }
    val to = remember(window) { System.currentTimeMillis() - window.millis }

    TvScreenScaffold(
        title = stringResource(R.string.bsct_meta_activity),
        subtitle = stringResource(tab.descriptionRes),
        compactHeader = true,
        headerTrailing = {
            StatsWindowTrack(current = window, onSelect = { window = it })
        },
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (navController != null) {
                ActivityPaneSwitch(
                    selected = ActivityPane.STATS,
                    onSelect = { pane ->
                        if (pane == ActivityPane.LOGS) {
                            navController.navigate(TvDestination.Logs.route) {
                                popUpTo(TvDestination.Stats.route) {
                                    inclusive = true
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
                        }
                    },
                )
                Spacer(Modifier.height(TvSpacing.RowGap))
            }
            StatsCategoryTrack(
                active = tab,
                onSelect = { tab = it },
                selectedFocusRequester = null,
            )
            TvSectionHeader(
                text = stringResource(
                    R.string.two_argument_dot,
                    stringResource(tab.sectionTitleRes),
                    stringResource(window.summaryLabelRes),
                ),
            ) {
                Text(
                    text = stringResource(tab.metricLabelRes),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                )
            }

            val flow = remember(tab, to) {
                pagerFlowFor(tab, to, statsDao, connDao)
            }
            val items = flow.collectAsLazyPagingItems()
            StatsList(tab = tab, items = items, navController = navController)
        }
    }
}

private fun pagerFlowFor(
    tab: StatsTab,
    to: Long,
    statsDao: StatsSummaryDao,
    connDao: ConnectionTrackerDAO,
): Flow<PagingData<AppConnection>> {
    val config = PagingConfig(pageSize = 25, enablePlaceholders = false)
    return Pager(config) {
        when (tab) {
            StatsTab.TOP_APPS -> statsDao.getMostAllowedApps(to)
            StatsTab.TOP_DOMAINS -> statsDao.getMostContactedDomains(to)
            StatsTab.TOP_IPS -> connDao.getMostContactedIps(to)
            StatsTab.BLOCKED_APPS -> statsDao.getMostBlockedApps(to)
            StatsTab.BLOCKED_DOMAINS -> statsDao.getMostBlockedDomains(to)
        }
    }.flow
}

/** Header time-window pill track (`1 hour` · `24 hours` · `7 days`). */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun StatsWindowTrack(current: StatsWindow, onSelect: (StatsWindow) -> Unit) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Pill,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Pill),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatsWindow.entries.forEach { option ->
                key(option) {
                    TvSelectableChip(
                        label = stringResource(option.chipLabelRes),
                        selected = option == current,
                        onClick = { onSelect(option) },
                    )
                }
            }
        }
    }
}

/** Segmented stats category track. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun StatsCategoryTrack(
    active: StatsTab,
    onSelect: (StatsTab) -> Unit,
    selectedFocusRequester: FocusRequester?,
) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Pill,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Pill),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatsTab.entries.forEach { option ->
                key(option) {
                    val chipModifier = if (option == active && selectedFocusRequester != null) {
                        Modifier.focusRequester(selectedFocusRequester)
                    } else {
                        Modifier
                    }
                    TvSelectableChip(
                        label = stringResource(option.chipLabelRes),
                        selected = option == active,
                        onClick = { onSelect(option) },
                        modifier = chipModifier,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun StatsList(
    tab: StatsTab,
    items: LazyPagingItems<AppConnection>,
    navController: NavController?,
) {
    val isEmpty = items.loadState.refresh is androidx.paging.LoadState.NotLoading &&
        items.itemCount == 0
    val isLoading = items.loadState.refresh is androidx.paging.LoadState.Loading

    when {
        isLoading -> CenterLabel(stringResource(R.string.loading))
        isEmpty -> CenterLabel(stringResource(R.string.tv_stats_empty_window))
        else -> LazyColumn(
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(
                count = items.itemCount,
                key = items.itemKey { keyFor(it) },
            ) { index ->
                val row = items[index] ?: return@items
                StatsRow(
                    tab = tab,
                    row = row,
                    rank = index + 1,
                    onClick = { navigateForRow(navController, tab, row) },
                )
            }
        }
    }
}

private fun navigateForRow(nav: NavController?, tab: StatsTab, row: AppConnection) {
    nav ?: return
    when (tab) {
        StatsTab.TOP_APPS, StatsTab.BLOCKED_APPS -> {
            // Reuse the existing per-app firewall detail screen.
            if (row.uid >= 0) nav.navigate("apps/${row.uid}")
        }
        StatsTab.TOP_DOMAINS, StatsTab.BLOCKED_DOMAINS -> {
            val name = row.appOrDnsName?.takeIf { it.isNotBlank() } ?: return
            val encoded = URLEncoder.encode(name, StandardCharsets.UTF_8.name())
            nav.navigate("stats/detail/domain/$encoded")
        }
        StatsTab.TOP_IPS -> {
            val ip = row.ipAddress.takeIf { it.isNotBlank() } ?: return
            val encoded = URLEncoder.encode(ip, StandardCharsets.UTF_8.name())
            nav.navigate("stats/detail/ip/$encoded")
        }
    }
}

private fun keyFor(row: AppConnection): String =
    "${row.uid}|${row.appOrDnsName ?: ""}|${row.ipAddress}|${row.port}|${row.flag}"

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun StatsRow(tab: StatsTab, row: AppConnection, rank: Int, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
        colors = TvSurfaceStyles.rowColors(),
        scale = TvSurfaceStyles.expressiveScale(),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Medium),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RankTile(rank = rank)
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                val context = LocalContext.current
                Text(
                    text = primaryLabel(context, tab, row),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val secondary = secondaryLabel(context, tab, row)
                if (secondary.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = secondary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(TvSpacing.RowGap))
            Text(
                text = trailing(LocalContext.current, tab, row),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RankTile(rank: Int) {
    val (container, content) = when (rank) {
        1 -> TvColors.PrimaryContainer to TvColors.OnPrimaryContainer
        2 -> TvColors.SecondaryContainer to TvColors.OnSecondaryContainer
        3 -> TvColors.TertiaryContainer to TvColors.OnTertiaryContainer
        else -> TvColors.SurfaceContainerHighest to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = Modifier
            .width(44.dp)
            .background(container, TvShapes.Small)
            .border(1.dp, content.copy(alpha = 0.22f), TvShapes.Small)
            .padding(vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "#$rank",
            color = content,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CenterLabel(text: String) {
    Box(
        modifier = Modifier.fillMaxSize().padding(top = 32.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Text(
            text = text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

private fun primaryLabel(
    context: android.content.Context,
    tab: StatsTab,
    row: AppConnection,
): String = when (tab) {
    StatsTab.TOP_APPS, StatsTab.BLOCKED_APPS ->
        row.appOrDnsName?.ifBlank { context.getString(R.string.app_id_uid_only, row.uid) }
            ?: context.getString(R.string.app_id_uid_only, row.uid)
    StatsTab.TOP_DOMAINS, StatsTab.BLOCKED_DOMAINS ->
        row.appOrDnsName?.ifBlank { context.getString(R.string.tv_unknown_domain) }
            ?: context.getString(R.string.tv_unknown_domain)
    StatsTab.TOP_IPS ->
        row.ipAddress.ifBlank { context.getString(R.string.tv_unknown_ip) }
}

private fun secondaryLabel(
    context: android.content.Context,
    tab: StatsTab,
    row: AppConnection,
): String = when (tab) {
    StatsTab.TOP_APPS -> formatBytesOrCount(context, row)
    StatsTab.BLOCKED_APPS -> ""
    StatsTab.TOP_DOMAINS, StatsTab.BLOCKED_DOMAINS -> ""
    StatsTab.TOP_IPS -> row.flag.ifBlank { "" }
}

private fun trailing(
    context: android.content.Context,
    tab: StatsTab,
    row: AppConnection,
): String = when (tab) {
    StatsTab.TOP_APPS -> {
        val bytes = row.totalBytes ?: 0L
        if (bytes > 0) humanBytes(context, bytes) else "${row.count}"
    }
    else -> "${row.count}"
}

private fun formatBytesOrCount(context: android.content.Context, row: AppConnection): String {
    val bytes = row.totalBytes ?: 0L
    return if (bytes > 0) {
        context.getString(R.string.tv_stats_bytes_req_fmt, humanBytes(context, bytes), row.count)
    } else {
        context.getString(R.string.tv_stats_req_fmt, row.count)
    }
}

private fun humanBytes(context: android.content.Context, bytes: Long): String {
    if (bytes < 1024) return context.getString(R.string.tv_bytes_fmt, bytes)
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = bytes.toDouble() / 1024.0
    var i = 0
    while (v >= 1024.0 && i < units.size - 1) {
        v /= 1024.0
        i++
    }
    return String.format("%.1f %s", v, units[i])
}

internal enum class StatsWindow(
    @androidx.annotation.StringRes val chipLabelRes: Int,
    @androidx.annotation.StringRes val summaryLabelRes: Int,
    val millis: Long,
) {
    ONE_HOUR(R.string.settings_log_lifespan_dialog_option_0, R.string.tv_stats_win_1h_summary, 60L * 60L * 1000L),
    TWENTY_FOUR_HOUR(R.string.tv_stats_win_24h, R.string.logs_card_heatmap_window, 24L * 60L * 60L * 1000L),
    SEVEN_DAYS(R.string.settings_log_lifespan_dialog_option_6, R.string.tv_stats_win_7d_summary, 7L * 24L * 60L * 60L * 1000L),
}

internal enum class StatsTab(
    @androidx.annotation.StringRes val chipLabelRes: Int,
    @androidx.annotation.StringRes val sectionTitleRes: Int,
    @androidx.annotation.StringRes val descriptionRes: Int,
    @androidx.annotation.StringRes val metricLabelRes: Int,
) {
    TOP_APPS(
        chipLabelRes = R.string.tv_stats_tab_top_apps_chip,
        sectionTitleRes = R.string.ssv_app_network_activity_heading,
        descriptionRes = R.string.tv_stats_tab_top_apps_desc,
        metricLabelRes = R.string.tv_stats_tab_top_apps_metric,
    ),
    TOP_DOMAINS(
        chipLabelRes = R.string.tv_stats_tab_top_domains_chip,
        sectionTitleRes = R.string.ssv_most_contacted_domain_heading,
        descriptionRes = R.string.tv_stats_tab_top_domains_desc,
        metricLabelRes = R.string.tv_stats_tab_top_domains_metric,
    ),
    TOP_IPS(
        chipLabelRes = R.string.tv_stats_tab_top_ips_chip,
        sectionTitleRes = R.string.ssv_most_contacted_ips_heading,
        descriptionRes = R.string.tv_stats_tab_top_ips_desc,
        metricLabelRes = R.string.rpn_stats_connections,
    ),
    BLOCKED_APPS(
        chipLabelRes = R.string.tv_stats_tab_blocked_apps_chip,
        sectionTitleRes = R.string.ssv_app_blocked_heading,
        descriptionRes = R.string.tv_stats_tab_blocked_apps_desc,
        metricLabelRes = R.string.lbl_blocked,
    ),
    BLOCKED_DOMAINS(
        chipLabelRes = R.string.tv_stats_tab_blocked_domains_chip,
        sectionTitleRes = R.string.ssv_most_blocked_domain_heading,
        descriptionRes = R.string.tv_stats_tab_blocked_domains_desc,
        metricLabelRes = R.string.lbl_blocked,
    ),
}
