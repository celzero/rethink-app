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

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

internal class QuantileSeries(
    val p25: FloatArray,
    val p50: FloatArray,
    val p75: FloatArray,
    val p99: FloatArray
)

internal data class QuantileSummary(
    val p25: Long,
    val p50: Long,
    val p75: Long,
    val p99: Long
)

internal data class LaneHudLayout(
    val totalTextSizePx: Float,
    val quantTextSizePx: Float,
    val headroomPx: Float
)

/**
 * Resolves single-row HUD sizing once per geometry pass so lanes stay
 * vertically steady during live-rate updates.
 */
internal fun computeLaneHudLayout(
    laneHeightPx: Float,
    requestedTotalTextPx: Float,
    requestedQuantTextPx: Float,
    rowHeightForTotal: (Float) -> Float,
    plotGapPx: Float,
    maxTotalLaneRatio: Float = 0.28f,
    maxQuantLaneRatio: Float = 0.16f,
    maxHeadroomRatio: Float = 0.32f
): LaneHudLayout {
    var totalPx = requestedTotalTextPx.coerceAtMost(laneHeightPx * maxTotalLaneRatio).coerceAtLeast(1f)
    val quantPx = requestedQuantTextPx.coerceAtMost(laneHeightPx * maxQuantLaneRatio).coerceAtLeast(1f)
    var rowH = rowHeightForTotal(totalPx)
    val maxHeadroom = laneHeightPx * maxHeadroomRatio
    if (rowH + plotGapPx > maxHeadroom) {
        val usableRow = (maxHeadroom - plotGapPx).coerceAtLeast(1f)
        val scale = (usableRow / rowH.coerceAtLeast(1f)).coerceIn(0.55f, 1f)
        totalPx = (totalPx * scale).coerceAtLeast(1f)
        rowH = rowHeightForTotal(totalPx)
    }
    return LaneHudLayout(
        totalTextSizePx = totalPx,
        quantTextSizePx = quantPx,
        headroomPx = (rowH + plotGapPx).coerceAtMost(maxHeadroom)
    )
}

/**
 * Sanitizes and smooths all four quantile series with identical 3-bucket
 * weights so the P50 median always stays inside P25–P75 and P75 stays inside
 * P99.
 */
internal fun prepareQuantileSeries(
    rawP25: FloatArray,
    rawP50: FloatArray,
    rawP75: FloatArray,
    rawP99: FloatArray,
    valid: BooleanArray
): QuantileSeries {
    val n = valid.size
    require(rawP25.size == n && rawP50.size == n && rawP75.size == n && rawP99.size == n)

    val cleanP25 = FloatArray(n)
    val cleanP50 = FloatArray(n)
    val cleanP75 = FloatArray(n)
    val cleanP99 = FloatArray(n)

    for (i in 0 until n) {
        if (!valid[i]) continue
        val q25 = rawP25[i].coerceAtLeast(0f)
        val q50 = max(q25, rawP50[i].coerceAtLeast(0f))
        val q75 = max(q50, rawP75[i].coerceAtLeast(0f))
        val q99 = max(q75, rawP99[i].coerceAtLeast(0f))
        cleanP25[i] = q25
        cleanP50[i] = q50
        cleanP75[i] = q75
        cleanP99[i] = q99
    }

    val s25 = smoothThreeBucketSeries(cleanP25, valid)
    val s50 = smoothThreeBucketSeries(cleanP50, valid)
    val s75 = smoothThreeBucketSeries(cleanP75, valid)
    val s99 = smoothThreeBucketSeries(cleanP99, valid)

    for (i in 0 until n) {
        if (!valid[i]) continue
        s25[i] = s25[i].coerceAtLeast(0f)
        s50[i] = max(s25[i], s50[i])
        s75[i] = max(s50[i], s75[i])
        s99[i] = max(s75[i], s99[i])
    }

    return QuantileSeries(s25, s50, s75, s99)
}

/**
 * Summarizes per-bucket quantiles across a trailing window for the subtle HUD:
 * median of P25/P50/P75 across active sampled buckets and peak P99 across the
 * window, monotonically clamped. Returns zeros when no active samples exist.
 */
internal fun summarizeQuantileRates(
    p25: LongArray,
    p50: LongArray,
    p75: LongArray,
    p99: LongArray,
    sampled: BooleanArray
): QuantileSummary {
    val n = sampled.size
    require(p25.size == n && p50.size == n && p75.size == n && p99.size == n)

    val active25 = ArrayList<Long>()
    val active50 = ArrayList<Long>()
    val active75 = ArrayList<Long>()
    var peak99 = 0L

    for (i in 0 until n) {
        if (!sampled[i]) continue
        val q25 = p25[i].coerceAtLeast(0L)
        val q50 = max(q25, p50[i].coerceAtLeast(0L))
        val q75 = max(q50, p75[i].coerceAtLeast(0L))
        val q99 = max(q75, p99[i].coerceAtLeast(0L))
        if (q99 <= 0L) continue
        active25.add(q25)
        active50.add(q50)
        active75.add(q75)
        if (q99 > peak99) peak99 = q99
    }

    if (active50.isEmpty()) return QuantileSummary(0L, 0L, 0L, 0L)

    val sum25 = medianOf(active25)
    val sum50 = max(sum25, medianOf(active50))
    val sum75 = max(sum50, medianOf(active75))
    val sum99 = max(sum75, peak99)
    return QuantileSummary(sum25, sum50, sum75, sum99)
}

private fun medianOf(values: MutableList<Long>): Long {
    values.sort()
    val mid = values.size / 2
    return if (values.size % 2 == 1) {
        values[mid]
    } else {
        (values[mid - 1] + values[mid]) / 2L
    }
}

/**
 * Returns the index of the sampled slot with the highest positive value in
 * [values], breaking ties in favor of the most recent slot. Returns `-1` when
 * no sampled slot has a positive value.
 */
internal fun findPeakSlotIndex(values: FloatArray, valid: BooleanArray): Int {
    require(values.size == valid.size)
    var bestIndex = -1
    var bestValue = 0f
    for (i in values.indices) {
        if (!valid[i]) continue
        val v = values[i]
        if (v > 0f && v >= bestValue) {
            bestValue = v
            bestIndex = i
        }
    }
    return bestIndex
}

/**
 * Resolves a tap to the tapped slot when sampled, or snaps to the nearest
 * sampled slot within [searchRadius] slots so narrow spikes remain easy to
 * inspect on dense 144-slot charts. Falls back to [tappedIndex] inside wide
 * unsampled gaps.
 */
internal fun findNearestInspectSlot(
    sampled: BooleanArray,
    tappedIndex: Int,
    searchRadius: Int
): Int {
    if (sampled.isEmpty()) return -1
    val clamped = tappedIndex.coerceIn(0, sampled.lastIndex)
    if (sampled[clamped] || searchRadius <= 0) return clamped

    for (delta in 1..searchRadius) {
        val left = clamped - delta
        val right = clamped + delta
        val leftValid = left >= 0 && sampled[left]
        val rightValid = right < sampled.size && sampled[right]
        if (leftValid && rightValid) return right
        if (leftValid) return left
        if (rightValid) return right
    }
    return clamped
}

internal fun formatCompactBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    val v = safe.toDouble()
    return when {
        v >= TB -> String.format(Locale.US, "%.1fTB", v / TB)
        v >= GB -> String.format(Locale.US, "%.1fGB", v / GB)
        v >= 10f * MB -> String.format(Locale.US, "%.0fMB", v / MB)
        v >= MB -> String.format(Locale.US, "%.1fMB", v / MB)
        v >= KB -> String.format(Locale.US, "%.0fKB", v / KB)
        else -> "${safe}B"
    }
}

internal fun formatCompactRate(bytesPerSec: Long, includePerSec: Boolean = true): String {
    val bps = bytesPerSec.coerceAtLeast(0L).toDouble() * BITS_PER_BYTE
    val perSec = if (includePerSec) "ps" else ""
    return when {
        bps >= GBPS_ROUND_THRESHOLD ->
            String.format(Locale.US, "%.1fGb%s", bps / GBPS, perSec)
        bps >= MBPS_ROUND_THRESHOLD ->
            String.format(Locale.US, "%.1fMb%s", bps / MBPS, perSec)
        bps >= KBPS ->
            String.format(Locale.US, "%.0fKb%s", bps / KBPS, perSec)
        else ->
            String.format(Locale.US, "%.0fb%s", bps, perSec)
    }
}

/**
 * Snaps a raw Y-axis ceiling (bytes/sec) up to a clean, whole-number SI bit-rate
 * step (e.g. 10.3 Mbps -> 12 Mbps, 103.23 Mbps -> 125 Mbps).
 */
internal fun niceAxisScaleBytesPerSec(requiredBytesPerSec: Float): Float {
    if (!requiredBytesPerSec.isFinite() || requiredBytesPerSec <= 0f) return 1f
    val bps = requiredBytesPerSec.toDouble() * BITS_PER_BYTE
    if (bps < 1.0) return (1.0 / BITS_PER_BYTE).toFloat()

    var unitBase = 1.0
    while (bps / unitBase >= 1000.0) {
        unitBase *= 1000.0
    }
    val unitVal = bps / unitBase
    val niceStep = NICE_AXIS_STEPS.firstOrNull { unitVal <= it } ?: 1000.0
    return ((niceStep * unitBase) / BITS_PER_BYTE).toFloat()
}

/**
 * Formats a Y-axis scale bound as a clean whole-number SI bit-rate without
 * decimal places (e.g. `0bps`, `10Kbps`, `12Mbps`, `125Mbps`, `1Gbps`).
 */
internal fun formatAxisRate(bytesPerSec: Long, includePerSec: Boolean = true): String {
    val bps = bytesPerSec.coerceAtLeast(0L).toDouble() * BITS_PER_BYTE
    val perSec = if (includePerSec) "ps" else ""
    return when {
        bps >= AXIS_GBPS_ROUND_THRESHOLD ->
            String.format(Locale.US, "%dGb%s", Math.round(bps / GBPS), perSec)
        bps >= AXIS_MBPS_ROUND_THRESHOLD ->
            String.format(Locale.US, "%dMb%s", Math.round(bps / MBPS), perSec)
        bps >= AXIS_KBPS_ROUND_THRESHOLD ->
            String.format(Locale.US, "%dKb%s", Math.round(bps / KBPS), perSec)
        else ->
            String.format(Locale.US, "%db%s", Math.round(bps), perSec)
    }
}

internal fun formatCompactRateRange(
    lowBytesPerSec: Long,
    highBytesPerSec: Long,
    includePerSec: Boolean = true
): String {
    val low = lowBytesPerSec.coerceAtLeast(0L)
    val high = max(low, highBytesPerSec.coerceAtLeast(0L))
    val lowBase = formatCompactRate(low, includePerSec = false)
    val highBase = formatCompactRate(high, includePerSec = false)
    if (lowBase == highBase) {
        return formatCompactRate(high, includePerSec = includePerSec)
    }
    return if (includePerSec) {
        "$lowBase–${formatCompactRate(high, includePerSec = true)}"
    } else {
        "$lowBase–$highBase"
    }
}

internal enum class HudTextRunKind {
    VALUE,
    UNIT,
    SEPARATOR
}

internal data class HudTextRun(
    val text: String,
    val kind: HudTextRunKind
)

/**
 * Splits a compact byte/rate string (e.g. `"148MB"`, `"48Kb–180Kbps"`) into
 * contiguous numeric, lowercase unit, and separator runs so the canvas HUD can
 * render numeric values prominently and unit suffixes smaller and softer.
 */
internal fun splitValueAndUnitRuns(text: String): List<HudTextRun> {
    if (text.isEmpty()) return emptyList()

    val runs = ArrayList<HudTextRun>()
    var currentKind: HudTextRunKind? = null
    val buffer = StringBuilder()

    fun flush() {
        val kind = currentKind ?: return
        if (buffer.isEmpty()) return
        val chunk = buffer.toString()
        runs.add(
            HudTextRun(
                text = if (kind == HudTextRunKind.UNIT) chunk.lowercase(Locale.US) else chunk,
                kind = kind
            )
        )
        buffer.setLength(0)
    }

    for (c in text) {
        val kind = when {
            c.isLetter() -> HudTextRunKind.UNIT
            c.isDigit() || c == '.' || c == ',' -> HudTextRunKind.VALUE
            else -> HudTextRunKind.SEPARATOR
        }
        if (kind != currentKind) {
            flush()
            currentKind = kind
        }
        buffer.append(c)
    }
    flush()
    return runs
}

internal fun smoothThreeBucketSeries(values: FloatArray, valid: BooleanArray): FloatArray {
    require(values.size == valid.size)

    return FloatArray(values.size) { i ->
        if (!valid[i]) {
            values[i]
        } else {
            var weightedValue = values[i] * 2f
            var totalWeight = 2f

            if (i > 0 && valid[i - 1]) {
                weightedValue += values[i - 1]
                totalWeight += 1f
            }
            if (i < values.lastIndex && valid[i + 1]) {
                weightedValue += values[i + 1]
                totalWeight += 1f
            }

            weightedValue / totalWeight
        }
    }
}

internal fun monotoneSplineTangents(values: FloatArray): FloatArray {
    if (values.size < 2) return FloatArray(values.size)
    val tangents = FloatArray(values.size)
    val secants = FloatArray(values.size - 1)
    monotoneSplineTangentsInto(values, values.size, tangents, secants)
    return tangents
}

internal fun monotoneSplineTangentsInto(
    values: FloatArray,
    count: Int,
    tangentsOut: FloatArray,
    secantsScratch: FloatArray
) {
    if (count <= 0) return
    if (count == 1) {
        tangentsOut[0] = 0f
        return
    }

    // Shape-preserving tangents keep the interpolated curves within their sample bounds.
    for (i in 0 until count - 1) {
        secantsScratch[i] = values[i + 1] - values[i]
    }
    if (count == 2) {
        tangentsOut[0] = secantsScratch[0]
        tangentsOut[1] = secantsScratch[0]
        return
    }

    tangentsOut[0] = endpointTangent(secantsScratch[0], secantsScratch[1])
    tangentsOut[count - 1] =
        endpointTangent(secantsScratch[count - 2], secantsScratch[count - 3])

    for (i in 1 until count - 1) {
        val previous = secantsScratch[i - 1]
        val next = secantsScratch[i]
        tangentsOut[i] =
            if (previous * next <= 0f) {
                0f
            } else {
                2f * previous * next / (previous + next)
            }
    }
}

private fun endpointTangent(first: Float, next: Float): Float {
    val tangent = (3f * first - next) / 2f
    if (tangent * first <= 0f) return 0f
    if (first * next < 0f && abs(tangent) > abs(3f * first)) return 3f * first
    return tangent
}

/**
 * Pure-JVM WCAG 2.2 relative luminance for an ARGB/RGB color (alpha ignored).
 */
internal fun relativeLuminance(argb: Int): Double {
    fun channel(c: Int): Double {
        val s = (c and 0xFF) / 255.0
        return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
    }
    val r = channel(argb ushr 16)
    val g = channel(argb ushr 8)
    val b = channel(argb)
    return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

internal fun contrastRatio(foregroundArgb: Int, backgroundArgb: Int): Double {
    val l1 = relativeLuminance(compositeOverOpaque(foregroundArgb, backgroundArgb))
    val l2 = relativeLuminance(backgroundArgb)
    val lighter = maxOf(l1, l2)
    val darker = minOf(l1, l2)
    return (lighter + 0.05) / (darker + 0.05)
}

internal fun compositeOverOpaque(fgArgb: Int, bgRgb: Int): Int {
    val a = ((fgArgb ushr 24) and 0xFF) / 255.0
    if (a >= 1.0) return fgArgb or (0xFF shl 24)
    val inv = 1.0 - a
    val r = (((fgArgb ushr 16) and 0xFF) * a + ((bgRgb ushr 16) and 0xFF) * inv).toInt().coerceIn(0, 255)
    val g = (((fgArgb ushr 8) and 0xFF) * a + ((bgRgb ushr 8) and 0xFF) * inv).toInt().coerceIn(0, 255)
    val b = ((fgArgb and 0xFF) * a + (bgRgb and 0xFF) * inv).toInt().coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

/**
 * Preserves [foregroundArgb] when its composited contrast against [backgroundRgb]
 * already meets [minContrast]; otherwise blends its RGB channels incrementally
 * toward [anchorRgb] (the theme's primary text color) until [minContrast] is met.
 */
internal fun ensureContrastColor(
    foregroundArgb: Int,
    backgroundRgb: Int,
    anchorRgb: Int,
    minContrast: Double = 4.5
): Int {
    val alpha = (foregroundArgb ushr 24) and 0xFF
    val opaqueBg = backgroundRgb or (0xFF shl 24)
    if (contrastRatio(foregroundArgb, opaqueBg) >= minContrast) return foregroundArgb

    val fr = (foregroundArgb ushr 16) and 0xFF
    val fg = (foregroundArgb ushr 8) and 0xFF
    val fb = foregroundArgb and 0xFF
    val ar = (anchorRgb ushr 16) and 0xFF
    val ag = (anchorRgb ushr 8) and 0xFF
    val ab = anchorRgb and 0xFF

    for (step in 1..20) {
        val t = step / 20.0
        val r = (fr + (ar - fr) * t).toInt().coerceIn(0, 255)
        val g = (fg + (ag - fg) * t).toInt().coerceIn(0, 255)
        val b = (fb + (ab - fb) * t).toInt().coerceIn(0, 255)
        // If alpha itself prevents reaching contrast, raise alpha smoothly too
        val a = (alpha + (0xFF - alpha) * t).toInt().coerceIn(alpha, 0xFF)
        val candidate = (a shl 24) or (r shl 16) or (g shl 8) or b
        if (contrastRatio(candidate, opaqueBg) >= minContrast) return candidate
    }
    return (0xFF shl 24) or (ar shl 16) or (ag shl 8) or ab
}

private const val KB = 1024f
private const val MB = KB * 1024f
private const val GB = MB * 1024f
private const val TB = GB * 1024.0

private const val BITS_PER_BYTE = 8.0
private const val KBPS = 1_000.0
private const val MBPS = 1_000_000.0
private const val GBPS = 1_000_000_000.0
private const val MBPS_ROUND_THRESHOLD = 999_500.0
private const val GBPS_ROUND_THRESHOLD = 999_950_000.0
private const val AXIS_KBPS_ROUND_THRESHOLD = 999.5
private const val AXIS_MBPS_ROUND_THRESHOLD = 999_500.0
private const val AXIS_GBPS_ROUND_THRESHOLD = 999_500_000.0

private val NICE_AXIS_STEPS = doubleArrayOf(
    1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 8.0,
    10.0, 12.0, 15.0, 20.0, 25.0, 30.0, 40.0, 50.0, 60.0, 80.0,
    100.0, 125.0, 150.0, 200.0, 250.0, 300.0, 400.0, 500.0, 600.0, 800.0,
    1000.0
)
