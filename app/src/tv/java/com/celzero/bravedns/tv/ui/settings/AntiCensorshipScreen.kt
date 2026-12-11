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

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Utilities
import com.celzero.firestack.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * Anti-censorship sub-screen — TV port of the phone's
 * `AntiCensorshipActivity`.
 *
 * Two independent pickers backed by [PersistentState]:
 *
 *  * **Dial strategy** — how the engine establishes outbound
 *    connections. Defaults to `SPLIT_AUTO` (the upstream default).
 *    `DESYNC` requires firestack ≥ 4.12 but is exposed unconditionally
 *    here — modern Android TVs ship recent firestack and the upstream
 *    Activity's OS-version guard is over-conservative for TV.
 *  * **Retry strategy** — how the engine reacts when a dial fails.
 *    Defaults to `RETRY_AFTER_SPLIT`.
 *
 * Writes hop to [Dispatchers.IO] because the `intPref` delegate
 * commits to SharedPreferences synchronously.
 *
 * `TCP_PROXY` (upstream alias of SPLIT_AUTO + auto-proxy enabled) is
 * deliberately omitted — the TCP proxy toggle is a separate setting
 * that belongs alongside the SOCKS5 / HTTP proxy editor, not the
 * dial-strategy picker.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun AntiCensorshipScreen() {
    val context = LocalContext.current
    val persistentState = koinInject<PersistentState>()
    val scope = rememberCoroutineScope()

    val desyncSupported = remember { Utilities.isOsVersionAbove412("4.12") }
    val dialOptions = remember(desyncSupported) {
        if (desyncSupported) DialStrategyOptions
        else DialStrategyOptions.filter { it.mode != Settings.SplitDesync }
    }

    val lockdown = persistentState.wgGlobalLockdown
    var dialStrategy by remember {
        val raw = persistentState.dialStrategy
        mutableIntStateOf(if (!desyncSupported && raw == Settings.SplitDesync) Settings.SplitAuto else raw)
    }
    var hybridSelected by remember {
        mutableStateOf(
            persistentState.autoProxyEnabled && persistentState.dialStrategy == Settings.SplitAuto,
        )
    }
    var retryStrategy by remember {
        mutableIntStateOf(
            if (dialStrategy == Settings.SplitNever || (lockdown && hybridSelected)) {
                Settings.RetryNever
            } else {
                persistentState.retryStrategy
            },
        )
    }

    LaunchedEffect(Unit) {
        if (!desyncSupported && persistentState.dialStrategy == Settings.SplitDesync) {
            scope.launch(Dispatchers.IO) { persistentState.dialStrategy = Settings.SplitAuto }
        }
        if ((dialStrategy == Settings.SplitNever || (lockdown && hybridSelected)) &&
            persistentState.retryStrategy != Settings.RetryNever
        ) {
            scope.launch(Dispatchers.IO) { persistentState.retryStrategy = Settings.RetryNever }
        }
    }

    TvScreenScaffold(
        title = stringResource(R.string.anti_censorship_title),
        subtitle = stringResource(R.string.ac_desc),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
            SettingSectionHeader(stringResource(R.string.lbl_technique))
            Text(
                text = stringResource(R.string.tv_ac_section_dial_desc),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(bottom = 8.dp, start = 4.dp),
            )
            dialOptions.forEach { opt ->
                val lockedByPolicy = lockdown && opt.mode != Settings.SplitNever && !opt.isHybrid
                val isSelected = if (opt.isHybrid) {
                    hybridSelected
                } else {
                    !hybridSelected && dialStrategy == opt.mode
                }
                StrategyRow(
                    title = stringResource(opt.labelRes),
                    description = stringResource(opt.descRes),
                    selected = isSelected,
                    dimmed = lockedByPolicy,
                    onClick = {
                        if (lockedByPolicy) {
                            Utilities.showToastUiCentered(
                                context,
                                context.getString(R.string.lockdown_check_setting_disabled),
                                Toast.LENGTH_SHORT,
                            )
                            return@StrategyRow
                        }
                        dialStrategy = opt.mode
                        hybridSelected = opt.isHybrid
                        val forcedRetry = if (opt.mode == Settings.SplitNever || (lockdown && opt.isHybrid)) {
                            Settings.RetryNever
                        } else {
                            null
                        }
                        if (forcedRetry != null) {
                            retryStrategy = forcedRetry
                        }
                        scope.launch(Dispatchers.IO) {
                            persistentState.autoProxyEnabled = opt.isHybrid
                            persistentState.dialStrategy = opt.mode
                            if (forcedRetry != null) {
                                persistentState.retryStrategy = forcedRetry
                            }
                        }
                    },
                )
            }

            Spacer(Modifier.height(20.dp))
            SettingSectionHeader(stringResource(R.string.ac_retry_options_title))
            Text(
                text = stringResource(R.string.ac_retry_options_desc),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(bottom = 8.dp, start = 4.dp),
            )
            RetryStrategyOptions.forEach { opt ->
                val lockedByPolicy = (lockdown && opt.mode != Settings.RetryNever) ||
                    (dialStrategy == Settings.SplitNever && opt.mode != Settings.RetryNever)
                StrategyRow(
                    title = stringResource(opt.labelRes),
                    description = stringResource(opt.descRes),
                    selected = retryStrategy == opt.mode,
                    dimmed = lockedByPolicy,
                    onClick = {
                        if (lockdown && opt.mode != Settings.RetryNever) {
                            Utilities.showToastUiCentered(
                                context,
                                context.getString(R.string.lockdown_check_setting_disabled),
                                Toast.LENGTH_SHORT,
                            )
                            return@StrategyRow
                        }
                        if (dialStrategy == Settings.SplitNever && opt.mode != Settings.RetryNever) {
                            Utilities.showToastUiCentered(
                                context,
                                context.getString(R.string.ac_toast_retry_disabled),
                                Toast.LENGTH_LONG,
                            )
                            return@StrategyRow
                        }
                        retryStrategy = opt.mode
                        scope.launch(Dispatchers.IO) { persistentState.retryStrategy = opt.mode }
                    },
                )
            }

            Spacer(Modifier.height(32.dp))
        }
    }
}

private data class StrategyOption(
    val mode: Int,
    @StringRes val labelRes: Int,
    @StringRes val descRes: Int,
    val isHybrid: Boolean = false,
)

/**
 * Mirrors `AntiCensorshipActivity.DialStrategies` for the dial modes
 * we surface on TV. Kept as raw `Settings.Split*` ints so that an
 * upstream rename of the enum doesn't break this screen — the int
 * contract is what the engine consumes.
 */
private val DialStrategyOptions = listOf(
    StrategyOption(
        mode = Settings.SplitAuto,
        labelRes = R.string.settings_ip_text_ipv46,
        descRes = R.string.ac_split_auto_desc,
    ),
    StrategyOption(
        mode = Settings.SplitTCP,
        labelRes = R.string.ac_split_tcp,
        descRes = R.string.ac_split_tcp_desc,
    ),
    StrategyOption(
        mode = Settings.SplitTCPOrTLS,
        labelRes = R.string.ac_split_tls,
        descRes = R.string.ac_split_tls_desc,
    ),
    StrategyOption(
        mode = Settings.SplitDesync,
        labelRes = R.string.ac_desync,
        descRes = R.string.ac_desync_desc,
    ),
    StrategyOption(
        mode = Settings.SplitAuto,
        labelRes = R.string.ac_tcp_proxy,
        descRes = R.string.ac_tcp_proxy_desc,
        isHybrid = true,
    ),
    StrategyOption(
        mode = Settings.SplitNever,
        labelRes = R.string.settings_app_list_default_app,
        descRes = R.string.ac_never_split_desc,
    ),
)

private val RetryStrategyOptions = listOf(
    StrategyOption(
        mode = Settings.RetryAfterSplit,
        labelRes = R.string.lbl_always,
        descRes = R.string.ac_retry_options_after_split_desc,
    ),
    StrategyOption(
        mode = Settings.RetryWithSplit,
        labelRes = R.string.settings_ip_text_ipv46,
        descRes = R.string.ac_retry_options_with_split_desc,
    ),
    StrategyOption(
        mode = Settings.RetryNever,
        labelRes = R.string.lbl_never,
        descRes = R.string.ac_retry_options_never_desc,
    ),
)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun StrategyRow(
    title: String,
    description: String,
    selected: Boolean,
    dimmed: Boolean = false,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.selectableRowColors(selected = selected),
        border = TvSurfaceStyles.interactiveBorder(),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .alpha(if (dimmed) 0.55f else 1f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
        ) {
            Box(modifier = Modifier.padding(end = TvSpacing.IconTextGap, top = 2.dp)) {
                Text(
                    text = if (selected) "●" else "○",
                    style = MaterialTheme.typography.titleLarge,
                )
            }
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    ),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}
