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
    fun `formatCompactRate formats B, K, M, G with optional per-second suffix`() {
        assertEquals("0B/s", formatCompactRate(0L))
        assertEquals("512B/s", formatCompactRate(512L))
        assertEquals("12K/s", formatCompactRate(12L * 1024L))
        assertEquals("2.5M/s", formatCompactRate((2.5 * 1024 * 1024).toLong()))
        assertEquals("1.5G/s", formatCompactRate((1.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("12K", formatCompactRate(12L * 1024L, includePerSec = false))
    }

    @Test
    fun `formatCompactRateRange formats distinct ranges and collapses equal rounded values`() {
        assertEquals("0B/s", formatCompactRateRange(0L, 0L))
        assertEquals("0B", formatCompactRateRange(0L, 0L, includePerSec = false))
        assertEquals("48K–180K/s", formatCompactRateRange(48L * 1024L, 180L * 1024L))
        assertEquals("48K–180K", formatCompactRateRange(48L * 1024L, 180L * 1024L, includePerSec = false))
        assertEquals("512B–2.5M/s", formatCompactRateRange(512L, (2.5 * 1024 * 1024).toLong()))
        assertEquals("48K/s", formatCompactRateRange(48L * 1024L, 48L * 1024L + 100L))
        assertEquals("200K/s", formatCompactRateRange(200L * 1024L, 100L * 1024L))
        assertEquals("0B/s", formatCompactRateRange(-10L, -2L))
    }

    @Test
    fun `ensureContrastColor guarantees WCAG AA for blue upload and reddish download across all six Rethink themes`() {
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
            ThemePalette("Dark", 0xFF24262A.toInt(), 0xFFFDFDFD.toInt(), 0xFFCAC4D0.toInt(), 0xFF64B5F6.toInt(), 0xFFFF4081.toInt(), false),
            ThemePalette("Light", 0xFFF3F3F3.toInt(), 0xFF1C1B1F.toInt(), 0xFF49454F.toInt(), 0xFF1565C0.toInt(), 0xFFD12600.toInt(), true),
            ThemePalette("TrueBlack", 0xFF1E1E1E.toInt(), 0xFFF2F2F2.toInt(), 0xFFFDFDFD.toInt(), 0xFF64B5F6.toInt(), 0xFFFF4081.toInt(), false),
            ThemePalette("LightPlus", 0xFFEAF7F5.toInt(), 0xFF000000.toInt(), 0xFF000000.toInt(), 0xFF1565C0.toInt(), 0xFFFF4B5C.toInt(), true),
            ThemePalette("DarkPlus", 0xFF16242C.toInt(), 0xFFD0E1F2.toInt(), 0xFFBAC7D3.toInt(), 0xFF64B5F6.toInt(), 0xFFFF5A5E.toInt(), false),
            ThemePalette("DarkFrost", 0xFF111216.toInt(), 0xFFF2F2F2.toInt(), 0xFFFDFDFD.toInt(), 0xFF64B5F6.toInt(), 0xFFFF4081.toInt(), false)
        )

        for (t in themes) {
            val accentAlpha = if (t.isLight) 0xFF else 0xEB
            val p50Alpha = if (t.isLight) 0xEB else 0xD9
            val labelAlpha = if (t.isLight) 0xCC else 0xB8

            val txText = ensureContrastColor((accentAlpha shl 24) or (t.txHue and 0xFFFFFF), t.cardBg, t.primaryText, 4.5)
            val rxText = ensureContrastColor((accentAlpha shl 24) or (t.rxHue and 0xFFFFFF), t.cardBg, t.primaryText, 4.5)
            val txP50 = ensureContrastColor((p50Alpha shl 24) or (t.txHue and 0xFFFFFF), t.cardBg, t.primaryText, 3.0)
            val rxP50 = ensureContrastColor((p50Alpha shl 24) or (t.rxHue and 0xFFFFFF), t.cardBg, t.primaryText, 3.0)
            val labelText = ensureContrastColor((labelAlpha shl 24) or (t.secondaryText and 0xFFFFFF), t.cardBg, t.primaryText, 4.5)

            assertTrue("${t.name} TX text contrast", contrastRatio(txText, t.cardBg) >= 4.5)
            assertTrue("${t.name} RX text contrast", contrastRatio(rxText, t.cardBg) >= 4.5)
            assertTrue("${t.name} TX P50 contrast", contrastRatio(txP50, t.cardBg) >= 3.0)
            assertTrue("${t.name} RX P50 contrast", contrastRatio(rxP50, t.cardBg) >= 3.0)
            assertTrue("${t.name} HUD label contrast", contrastRatio(labelText, t.cardBg) >= 4.5)
        }
    }

    @Test
    fun `monotone spline tangents stop at local extrema`() {
        val tangents = monotoneSplineTangents(floatArrayOf(0f, 10f, 0f))

        assertEquals(0f, tangents[1], 0f)
    }
}
