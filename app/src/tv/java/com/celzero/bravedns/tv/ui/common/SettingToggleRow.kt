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

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Switch
import androidx.tv.material3.SwitchDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSizes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles

/**
 * A focusable, click-to-toggle Material You setting row used by Firewall
 * and Settings screens.
 *
 * Features a tonal squircle icon badge that animates between neutral
 * `SurfaceContainerHighest` and `PrimaryContainer` when toggled, subtle
 * container tinting when active, and M3 Expressive corner morphing on focus.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun SettingToggleRow(
    title: String,
    description: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
    leadingIconRes: Int? = null,
    modifier: Modifier = Modifier,
) {
    val badgeBg by animateColorAsState(
        targetValue = when {
            !enabled -> TvColors.DisabledContainer
            checked -> TvColors.PrimaryContainer
            else -> TvColors.SurfaceContainerHighest
        },
        animationSpec = TvMotion.quick(),
        label = "toggleBadgeBg",
    )
    val badgeTint by animateColorAsState(
        targetValue = when {
            !enabled -> TvColors.DisabledContent
            checked -> TvColors.PrimaryBright
            else -> TvColors.Primary
        },
        animationSpec = TvMotion.quick(),
        label = "toggleBadgeTint",
    )

    Surface(
        onClick = { onCheckedChange(!checked) },
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.checkedRowColors(checked),
        border = TvSurfaceStyles.interactiveBorder(
            restingColor = if (checked) TvColors.Primary.copy(alpha = 0.36f) else TvColors.BorderVariant,
        ),
        scale = TvSurfaceStyles.expressiveScale(),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = TvSpacing.RowGap / 2 + 2.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = TvSpacing.ContentHorizontal,
                    vertical = TvSpacing.ContentVertical,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingIcon != null || leadingIconRes != null) {
                Box(
                    modifier = Modifier
                        .size(TvSizes.LeadingIconBadge)
                        .background(badgeBg, TvShapes.Small),
                    contentAlignment = Alignment.Center,
                ) {
                    if (leadingIcon != null) {
                        Icon(
                            imageVector = leadingIcon,
                            contentDescription = null,
                            tint = badgeTint,
                            modifier = Modifier.size(TvSizes.LeadingIcon),
                        )
                    } else if (leadingIconRes != null) {
                        Icon(
                            painter = painterResource(leadingIconRes),
                            contentDescription = null,
                            tint = badgeTint,
                            modifier = Modifier.size(TvSizes.LeadingIcon),
                        )
                    }
                }
                Spacer(Modifier.width(TvSpacing.IconTextGap))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                )
                if (!description.isNullOrBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = description,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            Spacer(Modifier.width(TvSpacing.ContentHorizontal))
            Switch(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = TvColors.OnPrimary,
                    checkedTrackColor = TvColors.Primary,
                    checkedBorderColor = TvColors.PrimaryBright,
                    uncheckedThumbColor = TvColors.OnSurfaceVariant,
                    uncheckedTrackColor = TvColors.SurfaceContainerHighest,
                    uncheckedBorderColor = TvColors.Border,
                ),
            )
        }
    }
}

/**
 * Material You group header for a stack of [SettingToggleRow]s, paired with
 * a leading aurora-sky accent bar.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun SettingSectionHeader(text: String, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .padding(top = TvSpacing.GroupGap, bottom = TvSpacing.HeaderGap, start = 2.dp),
    ) {
        Box(
            modifier = Modifier
                .width(4.dp)
                .height(16.dp)
                .background(MaterialTheme.colorScheme.primary, TvShapes.Pill),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = text.uppercase(),
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
