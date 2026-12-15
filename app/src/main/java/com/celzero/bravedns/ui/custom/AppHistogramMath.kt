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

import kotlin.math.sqrt

internal data class StackedSegmentHeights(
    val primaryPx: Float,
    val secondaryPx: Float
)

/**
 * Returns the shared peak byte count across both upload and download totals,
 * floored at `1L` so empty or zero datasets never divide by zero.
 */
internal fun computeSharedTrafficMax(
    uploadTotals: Iterable<Long>,
    downloadTotals: Iterable<Long>
): Long {
    var maxVal = 1L
    for (v in uploadTotals) {
        if (v > maxVal) maxVal = v
    }
    for (v in downloadTotals) {
        if (v > maxVal) maxVal = v
    }
    return maxVal
}

/**
 * Computes pixel heights for a two-segment stacked bar within [availablePx].
 * Applies gentle square-root compression to the combined total (`primaryBytes +
 * secondaryBytes`) relative to [maxBytes], then splits that bar height
 * linearly between primary and secondary segments so Wi-Fi + Mobile always sum
 * to the exact height of the same total in one segment. Non-zero segments
 * receive at least [minSegmentPx] (bounded to half of [availablePx] when both
 * segments are present) without exceeding [availablePx].
 */
internal fun computeStackedSegmentHeights(
    primaryBytes: Long,
    secondaryBytes: Long,
    maxBytes: Long,
    availablePx: Float,
    minSegmentPx: Float
): StackedSegmentHeights {
    val p = primaryBytes.coerceAtLeast(0L)
    val s = secondaryBytes.coerceAtLeast(0L)
    val avail = availablePx.coerceAtLeast(0f)
    val maxVal = maxOf(1L, maxBytes)
    val total = p.toDouble() + s.toDouble()

    if (avail <= 0f || total <= 0.0) {
        return StackedSegmentHeights(0f, 0f)
    }

    val totalFraction = sqrt(total / maxVal.toDouble()).toFloat().coerceIn(0f, 1f)
    val targetTotalPx = avail * totalFraction

    if (s == 0L) {
        val floor = minOf(minSegmentPx.coerceAtLeast(0f), avail)
        val h = maxOf(targetTotalPx, floor).coerceAtMost(avail)
        return StackedSegmentHeights(h, 0f)
    }
    if (p == 0L) {
        val floor = minOf(minSegmentPx.coerceAtLeast(0f), avail)
        val h = maxOf(targetTotalPx, floor).coerceAtMost(avail)
        return StackedSegmentHeights(0f, h)
    }

    val floor = minOf(minSegmentPx.coerceAtLeast(0f), avail / 2f)
    val effectiveTotal = maxOf(targetTotalPx, floor * 2f).coerceAtMost(avail)
    var hPrimary = (effectiveTotal * (p.toDouble() / total)).toFloat()
    var hSecondary = effectiveTotal - hPrimary
    if (hPrimary < floor) {
        hPrimary = floor
        hSecondary = (effectiveTotal - floor).coerceAtLeast(floor)
    } else if (hSecondary < floor) {
        hSecondary = floor
        hPrimary = (effectiveTotal - floor).coerceAtLeast(floor)
    }
    return StackedSegmentHeights(hPrimary, hSecondary)
}

/**
 * Computes the height for a single-segment bar (blocked mode) within [availablePx].
 */
internal fun computeSingleSegmentHeight(
    value: Long,
    maxValue: Long,
    availablePx: Float,
    minSegmentPx: Float
): Float {
    if (value <= 0L || availablePx <= 0f) return 0f
    val maxVal = maxOf(1L, maxValue)
    val floor = minOf(minSegmentPx.coerceAtLeast(0f), availablePx)
    return maxOf(availablePx * (value.toFloat() / maxVal), floor).coerceAtMost(availablePx)
}

internal data class AllowedBarLayout(
    val iconTop: Float,
    val uploadTop: Float,
    val uploadBottom: Float,
    val downloadTop: Float,
    val downloadBottom: Float
)

/**
 * Computes vertical bounds for allowed mode with the app icon pinned at the
 * top of each slot and equal-height Upload (upper) and Download (lower) halves
 * separated by [halfGapPx] below the icon.
 */
internal fun computeAllowedBarLayout(
    totalHeight: Float,
    iconSizePx: Float,
    iconGapPx: Float,
    halfGapPx: Float
): AllowedBarLayout {
    val safeHeight = totalHeight.coerceAtLeast(0f)
    val barsTop = (iconSizePx.coerceAtLeast(0f) + iconGapPx.coerceAtLeast(0f))
        .coerceAtMost(safeHeight)
    val barsHeight = (safeHeight - barsTop).coerceAtLeast(0f)
    val effectiveGap = minOf(halfGapPx.coerceAtLeast(0f), barsHeight)
    val halfHeight = ((barsHeight - effectiveGap) / 2f).coerceAtLeast(0f)
    val uploadTop = barsTop
    val uploadBottom = uploadTop + halfHeight
    val downloadTop = uploadBottom + effectiveGap
    val downloadBottom = safeHeight.coerceAtLeast(downloadTop)
    return AllowedBarLayout(
        iconTop = 0f,
        uploadTop = uploadTop,
        uploadBottom = uploadBottom,
        downloadTop = downloadTop,
        downloadBottom = downloadBottom
    )
}
