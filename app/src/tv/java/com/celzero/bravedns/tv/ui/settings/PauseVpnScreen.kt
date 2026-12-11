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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.MutableLiveData
import com.celzero.bravedns.R
import com.celzero.bravedns.service.BraveVPNService
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.service.PauseTimer
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.PillSeverity
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvStatusPill
import com.celzero.bravedns.tv.ui.common.rememberAsImmutableState
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvGradients
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import java.util.concurrent.TimeUnit

/**
 * Pause-VPN sub-screen — TV port of `PauseActivity`, reachable via
 * `NotificationHandlerActivity` (`settings/pause`) while paused.
 *
 * Home pauses directly using [PersistentState.pauseDurationMinutes];
 * this screen remains active so notification deep-links can inspect
 * or adjust an active pause countdown or start one from a preset.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun PauseVpnScreen() {
    val context = LocalContext.current
    val persistentState = koinInject<PersistentState>()
    val scope = rememberCoroutineScope()
    var preferredMinutes by remember {
        mutableIntStateOf(persistentState.pauseDurationMinutes.coerceAtLeast(1))
    }
    val connectionStatus by rememberAsImmutableState(
        liveData = VpnController.connectionStatus,
        initial = null,
    ) { it }
    val pauseObserver = remember {
        VpnController.getPauseCountDownObserver() ?: PauseTimer.getPauseCountDownObserver()
    }
    val remaining by rememberAsImmutableState(
        liveData = pauseObserver,
        initial = 0L,
    ) { it ?: 0L }
    val paused = VpnController.hasTunnel() && (
        connectionStatus == BraveVPNService.State.PAUSED ||
            (remaining > 0L && VpnController.isAppPaused())
        )

    TvScreenScaffold(
        title = stringResource(R.string.tv_pause_title),
        subtitle = stringResource(R.string.tv_pause_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (paused) {
                PausedCountdown(remainingMs = remaining)
            } else {
                PausePicker(
                    preferredMinutes = preferredMinutes,
                    onSelectMinutes = { mins ->
                        if (!VpnController.hasTunnel()) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.settings_socks5_vpn_disabled_error),
                                Toast.LENGTH_SHORT,
                            ).show()
                            return@PausePicker
                        }
                        preferredMinutes = mins
                        scope.launch(Dispatchers.IO) {
                            persistentState.pauseDurationMinutes = mins
                        }
                        VpnController.pauseApp()
                        PauseTimer.start(TimeUnit.MINUTES.toMillis(mins.toLong()))
                    },
                )
            }

            Spacer(Modifier.height(TvSpacing.RowGap))
            Text(
                text = stringResource(R.string.tv_pause_body),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PausePicker(
    preferredMinutes: Int,
    onSelectMinutes: (Int) -> Unit,
) {
    val presets = remember { listOf(5, 15, 30, 60) }
    Text(
        text = stringResource(R.string.tv_pause_choose_duration),
        style = MaterialTheme.typography.titleMedium,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
    ) {
        presets.forEach { mins ->
            val selected = mins == preferredMinutes
            Surface(
                onClick = { onSelectMinutes(mins) },
                shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Large),
                colors = TvSurfaceStyles.selectableRowColors(selected = selected),
                border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Large),
            ) {
                Box(modifier = Modifier.padding(horizontal = 28.dp, vertical = 18.dp)) {
                    Text(
                        text = stringResource(R.string.tv_time_mins_short_fmt, mins),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PausedCountdown(remainingMs: Long) {
    val minutes = TimeUnit.MILLISECONDS.toMinutes(remainingMs)
    val seconds = TimeUnit.MILLISECONDS.toSeconds(remainingMs) % 60
    val formatted = String.format("%02d:%02d", minutes, seconds)

    androidx.tv.material3.Surface(
        shape = TvShapes.ExtraLarge,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.ExtraLarge),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(brush = TvGradients.hero(), shape = TvShapes.ExtraLarge)
                .background(brush = TvGradients.heroAccent(), shape = TvShapes.ExtraLarge),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                TvStatusPill(
                    text = stringResource(R.string.tv_pause_pill),
                    active = true,
                    severity = PillSeverity.WARNING,
                )
                Spacer(Modifier.height(TvSpacing.GroupGap))
                AnimatedContent(
                    targetState = formatted,
                    transitionSpec = { fadeIn(TvMotion.quick()) togetherWith fadeOut(TvMotion.quick()) },
                    label = "pauseCountdown",
                ) { timeText ->
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.displayLarge,
                    )
                }
                Spacer(Modifier.height(20.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AdjustButton(
                        label = stringResource(R.string.tv_pause_minus_1m),
                        enabled = remainingMs > PauseTimer.PAUSE_VPN_EXTRA_MILLIS,
                    ) {
                        PauseTimer.subtractDuration(PauseTimer.PAUSE_VPN_EXTRA_MILLIS)
                    }
                    AdjustButton(
                        label = stringResource(R.string.tv_pause_plus_1m),
                        enabled = true,
                    ) {
                        PauseTimer.addDuration(PauseTimer.PAUSE_VPN_EXTRA_MILLIS)
                    }
                    Spacer(Modifier.width(TvSpacing.RowGap))
                    TvButton(
                        text = stringResource(R.string.tv_pause_resume_now),
                        leadingIcon = Icons.Filled.PlayCircleOutline,
                        destructive = false,
                        onClick = {
                            PauseTimer.stop()
                            VpnController.resumeApp()
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AdjustButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Pill),
        colors = TvSurfaceStyles.rowColors(
            container = TvColors.SurfaceContainer,
            content = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Pill),
    ) {
        Box(modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}
