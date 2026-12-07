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

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.RadialGradientShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush

/**
 * Atmospheric Material You tonal washes for hero and backdrop surfaces.
 *
 * Uses [ShaderBrush] so diagonal and radial washes scale cleanly with the
 * actual measured [Size] of the container (Compose caches the shader across
 * frames unless [Size] changes).
 */
object TvGradients {
    private val heroBrush: Brush = object : ShaderBrush() {
        override fun createShader(size: Size): Shader = LinearGradientShader(
            from = Offset.Zero,
            to = Offset(size.width.coerceAtLeast(1f), size.height.coerceAtLeast(1f)),
            colors = listOf(TvColors.HeroGradientStart, TvColors.HeroGradientEnd),
        )
    }

    private val heroAccentBrush: Brush = object : ShaderBrush() {
        override fun createShader(size: Size): Shader {
            val w = size.width.coerceAtLeast(1f)
            val h = size.height.coerceAtLeast(1f)
            return RadialGradientShader(
                center = Offset(w * 0.88f, h * 0.14f),
                radius = (maxOf(w, h) * 0.72f).coerceAtLeast(1f),
                colors = listOf(TvColors.HeroAccentStart, Color.Transparent),
            )
        }
    }

    private val seafoamAccentBrush: Brush = object : ShaderBrush() {
        override fun createShader(size: Size): Shader {
            val w = size.width.coerceAtLeast(1f)
            val h = size.height.coerceAtLeast(1f)
            return RadialGradientShader(
                center = Offset(w * 0.12f, h * 0.92f),
                radius = (maxOf(w, h) * 0.65f).coerceAtLeast(1f),
                colors = listOf(TvColors.TealAccentStart, Color.Transparent),
            )
        }
    }

    private val headerBrush: Brush = Brush.verticalGradient(
        colorStops = arrayOf(
            0f to TvColors.HeroGradientStart.copy(alpha = 0.50f),
            0.38f to TvColors.SurfaceContainerLow.copy(alpha = 0.18f),
            0.75f to Color.Transparent,
            1f to Color.Transparent,
        ),
    )

    /** Diagonal sapphire-to-abyssal wash for hero panels. */
    fun hero(): Brush = heroBrush

    /** Top-right aurora-sky radial bloom across the hero panel. */
    fun heroAccent(): Brush = heroAccentBrush

    /** Bottom-left seafoam counterweight bloom across the hero panel. */
    fun tealAccent(): Brush = seafoamAccentBrush

    /** Gentle living-room ambient canopy wash behind the main content pane. */
    fun header(): Brush = headerBrush
}
