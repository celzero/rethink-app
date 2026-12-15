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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.rpnproxy.RpnProxyManager.PingTestOutcome
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

private const val MIN_TEST_DURATION_MS = 1500L

/**
 * TV-native counterpart of `PingTestActivity`: runs the default RPN
 * reachability probes via [VpnController.testRpnProxy] and shows the
 * outcome, total latency and the in-memory test history from
 * [RpnProxyManager.pingTestHistory]. Custom comma-separated targets are
 * supported when the tunnel is up and RPN is active, matching the
 * phone's `PingTestActivity.performTest()` branches.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnPingScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var testing by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<PingTestOutcome?>(null) }
    var latencyMs by remember { mutableStateOf(0L) }
    var noProxy by remember { mutableStateOf(false) }
    var targetText by rememberSaveable { mutableStateOf("") }

    // Custom targets need the tunnel up and RPN active; re-derive on
    // entry so the field enables after the user starts RPN elsewhere.
    val allowCustom by produceState(false) {
        value = withContext(Dispatchers.IO) {
            VpnController.hasTunnel() && RpnProxyManager.isRpnActive()
        }
    }

    val history by RpnProxyManager.pingTestHistory.collectAsStateWithLifecycle()

    fun runTest() {
        if (testing) return
        if (!VpnController.hasTunnel()) {
            tvToast(context, context.getString(R.string.ssv_toast_start_rethink))
            return
        }
        val csv = targetText.trim()
        val domains = csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        testing = true
        outcome = null
        noProxy = false
        scope.launch {
            val startTime = System.currentTimeMillis()
            try {
                val rpnEnabled = withContext(Dispatchers.IO) { RpnProxyManager.isRpnEnabled() }
                if (!rpnEnabled) {
                    testing = false
                    tvToast(context, context.getString(R.string.ping_reach_rpn_disabled))
                    return@launch
                }
                val rpnReady = withContext(Dispatchers.IO) { RpnProxyManager.isRpnActive() }
                if (!rpnReady) {
                    latencyMs = 0L
                    outcome = null
                    noProxy = true
                    return@launch
                }
                val (result, passed, total, latency) = withContext(Dispatchers.IO) {
                    val res: Boolean
                    val p: Int
                    val t: Int
                    if (domains.isEmpty()) {
                        res = VpnController.testRpnProxy()
                        p = if (res) 1 else 0
                        t = 1
                    } else {
                        val results = domains.map { it to VpnController.isRpnReachable(it) }
                        p = results.count { it.second }
                        t = results.size
                        res = p == t
                    }
                    val lat = System.currentTimeMillis() - startTime
                    RpnProxyManager.recordPingTest(
                        targets = csv,
                        outcome = when {
                            res -> PingTestOutcome.SUCCESS
                            p > 0 -> PingTestOutcome.PARTIAL
                            else -> PingTestOutcome.FAILURE
                        },
                        latencyMs = lat,
                        passed = p,
                        total = t,
                    )
                    PingRunOutcome(res, p, t, lat)
                }
                val elapsed = System.currentTimeMillis() - startTime
                if (elapsed < MIN_TEST_DURATION_MS) {
                    delay((MIN_TEST_DURATION_MS - elapsed).milliseconds)
                }
                latencyMs = latency
                outcome = when {
                    result -> PingTestOutcome.SUCCESS
                    passed > 0 -> PingTestOutcome.PARTIAL
                    else -> PingTestOutcome.FAILURE
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                withContext(Dispatchers.IO) {
                    RpnProxyManager.recordPingTest(
                        targets = csv,
                        outcome = PingTestOutcome.FAILURE,
                        latencyMs = System.currentTimeMillis() - startTime,
                        passed = 0,
                        total = maxOf(1, domains.size),
                    )
                }
                latencyMs = 0L
                outcome = PingTestOutcome.FAILURE
            } finally {
                testing = false
            }
        }
    }

    val (statusTitle, statusDesc) = when {
        testing -> stringResource(R.string.ping_testing_title) to stringResource(R.string.ping_testing_desc)
        noProxy -> stringResource(R.string.ping_no_proxy_title) to stringResource(R.string.ping_reach_rpn_disabled)
        outcome == PingTestOutcome.SUCCESS ->
            stringResource(R.string.ping_success_title) to stringResource(R.string.ping_success_desc)
        outcome == PingTestOutcome.PARTIAL ->
            stringResource(R.string.ping_partial_title) to stringResource(R.string.ping_partial_desc)
        outcome == PingTestOutcome.FAILURE ->
            stringResource(R.string.ping_failure_title) to stringResource(R.string.ping_failure_desc)
        else -> stringResource(R.string.tv_rpn_ping_ready) to stringResource(R.string.ping_ready_desc)
    }

    TvScreenScaffold(
        title = stringResource(R.string.connection_check_title),
        subtitle = stringResource(R.string.tv_rpn_ping_subtitle),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StatusCard(
                title = statusTitle,
                description = statusDesc,
                latencyMs = if (!testing && outcome != null) latencyMs else 0L,
                testing = testing,
                outcome = if (!testing) outcome else null,
            )

            if (allowCustom) {
                androidx.compose.material3.OutlinedTextField(
                    value = targetText,
                    onValueChange = { targetText = it },
                    label = { Text(stringResource(R.string.ping_reach_hint)) },
                    singleLine = true,
                    enabled = !testing,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
                        imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                    ),
                    colors = TvSurfaceStyles.outlinedTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Text(
                    text = stringResource(R.string.ping_vpn_inactive_note),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Surface(
                onClick = { runTest() },
                enabled = !testing,
                shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
                colors = TvSurfaceStyles.primaryButtonColors(),
                border = TvSurfaceStyles.primaryButtonBorder(shape = TvShapes.Small),
                modifier = Modifier
                    .width(360.dp)
                    .height(60.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Speed,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 10.dp),
                    )
                    Text(
                        text = when {
                            testing -> stringResource(R.string.ping_testing_title)
                            outcome != null -> stringResource(R.string.ping_test_again)
                            else -> stringResource(R.string.rpn_perform_test)
                        },
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }

            SettingSectionHeader(stringResource(R.string.tv_rpn_ping_recent))
            if (history.isEmpty()) {
                Text(
                    text = stringResource(R.string.tv_rpn_ping_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    contentPadding = PaddingValues(bottom = 32.dp, end = 24.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    itemsIndexed(history, key = { idx, it -> "${idx}_${it.timestamp}" }) { _, entry ->
                        HistoryRow(entry)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun StatusCard(
    title: String,
    description: String,
    latencyMs: Long,
    testing: Boolean,
    outcome: PingTestOutcome?,
) {
    val (icon, tint) = when {
        testing -> Icons.Filled.Speed to MaterialTheme.colorScheme.primary
        outcome == PingTestOutcome.SUCCESS -> Icons.Filled.CheckCircle to MaterialTheme.colorScheme.primary
        outcome == PingTestOutcome.PARTIAL -> Icons.Filled.WarningAmber to TvColors.Warning
        outcome == PingTestOutcome.FAILURE -> Icons.Filled.ErrorOutline to MaterialTheme.colorScheme.error
        else -> Icons.Filled.Speed to MaterialTheme.colorScheme.onSurfaceVariant
    }
    androidx.tv.material3.Surface(
        shape = TvShapes.Medium,
        colors = androidx.tv.material3.SurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(48.dp))
            Spacer(Modifier.width(20.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Spacer(Modifier.height(4.dp))
                Text(text = description, style = MaterialTheme.typography.bodyMedium)
            }
            if (!testing && latencyMs > 0) {
                Text(
                    text = stringResource(R.string.ping_total_latency, latencyMs),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HistoryRow(entry: RpnProxyManager.PingTestHistoryEntry) {
    val context = LocalContext.current
    val outcome = entry.outcomeEnum()
    val (icon, tint) = when (outcome) {
        PingTestOutcome.SUCCESS -> Icons.Filled.CheckCircle to MaterialTheme.colorScheme.primary
        PingTestOutcome.PARTIAL -> Icons.Filled.WarningAmber to TvColors.Warning
        PingTestOutcome.FAILURE -> Icons.Filled.ErrorOutline to MaterialTheme.colorScheme.error
    }
    var focused by remember { mutableStateOf(false) }
    androidx.tv.material3.Surface(
        shape = TvShapes.Small,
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
                shape = TvShapes.Small,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TvSpacing.ContentHorizontal, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.targets.ifBlank { stringResource(R.string.ping_history_auto_targets) },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                )
                Text(
                    text = SimpleDateFormat("hh:mm:ss a", Locale.getDefault())
                        .format(Date(entry.timestamp)),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                text = when (outcome) {
                    PingTestOutcome.SUCCESS -> stringResource(R.string.ping_success_title)
                    PingTestOutcome.PARTIAL ->
                        "${entry.passed}/${entry.total} " + stringResource(R.string.ping_partial_title)
                    PingTestOutcome.FAILURE -> stringResource(R.string.ping_failure_title)
                },
                style = MaterialTheme.typography.labelLarge,
                color = tint,
                textAlign = TextAlign.End,
            )
            Spacer(Modifier.width(14.dp))
            Text(
                text = context.getString(R.string.ping_total_latency, entry.latencyMs),
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

private data class PingRunOutcome(
    val result: Boolean,
    val passed: Int,
    val total: Int,
    val latencyMs: Long,
)

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx, msg, Toast.LENGTH_LONG)
}
