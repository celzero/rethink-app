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

import android.net.TrafficStats
import android.os.SystemClock
import com.celzero.bravedns.database.TrafficStatsBucket
import com.celzero.bravedns.database.TrafficStatsRepository
import com.celzero.bravedns.net.go.TrafficPercentiles
import com.celzero.bravedns.net.go.TrafficQuantiles
import com.celzero.bravedns.util.Daemons
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import kotlin.math.max
import kotlin.time.Duration.Companion.milliseconds

/**
 * One device-wide TrafficStats reading: cumulative byte counters plus the
 * uptime anchor used to compute the sampling window.
 */
internal data class TxRxSample(val tx: Long, val rx: Long, val at: Long) {
    companion object {
        fun now(): TxRxSample =
            TxRxSample(
                TrafficStats.getTotalTxBytes(),
                TrafficStats.getTotalRxBytes(),
                SystemClock.elapsedRealtime()
            )
    }
}

/**
 * One cell of the traffic chart: a single 10-minute bucket of device-wide
 * traffic. Byte totals cover the bucket; the percentile fields are
 * Go-computed sample rates (bytes/sec) for the bucket, zero when no
 * percentile data exists. [sampleCount] is the number of sampler pushes
 * landing in the bucket; zero marks an unsampled (VPN-off) bucket.
 */
data class TrafficPulseSlot(
    val startMs: Long,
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
    val sampleCount: Int
)

/**
 * Immutable snapshot of the traffic chart: [slots] holds
 * [TrafficStatsAggregator.TOTAL_SLOTS] entries in chronological order
 * (oldest first, newest last), ending at [windowEndMs].
 */
data class TrafficPulseState(
    val windowEndMs: Long,
    val slots: List<TrafficPulseSlot>
) {
    companion object {
        fun empty(windowEndMs: Long): TrafficPulseState {
            return TrafficPulseState(
                windowEndMs,
                List(TrafficStatsAggregator.TOTAL_SLOTS) {
                    TrafficPulseSlot(
                        startMs = 0L,
                        txBytes = 0L,
                        rxBytes = 0L,
                        txP25 = 0L,
                        txP50 = 0L,
                        txP75 = 0L,
                        txP99 = 0L,
                        rxP25 = 0L,
                        rxP50 = 0L,
                        rxP75 = 0L,
                        rxP99 = 0L,
                        sampleCount = 0
                    )
                }
            )
        }
    }
}

/**
 * Collects device-wide TrafficStats deltas every few seconds, feeds the
 * firestack traffic-percentile accumulator, and persists 10-minute buckets
 * for the home-screen traffic chart.
 *
 * Mirrors LogActivityAggregator's shape: a process-wide Koin singleton over
 * epoch-aligned 10-minute ring slots, publishing immutable snapshots on a
 * StateFlow, with the database as the source of truth.
 *
 * - [start]/[stopWithFinalDrain] bracket the VPN service lifecycle; the
 *   sampler runs on its own dispatcher and never touches VPN state.
 * - Every push upserts the current (partial) bucket row, so a crash loses at
 *   most the last interval; the percentile columns keep the last values
 *   applied to the bucket (zeros until the first boundary).
 * - Percentiles are Go-computed: Kotlin feeds the sampler's rates to the P2
 *   estimator, refreshes the current bucket live, and takes the final
 *   snapshot with the estimator reset at each bucket boundary.
 * - A tick that arrives late (deep sleep, stall) has its bytes spread
 *   evenly over the buckets the gap overlaps, without a rate sample.
 * - Buckets with no rate samples (VPN off, sleep) stay zero and render as
 *   flat lines; their rows are simply absent from the database.
 */
class TrafficStatsAggregator(
    private val trafficStatsRepository: TrafficStatsRepository,
    private val quantiles: TrafficQuantiles,
    private val clock: Clock = Clock.systemDefaultZone()
) {

    companion object {
        const val BUCKET_MS = 10L * 60L * 1000L

        const val HOURS_IN_WINDOW = 24

        const val BUCKETS_PER_HOUR = 6

        const val TOTAL_SLOTS = BUCKETS_PER_HOUR * HOURS_IN_WINDOW

        const val WINDOW_MS = BUCKET_MS * TOTAL_SLOTS

        // push cadence of device-wide TrafficStats deltas to the Go
        // accumulator; tunable per the firestack contract (2-10s)
        const val PUSH_INTERVAL_MS = 5_000L

        // keep 7 days of buckets; the chart renders only the trailing 24h
        const val RETENTION_MS = 7L * 24L * 60L * 60L * 1000L

        internal const val RETENTION_CLEANUP_INTERVAL_MS = 24L * 60L * 60L * 1000L

        // per-push snapshot updates are coalesced; boundary/restore publish at once
        internal const val SNAPSHOT_PUBLISH_COALESCE_MS = 10_000L

        // cap for the stop-time percentile drain so teardown never stalls
        internal const val STOP_DRAIN_TIMEOUT_MS = 2_000L

        // a tick later than this carries an unrepresentative rate
        internal const val MAX_RATE_WINDOW_MS = 2 * PUSH_INTERVAL_MS

        private const val TAG = "TrafficStatsAggregator;"

        fun bucketFloor(timestampMs: Long): Long {
            if (timestampMs < 0) return 0
            return timestampMs - (timestampMs % BUCKET_MS)
        }

        fun slotIndex(timestampMs: Long, currentBucketStart: Long): Long {
            val bucket = bucketFloor(timestampMs) / BUCKET_MS
            val current = currentBucketStart / BUCKET_MS
            val ageBuckets = current - bucket
            if (ageBuckets !in 0..<TOTAL_SLOTS) return -1L
            return TOTAL_SLOTS - 1 - ageBuckets
        }

        fun slotStart(currentBucketStart: Long, index: Int): Long {
            return currentBucketStart - (TOTAL_SLOTS - 1 - index) * BUCKET_MS
        }

        // clamped deltas of one sampling window; TrafficStats counters reset
        // on reboot, so a negative raw delta clamps to zero
        internal fun computeDeltas(current: TxRxSample, baseline: TxRxSample): Pair<Long, Long> {
            return Pair(
                max(0L, current.tx - baseline.tx),
                max(0L, current.rx - baseline.rx)
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Daemons.make("trafficPulse"))
    private val mutex = Mutex()
    private val retentionCleanupMutex = Mutex()
    private var samplerJob: Job? = null
    private var lastRetentionCleanupMs = Long.MIN_VALUE

    private var currentBucketStart: Long = bucketFloor(clock.millis())

    private var windowSamples: Int = 0
    private var loaded: Boolean = false

    // full per-slot fidelity is kept in memory so per-push row upserts never
    // clobber percentile columns finalized by an earlier drain
    private val txBytes = LongArray(TOTAL_SLOTS)
    private val rxBytes = LongArray(TOTAL_SLOTS)
    private val txP25 = LongArray(TOTAL_SLOTS)
    private val txP50 = LongArray(TOTAL_SLOTS)
    private val txP75 = LongArray(TOTAL_SLOTS)
    private val txP99 = LongArray(TOTAL_SLOTS)
    private val rxP25 = LongArray(TOTAL_SLOTS)
    private val rxP50 = LongArray(TOTAL_SLOTS)
    private val rxP75 = LongArray(TOTAL_SLOTS)
    private val rxP99 = LongArray(TOTAL_SLOTS)
    private val sampleCounts = IntArray(TOTAL_SLOTS)

    private val _pulse =
        MutableStateFlow(TrafficPulseState.empty(bucketFloor(clock.millis()) + BUCKET_MS))
    val pulse = _pulse.asStateFlow()

    private var snapshotPending = false
    private var snapshotPublishJob: Job? = null

    fun start() {
        if (samplerJob?.isActive == true) return
        samplerJob = scope.launch { sampleLoop() }
        Logger.i(LOG_TAG_VPN, "$TAG sampler started")
    }

    /**
     * Stops the sampler and snapshots the current estimates so the in-flight
     * partial bucket keeps its percentiles. Read-only: the estimator is not
     * reset, so a restart within the same bucket continues the same window.
     */
    suspend fun stopWithFinalDrain() {
        val job = samplerJob
        samplerJob = null
        withTimeoutOrNull(STOP_DRAIN_TIMEOUT_MS.milliseconds) {
            job?.cancelAndJoin()
            val pct = quantiles.all() ?: return@withTimeoutOrNull
            val belongsToCurrentBucket = mutex.withLock {
                windowSamples > 0 && belongsToBucket(pct, currentBucketStart)
            }
            if (belongsToCurrentBucket) finalizeCurrentBucket(pct)
        }
        Logger.i(LOG_TAG_VPN, "$TAG sampler stopped")
    }

    private suspend fun sampleLoop() {
        if (!restoreFromDatabase()) return
        resetStaleWindow()
        var baseline = TxRxSample.now()
        var seeded = false
        while (true) {
            delay(PUSH_INTERVAL_MS.milliseconds)
            val curr = TxRxSample.now()

            try {
                if (!seeded) {
                    // first tick after start only anchors the baseline
                    seeded = true
                    baseline = curr
                    advanceTo(bucketFloor(clock.millis()))
                    continue
                }

                val previous = baseline
                baseline = curr
                processSample(curr, previous)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(LOG_TAG_VPN, "$TAG sample tick failed: ${e.message}", e)
            }
        }
    }

    /**
     * Applies one sampling tick. An on-time tick adds its rates to the
     * estimator and its bytes to the current bucket; a late tick (deep
     * sleep, stall) or a counter reset only spreads its bytes across the
     * buckets the gap overlaps.
     */
    internal suspend fun processSample(current: TxRxSample, baseline: TxRxSample) {
        val elapsedMs = current.at - baseline.at
        val (deltaTx, deltaRx) = computeDeltas(current, baseline)
        val nowMs = clock.millis()
        cleanupRetentionIfDue(nowMs)
        val onTime = elapsedMs in 1..MAX_RATE_WINDOW_MS

        if (elapsedMs > MAX_RATE_WINDOW_MS) {
            attributeGap(deltaTx, deltaRx, nowMs - elapsedMs, nowMs)
            Logger.d(
                LOG_TAG_VPN,
                "$TAG gap tx=$deltaTx rx=$deltaRx ms=$elapsedMs spread, no rate sample"
            )
            markSnapshotPending()
            return
        }

        advanceTo(bucketFloor(nowMs))
        ensureFreshEstimator()
        if (onTime) {
            val txRate = deltaTx * 1000L / elapsedMs
            val rxRate = deltaRx * 1000L / elapsedMs
            quantiles.add(txRate, rxRate)
            mutex.withLock { windowSamples++ }
            refreshLivePercentiles()
            recordSample(deltaTx, deltaRx)
            persistCurrentBucket()
            Logger.d(
                LOG_TAG_VPN,
                "$TAG tick tx=$deltaTx rx=$deltaRx ms=$elapsedMs rate=$txRate/$rxRate"
            )
        } else {
            Logger.d(LOG_TAG_VPN, "$TAG tick skipped ms=$elapsedMs tx=$deltaTx rx=$deltaRx")
        }
        markSnapshotPending()
    }

    // restarts the estimator when its window began in an earlier bucket
    private suspend fun resetStaleWindow() {
        ensureFreshEstimator()
    }

    /**
     * The Go timestamp is authoritative: a process or service restart may
     * leave the estimator alive across a 10-minute bucket boundary.
     */
    internal suspend fun ensureFreshEstimator() {
        mutex.withLock {
            val sinceMs = quantiles.since()
            if (sinceMs == 0L || !isInBucket(sinceMs, currentBucketStart)) {
                quantiles.reset()
                windowSamples = 0
            }
        }
    }

    /** Live edge: copies the in-flight estimates onto the current bucket. */
    internal suspend fun refreshLivePercentiles() {
        val pct = quantiles.all() ?: return
        mutex.withLock {
            if (windowSamples <= 0 || !belongsToBucket(pct, currentBucketStart)) {
                return@withLock
            }
            applyPercentilesLocked(TOTAL_SLOTS - 1, pct)
        }
    }

    /**
     * Applies one sampling window at [nowMs]: crosses the 10-minute
     * boundary if needed, then records the delta and upserts the current
     * bucket row. Internal so tests can drive ticks deterministically
     * without the real-time loop.
     */
    internal suspend fun onSample(deltaTx: Long, deltaRx: Long, nowMs: Long = clock.millis()) {
        if (!restoreFromDatabase()) return
        advanceTo(bucketFloor(nowMs))
        ensureFreshEstimator()
        quantiles.add(max(0L, deltaTx), max(0L, deltaRx))
        mutex.withLock { windowSamples++ }
        refreshLivePercentiles()
        recordSample(deltaTx, deltaRx)
        persistCurrentBucket()
    }

    /**
     * Slides the window to the bucket containing [target]: takes the final
     * snapshot with the estimator reset, assigns it to the bucket that just
     * ended, freezes that row, then slides the ring. A window without rate
     * samples leaves the ended bucket's percentiles untouched.
     */
    private suspend fun advanceTo(target: Long) {
        mutex.withLock {
            if (target <= currentBucketStart) return@withLock
            val snapshot = quantiles.reset()
            val pct =
                snapshot?.takeIf {
                    windowSamples > 0 && belongsToBucket(it, currentBucketStart)
                }
            windowSamples = 0
            val deltaBuckets = ((target - currentBucketStart) / BUCKET_MS).toInt()
            // the snapshot belongs to the bucket that just ended
            applyPercentilesLocked(TOTAL_SLOTS - 1, pct)
            persistSlotLocked(TOTAL_SLOTS - 1)
            slideLocked(deltaBuckets)
            currentBucketStart = target
            loaded = true
            publishLocked()
            Logger.d(
                LOG_TAG_VPN,
                "$TAG boundary bucket=$target txP50=${pct?.txP50} rxP50=${pct?.rxP50}"
            )
        }
    }

    // splits a late tick's bytes over the buckets the gap overlaps
    private suspend fun attributeGap(deltaTx: Long, deltaRx: Long, startMs: Long, nowMs: Long) {
        mutex.withLock {
            val elapsed = (nowMs - startMs).coerceAtLeast(1L)
            var bucket = maxOf(bucketFloor(startMs), currentBucketStart)
            val target = bucketFloor(nowMs)
            while (bucket <= target) {
                if (bucket > currentBucketStart) {
                    val snapshot = quantiles.reset()
                    val pct =
                        snapshot?.takeIf {
                            windowSamples > 0 && belongsToBucket(it, currentBucketStart)
                        }
                    applyPercentilesLocked(TOTAL_SLOTS - 1, pct)
                    persistSlotLocked(TOTAL_SLOTS - 1)
                    slideLocked(1)
                    currentBucketStart = bucket
                    windowSamples = 0
                }
                val overlap = minOf(nowMs, bucket + BUCKET_MS) - maxOf(startMs, bucket)
                val last = TOTAL_SLOTS - 1
                txBytes[last] += deltaTx * overlap / elapsed
                rxBytes[last] += deltaRx * overlap / elapsed
                persistSlotLocked(last)
                bucket += BUCKET_MS
            }
            publishLocked()
        }
    }

    private suspend fun recordSample(deltaTx: Long, deltaRx: Long) {
        mutex.withLock {
            txBytes[TOTAL_SLOTS - 1] += max(0L, deltaTx)
            rxBytes[TOTAL_SLOTS - 1] += max(0L, deltaRx)
            sampleCounts[TOTAL_SLOTS - 1] += 1
        }
    }

    private suspend fun persistCurrentBucket() {
        mutex.withLock {
            persistSlotLocked(TOTAL_SLOTS - 1)
        }
    }

    /** Test hook: publishes the current ring state immediately. */
    internal suspend fun flushSnapshot() {
        mutex.withLock {
            publishLocked()
        }
    }

    // stop-time drain: percentiles land on the current (partial) bucket
    private suspend fun finalizeCurrentBucket(pct: TrafficPercentiles) {
        mutex.withLock {
            if (!belongsToBucket(pct, currentBucketStart)) return@withLock
            applyPercentilesLocked(TOTAL_SLOTS - 1, pct)
            persistSlotLocked(TOTAL_SLOTS - 1)
            publishLocked()
        }
    }

    // caller holds [mutex]; keeps the slot's values when [pct] is null
    private fun applyPercentilesLocked(index: Int, pct: TrafficPercentiles?) {
        if (pct == null) return
        txP25[index] = pct.txP25
        txP50[index] = pct.txP50
        txP75[index] = pct.txP75
        txP99[index] = pct.txP99
        rxP25[index] = pct.rxP25
        rxP50[index] = pct.rxP50
        rxP75[index] = pct.rxP75
        rxP99[index] = pct.rxP99
    }

    // caller holds [mutex]; buckets without samples or bytes are never written
    private suspend fun persistSlotLocked(index: Int) {
        if (sampleCounts[index] <= 0 && txBytes[index] <= 0L && rxBytes[index] <= 0L) return
        val row = TrafficStatsBucket(
            bucketStartMs = slotStart(currentBucketStart, index),
            txBytes = txBytes[index],
            rxBytes = rxBytes[index],
            txP25 = txP25[index],
            txP50 = txP50[index],
            txP75 = txP75[index],
            txP99 = txP99[index],
            rxP25 = rxP25[index],
            rxP50 = rxP50[index],
            rxP75 = rxP75[index],
            rxP99 = rxP99[index],
            sampleCount = sampleCounts[index],
            updatedAt = clock.millis()
        )
        trafficStatsRepository.upsert(row)
    }

    private fun slideLocked(deltaBuckets: Int) {
        if (deltaBuckets <= 0) return
        val shift = deltaBuckets.coerceAtMost(TOTAL_SLOTS)
        slideLeft(txBytes, shift)
        slideLeft(rxBytes, shift)
        slideLeft(txP25, shift)
        slideLeft(txP50, shift)
        slideLeft(txP75, shift)
        slideLeft(txP99, shift)
        slideLeft(rxP25, shift)
        slideLeft(rxP50, shift)
        slideLeft(rxP75, shift)
        slideLeft(rxP99, shift)
        val scShift = shift.coerceAtMost(sampleCounts.size)
        System.arraycopy(sampleCounts, scShift, sampleCounts, 0, sampleCounts.size - scShift)
        sampleCounts.fill(0, sampleCounts.size - scShift, sampleCounts.size)
    }

    private fun slideLeft(arr: LongArray, shift: Int) {
        if (shift >= arr.size) {
            arr.fill(0)
            return
        }
        System.arraycopy(arr, shift, arr, 0, arr.size - shift)
        arr.fill(0, arr.size - shift, arr.size)
    }

    /**
     * Rebuilds the ring from persisted buckets over the trailing window and
     * trims rows older than the retention horizon. Called when the VPN
     * service is created; also re-anchors the window for long-lived
     * processes. Idempotent.
     */
    suspend fun restoreFromDatabase(): Boolean {
        try {
            mutex.withLock {
                if (loaded) return@withLock
                val now = clock.millis()
                val bucketStart = bucketFloor(now)
                val rows = trafficStatsRepository.getBuckets(
                    bucketStart - (TOTAL_SLOTS - 1) * BUCKET_MS,
                    bucketStart + BUCKET_MS
                )
                currentBucketStart = bucketStart
                windowSamples = 0
                for (row in rows) {
                    val idx = slotIndex(row.bucketStartMs, currentBucketStart)
                    if (idx < 0) continue
                    val i = idx.toInt()
                    txBytes[i] = row.txBytes
                    rxBytes[i] = row.rxBytes
                    txP25[i] = row.txP25
                    txP50[i] = row.txP50
                    txP75[i] = row.txP75
                    txP99[i] = row.txP99
                    rxP25[i] = row.rxP25
                    rxP50[i] = row.rxP50
                    rxP75[i] = row.rxP75
                    rxP99[i] = row.rxP99
                    sampleCounts[i] = row.sampleCount
                }
                loaded = true
                publishLocked()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(LOG_TAG_VPN, "$TAG restore failed: ${e.message}", e)
            return false
        }
        cleanupRetentionIfDue(clock.millis())
        return true
    }

    private suspend fun cleanupRetentionIfDue(nowMs: Long) {
        retentionCleanupMutex.withLock {
            val lastCleanupMs = lastRetentionCleanupMs
            if (lastCleanupMs != Long.MIN_VALUE &&
                nowMs >= lastCleanupMs &&
                nowMs - lastCleanupMs < RETENTION_CLEANUP_INTERVAL_MS
            ) {
                return@withLock
            }

            try {
                trafficStatsRepository.deleteOlderThan(nowMs - RETENTION_MS)
                lastRetentionCleanupMs = nowMs
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastRetentionCleanupMs = nowMs
                Logger.e(LOG_TAG_VPN, "$TAG retention cleanup failed: ${e.message}", e)
            }
        }
    }

    /**
     * Memory-only re-anchor for the UI: slides the window to the current
     * bucket, finalising the bucket that ended like a sampler boundary,
     * and republishes, keeping the chart's time axis aligned with
     * wall-clock hour labels after VPN-off gaps.
     */
    suspend fun reanchor() {
        if (!restoreFromDatabase()) return
        advanceTo(bucketFloor(clock.millis()))
    }

    private fun markSnapshotPending() {
        if (snapshotPending) return
        snapshotPending = true
        snapshotPublishJob = scope.launch {
            delay(SNAPSHOT_PUBLISH_COALESCE_MS.milliseconds)
            mutex.withLock {
                snapshotPublishJob = null
                snapshotPending = false
                publishLocked()
            }
        }
    }

    // caller holds [mutex]
    private fun publishLocked() {
        snapshotPublishJob?.cancel()
        snapshotPublishJob = null
        snapshotPending = false
        val slots = List(TOTAL_SLOTS) { i ->
            TrafficPulseSlot(
                startMs = slotStart(currentBucketStart, i),
                txBytes = txBytes[i],
                rxBytes = rxBytes[i],
                txP25 = txP25[i],
                txP50 = txP50[i],
                txP75 = txP75[i],
                txP99 = txP99[i],
                rxP25 = rxP25[i],
                rxP50 = rxP50[i],
                rxP75 = rxP75[i],
                rxP99 = rxP99[i],
                sampleCount = sampleCounts[i]
            )
        }
        _pulse.value = TrafficPulseState(currentBucketStart + BUCKET_MS, slots)
    }

    private fun isInBucket(timestampMs: Long, bucketStartMs: Long): Boolean {
        return timestampMs >= bucketStartMs && timestampMs < bucketStartMs + BUCKET_MS
    }

    private fun belongsToBucket(pct: TrafficPercentiles, bucketStartMs: Long): Boolean {
        return isInBucket(pct.txSinceMs, bucketStartMs) &&
            isInBucket(pct.rxSinceMs, bucketStartMs)
    }
}
