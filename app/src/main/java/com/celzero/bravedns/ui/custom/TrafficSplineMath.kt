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

import kotlin.math.abs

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

    // Shape-preserving tangents keep the interpolated curves within their sample bounds.
    val secants = FloatArray(values.size - 1) { i -> values[i + 1] - values[i] }
    if (values.size == 2) return floatArrayOf(secants[0], secants[0])

    val tangents = FloatArray(values.size)
    tangents[0] = endpointTangent(secants[0], secants[1])
    tangents[tangents.lastIndex] =
        endpointTangent(secants[secants.lastIndex], secants[secants.lastIndex - 1])

    for (i in 1 until tangents.lastIndex) {
        val previous = secants[i - 1]
        val next = secants[i]
        tangents[i] =
            if (previous * next <= 0f) {
                0f
            } else {
                2f * previous * next / (previous + next)
            }
    }

    return tangents
}

private fun endpointTangent(first: Float, next: Float): Float {
    val tangent = (3f * first - next) / 2f
    if (tangent * first <= 0f) return 0f
    if (first * next < 0f && abs(tangent) > abs(3f * first)) return 3f * first
    return tangent
}
