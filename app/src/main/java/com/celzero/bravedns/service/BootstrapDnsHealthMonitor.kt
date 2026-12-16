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
package com.celzero.bravedns.service

import android.os.SystemClock
import com.celzero.firestack.backend.Backend
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Tracks consecutive live bootstrap DNS failures (`Backend.Default` / `Backend.Bootstrap`)
 * within a rolling time window and coordinates one-shot non-DNS connectivity verification and
 * alert lifecycle.
 */
class BootstrapDnsHealthMonitor(
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val minFailureSpanMs: Long = DEFAULT_MIN_FAILURE_SPAN_MS,
    private val warmupMs: Long = DEFAULT_WARMUP_MS,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {

    init {
        require(failureThreshold > 0) { "failureThreshold must be positive" }
        require(windowMs > 0L) { "windowMs must be positive" }
        require(minFailureSpanMs in 0L..windowMs) { "minFailureSpanMs must be in 0..windowMs" }
        require(warmupMs >= 0L) { "warmupMs must be non-negative" }
    }

    sealed class ResponseAction {
        data object None : ResponseAction()

        data class ProbeConnectivity(
            val generation: Long,
            val failureCount: Int,
            val lastStatus: Int
        ) : ResponseAction()

        data object DismissNotification : ResponseAction()
    }

    sealed class ProbeAction {
        data object None : ProbeAction()

        data object ShowNotification : ProbeAction()
    }

    private val lock = ReentrantLock()
    private val failureTimestamps = ArrayDeque<Long>()
    private var probeInFlight = false
    private var alertShown = false
    private var generation = 0L
    private var warmupUntilMs: Long = nowMs() + warmupMs

    /**
     * Evaluates a Firestack DNS response summary and returns the next monitor action.
     * Cached entries and non-bootstrap transports are ignored.
     */
    fun onDnsResponse(transportId: String?, status: Int, cached: Boolean): ResponseAction {
        if (!isBootstrapTransportId(transportId) || cached) {
            return ResponseAction.None
        }

        lock.withLock {
            if (status == Backend.Complete) {
                failureTimestamps.clear()
                generation++
                probeInFlight = false
                return if (alertShown) {
                    alertShown = false
                    ResponseAction.DismissNotification
                } else {
                    ResponseAction.None
                }
            }

            if (!isUnreachableFailureStatus(status)) {
                return ResponseAction.None
            }

            if (alertShown || probeInFlight) {
                return ResponseAction.None
            }

            val now = nowMs()
            if (now < warmupUntilMs) {
                return ResponseAction.None
            }
            while (failureTimestamps.isNotEmpty() && now - failureTimestamps.first() > windowMs) {
                failureTimestamps.removeFirst()
            }
            failureTimestamps.addLast(now)

            val spanMs = now - failureTimestamps.first()
            return if (failureTimestamps.size >= failureThreshold && spanMs >= minFailureSpanMs) {
                probeInFlight = true
                ResponseAction.ProbeConnectivity(
                    generation = generation,
                    failureCount = failureTimestamps.size,
                    lastStatus = status
                )
            } else {
                ResponseAction.None
            }
        }
    }

    /**
     * Completes an in-flight non-DNS connectivity probe for [probeGeneration].
     * Stale probe completions (after recovery or [reset]) are ignored.
     */
    fun onProbeResult(probeGeneration: Long, isOnlineWithoutDns: Boolean): ProbeAction {
        lock.withLock {
            if (probeGeneration != generation) {
                return ProbeAction.None
            }
            probeInFlight = false
            failureTimestamps.clear()
            if (isOnlineWithoutDns && !alertShown) {
                alertShown = true
                return ProbeAction.ShowNotification
            }
            return ProbeAction.None
        }
    }

    /** Returns `true` when the unreachable alert is currently marked active. */
    fun isAlertActive(): Boolean {
        lock.withLock {
            return alertShown
        }
    }

    /**
     * Resets all failure, probe, and alert state (e.g., on bootstrap config change, network
     * transition, or VPN teardown). Returns `true` if an alert was active before resetting.
     */
    fun reset(): Boolean {
        lock.withLock {
            val wasAlertShown = alertShown
            failureTimestamps.clear()
            probeInFlight = false
            alertShown = false
            generation++
            warmupUntilMs = nowMs() + warmupMs
            return wasAlertShown
        }
    }

    companion object {
        const val DEFAULT_FAILURE_THRESHOLD = 8
        const val DEFAULT_WINDOW_MS = 60_000L
        const val DEFAULT_MIN_FAILURE_SPAN_MS = 10_000L
        const val DEFAULT_WARMUP_MS = 15_000L

        fun isBootstrapTransportId(id: String?): Boolean {
            if (id.isNullOrBlank()) return false
            val base = id.removePrefix(Backend.CT)
            return base == Backend.Default || base == Backend.Bootstrap
        }

        fun isUnreachableFailureStatus(status: Int): Boolean {
            return status == Backend.SendFailed ||
                status == Backend.NoResponse ||
                status == Backend.TransportError
        }
    }
}
