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
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.cachedIn
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.tv.material3.Text as TvText
import com.celzero.bravedns.R
import com.celzero.bravedns.database.SubscriptionStateHistory
import com.celzero.bravedns.database.SubscriptionStateHistoryDao
import com.celzero.bravedns.database.SubscriptionStatus
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * TV port of `PurchaseHistoryActivity`: the local, on-device record of
 * subscription state transitions (the server-side order list lives in
 * [RpnOrderHistoryScreen]). Paged straight from
 * [SubscriptionStateHistoryDao.observeHistoryPaged] the same way the
 * stats screens page their DAOs.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnLocalHistoryScreen(navController: NavController? = null) {
    val context = LocalContext.current
    val dao = koinInject<SubscriptionStateHistoryDao>()

    val scope = rememberCoroutineScope()
    val cachedFlow = remember(dao, scope) {
        Pager(
            PagingConfig(pageSize = 50, enablePlaceholders = false, initialLoadSize = 100),
        ) {
            dao.observeHistoryPaged()
        }.flow.cachedIn(scope)
    }
    val items = cachedFlow.collectAsLazyPagingItems()

    val total by produceState(0) {
        value = withContext(Dispatchers.IO) {
            runCatching { dao.getMeaningfulCount() }.getOrDefault(0)
        }
    }

    TvScreenScaffold(
        title = stringResource(R.string.payment_history_title),
        subtitle = "$total · " + stringResource(R.string.payment_history_summary_subtitle),
    ) {
        val refresh = items.loadState.refresh
        when {
            refresh is androidx.paging.LoadState.Loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    androidx.compose.material3.CircularProgressIndicator()
                }
            }
            refresh is androidx.paging.LoadState.Error -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = 48.dp),
                ) {
                    Text(
                        text = stringResource(R.string.payment_history_error),
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        text = (refresh.error as? Exception)?.message
                            ?: stringResource(R.string.unknown_error),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    com.celzero.bravedns.tv.ui.common.TvButton(
                        text = stringResource(R.string.retry),
                        onClick = { items.retry() },
                    )
                }
            }
            items.itemCount == 0 -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = 48.dp),
                ) {
                    Text(stringResource(R.string.payment_history_empty_title))
                    Text(
                        text = stringResource(R.string.payment_history_empty_subtitle),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            else -> {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    contentPadding = PaddingValues(bottom = 32.dp, end = 24.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(
                        count = items.itemCount,
                        key = items.itemKey { "${it.id}" },
                    ) { index ->
                        val entry = items[index] ?: return@items
                        HistoryCard(entry)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HistoryCard(entry: SubscriptionStateHistory) {
    val context = LocalContext.current
    val state = SubscriptionStatus.SubscriptionState.fromId(entry.toState)
    val kind = when (state) {
        SubscriptionStatus.SubscriptionState.STATE_ACTIVE,
        SubscriptionStatus.SubscriptionState.STATE_PURCHASED,
        -> RpnStatusKind.GOOD
        SubscriptionStatus.SubscriptionState.STATE_CANCELLED,
        SubscriptionStatus.SubscriptionState.STATE_REVOKED,
        SubscriptionStatus.SubscriptionState.STATE_PURCHASE_FAILED,
        -> RpnStatusKind.BAD
        else -> RpnStatusKind.DIM
    }
    val (iconRes, _) = when (kind) {
        RpnStatusKind.GOOD -> Icons.Filled.CheckCircle to "good"
        RpnStatusKind.BAD -> Icons.Filled.Stop to "bad"
        RpnStatusKind.DIM -> Icons.Filled.Info to "dim"
    }
    val fromState = SubscriptionStatus.SubscriptionState.fromId(entry.fromState)
    val dateText = remember(entry.timestamp) {
        SimpleDateFormat("MMM dd, yyyy  hh:mm a", Locale.getDefault()).format(Date(entry.timestamp))
    }

    var focused by remember { mutableStateOf(false) }
    androidx.tv.material3.Surface(
        shape = TvShapes.Medium,
        colors = androidx.tv.material3.SurfaceDefaults.colors(
            containerColor = if (focused) TvColors.SurfaceFocused else MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) TvColors.FocusRing else TvColors.BorderVariant.copy(alpha = 0.45f),
                shape = TvShapes.Medium,
            ),
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = TvSpacing.ContentHorizontal, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = iconRes,
                contentDescription = null,
                tint = when (kind) {
                    RpnStatusKind.GOOD -> MaterialTheme.colorScheme.primary
                    RpnStatusKind.BAD -> MaterialTheme.colorScheme.error
                    RpnStatusKind.DIM -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(28.dp),
            )
            Spacer(Modifier.width(TvSpacing.CardGap))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = dateText,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(TvSpacing.CardGap))
                    RpnStatusChip(text = stateLabel(context, state), kind = kind)
                }
                Spacer(Modifier.height(4.dp))
                TvText(
                    text = context.getString(
                        R.string.payment_history_transition_fmt,
                        stateLabel(context, fromState),
                        stateLabel(context, state),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (!entry.reason.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    TvText(
                        text = entry.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Same label mapping as the phone's PurchaseHistoryAdapter.stateStringRes. */
private fun stateLabel(context: Context, state: SubscriptionStatus.SubscriptionState): String {
    val res = when (state) {
        SubscriptionStatus.SubscriptionState.STATE_ACTIVE -> R.string.lbl_active
        SubscriptionStatus.SubscriptionState.STATE_CANCELLED -> R.string.lbl_cancelled
        SubscriptionStatus.SubscriptionState.STATE_EXPIRED -> R.string.lbl_expired
        SubscriptionStatus.SubscriptionState.STATE_REVOKED -> R.string.status_revoked
        SubscriptionStatus.SubscriptionState.STATE_ACK_PENDING -> R.string.payment_history_state_pending
        SubscriptionStatus.SubscriptionState.STATE_PURCHASED -> R.string.rpn_purchased_state
        SubscriptionStatus.SubscriptionState.STATE_PURCHASE_FAILED -> R.string.ping_status_failed
        SubscriptionStatus.SubscriptionState.STATE_GRACE -> R.string.lbl_grace_period
        SubscriptionStatus.SubscriptionState.STATE_ON_HOLD -> R.string.server_selection_sub_on_hold
        SubscriptionStatus.SubscriptionState.STATE_PAUSED -> R.string.lbl_paused
        else -> R.string.network_log_app_name_unknown
    }
    return context.getString(res)
}
