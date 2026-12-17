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
package com.celzero.bravedns.net.go

/**
 * Byte-rate percentile estimates (bytes/sec) over one sampling window,
 * computed by the firestack P2 estimator and fed by the traffic sampler via
 * [TrafficQuantiles]. [TrafficStatsAggregator] snapshots them at bucket
 * boundaries (or VPN stop) and persists them per bucket. Zeros mean "no
 * data in this window". [txSinceMs] and [rxSinceMs] preserve each Go
 * estimator's epoch timestamp.
 */
data class TrafficPercentiles(
    val txP25: Long,
    val txP50: Long,
    val txP75: Long,
    val txP99: Long,
    val rxP25: Long,
    val rxP50: Long,
    val rxP75: Long,
    val rxP99: Long,
    /** Epoch-millisecond starts of the TX and RX Go estimator windows. */
    val txSinceMs: Long = 0L,
    val rxSinceMs: Long = txSinceMs
)
