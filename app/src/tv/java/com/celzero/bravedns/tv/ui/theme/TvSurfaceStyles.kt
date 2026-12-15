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
 * Shared Obsidian Graphite surface styles for the TV dark theme.
 *
 * Every focusable card, row, button, chip, and rail item pulls its colors,
 * borders, and scale rules from here so D-pad focus (`SurfaceFocused` `#2B3038`
 * + crisp `2.dp` `#E6EAEF` neutral focus ring) remains cleanly distinguishable
 * from selection-at-rest (`SurfaceSelected` `#24282F` or `PrimaryContainer`
 * `#183036`) across 10-foot displays.
 */
object TvSurfaceStyles {

    /**
     * Wrap a resting shape into a clickable-surface shape bundle without
     * decorative corner morphing.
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
     * Standard interactive card: `#1B1D21` resting card with `#2B3038`
     * graphite lift on focus and `#333942` press feedback.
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
        pressedContainerColor = TvColors.SurfacePressed,
        pressedContentColor = TvColors.OnSurface,
        disabledContainerColor = TvColors.DisabledContainer,
        disabledContentColor = TvColors.DisabledContent,
    )

    /**
     * Interactive row inside a screen or group: `#1B1D21` at rest,
     * lifting cleanly to `#2B3038` with `#EAECEF` primary ink on focus.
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
        pressedContainerColor = TvColors.SurfacePressed,
        pressedContentColor = TvColors.OnSurface,
        disabledContainerColor = TvColors.DisabledContainer,
        disabledContentColor = TvColors.DisabledContent,
    )

    /**
     * Toggleable settings/firewall row: stays on calm neutral `#1B1D21`
     * regardless of [checked] so the trailing Switch carries the active accent.
     */
    @Composable
    fun checkedRowColors(
        @Suppress("UNUSED_PARAMETER") checked: Boolean,
    ): ClickableSurfaceColors = ClickableSurfaceDefaults.colors(
        containerColor = TvColors.SurfaceContainer,
        contentColor = TvColors.OnSurface,
        focusedContainerColor = TvColors.SurfaceFocused,
        focusedContentColor = TvColors.OnSurface,
        pressedContainerColor = TvColors.SurfacePressed,
        pressedContentColor = TvColors.OnSurface,
        disabledContainerColor = TvColors.DisabledContainer,
        disabledContentColor = TvColors.DisabledContent,
    )

    /**
     * Selectable list row (e.g. active resolver, relay, or country row):
     * selected items rest on `#24282F` (`SurfaceSelected`) and lift to `#2B3038`
     * (`SurfaceFocused`) with a crisp `2.dp` focus ring when focused.
     */
    @Composable
    fun selectableRowColors(selected: Boolean): ClickableSurfaceColors =
        ClickableSurfaceDefaults.colors(
            containerColor = if (selected) TvColors.SurfaceSelected else TvColors.SurfaceContainer,
            contentColor = TvColors.OnSurface,
            focusedContainerColor = TvColors.SurfaceFocused,
            focusedContentColor = TvColors.OnSurface,
            pressedContainerColor = TvColors.SurfacePressed,
            pressedContentColor = TvColors.OnSurface,
            disabledContainerColor = TvColors.DisabledContainer,
            disabledContentColor = TvColors.DisabledContent,
        )

    /**
     * Primary CTA surface colors: `#4CC3D4` at rest → `#72D4E2` on focus.
     */
    @Composable
    fun primaryButtonColors(): ClickableSurfaceColors =
        ClickableSurfaceDefaults.colors(
            containerColor = TvColors.Primary,
            contentColor = TvColors.OnPrimary,
            focusedContainerColor = TvColors.PrimaryBright,
            focusedContentColor = TvColors.OnPrimaryBright,
            pressedContainerColor = TvColors.Primary,
            pressedContentColor = TvColors.OnPrimary,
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
            pressedContainerColor = TvColors.SurfacePressed,
            pressedContentColor = TvColors.OnSurface,
            disabledContainerColor = TvColors.DisabledContainer,
            disabledContentColor = TvColors.DisabledContent,
        )

    /**
     * Destructive CTA surface colors: restrained error container at rest,
     * full error alert fill on focus.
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
     * Permanent left navigation rail item colors.
     * Unselected items sit transparently on the rail plane; selected items
     * rest on subtle `SurfaceSelected` (`#24282F`); focused items lift to
     * `SurfaceFocused` (`#2B3038`) with a neutral focus border.
     */
    @Composable
    fun railItemColors(selected: Boolean): ClickableSurfaceColors =
        ClickableSurfaceDefaults.colors(
            containerColor = if (selected) TvColors.SurfaceSelected else TvColors.Surface,
            contentColor = if (selected) TvColors.OnSurface else TvColors.OnSurfaceVariant,
            focusedContainerColor = TvColors.SurfaceFocused,
            focusedContentColor = TvColors.OnSurface,
            pressedContainerColor = TvColors.SurfacePressed,
            pressedContentColor = TvColors.OnSurface,
            disabledContainerColor = TvColors.DisabledContainer,
            disabledContentColor = TvColors.DisabledContent,
        )

    /**
     * Border for left navigation rail items: borderless at rest, crisp
     * `2.dp` `#E6EAEF` focus ring on D-pad focus.
     */
    @Composable
    fun railItemBorder(
        @Suppress("UNUSED_PARAMETER") selected: Boolean,
        shape: Shape = TvShapes.Small,
    ): ClickableSurfaceBorder = ClickableSurfaceDefaults.border(
        border = Border.None,
        focusedBorder = Border(
            border = BorderStroke(2.dp, TvColors.FocusRing),
            shape = shape,
        ),
        pressedBorder = Border(
            border = BorderStroke(2.dp, TvColors.PrimaryFocusRing),
            shape = shape,
        ),
    )

    /** Steady rail scale (no horizontal layout expansion on D-pad movement). */
    fun railItemScale(): ClickableSurfaceScale = ClickableSurfaceDefaults.scale(
        scale = 1f,
        focusedScale = 1f,
        pressedScale = 0.99f,
    )

    /**
     * Segmented / filter chip surface colors.
     * Selected chips hold `PrimaryContainer` (`#183036`); focused selected chips
     * lift to `PrimaryContainerFocused` (`#204048`) with crisp focus ring.
     */
    @Composable
    fun chipColors(selected: Boolean): ClickableSurfaceColors =
        ClickableSurfaceDefaults.colors(
            containerColor = if (selected) TvColors.PrimaryContainer else TvColors.SurfaceContainer,
            contentColor = if (selected) TvColors.OnPrimaryContainer else TvColors.OnSurfaceVariant,
            focusedContainerColor = if (selected) TvColors.PrimaryContainerFocused else TvColors.SurfaceFocused,
            focusedContentColor = if (selected) TvColors.OnPrimaryContainer else TvColors.OnSurface,
            pressedContainerColor = TvColors.SurfacePressed,
            pressedContentColor = TvColors.OnSurface,
            disabledContainerColor = TvColors.DisabledContainer,
            disabledContentColor = TvColors.DisabledContent,
        )

    /**
     * Border for segmented / filter chips.
     */
    @Composable
    fun chipBorder(
        selected: Boolean,
        shape: Shape = TvShapes.Small,
    ): ClickableSurfaceBorder = ClickableSurfaceDefaults.border(
        border = Border(
            border = BorderStroke(
                width = 1.dp,
                color = if (selected) TvColors.Primary.copy(alpha = 0.45f) else TvColors.BorderVariant,
            ),
            shape = shape,
        ),
        focusedBorder = Border(
            border = BorderStroke(2.dp, TvColors.FocusRing),
            shape = shape,
        ),
        pressedBorder = Border(
            border = BorderStroke(2.dp, TvColors.PrimaryFocusRing),
            shape = shape,
        ),
        disabledBorder = Border(
            border = BorderStroke(1.dp, TvColors.BorderVariant.copy(alpha = 0.45f)),
            shape = shape,
        ),
    )

    /**
     * Standard interactive border: quiet `1.dp` `#272B31` hairline at rest,
     * crisp `2.dp` `#E6EAEF` focus ring on focus.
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
            border = BorderStroke(2.dp, TvColors.PrimaryFocusRing),
            shape = pressedShape,
        ),
        disabledBorder = Border(
            border = BorderStroke(1.dp, TvColors.BorderVariant.copy(alpha = 0.45f)),
            shape = shape,
        ),
    )

    /**
     * Border for primary / destructive filled CTAs: clean borderless fill at
     * rest, crisp `2.dp` `#F4F6F8` ring on focus.
     */
    @Composable
    fun primaryButtonBorder(
        shape: Shape = TvShapes.Small,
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

    /** Restrained `1.015f` focus scale with subtle `0.988f` press-in. */
    fun expressiveScale(): ClickableSurfaceScale = ClickableSurfaceDefaults.scale(
        scale = TvSizes.FocusScaleDown,
        focusedScale = TvSizes.FocusScaleUp,
        pressedScale = TvSizes.PressedScale,
    )

    /** No artificial colored glow; focus is communicated via lift + crisp border. */
    @Composable
    fun expressiveGlow(): ClickableSurfaceGlow = ClickableSurfaceDefaults.glow(
        glow = Glow.None,
        focusedGlow = Glow.None,
        pressedGlow = Glow.None,
    )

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
        disabledBorderColor = TvColors.BorderVariant.copy(alpha = 0.55f),
        errorBorderColor = TvColors.Error,
        focusedLabelColor = TvColors.Primary,
        unfocusedLabelColor = TvColors.OnSurfaceVariant,
        disabledLabelColor = TvColors.DisabledContent,
        errorLabelColor = TvColors.Error,
        focusedPlaceholderColor = TvColors.OnSurfaceVariant.copy(alpha = 0.78f),
        unfocusedPlaceholderColor = TvColors.OnSurfaceVariant.copy(alpha = 0.70f),
        disabledPlaceholderColor = TvColors.DisabledContent,
        focusedLeadingIconColor = TvColors.Primary,
        unfocusedLeadingIconColor = TvColors.OnSurfaceVariant,
        disabledLeadingIconColor = TvColors.DisabledContent,
    )
}
