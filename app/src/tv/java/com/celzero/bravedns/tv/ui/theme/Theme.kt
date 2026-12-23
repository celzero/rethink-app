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

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.tv.material3.MaterialTheme

/**
 * Root theme for the `tv` flavor — Obsidian Graphite on Material 3 + tv-material.
 *
 * Android TV apps use dark themes for 10-foot living-room viewing.
 * We lock the TV flavor to the neutral Obsidian Graphite dark scheme ([TvColors]) —
 * no system-following light/dark toggle.
 *
 * `surfaceTint` is set to [Color.Transparent] so Material 3 tonal elevation
 * never applies an unintended colored wash over neutral graphite cards or dialogs.
 */
@Composable
fun RethinkTvTheme(content: @Composable () -> Unit) {
    androidx.compose.material3.MaterialTheme(
        colorScheme = obsidianM3DarkColorScheme(),
    ) {
        MaterialTheme(
            colorScheme = obsidianTvDarkColorScheme(),
            typography = ExpressiveTypography,
            shapes = TvShapes.ThemeShapes,
            content = content,
        )
    }
}

private fun obsidianM3DarkColorScheme() = androidx.compose.material3.darkColorScheme(
    primary = TvColors.Primary,
    onPrimary = TvColors.OnPrimary,
    primaryContainer = TvColors.PrimaryContainer,
    onPrimaryContainer = TvColors.OnPrimaryContainer,
    inversePrimary = TvColors.InversePrimary,
    secondary = TvColors.Secondary,
    onSecondary = TvColors.OnSecondary,
    secondaryContainer = TvColors.SecondaryContainer,
    onSecondaryContainer = TvColors.OnSecondaryContainer,
    tertiary = TvColors.Tertiary,
    onTertiary = TvColors.OnTertiary,
    tertiaryContainer = TvColors.TertiaryContainer,
    onTertiaryContainer = TvColors.OnTertiaryContainer,
    background = TvColors.Background,
    onBackground = TvColors.OnBackground,
    surface = TvColors.Surface,
    onSurface = TvColors.OnSurface,
    surfaceVariant = TvColors.SurfaceVariant,
    onSurfaceVariant = TvColors.OnSurfaceVariant,
    surfaceTint = Color.Transparent,
    inverseSurface = TvColors.InverseSurface,
    inverseOnSurface = TvColors.InverseOnSurface,
    error = TvColors.Error,
    onError = TvColors.OnError,
    errorContainer = TvColors.ErrorContainer,
    onErrorContainer = TvColors.OnErrorContainer,
    outline = TvColors.Border,
    outlineVariant = TvColors.BorderVariant,
    scrim = TvColors.Scrim,
    surfaceBright = TvColors.SurfaceBright,
    surfaceDim = TvColors.SurfaceDim,
    surfaceContainer = TvColors.SurfaceContainer,
    surfaceContainerHigh = TvColors.SurfaceContainerHigh,
    surfaceContainerHighest = TvColors.SurfaceContainerHighest,
    surfaceContainerLow = TvColors.SurfaceContainerLow,
    surfaceContainerLowest = TvColors.SurfaceContainerLowest,
)

private fun obsidianTvDarkColorScheme() = androidx.tv.material3.darkColorScheme(
    primary = TvColors.Primary,
    onPrimary = TvColors.OnPrimary,
    primaryContainer = TvColors.PrimaryContainer,
    onPrimaryContainer = TvColors.OnPrimaryContainer,
    inversePrimary = TvColors.InversePrimary,
    secondary = TvColors.Secondary,
    onSecondary = TvColors.OnSecondary,
    secondaryContainer = TvColors.SecondaryContainer,
    onSecondaryContainer = TvColors.OnSecondaryContainer,
    tertiary = TvColors.Tertiary,
    onTertiary = TvColors.OnTertiary,
    tertiaryContainer = TvColors.TertiaryContainer,
    onTertiaryContainer = TvColors.OnTertiaryContainer,
    background = TvColors.Background,
    onBackground = TvColors.OnBackground,
    surface = TvColors.Surface,
    onSurface = TvColors.OnSurface,
    surfaceVariant = TvColors.SurfaceVariant,
    onSurfaceVariant = TvColors.OnSurfaceVariant,
    surfaceTint = Color.Transparent,
    inverseSurface = TvColors.InverseSurface,
    inverseOnSurface = TvColors.InverseOnSurface,
    error = TvColors.Error,
    onError = TvColors.OnError,
    errorContainer = TvColors.ErrorContainer,
    onErrorContainer = TvColors.OnErrorContainer,
    border = TvColors.Border,
    borderVariant = TvColors.BorderVariant,
    scrim = TvColors.Scrim,
)
