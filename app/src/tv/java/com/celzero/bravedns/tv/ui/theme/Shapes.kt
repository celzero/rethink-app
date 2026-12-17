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

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Shapes

/**
 * Restrained architectural corner radius scale for the TV flavor.
 *
 * Uses crisp, uniform radii aligned to component hierarchy (inline tags,
 * interactive controls, list rows/cards, hero panels/dialogs) without
 * exaggerated pill capsules or focus/press corner morphing.
 */
object TvShapes {
    val ExtraSmall = RoundedCornerShape(6.dp)
    val Small = RoundedCornerShape(8.dp)
    val Medium = RoundedCornerShape(12.dp)
    val Large = RoundedCornerShape(14.dp)
    val ExtraLarge = RoundedCornerShape(16.dp)

    // Focus & press shapes intentionally match resting shapes for visual steadiness.
    val ExtraSmallFocused = ExtraSmall
    val ExtraSmallPressed = ExtraSmall
    val SmallFocused = Small
    val SmallPressed = Small
    val MediumFocused = Medium
    val MediumPressed = Medium
    val LargeFocused = Large
    val LargePressed = Large

    /** Full-round, reserved strictly for circular dots and status check badges. */
    val Pill = RoundedCornerShape(50)

    /** Uniform corner token for hero panels. */
    val Hero = RoundedCornerShape(16.dp)

    /** Uniform corner token for section panels and grouped surfaces. */
    val Panel = RoundedCornerShape(12.dp)

    val PanelFocused = Panel
    val PanelPressed = Panel

    /** Preserves resting corner geometry on focus. */
    fun morphedFocusShape(resting: Shape): Shape = resting

    /** Preserves resting corner geometry on press. */
    fun morphedPressShape(resting: Shape): Shape = resting

    /** Wired into [androidx.tv.material3.MaterialTheme]. */
    val ThemeShapes = Shapes(
        extraSmall = ExtraSmall,
        small = Small,
        medium = Medium,
        large = Large,
        extraLarge = ExtraLarge,
    )
}
