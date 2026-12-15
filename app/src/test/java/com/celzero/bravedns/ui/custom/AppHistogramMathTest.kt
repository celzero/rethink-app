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
import kotlin.math.sqrt

class AppHistogramMathTest {

    @Test
    fun `zero bytes or non-positive available height returns zero segments`() {
        assertEquals(
            StackedSegmentHeights(0f, 0f),
            computeStackedSegmentHeights(0L, 0L, 1_000L, 100f, 4f)
        )
        assertEquals(
            StackedSegmentHeights(0f, 0f),
            computeStackedSegmentHeights(-5L, 0L, 1_000L, 100f, 4f)
        )
        assertEquals(
            StackedSegmentHeights(0f, 0f),
            computeStackedSegmentHeights(500L, 500L, 1_000L, 0f, 4f)
        )
    }

    @Test
    fun `single segment honors sqrt scale, min floor, and available cap`() {
        val quarter = computeStackedSegmentHeights(250L, 0L, 1_000L, 100f, 4f)
        assertEquals(50f, quarter.primaryPx, 0.001f)
        assertEquals(0f, quarter.secondaryPx, 0.001f)

        val half = computeStackedSegmentHeights(500L, 0L, 1_000L, 100f, 4f)
        assertEquals((sqrt(0.5) * 100.0).toFloat(), half.primaryPx, 0.001f)
        assertEquals(0f, half.secondaryPx, 0.001f)

        val tinyMobileOnly = computeStackedSegmentHeights(0L, 1L, 1_000_000L, 100f, 4f)
        assertEquals(0f, tinyMobileOnly.primaryPx, 0.001f)
        assertEquals(4f, tinyMobileOnly.secondaryPx, 0.001f)

        val capped = computeStackedSegmentHeights(2_000L, 0L, 1_000L, 100f, 4f)
        assertEquals(100f, capped.primaryPx, 0.001f)
        assertEquals(0f, capped.secondaryPx, 0.001f)
    }

    @Test
    fun `dual segments distribute proportionally by byte share under sqrt total scale`() {
        val result = computeStackedSegmentHeights(600L, 200L, 1_000L, 100f, 4f)
        val expectedTotal = (sqrt(0.8) * 100.0).toFloat()

        assertEquals(expectedTotal * 0.75f, result.primaryPx, 0.001f)
        assertEquals(expectedTotal * 0.25f, result.secondaryPx, 0.001f)
        assertEquals(expectedTotal, result.primaryPx + result.secondaryPx, 0.001f)
    }

    @Test
    fun `shared scale keeps 1 GB download dominant over 20 MB upload`() {
        val oneGb = 1_024L * 1_024L * 1_024L
        val twentyMb = 20L * 1_024L * 1_024L
        val sharedMax = computeSharedTrafficMax(
            uploadTotals = listOf(twentyMb, 5_000L),
            downloadTotals = listOf(oneGb, 50_000_000L)
        )
        assertEquals(oneGb, sharedMax)

        val download = computeStackedSegmentHeights(oneGb, 0L, sharedMax, 100f, 4f)
        val upload = computeStackedSegmentHeights(twentyMb, 0L, sharedMax, 100f, 4f)

        assertEquals(100f, download.primaryPx, 0.001f)
        assertEquals((sqrt(20.0 / 1024.0) * 100.0).toFloat(), upload.primaryPx, 0.001f)
        assertTrue(upload.primaryPx < 15f)
        assertTrue(upload.primaryPx > 10f)
    }

    @Test
    fun `splitting total across Wi-Fi and mobile has no concavity inflation`() {
        val split = computeStackedSegmentHeights(250L, 250L, 1_000L, 100f, 4f)
        val single = computeStackedSegmentHeights(500L, 0L, 1_000L, 100f, 4f)

        assertEquals(single.primaryPx / 2f, split.primaryPx, 0.001f)
        assertEquals(single.primaryPx / 2f, split.secondaryPx, 0.001f)
        assertEquals(single.primaryPx, split.primaryPx + split.secondaryPx, 0.001f)
    }

    @Test
    fun `computeSharedTrafficMax picks peak across both directions and floors at 1L`() {
        assertEquals(1L, computeSharedTrafficMax(emptyList(), emptyList()))
        assertEquals(1L, computeSharedTrafficMax(listOf(0L, -10L), listOf(0L)))
        assertEquals(900L, computeSharedTrafficMax(listOf(900L, 100L), listOf(200L, 300L)))
        assertEquals(1_200L, computeSharedTrafficMax(listOf(400L), listOf(1_200L, 500L)))
    }

    @Test
    fun `dual segments keep tiny non-zero mobile visible without overflowing available height`() {
        val result = computeStackedSegmentHeights(
            primaryBytes = 100_000_000L,
            secondaryBytes = 1_000L,
            maxBytes = 100_001_000L,
            availablePx = 100f,
            minSegmentPx = 6f
        )

        assertTrue(result.secondaryPx >= 6f)
        assertTrue(result.primaryPx + result.secondaryPx <= 100.001f)
        assertEquals(94f, result.primaryPx, 0.001f)
        assertEquals(6f, result.secondaryPx, 0.001f)
    }

    @Test
    fun `dual segments stay bounded when tiny available height forces small floor`() {
        val result = computeStackedSegmentHeights(
            primaryBytes = 50L,
            secondaryBytes = 50L,
            maxBytes = 100L,
            availablePx = 6f,
            minSegmentPx = 5f
        )

        assertEquals(3f, result.primaryPx, 0.001f)
        assertEquals(3f, result.secondaryPx, 0.001f)
        assertTrue(result.primaryPx + result.secondaryPx <= 6.001f)
    }

    @Test
    fun `computeSingleSegmentHeight handles zero, floor, and full bar for blocked mode`() {
        assertEquals(0f, computeSingleSegmentHeight(0L, 100L, 120f, 4f), 0.001f)
        assertEquals(4f, computeSingleSegmentHeight(1L, 10_000L, 120f, 4f), 0.001f)
        assertEquals(60f, computeSingleSegmentHeight(50L, 100L, 120f, 4f), 0.001f)
        assertEquals(120f, computeSingleSegmentHeight(150L, 100L, 120f, 4f), 0.001f)
    }

    @Test
    fun `ensureContrastColor guarantees WCAG AA for upload, download, and blocked across all six Rethink themes`() {
        data class ThemePalette(
            val name: String,
            val cardBg: Int,
            val primaryText: Int,
            val txHue: Int,
            val rxHue: Int,
            val blockedHue: Int,
            val isLight: Boolean
        )

        val themes = listOf(
            ThemePalette("Dark", 0xFF1F2227.toInt(), 0xFFECEFF4.toInt(), 0xFF6FA6D8.toInt(), 0xFFA994DC.toInt(), 0xFFF57D92.toInt(), false),
            ThemePalette("Light", 0xFFEFEFF3.toInt(), 0xFF1A1C20.toInt(), 0xFF2478D6.toInt(), 0xFF8B4FD1.toInt(), 0xFFBF263B.toInt(), true),
            ThemePalette("TrueBlack", 0xFF15171A.toInt(), 0xFFEEF0F3.toInt(), 0xFF74ACD9.toInt(), 0xFFAD98E0.toInt(), 0xFFF57D92.toInt(), false),
            ThemePalette("LightPlus", 0xFFE6F4F2.toInt(), 0xFF122120.toInt(), 0xFF2279C9.toInt(), 0xFF894EC9.toInt(), 0xFFBF263B.toInt(), true),
            ThemePalette("DarkPlus", 0xFF13222B.toInt(), 0xFFDCE8F2.toInt(), 0xFF6DA6D4.toInt(), 0xFFA595D8.toInt(), 0xFFF37E82.toInt(), false),
            ThemePalette("DarkFrost", 0xFF121419.toInt(), 0xFFF2F4F7.toInt(), 0xFF82B6E6.toInt(), 0xFFBBA8E8.toInt(), 0xFFF57A90.toInt(), false)
        )

        for (t in themes) {
            val accentAlpha = if (t.isLight) 0xFF else 0xEB
            val unmeteredAlpha = if (t.isLight) 0xEB else 0xDB

            val txText = ensureContrastColor((accentAlpha shl 24) or (t.txHue and 0xFFFFFF), t.cardBg, t.primaryText, 4.5)
            val rxText = ensureContrastColor((accentAlpha shl 24) or (t.rxHue and 0xFFFFFF), t.cardBg, t.primaryText, 4.5)
            val blockedText = ensureContrastColor((accentAlpha shl 24) or (t.blockedHue and 0xFFFFFF), t.cardBg, t.primaryText, 4.5)
            val txBar = ensureContrastColor((unmeteredAlpha shl 24) or (t.txHue and 0xFFFFFF), t.cardBg, t.primaryText, 3.0)
            val rxBar = ensureContrastColor((unmeteredAlpha shl 24) or (t.rxHue and 0xFFFFFF), t.cardBg, t.primaryText, 3.0)
            val blockedBar = ensureContrastColor((unmeteredAlpha shl 24) or (t.blockedHue and 0xFFFFFF), t.cardBg, t.primaryText, 3.0)

            assertTrue("${t.name} upload text contrast", contrastRatio(txText, t.cardBg) >= 4.5)
            assertTrue("${t.name} download text contrast", contrastRatio(rxText, t.cardBg) >= 4.5)
            assertTrue("${t.name} blocked text contrast", contrastRatio(blockedText, t.cardBg) >= 4.5)
            assertTrue("${t.name} upload Wi-Fi bar contrast", contrastRatio(txBar, t.cardBg) >= 3.0)
            assertTrue("${t.name} download Wi-Fi bar contrast", contrastRatio(rxBar, t.cardBg) >= 3.0)
            assertTrue("${t.name} blocked bar contrast", contrastRatio(blockedBar, t.cardBg) >= 3.0)
        }
    }

    @Test
    fun `computeAllowedBarLayout places icon at top and splits remaining height equally`() {
        val layout = computeAllowedBarLayout(
            totalHeight = 348f,
            iconSizePx = 42f,
            iconGapPx = 15f,
            halfGapPx = 9f
        )

        assertEquals(0f, layout.iconTop, 0.001f)
        assertEquals(57f, layout.uploadTop, 0.001f)
        assertEquals(198f, layout.uploadBottom, 0.001f)
        assertEquals(207f, layout.downloadTop, 0.001f)
        assertEquals(348f, layout.downloadBottom, 0.001f)
        assertEquals(
            layout.uploadBottom - layout.uploadTop,
            layout.downloadBottom - layout.downloadTop,
            0.001f
        )
    }

    @Test
    fun `computeAllowedBarLayout keeps bounds non-inverted for tiny and zero heights`() {
        for (totalHeight in listOf(0f, 20f, 57f, 60f)) {
            val layout = computeAllowedBarLayout(
                totalHeight = totalHeight,
                iconSizePx = 42f,
                iconGapPx = 15f,
                halfGapPx = 9f
            )

            assertEquals(0f, layout.iconTop, 0.001f)
            assertTrue(layout.uploadTop >= 0f)
            assertTrue(layout.uploadBottom >= layout.uploadTop)
            assertTrue(layout.downloadTop >= layout.uploadBottom)
            assertTrue(layout.downloadBottom >= layout.downloadTop)
            assertTrue(layout.downloadBottom <= totalHeight + 0.001f)
        }
    }
}
