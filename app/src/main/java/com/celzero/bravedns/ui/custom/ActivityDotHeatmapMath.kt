/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.celzero.bravedns.ui.custom

import kotlin.math.log10

internal const val ACTIVITY_HEATMAP_COLS = 24
internal const val ACTIVITY_HEATMAP_ROWS = 6
internal const val ACTIVITY_HEATMAP_SLOTS = ACTIVITY_HEATMAP_COLS * ACTIVITY_HEATMAP_ROWS
internal const val ACTIVITY_HEATMAP_LEVELS = 5

internal val ACTIVITY_DOT_RADIUS_FRACTIONS = floatArrayOf(0.26f, 0.50f, 0.68f, 0.84f, 1.00f)

private const val MIN_TEXT_CONTRAST = 4.5
private const val MIN_GRAPHIC_CONTRAST = 3.0

private const val EMPTY_ALPHA_LIGHT = 0x22
private const val EMPTY_ALPHA_DARK = 0x1A
private const val EMPTY_NOW_HALO_ALPHA = 0x24

private val STEP_ALPHAS_LIGHT = intArrayOf(0x66, 0x99, 0xCC, 0xFF)
private val STEP_ALPHAS_DARK = intArrayOf(0x5C, 0x8E, 0xBF, 0xEB)

private const val TEXT_ACCENT_ALPHA_LIGHT = 0xFF
private const val TEXT_ACCENT_ALPHA_DARK = 0xEB

private const val CHIP_FILL_ALPHA_LIGHT = 0x1C
private const val CHIP_FILL_ALPHA_DARK = 0x24

private const val CHIP_STROKE_ALPHA_LIGHT = 0xA6
private const val CHIP_STROKE_ALPHA_DARK = 0x99

private const val NOW_HALO_ALPHA = 0x38
private const val TAP_RING_ALPHA = 0xCC

/**
 * Maps an interval event count onto a 5-step logarithmic scale:
 * 0 -> 0 (empty placeholder), 1..9 -> 1, 10..99 -> 2, 100..999 -> 3, >=1000 -> 4.
 */
internal fun computeActivityIntensityLevel(count: Long): Int {
    if (count <= 0L) return 0
    return minOf(ACTIVITY_HEATMAP_LEVELS - 1, log10(count.toDouble()).toInt() + 1)
}

/**
 * Resolves a touch coordinate inside the 24x6 heatmap grid to a flat
 * column-major slot index (`col * rows + row`), or `-1` if outside or invalid.
 */
internal fun resolveHeatmapSlotIndex(
    x: Float,
    y: Float,
    gridLeft: Float,
    gridTop: Float,
    colPitch: Float,
    rowPitch: Float,
    cols: Int = ACTIVITY_HEATMAP_COLS,
    rows: Int = ACTIVITY_HEATMAP_ROWS
): Int {
    if (colPitch <= 0f || rowPitch <= 0f || cols <= 0 || rows <= 0) return -1
    val gridRight = gridLeft + cols * colPitch
    val gridBottom = gridTop + rows * rowPitch
    if (!(x >= gridLeft && x <= gridRight && y >= gridTop && y <= gridBottom)) return -1
    val col = ((x - gridLeft) / colPitch).toInt().coerceIn(0, cols - 1)
    val row = ((y - gridTop) / rowPitch).toInt().coerceIn(0, rows - 1)
    return col * rows + row
}

internal data class ActivityDotPalette(
    val emptyDotColor: Int,
    val allowedDotLevels: IntArray,
    val blockedDotLevels: IntArray,
    val allowedTextAccent: Int,
    val blockedTextAccent: Int,
    val allowedDotAccent: Int,
    val blockedDotAccent: Int,
    val allowedChipFill: Int,
    val blockedChipFill: Int,
    val allowedChipStroke: Int,
    val blockedChipStroke: Int,
    val allowedNowHalo: Int,
    val blockedNowHalo: Int,
    val emptyNowHalo: Int,
    val tapRingAllowed: Int,
    val tapRingBlocked: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ActivityDotPalette) return false
        return emptyDotColor == other.emptyDotColor &&
            allowedDotLevels.contentEquals(other.allowedDotLevels) &&
            blockedDotLevels.contentEquals(other.blockedDotLevels) &&
            allowedTextAccent == other.allowedTextAccent &&
            blockedTextAccent == other.blockedTextAccent &&
            allowedDotAccent == other.allowedDotAccent &&
            blockedDotAccent == other.blockedDotAccent &&
            allowedChipFill == other.allowedChipFill &&
            blockedChipFill == other.blockedChipFill &&
            allowedChipStroke == other.allowedChipStroke &&
            blockedChipStroke == other.blockedChipStroke &&
            allowedNowHalo == other.allowedNowHalo &&
            blockedNowHalo == other.blockedNowHalo &&
            emptyNowHalo == other.emptyNowHalo &&
            tapRingAllowed == other.tapRingAllowed &&
            tapRingBlocked == other.tapRingBlocked
    }

    override fun hashCode(): Int {
        var result = emptyDotColor
        result = 31 * result + allowedDotLevels.contentHashCode()
        result = 31 * result + blockedDotLevels.contentHashCode()
        result = 31 * result + allowedTextAccent
        result = 31 * result + blockedTextAccent
        result = 31 * result + allowedDotAccent
        result = 31 * result + blockedDotAccent
        result = 31 * result + allowedChipFill
        result = 31 * result + blockedChipFill
        result = 31 * result + allowedChipStroke
        result = 31 * result + blockedChipStroke
        result = 31 * result + allowedNowHalo
        result = 31 * result + blockedNowHalo
        result = 31 * result + emptyNowHalo
        result = 31 * result + tapRingAllowed
        result = 31 * result + tapRingBlocked
        return result
    }
}

private data class HueModePalette(
    val dotLevels: IntArray,
    val textAccent: Int,
    val dotAccent: Int,
    val chipFill: Int,
    val chipStroke: Int,
    val nowHalo: Int,
    val tapRing: Int
)

private fun resolveHueModePalette(
    hueRgb: Int,
    emptyDotColor: Int,
    opaqueCardBg: Int,
    opaquePrimary: Int,
    lightTheme: Boolean
): HueModePalette {
    val alphas = if (lightTheme) STEP_ALPHAS_LIGHT else STEP_ALPHAS_DARK
    val level1 = (alphas[0] shl 24) or hueRgb
    val level2 = (alphas[1] shl 24) or hueRgb
    val level3 = ensureContrastColor(
        (alphas[2] shl 24) or hueRgb,
        opaqueCardBg,
        opaquePrimary,
        MIN_GRAPHIC_CONTRAST
    )
    var level4 = ensureContrastColor(
        (alphas[3] shl 24) or hueRgb,
        opaqueCardBg,
        opaquePrimary,
        MIN_GRAPHIC_CONTRAST
    )
    val level3Contrast = contrastRatio(level3, opaqueCardBg)
    if (contrastRatio(level4, opaqueCardBg) <= level3Contrast) {
        level4 = ensureContrastColor(level4, opaqueCardBg, opaquePrimary, level3Contrast + 0.05)
    }

    val dotLevels = intArrayOf(emptyDotColor, level1, level2, level3, level4)
    val dotAccent = level4
    val dotAccentRgb = dotAccent and 0xFFFFFF

    val chipFillAlpha = if (lightTheme) CHIP_FILL_ALPHA_LIGHT else CHIP_FILL_ALPHA_DARK
    val chipFill = (chipFillAlpha shl 24) or hueRgb
    val chipBg = compositeOverOpaque(chipFill, opaqueCardBg)

    val textAlpha = if (lightTheme) TEXT_ACCENT_ALPHA_LIGHT else TEXT_ACCENT_ALPHA_DARK
    val rawText = (textAlpha shl 24) or hueRgb
    val textAccent = ensureContrastColor(
        ensureContrastColor(rawText, chipBg, opaquePrimary, MIN_TEXT_CONTRAST),
        opaqueCardBg,
        opaquePrimary,
        MIN_TEXT_CONTRAST
    )

    val chipStrokeAlpha = if (lightTheme) CHIP_STROKE_ALPHA_LIGHT else CHIP_STROKE_ALPHA_DARK
    val chipStroke = ensureContrastColor(
        (chipStrokeAlpha shl 24) or hueRgb,
        opaqueCardBg,
        opaquePrimary,
        MIN_GRAPHIC_CONTRAST
    )

    return HueModePalette(
        dotLevels = dotLevels,
        textAccent = textAccent,
        dotAccent = dotAccent,
        chipFill = chipFill,
        chipStroke = chipStroke,
        nowHalo = (NOW_HALO_ALPHA shl 24) or dotAccentRgb,
        tapRing = (TAP_RING_ALPHA shl 24) or dotAccentRgb
    )
}

/**
 * Resolves WCAG 2.2 AA verified Allowed (info blue) and Blocked (red accent)
 * palettes for the activity dot heatmap, its header badges, and its toggle chips.
 */
internal fun resolveActivityHeatmapPalette(
    cardBgArgb: Int,
    primaryTextArgb: Int,
    secondaryTextArgb: Int,
    allowedHueArgb: Int,
    blockedHueArgb: Int,
    lightTheme: Boolean
): ActivityDotPalette {
    val opaqueCardBg = cardBgArgb or (0xFF shl 24)
    val opaquePrimary = primaryTextArgb or (0xFF shl 24)
    val secondaryRgb = secondaryTextArgb and 0xFFFFFF
    val allowedRgb = allowedHueArgb and 0xFFFFFF
    val blockedRgb = blockedHueArgb and 0xFFFFFF

    val emptyAlpha = if (lightTheme) EMPTY_ALPHA_LIGHT else EMPTY_ALPHA_DARK
    val emptyDotColor = (emptyAlpha shl 24) or secondaryRgb
    val emptyNowHalo = (EMPTY_NOW_HALO_ALPHA shl 24) or secondaryRgb

    val allowed = resolveHueModePalette(allowedRgb, emptyDotColor, opaqueCardBg, opaquePrimary, lightTheme)
    val blocked = resolveHueModePalette(blockedRgb, emptyDotColor, opaqueCardBg, opaquePrimary, lightTheme)

    return ActivityDotPalette(
        emptyDotColor = emptyDotColor,
        allowedDotLevels = allowed.dotLevels,
        blockedDotLevels = blocked.dotLevels,
        allowedTextAccent = allowed.textAccent,
        blockedTextAccent = blocked.textAccent,
        allowedDotAccent = allowed.dotAccent,
        blockedDotAccent = blocked.dotAccent,
        allowedChipFill = allowed.chipFill,
        blockedChipFill = blocked.chipFill,
        allowedChipStroke = allowed.chipStroke,
        blockedChipStroke = blocked.chipStroke,
        allowedNowHalo = allowed.nowHalo,
        blockedNowHalo = blocked.nowHalo,
        emptyNowHalo = emptyNowHalo,
        tapRingAllowed = allowed.tapRing,
        tapRingBlocked = blocked.tapRing
    )
}
