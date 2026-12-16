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

import android.os.Build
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
        var allCalls = 0
        val added = mutableListOf<Pair<Long, Long>>()

        override fun add(txRate: Long, rxRate: Long) {
            added += txRate to rxRate
        }

        override fun all(): TrafficPercentiles? {
            allCalls++
            return snap?.copy(txSinceMs = sinceMs, rxSinceMs = rxSinceMs)
        }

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

    private class FakeTrafficCounters(
        override var sdkInt: Int = Build.VERSION_CODES.S,
        var nowElapsedMs: Long = 1_000L,
        var uid: Int = 10123,
        var totalTx: () -> Long = { 0L },
        var totalRx: () -> Long = { 0L },
        var uidTx: (Int) -> Long = { 0L },
        var uidRx: (Int) -> Long = { 0L },
        var ifaceTx: (String) -> Long = { TxRxSample.UNSUPPORTED },
        var ifaceRx: (String) -> Long = { TxRxSample.UNSUPPORTED }
    ) : TrafficCounters {
        val ifaceQueries = mutableListOf<String>()

        override fun elapsedRealtime(): Long = nowElapsedMs

        override fun myUid(): Int = uid

        override fun totalTxBytes(): Long = totalTx()

        override fun totalRxBytes(): Long = totalRx()

        override fun uidTxBytes(uid: Int): Long = uidTx(uid)

        override fun uidRxBytes(uid: Int): Long = uidRx(uid)

        override fun ifaceTxBytes(iface: String): Long {
            ifaceQueries += iface
            return ifaceTx(iface)
        }

        override fun ifaceRxBytes(iface: String): Long = ifaceRx(iface)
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
        coEvery { repo.upsertAll(any()) } answers {
            upsertedRows.addAll(firstArg<List<TrafficStatsBucket>>())
        }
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
    fun `sample records in memory without persisting until boundary reset`() = runTest {
        val agg = aggregator()
        agg.onSample(6000, 3000, nowMs)

        // _pulse has not emitted mid-bucket and Room has zero writes
        assertTrue(upsertedRows.isEmpty())
        assertEquals(0L, at(agg.pulse.value, 0).txBytes)

        // in-memory ring holds the accumulated sample
        flush(agg)
        val last = at(agg.pulse.value, 0)
        assertEquals(6000L, last.txBytes)
        assertEquals(3000L, last.rxBytes)
        assertEquals(1, last.sampleCount)
        assertTrue(upsertedRows.isEmpty())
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
    fun `computeDeltas deducts 1x VPN duplicate bytes and ignores tunnel recreation resets`() {
        // Normal tunneled tick: total includes physical + tun0 (2x), deduct removes tun0 (1x)
        val baseTun = TxRxSample(
            tx = 20_000L, rx = 100_000L, at = 1_000L,
            deductTx = 10_000L, deductRx = 50_000L, deductKey = "iface:tun0"
        )
        val currTun = TxRxSample(
            tx = 24_000L, rx = 120_000L, at = 6_000L,
            deductTx = 12_000L, deductRx = 60_000L, deductKey = "iface:tun0"
        )
        assertEquals(Pair(2_000L, 10_000L), TrafficStatsAggregator.computeDeltas(currTun, baseTun))

        // API 23-30 UID deduction path behaves identically
        val baseUid = baseTun.copy(deductKey = "uid:10123")
        val currUid = currTun.copy(deductKey = "uid:10123")
        assertEquals(Pair(2_000L, 10_000L), TrafficStatsAggregator.computeDeltas(currUid, baseUid))

        // Tunnel recreate (tun0 counters reset to near zero while device totals kept growing):
        // must NOT subtract a negative delta or inflate raw bytes
        val resetTun = TxRxSample(
            tx = 26_000L, rx = 130_000L, at = 11_000L,
            deductTx = 100L, deductRx = 500L, deductKey = "iface:tun0"
        )
        assertEquals(Pair(2_000L, 10_000L), TrafficStatsAggregator.computeDeltas(resetTun, currTun))

        // Interface switch (tun0 -> tun1) without fallback UID counters stays bounded to raw delta
        val switchedTun = currTun.copy(
            tx = 26_000L, rx = 130_000L, at = 11_000L,
            deductTx = 15_000L, deductRx = 70_000L, deductKey = "iface:tun1"
        )
        assertEquals(Pair(2_000L, 10_000L), TrafficStatsAggregator.computeDeltas(switchedTun, currTun))
    }

    @Test
    fun `computeDeltas uses UID fallback across transitions and tunnel resets to avoid 2x spikes`() {
        // Every sample carries monotonic UID counters alongside primary iface/uid counters
        val uidBaseline = TxRxSample(
            tx = 20_000L, rx = 100_000L, at = 1_000L,
            deductTx = 10_000L, deductRx = 50_000L, deductKey = "uid:10123",
            fallbackUidTx = 10_000L, fallbackUidRx = 50_000L
        )
        // 1) Startup transition: uid:10123 -> iface:tun0 while 2k tx / 10k rx traversed tun0 (total grew 2x)
        val startupTun = TxRxSample(
            tx = 24_000L, rx = 120_000L, at = 6_000L,
            deductTx = 12_000L, deductRx = 60_000L, deductKey = "iface:tun0",
            fallbackUidTx = 12_000L, fallbackUidRx = 60_000L
        )
        assertEquals(Pair(2_000L, 10_000L), TrafficStatsAggregator.computeDeltas(startupTun, uidBaseline))

        // 2) Fallback transition: iface:tun0 -> uid:10123 with 2x total growth
        val fallbackUid = TxRxSample(
            tx = 28_000L, rx = 140_000L, at = 11_000L,
            deductTx = 14_000L, deductRx = 70_000L, deductKey = "uid:10123",
            fallbackUidTx = 14_000L, fallbackUidRx = 70_000L
        )
        assertEquals(Pair(2_000L, 10_000L), TrafficStatsAggregator.computeDeltas(fallbackUid, startupTun))

        // 3) Interface switch: iface:tun0 -> iface:tun1 with 2x total growth
        val switchedTun = TxRxSample(
            tx = 28_000L, rx = 140_000L, at = 11_000L,
            deductTx = 2_000L, deductRx = 10_000L, deductKey = "iface:tun1",
            fallbackUidTx = 14_000L, fallbackUidRx = 70_000L
        )
        assertEquals(Pair(2_000L, 10_000L), TrafficStatsAggregator.computeDeltas(switchedTun, startupTun))

        // 4) Same-name tunnel recreation (full reset of tun0 counters) with 2x total growth
        val fullResetTun = TxRxSample(
            tx = 28_000L, rx = 140_000L, at = 11_000L,
            deductTx = 2_000L, deductRx = 10_000L, deductKey = "iface:tun0",
            fallbackUidTx = 14_000L, fallbackUidRx = 70_000L
        )
        assertEquals(Pair(2_000L, 10_000L), TrafficStatsAggregator.computeDeltas(fullResetTun, startupTun))

        // 5) Single-direction reset: TX on new tun0 already exceeded old baseline, while RX is below baseline
        val singleDirResetTun = TxRxSample(
            tx = 52_000L, rx = 140_000L, at = 11_000L,
            deductTx = 14_000L, deductRx = 10_000L, deductKey = "iface:tun0",
            fallbackUidTx = 26_000L, fallbackUidRx = 70_000L
        )
        assertEquals(
            Pair(14_000L, 10_000L),
            TrafficStatsAggregator.computeDeltas(singleDirResetTun, startupTun)
        )
    }

    @Test
    fun `TxRxSample read returns null when total counters are unsupported, negative, or throw`() {
        val unsupportedTx = FakeTrafficCounters(
            totalTx = { TxRxSample.UNSUPPORTED },
            totalRx = { 10_000L }
        )
        assertNull(TxRxSample.read(unsupportedTx))

        val negativeRx = FakeTrafficCounters(
            totalTx = { 10_000L },
            totalRx = { -5L }
        )
        assertNull(TxRxSample.read(negativeRx))

        val throwingTotal = FakeTrafficCounters(
            totalTx = { throw IllegalStateException("netstats unavailable") },
            totalRx = { 10_000L }
        )
        assertNull(TxRxSample.read(throwingTotal))

        // Recovery after a skipped null tick preserves the pre-outage baseline without a multi-GB spike
        val baseline = TxRxSample.read(
            FakeTrafficCounters(
                sdkInt = Build.VERSION_CODES.R,
                totalTx = { 5_000_000_000L },
                totalRx = { 8_000_000_000L },
                uidTx = { 2_000_000_000L },
                uidRx = { 3_000_000_000L }
            )
        )
        assertNotNull(baseline)
        val recovered = TxRxSample.read(
            FakeTrafficCounters(
                sdkInt = Build.VERSION_CODES.R,
                nowElapsedMs = 11_000L,
                totalTx = { 5_000_004_000L },
                totalRx = { 8_000_020_000L },
                uidTx = { 2_000_002_000L },
                uidRx = { 3_000_010_000L }
            )
        )
        assertNotNull(recovered)
        assertEquals(
            Pair(2_000L, 10_000L),
            TrafficStatsAggregator.computeDeltas(recovered!!, baseline!!)
        )
    }

    @Test
    fun `TxRxSample read handles SecurityException, transient iface errors, and uid exceptions`() {
        // SecurityException latches ifaceStatsDenied and falls back to UID without future iface calls
        val deniedFlag = AtomicBoolean(false)
        val deniedCounters = FakeTrafficCounters(
            sdkInt = Build.VERSION_CODES.S,
            totalTx = { 20_000L },
            totalRx = { 100_000L },
            uidTx = { 10_000L },
            uidRx = { 50_000L },
            ifaceTx = { throw SecurityException("denied") },
            ifaceRx = { 0L }
        )
        val afterDeny = TxRxSample.read(
            counters = deniedCounters,
            vpnInterfaceProvider = { "tun0" },
            ifaceStatsDenied = deniedFlag
        )
        assertNotNull(afterDeny)
        assertTrue(deniedFlag.get())
        assertEquals("uid:10123", afterDeny!!.deductKey)
        assertEquals(10_000L, afterDeny.deductTx)
        assertEquals(50_000L, afterDeny.deductRx)
        assertEquals(1, deniedCounters.ifaceQueries.size)

        // Subsequent ticks with latched flag do not query iface counters again
        val secondTick = TxRxSample.read(
            counters = deniedCounters,
            vpnInterfaceProvider = { "tun0" },
            ifaceStatsDenied = deniedFlag
        )
        assertNotNull(secondTick)
        assertEquals("uid:10123", secondTick!!.deductKey)
        assertEquals(1, deniedCounters.ifaceQueries.size)

        // Transient non-SecurityException falls back for one tick without latching
        val transientFlag = AtomicBoolean(false)
        var failIface = true
        val transientCounters = FakeTrafficCounters(
            sdkInt = Build.VERSION_CODES.S,
            totalTx = { 20_000L },
            totalRx = { 100_000L },
            uidTx = { 10_000L },
            uidRx = { 50_000L },
            ifaceTx = {
                if (failIface) throw RuntimeException("binder timeout")
                10_000L
            },
            ifaceRx = { 50_000L }
        )
        val transientSample = TxRxSample.read(
            counters = transientCounters,
            vpnInterfaceProvider = { "tun0" },
            ifaceStatsDenied = transientFlag
        )
        assertNotNull(transientSample)
        assertFalse(transientFlag.get())
        assertEquals("uid:10123", transientSample!!.deductKey)

        failIface = false
        val recoveredIfaceSample = TxRxSample.read(
            counters = transientCounters,
            vpnInterfaceProvider = { "tun0" },
            ifaceStatsDenied = transientFlag
        )
        assertNotNull(recoveredIfaceSample)
        assertEquals("iface:tun0", recoveredIfaceSample!!.deductKey)
        assertEquals(10_000L, recoveredIfaceSample.fallbackUidTx)

        // UID exception on API 31+ still allows iface sample (with UNSUPPORTED fallback UID)
        val uidFailApi31 = FakeTrafficCounters(
            sdkInt = Build.VERSION_CODES.S,
            totalTx = { 20_000L },
            totalRx = { 100_000L },
            uidTx = { throw IllegalStateException("uid fail") },
            uidRx = { 0L },
            ifaceTx = { 10_000L },
            ifaceRx = { 50_000L }
        )
        val api31Sample = TxRxSample.read(uidFailApi31, vpnInterfaceProvider = { "tun0" })
        assertNotNull(api31Sample)
        assertEquals("iface:tun0", api31Sample!!.deductKey)
        assertEquals(TxRxSample.UNSUPPORTED, api31Sample.fallbackUidTx)
        assertEquals(TxRxSample.UNSUPPORTED, api31Sample.fallbackUidRx)

        // UID exception on API < 31 gracefully falls back to un-deducted total sample
        val uidFailApi30 = FakeTrafficCounters(
            sdkInt = Build.VERSION_CODES.R,
            totalTx = { 20_000L },
            totalRx = { 100_000L },
            uidTx = { throw IllegalStateException("uid fail") },
            uidRx = { 0L }
        )
        val api30Sample = TxRxSample.read(uidFailApi30)
        assertNotNull(api30Sample)
        assertEquals("", api30Sample!!.deductKey)
        assertEquals(20_000L, api30Sample.tx)
        assertEquals(100_000L, api30Sample.rx)
    }

    @Test
    fun `VpnInterfaceCache respects TTL, never caches null, honors invalidate and generation guard`() {
        var nowMs = 1_000L
        var sdk = Build.VERSION_CODES.S
        val resolvedValues = ArrayDeque(listOf(null, "tun0", "tun1", "tun2"))
        val resolverCalls = AtomicInteger(0)
        lateinit var cache: TrafficStatsAggregator.Companion.VpnInterfaceCache
        var invalidateDuringResolve = false

        cache = TrafficStatsAggregator.Companion.VpnInterfaceCache(
            sdkIntProvider = { sdk },
            clockMs = { nowMs },
            resolveInterface = {
                resolverCalls.incrementAndGet()
                val next = resolvedValues.removeFirstOrNull()
                if (invalidateDuringResolve) {
                    invalidateDuringResolve = false
                    cache.invalidate()
                }
                next
            }
        )

        // null result must NOT be cached
        assertNull(cache.get(false))
        assertEquals(1, resolverCalls.get())

        // resolves tun0 and serves from cache within 30s TTL
        assertEquals("tun0", cache.get(false))
        assertEquals(2, resolverCalls.get())
        nowMs += 10_000L
        assertEquals("tun0", cache.get(false))
        assertEquals(2, resolverCalls.get())

        // forceRefresh bypasses cache
        assertEquals("tun1", cache.get(true))
        assertEquals(3, resolverCalls.get())

        // explicit invalidate clears cache before TTL
        cache.invalidate()
        assertEquals("tun2", cache.get(false))
        assertEquals(4, resolverCalls.get())

        // TTL expiry triggers refresh
        resolvedValues.addLast("tun3")
        nowMs += 30_000L
        assertEquals("tun3", cache.get(false))
        assertEquals(5, resolverCalls.get())

        // Generation guard: concurrent invalidate() while resolveInterface() is in-flight prevents caching stale iface
        cache.invalidate()
        resolvedValues.addLast("tun_stale")
        resolvedValues.addLast("tun_fresh")
        invalidateDuringResolve = true
        assertEquals("tun_stale", cache.get(false))
        assertEquals(6, resolverCalls.get())
        // Because invalidate() bumped generation mid-flight, tun_stale was NOT cached:
        assertEquals("tun_fresh", cache.get(false))
        assertEquals(7, resolverCalls.get())

        // Pre-API 31 always returns null without resolving
        sdk = Build.VERSION_CODES.R
        assertNull(cache.get(true))
        assertEquals(7, resolverCalls.get())
    }

    @Test
    fun `readSample refreshes frozen cached tun interface when uid advances, and skips refresh for bypassed traffic`() {
        val agg = aggregator()
        var nowMs = 1_000L
        var activeIface = "tun0"
        val cache = TrafficStatsAggregator.Companion.VpnInterfaceCache(
            sdkIntProvider = { Build.VERSION_CODES.S },
            clockMs = { nowMs },
            resolveInterface = { activeIface }
        )
        val provider: (Boolean) -> String? = { force -> cache.get(force) }

        var totalTx = 20_000L
        var totalRx = 100_000L
        var uidTx = 10_000L
        var uidRx = 50_000L
        var tun0Tx = 10_000L
        var tun0Rx = 50_000L
        var tun1Tx = 0L
        var tun1Rx = 0L
        val counters = FakeTrafficCounters(
            sdkInt = Build.VERSION_CODES.S,
            nowElapsedMs = nowMs,
            totalTx = { totalTx },
            totalRx = { totalRx },
            uidTx = { uidTx },
            uidRx = { uidRx },
            ifaceTx = { iface -> if (iface == "tun0") tun0Tx else tun1Tx },
            ifaceRx = { iface -> if (iface == "tun0") tun0Rx else tun1Rx }
        )

        val baseline = agg.readSample(counters, provider, previous = null)!!
        assertEquals("iface:tun0", baseline.deductKey)

        // Bypassed / paused traffic: total grows while tun0 AND uid remain flat -> must NOT force refresh
        nowMs = 6_000L
        counters.nowElapsedMs = nowMs
        totalTx += 3_000L
        totalRx += 7_000L
        activeIface = "tun_unexpected_if_refreshed"
        val bypassed = agg.readSample(counters, provider, baseline)!!
        assertEquals("iface:tun0", bypassed.deductKey)
        assertEquals(Pair(3_000L, 7_000L), TrafficStatsAggregator.computeDeltas(bypassed, baseline))

        // Now tunnel silently rebuilt to tun1 while cache still points to frozen tun0, and UID advances
        nowMs = 11_000L
        counters.nowElapsedMs = nowMs
        activeIface = "tun1"
        totalTx += 4_000L
        totalRx += 20_000L
        uidTx += 2_000L
        uidRx += 10_000L
        tun1Tx += 2_000L
        tun1Rx += 10_000L

        val recovered = agg.readSample(counters, provider, bypassed)!!
        assertEquals("iface:tun1", recovered.deductKey)
        assertEquals(2_000L, recovered.deductTx)
        assertEquals(10_000L, recovered.deductRx)
        assertEquals(Pair(2_000L, 10_000L), TrafficStatsAggregator.computeDeltas(recovered, bypassed))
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
    fun `boundary reset persists all four directions and quantiles once`() = runTest {
        val agg = aggregator()
        quantiles.snap = TrafficPercentiles(
            txP25 = 10, txP50 = 20, txP75 = 30, txP99 = 40,
            rxP25 = 50, rxP50 = 60, rxP75 = 70, rxP99 = 80
        )

        agg.onSample(900, 600, nowMs)
        assertTrue(upsertedRows.isEmpty())

        mutableClock.setMillis(nowMs + BUCKET_MS)
        quantiles.sinceMs = nowMs
        agg.reanchor()

        val ended = agg.pulse.value.slots[TOTAL_SLOTS - 2]
        assertEquals(10L, ended.txP25)
        assertEquals(20L, ended.txP50)
        assertEquals(30L, ended.txP75)
        assertEquals(40L, ended.txP99)
        assertEquals(50L, ended.rxP25)
        assertEquals(60L, ended.rxP50)
        assertEquals(70L, ended.rxP75)
        assertEquals(80L, ended.rxP99)

        assertEquals(1, upsertedRows.size)
        val row = upsertedRows.single()
        assertEquals(TrafficStatsAggregator.bucketFloor(nowMs), row.bucketStartMs)
        assertEquals(10L, row.txP25)
        assertEquals(20L, row.txP50)
        assertEquals(30L, row.txP75)
        assertEquals(40L, row.txP99)
        assertEquals(50L, row.rxP25)
        assertEquals(60L, row.rxP50)
        assertEquals(70L, row.rxP75)
        assertEquals(80L, row.rxP99)
    }

    @Test
    fun `production sample uses wall time for buckets and uptime for rates without persisting mid-bucket`() = runTest {
        val agg = aggregator()
        agg.onSample(100, 200, nowMs)
        assertTrue(upsertedRows.isEmpty())

        mutableClock.setMillis(nowMs + BUCKET_MS)
        agg.processSample(
            TxRxSample(6000, 9000, 65_000),
            TxRxSample(1000, 4000, 60_000)
        )

        // crossing the boundary persisted ONLY the ended bucket (nowMs), not the new in-flight bucket
        assertEquals(1, upsertedRows.size)
        assertEquals(TrafficStatsAggregator.bucketFloor(nowMs), upsertedRows.single().bucketStartMs)
        assertEquals(1000L to 1000L, quantiles.added.last())

        flush(agg)
        val state = agg.pulse.value
        assertEquals(100L, state.slots[TOTAL_SLOTS - 2].txBytes)
        assertEquals(5000L, state.slots[TOTAL_SLOTS - 1].txBytes)
        assertEquals(5000L, state.slots[TOTAL_SLOTS - 1].rxBytes)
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
    fun `gap across buckets persists completed buckets and holds active partial bucket in memory`() = runTest {
        val agg = aggregator()
        agg.restoreFromDatabase()
        agg.onSample(1000, 500, nowMs)
        quantiles.sinceMs = nowMs
        quantiles.rxSinceMs = nowMs
        quantiles.snap = TrafficPercentiles(
            txP25 = 10, txP50 = 20, txP75 = 30, txP99 = 40,
            rxP25 = 50, rxP50 = 60, rxP75 = 70, rxP99 = 80
        )

        // 20-minute sleep starting 5 minutes into [nowMs] and ending at [nowMs + 25m]
        val gapDurationMs = 20L * 60_000L
        val wakeMs = nowMs + 25L * 60_000L
        mutableClock.setMillis(wakeMs)
        agg.processSample(
            TxRxSample(1400, 900, 100_000L + gapDurationMs),
            TxRxSample(1000, 500, 100_000L)
        )

        // Two buckets ended (12:00 and 12:10); 12:20 is still in-flight and NOT persisted yet
        assertEquals(2, upsertedRows.size)
        assertEquals(nowMs, upsertedRows[0].bucketStartMs)
        assertEquals(1100L, upsertedRows[0].txBytes) // 1000 sampled + 100 (5/20 of 400)
        assertEquals(20L, upsertedRows[0].txP50)
        assertEquals(60L, upsertedRows[0].rxP50)

        assertEquals(nowMs + BUCKET_MS, upsertedRows[1].bucketStartMs)
        assertEquals(200L, upsertedRows[1].txBytes) // 10/20 of 400
        assertEquals(0, upsertedRows[1].sampleCount)

        // In-flight 12:20 bucket holds the remaining 100 bytes in memory
        val state = agg.pulse.value
        assertEquals(100L, state.slots[TOTAL_SLOTS - 1].txBytes)
    }

    @Test
    fun `gap within same bucket does not persist or reset estimator`() = runTest {
        val agg = aggregator()
        agg.restoreFromDatabase()
        val resetsBefore = quantiles.resets

        // 30-second stall inside the same 10-minute bucket
        val stallMs = 30_000L
        mutableClock.setMillis(nowMs + 60_000L)
        agg.processSample(
            TxRxSample(800, 400, 50_000L + stallMs),
            TxRxSample(0, 0, 50_000L)
        )

        assertTrue(upsertedRows.isEmpty())
        assertEquals(resetsBefore, quantiles.resets)
        flush(agg)
        assertEquals(800L, agg.pulse.value.slots.last().txBytes)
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
    fun `mid-bucket restart adds deltas to the restored partial bucket and persists on boundary`() = runTest {
        val currentStart = TrafficStatsAggregator.bucketFloor(nowMs)
        coEvery { repo.getBuckets(any(), any()) } returns listOf(
            bucketRow(currentStart, tx = 1000, rx = 500, samples = 3)
        )

        val agg = aggregator()
        agg.restoreFromDatabase()
        agg.onSample(500, 250, nowMs)
        assertTrue(upsertedRows.isEmpty())
        flush(agg)

        val last = at(agg.pulse.value, 0)
        assertEquals(1500L, last.txBytes)
        assertEquals(750L, last.rxBytes)
        assertEquals(4, last.sampleCount)

        mutableClock.setMillis(nowMs + BUCKET_MS)
        agg.reanchor()
        val row = upsertedRows.single()
        assertEquals(currentStart, row.bucketStartMs)
        assertEquals(1500L, row.txBytes)
        assertEquals(750L, row.rxBytes)
        assertEquals(4, row.sampleCount)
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

    @Test
    fun `notificationSummary reports completed 10m P50, includes unflushed 24h bytes, and excludes expired slots`() = runTest {
        val emptyState = TrafficPulseState.empty(nowMs + BUCKET_MS)
        assertNull(emptyState.notificationSummary(nowMs))

        coEvery { repo.getBuckets(any(), any()) } returns listOf(
            bucketRow(
                nowMs - (TOTAL_SLOTS - 1) * BUCKET_MS,
                tx = 1_000,
                rx = 4_000,
                samples = 5
            ),
            bucketRow(
                nowMs - 6 * BUCKET_MS,
                tx = 2_000,
                rx = 8_000,
                samples = 10
            )
        )

        val agg = aggregator()
        agg.restoreFromDatabase()

        // Last two 10m slots are idle, so P50 and P99 are 0 while 24h totals sum valid slots
        val idleRecent = agg.notificationSummary(nowMs)
        assertNotNull(idleRecent)
        assertEquals(0L, idleRecent!!.rxP50)
        assertEquals(0L, idleRecent.txP50)
        assertEquals(0L, idleRecent.rxP99)
        assertEquals(0L, idleRecent.txP99)
        assertEquals(12_000L, idleRecent.rxBytes24h)
        assertEquals(3_000L, idleRecent.txBytes24h)

        // Mid-bucket sample in 12:00: no Room write yet, but unflushed bytes appear in 24h totals
        agg.onSample(3_000, 12_000, nowMs)
        assertTrue(upsertedRows.isEmpty())
        val midBucket = agg.notificationSummary(nowMs)
        assertNotNull(midBucket)
        assertEquals(24_000L, midBucket!!.rxBytes24h)
        assertEquals(6_000L, midBucket.txBytes24h)

        // Cross 12:10 boundary: oldest slot (nowMs - 143 * BUCKET_MS) expires out of 24h window,
        // and completed 12:00 bucket supplies P50 rates
        mutableClock.setMillis(nowMs + BUCKET_MS)
        quantiles.sinceMs = nowMs
        quantiles.rxSinceMs = nowMs
        quantiles.snap = TrafficPercentiles(
            txP25 = 50, txP50 = 512, txP75 = 900, txP99 = 1_500,
            rxP25 = 200, rxP50 = 4_096, rxP75 = 8_000, rxP99 = 16_000
        )
        agg.reanchor()

        val afterReset = agg.notificationSummary(nowMs + BUCKET_MS)
        assertNotNull(afterReset)
        assertEquals(4_096L, afterReset!!.rxP50)
        assertEquals(512L, afterReset.txP50)
        assertEquals(16_000L, afterReset.rxP99)
        assertEquals(1_500L, afterReset.txP99)
        // 8_000 (from -6 buckets) + 12_000 (completed 12:00); the 4_000 oldest slot slid out
        assertEquals(20_000L, afterReset.rxBytes24h)
        assertEquals(5_000L, afterReset.txBytes24h)

        // Even if a brief mid-bucket stop drain populates in-flight 12:10, completed 12:00 P50 wins
        agg.onSample(500, 1_000, nowMs + BUCKET_MS)
        quantiles.sinceMs = nowMs + BUCKET_MS
        quantiles.rxSinceMs = nowMs + BUCKET_MS
        quantiles.snap = TrafficPercentiles(
            txP25 = 1, txP50 = 10, txP75 = 20, txP99 = 30,
            rxP25 = 2, rxP50 = 20, rxP75 = 40, rxP99 = 60
        )
        agg.stopWithFinalDrain()

        val afterMidBucketDrain = agg.notificationSummary(nowMs + BUCKET_MS)
        assertNotNull(afterMidBucketDrain)
        assertEquals(4_096L, afterMidBucketDrain!!.rxP50)
        assertEquals(512L, afterMidBucketDrain.txP50)
        assertEquals(16_000L, afterMidBucketDrain.rxP99)
        assertEquals(1_500L, afterMidBucketDrain.txP99)
        assertEquals(21_000L, afterMidBucketDrain.rxBytes24h)
        assertEquals(5_500L, afterMidBucketDrain.txBytes24h)
    }

    @Test
    fun `liveSnapshot overlays live Go percentiles without writing Room, resetting Go, emitting pulse, or clearing unflushed bytes`() = runTest {
        val agg = aggregator()
        agg.restoreFromDatabase()
        agg.onSample(6_000, 12_000, nowMs)
        quantiles.sinceMs = nowMs
        quantiles.rxSinceMs = nowMs
        quantiles.snap = TrafficPercentiles(
            txP25 = 100, txP50 = 500, txP75 = 900, txP99 = 2_000,
            rxP25 = 200, rxP50 = 1_000, rxP75 = 2_500, rxP99 = 8_000
        )

        val pulseBefore = agg.pulse.value
        val resetsBefore = quantiles.resets
        val live = agg.liveSnapshot()

        assertEquals(1, quantiles.allCalls)
        assertEquals(resetsBefore, quantiles.resets)
        assertTrue(upsertedRows.isEmpty())
        assertEquals(pulseBefore, agg.pulse.value)

        val last = live.slots.last()
        assertEquals(6_000L, last.txBytes)
        assertEquals(12_000L, last.rxBytes)
        assertEquals(1, last.sampleCount)
        assertEquals(100L, last.txP25)
        assertEquals(500L, last.txP50)
        assertEquals(900L, last.txP75)
        assertEquals(2_000L, last.txP99)
        assertEquals(200L, last.rxP25)
        assertEquals(1_000L, last.rxP50)
        assertEquals(2_500L, last.rxP75)
        assertEquals(8_000L, last.rxP99)

        val summary = agg.notificationSummary(nowMs)
        assertNotNull(summary)
        assertEquals(6_000L, summary!!.txBytes24h)
        assertEquals(12_000L, summary.rxBytes24h)
    }

    @Test
    fun `liveSnapshot skips Go all when windowSamples is zero and ignores stale bucket window`() = runTest {
        val currentStart = TrafficStatsAggregator.bucketFloor(nowMs)
        coEvery { repo.getBuckets(any(), any()) } returns listOf(
            bucketRow(
                currentStart,
                tx = 1_000,
                rx = 2_000,
                txP50 = 40,
                rxP50 = 80,
                samples = 3
            )
        )

        val agg = aggregator()
        agg.restoreFromDatabase()

        // No new samples in this process yet: must preserve restored percentiles without calling Go all()
        val initialLive = agg.liveSnapshot()
        assertEquals(0, quantiles.allCalls)
        assertEquals(40L, initialLive.slots.last().txP50)
        assertEquals(80L, initialLive.slots.last().rxP50)
        assertEquals(3, initialLive.slots.last().sampleCount)

        // New sample arrives, but Go window timestamp belongs to an older bucket: ignore stale snapshot
        agg.onSample(500, 1_000, nowMs)
        quantiles.sinceMs = nowMs - BUCKET_MS
        quantiles.rxSinceMs = nowMs - BUCKET_MS
        quantiles.snap = TrafficPercentiles(
            txP25 = 999, txP50 = 999, txP75 = 999, txP99 = 999,
            rxP25 = 999, rxP50 = 999, rxP75 = 999, rxP99 = 999
        )

        val staleLive = agg.liveSnapshot()
        assertEquals(1, quantiles.allCalls)
        assertEquals(40L, staleLive.slots.last().txP50)
        assertEquals(80L, staleLive.slots.last().rxP50)
        assertEquals(1_500L, staleLive.slots.last().txBytes)
        assertEquals(3_000L, staleLive.slots.last().rxBytes)
        assertEquals(4, staleLive.slots.last().sampleCount)
    }

    @Test
    fun `processSample accepts backed-off idle intervals as rate samples and rejects genuine stalls`() = runTest {
        val agg = aggregator()
        agg.restoreFromDatabase()

        mutableClock.setMillis(nowMs + 15_000L)
        agg.processSample(
            TxRxSample(15_000, 30_000, 30_000L),
            TxRxSample(0, 0, 15_000L),
            expectedIntervalMs = TrafficStatsAggregator.IDLE_POLL_INTERVAL_MEDIUM_MS
        )
        assertEquals(1_000L to 2_000L, quantiles.added.last())
        assertEquals(1, agg.liveSnapshot().slots.last().sampleCount)

        mutableClock.setMillis(nowMs + 45_000L)
        agg.processSample(
            TxRxSample(45_000, 90_000, 60_000L),
            TxRxSample(15_000, 30_000, 30_000L),
            expectedIntervalMs = TrafficStatsAggregator.IDLE_POLL_INTERVAL_LONG_MS
        )
        assertEquals(1_000L to 2_000L, quantiles.added.last())
        assertEquals(2, agg.liveSnapshot().slots.last().sampleCount)

        // Genuine 90s Doze stall exceeds 2x the 30s backoff window -> spread bytes without rate sample
        mutableClock.setMillis(nowMs + 135_000L)
        agg.processSample(
            TxRxSample(54_000, 108_000, 150_000L),
            TxRxSample(45_000, 90_000, 60_000L),
            expectedIntervalMs = TrafficStatsAggregator.IDLE_POLL_INTERVAL_LONG_MS
        )
        assertEquals(2, quantiles.added.size)
        val last = agg.liveSnapshot().slots.last()
        assertEquals(2, last.sampleCount)
        assertEquals(54_000L, last.txBytes)
        assertEquals(108_000L, last.rxBytes)
        assertTrue(upsertedRows.isEmpty())
    }

    @Test
    fun `computePollIntervalMs throttles on screen-off and idle backoff and stopNow is safe when idle`() {
        val agg = aggregator()
        assertEquals(TrafficStatsAggregator.PUSH_INTERVAL_MS, agg.computePollIntervalMs(0))
        assertEquals(TrafficStatsAggregator.PUSH_INTERVAL_MS, agg.computePollIntervalMs(3))
        assertEquals(TrafficStatsAggregator.IDLE_POLL_INTERVAL_MEDIUM_MS, agg.computePollIntervalMs(4))
        assertEquals(TrafficStatsAggregator.IDLE_POLL_INTERVAL_LONG_MS, agg.computePollIntervalMs(12))

        agg.setScreenInteractive(false)
        assertEquals(TrafficStatsAggregator.SCREEN_OFF_POLL_INTERVAL_MS, agg.computePollIntervalMs(0))
        assertEquals(TrafficStatsAggregator.SCREEN_OFF_POLL_INTERVAL_MS, agg.computePollIntervalMs(4))

        agg.setScreenInteractive(true)
        assertEquals(TrafficStatsAggregator.PUSH_INTERVAL_MS, agg.computePollIntervalMs(0))

        agg.stopNow()
    }

    @Test
    fun `attributeGap clamps large wall-clock jumps and stopWithFinalDrain persists gap-only bytes`() = runTest {
        val startMs = TrafficStatsAggregator.bucketFloor(1_700_000_000_000L)
        mutableClock.setMillis(startMs + 10_000L)
        val agg = aggregator()
        agg.onSample(1_000L, 2_000L, nowMs = startMs + 10_000L)

        // Jump 30 days ahead (> 4320 buckets >> TOTAL_SLOTS=144) with non-zero counters
        val jumpMs = startMs + 30L * 24 * 60 * 60 * 1000L + 5_000L
        mutableClock.setMillis(jumpMs)
        agg.processSample(
            TxRxSample(10_000L, 20_000L, 1_000_000L),
            TxRxSample(1_000L, 2_000L, 10_000L)
        )
        // Must stay bounded to at most TOTAL_SLOTS+1 DB upserts rather than ~4320
        assertTrue(
            "expected bounded upserts on 30-day jump, was ${upsertedRows.size}",
            upsertedRows.size <= TrafficStatsAggregator.TOTAL_SLOTS + 2
        )

        // Clear recorded upserts, apply an intra-bucket gap (gap-only bytes, quantiles null), then stopWithFinalDrain
        upsertedRows.clear()
        quantiles.reset()
        val intraGapEnd = jumpMs + 120_000L
        mutableClock.setMillis(intraGapEnd)
        agg.processSample(
            TxRxSample(14_000L, 28_000L, 1_120_000L),
            TxRxSample(10_000L, 20_000L, 1_000_000L)
        )
        assertTrue(upsertedRows.isEmpty())

        agg.stopWithFinalDrain()
        assertEquals(1, upsertedRows.size)
        assertTrue(upsertedRows.single().txBytes >= 4_000L)
        assertTrue(upsertedRows.single().rxBytes >= 8_000L)
    }

    @Test
    fun `setLiveViewing disables idle backoff while keeping screen-off throttle`() {
        val agg = aggregator()
        assertEquals(TrafficStatsAggregator.IDLE_POLL_INTERVAL_LONG_MS, agg.computePollIntervalMs(12))

        agg.setLiveViewing(true)
        assertEquals(TrafficStatsAggregator.PUSH_INTERVAL_MS, agg.computePollIntervalMs(12))

        agg.setScreenInteractive(false)
        assertEquals(TrafficStatsAggregator.SCREEN_OFF_POLL_INTERVAL_MS, agg.computePollIntervalMs(12))

        agg.setScreenInteractive(true)
        assertEquals(TrafficStatsAggregator.PUSH_INTERVAL_MS, agg.computePollIntervalMs(12))

        agg.setLiveViewing(false)
        assertEquals(TrafficStatsAggregator.IDLE_POLL_INTERVAL_LONG_MS, agg.computePollIntervalMs(12))
    }

    @Test
    fun `processSample populates live rates, bumps liveTick only when viewing, and clears on gap or stop`() = runTest {
        val agg = aggregator()
        agg.restoreFromDatabase()
        val pulseBefore = agg.pulse.value

        // Sample while NOT live-viewing: live rates updated, liveTick stays at 0
        mutableClock.setMillis(nowMs + 5_000L)
        agg.processSample(
            TxRxSample(5_000L, 10_000L, 10_000L),
            TxRxSample(0L, 0L, 5_000L)
        )
        assertEquals(0L, agg.liveTick.value)
        val snap1 = agg.liveSnapshot()
        assertEquals(1_000L, snap1.liveTxBytesPerSec)
        assertEquals(2_000L, snap1.liveRxBytesPerSec)
        assertTrue(upsertedRows.isEmpty())
        assertEquals(pulseBefore, agg.pulse.value)

        // Enable live-viewing: next on-time tick bumps liveTick and refreshes live rates
        agg.setLiveViewing(true)
        mutableClock.setMillis(nowMs + 10_000L)
        agg.processSample(
            TxRxSample(15_000L, 35_000L, 15_000L),
            TxRxSample(5_000L, 10_000L, 10_000L)
        )
        assertEquals(1L, agg.liveTick.value)
        val snap2 = agg.liveSnapshot()
        assertEquals(2_000L, snap2.liveTxBytesPerSec)
        assertEquals(5_000L, snap2.liveRxBytesPerSec)

        // Late gap tick clears stale live rates and still bumps liveTick while viewing
        mutableClock.setMillis(nowMs + 40_000L)
        agg.processSample(
            TxRxSample(20_000L, 45_000L, 45_000L),
            TxRxSample(15_000L, 35_000L, 15_000L)
        )
        assertEquals(2L, agg.liveTick.value)
        val snapGap = agg.liveSnapshot()
        assertNull(snapGap.liveTxBytesPerSec)
        assertNull(snapGap.liveRxBytesPerSec)

        // Populate again and verify stopWithFinalDrain and stopNow clear live rates
        mutableClock.setMillis(nowMs + 45_000L)
        agg.processSample(
            TxRxSample(25_000L, 55_000L, 50_000L),
            TxRxSample(20_000L, 45_000L, 45_000L)
        )
        assertEquals(1_000L, agg.liveSnapshot().liveTxBytesPerSec)
        agg.stopWithFinalDrain()
        assertNull(agg.liveSnapshot().liveTxBytesPerSec)
        assertNull(agg.liveSnapshot().liveRxBytesPerSec)

        mutableClock.setMillis(nowMs + 50_000L)
        agg.processSample(
            TxRxSample(30_000L, 65_000L, 55_000L),
            TxRxSample(25_000L, 55_000L, 50_000L)
        )
        assertEquals(1_000L, agg.liveSnapshot().liveTxBytesPerSec)
        agg.stopNow()
        assertNull(agg.liveSnapshot().liveTxBytesPerSec)
        assertNull(agg.liveSnapshot().liveRxBytesPerSec)
    }

    @Test
    fun `notificationSummary prefers completed 10m bytes and falls back to in-flight plus unflushed`() = runTest {
        coEvery { repo.getBuckets(any(), any()) } returns listOf(
            // Expired slot outside 24h window: excluded from both 24h and 10m
            bucketRow(
                nowMs - TOTAL_SLOTS * BUCKET_MS,
                tx = 9_000,
                rx = 99_000,
                samples = 5
            ),
            // Older in-window slot: included in 24h, excluded from 10m
            bucketRow(
                nowMs - 3 * BUCKET_MS,
                tx = 5_000,
                rx = 20_000,
                samples = 10
            ),
            // Completed previous 10m bucket (prevBucketStart)
            bucketRow(
                nowMs - BUCKET_MS,
                tx = 1_200,
                rx = 4_800,
                samples = 4
            )
        )

        val agg = aggregator()
        agg.restoreFromDatabase()

        // Completed 10m bucket wins when non-zero, even if current bucket has unflushed traffic
        agg.onSample(300, 700, nowMs)
        val withCompleted = agg.notificationSummary(nowMs)
        assertNotNull(withCompleted)
        withCompleted!!
        assertEquals(4_800L, withCompleted.rxBytes10m)
        assertEquals(1_200L, withCompleted.txBytes10m)
        assertEquals(25_500L, withCompleted.rxBytes24h)
        assertEquals(6_500L, withCompleted.txBytes24h)
        assertEquals(3, withCompleted.activeBuckets24h)
        assertEquals((25_500L + 6_500L) / 3L, withCompleted.avgBytes10m24h)

        // Advance past next bucket boundary so the 12:00 bucket (300/700) becomes prevBucketStart,
        // then advance once more so prevBucketStart has 0 bytes and in-flight + unflushed wins
        mutableClock.setMillis(nowMs + BUCKET_MS)
        agg.reanchor()
        mutableClock.setMillis(nowMs + 2 * BUCKET_MS)
        agg.reanchor()
        agg.onSample(250, 900, nowMs + 2 * BUCKET_MS)

        val withInFlight = agg.notificationSummary(nowMs + 2 * BUCKET_MS)
        assertNotNull(withInFlight)
        withInFlight!!
        assertEquals(900L, withInFlight.rxBytes10m)
        assertEquals(250L, withInFlight.txBytes10m)
        assertEquals(26_400L, withInFlight.rxBytes24h)
        assertEquals(6_750L, withInFlight.txBytes24h)
        assertEquals(4, withInFlight.activeBuckets24h)
        assertEquals((26_400L + 6_750L) / 4L, withInFlight.avgBytes10m24h)
    }
}
