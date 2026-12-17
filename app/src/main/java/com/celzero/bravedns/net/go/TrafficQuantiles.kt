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

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.P2Quantiles
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Byte-rate percentile estimates over one sampling window, fed by the
 * traffic sampler (bytes/sec from TrafficStats deltas) and computed by the
 * firestack P2 estimator. The caller owns the window: [all] reads the
 * in-flight estimates, [reset] returns them and starts a fresh window.
 */
interface TrafficQuantiles {
    fun add(txRate: Long, rxRate: Long)

    /** null when the go call fails; zero values mean an empty window. */
    fun all(): TrafficPercentiles?

    /** snapshot of the window that just ended; null when the go call fails. */
    fun reset(): TrafficPercentiles?

    /** Earliest TX/RX estimator epoch in milliseconds; zero signals a read failure. */
    fun since(): Long
}

/**
 * Two firestack P2Quantiles objects (tx, rx); each feeds its p25/p50/p75/p99
 * estimators the same value stream. The objects are mutex-guarded on the go
 * side and outlive tunnel updates, so calls are safe from any thread and do
 * not touch VPN state.
 */
class P2TrafficQuantiles : TrafficQuantiles {

    companion object {
        // P2QuantileEstimator.Get() returns each estimate multiplied by 1000.
        private const val GO_SCALE = 1000L
    }

    private val lock = ReentrantLock()
    private var tx: P2Quantiles = newEstimator()
    private var rx: P2Quantiles = newEstimator()

    override fun add(txRate: Long, rxRate: Long) {
        lock.withLock {
            try {
                tx.add(txRate)
                rx.add(rxRate)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "P2TrafficQuantiles; err add(tx=$txRate, rx=$rxRate): ${e.message}")
            }
        }
    }

    override fun all(): TrafficPercentiles? {
        return lock.withLock {
            try {
                val q = tx.all()
                val r = rx.all()
                TrafficPercentiles(
                    txP25 = q.p25 / GO_SCALE,
                    txP50 = q.p50 / GO_SCALE,
                    txP75 = q.p75 / GO_SCALE,
                    txP99 = q.p99 / GO_SCALE,
                    rxP25 = r.p25 / GO_SCALE,
                    rxP50 = r.p50 / GO_SCALE,
                    rxP75 = r.p75 / GO_SCALE,
                    rxP99 = r.p99 / GO_SCALE,
                    txSinceMs = q.since,
                    rxSinceMs = r.since
                )
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "P2TrafficQuantiles; err all: ${e.message}")
                null
            }
        }
    }

    override fun reset(): TrafficPercentiles? {
        return lock.withLock {
            try {
                val q = tx.reset()
                val r = rx.reset()
                TrafficPercentiles(
                    txP25 = q.p25 / GO_SCALE,
                    txP50 = q.p50 / GO_SCALE,
                    txP75 = q.p75 / GO_SCALE,
                    txP99 = q.p99 / GO_SCALE,
                    rxP25 = r.p25 / GO_SCALE,
                    rxP50 = r.p50 / GO_SCALE,
                    rxP75 = r.p75 / GO_SCALE,
                    rxP99 = r.p99 / GO_SCALE,
                    txSinceMs = q.since,
                    rxSinceMs = r.since
                )
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "P2TrafficQuantiles; err reset: ${e.message}")
                null
            }
        }
    }

    override fun since(): Long {
        return lock.withLock {
            try {
                minOf(tx.since(), rx.since())
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "P2TrafficQuantiles; err since: ${e.message}")
                0L
            }
        }
    }

    private fun newEstimator(): P2Quantiles {
        return Backend.newP2Quantiles()
    }
}
