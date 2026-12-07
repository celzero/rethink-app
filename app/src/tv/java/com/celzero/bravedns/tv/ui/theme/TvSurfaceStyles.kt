/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceBorder
import androidx.tv.material3.ClickableSurfaceColors
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ClickableSurfaceGlow
import androidx.tv.material3.ClickableSurfaceScale
import androidx.tv.material3.ClickableSurfaceShape
import androidx.tv.material3.Glow
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceColors
import androidx.tv.material3.SurfaceDefaults

/**
 * Shared Material You / M3 Expressive surface styles for the TV dark theme.
 *
 * Every focusable card, row, button, chip, and rail item pulls its colors,
 * shape-morphing rules, glows, and borders from here so D-pad focus feedback
 * (`#1E2F4C` sapphire lift + crisp `2.dp` `#D9F2FF` ice-sky focus ring +
 * subtle corner morph & scale) stays unmistakable across 10-foot displays.
 */
object TvSurfaceStyles {

    /**
     * Wrap a resting shape into a Material 3 Expressive morphing clickable-surface
     * shape bundle (corners subtly expand on focus and tighten on press).
     */
    @Composable
    fun interactiveShape(
        shape: Shape = TvShapes.Medium,
        focusedShape: Shape = TvShapes.morphedFocusShape(shape),
        pressedShape: Shape = TvShapes.morphedPressShape(shape),
    ): ClickableSurfaceShape = ClickableSurfaceDefaults.shape(
        shape = shape,
        focusedShape = focusedShape,
        pressedShape = pressedShape,
        disabledShape = shape,
    )

    /**
     * Standard interactive card: `#141E30` resting card with `#1E2F4C`
     * midnight-azure lift on focus and `#0E3B54` press feedback.
     */
    @Composable
    fun interactiveColors(
        container: Color = TvColors.SurfaceCard,
        content: Color = TvColors.OnSurface,
    ): ClickableSurfaceColors = ClickableSurfaceDefaults.colors(
        containerColor = container,
        contentColor = content,
        focusedContainerColor = TvColors.SurfaceFocused,
        focusedContentColor = TvColors.OnSurface,
        pressedContainerColor = TvColors.PrimaryContainer,
        pressedContentColor = TvColors.OnPrimaryContainer,
        disabledContainerColor = TvColors.DisabledContainer,
        disabledContentColor = TvColors.DisabledContent,
    )

    /**
     * Interactive row inside a screen or group: `#141E30` at rest,
     * lifting cleanly to `#1E2F4C` with crisp `#EDF3FC` primary ink on focus.
     */
    @Composable
    fun rowColors(
        container: Color = MaterialTheme.colorScheme.surfaceVariant,
        content: Color = MaterialTheme.colorScheme.onSurface,
    ): ClickableSurfaceColors = ClickableSurfaceDefaults.colors(
        containerColor = container,
        contentColor = content,
        focusedContainerColor = TvColors.SurfaceFocused,
        focusedContentColor = TvColors.OnSurface,
        pressedContainerColor = TvColors.PrimaryContainer,
        pressedContentColor = TvColors.OnPrimaryContainer,
        disabledContainerColor = TvColors.DisabledContainer,
        disabledContentColor = TvColors.DisabledContent,
    )

    /**
     * Toggleable settings/firewall row: subtly tints active (`checked = true`)
     * rows with Material You tonal containment while lifting cleanly on focus.
     */
    @Composable
    fun checkedRowColors(checked: Boolean): ClickableSurfaceColors =
        ClickableSurfaceDefaults.colors(
            containerColor = if (checked) {
                TvColors.PrimaryContainer.copy(alpha = 0.42f)
            } else {
                TvColors.SurfaceContainer
            },
            contentColor = TvColors.OnSurface,
            focusedContainerColor = TvColors.SurfaceFocused,
            focusedContentColor = TvColors.OnSurface,
            pressedContainerColor = TvColors.PrimaryContainer,
            pressedContentColor = TvColors.OnPrimaryContainer,
            disabledContainerColor = TvColors.DisabledContainer,
            disabledContentColor = TvColors.DisabledContent,
        )

    /**
     * Selectable list row (e.g. active resolver, relay, or country row):
     * selected items rest on `#0E3B54` (`PrimaryContainer`) and lift brighter
     * on focus so focused+selected is never indistinguishable from resting+selected.
     */
    @Composable
    fun selectableRowColors(selected: Boolean): ClickableSurfaceColors =
        ClickableSurfaceDefaults.colors(
            containerColor = if (selected) TvColors.PrimaryContainer else TvColors.SurfaceVariant,
            contentColor = if (selected) TvColors.OnPrimaryContainer else TvColors.OnSurface,
            focusedContainerColor = if (selected) TvColors.Primary else TvColors.SurfaceFocused,
            focusedContentColor = if (selected) TvColors.OnPrimary else TvColors.OnSurface,
            pressedContainerColor = TvColors.Primary,
            pressedContentColor = TvColors.OnPrimary,
            disabledContainerColor = TvColors.DisabledContainer,
            disabledContentColor = TvColors.DisabledContent,
        )

    /**
     * Primary CTA surface colors: `#6CD2FF` at rest → `#9FE4FF` on focus
     * (never dims into dark `primaryContainer` when focused).
     */
    @Composable
    fun primaryButtonColors(): ClickableSurfaceColors =
        ClickableSurfaceDefaults.colors(
            containerColor = TvColors.Primary,
            contentColor = TvColors.OnPrimary,
            focusedContainerColor = TvColors.PrimaryBright,
            focusedContentColor = TvColors.OnPrimaryBright,
            pressedContainerColor = TvColors.PrimaryBright,
            pressedContentColor = TvColors.OnPrimaryBright,
            disabledContainerColor = TvColors.DisabledContainer,
            disabledContentColor = TvColors.DisabledContent,
        )

    /**
     * Secondary action button surface colors.
     */
    @Composable
    fun secondaryButtonColors(): ClickableSurfaceColors =
        ClickableSurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerHigh,
            contentColor = TvColors.OnSurface,
            focusedContainerColor = TvColors.SurfaceFocused,
            focusedContentColor = TvColors.OnSurface,
            pressedContainerColor = TvColors.PrimaryContainer,
            pressedContentColor = TvColors.OnPrimaryContainer,
            disabledContainerColor = TvColors.DisabledContainer,
            disabledContentColor = TvColors.DisabledContent,
        )

    /**
     * Destructive CTA surface colors: restrained coral container at rest,
     * full coral alert fill on focus.
     */
    @Composable
    fun destructiveButtonColors(): ClickableSurfaceColors =
        ClickableSurfaceDefaults.colors(
            containerColor = TvColors.ErrorContainer,
            contentColor = TvColors.OnErrorContainer,
            focusedContainerColor = TvColors.Error,
            focusedContentColor = TvColors.OnError,
            pressedContainerColor = TvColors.Error,
            pressedContentColor = TvColors.OnError,
            disabledContainerColor = TvColors.DisabledContainer,
            disabledContentColor = TvColors.DisabledContent,
        )

    /**
     * Permanent nav-rail & pill-chip colors. Unselected rail items sit quietly
     * on the rail plane; selected items hold `#0E3B54` (`PrimaryContainer`);
     * focus lifts to full `#6CD2FF` (`Primary`) with `#003549` ink.
     */
    @Composable
    fun railItemColors(selected: Boolean): ClickableSurfaceColors =
        ClickableSurfaceDefaults.colors(
            containerColor = if (selected) TvColors.PrimaryContainer else TvColors.Surface,
            contentColor = if (selected) TvColors.OnPrimaryContainer else TvColors.OnSurfaceVariant,
            focusedContainerColor = TvColors.Primary,
            focusedContentColor = TvColors.OnPrimary,
            pressedContainerColor = TvColors.PrimaryBright,
            pressedContentColor = TvColors.OnPrimaryBright,
            disabledContainerColor = TvColors.DisabledContainer,
            disabledContentColor = TvColors.DisabledContent,
        )

    /**
     * Standard interactive border matched to M3 Expressive shape morphing:
     * quiet `1.dp` `#22314A` hairline at rest, crisp `2.dp` `#D9F2FF` ice-sky ring on focus.
     */
    @Composable
    fun interactiveBorder(
        shape: Shape = TvShapes.Medium,
        restingColor: Color = TvColors.BorderVariant,
        focusedShape: Shape = TvShapes.morphedFocusShape(shape),
        pressedShape: Shape = TvShapes.morphedPressShape(shape),
    ): ClickableSurfaceBorder = ClickableSurfaceDefaults.border(
        border = Border(
            border = BorderStroke(1.dp, restingColor),
            shape = shape,
        ),
        focusedBorder = Border(
            border = BorderStroke(2.dp, TvColors.FocusRing),
            shape = focusedShape,
        ),
        pressedBorder = Border(
            border = BorderStroke(2.dp, TvColors.PrimaryBright),
            shape = pressedShape,
        ),
        disabledBorder = Border(
            border = BorderStroke(1.dp, TvColors.BorderVariant.copy(alpha = 0.35f)),
            shape = shape,
        ),
    )

    /**
     * Border for primary / destructive filled CTAs: clean borderless fill at
     * rest, crisp `2.dp` `#FFFFFF` ring on focus matching morphed shape.
     */
    @Composable
    fun primaryButtonBorder(
        shape: Shape = TvShapes.Medium,
        focusedShape: Shape = TvShapes.morphedFocusShape(shape),
        pressedShape: Shape = TvShapes.morphedPressShape(shape),
    ): ClickableSurfaceBorder = ClickableSurfaceDefaults.border(
        border = Border.None,
        focusedBorder = Border(
            border = BorderStroke(2.dp, TvColors.PrimaryFocusRing),
            shape = focusedShape,
        ),
        pressedBorder = Border(
            border = BorderStroke(2.dp, TvColors.PrimaryFocusRing),
            shape = pressedShape,
        ),
    )

    /**
     * Pill border for nav-rail items and [com.celzero.bravedns.tv.ui.common.TvSelectableChip].
     */
    @Composable
    fun railItemBorder(selected: Boolean): ClickableSurfaceBorder =
        ClickableSurfaceDefaults.border(
            border = if (selected) {
                Border(
                    border = BorderStroke(1.dp, TvColors.Primary.copy(alpha = 0.45f)),
                    shape = TvShapes.Pill,
                )
            } else {
                Border.None
            },
            focusedBorder = Border(
                border = BorderStroke(2.dp, TvColors.FocusRing),
                shape = TvShapes.Pill,
            ),
            pressedBorder = Border(
                border = BorderStroke(2.dp, TvColors.PrimaryFocusRing),
                shape = TvShapes.Pill,
            ),
        )

    /** Subtle `1.028f` focus scale with tactile `0.982f` press-in. */
    fun expressiveScale(): ClickableSurfaceScale = ClickableSurfaceDefaults.scale(
        scale = TvSizes.FocusScaleDown,
        focusedScale = TvSizes.FocusScaleUp,
        pressedScale = TvSizes.PressedScale,
    )

    /** Restrained aurora-sky focus halo supporting the crisp ice-sky border. */
    @Composable
    fun expressiveGlow(): ClickableSurfaceGlow {
        val focusGlow = Glow(
            elevationColor = TvColors.FocusGlowScrim,
            elevation = TvElevation.FocusGlow,
        )
        return ClickableSurfaceDefaults.glow(
            glow = Glow.None,
            focusedGlow = focusGlow,
            pressedGlow = focusGlow,
        )
    }

    /** Static (non-clickable) surface defaults on the card tone. */
    @Composable
    fun cardColors(): SurfaceColors = SurfaceDefaults.colors(
        containerColor = TvColors.SurfaceCard,
        contentColor = TvColors.OnSurface,
    )

    /** Static (non-clickable) subtle 1.dp hairline border. */
    fun cardBorder(shape: Shape = TvShapes.Medium): Border = Border(
        border = BorderStroke(1.dp, TvColors.BorderVariant),
        shape = shape,
    )

    /** Dark-palette defaults for TV [OutlinedTextField]s. */
    @Composable
    fun outlinedTextFieldColors() = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
        focusedTextColor = TvColors.OnSurface,
        unfocusedTextColor = TvColors.OnSurface,
        disabledTextColor = TvColors.DisabledContent,
        errorTextColor = TvColors.OnSurface,
        focusedContainerColor = TvColors.SurfaceContainerLow,
        unfocusedContainerColor = TvColors.SurfaceContainerLowest,
        disabledContainerColor = TvColors.DisabledContainer,
        errorContainerColor = TvColors.SurfaceContainerLow,
        cursorColor = TvColors.Primary,
        errorCursorColor = TvColors.Error,
        focusedBorderColor = TvColors.Primary,
        unfocusedBorderColor = TvColors.Border,
        disabledBorderColor = TvColors.BorderVariant.copy(alpha = 0.45f),
        errorBorderColor = TvColors.Error,
        focusedLabelColor = TvColors.PrimaryBright,
        unfocusedLabelColor = TvColors.OnSurfaceVariant,
        disabledLabelColor = TvColors.DisabledContent,
        errorLabelColor = TvColors.Error,
        focusedPlaceholderColor = TvColors.OnSurfaceVariant.copy(alpha = 0.75f),
        unfocusedPlaceholderColor = TvColors.OnSurfaceVariant.copy(alpha = 0.68f),
        disabledPlaceholderColor = TvColors.DisabledContent,
        focusedLeadingIconColor = TvColors.Primary,
        unfocusedLeadingIconColor = TvColors.OnSurfaceVariant,
        disabledLeadingIconColor = TvColors.DisabledContent,
    )
}
