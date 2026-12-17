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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityDotHeatmapMathTest {

    @Test
    fun `computeActivityIntensityLevel maps boundaries logarithmically`() {
        assertEquals(0, computeActivityIntensityLevel(-1L))
        assertEquals(0, computeActivityIntensityLevel(0L))
        assertEquals(1, computeActivityIntensityLevel(1L))
        assertEquals(1, computeActivityIntensityLevel(9L))
        assertEquals(2, computeActivityIntensityLevel(10L))
        assertEquals(2, computeActivityIntensityLevel(99L))
        assertEquals(3, computeActivityIntensityLevel(100L))
        assertEquals(3, computeActivityIntensityLevel(999L))
        assertEquals(4, computeActivityIntensityLevel(1000L))
        assertEquals(4, computeActivityIntensityLevel(1_000_000L))
    }

    @Test
    fun `ACTIVITY_DOT_RADIUS_FRACTIONS increases strictly and ends at 1f`() {
        assertEquals(ACTIVITY_HEATMAP_LEVELS, ACTIVITY_DOT_RADIUS_FRACTIONS.size)
        for (i in 1 until ACTIVITY_DOT_RADIUS_FRACTIONS.size) {
            assertTrue(
                "fraction[$i] should exceed fraction[${i - 1}]",
                ACTIVITY_DOT_RADIUS_FRACTIONS[i] > ACTIVITY_DOT_RADIUS_FRACTIONS[i - 1]
            )
        }
        assertEquals(1.0f, ACTIVITY_DOT_RADIUS_FRACTIONS.last(), 0.0001f)
    }

    @Test
    fun `resolveHeatmapSlotIndex resolves corners, interior, out-of-bounds, and invalid pitch`() {
        val left = 10f
        val top = 20f
        val colPitch = 10f
        val rowPitch = 8f
        val width = ACTIVITY_HEATMAP_COLS * colPitch
        val height = ACTIVITY_HEATMAP_ROWS * rowPitch

        // Top-left (col=0, row=0) -> 0
        assertEquals(0, resolveHeatmapSlotIndex(left + 1f, top + 1f, left, top, colPitch, rowPitch))
        // Bottom-left (col=0, row=5) -> 5
        assertEquals(5, resolveHeatmapSlotIndex(left + 1f, top + height - 1f, left, top, colPitch, rowPitch))
        // Top-right (col=23, row=0) -> 23 * 6 = 138
        assertEquals(138, resolveHeatmapSlotIndex(left + width - 1f, top + 1f, left, top, colPitch, rowPitch))
        // Bottom-right / "now" (col=23, row=5) -> 143 (including exact far boundary)
        assertEquals(143, resolveHeatmapSlotIndex(left + width, top + height, left, top, colPitch, rowPitch))
        // Interior cell (col=5, row=2) -> 5 * 6 + 2 = 32
        assertEquals(32, resolveHeatmapSlotIndex(left + 55f, top + 18f, left, top, colPitch, rowPitch))

        // Out-of-bounds
        assertEquals(-1, resolveHeatmapSlotIndex(left - 0.1f, top + 5f, left, top, colPitch, rowPitch))
        assertEquals(-1, resolveHeatmapSlotIndex(left + width + 0.1f, top + 5f, left, top, colPitch, rowPitch))
        assertEquals(-1, resolveHeatmapSlotIndex(left + 5f, top - 0.1f, left, top, colPitch, rowPitch))
        assertEquals(-1, resolveHeatmapSlotIndex(left + 5f, top + height + 0.1f, left, top, colPitch, rowPitch))
        assertEquals(-1, resolveHeatmapSlotIndex(Float.NaN, top + 5f, left, top, colPitch, rowPitch))

        // Non-positive pitches or dimensions
        assertEquals(-1, resolveHeatmapSlotIndex(15f, 25f, left, top, 0f, rowPitch))
        assertEquals(-1, resolveHeatmapSlotIndex(15f, 25f, left, top, colPitch, -1f))
        assertEquals(-1, resolveHeatmapSlotIndex(15f, 25f, left, top, colPitch, rowPitch, cols = 0))
        assertEquals(-1, resolveHeatmapSlotIndex(15f, 25f, left, top, colPitch, rowPitch, rows = 0))
    }

    @Test
    fun `resolveActivityHeatmapPalette enforces WCAG AA and strict monotonic contrast across all six themes`() {
        data class ThemePalette(
            val name: String,
            val cardBg: Int,
            val primaryText: Int,
            val secondaryText: Int,
            val allowedHue: Int,
            val blockedHue: Int,
            val isLight: Boolean
        )

        val themes = listOf(
            ThemePalette("Dark", 0xFF1F2227.toInt(), 0xFFECEFF4.toInt(), 0xFFA8B0BC.toInt(), 0xFF63ADF0.toInt(), 0xFFF57D92.toInt(), false),
            ThemePalette("Light", 0xFFEFEFF3.toInt(), 0xFF1A1C20.toInt(), 0xFF4B505B.toInt(), 0xFF165EB0.toInt(), 0xFFBF263B.toInt(), true),
            ThemePalette("TrueBlack", 0xFF15171A.toInt(), 0xFFEEF0F3.toInt(), 0xFFA6ACB5.toInt(), 0xFF63ADF0.toInt(), 0xFFF57D92.toInt(), false),
            ThemePalette("LightPlus", 0xFFE6F4F2.toInt(), 0xFF122120.toInt(), 0xFF3F5956.toInt(), 0xFF165EB0.toInt(), 0xFFBF263B.toInt(), true),
            ThemePalette("DarkPlus", 0xFF13222B.toInt(), 0xFFDCE8F2.toInt(), 0xFF9EB3C4.toInt(), 0xFF63ADF0.toInt(), 0xFFF37E82.toInt(), false),
            ThemePalette("DarkFrost", 0xFF121419.toInt(), 0xFFF2F4F7.toInt(), 0xFFB4BAC4.toInt(), 0xFF79BAF8.toInt(), 0xFFF57A90.toInt(), false)
        )

        for (t in themes) {
            val palette = resolveActivityHeatmapPalette(
                cardBgArgb = t.cardBg,
                primaryTextArgb = t.primaryText,
                secondaryTextArgb = t.secondaryText,
                allowedHueArgb = t.allowedHue,
                blockedHueArgb = t.blockedHue,
                lightTheme = t.isLight
            )

            val allowedChipBg = compositeOverOpaque(palette.allowedChipFill, t.cardBg)
            val blockedChipBg = compositeOverOpaque(palette.blockedChipFill, t.cardBg)

            assertTrue("${t.name} allowedTextAccent vs cardBg >= 4.5", contrastRatio(palette.allowedTextAccent, t.cardBg) >= 4.5)
            assertTrue("${t.name} allowedTextAccent vs chipBg >= 4.5", contrastRatio(palette.allowedTextAccent, allowedChipBg) >= 4.5)
            assertTrue("${t.name} blockedTextAccent vs cardBg >= 4.5", contrastRatio(palette.blockedTextAccent, t.cardBg) >= 4.5)
            assertTrue("${t.name} blockedTextAccent vs chipBg >= 4.5", contrastRatio(palette.blockedTextAccent, blockedChipBg) >= 4.5)

            assertTrue("${t.name} allowedDotLevels[3] >= 3.0", contrastRatio(palette.allowedDotLevels[3], t.cardBg) >= 3.0)
            assertTrue("${t.name} allowedDotLevels[4] >= 3.0", contrastRatio(palette.allowedDotLevels[4], t.cardBg) >= 3.0)
            assertTrue("${t.name} blockedDotLevels[3] >= 3.0", contrastRatio(palette.blockedDotLevels[3], t.cardBg) >= 3.0)
            assertTrue("${t.name} blockedDotLevels[4] >= 3.0", contrastRatio(palette.blockedDotLevels[4], t.cardBg) >= 3.0)

            assertTrue("${t.name} allowedChipStroke >= 3.0", contrastRatio(palette.allowedChipStroke, t.cardBg) >= 3.0)
            assertTrue("${t.name} blockedChipStroke >= 3.0", contrastRatio(palette.blockedChipStroke, t.cardBg) >= 3.0)

            for (lvl in 1 until ACTIVITY_HEATMAP_LEVELS) {
                val prevAllowed = contrastRatio(palette.allowedDotLevels[lvl - 1], t.cardBg)
                val currAllowed = contrastRatio(palette.allowedDotLevels[lvl], t.cardBg)
                assertTrue(
                    "${t.name} allowed monotonic lvl $lvl ($currAllowed > $prevAllowed)",
                    currAllowed > prevAllowed
                )

                val prevBlocked = contrastRatio(palette.blockedDotLevels[lvl - 1], t.cardBg)
                val currBlocked = contrastRatio(palette.blockedDotLevels[lvl], t.cardBg)
                assertTrue(
                    "${t.name} blocked monotonic lvl $lvl ($currBlocked > $prevBlocked)",
                    currBlocked > prevBlocked
                )
            }
        }
    }
}
