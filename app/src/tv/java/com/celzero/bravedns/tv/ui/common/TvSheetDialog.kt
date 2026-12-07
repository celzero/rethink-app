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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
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
@OptIn(ExperimentalTvMaterial3Api::class)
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

    LaunchedEffect(reducedMotion) {
        if (reducedMotion) {
            scaleAnim.snapTo(1f)
            alphaAnim.snapTo(1f)
        } else {
            launch { scaleAnim.animateTo(1f, TvMotion.expressive()) }
            launch { alphaAnim.animateTo(1f, TvMotion.quick()) }
        }
    }

    Dialog(onDismissRequest = onDismiss) {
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
                .fillMaxWidth()
                .padding(horizontal = 48.dp)
                .graphicsLayer {
                    scaleX = scaleAnim.value
                    scaleY = scaleAnim.value
                    alpha = alphaAnim.value
                },
        ) {
            Column(
                modifier = Modifier
                    .padding(28.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
            ) {
                Text(text = title, style = MaterialTheme.typography.headlineSmall)
                content()
                if (onConfirm != null && confirmLabel != null || dismissLabel != null) {
                    Spacer(Modifier.height(4.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onConfirm != null && confirmLabel != null) {
                            TvButton(text = confirmLabel, onClick = onConfirm)
                        }
                        if (dismissLabel != null) {
                            TvButton(
                                text = dismissLabel,
                                onClick = onDismiss,
                                containerColor = TvColors.SurfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}
