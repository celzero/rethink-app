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

import android.util.Log
import com.celzero.bravedns.database.TrafficStatsBucket
import com.celzero.bravedns.database.TrafficStatsRepository
import com.celzero.bravedns.net.go.TrafficPercentiles
import com.celzero.bravedns.net.go.TrafficQuantiles
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

@ExperimentalCoroutinesApi
class TrafficStatsAggregatorTest {

    private class MutableTestClock(
        private var nowMs: Long,
        private val zone: ZoneId = ZoneOffset.UTC
    ) : Clock() {
        fun setMillis(value: Long) {
            nowMs = value
        }

        override fun getZone(): ZoneId = zone

        override fun withZone(zone: ZoneId): Clock = MutableTestClock(nowMs, zone)

        override fun instant(): Instant = Instant.ofEpochMilli(nowMs)
    }

    private lateinit var repo: TrafficStatsRepository
    private lateinit var upsertedRows: MutableList<TrafficStatsBucket>

    private val zone = ZoneOffset.UTC
    // fixed "now", ten-minute aligned
    private val nowMs: Long = Instant.parse("2026-08-25T12:00:00Z").toEpochMilli()
    private val mutableClock = MutableTestClock(nowMs)
    private val clock: Clock = mutableClock

    private val BUCKET_MS = TrafficStatsAggregator.BUCKET_MS
    private val TOTAL_SLOTS = TrafficStatsAggregator.TOTAL_SLOTS

    private fun slotIndexFor(minutesAgo: Long): Int {
        return TrafficStatsAggregator.slotIndex(
            nowMs - minutesAgo * 60_000L,
            TrafficStatsAggregator.bucketFloor(nowMs)
        ).toInt()
    }

    private fun at(state: TrafficPulseState, minutesAgo: Long): TrafficPulseSlot =
        state.slots[slotIndexFor(minutesAgo)]

    private fun bucketRow(
        startMs: Long,
        tx: Long = 0,
        rx: Long = 0,
        txP25: Long = 0,
        txP50: Long = 0,
        txP75: Long = 0,
        txP99: Long = 0,
        rxP25: Long = 0,
        rxP50: Long = 0,
        rxP75: Long = 0,
        rxP99: Long = 0,
        samples: Int = 1
    ): TrafficStatsBucket = TrafficStatsBucket(
        bucketStartMs = startMs,
        txBytes = tx,
        rxBytes = rx,
        txP25 = txP25, txP50 = txP50, txP75 = txP75, txP99 = txP99,
        rxP25 = rxP25, rxP50 = rxP50, rxP75 = rxP75, rxP99 = rxP99,
        sampleCount = samples,
        updatedAt = startMs
    )

    private class FakeQuantiles(private val nowMs: () -> Long) : TrafficQuantiles {
        var sinceMs: Long = 0L
        var rxSinceMs: Long = 0L
        var snap: TrafficPercentiles? = null
        var resets = 0
        val added = mutableListOf<Pair<Long, Long>>()

        override fun add(txRate: Long, rxRate: Long) {
            added += txRate to rxRate
        }

        override fun all(): TrafficPercentiles? =
            snap?.copy(txSinceMs = sinceMs, rxSinceMs = rxSinceMs)

        override fun since(): Long = minOf(sinceMs, rxSinceMs)

        override fun reset(): TrafficPercentiles? {
            resets++
            val previous = snap?.copy(txSinceMs = sinceMs, rxSinceMs = rxSinceMs)
            snap = null
            sinceMs = nowMs()
            rxSinceMs = sinceMs
            return previous
        }
    }

    @Before
    fun setUp() {
        // Logger's level is global mutable state; other test classes in the same
        // JVM may raise it, causing android.util.Log calls. Mock them so this
        // pure-JVM test stays deterministic regardless of execution order.
        mockkStatic(android.util.Log::class)
        every { Log.v(any<String>(), any<String>()) } returns 0
        every { Log.d(any<String>(), any<String>()) } returns 0
        every { Log.i(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>(), any<Throwable>()) } returns 0
        every { Log.w(any<String>(), any<Throwable>()) } returns 0
        every { Log.e(any<String>(), any<String>(), any<Throwable>()) } returns 0

        repo = mockk(relaxed = true)
        upsertedRows = mutableListOf()
        quantiles.sinceMs = nowMs
        quantiles.rxSinceMs = nowMs
        coEvery { repo.upsert(capture(upsertedRows)) } just Runs
        coEvery { repo.getBuckets(any(), any()) } returns emptyList()
        coEvery { repo.deleteOlderThan(any()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private val quantiles = FakeQuantiles { mutableClock.millis() }

    private fun aggregator(clock: Clock = this@TrafficStatsAggregatorTest.clock) =
        TrafficStatsAggregator(repo, quantiles, clock)

    private suspend fun flush(agg: TrafficStatsAggregator) {
        agg.flushSnapshot()
    }

    @Test
    fun `initial pulse has 144 slots spanning the trailing 24 hours`() = runTest {
        val agg = aggregator()
        val s = agg.pulse.value
        assertEquals(TOTAL_SLOTS, s.slots.size)
        assertEquals(
            TrafficStatsAggregator.bucketFloor(nowMs) + BUCKET_MS,
            s.windowEndMs
        )
    }

    @Test
    fun `sample records into the current bucket and persists a row`() = runTest {
        val agg = aggregator()
        agg.onSample(6000, 3000, nowMs)
        flush(agg)

        val last = at(agg.pulse.value, 0)
        assertEquals(6000L, last.txBytes)
        assertEquals(3000L, last.rxBytes)
        assertEquals(1, last.sampleCount)

        val row = upsertedRows.last()
        assertEquals(TrafficStatsAggregator.bucketFloor(nowMs), row.bucketStartMs)
        assertEquals(6000L, row.txBytes)
        assertEquals(3000L, row.rxBytes)
        assertEquals(1, row.sampleCount)
    }

    @Test
    fun `negative deltas clamp to zero but still count as samples`() = runTest {
        val agg = aggregator()
        agg.onSample(-500, -300, nowMs)
        flush(agg)

        val last = at(agg.pulse.value, 0)
        assertEquals(0L, last.txBytes)
        assertEquals(0L, last.rxBytes)
        assertEquals(1, last.sampleCount)
    }

    @Test
    fun `computeDeltas clamps counter resets to zero`() {
        val baseline = TxRxSample(10_000L, 9_000L, 1000L)
        // reboot scenario: counters start over below the baseline
        val current = TxRxSample(50L, 40L, 6000L)
        val (tx, rx) = TrafficStatsAggregator.computeDeltas(current, baseline)
        assertEquals(0L, tx)
        assertEquals(0L, rx)
    }

    @Test
    fun `boundary drain finalizes the ended bucket and slides the window`() = runTest {
        val agg = aggregator()
        agg.onSample(6000, 3000, nowMs)

        mutableClock.setMillis(nowMs + BUCKET_MS)
        val drained = TrafficPercentiles(
            txP25 = 10, txP50 = 100, txP75 = 200, txP99 = 300,
            rxP25 = 20, rxP50 = 400, rxP75 = 500, rxP99 = 600
        )
        // the estimator window began inside the ended bucket
        quantiles.sinceMs = nowMs
        quantiles.snap = drained

        agg.onSample(1, 2, nowMs + BUCKET_MS)
        flush(agg)

        // the ended bucket (12:00) keeps its totals and gains the drained wave
        val ended = at(agg.pulse.value, 10)
        assertEquals(6000L, ended.txBytes)
        assertEquals(3000L, ended.rxBytes)
        assertEquals(100L, ended.txP50)
        assertEquals(400L, ended.rxP50)
        assertEquals(1, quantiles.resets)

        // the new current bucket (12:10) holds the fresh delta
        val current = at(agg.pulse.value, 0)
        assertEquals(1L, current.txBytes)
        assertEquals(2L, current.rxBytes)

        // the frozen row carries the drained percentiles
        val frozen = upsertedRows.last { it.bucketStartMs == TrafficStatsAggregator.bucketFloor(nowMs) }
        assertEquals(100L, frozen.txP50)
        assertEquals(400L, frozen.rxP50)
        assertEquals(200L, frozen.txP75)
        assertEquals(300L, frozen.txP99)
        assertEquals(500L, frozen.rxP75)
        assertEquals(600L, frozen.rxP99)
        assertEquals(1, frozen.sampleCount)
    }

    @Test
    fun `live percentile snapshot persists all four directions and quantiles`() = runTest {
        val agg = aggregator()
        quantiles.snap = TrafficPercentiles(
            txP25 = 10, txP50 = 20, txP75 = 30, txP99 = 40,
            rxP25 = 50, rxP50 = 60, rxP75 = 70, rxP99 = 80
        )

        agg.onSample(900, 600, nowMs)
        flush(agg)

        val slot = agg.pulse.value.slots.last()
        assertEquals(10L, slot.txP25)
        assertEquals(20L, slot.txP50)
        assertEquals(30L, slot.txP75)
        assertEquals(40L, slot.txP99)
        assertEquals(50L, slot.rxP25)
        assertEquals(60L, slot.rxP50)
        assertEquals(70L, slot.rxP75)
        assertEquals(80L, slot.rxP99)

        val row = upsertedRows.last()
        assertEquals(30L, row.txP75)
        assertEquals(40L, row.txP99)
        assertEquals(70L, row.rxP75)
        assertEquals(80L, row.rxP99)
    }

    @Test
    fun `production sample uses wall time for buckets and uptime for rates`() = runTest {
        val agg = aggregator()
        agg.onSample(100, 200, nowMs)
        mutableClock.setMillis(nowMs + BUCKET_MS)

        agg.processSample(
            TxRxSample(6000, 9000, 65_000),
            TxRxSample(1000, 4000, 60_000)
        )
        flush(agg)

        val state = agg.pulse.value
        assertEquals(100L, state.slots[TOTAL_SLOTS - 2].txBytes)
        assertEquals(5000L, state.slots[TOTAL_SLOTS - 1].txBytes)
        assertEquals(5000L, state.slots[TOTAL_SLOTS - 1].rxBytes)
        assertEquals(1000L to 1000L, quantiles.added.last())
        assertEquals(nowMs + BUCKET_MS, upsertedRows.last().bucketStartMs)
    }

    @Test
    fun `boundary skips a window that misses the ended bucket`() = runTest {
        val agg = aggregator()
        agg.onSample(6000, 3000, nowMs)

        mutableClock.setMillis(nowMs + BUCKET_MS)
        val drained = TrafficPercentiles(
            txP25 = 10, txP50 = 100, txP75 = 200, txP99 = 300,
            rxP25 = 20, rxP50 = 400, rxP75 = 500, rxP99 = 600
        )
        // the estimator window began after the ended bucket: not applicable
        quantiles.sinceMs = nowMs + BUCKET_MS
        quantiles.snap = drained

        agg.onSample(1, 2, nowMs + BUCKET_MS)
        flush(agg)

        val ended = at(agg.pulse.value, 10)
        assertEquals(6000L, ended.txBytes)
        assertEquals(0L, ended.txP50)
        assertEquals(0L, ended.rxP50)
    }

    @Test
    fun `boundary rejects a snapshot when one direction belongs to another bucket`() = runTest {
        val agg = aggregator()
        agg.onSample(6000, 3000, nowMs)

        mutableClock.setMillis(nowMs + BUCKET_MS)
        quantiles.sinceMs = nowMs
        quantiles.rxSinceMs = nowMs + BUCKET_MS
        quantiles.snap = TrafficPercentiles(
            txP25 = 10, txP50 = 100, txP75 = 200, txP99 = 300,
            rxP25 = 20, rxP50 = 400, rxP75 = 500, rxP99 = 600
        )

        agg.onSample(1, 2, nowMs + BUCKET_MS)
        flush(agg)

        val ended = at(agg.pulse.value, 10)
        assertEquals(0L, ended.txP50)
        assertEquals(0L, ended.rxP50)
    }

    @Test
    fun `boundary with snapshot unavailable keeps totals and prior percentiles`() = runTest {
        val agg = aggregator()
        agg.onSample(6000, 3000, nowMs)

        mutableClock.setMillis(nowMs + BUCKET_MS)
        quantiles.sinceMs = nowMs
        quantiles.snap = null

        agg.onSample(1, 2, nowMs + BUCKET_MS)
        flush(agg)

        val ended = at(agg.pulse.value, 10)
        assertEquals(6000L, ended.txBytes)
        assertEquals(0L, ended.txP50)
        assertEquals(0L, ended.rxP50)
    }

    @Test
    fun `ensureFreshEstimator resets a window older than the current bucket`() = runTest {
        val agg = aggregator()
        quantiles.sinceMs = TrafficStatsAggregator.bucketFloor(nowMs) - BUCKET_MS
        agg.ensureFreshEstimator()
        assertEquals(1, quantiles.resets)

        quantiles.sinceMs = TrafficStatsAggregator.bucketFloor(nowMs)
        agg.ensureFreshEstimator()
        assertEquals(1, quantiles.resets)
    }

    @Test
    fun `live refresh applies the in-flight window to the current bucket`() = runTest {
        val agg = aggregator()
        quantiles.sinceMs = TrafficStatsAggregator.bucketFloor(nowMs)
        quantiles.snap = TrafficPercentiles(
            txP25 = 1, txP50 = 2, txP75 = 3, txP99 = 4,
            rxP25 = 5, rxP50 = 6, rxP75 = 7, rxP99 = 8
        )

        agg.refreshLivePercentiles()
        // the sampler loop persists right after the live refresh
        agg.onSample(1000, 0, nowMs)
        flush(agg)

        val last = at(agg.pulse.value, 0)
        assertEquals(2L, last.txP50)
        assertEquals(6L, last.rxP50)
        assertEquals(1000L, last.txBytes)

        val row = upsertedRows.last()
        assertEquals(2L, row.txP50)
        assertEquals(6L, row.rxP50)
    }

    @Test
    fun `live refresh skips a stale window`() = runTest {
        val agg = aggregator()
        agg.onSample(1000, 0, nowMs)
        quantiles.sinceMs = TrafficStatsAggregator.bucketFloor(nowMs) - BUCKET_MS
        quantiles.snap = TrafficPercentiles(
            txP25 = 1, txP50 = 2, txP75 = 3, txP99 = 4,
            rxP25 = 5, rxP50 = 6, rxP75 = 7, rxP99 = 8
        )

        agg.refreshLivePercentiles()
        flush(agg)

        val last = at(agg.pulse.value, 0)
        assertEquals(0L, last.txP50)
        assertEquals(0L, last.rxP50)
        assertEquals(1000L, last.txBytes)
    }

    @Test
    fun `restore rebuilds the ring from persisted rows and trims retention`() = runTest {
        val tenMinAgo = nowMs - BUCKET_MS
        coEvery { repo.getBuckets(any(), any()) } returns listOf(
            bucketRow(
                tenMinAgo,
                tx = 500,
                rx = 700,
                txP25 = 30,
                txP50 = 40,
                txP75 = 50,
                txP99 = 60,
                rxP25 = 70,
                rxP50 = 80,
                rxP75 = 90,
                rxP99 = 100,
                samples = 6
            )
        )

        val agg = aggregator()
        agg.restoreFromDatabase()

        val restored = at(agg.pulse.value, 10)
        assertEquals(500L, restored.txBytes)
        assertEquals(700L, restored.rxBytes)
        assertEquals(40L, restored.txP50)
        assertEquals(80L, restored.rxP50)
        assertEquals(50L, restored.txP75)
        assertEquals(60L, restored.txP99)
        assertEquals(90L, restored.rxP75)
        assertEquals(100L, restored.rxP99)
        assertEquals(6, restored.sampleCount)

        coVerify { repo.deleteOlderThan(nowMs - TrafficStatsAggregator.RETENTION_MS) }
    }

    @Test
    fun `retention cleanup repeats for a long-lived aggregator`() = runTest {
        val agg = aggregator()
        agg.restoreFromDatabase()

        val later = nowMs + TrafficStatsAggregator.RETENTION_CLEANUP_INTERVAL_MS
        mutableClock.setMillis(later)
        agg.processSample(
            TxRxSample(100, 50, later),
            TxRxSample(0, 0, later - TrafficStatsAggregator.PUSH_INTERVAL_MS),
        )

        coVerify(exactly = 2) { repo.deleteOlderThan(any()) }
        coVerify { repo.deleteOlderThan(later - TrafficStatsAggregator.RETENTION_MS) }
    }

    @Test
    fun `reanchor loads history without starting the sampler and does not reload live data`() = runTest {
        coEvery { repo.getBuckets(any(), any()) } returns listOf(
            bucketRow(nowMs - BUCKET_MS, tx = 500, rx = 700)
        )
        val agg = aggregator()

        agg.reanchor()
        assertEquals(500L, agg.pulse.value.slots[TOTAL_SLOTS - 2].txBytes)
        agg.onSample(100, 200, nowMs)
        agg.restoreFromDatabase()
        flush(agg)

        assertEquals(100L, agg.pulse.value.slots.last().txBytes)
        coVerify(exactly = 1) { repo.getBuckets(any(), any()) }
    }

    @Test
    fun `mid-bucket restart adds deltas to the restored partial bucket`() = runTest {
        val currentStart = TrafficStatsAggregator.bucketFloor(nowMs)
        coEvery { repo.getBuckets(any(), any()) } returns listOf(
            bucketRow(currentStart, tx = 1000, rx = 500, samples = 3)
        )

        val agg = aggregator()
        agg.restoreFromDatabase()
        agg.onSample(500, 250, nowMs)
        flush(agg)

        val last = at(agg.pulse.value, 0)
        assertEquals(1500L, last.txBytes)
        assertEquals(750L, last.rxBytes)
        assertEquals(4, last.sampleCount)

        val row = upsertedRows.last()
        assertEquals(currentStart, row.bucketStartMs)
        assertEquals(1500L, row.txBytes)
    }

    @Test
    fun `reanchor slides the window after a clock gap`() = runTest {
        val agg = aggregator()
        agg.onSample(1000, 0, nowMs)

        mutableClock.setMillis(nowMs + 2 * BUCKET_MS + 1000L)
        agg.reanchor()

        val state = agg.pulse.value
        assertEquals(
            TrafficStatsAggregator.bucketFloor(nowMs + 2 * BUCKET_MS) + BUCKET_MS,
            state.windowEndMs
        )
        // the recorded bucket slid back by two slots; the new current is zero
        assertEquals(1000L, state.slots[TOTAL_SLOTS - 3].txBytes)
        assertEquals(0L, state.slots[TOTAL_SLOTS - 1].txBytes)
        assertEquals(0, state.slots[TOTAL_SLOTS - 1].sampleCount)
    }

    @Test
    fun `stop drain preserves the partial bucket wave`() = runTest {
        val agg = aggregator()
        agg.onSample(1000, 0, nowMs)

        val drained = TrafficPercentiles(
            txP25 = 5, txP50 = 50, txP75 = 60, txP99 = 70,
            rxP25 = 1, rxP50 = 2, rxP75 = 3, rxP99 = 4
        )
        quantiles.snap = drained

        agg.stopWithFinalDrain()

        val last = at(agg.pulse.value, 0)
        assertEquals(1000L, last.txBytes)
        assertEquals(50L, last.txP50)
        assertEquals(2L, last.rxP50)

        val row = upsertedRows.last()
        assertEquals(TrafficStatsAggregator.bucketFloor(nowMs), row.bucketStartMs)
        assertEquals(50L, row.txP50)
    }

    @Test
    fun `unsampled buckets stay zero across the window`() = runTest {
        val agg = aggregator()
        agg.onSample(1000, 0, nowMs)
        flush(agg)

        val state = agg.pulse.value
        val sampled = state.slots.count { it.sampleCount > 0 }
        assertEquals(1, sampled)
        assertTrue(state.slots[TOTAL_SLOTS - 2].txBytes == 0L)
        assertEquals(0, state.slots[TOTAL_SLOTS - 2].sampleCount)
    }
}
