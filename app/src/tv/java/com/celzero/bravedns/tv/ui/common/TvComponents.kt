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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Glow
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSizes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.tv.ui.theme.rememberReducedMotion
import kotlin.math.sin

/**
 * Shared Obsidian Graphite widgets for the TV flavor.
 *
 * Screens prefer these primitives over raw tv-material components so
 * neutral surface hierarchy, crisp focus borders, restrained semantic colors,
 * and ten-foot legibility stay consistent across every destination.
 */

/**
 * Filled primary/secondary/destructive action button.
 *
 * Primary buttons step upward in luminance on focus (`#4CC3D4` → `#72D4E2`)
 * with a crisp `2.dp` `#F4F6F8` focus ring.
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

    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = ClickableSurfaceDefaults.shape(
            shape = TvShapes.Small,
            focusedShape = TvShapes.Small,
            pressedShape = TvShapes.Small,
            disabledShape = TvShapes.Small,
        ),
        scale = TvSurfaceStyles.expressiveScale(),
        glow = ClickableSurfaceDefaults.glow(
            glow = Glow.None,
            focusedGlow = Glow.None,
            pressedGlow = Glow.None,
        ),
        border = ClickableSurfaceDefaults.border(
            border = when {
                destructive -> Border(BorderStroke(1.dp, TvColors.Error.copy(alpha = 0.35f)), shape = TvShapes.Small)
                isCustomNeutralSurface -> Border(BorderStroke(1.dp, TvColors.Border), shape = TvShapes.Small)
                else -> Border.None
            },
            focusedBorder = Border(
                border = BorderStroke(2.dp, focusRingColor),
                shape = TvShapes.Small,
            ),
            pressedBorder = Border(
                border = BorderStroke(2.dp, focusRingColor),
                shape = TvShapes.Small,
            ),
        ),
        colors = if (destructive) {
            ClickableSurfaceDefaults.colors(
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
            ClickableSurfaceDefaults.colors(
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
        modifier = modifier.semantics { role = Role.Button },
    ) {
        Row(
            modifier = Modifier
                .align(Alignment.Center)
                .defaultMinSize(minWidth = 58.dp, minHeight = 40.dp)
                .padding(contentPadding),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    modifier = Modifier.size(TvSizes.LeadingIcon - 2.dp),
                )
                Spacer(Modifier.width(10.dp))
            }
            Text(
                text = text,
                style = textStyle,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Filter/selection chip for tabs, filters, and segmented pickers.
 *
 * Selected chips hold subtle teal containment (`PrimaryContainer` `#183036`);
 * focus lifts with a `2.dp` crisp neutral border.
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
    statusDotColor: Color? = null,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = TvSurfaceStyles.chipColors(selected = selected),
        border = TvSurfaceStyles.chipBorder(selected = selected, shape = TvShapes.Small),
        scale = TvSurfaceStyles.railItemScale(),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
        ) {
            AnimatedVisibility(
                visible = selected,
                enter = expandHorizontally(animationSpec = TvMotion.quick()) +
                    fadeIn(animationSpec = TvMotion.quick()),
                exit = shrinkHorizontally(animationSpec = TvMotion.quick()) +
                    fadeOut(animationSpec = TvMotion.quick()),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                }
            }
            Text(
                text = label,
                style = style.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                ),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            if (statusDotColor != null) {
                Spacer(Modifier.width(7.dp))
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .background(
                            color = statusDotColor,
                            shape = CircleShape,
                        ),
                )
            }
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
    fillMaxWidth: Boolean = true,
) {
    Row(
        modifier = modifier
            .then(if (fillMaxWidth) Modifier.fillMaxWidth() else Modifier)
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
 * Material You semantic status pill with animated tonal fill, border, and status dot.
 */
@Composable
fun TvStatusPill(
    text: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    severity: PillSeverity = PillSeverity.SUCCESS,
) {
    val targetContainer = when {
        !active || severity == PillSeverity.NEUTRAL -> TvColors.SurfaceContainerHigh
        severity == PillSeverity.WARNING -> TvColors.WarningContainer
        severity == PillSeverity.ERROR -> TvColors.ErrorContainer
        else -> TvColors.SuccessContainer
    }
    val targetContent = when {
        !active || severity == PillSeverity.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
        severity == PillSeverity.WARNING -> TvColors.OnWarningContainer
        severity == PillSeverity.ERROR -> TvColors.OnErrorContainer
        else -> TvColors.OnSuccessContainer
    }
    val targetDot = when {
        !active || severity == PillSeverity.NEUTRAL -> TvColors.DisabledContent
        severity == PillSeverity.WARNING -> TvColors.Warning
        severity == PillSeverity.ERROR -> TvColors.Error
        else -> TvColors.Success
    }
    val container by animateColorAsState(targetContainer, TvMotion.quick(), label = "pillBg")
    val content by animateColorAsState(targetContent, TvMotion.quick(), label = "pillFg")
    val dotColor by animateColorAsState(targetDot, TvMotion.quick(), label = "pillDot")

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .background(container, TvShapes.ExtraSmall)
            .border(
                width = 1.dp,
                color = if (!active || severity == PillSeverity.NEUTRAL) {
                    TvColors.BorderVariant
                } else {
                    dotColor.copy(alpha = 0.28f)
                },
                shape = TvShapes.ExtraSmall,
            )
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        TvStatusDot(color = dotColor, size = 7.dp)
        Spacer(Modifier.width(8.dp))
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
            containerColor = TvColors.SurfaceContainer,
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
                        tint = TvColors.OnSurfaceVariant.copy(alpha = if (dimmed) 0.5f else 1f),
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    text = label,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                        .copy(alpha = if (dimmed) 0.6f else 1f),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            Spacer(Modifier.height(TvSpacing.HeaderGap + 4.dp))
            AnimatedContent(
                targetState = value,
                transitionSpec = {
                    fadeIn(TvMotion.quick()) togetherWith fadeOut(TvMotion.quick())
                },
                label = "statValue",
            ) { currentValue ->
                Text(
                    text = currentValue,
                    color = (valueColor ?: MaterialTheme.colorScheme.onSurface)
                        .copy(alpha = if (dimmed) 0.6f else 1f),
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/**
 * Elevated neutral hero panel with hairline border.
 */
@Composable
fun TvHeroCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = TvShapes.ExtraLarge,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.ExtraLarge),
        modifier = modifier,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(TvSpacing.SectionGap),
        ) {
            content()
        }
    }
}

/**
 * Calm section header with optional trailing action slot.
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
            .padding(top = TvSpacing.GroupGap, bottom = TvSpacing.HeaderGap, start = 2.dp),
    ) {
        Text(
            text = text,
            color = TvColors.OnSurfaceVariant,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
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
    fillMaxWidth: Boolean = true,
) {
    TvChipRow(
        options = tabs,
        selected = selected,
        label = label,
        onSelect = onSelect,
        modifier = modifier,
        selectedFocusRequester = selectedFocusRequester,
        fillMaxWidth = fillMaxWidth,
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

/** Crisp solid semantic-status dot without artificial halo. */
@Composable
fun TvStatusDot(
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 8.dp,
) {
    val animatedColor by animateColorAsState(color, TvMotion.quick(), label = "statusDot")
    Box(
        modifier = modifier
            .size(size)
            .background(animatedColor, CircleShape),
    )
}

/**
 * Opaque neutral telemetry card inside the Home Hero's right-hand
 * status stack (DNS / Firewall / Proxy).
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
        modifier = modifier
            .fillMaxWidth()
            .background(TvColors.SurfaceContainer, TvShapes.Small)
            .border(1.dp, TvColors.BorderVariant, TvShapes.Small)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        TvStatusDot(color = dotColor)
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = label,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = value,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!detail.isNullOrBlank()) {
                Spacer(Modifier.height(1.dp))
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
 * Material You quick-action card for the Home shortcut row, with animated
 * trailing chevron nudge on D-pad focus.
 */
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
    TvQuickActionCardBody(
        title = title,
        accent = accent,
        onClick = onClick,
        modifier = modifier,
        accentContainer = accentContainer,
        enabled = enabled,
    ) { tint ->
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
    }
}

/**
 * Painter-backed overload of [TvQuickActionCard] so Home shortcuts can share the
 * exact vector drawables used by the left navigation rail.
 */
@Composable
fun TvQuickActionCard(
    icon: Painter,
    title: String,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accentContainer: Color = TvColors.SurfaceContainerHighest,
    enabled: Boolean = true,
) {
    TvQuickActionCardBody(
        title = title,
        accent = accent,
        onClick = onClick,
        modifier = modifier,
        accentContainer = accentContainer,
        enabled = enabled,
    ) { tint ->
        Icon(
            painter = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvQuickActionCardBody(
    title: String,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") accentContainer: Color = Color.Transparent,
    enabled: Boolean = true,
    iconContent: @Composable (tint: Color) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val chevronOffset by animateDpAsState(
        targetValue = if (focused) 3.dp else 0.dp,
        animationSpec = TvMotion.expressive(),
        label = "quickActionChevron",
    )
    val iconTint = when {
        !enabled -> TvColors.DisabledContent
        focused -> TvColors.OnSurface
        else -> accent
    }

    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
        colors = TvSurfaceStyles.rowColors(
            container = TvColors.SurfaceContainer,
            content = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Medium),
        modifier = modifier.onFocusChanged { focused = it.isFocused },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            iconContent(iconTint)
            Spacer(Modifier.width(TvSpacing.CardGap))
            Text(
                text = title,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    TvColors.DisabledContent
                },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = if (focused) TvColors.OnSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(18.dp)
                    .offset { IntOffset(chevronOffset.roundToPx(), 0) },
            )
        }
    }
}

/**
 * Compact straight-line shortcut button sharing [TvQuickActionCard]'s restrained
 * visual grammar, sized for single-row utility strips above dense TV screens.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvCompactShortcutCard(
    icon: ImageVector,
    title: String,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") accentContainer: Color = Color.Transparent,
    badge: String? = null,
    active: Boolean = false,
    enabled: Boolean = true,
) {
    val restingContainer = if (active) TvColors.SurfaceSelected else TvColors.SurfaceContainer
    val restingContent = MaterialTheme.colorScheme.onSurface
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = TvSurfaceStyles.rowColors(
            container = restingContainer,
            content = restingContent,
        ),
        border = TvSurfaceStyles.interactiveBorder(
            shape = TvShapes.Small,
            restingColor = if (active) TvColors.Border else TvColors.BorderVariant,
        ),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) accent else TvColors.DisabledContent,
                modifier = Modifier.size(18.dp),
            )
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
                            TvShapes.ExtraSmall,
                        )
                        .padding(horizontal = 8.dp, vertical = 2.dp),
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
 * One recent-activity event row (display-only) with crisp semantic tag.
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
            .background(TvColors.SurfaceContainerLow, TvShapes.Small)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Icon(
            imageVector = kindIcon,
            contentDescription = kind,
            tint = kindColor,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(TvSpacing.CardGap))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .background(kindColor.copy(alpha = 0.14f), TvShapes.ExtraSmall)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = kind,
                        color = kindColor,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.width(TvSpacing.HeaderGap))
                Text(
                    text = primary,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!secondary.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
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
 * High-performance single-canvas network-activity spline visualization
 * with physics-driven amplitude reveal and glowing endpoint markers.
 *
 * Uses [Modifier.drawWithCache] across Total (`Primary`), Allowed (`Success`),
 * and Blocked (`Warning`) series while respecting [rememberReducedMotion].
 */
@Composable
fun TvActivityWave(
    slots: List<ActivitySlot>,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val revealAnim = remember { Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(slots, reducedMotion) {
        if (reducedMotion) {
            revealAnim.snapTo(1f)
        } else {
            revealAnim.animateTo(1f, TvMotion.spatial())
        }
    }
    val reveal = revealAnim.value

    val summary = slots.fold(0L to 0L) { acc, slot ->
        acc.first + slot.allowed to acc.second + slot.blocked
    }
    val totalColor = TvColors.Primary
    val allowedColor = TvColors.Success
    val blockedColor = TvColors.Warning
    val guideColor = TvColors.BorderVariant.copy(alpha = 0.6f)
    val waveCd = stringResource(R.string.tv_home_wave_cd_fmt, summary.first, summary.second)

    Spacer(
        modifier = modifier
            .height(TvSizes.ActivityWaveCompositionHeight)
            .clearAndSetSemantics {
                contentDescription = waveCd
            }
            .drawWithCache {
                val w = size.width
                val h = size.height
                val strokePx = TvSizes.ActivityWaveStroke.toPx()
                val padX = strokePx * 2.5f
                val topPad = 12.dp.toPx()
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
                        val rawNorm = if (allQuiet) {
                            (0.06f + 0.028f * sin((t * 6.28318f) + idlePhase)) * maxScale
                        } else if (v <= 0L) {
                            0.038f * maxScale
                        } else {
                            ((v.toFloat() / sharedMax.toFloat()).coerceIn(0.06f, 1f)) * maxScale
                        }
                        val norm = rawNorm * reveal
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

                val totalFillColor = totalColor.copy(alpha = 0.08f)
                val allowedFillColor = allowedColor.copy(alpha = 0.06f)
                val blockedFillColor = blockedColor.copy(alpha = 0.07f)
                val lineStroke = Stroke(
                    width = strokePx,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                )
                val dotRadius = strokePx * 1.25f

                onDrawBehind {
                    for (step in 0..2) {
                        val gy = topPad + (usableH * step / 2f)
                        drawLine(
                            color = guideColor,
                            start = Offset(padX, gy),
                            end = Offset(w - padX, gy),
                            strokeWidth = 1.dp.toPx(),
                        )
                    }

                    drawPath(path = totalFill, color = totalFillColor)
                    drawPath(path = allowedFill, color = allowedFillColor)
                    drawPath(path = blockedFill, color = blockedFillColor)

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
        horizontalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap + 4.dp),
        modifier = modifier,
    ) {
        TvWaveLegendItem(label = stringResource(R.string.lbl_network), color = TvColors.Primary)
        TvWaveLegendItem(label = stringResource(R.string.lbl_allowed), color = TvColors.Success)
        TvWaveLegendItem(label = stringResource(R.string.lbl_blocked), color = TvColors.Warning)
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

/** Animates transitions between protection states. */
@Composable
fun AnimatedProtectionState(
    targetState: String,
    modifier: Modifier = Modifier,
    content: @Composable (String) -> Unit,
) {
    AnimatedContent(
        targetState = targetState,
        transitionSpec = {
            (fadeIn(animationSpec = TvMotion.quick()) + scaleIn(
                initialScale = 0.92f,
                animationSpec = TvMotion.expressive(),
            )) togetherWith fadeOut(animationSpec = TvMotion.quick())
        },
        label = "protectionState",
        modifier = modifier,
    ) { state ->
        content(state)
    }
}
