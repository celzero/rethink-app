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
 * Material You / Material 3 Expressive roundness progression for the TV flavor.
 *
 * Uses generous organic radii and supports M3 Expressive corner morphing on
 * D-pad focus and press ([morphedFocusShape], [morphedPressShape]) so tactile
 * feedback is communicated through shape as well as color and scale.
 */
object TvShapes {
    val ExtraSmall = RoundedCornerShape(10.dp)
    val Small = RoundedCornerShape(14.dp)
    val Medium = RoundedCornerShape(18.dp)
    val Large = RoundedCornerShape(24.dp)
    val ExtraLarge = RoundedCornerShape(32.dp)

    // M3 Expressive morphed counterparts for focus & press states.
    val ExtraSmallFocused = RoundedCornerShape(12.dp)
    val ExtraSmallPressed = RoundedCornerShape(8.dp)
    val SmallFocused = RoundedCornerShape(18.dp)
    val SmallPressed = RoundedCornerShape(12.dp)
    val MediumFocused = RoundedCornerShape(22.dp)
    val MediumPressed = RoundedCornerShape(14.dp)
    val LargeFocused = RoundedCornerShape(28.dp)
    val LargePressed = RoundedCornerShape(20.dp)

    /** Full-round, for rail items, filter chips, and status pills. */
    val Pill = RoundedCornerShape(50)

    /**
     * Asymmetric hero container — the M3 Expressive "organic squircle"
     * feel. Large opposite corners (44.dp) counter-weighted by smaller
     * ones (22.dp) make the biggest surface on a screen read as a
     * sculpted object rather than a plain rectangle.
     */
    val Hero = RoundedCornerShape(
        topStart = 44.dp,
        topEnd = 22.dp,
        bottomEnd = 44.dp,
        bottomStart = 22.dp,
    )

    /**
     * Asymmetric section panel — a softer sibling of [Hero] for
     * activity/section panels (network activity chart, shortcut cards, event lists).
     */
    val Panel = RoundedCornerShape(
        topStart = 28.dp,
        topEnd = 14.dp,
        bottomEnd = 28.dp,
        bottomStart = 14.dp,
    )

    val PanelFocused = RoundedCornerShape(
        topStart = 32.dp,
        topEnd = 18.dp,
        bottomEnd = 32.dp,
        bottomStart = 18.dp,
    )

    val PanelPressed = RoundedCornerShape(
        topStart = 24.dp,
        topEnd = 12.dp,
        bottomEnd = 24.dp,
        bottomStart = 12.dp,
    )

    /** Resolves the M3 Expressive focused shape counterpart for [resting]. */
    fun morphedFocusShape(resting: Shape): Shape = when (resting) {
        ExtraSmall -> ExtraSmallFocused
        Small -> SmallFocused
        Medium -> MediumFocused
        Large -> LargeFocused
        Panel -> PanelFocused
        else -> resting
    }

    /** Resolves the M3 Expressive pressed shape counterpart for [resting]. */
    fun morphedPressShape(resting: Shape): Shape = when (resting) {
        ExtraSmall -> ExtraSmallPressed
        Small -> SmallPressed
        Medium -> MediumPressed
        Large -> LargePressed
        Panel -> PanelPressed
        else -> resting
    }

    /** Wired into [androidx.tv.material3.MaterialTheme]. */
    val ThemeShapes = Shapes(
        extraSmall = ExtraSmall,
        small = Small,
        medium = Medium,
        large = Large,
        extraLarge = ExtraLarge,
    )
}
