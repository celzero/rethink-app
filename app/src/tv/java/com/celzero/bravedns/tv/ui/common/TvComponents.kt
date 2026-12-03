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

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvGradients
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSizes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import kotlin.math.sin

/**
 * Shared widgets for the TV flavor ("Cryptographic Iris & Pearl").
 *
 * Screens prefer these primitives over raw tv-material components so
 * surface hierarchy, pearl-lavender / pure-white focus rings, non-dimming
 * CTAs, and semantic telemetry stay consistent app-wide.
 */

/**
 * Filled primary/secondary/destructive action button.
 *
 * Primary buttons step UP in luminance on focus (`#9D8DF7` → `#B8ACFF`)
 * and acquire a crisp `2.dp` `#FFFFFF` focus ring so D-pad focus never dims
 * the primary CTA.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    leadingIcon: ImageVector? = null,
    containerColor: Color? = null,
    contentColor: Color? = null,
    focusedContainerColor: Color? = null,
    focusedContentColor: Color? = null,
    textStyle: TextStyle = MaterialTheme.typography.labelLarge,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
) {
    val isCustomNeutralSurface = containerColor != null && containerColor != TvColors.Primary
    val resolvedFocusContainer = focusedContainerColor ?: when {
        isCustomNeutralSurface -> TvColors.SurfaceFocused
        else -> TvColors.PrimaryBright
    }
    val resolvedFocusContent = focusedContentColor ?: when {
        isCustomNeutralSurface -> TvColors.OnSurface
        else -> TvColors.OnPrimaryBright
    }
    val focusRingColor = if (isCustomNeutralSurface && focusedContainerColor == null) {
        TvColors.FocusRing
    } else {
        TvColors.PrimaryFocusRing
    }

    Button(
        onClick = onClick,
        enabled = enabled,
        shape = ButtonDefaults.shape(shape = TvShapes.Medium),
        scale = ButtonDefaults.scale(
            scale = TvSizes.FocusScaleDown,
            focusedScale = TvSizes.FocusScaleUp,
            pressedScale = TvSizes.PressedScale,
        ),
        border = ButtonDefaults.border(
            border = if (isCustomNeutralSurface) {
                Border(BorderStroke(1.dp, TvColors.BorderVariant), shape = TvShapes.Medium)
            } else {
                Border.None
            },
            focusedBorder = Border(
                border = BorderStroke(2.dp, focusRingColor),
                shape = TvShapes.Medium,
            ),
            pressedBorder = Border(
                border = BorderStroke(2.dp, focusRingColor),
                shape = TvShapes.Medium,
            ),
        ),
        colors = if (destructive) {
            ButtonDefaults.colors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                focusedContainerColor = MaterialTheme.colorScheme.error,
                focusedContentColor = MaterialTheme.colorScheme.onError,
                pressedContainerColor = MaterialTheme.colorScheme.error,
                pressedContentColor = MaterialTheme.colorScheme.onError,
                disabledContainerColor = TvColors.DisabledContainer,
                disabledContentColor = TvColors.DisabledContent,
            )
        } else {
            ButtonDefaults.colors(
                containerColor = containerColor ?: MaterialTheme.colorScheme.primary,
                contentColor = contentColor ?: MaterialTheme.colorScheme.onPrimary,
                focusedContainerColor = resolvedFocusContainer,
                focusedContentColor = resolvedFocusContent,
                pressedContainerColor = resolvedFocusContainer,
                pressedContentColor = resolvedFocusContent,
                disabledContainerColor = TvColors.DisabledContainer,
                disabledContentColor = TvColors.DisabledContent,
            )
        },
        contentPadding = contentPadding,
        modifier = modifier,
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                modifier = Modifier.size(TvSizes.LeadingIcon - 6.dp),
            )
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = textStyle)
    }
}

/**
 * Shared pill selection chip for tabs, filters, and segmented pickers.
 * Selected chips rest on `PrimaryContainer` with a subtle border; D-pad focus
 * lifts to full `Primary` with a `2.dp` pearl-lavender ring.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvSelectableChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.labelLarge,
    enabled: Boolean = true,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Pill),
        colors = if (selected) {
            TvSurfaceStyles.railItemColors(selected = true)
        } else {
            TvSurfaceStyles.rowColors(
                container = TvColors.SurfaceContainer,
                content = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        border = TvSurfaceStyles.railItemBorder(selected = selected),
        modifier = modifier,
    ) {
        Box(modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
            Text(
                text = label,
                style = style.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                ),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Single-line horizontally scrollable row of [TvSelectableChip]s for
 * mutually-exclusive choices and protocol tabs. Keeps every chip composed
 * so [selectedFocusRequester] always resolves while scrolling focused
 * items smoothly into view on D-pad Left/Right without multi-line wrapping.
 */
@Composable
fun <T> TvChipRow(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    selectedFocusRequester: FocusRequester? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 2.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
    ) {
        options.forEach { option ->
            key(option) {
                val chipModifier = if (option == selected && selectedFocusRequester != null) {
                    Modifier.focusRequester(selectedFocusRequester)
                } else {
                    Modifier
                }
                TvSelectableChip(
                    label = label(option),
                    selected = option == selected,
                    onClick = { onSelect(option) },
                    modifier = chipModifier,
                )
            }
        }
    }
}

/**
 * Severity ramp for [TvStatusPill].
 */
enum class PillSeverity {
    SUCCESS,
    WARNING,
    ERROR,
    NEUTRAL,
}

/**
 * Semantic status pill for binary or degraded protection states.
 */
@Composable
fun TvStatusPill(
    text: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    severity: PillSeverity = PillSeverity.SUCCESS,
) {
    val container = when {
        !active || severity == PillSeverity.NEUTRAL -> TvColors.SurfaceContainerHigh
        severity == PillSeverity.WARNING -> TvColors.WarningContainer
        severity == PillSeverity.ERROR -> TvColors.ErrorContainer
        else -> TvColors.SuccessContainer
    }
    val content = when {
        !active || severity == PillSeverity.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
        severity == PillSeverity.WARNING -> TvColors.OnWarningContainer
        severity == PillSeverity.ERROR -> TvColors.OnErrorContainer
        else -> TvColors.OnSuccessContainer
    }
    Box(
        modifier = modifier
            .background(container, TvShapes.Pill)
            .padding(horizontal = TvSpacing.ContentHorizontal, vertical = 6.dp),
    ) {
        Text(
            text = text,
            color = content,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

/**
 * Layered stat tile for dashboards (non-focusable display).
 */
@Composable
fun TvStatTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    dimmed: Boolean = false,
    valueColor: Color? = null,
) {
    Surface(
        shape = TvShapes.Medium,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Medium),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = TvSpacing.ContentHorizontal,
                    vertical = TvSpacing.ContentVertical,
                ),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                            .copy(alpha = if (dimmed) 0.5f else 1f),
                        modifier = Modifier.size(TvSizes.RailIcon + 2.dp),
                    )
                    Spacer(Modifier.width(TvSpacing.HeaderGap))
                }
                Text(
                    text = label,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                        .copy(alpha = if (dimmed) 0.6f else 1f),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            Spacer(Modifier.height(TvSpacing.HeaderGap + 4.dp))
            Text(
                text = value,
                color = (valueColor ?: MaterialTheme.colorScheme.onSurface)
                    .copy(alpha = if (dimmed) 0.6f else 1f),
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/**
 * Hero panel with subtle iris-to-graphite gradient wash and hairline border.
 */
@Composable
fun TvHeroCard(
    modifier: Modifier = Modifier,
    brush: Brush = TvGradients.hero(),
    content: @Composable () -> Unit,
) {
    Surface(
        shape = TvShapes.ExtraLarge,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceCard,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.ExtraLarge),
        modifier = modifier,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(brush, TvShapes.ExtraLarge),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(TvSpacing.SectionGap),
            ) {
                content()
            }
        }
    }
}

/**
 * Uppercase primary-toned section header with optional trailing slot.
 */
@Composable
fun TvSectionHeader(
    text: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .padding(top = TvSpacing.GroupGap, bottom = TvSpacing.HeaderGap, start = 4.dp),
    ) {
        Text(
            text = text.uppercase(),
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) {
            trailing()
        }
    }
}

/**
 * Primary-navigation tabs rendered as a row of shared selection chips.
 */
@Composable
fun <T> TvTabRow(
    tabs: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    selectedFocusRequester: FocusRequester? = null,
) {
    TvChipRow(
        options = tabs,
        selected = selected,
        label = label,
        onSelect = onSelect,
        modifier = modifier,
        selectedFocusRequester = selectedFocusRequester,
    )
}

/** Small check icon badge used inside status rows. */
@Composable
internal fun TvCheckBadge(
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .background(TvColors.Success, TvShapes.Pill),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.Check,
            contentDescription = null,
            tint = TvColors.OnSuccess,
            modifier = Modifier
                .padding(4.dp)
                .size(20.dp),
        )
    }
}

/** Small circular semantic-status indicator (active/off/attention). */
@Composable
fun TvStatusDot(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(10.dp)
            .background(color, TvShapes.Pill),
    )
}

/**
 * Compact label/value row with a semantic dot — the hero's right-hand
 * status modules (DNS / Firewall / Proxy).
 */
@Composable
fun TvStatusModule(
    label: String,
    value: String,
    dotColor: Color,
    modifier: Modifier = Modifier,
    detail: String? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier,
    ) {
        TvStatusDot(color = dotColor)
        Spacer(Modifier.width(TvSpacing.HeaderGap / 2))
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = label,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                )
                Spacer(Modifier.width(TvSpacing.HeaderGap / 2))
                Text(
                    text = value,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Quick-action card for the Home shortcut row.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvQuickActionCard(
    icon: ImageVector,
    title: String,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accentContainer: Color = TvColors.SurfaceContainerHighest,
    enabled: Boolean = true,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Panel),
        colors = TvSurfaceStyles.rowColors(
            container = TvColors.SurfaceContainer,
            content = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Panel),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .background(
                        if (enabled) accentContainer else TvColors.DisabledContainer,
                        TvShapes.Medium,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (enabled) accent else TvColors.DisabledContent,
                    modifier = Modifier.size(24.dp),
                )
            }
            Spacer(Modifier.width(TvSpacing.CardGap))
            Text(
                text = title,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    TvColors.DisabledContent
                },
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Compact straight-line shortcut button sharing [TvQuickActionCard]'s visual
 * grammar (neutral elevated card with a tinted icon badge), sized for
 * single-row utility strips above primary content on dense TV screens
 * (e.g., RPN Locations and DNS).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvCompactShortcutCard(
    icon: ImageVector,
    title: String,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accentContainer: Color = TvColors.SurfaceContainerHighest,
    badge: String? = null,
    active: Boolean = false,
    enabled: Boolean = true,
) {
    val restingContainer = if (active) TvColors.PrimaryContainer else TvColors.SurfaceContainer
    val restingContent = if (active) TvColors.OnPrimaryContainer else MaterialTheme.colorScheme.onSurface
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Panel),
        colors = TvSurfaceStyles.rowColors(
            container = restingContainer,
            content = restingContent,
        ),
        border = TvSurfaceStyles.interactiveBorder(
            shape = TvShapes.Panel,
            restingColor = if (active) TvColors.Border else TvColors.BorderVariant,
        ),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .background(
                        if (enabled) accentContainer else TvColors.DisabledContainer,
                        TvShapes.Small,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (enabled) accent else TvColors.DisabledContent,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            if (!badge.isNullOrBlank()) {
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .background(
                            if (active) TvColors.SuccessContainer else TvColors.SurfaceContainerHigh,
                            TvShapes.Pill,
                        )
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = badge,
                        color = if (active) TvColors.Success else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

/**
 * Formats a server link speed given in Mbps into human-readable Mbps / Gbps
 * (e.g. `10000` → `"10 Gbps"`, `2500` → `"2.5 Gbps"`, `1000` → `"1 Gbps"`, `500` → `"500 Mbps"`).
 */
fun formatLinkSpeedMbps(linkMbps: Int): String {
    if (linkMbps <= 0) return ""
    return if (linkMbps >= 1_000) {
        val gbps = linkMbps / 1_000.0
        if (gbps % 1.0 == 0.0) {
            "${gbps.toInt()} Gbps"
        } else {
            java.lang.String.format(java.util.Locale.US, "%.1f Gbps", gbps)
        }
    } else {
        "$linkMbps Mbps"
    }
}

/**
 * One recent-activity event row (display-only).
 */
@Composable
fun TvEventRow(
    kind: String,
    primary: String,
    secondary: String?,
    time: String,
    kindColor: Color,
    kindIcon: ImageVector,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = TvSpacing.RowGap),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(kindColor.copy(alpha = 0.16f), TvShapes.Small),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = kindIcon,
                contentDescription = kind,
                tint = kindColor,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.width(TvSpacing.CardGap))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = kind,
                    color = kindColor,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(TvSpacing.HeaderGap))
                Text(
                    text = primary,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!secondary.isNullOrBlank()) {
                Text(
                    text = secondary,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(TvSpacing.CardGap))
        Text(
            text = time,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

/**
 * One slot of the network-activity visualization: the per-bucket
 * counts merged across the connection and DNS log tables.
 */
data class ActivitySlot(
    val allowed: Long,
    val blocked: Long,
)

/**
 * High-performance single-canvas network-activity spline visualization.
 *
 * Replaces 36 separate `LinearWavyProgressIndicator` layout/draw nodes
 * with one [Modifier.drawWithCache] canvas that caches smooth cubic Bezier
 * stroke and gradient-area [Path]s across Total (`Primary`), Allowed
 * (`Success`), and Blocked (`Warning`) series. Zero layout children and
 * zero per-frame allocations during D-pad scrolling.
 */
@Composable
fun TvActivityWave(
    slots: List<ActivitySlot>,
    modifier: Modifier = Modifier,
) {
    val summary = slots.fold(0L to 0L) { acc, slot ->
        acc.first + slot.allowed to acc.second + slot.blocked
    }
    val totalColor = TvColors.Primary
    val allowedColor = TvColors.Success
    val blockedColor = TvColors.Warning
    val guideColor = TvColors.BorderVariant.copy(alpha = 0.55f)

    Spacer(
        modifier = modifier
            .height(TvSizes.ActivityWaveCompositionHeight)
            .clearAndSetSemantics {
                contentDescription =
                    "Network activity: ${summary.first} allowed, " +
                        "${summary.second} blocked in the selected window"
            }
            .drawWithCache {
                val w = size.width
                val h = size.height
                val strokePx = TvSizes.ActivityWaveStroke.toPx()
                val padX = strokePx * 2f
                val topPad = 10.dp.toPx()
                val bottomY = (h - 8.dp.toPx()).coerceAtLeast(topPad + 8f)
                val usableH = (bottomY - topPad).coerceAtLeast(8f)
                val usableW = (w - padX * 2f).coerceAtLeast(8f)

                val bucketCount = slots.size.coerceAtLeast(2)
                val totals = if (slots.isEmpty()) List(bucketCount) { 0L } else slots.map { it.allowed + it.blocked }
                val allowed = if (slots.isEmpty()) List(bucketCount) { 0L } else slots.map { it.allowed }
                val blocked = if (slots.isEmpty()) List(bucketCount) { 0L } else slots.map { it.blocked }
                val sharedMax = totals.maxOrNull()?.coerceAtLeast(1L) ?: 1L
                val allQuiet = (totals.maxOrNull() ?: 0L) == 0L

                fun buildSeriesPaths(
                    values: List<Long>,
                    maxScale: Float,
                    idlePhase: Float,
                ): Triple<Path, Path, Offset> {
                    val count = values.size.coerceAtLeast(2)
                    val pts = ArrayList<Offset>(count)
                    for (i in 0 until count) {
                        val t = i.toFloat() / (count - 1).toFloat()
                        val x = padX + t * usableW
                        val v = values.getOrElse(i) { 0L }
                        val norm = if (allQuiet) {
                            (0.06f + 0.025f * sin((t * 6.28318f) + idlePhase)) * maxScale
                        } else if (v <= 0L) {
                            0.035f * maxScale
                        } else {
                            ((v.toFloat() / sharedMax.toFloat()).coerceIn(0.06f, 1f)) * maxScale
                        }
                        val y = bottomY - norm * usableH
                        pts.add(Offset(x, y))
                    }

                    val strokePath = Path()
                    strokePath.moveTo(pts[0].x, pts[0].y)
                    for (i in 0 until pts.size - 1) {
                        val p0 = pts[i]
                        val p1 = pts[i + 1]
                        val midX = (p0.x + p1.x) * 0.5f
                        strokePath.cubicTo(midX, p0.y, midX, p1.y, p1.x, p1.y)
                    }

                    val fillPath = Path()
                    fillPath.addPath(strokePath)
                    fillPath.lineTo(pts.last().x, bottomY)
                    fillPath.lineTo(pts.first().x, bottomY)
                    fillPath.close()

                    return Triple(strokePath, fillPath, pts.last())
                }

                val (totalLine, totalFill, totalEnd) = buildSeriesPaths(totals, 0.94f, 0f)
                val (allowedLine, allowedFill, allowedEnd) = buildSeriesPaths(allowed, 0.78f, 1.4f)
                val (blockedLine, blockedFill, blockedEnd) = buildSeriesPaths(blocked, 0.62f, 2.8f)

                val totalBrush = Brush.verticalGradient(
                    colors = listOf(totalColor.copy(alpha = 0.22f), Color.Transparent),
                    startY = topPad,
                    endY = bottomY,
                )
                val allowedBrush = Brush.verticalGradient(
                    colors = listOf(allowedColor.copy(alpha = 0.16f), Color.Transparent),
                    startY = topPad,
                    endY = bottomY,
                )
                val blockedBrush = Brush.verticalGradient(
                    colors = listOf(blockedColor.copy(alpha = 0.18f), Color.Transparent),
                    startY = topPad,
                    endY = bottomY,
                )
                val lineStroke = Stroke(
                    width = strokePx,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                )
                val dotRadius = strokePx * 1.35f

                onDrawBehind {
                    // Subtle reference grid hairlines for 10-foot readability.
                    for (step in 0..2) {
                        val gy = topPad + (usableH * step / 2f)
                        drawLine(
                            color = guideColor,
                            start = Offset(padX, gy),
                            end = Offset(w - padX, gy),
                            strokeWidth = 1.dp.toPx(),
                        )
                    }

                    drawPath(path = totalFill, brush = totalBrush)
                    drawPath(path = allowedFill, brush = allowedBrush)
                    drawPath(path = blockedFill, brush = blockedBrush)

                    drawPath(path = totalLine, color = totalColor, style = lineStroke)
                    drawPath(path = allowedLine, color = allowedColor, style = lineStroke)
                    drawPath(path = blockedLine, color = blockedColor, style = lineStroke)

                    drawCircle(color = totalColor, radius = dotRadius, center = totalEnd)
                    drawCircle(color = allowedColor, radius = dotRadius, center = allowedEnd)
                    drawCircle(color = blockedColor, radius = dotRadius, center = blockedEnd)
                }
            },
    )
}

/**
 * Compact one-row legend for [TvActivityWave]: colored dot + label per series.
 */
@Composable
fun TvWaveLegend(modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
        modifier = modifier,
    ) {
        TvWaveLegendItem(label = "Network", color = TvColors.Primary)
        TvWaveLegendItem(label = "Allowed", color = TvColors.Success)
        TvWaveLegendItem(label = "Blocked", color = TvColors.Warning)
    }
}

@Composable
private fun TvWaveLegendItem(label: String, color: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        TvStatusDot(color = color)
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

/**
 * Hero state wrapper: cross-fades between protection states.
 */
@Composable
fun AnimatedProtectionState(
    targetState: String,
    modifier: Modifier = Modifier,
    content: @Composable (String) -> Unit,
) {
    AnimatedContent(
        targetState = targetState,
        transitionSpec = {
            (fadeIn(animationSpec = tween(180)) + scaleIn(
                initialScale = 0.96f,
                animationSpec = tween(180),
            )) togetherWith fadeOut(animationSpec = tween(120))
        },
        label = "protectionState",
        modifier = modifier,
    ) { state ->
        content(state)
    }
}
