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
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush

/**
 * Low-contrast tonal transitions for hero and backdrop surfaces.
 *
 * Uses [ShaderBrush] so diagonal corner-to-corner washes scale with the
 * actual measured [Size] of the hero container (Compose caches the shader
 * across frames unless [Size] changes).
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
        override fun createShader(size: Size): Shader = LinearGradientShader(
            from = Offset(size.width.coerceAtLeast(1f), 0f),
            to = Offset(0f, size.height.coerceAtLeast(1f)),
            colors = listOf(TvColors.HeroAccentStart, Color.Transparent),
        )
    }

    private val slateAccentBrush: Brush = object : ShaderBrush() {
        override fun createShader(size: Size): Shader = LinearGradientShader(
            from = Offset(0f, size.height.coerceAtLeast(1f)),
            to = Offset(size.width.coerceAtLeast(1f), 0f),
            colors = listOf(TvColors.TealAccentStart, Color.Transparent),
        )
    }

    private val headerBrush: Brush = Brush.verticalGradient(
        colorStops = arrayOf(
            0f to TvColors.HeroGradientStart.copy(alpha = 0.42f),
            0.45f to TvColors.Background.copy(alpha = 0f),
            1f to Color.Transparent,
        ),
    )

    /** Diagonal iris-to-graphite wash for hero panels. */
    fun hero(): Brush = heroBrush

    /** Top-right iris bloom fading across the hero diagonal. */
    fun heroAccent(): Brush = heroAccentBrush

    /** Bottom-left cool-slate counterweight wash fading across the hero diagonal. */
    fun tealAccent(): Brush = slateAccentBrush

    /** Gentle top ambient wash behind the main content pane. */
    fun header(): Brush = headerBrush
}
