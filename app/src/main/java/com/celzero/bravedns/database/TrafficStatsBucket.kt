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
package com.celzero.bravedns.database

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * One 10-minute bucket of device-wide traffic, persisted by
 * TrafficStatsAggregator for the home-screen traffic spline chart.
 *
 * [bucketStartMs] is the epoch-aligned 10-minute floor of the bucket; the row
 * is upserted on every sampler push (partial values) and frozen when the
 * bucket ends. Byte totals cover the bucket; percentile columns are
 * Go-computed rates (bytes/sec) over the throughput samples pushed within the
 * bucket — zeros mean "no percentile data" (tunnel down / drain failed), never
 * "idle traffic". [sampleCount] is the number of pushes landing in the
 * bucket; zero marks an unsampled (VPN-off) bucket.
 */
@Entity(tableName = "TrafficStatsBucket")
data class TrafficStatsBucket(
    @PrimaryKey val bucketStartMs: Long,
    val txBytes: Long,
    val rxBytes: Long,
    val txP25: Long,
    val txP50: Long,
    val txP75: Long,
    val txP99: Long,
    val rxP25: Long,
    val rxP50: Long,
    val rxP75: Long,
    val rxP99: Long,
    val sampleCount: Int,
    val updatedAt: Long
)
