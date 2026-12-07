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

import android.provider.Settings
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Material 3 Expressive physics motion + spacing tokens for the TV flavor.
 *
 * tv-material has no MotionScheme, so physics springs live here and are shared
 * across focus lifts, shape/color morphing, screen transitions, dialog entrances,
 * and staggered dashboard reveals—while respecting Android's system-wide
 * reduced-motion setting (`ANIMATOR_DURATION_SCALE == 0f`).
 */
object TvMotion {
    /**
     * Focus/press transitions: slightly under-damped so surfaces land
     * with a soft, tactile Material 3 Expressive bounce instead of a hard snap.
     */
    fun <T> expressive() = spring<T>(
        dampingRatio = 0.78f,
        stiffness = Spring.StiffnessMediumLow,
    )

    /** Color/shape/chip state changes: crisp, zero overshoot. */
    fun <T> quick() = spring<T>(
        dampingRatio = 1f,
        stiffness = Spring.StiffnessMedium,
    )

    /** Container/layout/navigation spatial transitions (panels, expandable rows, routes). */
    fun <T> spatial() = spring<T>(
        dampingRatio = 0.86f,
        stiffness = Spring.StiffnessLow,
    )

    /** Per-item delay for staggered entrance of dashboard sections and card grids. */
    const val STAGGER_MS = 38L

    /** Forward screen enter transition for `NavHost`. */
    fun navEnter(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) {
            fadeIn(animationSpec = snap())
        } else {
            fadeIn(animationSpec = quick()) +
                slideInHorizontally(animationSpec = spatial()) { fullWidth -> (fullWidth * 0.035f).toInt() } +
                scaleIn(initialScale = 0.985f, animationSpec = expressive())
        }

    /** Forward screen exit transition for `NavHost`. */
    fun navExit(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = snap())
        } else {
            fadeOut(animationSpec = quick()) +
                scaleOut(targetScale = 0.99f, animationSpec = quick())
        }

    /** Back-stack pop enter transition for `NavHost`. */
    fun navPopEnter(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) {
            fadeIn(animationSpec = snap())
        } else {
            fadeIn(animationSpec = quick()) +
                slideInHorizontally(animationSpec = spatial()) { fullWidth -> -(fullWidth * 0.03f).toInt() } +
                scaleIn(initialScale = 0.988f, animationSpec = expressive())
        }

    /** Back-stack pop exit transition for `NavHost`. */
    fun navPopExit(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) {
            fadeOut(animationSpec = snap())
        } else {
            fadeOut(animationSpec = quick()) +
                slideOutHorizontally(animationSpec = spatial()) { fullWidth -> (fullWidth * 0.03f).toInt() }
        }
}

/** True when system animations are disabled (`ANIMATOR_DURATION_SCALE == 0f`). */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        val scale = runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
        }.getOrDefault(1f)
        scale == 0f
    }
}

/** GPU-only staggered spring entrance; snaps immediately when reduced motion is enabled. */
fun Modifier.tvStaggeredEntrance(
    index: Int = 0,
    enabled: Boolean = true,
): Modifier = composed {
    val reducedMotion = rememberReducedMotion()
    if (!enabled || reducedMotion) return@composed this

    val density = LocalDensity.current
    val initialOffsetPx = with(density) { 16.dp.toPx() }
    val alphaAnim = remember { Animatable(0f) }
    val offsetAnim = remember { Animatable(initialOffsetPx) }

    LaunchedEffect(Unit) {
        val delayMs = (index.coerceIn(0, 8) * TvMotion.STAGGER_MS)
        if (delayMs > 0L) delay(delayMs)
        launch { alphaAnim.animateTo(1f, TvMotion.quick()) }
        launch { offsetAnim.animateTo(0f, TvMotion.expressive()) }
    }

    this.graphicsLayer {
        alpha = alphaAnim.value
        translationY = offsetAnim.value
    }
}

object TvSpacing {
    // Screen safe-area (ten-foot TV convention).
    val ScreenHorizontal = 32.dp
    val ScreenVertical = 24.dp

    // Section rhythm.
    val SectionGap = 24.dp
    val HeaderGap = 8.dp
    val GroupGap = 12.dp

    // Card / row internals.
    val CardGap = 12.dp
    val RowGap = 8.dp
    val ContentHorizontal = 20.dp
    val ContentVertical = 16.dp
    val IconTextGap = 16.dp
}

object TvSizes {
    // Focus-scale behavior for clickable surfaces: crisp 1.028x lift
    // that feels responsive on 10-foot displays without clipping or
    // colliding with neighboring cards in dense rows/grids.
    val FocusScaleDown = 1f
    val FocusScaleUp = 1.028f
    val PressedScale = 0.982f

    // Repeated component dimensions.
    val RailWidth = 236.dp
    val RailItem = 52.dp
    val RailIcon = 24.dp
    val ToggleTile = 44.dp
    val LeadingIcon = 24.dp
    val LeadingIconBadge = 42.dp

    // Network activity visualization dimensions.
    val ActivityWaveTotalHeight = 64.dp
    val ActivityWaveAllowedHeight = 44.dp
    val ActivityWaveBlockedHeight = 28.dp
    val ActivityWaveStroke = 3.dp
    val ActivityWaveWavelength = 28.dp
    val ActivityWaveCompositionHeight = 160.dp
}

/**
 * Tonal elevation ladder. tv-material surfaces are flat-color; the
 * layering effect comes from stepping container tones upward
 * (see [TvColors] surface roles) plus a crisp ice-sky focus border
 * and restrained ambient aurora glow.
 */
object TvElevation {
    /** Base screen level — flat background. */
    val Level0 = 0.dp

    /** Grouped content panels / cards. */
    val Level1 = 3.dp

    /** Cards inside panels, dialogs, dropdowns. */
    val Level2 = 6.dp

    /** Focus glow halo radius for interactive surfaces. */
    val FocusGlow = 14.dp
}
