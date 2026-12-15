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

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor

/**
 * Flat solid-color surface brushes retained for API compatibility.
 *
 * Gradients and radial glows are intentionally omitted on TV surfaces to
 * prevent color banding and visual clutter across television display panels.
 */
object TvGradients {
    private val heroBrush: Brush = SolidColor(TvColors.SurfaceContainerHigh)
    private val transparentBrush: Brush = SolidColor(Color.Transparent)

    /** Flat elevated graphite fill for hero panels. */
    fun hero(): Brush = heroBrush

    /** Transparent no-op retained for call-site compatibility. */
    fun heroAccent(): Brush = transparentBrush

    /** Transparent no-op retained for call-site compatibility. */
    fun tealAccent(): Brush = transparentBrush

    /** Transparent no-op retained for call-site compatibility. */
    fun header(): Brush = transparentBrush
}
