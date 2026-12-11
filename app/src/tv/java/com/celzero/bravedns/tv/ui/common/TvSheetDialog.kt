/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.common

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Border
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.rememberReducedMotion
import kotlinx.coroutines.launch

/**
 * Material You / M3 Expressive sheet dialog (`ExtraLarge` 32.dp corners on
 * `SurfaceContainerHigh` with physics spring scale/fade entrance).
 */
@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TvSheetDialog(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    confirmLabel: String? = null,
    onConfirm: (() -> Unit)? = null,
    dismissLabel: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    val scaleAnim = remember { Animatable(if (reducedMotion) 1f else 0.94f) }
    val alphaAnim = remember { Animatable(if (reducedMotion) 1f else 0f) }
    val initialFocus = remember { FocusRequester() }
    val hasConfirm = onConfirm != null && confirmLabel != null
    val hasActions = hasConfirm || dismissLabel != null

    LaunchedEffect(reducedMotion) {
        if (reducedMotion) {
            scaleAnim.snapTo(1f)
            alphaAnim.snapTo(1f)
        } else {
            launch { scaleAnim.animateTo(1f, TvMotion.expressive()) }
            launch { alphaAnim.animateTo(1f, TvMotion.quick()) }
        }
    }
    LaunchedEffect(hasActions) {
        if (hasActions) {
            runCatching { initialFocus.requestFocus() }
        }
    }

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
                border = Border(
                    border = BorderStroke(1.dp, TvColors.Border),
                    shape = TvShapes.ExtraLarge,
                ),
                modifier = modifier
                    .fillMaxWidth(0.58f)
                    .widthIn(min = 500.dp, max = 660.dp)
                    .graphicsLayer {
                        scaleX = scaleAnim.value
                        scaleY = scaleAnim.value
                        alpha = alphaAnim.value
                    },
            ) {
                Column(
                    modifier = Modifier.padding(28.dp),
                    verticalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
                ) {
                    Text(text = title, style = MaterialTheme.typography.headlineSmall)
                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
                    ) {
                        content()
                    }
                    if (hasActions) {
                        Spacer(Modifier.height(4.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
                            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                        ) {
                            if (hasConfirm) {
                                TvButton(
                                    text = confirmLabel!!,
                                    onClick = onConfirm!!,
                                    modifier = Modifier.focusRequester(initialFocus),
                                )
                            }
                            if (dismissLabel != null) {
                                TvButton(
                                    text = dismissLabel,
                                    onClick = onDismiss,
                                    containerColor = TvColors.SurfaceContainerHighest,
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                    modifier = if (!hasConfirm) {
                                        Modifier.focusRequester(initialFocus)
                                    } else {
                                        Modifier
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
