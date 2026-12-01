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
    fun `monotone spline tangents stop at local extrema`() {
        val tangents = monotoneSplineTangents(floatArrayOf(0f, 10f, 0f))

        assertEquals(0f, tangents[1], 0f)
    }
}
