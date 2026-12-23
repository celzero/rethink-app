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

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.annotation.DoNotInline
import androidx.annotation.RequiresApi
import com.celzero.bravedns.database.TrafficStatsBucket
import com.celzero.bravedns.database.TrafficStatsRepository
import com.celzero.bravedns.net.go.TrafficPercentiles
import com.celzero.bravedns.net.go.TrafficQuantiles
import com.celzero.bravedns.util.Daemons
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.safeActiveNetwork
import com.celzero.bravedns.util.safeAllNetworks
import com.celzero.bravedns.util.safeGetLinkProperties
import com.celzero.bravedns.util.safeGetNetworkCapabilities
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.time.Duration.Companion.milliseconds

internal interface TrafficCounters {
    val sdkInt: Int
    fun elapsedRealtime(): Long
    fun myUid(): Int
    fun totalTxBytes(): Long
    fun totalRxBytes(): Long
    fun uidTxBytes(uid: Int): Long
    fun uidRxBytes(uid: Int): Long
    fun ifaceTxBytes(iface: String): Long
    fun ifaceRxBytes(iface: String): Long
}

private object SystemTrafficCounters : TrafficCounters {
    override val sdkInt: Int
        get() = Build.VERSION.SDK_INT

    override fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()

    override fun myUid(): Int = Process.myUid()

    override fun totalTxBytes(): Long = TrafficStats.getTotalTxBytes()

    override fun totalRxBytes(): Long = TrafficStats.getTotalRxBytes()

    override fun uidTxBytes(uid: Int): Long = TrafficStats.getUidTxBytes(uid)

    override fun uidRxBytes(uid: Int): Long = TrafficStats.getUidRxBytes(uid)

    override fun ifaceTxBytes(iface: String): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Api31TrafficStats.getTxBytes(iface)
        } else {
            TxRxSample.UNSUPPORTED
        }

    override fun ifaceRxBytes(iface: String): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Api31TrafficStats.getRxBytes(iface)
        } else {
            TxRxSample.UNSUPPORTED
        }
}

/**
 * One device-wide TrafficStats reading: cumulative byte counters plus the
 * VPN-duplication deduction counter so tunneled traffic is counted 1x across
 * Android 6.0 (API 23) through Android 17 (API 37):
 * - API 31+ (Android 12+): deducts the active VPN `tun` interface counters
 *   ([TrafficStats.getTxBytes]/[TrafficStats.getRxBytes] on `tunX`), with
 *   UID fallback while `LinkProperties` is transitioning or if interface stats
 *   are unsupported/denied.
 * - API 23-30 (Android 6-11): deducts Rethink's own UID socket counters
 *   ([TrafficStats.getUidTxBytes]/[TrafficStats.getUidRxBytes]), removing the
 *   duplicate physical-socket vs `tun0` count in `getTotal*` without root or
 *   restricted `/proc/net` reads.
 */
internal data class TxRxSample(
    val tx: Long,
    val rx: Long,
    val at: Long,
    val deductTx: Long = 0L,
    val deductRx: Long = 0L,
    val deductKey: String = "",
    val fallbackUidTx: Long = UNSUPPORTED,
    val fallbackUidRx: Long = UNSUPPORTED
) {
    companion object {
        internal const val UNSUPPORTED = TrafficStats.UNSUPPORTED.toLong()
        internal const val IFACE_DEDUCT_PREFIX = "iface:"
        internal const val UID_DEDUCT_PREFIX = "uid:"

        fun now(vpnInterfaceProvider: ((forceRefresh: Boolean) -> String?)? = null): TxRxSample? =
            read(SystemTrafficCounters, vpnInterfaceProvider)

        internal fun read(
            counters: TrafficCounters,
            vpnInterfaceProvider: ((forceRefresh: Boolean) -> String?)? = null,
            forceRefreshIface: Boolean = false,
            ifaceStatsDenied: AtomicBoolean? = null
        ): TxRxSample? {
            val at = counters.elapsedRealtime()
            val (totalTx, totalRx) =
                try {
                    counters.totalTxBytes() to counters.totalRxBytes()
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_VPN, "TrafficStatsAggregator; err total counters: ${e.message}")
                    return null
                }
            if (totalTx == UNSUPPORTED || totalRx == UNSUPPORTED || totalTx < 0L || totalRx < 0L) {
                return null
            }

            val myUid = counters.myUid()
            val (uidTx, uidRx) = readOwnUidCounters(counters, myUid)
            val hasValidUid =
                uidTx != UNSUPPORTED && uidRx != UNSUPPORTED && uidTx >= 0L && uidRx >= 0L
            val safeUidTx = if (hasValidUid) uidTx else UNSUPPORTED
            val safeUidRx = if (hasValidUid) uidRx else UNSUPPORTED

            if (counters.sdkInt >= Build.VERSION_CODES.S &&
                vpnInterfaceProvider != null &&
                ifaceStatsDenied?.get() != true
            ) {
                val iface = vpnInterfaceProvider(forceRefreshIface)?.takeIf { it.isNotBlank() }
                if (iface != null) {
                    val sample =
                        readApi31InterfaceSample(
                            counters = counters,
                            iface = iface,
                            totalTx = totalTx,
                            totalRx = totalRx,
                            at = at,
                            fallbackUidTx = safeUidTx,
                            fallbackUidRx = safeUidRx,
                            ifaceStatsDenied = ifaceStatsDenied
                        )
                    if (sample != null) return sample
                    if (!forceRefreshIface && ifaceStatsDenied?.get() != true) {
                        val refreshed =
                            vpnInterfaceProvider(true)?.takeIf { it.isNotBlank() && it != iface }
                        if (refreshed != null) {
                            val refreshedSample =
                                readApi31InterfaceSample(
                                    counters = counters,
                                    iface = refreshed,
                                    totalTx = totalTx,
                                    totalRx = totalRx,
                                    at = at,
                                    fallbackUidTx = safeUidTx,
                                    fallbackUidRx = safeUidRx,
                                    ifaceStatsDenied = ifaceStatsDenied
                                )
                            if (refreshedSample != null) return refreshedSample
                        }
                    }
                }
            }

            return if (hasValidUid) {
                TxRxSample(
                    tx = totalTx,
                    rx = totalRx,
                    at = at,
                    deductTx = uidTx,
                    deductRx = uidRx,
                    deductKey = "$UID_DEDUCT_PREFIX$myUid",
                    fallbackUidTx = uidTx,
                    fallbackUidRx = uidRx
                )
            } else {
                TxRxSample(tx = totalTx, rx = totalRx, at = at)
            }
        }

        private fun readOwnUidCounters(counters: TrafficCounters, myUid: Int): Pair<Long, Long> {
            return try {
                counters.uidTxBytes(myUid) to counters.uidRxBytes(myUid)
            } catch (e: Exception) {
                Logger.d(LOG_TAG_VPN, "TrafficStatsAggregator; err uid counters: ${e.message}")
                UNSUPPORTED to UNSUPPORTED
            }
        }

        private fun readApi31InterfaceSample(
            counters: TrafficCounters,
            iface: String,
            totalTx: Long,
            totalRx: Long,
            at: Long,
            fallbackUidTx: Long,
            fallbackUidRx: Long,
            ifaceStatsDenied: AtomicBoolean?
        ): TxRxSample? {
            val (tunTx, tunRx) =
                try {
                    counters.ifaceTxBytes(iface) to counters.ifaceRxBytes(iface)
                } catch (e: SecurityException) {
                    if (ifaceStatsDenied == null || ifaceStatsDenied.compareAndSet(false, true)) {
                        Logger.w(
                            LOG_TAG_VPN,
                            "TrafficStatsAggregator; iface stats denied for $iface: ${e.message}"
                        )
                    }
                    return null
                } catch (e: Exception) {
                    Logger.d(
                        LOG_TAG_VPN,
                        "TrafficStatsAggregator; err iface stats for $iface: ${e.message}"
                    )
                    return null
                }
            if (tunTx == UNSUPPORTED || tunRx == UNSUPPORTED || tunTx < 0L || tunRx < 0L) {
                return null
            }
            return TxRxSample(
                tx = totalTx,
                rx = totalRx,
                at = at,
                deductTx = tunTx,
                deductRx = tunRx,
                deductKey = "$IFACE_DEDUCT_PREFIX$iface",
                fallbackUidTx = fallbackUidTx,
                fallbackUidRx = fallbackUidRx
            )
        }
    }
}

@RequiresApi(Build.VERSION_CODES.S)
private object Api31TrafficStats {
    @DoNotInline
    fun getTxBytes(iface: String): Long = TrafficStats.getTxBytes(iface)

    @DoNotInline
    fun getRxBytes(iface: String): Long = TrafficStats.getRxBytes(iface)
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

internal data class NotificationTrafficSummary(
    val rxP50: Long,
    val txP50: Long,
    val rxP99: Long,
    val txP99: Long,
    val rxBytes24h: Long,
    val txBytes24h: Long,
    val rxBytes10m: Long = 0L,
    val txBytes10m: Long = 0L,
    val avgBytes10m24h: Long = 0L,
    val activeBuckets24h: Int = 0
)

/**
 * Immutable snapshot of the traffic chart: [slots] holds
 * [TrafficStatsAggregator.TOTAL_SLOTS] entries in chronological order
 * (oldest first, newest last), ending at [windowEndMs].
 */
data class TrafficPulseState(
    val windowEndMs: Long,
    val slots: List<TrafficPulseSlot>,
    val liveTxBytesPerSec: Long? = null,
    val liveRxBytesPerSec: Long? = null
) {
    internal fun notificationSummary(
        nowMs: Long,
        unflushedTxBytes: Long = 0L,
        unflushedRxBytes: Long = 0L
    ): NotificationTrafficSummary? {
        if (slots.isEmpty()) return null

        val currentStart = TrafficStatsAggregator.bucketFloor(nowMs)
        val earliestValidStart =
            currentStart - (TrafficStatsAggregator.TOTAL_SLOTS - 1) * TrafficStatsAggregator.BUCKET_MS
        val latestValidStart = currentStart

        val safeUnflushedRx = unflushedRxBytes.coerceAtLeast(0L)
        val safeUnflushedTx = unflushedTxBytes.coerceAtLeast(0L)
        var rxTotal24h = safeUnflushedRx
        var txTotal24h = safeUnflushedTx
        var activeBuckets24h = 0
        var completedSlot: TrafficPulseSlot? = null
        var inFlightSlot: TrafficPulseSlot? = null
        val prevBucketStart = currentStart - TrafficStatsAggregator.BUCKET_MS

        for (slot in slots) {
            if (slot.startMs in earliestValidStart..latestValidStart) {
                val slotRx = slot.rxBytes.coerceAtLeast(0L)
                val slotTx = slot.txBytes.coerceAtLeast(0L)
                rxTotal24h += slotRx
                txTotal24h += slotTx
                if (slotRx > 0L || slotTx > 0L) activeBuckets24h++
            }
            if (slot.startMs == prevBucketStart) {
                completedSlot = slot
            } else if (slot.startMs == currentStart) {
                inFlightSlot = slot
            }
        }

        val inFlightSlotEmpty =
            (inFlightSlot?.rxBytes ?: 0L) <= 0L && (inFlightSlot?.txBytes ?: 0L) <= 0L
        if ((safeUnflushedRx > 0L || safeUnflushedTx > 0L) && inFlightSlotEmpty) {
            activeBuckets24h++
        }

        // Always prefer the most recent completed 10-minute bucket so post-boundary
        // gap slivers or brief mid-bucket stop drains never override a full 10m window.
        val p50Slot =
            when {
                completedSlot != null && completedSlot.sampleCount > 0 -> completedSlot
                inFlightSlot != null && inFlightSlot.sampleCount > 0 -> inFlightSlot
                else -> null
            }

        if (rxTotal24h <= 0L && txTotal24h <= 0L && p50Slot == null) {
            return null
        }

        val completedRx = (completedSlot?.rxBytes ?: 0L).coerceAtLeast(0L)
        val completedTx = (completedSlot?.txBytes ?: 0L).coerceAtLeast(0L)
        val inFlightRx = (inFlightSlot?.rxBytes ?: 0L).coerceAtLeast(0L) + safeUnflushedRx
        val inFlightTx = (inFlightSlot?.txBytes ?: 0L).coerceAtLeast(0L) + safeUnflushedTx
        val useCompleted10m = completedRx > 0L || completedTx > 0L
        val rxBytes10m = if (useCompleted10m) completedRx else inFlightRx
        val txBytes10m = if (useCompleted10m) completedTx else inFlightTx
        val avgBytes10m24h = if (activeBuckets24h > 0) (rxTotal24h + txTotal24h) / activeBuckets24h else 0L

        return NotificationTrafficSummary(
            rxP50 = (p50Slot?.rxP50 ?: 0L).coerceAtLeast(0L),
            txP50 = (p50Slot?.txP50 ?: 0L).coerceAtLeast(0L),
            rxP99 = (p50Slot?.rxP99 ?: 0L).coerceAtLeast(0L),
            txP99 = (p50Slot?.txP99 ?: 0L).coerceAtLeast(0L),
            rxBytes24h = rxTotal24h,
            txBytes24h = txTotal24h,
            rxBytes10m = rxBytes10m,
            txBytes10m = txBytes10m,
            avgBytes10m24h = avgBytes10m24h,
            activeBuckets24h = activeBuckets24h
        )
    }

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
 * firestack traffic-percentile accumulator, and persists finalized 10-minute
 * buckets for the home-screen traffic chart and foreground notification.
 *
 * Mirrors LogActivityAggregator's shape: a process-wide Koin singleton over
 * epoch-aligned 10-minute ring slots, publishing immutable snapshots on a
 * StateFlow, with the database as the source of truth.
 *
 * - [start]/[stopWithFinalDrain] bracket the VPN service lifecycle; the
 *   sampler runs on its own dispatcher and never touches VPN state.
 * - Each 5-second push feeds the Go P2 quantile estimator and accumulates
 *   byte totals in memory without writing to Room. Database persistence and
 *   [pulse] emissions happen only when a 10-minute bucket is finalized via
 *   [TrafficQuantiles.reset] at a bucket boundary (plus [restoreFromDatabase]
 *   on startup and [stopWithFinalDrain] on VPN teardown).
 * - A tick that arrives late (deep sleep, stall) has its bytes spread
 *   evenly over the buckets the gap overlaps, without a rate sample; only
 *   completed buckets crossed by the gap are persisted immediately.
 * - Buckets with no rate samples (VPN off, sleep) stay zero and render as
 *   flat lines; their rows are simply absent from the database.
 */
class TrafficStatsAggregator(
    private val trafficStatsRepository: TrafficStatsRepository,
    private val quantiles: TrafficQuantiles,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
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

        internal const val IDLE_POLL_INTERVAL_MEDIUM_MS = 15_000L
        internal const val IDLE_POLL_INTERVAL_LONG_MS = 30_000L
        internal const val SCREEN_OFF_POLL_INTERVAL_MS = 30_000L

        // keep 7 days of buckets; the chart renders only the trailing 24h
        const val RETENTION_MS = 7L * 24L * 60L * 60L * 1000L

        internal const val RETENTION_CLEANUP_INTERVAL_MS = 24L * 60L * 60L * 1000L

        // cap for the stop-time percentile drain so teardown never stalls
        internal const val STOP_DRAIN_TIMEOUT_MS = 2_000L

        // a tick later than this carries an unrepresentative rate
        internal const val MAX_RATE_WINDOW_MS = 2 * PUSH_INTERVAL_MS

        private const val VPN_IFACE_CACHE_TTL_MS = 30_000L

        private const val NO_LIVE_RATE = -1L

        internal const val MIN_LIVE_WAKE_INTERVAL_MS = 1_000L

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

        /**
         * Clamped 1x physical network deltas of one sampling window:
         * - Clamps to zero if boot counters reset.
         * - Subtracts the VPN `tun` / UID duplicate delta when the primary
         *   deduction source matches and both directions are non-decreasing;
         *   on source transitions or tunnel recreation resets, falls back to the
         *   monotonic process UID delta so single transition ticks are not
         *   double-counted.
         */
        internal fun computeDeltas(current: TxRxSample, baseline: TxRxSample): Pair<Long, Long> {
            if (current.tx < baseline.tx || current.rx < baseline.rx) {
                return Pair(0L, 0L)
            }
            val rawTx = current.tx - baseline.tx
            val rawRx = current.rx - baseline.rx
            val sameDeduct =
                current.deductKey.isNotEmpty() && current.deductKey == baseline.deductKey
            val canUsePrimary =
                sameDeduct &&
                    baseline.deductTx >= 0L &&
                    current.deductTx >= baseline.deductTx &&
                    baseline.deductRx >= 0L &&
                    current.deductRx >= baseline.deductRx
            val (dedTx, dedRx) =
                if (canUsePrimary) {
                    Pair(current.deductTx - baseline.deductTx, current.deductRx - baseline.deductRx)
                } else {
                    val canUseFallbackUid =
                        baseline.fallbackUidTx >= 0L &&
                            current.fallbackUidTx >= baseline.fallbackUidTx &&
                            baseline.fallbackUidRx >= 0L &&
                            current.fallbackUidRx >= baseline.fallbackUidRx
                    if (canUseFallbackUid) {
                        Pair(
                            current.fallbackUidTx - baseline.fallbackUidTx,
                            current.fallbackUidRx - baseline.fallbackUidRx
                        )
                    } else {
                        Pair(0L, 0L)
                    }
                }
            return Pair(
                max(0L, rawTx - dedTx),
                max(0L, rawRx - dedRx)
            )
        }

        internal fun isLikelyStaleVpnInterface(
            current: TxRxSample,
            baseline: TxRxSample
        ): Boolean {
            if (!current.deductKey.startsWith(TxRxSample.IFACE_DEDUCT_PREFIX)) return false
            if (current.deductKey != baseline.deductKey) return false
            val totalAdvanced = current.tx > baseline.tx || current.rx > baseline.rx
            if (!totalAdvanced) return false
            val ifaceFrozen =
                current.deductTx == baseline.deductTx && current.deductRx == baseline.deductRx
            if (!ifaceFrozen) return false
            val uidTxAdvanced =
                baseline.fallbackUidTx >= 0L && current.fallbackUidTx > baseline.fallbackUidTx
            val uidRxAdvanced =
                baseline.fallbackUidRx >= 0L && current.fallbackUidRx > baseline.fallbackUidRx
            return uidTxAdvanced || uidRxAdvanced
        }

        internal class VpnInterfaceCache(
            private val sdkIntProvider: () -> Int,
            private val clockMs: () -> Long,
            private val resolveInterface: () -> String?
        ) {
            constructor(context: Context) : this(
                sdkIntProvider = { Build.VERSION.SDK_INT },
                clockMs = { SystemClock.elapsedRealtime() },
                resolveInterface = { resolveActiveVpnInterface(context.applicationContext) }
            )

            private val lock = ReentrantLock()
            private val generation = AtomicLong(0L)
            private var cachedIface: String? = null
            private var cachedAtMs = 0L

            fun invalidate() {
                lock.withLock {
                    generation.incrementAndGet()
                    cachedIface = null
                    cachedAtMs = 0L
                }
            }

            fun get(forceRefresh: Boolean): String? {
                if (sdkIntProvider() < Build.VERSION_CODES.S) return null
                val genBefore: Long
                lock.withLock {
                    val now = clockMs()
                    val current = cachedIface
                    if (!forceRefresh && current != null && now - cachedAtMs < VPN_IFACE_CACHE_TTL_MS) {
                        return current
                    }
                    genBefore = generation.get()
                }

                val resolved =
                    try {
                        resolveInterface()?.takeIf { it.isNotBlank() }
                    } catch (_: Exception) {
                        null
                    }

                lock.withLock {
                    if (generation.get() == genBefore) {
                        cachedIface = resolved
                        cachedAtMs = clockMs()
                    }
                }
                return resolved
            }
        }

        private fun resolveActiveVpnInterface(appContext: Context): String? {
            val cm =
                appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as? ConnectivityManager ?: return null
            fun vpnIfaceOrNull(net: android.net.Network?): String? {
                if (net == null) return null
                val caps = cm.safeGetNetworkCapabilities(net)
                return if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                    cm.safeGetLinkProperties(net)?.interfaceName?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
            return vpnIfaceOrNull(cm.safeActiveNetwork())
                ?: cm.safeAllNetworks().firstNotNullOfOrNull { vpnIfaceOrNull(it) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Daemons.make("trafficPulse"))
    private val lifecycleLock = ReentrantLock()
    private val mutex = Mutex()
    private val retentionCleanupMutex = Mutex()
    private var samplerJob: Job? = null
    @Volatile
    private var vpnInterfaceCache: VpnInterfaceCache? = null
    private val ifaceStatsDenied = AtomicBoolean(false)
    private val screenInteractive = AtomicBoolean(true)
    private val liveViewing = AtomicBoolean(false)
    private val latestTxBytesPerSec = AtomicLong(NO_LIVE_RATE)
    private val latestRxBytesPerSec = AtomicLong(NO_LIVE_RATE)
    private val _liveTick = MutableStateFlow(0L)
    val liveTick = _liveTick.asStateFlow()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private var lastRetentionCleanupMs = Long.MIN_VALUE

    private var currentBucketStart: Long = bucketFloor(clock.millis())

    private var windowSamples: Int = 0
    private var loaded: Boolean = false
    private val unflushedTxBytes = AtomicLong(0L)
    private val unflushedRxBytes = AtomicLong(0L)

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

    internal fun notificationSummary(): NotificationTrafficSummary? =
        notificationSummary(clock.millis())

    internal fun notificationSummary(nowMs: Long): NotificationTrafficSummary? {
        return _pulse.value.notificationSummary(
            nowMs = nowMs,
            unflushedTxBytes = unflushedTxBytes.get(),
            unflushedRxBytes = unflushedRxBytes.get()
        )
    }

    fun start(context: Context? = null, screenInteractive: Boolean = true) {
        lifecycleLock.withLock {
            this.screenInteractive.set(screenInteractive)
            if (samplerJob?.isActive == true) {
                vpnInterfaceCache?.invalidate()
                return
            }
            val cache = context?.let { VpnInterfaceCache(it) }
            vpnInterfaceCache = cache
            val ifaceProvider: ((Boolean) -> String?)? = cache?.let { c -> { force -> c.get(force) } }
            samplerJob = scope.launch { sampleLoop(ifaceProvider) }
        }
        Logger.i(LOG_TAG_VPN, "$TAG sampler started")
    }

    /** Invalidates any cached VPN interface name after tunnel creation, rebuild, or teardown. */
    fun invalidateVpnInterface() {
        vpnInterfaceCache?.invalidate()
    }

    /**
     * Updates interactive screen state so sampling drops to [SCREEN_OFF_POLL_INTERVAL_MS]
     * when the display turns off and immediately wakes back to [PUSH_INTERVAL_MS] on unlock.
     */
    fun setScreenInteractive(interactive: Boolean) {
        val previous = screenInteractive.getAndSet(interactive)
        if (!previous && interactive) {
            val active = lifecycleLock.withLock { samplerJob?.isActive == true }
            if (active) wakeSignal.trySend(Unit)
        }
    }

    /**
     * Updates whether the user is actively viewing the live traffic spline chart.
     * While active (and the screen is interactive), sampling stays at [PUSH_INTERVAL_MS]
     * instead of backing off, and transitioning to active wakes any backed-off sleep.
     */
    fun setLiveViewing(active: Boolean) {
        val previous = liveViewing.getAndSet(active)
        if (!previous && active) {
            val jobActive = lifecycleLock.withLock { samplerJob?.isActive == true }
            if (jobActive) wakeSignal.trySend(Unit)
        }
    }

    internal fun computePollIntervalMs(
        consecutiveZeroCycles: Int,
        isScreenInteractive: Boolean = screenInteractive.get(),
        isLiveViewing: Boolean = liveViewing.get()
    ): Long {
        if (!isScreenInteractive) return SCREEN_OFF_POLL_INTERVAL_MS
        if (isLiveViewing) return PUSH_INTERVAL_MS
        return when {
            consecutiveZeroCycles >= 12 -> IDLE_POLL_INTERVAL_LONG_MS
            consecutiveZeroCycles >= 4 -> IDLE_POLL_INTERVAL_MEDIUM_MS
            else -> PUSH_INTERVAL_MS
        }
    }

    /**
     * Stops the sampler and snapshots the current estimates so the in-flight
     * partial bucket keeps its percentiles. Read-only: the estimator is not
     * reset, so a restart within the same bucket continues the same window.
     */
    suspend fun stopWithFinalDrain() {
        val job = lifecycleLock.withLock {
            val current = samplerJob
            samplerJob = null
            vpnInterfaceCache = null
            current
        }
        latestTxBytesPerSec.set(NO_LIVE_RATE)
        latestRxBytesPerSec.set(NO_LIVE_RATE)
        withTimeoutOrNull(STOP_DRAIN_TIMEOUT_MS.milliseconds) {
            job?.cancelAndJoin()
            finalizeCurrentBucket(quantiles.all())
        }
        Logger.i(LOG_TAG_VPN, "$TAG sampler stopped")
    }

    /** Non-blocking cancellation safety net for service teardown when stop drain did not run. */
    fun stopNow() {
        val job = lifecycleLock.withLock {
            val current = samplerJob
            samplerJob = null
            vpnInterfaceCache = null
            current
        }
        latestTxBytesPerSec.set(NO_LIVE_RATE)
        latestRxBytesPerSec.set(NO_LIVE_RATE)
        if (job != null) {
            job.cancel()
            Logger.i(LOG_TAG_VPN, "$TAG sampler cancelled")
        }
    }

    internal fun readSample(
        counters: TrafficCounters,
        vpnInterfaceProvider: ((Boolean) -> String?)?,
        previous: TxRxSample?
    ): TxRxSample? {
        val curr =
            TxRxSample.read(
                counters = counters,
                vpnInterfaceProvider = vpnInterfaceProvider,
                forceRefreshIface = false,
                ifaceStatsDenied = ifaceStatsDenied
            ) ?: return null

        if (previous != null &&
            vpnInterfaceProvider != null &&
            isLikelyStaleVpnInterface(curr, previous)
        ) {
            return TxRxSample.read(
                counters = counters,
                vpnInterfaceProvider = vpnInterfaceProvider,
                forceRefreshIface = true,
                ifaceStatsDenied = ifaceStatsDenied
            ) ?: curr
        }
        return curr
    }

    private suspend fun sampleLoop(vpnInterfaceProvider: ((Boolean) -> String?)?) {
        while (wakeSignal.tryReceive().isSuccess) {
            // drain any stale wake signal from an earlier session
        }
        var restored = restoreFromDatabase()
        if (!restored) {
            val backoffsMs = longArrayOf(1_000L, 2_000L, 4_000L)
            for (waitMs in backoffsMs) {
                kotlinx.coroutines.delay(waitMs.milliseconds)
                restored = restoreFromDatabase()
                if (restored) break
            }
        }
        if (!restored) {
            Logger.w(LOG_TAG_VPN, "$TAG continuing with in-memory sampling after DB restore failure")
            mutex.withLock {
                if (!loaded) {
                    currentBucketStart = bucketFloor(clock.millis())
                    windowSamples = 0
                    loaded = true
                    publishLocked()
                }
            }
        }
        resetStaleWindow()
        var baseline: TxRxSample? =
            try {
                readSample(SystemTrafficCounters, vpnInterfaceProvider, null)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_VPN, "$TAG initial baseline read failed: ${e.message}", e)
                null
            }
        if (baseline != null) {
            advanceTo(bucketFloor(clock.millis()))
        }
        var consecutiveZeroCycles = 0
        while (true) {
            val pollIntervalMs = computePollIntervalMs(consecutiveZeroCycles)
            val wokenEarly = withTimeoutOrNull(pollIntervalMs.milliseconds) {
                wakeSignal.receive()
            } != null
            if (wokenEarly) {
                consecutiveZeroCycles = 0
                val currentBaseline = baseline
                if (currentBaseline != null) {
                    val sinceBaseline = SystemTrafficCounters.elapsedRealtime() - currentBaseline.at
                    if (sinceBaseline in 0 until MIN_LIVE_WAKE_INTERVAL_MS) {
                        kotlinx.coroutines.delay((MIN_LIVE_WAKE_INTERVAL_MS - sinceBaseline).milliseconds)
                    }
                }
            }

            try {
                val curr = readSample(SystemTrafficCounters, vpnInterfaceProvider, baseline)
                if (curr == null) {
                    Logger.w(LOG_TAG_VPN, "$TAG traffic stats unavailable; keeping baseline")
                    continue
                }
                val previous = baseline
                if (previous == null) {
                    // first tick after start only anchors the baseline
                    baseline = curr
                    advanceTo(bucketFloor(clock.millis()))
                    continue
                }

                baseline = curr
                val (deltaTx, deltaRx) = processSample(curr, previous, pollIntervalMs)
                if (deltaTx == 0L && deltaRx == 0L) {
                    consecutiveZeroCycles++
                } else {
                    consecutiveZeroCycles = 0
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(LOG_TAG_VPN, "$TAG sample tick failed: ${e.message}", e)
            }
        }
    }

    /**
     * Applies one sampling tick. An on-time tick adds its rates to the
     * estimator and accumulates its bytes in memory for the current bucket;
     * persistence and emission wait until the 10-minute boundary reset (or
     * [stopWithFinalDrain]). A late tick (deep sleep, stall) spreads its bytes
     * across the buckets the gap overlaps without a rate sample.
     */
    internal suspend fun processSample(
        current: TxRxSample,
        baseline: TxRxSample,
        expectedIntervalMs: Long = PUSH_INTERVAL_MS
    ): Pair<Long, Long> {
        val elapsedMs = current.at - baseline.at
        val deltas = computeDeltas(current, baseline)
        val (deltaTx, deltaRx) = deltas
        val nowMs = clock.millis()
        cleanupRetentionIfDue(nowMs)
        val maxRateWindowMs =
            maxOf(MAX_RATE_WINDOW_MS, expectedIntervalMs.coerceAtLeast(PUSH_INTERVAL_MS) * 2L)
        val onTime = elapsedMs in 1..maxRateWindowMs

        if (elapsedMs > maxRateWindowMs) {
            latestTxBytesPerSec.set(NO_LIVE_RATE)
            latestRxBytesPerSec.set(NO_LIVE_RATE)
            attributeGap(deltaTx, deltaRx, nowMs - elapsedMs, nowMs)
            if (liveViewing.get()) {
                _liveTick.update { it + 1L }
            }
            Logger.d(
                LOG_TAG_VPN,
                "$TAG gap tx=$deltaTx rx=$deltaRx ms=$elapsedMs spread, no rate sample"
            )
            return deltas
        }

        advanceTo(bucketFloor(nowMs))
        ensureFreshEstimator()
        if (onTime) {
            val txRate = deltaTx * 1000L / elapsedMs
            val rxRate = deltaRx * 1000L / elapsedMs
            latestTxBytesPerSec.set(txRate)
            latestRxBytesPerSec.set(rxRate)
            quantiles.add(txRate, rxRate)
            recordSample(deltaTx, deltaRx)
            Logger.d(
                LOG_TAG_VPN,
                "$TAG tick tx=$deltaTx rx=$deltaRx ms=$elapsedMs rate=$txRate/$rxRate"
            )
        } else {
            Logger.d(LOG_TAG_VPN, "$TAG tick skipped ms=$elapsedMs tx=$deltaTx rx=$deltaRx")
        }
        if (liveViewing.get()) {
            _liveTick.update { it + 1L }
        }
        return deltas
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

    /**
     * Applies one sampling window at [nowMs]: crosses the 10-minute
     * boundary if needed (persisting the ended bucket on reset), then
     * records the new sample in memory. Internal so tests can drive ticks
     * deterministically without the real-time loop.
     */
    internal suspend fun onSample(deltaTx: Long, deltaRx: Long, nowMs: Long = clock.millis()) {
        if (!restoreFromDatabase()) return
        advanceTo(bucketFloor(nowMs))
        ensureFreshEstimator()
        quantiles.add(max(0L, deltaTx), max(0L, deltaRx))
        recordSample(deltaTx, deltaRx)
    }

    /**
     * Slides the window to the bucket containing [target]: takes the final
     * snapshot with the estimator reset, assigns it to the bucket that just
     * ended, freezes that row, then slides the ring. A window without rate
     * samples leaves the ended bucket's percentiles untouched.
     */
    private suspend fun advanceTo(target: Long) {
        var rowToPersist: TrafficStatsBucket? = null
        var pctForLog: TrafficPercentiles? = null
        var advanced = false
        mutex.withLock {
            if (target <= currentBucketStart) return@withLock
            val snapshot = quantiles.reset()
            val pct =
                snapshot?.takeIf {
                    windowSamples > 0 && belongsToBucket(it, currentBucketStart)
                }
            windowSamples = 0
            val deltaBuckets =
                ((target - currentBucketStart) / BUCKET_MS)
                    .coerceAtMost(TOTAL_SLOTS.toLong())
                    .toInt()
            // the snapshot belongs to the bucket that just ended
            applyPercentilesLocked(TOTAL_SLOTS - 1, pct)
            rowToPersist = buildSlotRowLocked(TOTAL_SLOTS - 1)
            slideLocked(deltaBuckets)
            currentBucketStart = target
            loaded = true
            publishLocked()
            pctForLog = pct
            advanced = true
        }
        if (!advanced) return
        rowToPersist?.let { trafficStatsRepository.upsert(it) }
        Logger.d(
            LOG_TAG_VPN,
            "$TAG boundary bucket=$target txP50=${pctForLog?.txP50} rxP50=${pctForLog?.rxP50}"
        )
    }

    // splits a late tick's bytes over the buckets the gap overlaps; clamps
    // large wall-clock jumps to TOTAL_SLOTS so work stays O(TOTAL_SLOTS)
    private suspend fun attributeGap(deltaTx: Long, deltaRx: Long, startMs: Long, nowMs: Long) {
        val pendingPersist = ArrayList<TrafficStatsBucket>()
        mutex.withLock {
            val elapsed = (nowMs - startMs).coerceAtLeast(1L)
            val target = bucketFloor(nowMs)
            val firstVisibleBucket = target - (TOTAL_SLOTS - 1) * BUCKET_MS
            var crossedBoundary = false
            var crossedBuckets = 0

            if (target > currentBucketStart && firstVisibleBucket > currentBucketStart) {
                crossedBoundary = true
                val snapshot = quantiles.reset()
                val pct = snapshot?.takeIf {
                    windowSamples > 0 && belongsToBucket(it, currentBucketStart)
                }
                applyPercentilesLocked(TOTAL_SLOTS - 1, pct)
                windowSamples = 0
                buildSlotRowLocked(TOTAL_SLOTS - 1)?.let { pendingPersist.add(it) }
                val skipBuckets =
                    ((firstVisibleBucket - currentBucketStart) / BUCKET_MS)
                        .coerceAtMost(TOTAL_SLOTS.toLong())
                        .toInt()
                crossedBuckets += skipBuckets
                slideLocked(skipBuckets)
                currentBucketStart = firstVisibleBucket
            }

            var bucket = maxOf(bucketFloor(startMs), currentBucketStart)
            val last = TOTAL_SLOTS - 1
            while (bucket <= target) {
                if (bucket > currentBucketStart) {
                    if (!crossedBoundary) {
                        crossedBoundary = true
                        val snapshot = quantiles.reset()
                        val pct =
                            snapshot?.takeIf {
                                windowSamples > 0 && belongsToBucket(it, currentBucketStart)
                            }
                        applyPercentilesLocked(last, pct)
                        windowSamples = 0
                    }
                    crossedBuckets++
                    buildSlotRowLocked(last)?.let { pendingPersist.add(it) }
                    slideLocked(1)
                    currentBucketStart = bucket
                }
                val overlap = (minOf(nowMs, bucket + BUCKET_MS) - maxOf(startMs, bucket)).coerceAtLeast(0L)
                val addTx = max(0L, deltaTx * overlap / elapsed)
                val addRx = max(0L, deltaRx * overlap / elapsed)
                txBytes[last] += addTx
                rxBytes[last] += addRx
                if (!crossedBoundary) {
                    unflushedTxBytes.addAndGet(addTx)
                    unflushedRxBytes.addAndGet(addRx)
                }
                bucket += BUCKET_MS
            }
            if (crossedBuckets > 1) {
                // re-anchor Go's window timestamp to [target] if multiple buckets elapsed
                quantiles.reset()
            }
            if (crossedBoundary) {
                loaded = true
                publishLocked()
            }
        }
        if (pendingPersist.isNotEmpty()) {
            trafficStatsRepository.upsertAll(pendingPersist)
        }
    }

    private suspend fun recordSample(deltaTx: Long, deltaRx: Long) {
        mutex.withLock {
            val safeTx = max(0L, deltaTx)
            val safeRx = max(0L, deltaRx)
            windowSamples++
            txBytes[TOTAL_SLOTS - 1] += safeTx
            rxBytes[TOTAL_SLOTS - 1] += safeRx
            sampleCounts[TOTAL_SLOTS - 1] += 1
            unflushedTxBytes.addAndGet(safeTx)
            unflushedRxBytes.addAndGet(safeRx)
        }
    }

    /** Test hook: publishes the current ring state immediately. */
    internal suspend fun flushSnapshot() {
        mutex.withLock {
            publishLocked()
        }
    }

    // stop-time drain: persists rate percentiles and/or gap-only bytes in the partial bucket
    private suspend fun finalizeCurrentBucket(pct: TrafficPercentiles?) {
        var rowToPersist: TrafficStatsBucket? = null
        mutex.withLock {
            val last = TOTAL_SLOTS - 1
            val applicablePct = pct?.takeIf { windowSamples > 0 && belongsToBucket(it, currentBucketStart) }
            val hasBytes = txBytes[last] > 0L || rxBytes[last] > 0L
            if (applicablePct == null && !hasBytes) return@withLock
            applyPercentilesLocked(last, applicablePct)
            rowToPersist = buildSlotRowLocked(last)
            publishLocked()
        }
        rowToPersist?.let { trafficStatsRepository.upsert(it) }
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
    private fun buildSlotRowLocked(index: Int): TrafficStatsBucket? {
        if (sampleCounts[index] <= 0 && txBytes[index] <= 0L && rxBytes[index] <= 0L) return null
        return TrafficStatsBucket(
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
        withContext(ioDispatcher) {
            if (!restoreFromDatabase()) return@withContext
            advanceTo(bucketFloor(clock.millis()))
        }
    }

    /**
     * Returns an immutable 24h snapshot with the current in-flight 10-minute
     * bucket overlaid with live percentiles from Go [TrafficQuantiles.all]
     * (read-only: does not reset Go, write to Room, or emit on [pulse]).
     */
    suspend fun liveSnapshot(): TrafficPulseState = withContext(ioDispatcher) {
        if (!restoreFromDatabase()) return@withContext _pulse.value
        advanceTo(bucketFloor(clock.millis()))
        val hasLiveSamples = mutex.withLock { windowSamples > 0 }
        val livePct = if (hasLiveSamples) quantiles.all() else null
        mutex.withLock {
            val applicablePct =
                livePct?.takeIf {
                    windowSamples > 0 && belongsToBucket(it, currentBucketStart)
                }
            TrafficPulseState(
                windowEndMs = currentBucketStart + BUCKET_MS,
                slots = buildSlotsLocked(applicablePct),
                liveTxBytesPerSec = latestTxBytesPerSec.get().takeIf { it >= 0L },
                liveRxBytesPerSec = latestRxBytesPerSec.get().takeIf { it >= 0L }
            )
        }
    }

    // caller holds [mutex]
    private fun buildSlotsLocked(liveLastPct: TrafficPercentiles? = null): List<TrafficPulseSlot> {
        val last = TOTAL_SLOTS - 1
        return List(TOTAL_SLOTS) { i ->
            val pct = if (i == last) liveLastPct else null
            TrafficPulseSlot(
                startMs = slotStart(currentBucketStart, i),
                txBytes = txBytes[i],
                rxBytes = rxBytes[i],
                txP25 = pct?.txP25 ?: txP25[i],
                txP50 = pct?.txP50 ?: txP50[i],
                txP75 = pct?.txP75 ?: txP75[i],
                txP99 = pct?.txP99 ?: txP99[i],
                rxP25 = pct?.rxP25 ?: rxP25[i],
                rxP50 = pct?.rxP50 ?: rxP50[i],
                rxP75 = pct?.rxP75 ?: rxP75[i],
                rxP99 = pct?.rxP99 ?: rxP99[i],
                sampleCount = sampleCounts[i]
            )
        }
    }

    // caller holds [mutex]
    private fun publishLocked() {
        val slots = buildSlotsLocked()
        unflushedTxBytes.set(0L)
        unflushedRxBytes.set(0L)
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
