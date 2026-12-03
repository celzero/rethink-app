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
 * Shared surface styles for "Cryptographic Iris & Pearl".
 *
 * Every focusable card, row, button, and rail item pulls its colors and
 * borders from here so D-pad focus feedback (elevated `#252336` iris-slate
 * fill + crisp `2.dp` `#EDE9FE` pearl-lavender focus ring + subtle scale)
 * stays unmistakable across 10-foot living-room displays.
 */
object TvSurfaceStyles {

    /** Wrap a raw shape into the clickable-surface shape bundle. */
    @Composable
    fun interactiveShape(
        shape: Shape = TvShapes.Medium,
    ): ClickableSurfaceShape =
        ClickableSurfaceDefaults.shape(shape = shape)

    /**
     * Standard interactive card: `#1B1B24` resting card with `#252336`
     * iris-slate lift on focus and `#2D2654` press feedback.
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
     * Interactive row inside a screen or group: `#1B1B24` at rest,
     * lifting cleanly to `#252336` with crisp `#F3F2F8` primary ink on focus.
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
     * Selectable list row (e.g. active resolver, relay, or country row):
     * selected items rest on `#2D2654` (`PrimaryContainer`) and lift brighter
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
     * Primary CTA surface colors: `#9D8DF7` at rest → `#B8ACFF` on focus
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
     * on the rail plane; selected items hold `#2D2654` (`PrimaryContainer`);
     * focus lifts to full `#9D8DF7` (`Primary`) with `#110C29` ink.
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
     * Standard interactive border: quiet `1.dp` `#2B2B38` hairline at rest,
     * crisp `2.dp` `#EDE9FE` pearl-lavender ring on D-pad focus.
     */
    @Composable
    fun interactiveBorder(
        shape: Shape = TvShapes.Medium,
        restingColor: Color = TvColors.BorderVariant,
    ): ClickableSurfaceBorder = ClickableSurfaceDefaults.border(
        border = Border(
            border = BorderStroke(1.dp, restingColor),
            shape = shape,
        ),
        focusedBorder = Border(
            border = BorderStroke(2.dp, TvColors.FocusRing),
            shape = shape,
        ),
        pressedBorder = Border(
            border = BorderStroke(2.dp, TvColors.PrimaryBright),
            shape = shape,
        ),
        disabledBorder = Border(
            border = BorderStroke(1.dp, TvColors.BorderVariant.copy(alpha = 0.35f)),
            shape = shape,
        ),
    )

    /**
     * Border for primary / destructive filled CTAs: clean borderless fill at
     * rest, crisp `2.dp` `#FFFFFF` ring on focus.
     */
    @Composable
    fun primaryButtonBorder(
        shape: Shape = TvShapes.Medium,
    ): ClickableSurfaceBorder = ClickableSurfaceDefaults.border(
        border = Border.None,
        focusedBorder = Border(
            border = BorderStroke(2.dp, TvColors.PrimaryFocusRing),
            shape = shape,
        ),
        pressedBorder = Border(
            border = BorderStroke(2.dp, TvColors.PrimaryFocusRing),
            shape = shape,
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
                    border = BorderStroke(1.dp, TvColors.Border),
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

    /** Subtle `1.025f` focus scale with gentle `0.985f` press-in. */
    fun expressiveScale(): ClickableSurfaceScale = ClickableSurfaceDefaults.scale(
        scale = TvSizes.FocusScaleDown,
        focusedScale = TvSizes.FocusScaleUp,
        pressedScale = TvSizes.PressedScale,
    )

    /** Restrained iris focus halo supporting the crisp pearl-lavender border. */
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
}
