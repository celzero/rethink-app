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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrafficSplineMathTest {

    @Test
    fun `three bucket smoothing uses centered weighted average`() {
        val values = floatArrayOf(10f, 100f, 10f)

        val smoothed = smoothThreeBucketSeries(values, booleanArrayOf(true, true, true))

        assertArrayEquals(floatArrayOf(40f, 55f, 40f), smoothed, 0.001f)
        assertArrayEquals(floatArrayOf(10f, 100f, 10f), values, 0f)
    }

    @Test
    fun `smoothing does not cross invalid gaps`() {
        val values = floatArrayOf(10f, 1_000f, 30f)

        val smoothed = smoothThreeBucketSeries(values, booleanArrayOf(true, false, true))

        assertArrayEquals(floatArrayOf(10f, 1_000f, 30f), smoothed, 0f)
    }

    @Test
    fun `same smoothing weights preserve percentile ordering`() {
        val valid = booleanArrayOf(true, true, true)
        val lower = smoothThreeBucketSeries(floatArrayOf(1f, 20f, 2f), valid)
        val upper = smoothThreeBucketSeries(floatArrayOf(10f, 200f, 20f), valid)

        for (i in lower.indices) {
            assertTrue(lower[i] <= upper[i])
        }
    }

    @Test
    fun `prepareQuantileSeries keeps P50 inside P25-P75 and P75 inside P99 across bursts`() {
        val valid = booleanArrayOf(true, true, true, true)
        val series = prepareQuantileSeries(
            rawP25 = floatArrayOf(0f, 10f, 50f, 0f),
            rawP50 = floatArrayOf(0f, 100f, 60f, 0f),
            rawP75 = floatArrayOf(0f, 500f, 80f, 0f),
            rawP99 = floatArrayOf(0f, 2_000f, 100f, 0f),
            valid = valid
        )

        for (i in valid.indices) {
            assertTrue("index $i: p25=${series.p25[i]} <= p50=${series.p50[i]}", series.p25[i] <= series.p50[i])
            assertTrue("index $i: p50=${series.p50[i]} <= p75=${series.p75[i]}", series.p50[i] <= series.p75[i])
            assertTrue("index $i: p75=${series.p75[i]} <= p99=${series.p99[i]}", series.p75[i] <= series.p99[i])
        }
        // Idle sampled buckets stay valid and smoothly taper instead of being dropped
        assertTrue(series.p50[0] > 0f)
        assertTrue(series.p99[1] > series.p75[1])
    }

    @Test
    fun `prepareQuantileSeries clamps inverted or negative inputs monotonically`() {
        val valid = booleanArrayOf(true, true)
        val series = prepareQuantileSeries(
            rawP25 = floatArrayOf(-5f, 30f),
            rawP50 = floatArrayOf(10f, 20f),
            rawP75 = floatArrayOf(5f, 10f),
            rawP99 = floatArrayOf(2f, 5f),
            valid = valid
        )

        for (i in valid.indices) {
            assertTrue(series.p25[i] >= 0f)
            assertTrue(series.p25[i] <= series.p50[i])
            assertTrue(series.p50[i] <= series.p75[i])
            assertTrue(series.p75[i] <= series.p99[i])
        }
    }

    @Test
    fun `summarizeQuantileRates computes medians over active buckets and peak P99`() {
        val summary = summarizeQuantileRates(
            p25 = longArrayOf(0L, 100L, 200L, 400L, 0L),
            p50 = longArrayOf(0L, 300L, 600L, 900L, 0L),
            p75 = longArrayOf(0L, 800L, 1_200L, 1_600L, 0L),
            p99 = longArrayOf(0L, 2_000L, 9_000L, 4_000L, 0L),
            sampled = booleanArrayOf(false, true, true, true, true)
        )

        assertEquals(200L, summary.p25)
        assertEquals(600L, summary.p50)
        assertEquals(1_200L, summary.p75)
        assertEquals(9_000L, summary.p99)
    }

    @Test
    fun `summarizeQuantileRates returns zeros when no active samples exist`() {
        val summary = summarizeQuantileRates(
            p25 = longArrayOf(0L, 0L),
            p50 = longArrayOf(0L, 0L),
            p75 = longArrayOf(0L, 0L),
            p99 = longArrayOf(0L, 0L),
            sampled = booleanArrayOf(false, true)
        )

        assertEquals(QuantileSummary(0L, 0L, 0L, 0L), summary)
    }

    @Test
    fun `findNearestInspectSlot snaps within radius to nearest sampled slot`() {
        val sampled = booleanArrayOf(false, false, true, false, false, false, false)

        assertEquals(2, findNearestInspectSlot(sampled, tappedIndex = 2, searchRadius = 2))
        assertEquals(2, findNearestInspectSlot(sampled, tappedIndex = 4, searchRadius = 2))
        assertEquals(2, findNearestInspectSlot(sampled, tappedIndex = 0, searchRadius = 2))
        // Outside snap radius falls back to the tapped unsampled slot
        assertEquals(6, findNearestInspectSlot(sampled, tappedIndex = 6, searchRadius = 2))
    }

    @Test
    fun `formatCompactBytes formats B, KB, MB, GB, TB cleanly`() {
        assertEquals("0B", formatCompactBytes(0L))
        assertEquals("0B", formatCompactBytes(-10L))
        assertEquals("512B", formatCompactBytes(512L))
        assertEquals("12KB", formatCompactBytes(12L * 1024L))
        assertEquals("1.5MB", formatCompactBytes((1.5 * 1024 * 1024).toLong()))
        assertEquals("42MB", formatCompactBytes(42L * 1024L * 1024L))
        assertEquals("1.5GB", formatCompactBytes((1.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("2.0TB", formatCompactBytes(2L * 1024L * 1024L * 1024L * 1024L))
    }

    @Test
    fun `formatCompactRate formats bps, Kbps, Mbps, Gbps with optional ps suffix`() {
        assertEquals("0bps", formatCompactRate(0L))
        assertEquals("0bps", formatCompactRate(-10L))
        assertEquals("512bps", formatCompactRate(64L))
        assertEquals("96Kbps", formatCompactRate(12_000L))
        assertEquals("999Kbps", formatCompactRate(124_937L))
        assertEquals("1.0Mbps", formatCompactRate(124_938L))
        assertEquals("2.5Mbps", formatCompactRate(312_500L))
        assertEquals("1.0Gbps", formatCompactRate(124_993_750L))
        assertEquals("1.2Gbps", formatCompactRate(150_000_000L))
        assertEquals("96Kb", formatCompactRate(12_000L, includePerSec = false))
        assertEquals("2.5Mb", formatCompactRate(312_500L, includePerSec = false))
    }

    @Test
    fun `formatCompactRateRange formats distinct bit-rate ranges and collapses equal values`() {
        assertEquals("0bps", formatCompactRateRange(0L, 0L))
        assertEquals("0b", formatCompactRateRange(0L, 0L, includePerSec = false))
        assertEquals("48Kb–180Kbps", formatCompactRateRange(6_000L, 22_500L))
        assertEquals("48Kb–180Kb", formatCompactRateRange(6_000L, 22_500L, includePerSec = false))
        assertEquals("512b–2.5Mbps", formatCompactRateRange(64L, 312_500L))
        assertEquals("48Kbps", formatCompactRateRange(6_000L, 6_010L))
        assertEquals("200Kbps", formatCompactRateRange(25_000L, 12_500L))
        assertEquals("0bps", formatCompactRateRange(-10L, -2L))
    }

    @Test
    fun `niceAxisScaleBytesPerSec and formatAxisRate produce clean integer Y-axis bounds`() {
        val inputsAndExpected = listOf(
            // 10.3 Mbps -> 12 Mbps
            (10_300_000f / 8f) to "12Mbps",
            // 12.1 Mbps -> 15 Mbps
            (12_100_000f / 8f) to "15Mbps",
            // 103.23 Mbps -> 125 Mbps
            (103_230_000f / 8f) to "125Mbps",
            // 850 Mbps -> 1 Gbps
            (850_000_000f / 8f) to "1Gbps",
            // 1024 B/s (8.192 Kbps) -> 10 Kbps
            1024f to "10Kbps"
        )
        for ((input, expectedLabel) in inputsAndExpected) {
            val snapped = niceAxisScaleBytesPerSec(input)
            assertTrue("expected snapped >= input for $input ($snapped)", snapped >= input)
            assertEquals(expectedLabel, formatAxisRate(snapped.toLong()))
        }

        assertEquals("12Mb", formatAxisRate(niceAxisScaleBytesPerSec(10_300_000f / 8f).toLong(), includePerSec = false))
        assertEquals("0bps", formatAxisRate(0L))
        assertEquals("0b", formatAxisRate(0L, includePerSec = false))
    }

    @Test
    fun `splitValueAndUnitRuns splits totals, rates, and ranges with lowercase units`() {
        assertEquals(emptyList<HudTextRun>(), splitValueAndUnitRuns(""))

        assertEquals(
            listOf(HudTextRun("0", HudTextRunKind.VALUE), HudTextRun("b", HudTextRunKind.UNIT)),
            splitValueAndUnitRuns("0B")
        )
        assertEquals(
            listOf(HudTextRun("512", HudTextRunKind.VALUE), HudTextRun("b", HudTextRunKind.UNIT)),
            splitValueAndUnitRuns("512B")
        )
        assertEquals(
            listOf(HudTextRun("12", HudTextRunKind.VALUE), HudTextRun("kb", HudTextRunKind.UNIT)),
            splitValueAndUnitRuns("12KB")
        )
        assertEquals(
            listOf(HudTextRun("148", HudTextRunKind.VALUE), HudTextRun("mb", HudTextRunKind.UNIT)),
            splitValueAndUnitRuns("148MB")
        )
        assertEquals(
            listOf(HudTextRun("1.5", HudTextRunKind.VALUE), HudTextRun("gb", HudTextRunKind.UNIT)),
            splitValueAndUnitRuns("1.5GB")
        )
        assertEquals(
            listOf(HudTextRun("2.0", HudTextRunKind.VALUE), HudTextRun("tb", HudTextRunKind.UNIT)),
            splitValueAndUnitRuns("2.0TB")
        )
        assertEquals(
            listOf(HudTextRun("0", HudTextRunKind.VALUE), HudTextRun("bps", HudTextRunKind.UNIT)),
            splitValueAndUnitRuns("0bps")
        )
        assertEquals(
            listOf(HudTextRun("96", HudTextRunKind.VALUE), HudTextRun("kbps", HudTextRunKind.UNIT)),
            splitValueAndUnitRuns("96Kbps")
        )
        assertEquals(
            listOf(HudTextRun("2.5", HudTextRunKind.VALUE), HudTextRun("mbps", HudTextRunKind.UNIT)),
            splitValueAndUnitRuns("2.5Mbps")
        )
        assertEquals(
            listOf(HudTextRun("1.2", HudTextRunKind.VALUE), HudTextRun("gbps", HudTextRunKind.UNIT)),
            splitValueAndUnitRuns("1.2Gbps")
        )
        assertEquals(
            listOf(HudTextRun("96", HudTextRunKind.VALUE), HudTextRun("kb", HudTextRunKind.UNIT)),
            splitValueAndUnitRuns("96Kb")
        )
        assertEquals(
            listOf(
                HudTextRun("48", HudTextRunKind.VALUE),
                HudTextRun("kb", HudTextRunKind.UNIT),
                HudTextRun("–", HudTextRunKind.SEPARATOR),
                HudTextRun("180", HudTextRunKind.VALUE),
                HudTextRun("kbps", HudTextRunKind.UNIT)
            ),
            splitValueAndUnitRuns("48Kb–180Kbps")
        )
        assertEquals(
            listOf(
                HudTextRun("512", HudTextRunKind.VALUE),
                HudTextRun("b", HudTextRunKind.UNIT),
                HudTextRun("–", HudTextRunKind.SEPARATOR),
                HudTextRun("2.5", HudTextRunKind.VALUE),
                HudTextRun("mbps", HudTextRunKind.UNIT)
            ),
            splitValueAndUnitRuns("512b–2.5Mbps")
        )
    }

    @Test
    fun `ensureContrastColor guarantees WCAG AA for sky-blue upload and plum-violet download across all six Rethink themes`() {
        data class ThemePalette(
            val name: String,
            val cardBg: Int,
            val primaryText: Int,
            val secondaryText: Int,
            val txHue: Int,
            val rxHue: Int,
            val isLight: Boolean
        )

        val themes = listOf(
            ThemePalette("Dark", 0xFF1F2227.toInt(), 0xFFECEFF4.toInt(), 0xFFA8B0BC.toInt(), 0xFF6FA6D8.toInt(), 0xFFA994DC.toInt(), false),
            ThemePalette("Light", 0xFFEFEFF3.toInt(), 0xFF1A1C20.toInt(), 0xFF4B505B.toInt(), 0xFF2478D6.toInt(), 0xFF8B4FD1.toInt(), true),
            ThemePalette("TrueBlack", 0xFF15171A.toInt(), 0xFFEEF0F3.toInt(), 0xFFA6ACB5.toInt(), 0xFF74ACD9.toInt(), 0xFFAD98E0.toInt(), false),
            ThemePalette("LightPlus", 0xFFE6F4F2.toInt(), 0xFF122120.toInt(), 0xFF3F5956.toInt(), 0xFF2279C9.toInt(), 0xFF894EC9.toInt(), true),
            ThemePalette("DarkPlus", 0xFF13222B.toInt(), 0xFFDCE8F2.toInt(), 0xFF9EB3C4.toInt(), 0xFF6DA6D4.toInt(), 0xFFA595D8.toInt(), false),
            ThemePalette("DarkFrost", 0xFF121419.toInt(), 0xFFF2F4F7.toInt(), 0xFFB4BAC4.toInt(), 0xFF82B6E6.toInt(), 0xFFBBA8E8.toInt(), false)
        )

        for (t in themes) {
            val accentAlpha = if (t.isLight) 0xFF else 0xEB
            val p50Alpha = if (t.isLight) 0xEB else 0xD9
            val labelAlpha = if (t.isLight) 0xCC else 0xB8
            val unitAlpha = if (t.isLight) 0xB8 else 0xA6
            val axisAlpha = if (t.isLight) 0xC4 else 0xB8
            val peakBorderAlpha = 0x7A

            val txText = ensureContrastColor((accentAlpha shl 24) or (t.txHue and 0xFFFFFF), t.cardBg, t.primaryText, 4.5)
            val rxText = ensureContrastColor((accentAlpha shl 24) or (t.rxHue and 0xFFFFFF), t.cardBg, t.primaryText, 4.5)
            val txP50 = ensureContrastColor((p50Alpha shl 24) or (t.txHue and 0xFFFFFF), t.cardBg, t.primaryText, 3.0)
            val rxP50 = ensureContrastColor((p50Alpha shl 24) or (t.rxHue and 0xFFFFFF), t.cardBg, t.primaryText, 3.0)
            val labelText = ensureContrastColor((labelAlpha shl 24) or (t.secondaryText and 0xFFFFFF), t.cardBg, t.primaryText, 4.5)
            val unitText = ensureContrastColor((unitAlpha shl 24) or (t.secondaryText and 0xFFFFFF), t.cardBg, t.primaryText, 4.5)
            val axisText = ensureContrastColor((axisAlpha shl 24) or (t.secondaryText and 0xFFFFFF), t.cardBg, t.primaryText, 4.5)
            val txPeakBorder = ensureContrastColor((peakBorderAlpha shl 24) or (t.txHue and 0xFFFFFF), t.cardBg, t.primaryText, 3.0)
            val rxPeakBorder = ensureContrastColor((peakBorderAlpha shl 24) or (t.rxHue and 0xFFFFFF), t.cardBg, t.primaryText, 3.0)

            assertTrue("${t.name} TX text contrast", contrastRatio(txText, t.cardBg) >= 4.5)
            assertTrue("${t.name} RX text contrast", contrastRatio(rxText, t.cardBg) >= 4.5)
            assertTrue("${t.name} TX P50 contrast", contrastRatio(txP50, t.cardBg) >= 3.0)
            assertTrue("${t.name} RX P50 contrast", contrastRatio(rxP50, t.cardBg) >= 3.0)
            assertTrue("${t.name} HUD label contrast", contrastRatio(labelText, t.cardBg) >= 4.5)
            assertTrue("${t.name} HUD unit contrast", contrastRatio(unitText, t.cardBg) >= 4.5)
            assertTrue("${t.name} Y-axis text contrast", contrastRatio(axisText, t.cardBg) >= 4.5)
            assertTrue("${t.name} TX peak border contrast", contrastRatio(txPeakBorder, t.cardBg) >= 3.0)
            assertTrue("${t.name} RX peak border contrast", contrastRatio(rxPeakBorder, t.cardBg) >= 3.0)
        }
    }

    @Test
    fun `findPeakSlotIndex returns single peak, breaks ties toward most recent slot, ignores unsampled, and returns -1 when empty or zero`() {
        assertEquals(-1, findPeakSlotIndex(floatArrayOf(), booleanArrayOf()))
        assertEquals(
            -1,
            findPeakSlotIndex(
                floatArrayOf(0f, 0f, 500f),
                booleanArrayOf(true, true, false)
            )
        )
        assertEquals(
            1,
            findPeakSlotIndex(
                floatArrayOf(100f, 400f, 900f, 200f),
                booleanArrayOf(true, true, false, true)
            )
        )
        assertEquals(
            3,
            findPeakSlotIndex(
                floatArrayOf(500f, 100f, 500f, 500f, 250f),
                booleanArrayOf(true, true, true, true, true)
            )
        )
    }

    @Test
    fun `monotone spline tangents stop at local extrema`() {
        val tangents = monotoneSplineTangents(floatArrayOf(0f, 10f, 0f))

        assertEquals(0f, tangents[1], 0f)
    }

    @Test
    fun `computeLaneHudLayout keeps requested sizes within single-row headroom`() {
        val laneHeight = 75.5f
        val layout = computeLaneHudLayout(
            laneHeightPx = laneHeight,
            requestedTotalTextPx = 13f,
            requestedQuantTextPx = 8.75f,
            rowHeightForTotal = { it * 1.18f + 2f },
            plotGapPx = 2f
        )

        assertEquals(13f, layout.totalTextSizePx, 0.001f)
        assertEquals(8.75f, layout.quantTextSizePx, 0.001f)
        assertTrue(layout.headroomPx <= laneHeight * 0.32f)
    }

    @Test
    fun `computeLaneHudLayout scales smoothly at 200 percent font scale`() {
        val laneHeight = 75.5f
        val layout = computeLaneHudLayout(
            laneHeightPx = laneHeight,
            requestedTotalTextPx = 26f,
            requestedQuantTextPx = 17.5f,
            rowHeightForTotal = { it * 1.18f + 2f },
            plotGapPx = 2f
        )

        assertTrue(layout.totalTextSizePx < 21.14f)
        assertEquals(laneHeight * 0.16f, layout.quantTextSizePx, 0.001f)
        assertTrue(layout.headroomPx <= laneHeight * 0.32f)
    }
}
