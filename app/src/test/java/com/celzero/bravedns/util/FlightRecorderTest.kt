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
package com.celzero.bravedns.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import com.celzero.bravedns.net.doh.Transaction
import com.celzero.bravedns.service.BraveVPNService
import com.celzero.bravedns.service.ConnectionMonitor
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.shadows.ShadowDNSSummary
import com.celzero.bravedns.shadows.ShadowGoSeq
import com.celzero.bravedns.tunnel.TunDnsManager
import com.celzero.bravedns.util.FlightRecorder.TriggerReason
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.DNSSummary
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [30],
    shadows = [ShadowBackend::class, ShadowDNSSummary::class, ShadowGoSeq::class]
)
class FlightRecorderTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("flightrec_test_").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun newEngine(
        scope: TestScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        enabled: () -> Boolean = { true },
        clockMs: () -> Long,
        readLogsGranted: () -> Boolean = { false },
        maxTotalBytes: Long = FlightRecorder.DEFAULT_MAX_TOTAL_BYTES,
        defaultCooldownMs: Long = FlightRecorder.DEFAULT_COOLDOWN_MS,
        logcatRunner: (File, Boolean) -> Boolean = { out, _ ->
            out.writeText("sample logcat line\n")
            true
        },
        metaProvider: () -> Map<String, String> = { mapOf("test" to "true") },
        autoEnabled: () -> Boolean = { true },
        monotonicClockMs: () -> Long = clockMs,
        shareCacheDirProvider: () -> File? = { null }
    ): FlightRecorderEngine {
        return FlightRecorderEngine(
            enabled = enabled,
            clockMs = clockMs,
            dirProvider = { tempDir },
            readLogsGranted = readLogsGranted,
            logcatRunner = logcatRunner,
            maxTotalBytes = maxTotalBytes,
            defaultCooldownMs = defaultCooldownMs,
            metaProvider = metaProvider,
            scope = scope,
            ioDispatcher = dispatcher,
            autoEnabled = autoEnabled,
            monotonicClockMs = monotonicClockMs,
            shareCacheDirProvider = shareCacheDirProvider
        )
    }

    @Test
    fun `disabled flag is a strict no-op`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var runnerCalls = 0
        val engine =
            newEngine(
                scope = this,
                dispatcher = dispatcher,
                enabled = { false },
                clockMs = { 1_000L },
                logcatRunner = { out, _ ->
                    runnerCalls++
                    out.writeText("should not run")
                    true
                }
            )

        engine.snapshot(TriggerReason.NET_CHANGE, delayMs = 0L, detail = "disabled")
        assertNull(engine.snapshotNow(TriggerReason.MANUAL, detail = "disabled"))
        repeat(20) {
            engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 1, windowMs = 10_000L)
        }
        advanceUntilIdle()

        assertEquals(0, runnerCalls)
        assertTrue(tempDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `per-reason cooldown enforced and MANUAL bypasses cooldown`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var now = 1_000_000L
        var runnerCalls = 0
        val engine =
            newEngine(
                scope = this,
                dispatcher = dispatcher,
                clockMs = { now },
                logcatRunner = { out, _ ->
                    runnerCalls++
                    out.writeText("run $runnerCalls\n")
                    true
                }
            )

        // First DATA_STALL runs immediately.
        engine.snapshot(TriggerReason.DATA_STALL, delayMs = 0L, detail = "first")
        advanceUntilIdle()
        assertEquals(1, runnerCalls)

        // Within 5 min cooldown: ignored.
        now += 60_000L
        engine.snapshot(TriggerReason.DATA_STALL, delayMs = 0L, detail = "cooled")
        advanceUntilIdle()
        assertEquals(1, runnerCalls)

        // Different reason runs immediately (independent per-reason cooldown).
        engine.snapshot(TriggerReason.VPN_RESTART, delayMs = 0L, detail = "other")
        advanceUntilIdle()
        assertEquals(2, runnerCalls)

        // MANUAL always bypasses cooldown even back-to-back at the same timestamp.
        val m1 = engine.snapshotNow(TriggerReason.MANUAL, detail = "m1")
        val m2 = engine.snapshotNow(TriggerReason.MANUAL, detail = "m2")
        assertNotNull(m1)
        assertNotNull(m2)
        assertEquals(4, runnerCalls)

        // After cooldown elapses, DATA_STALL fires again.
        now += FlightRecorder.DEFAULT_COOLDOWN_MS
        engine.snapshot(TriggerReason.DATA_STALL, delayMs = 0L, detail = "after")
        advanceUntilIdle()
        assertEquals(5, runnerCalls)
    }

    @Test
    fun `delayed captures coalesce for the same trigger reason`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var now = 10_000L
        var runnerCalls = 0
        val engine =
            newEngine(
                scope = this,
                dispatcher = dispatcher,
                clockMs = { now },
                logcatRunner = { out, _ ->
                    runnerCalls++
                    out.writeText("delayed $runnerCalls\n")
                    true
                }
            )

        engine.snapshot(TriggerReason.NET_CHANGE, delayMs = 25_000L, detail = "first")
        now += 5_000L
        engine.snapshot(TriggerReason.NET_CHANGE, delayMs = 25_000L, detail = "dup1")
        engine.snapshot(TriggerReason.NET_CHANGE, delayMs = 25_000L, detail = "dup2")

        advanceTimeBy(24_999L)
        runCurrent()
        assertEquals(0, runnerCalls)

        advanceTimeBy(1L)
        now += 20_000L
        advanceUntilIdle()
        assertEquals(1, runnerCalls)
    }

    @Test
    fun `recordBurst triggers at threshold and resets on sliding window expiry`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var now = 1_000L
        var runnerCalls = 0
        val engine =
            newEngine(
                scope = this,
                dispatcher = dispatcher,
                clockMs = { now },
                defaultCooldownMs = 1_000L,
                logcatRunner = { out, _ ->
                    runnerCalls++
                    out.writeText("burst $runnerCalls\n")
                    true
                }
            )

        // 2 events inside window (threshold 3) -> no trigger.
        engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
        now += 1_000L
        engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
        advanceUntilIdle()
        assertEquals(0, runnerCalls)

        // Advance past window expiry -> count resets to 1, still no trigger.
        now += 6_000L
        engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
        advanceUntilIdle()
        assertEquals(0, runnerCalls)

        // 2 more events inside the new window -> hits threshold 3 -> triggers once.
        now += 1_000L
        engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
        now += 1_000L
        engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
        advanceUntilIdle()
        assertEquals(1, runnerCalls)
    }

    @Test
    fun `recordBurst uses a true sliding window and resets on backward clock jump`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var now = 1_000L
        var runnerCalls = 0
        val engine =
            newEngine(
                scope = this,
                dispatcher = dispatcher,
                clockMs = { now },
                defaultCooldownMs = 1_000L,
                logcatRunner = { out, _ ->
                    runnerCalls++
                    out.writeText("sliding $runnerCalls\n")
                    true
                }
            )

        // Event 1 at t=1000, event 2 at t=5000.
        engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
        now = 5_000L
        engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
        // Event 3 at t=7000 prunes t=1000 but retains t=5000 -> size=2, no trigger yet.
        now = 7_000L
        engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
        advanceUntilIdle()
        assertEquals(0, runnerCalls)

        // Event 4 at t=9000 retains t=5000, t=7000, t=9000 (all within 5000ms) -> triggers once.
        now = 9_000L
        engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
        advanceUntilIdle()
        assertEquals(1, runnerCalls)

        // Backward clock jump clears prior events before counting the new one.
        now = 12_000L
        engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
        now = 13_000L
        engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
        now = 11_000L
        engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
        advanceUntilIdle()
        assertEquals(1, runnerCalls)
    }

    @Test
    fun `size-only pruning keeps many small zips, deletes oldest over cap, preserves newest and unrelated files`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var now = 1_700_000_000_000L

            val unrelated = File(tempDir, "keep_me.zip").apply { writeBytes(ByteArray(2048)) }

            val payload = "A".repeat(4096)
            val sampleEngine =
                newEngine(
                    scope = this,
                    dispatcher = dispatcher,
                    clockMs = { now },
                    maxTotalBytes = Long.MAX_VALUE,
                    logcatRunner = { out, _ ->
                        out.writeText(payload)
                        true
                    }
                )

            // Create 15 small zips with incompressible bytes to reliably exceed a tiny byte cap.
            val rng = java.util.Random(42L)
            val createdFiles = mutableListOf<File>()
            repeat(15) { idx ->
                val randomText =
                    buildString {
                        repeat(600) { append(('a' + rng.nextInt(26))) }
                    }
                val e =
                    newEngine(
                        scope = this,
                        dispatcher = dispatcher,
                        clockMs = { now + idx * 1_000L },
                        maxTotalBytes = Long.MAX_VALUE,
                        logcatRunner = { out, _ ->
                            out.writeText(randomText)
                            true
                        }
                    )
                val f = e.snapshotNow(TriggerReason.MANUAL, detail = "small_$idx")
                assertNotNull(f)
                f!!.setLastModified(1_000L + idx * 1_000L)
                createdFiles.add(f)
            }

            // Confirm no slot-count cap: all 15 remain under a generous maxTotalBytes.
            val allFlightRec =
                tempDir.listFiles { f -> f.name.startsWith("flightrec_") && f.name.endsWith(".zip") }
                    .orEmpty()
            assertEquals(15, allFlightRec.size)

            // Now trigger one more with a cap allowing only ~3 zips.
            val avgSize = createdFiles.map { it.length() }.average().toLong()
            val capBytes = avgSize * 3L
            val newestText =
                buildString {
                    repeat(600) { append(('A' + rng.nextInt(26))) }
                }
            val pruningEngine =
                newEngine(
                    scope = this,
                    dispatcher = dispatcher,
                    clockMs = { now + 60_000L },
                    maxTotalBytes = capBytes,
                    logcatRunner = { out, _ ->
                        out.writeText(newestText)
                        true
                    }
                )
            val newest = pruningEngine.snapshotNow(TriggerReason.MANUAL, detail = "newest")
            assertNotNull(newest)

            val remaining =
                tempDir.listFiles { f -> f.name.startsWith("flightrec_") && f.name.endsWith(".zip") }
                    .orEmpty()
            val remainingBytes = remaining.sumOf { it.length() }
            assertTrue("Expected total bytes ($remainingBytes) <= cap ($capBytes)", remainingBytes <= capBytes)
            assertTrue("Newest archive must always be kept", newest!!.exists())
            assertFalse("Oldest archive should have been pruned", createdFiles.first().exists())
            assertTrue("Unrelated file must never be deleted", unrelated.exists())
            assertNotNull(sampleEngine)
        }

    @Test
    fun `zip archive contains meta and logcat entries and leaves no tmp files`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine =
            newEngine(
                scope = this,
                dispatcher = dispatcher,
                clockMs = { 1_700_000_000_000L },
                readLogsGranted = { true },
                logcatRunner = { out, hasReadLogs ->
                    assertTrue(hasReadLogs)
                    out.writeText("I/Rethink: hello flight recorder\n")
                    true
                }
            )

        val zipFile = engine.snapshotNow(TriggerReason.MANUAL, detail = "integrity_check")
        assertNotNull(zipFile)
        assertTrue(zipFile!!.name.startsWith("flightrec_"))
        assertTrue(zipFile.name.endsWith("_manual.zip"))

        ZipFile(zipFile).use { zip ->
            val metaEntry = zip.getEntry("meta.txt")
            val logEntry = zip.getEntry("logcat.txt")
            assertNotNull(metaEntry)
            assertNotNull(logEntry)

            val meta = zip.getInputStream(metaEntry).bufferedReader().readText()
            val log = zip.getInputStream(logEntry).bufferedReader().readText()
            assertTrue(meta.contains("reason=manual"))
            assertTrue(meta.contains("detail=integrity_check"))
            assertTrue(meta.contains("readLogsGranted=true"))
            assertTrue(log.contains("hello flight recorder"))
        }

        val leftovers = tempDir.listFiles { f -> f.name.endsWith(".tmp") }.orEmpty()
        assertTrue("No .tmp files should remain: ${leftovers.map { it.name }}", leftovers.isEmpty())
        assertEquals(128L * 1024L * 1024L, FlightRecorder.DEFAULT_MAX_TOTAL_BYTES)
    }

    @Test
    fun `resolveShareableUri copies to cache share dir and prunes expired stale files on IllegalArgumentException`() {
        val context = mockk<Context>(relaxed = true)
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        every { context.cacheDir } returns cacheDir

        val shareDir = File(cacheDir, FlightRecorder.SHARE_CACHE_DIR_NAME).apply { mkdirs() }
        val expiredCopy =
            File(shareDir, "flightrec_old.zip").apply {
                writeText("stale")
                setLastModified(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(25))
            }

        val sourceFile = File(tempDir, "flightrec_20261225_120000_manual.zip").apply {
            writeText("fresh-archive-bytes")
        }
        val expectedUri = mockk<android.net.Uri>()
        val requestedFiles = mutableListOf<File>()

        val result =
            FlightRecorder.resolveShareableUri(context, sourceFile) { _, target ->
                requestedFiles.add(target)
                if (target == sourceFile) {
                    throw IllegalArgumentException("Failed to find configured root")
                }
                expectedUri
            }

        assertEquals(expectedUri, result)
        assertEquals(2, requestedFiles.size)
        val copiedFile = File(shareDir, sourceFile.name)
        assertEquals(copiedFile, requestedFiles[1])
        assertTrue(copiedFile.exists())
        assertEquals("fresh-archive-bytes", copiedFile.readText())
        assertFalse(expiredCopy.exists())
    }

    @Test
    fun `resolveShareableUri preserves Archive A cached copy when sharing Archive B`() {
        val context = mockk<Context>(relaxed = true)
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        every { context.cacheDir } returns cacheDir
        val shareDir = File(cacheDir, FlightRecorder.SHARE_CACHE_DIR_NAME)

        val archiveA =
            File(tempDir, "flightrec_20261225_120001_manual.zip").apply {
                writeText("archive-a-bytes")
            }
        val archiveB =
            File(tempDir, "flightrec_20261225_120002_manual.zip").apply {
                writeText("archive-b-bytes")
            }
        val uriA = mockk<android.net.Uri>()
        val uriB = mockk<android.net.Uri>()

        val resA =
            FlightRecorder.resolveShareableUri(context, archiveA) { _, target ->
                if (target == archiveA) throw IllegalArgumentException("unconfigured root")
                uriA
            }
        val resB =
            FlightRecorder.resolveShareableUri(context, archiveB) { _, target ->
                if (target == archiveB) throw IllegalArgumentException("unconfigured root")
                uriB
            }

        assertEquals(uriA, resA)
        assertEquals(uriB, resB)
        val copyA = File(shareDir, archiveA.name)
        val copyB = File(shareDir, archiveB.name)
        assertTrue("Archive A share copy must remain live", copyA.exists())
        assertTrue("Archive B share copy must exist", copyB.exists())
        assertEquals("archive-a-bytes", copyA.readText())
        assertEquals("archive-b-bytes", copyB.readText())
    }

    @Test
    fun `clearArchives and deleteArchiveAndShareCopy purge cached share copies`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val shareDir = File(cacheDir, FlightRecorder.SHARE_CACHE_DIR_NAME).apply { mkdirs() }

        val archive1 =
            File(tempDir, "flightrec_20261225_130001_manual.zip").apply { writeText("one") }
        val archive2 =
            File(tempDir, "flightrec_20261225_130002_manual.zip").apply { writeText("two") }
        val cached1 = File(shareDir, archive1.name).apply { writeText("one") }
        val cached1Tmp = File(shareDir, "${archive1.name}.tmp").apply { writeText("tmp") }
        val cached2 = File(shareDir, archive2.name).apply { writeText("two") }

        assertTrue(FlightRecorder.deleteArchiveAndShareCopy(archive1, shareDir))
        assertFalse(archive1.exists())
        assertFalse("Matching share copy must be purged", cached1.exists())
        assertFalse("Matching share .tmp must be purged", cached1Tmp.exists())
        assertTrue("Sibling archive must remain", archive2.exists())
        assertTrue("Sibling share copy must remain", cached2.exists())

        val engine =
            newEngine(
                scope = this,
                dispatcher = dispatcher,
                clockMs = { 1_700_000_000_000L },
                shareCacheDirProvider = { shareDir }
            )
        val deleted = engine.clearArchives()
        assertEquals(1, deleted)
        assertFalse(archive2.exists())
        assertFalse("clearArchives must purge share cache", cached2.exists())
    }

    @Test
    fun `copyToShareCache cleans tmp and preserves previous target when copy fails`() {
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val shareDir = File(cacheDir, FlightRecorder.SHARE_CACHE_DIR_NAME).apply { mkdirs() }

        val source =
            File(tempDir, "flightrec_20261225_140001_manual.zip").apply {
                writeText("new-content")
            }
        val existingTarget = File(shareDir, source.name).apply { writeText("old-good-content") }

        var failed = false
        try {
            FlightRecorder.copyToShareCache(
                source = source,
                shareDir = shareDir,
                fileCopier = { _, dst ->
                    dst.writeText("partial-")
                    throw IOException("disk full")
                }
            )
        } catch (_: IOException) {
            failed = true
        }

        assertTrue("Expected IOException to propagate", failed)
        assertTrue("Previous valid target must remain intact", existingTarget.exists())
        assertEquals("old-good-content", existingTarget.readText())
        val tmpLeftovers = shareDir.listFiles { f -> f.name.endsWith(".tmp") }.orEmpty()
        assertTrue("No .tmp files should remain: ${tmpLeftovers.map { it.name }}", tmpLeftovers.isEmpty())
    }

    @Test
    fun `copyToShareCache throws IOException when shareDir path is a regular file`() {
        val blockingFile = File(tempDir, "not_a_dir").apply { writeText("block") }
        val source =
            File(tempDir, "flightrec_20261225_140002_manual.zip").apply { writeText("bytes") }

        var threw = false
        try {
            FlightRecorder.copyToShareCache(source = source, shareDir = blockingFile)
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("Expected IOException when shareDir is not a directory", threw)
    }

    @Test
    fun `capture start prunes stale flightrec temp files`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val staleZipTmp = File(tempDir, "flightrec_20260101_000000_manual.zip.tmp")
        val staleRawTmp = File(tempDir, "flightrec_20260101_000000_manual.raw.tmp")
        staleZipTmp.writeText("orphan zip")
        staleRawTmp.writeText("orphan raw")

        val engine =
            newEngine(
                scope = this,
                dispatcher = dispatcher,
                clockMs = { 1_700_000_000_000L },
                logcatRunner = { out, _ ->
                    out.writeText("hello\n")
                    true
                }
            )
        val zipFile = engine.captureInternal(TriggerReason.MANUAL, detail = "prune_tmp")
        assertNotNull(zipFile)
        assertFalse(staleZipTmp.exists())
        assertFalse(staleRawTmp.exists())
    }

    @Test
    fun `buildLogcatCommand uses repeated -b flags and guards pid on API 23`() {
        val granted =
            FlightRecorder.buildLogcatCommand(hasReadLogs = true, pid = 12345, sdkInt = 30)
        assertEquals(
            listOf("logcat", "-d", "-v", "threadtime", "-b", "main", "-b", "system", "-b", "crash"),
            granted
        )

        val deniedApi24 =
            FlightRecorder.buildLogcatCommand(hasReadLogs = false, pid = 12345, sdkInt = 24)
        assertEquals(
            listOf(
                "logcat",
                "-d",
                "-v",
                "threadtime",
                "--pid=12345",
                "-b",
                "main",
                "-b",
                "system",
                "-b",
                "crash"
            ),
            deniedApi24
        )

        val deniedApi23 =
            FlightRecorder.buildLogcatCommand(hasReadLogs = false, pid = 12345, sdkInt = 23)
        assertEquals(
            listOf("logcat", "-d", "-v", "threadtime", "-b", "main", "-b", "system", "-b", "crash"),
            deniedApi23
        )
    }

    @Test
    fun `autoEnabled false suppresses auto captures cancels pending jobs and allows MANUAL`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var autoOn = true
            var runnerCalls = 0
            val engine =
                newEngine(
                    scope = this,
                    dispatcher = dispatcher,
                    clockMs = { 50_000L },
                    autoEnabled = { autoOn },
                    logcatRunner = { out, _ ->
                        runnerCalls++
                        out.writeText("run $runnerCalls\n")
                        true
                    }
                )

            // Queue a delayed automatic snapshot while auto capture is still enabled.
            engine.snapshot(TriggerReason.NET_CHANGE, delayMs = 10_000L, detail = "pending")
            runCurrent()

            // Turn auto capture off and cancel pending automatic jobs before the delay fires.
            autoOn = false
            engine.cancelPendingAutoCaptures()
            advanceTimeBy(15_000L)
            advanceUntilIdle()
            assertEquals(0, runnerCalls)

            // Immediate auto snapshot and burst trigger must also be suppressed.
            engine.snapshot(TriggerReason.DATA_STALL, delayMs = 0L, detail = "suppressed")
            engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 1, windowMs = 5_000L)
            assertNull(engine.snapshotNow(TriggerReason.PROXY_ERR, detail = "suppressed_now"))
            advanceUntilIdle()
            assertEquals(0, runnerCalls)

            // MANUAL snapshot must still capture when enabled() is true.
            val manual = engine.snapshotNow(TriggerReason.MANUAL, detail = "manual_ok")
            assertNotNull(manual)
            assertTrue(manual!!.exists())
            assertEquals(1, runnerCalls)
        }

    @Test
    fun `cancelPendingAutoCaptures cancels delayed capture waiting for captureMutex`() =
        runTest {
            val executor = Executors.newSingleThreadExecutor()
            try {
                val ioDispatcher = executor.asCoroutineDispatcher()
                val manualStarted = CountDownLatch(1)
                val releaseManual = CountDownLatch(1)
                val runnerCalls = AtomicInteger(0)
                var autoOn = true

                val engine =
                    newEngine(
                        scope = this,
                        dispatcher = ioDispatcher,
                        clockMs = { 50_000L },
                        autoEnabled = { autoOn },
                        logcatRunner = { out, _ ->
                            val call = runnerCalls.incrementAndGet()
                            if (call == 1) {
                                manualStarted.countDown()
                                releaseManual.await(5, TimeUnit.SECONDS)
                            }
                            out.writeText("run $call\n")
                            true
                        }
                    )

                // Hold captureMutex with an in-flight MANUAL capture.
                val manualDeferred =
                    async { engine.snapshotNow(TriggerReason.MANUAL, detail = "manual_holder") }
                runCurrent()
                assertTrue("MANUAL capture should have started", manualStarted.await(5, TimeUnit.SECONDS))

                // Schedule a delayed automatic capture and advance past its delay so it waits on captureMutex.
                engine.snapshot(TriggerReason.NET_CHANGE, delayMs = 1_000L, detail = "delayed_auto")
                advanceTimeBy(1_000L)
                runCurrent()

                // Disabling and re-enabling auto capture must still keep the cancelled delayed job dead.
                autoOn = false
                engine.cancelPendingAutoCaptures()
                autoOn = true

                releaseManual.countDown()
                assertNotNull(manualDeferred.await())
                advanceUntilIdle()

                assertEquals(1, runnerCalls.get())
            } finally {
                executor.shutdownNow()
            }
        }

    @Test
    fun `meta txt contains readLogsGranted exactly once`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine =
            newEngine(
                scope = this,
                dispatcher = dispatcher,
                clockMs = { 1_700_000_000_000L },
                readLogsGranted = { true },
                metaProvider = { FlightRecorder.buildDefaultMeta() }
            )

        assertFalse(FlightRecorder.buildDefaultMeta().containsKey("readLogsGranted"))

        val zipFile = engine.snapshotNow(TriggerReason.MANUAL, detail = "dedup_check")
        assertNotNull(zipFile)

        ZipFile(zipFile!!).use { zip ->
            val meta = zip.getInputStream(zip.getEntry("meta.txt")).bufferedReader().readText()
            val occurrences =
                meta.lineSequence().count { it.startsWith("readLogsGranted=") }
            assertEquals("Expected readLogsGranted= once in meta.txt:\n$meta", 1, occurrences)
        }
    }

    @Test
    fun `listArchives sorts newest first totalArchiveBytes sums and clearArchives removes only flightrec zips`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val engine =
                newEngine(
                    scope = this,
                    dispatcher = dispatcher,
                    clockMs = { 1_700_000_000_000L }
                )

            val unrelatedZip = File(tempDir, "other_keep.zip").apply { writeBytes(ByteArray(123)) }
            val unrelatedTxt = File(tempDir, "notes.txt").apply { writeText("keep me") }
            val oldest =
                File(tempDir, "flightrec_20260101_000001_net_change.zip").apply {
                    writeBytes(ByteArray(100))
                    setLastModified(1_000L)
                }
            val middle =
                File(tempDir, "flightrec_20260101_000002_data_stall.zip").apply {
                    writeBytes(ByteArray(250))
                    setLastModified(2_000L)
                }
            val newest =
                File(tempDir, "flightrec_20260101_000003_manual.zip").apply {
                    writeBytes(ByteArray(400))
                    setLastModified(3_000L)
                }

            val listed = engine.listArchives()
            assertEquals(listOf(newest, middle, oldest).map { it.name }, listed.map { it.name })
            assertEquals(750L, engine.totalArchiveBytes())
            assertEquals(tempDir, engine.getArchiveDir())

            val deleted = engine.clearArchives()
            assertEquals(3, deleted)
            assertTrue(engine.listArchives().isEmpty())
            assertEquals(0L, engine.totalArchiveBytes())
            assertTrue("Unrelated zip must remain", unrelatedZip.exists())
            assertTrue("Unrelated txt must remain", unrelatedTxt.exists())
        }

    @Test
    fun `resolveArchiveDir prefers externalMediaDirs and falls back to getExternalFilesDir`() {
        val mediaRoot = File(tempDir, "media").apply { mkdirs() }
        val filesRoot = File(tempDir, "files").apply { mkdirs() }

        val ctxWithMedia = mockk<Context>(relaxed = true)
        @Suppress("DEPRECATION")
        every { ctxWithMedia.externalMediaDirs } returns arrayOf(mediaRoot)
        every { ctxWithMedia.getExternalFilesDir(null) } returns filesRoot
        assertEquals(File(mediaRoot, FlightRecorder.DIR_NAME), FlightRecorder.resolveArchiveDir(ctxWithMedia))

        val ctxFallback = mockk<Context>(relaxed = true)
        @Suppress("DEPRECATION")
        every { ctxFallback.externalMediaDirs } returns emptyArray<File>()
        every { ctxFallback.getExternalFilesDir(null) } returns filesRoot
        assertEquals(File(filesRoot, FlightRecorder.DIR_NAME), FlightRecorder.resolveArchiveDir(ctxFallback))
    }

    @Test
    fun `cooldown and burst windows use monotonicClockMs independent of wall clock jumps`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var wallClock = 1_700_000_000_000L
            var monoClock = 10_000L
            var runnerCalls = 0
            val engine =
                newEngine(
                    scope = this,
                    dispatcher = dispatcher,
                    clockMs = { wallClock },
                    monotonicClockMs = { monoClock },
                    defaultCooldownMs = 60_000L,
                    logcatRunner = { out, _ ->
                        runnerCalls++
                        out.writeText("mono $runnerCalls\n")
                        true
                    }
                )

            // Initial capture records cooldown on monoClock=10_000.
            engine.snapshot(TriggerReason.DATA_STALL, delayMs = 0L, detail = "first")
            advanceUntilIdle()
            assertEquals(1, runnerCalls)

            // Huge forward and backward wall-clock jumps must not expire or extend cooldown.
            wallClock += 600_000L
            monoClock += 10_000L
            engine.snapshot(TriggerReason.DATA_STALL, delayMs = 0L, detail = "wall_fwd")
            advanceUntilIdle()
            assertEquals(1, runnerCalls)

            wallClock -= 1_200_000L
            monoClock += 10_000L
            engine.snapshot(TriggerReason.DATA_STALL, delayMs = 0L, detail = "wall_back")
            advanceUntilIdle()
            assertEquals(1, runnerCalls)

            // Advancing monotonic clock past cooldown allows the next capture even with wall clock behind.
            monoClock += 40_000L
            engine.snapshot(TriggerReason.DATA_STALL, delayMs = 0L, detail = "mono_elapsed")
            advanceUntilIdle()
            assertEquals(2, runnerCalls)

            // Burst window must also ignore wall-clock backward/forward jumps.
            engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
            wallClock += 500_000L
            monoClock += 1_000L
            engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
            wallClock -= 900_000L
            monoClock += 1_000L
            engine.recordBurst(TriggerReason.DNS_ERR_BURST, threshold = 3, windowMs = 5_000L)
            advanceUntilIdle()
            assertEquals(3, runnerCalls)

            // Confirm archive filenames still come from wall clock, not monotonic clock.
            val archives = engine.listArchives()
            assertEquals(3, archives.size)
            assertTrue(archives.any { it.name.startsWith("flightrec_2023") })
        }

    @Test
    fun `cooldown rolls back when logcatRunner returns false or capture is cancelled`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var now = 100_000L
            var shouldSucceed = false
            var throwCancellation = false
            var runnerCalls = 0
            val engine =
                newEngine(
                    scope = this,
                    dispatcher = dispatcher,
                    clockMs = { now },
                    defaultCooldownMs = 60_000L,
                    logcatRunner = { out, _ ->
                        runnerCalls++
                        if (throwCancellation) {
                            throw CancellationException("simulated cancel")
                        }
                        if (!shouldSucceed) {
                            false
                        } else {
                            out.writeText("ok $runnerCalls\n")
                            true
                        }
                    }
                )

            // snapshotNow failure must roll back cooldown so immediate retry succeeds.
            assertNull(engine.snapshotNow(TriggerReason.DATA_STALL, detail = "fail_now"))
            assertEquals(1, runnerCalls)

            // CancellationException must be rethrown and roll back cooldown.
            throwCancellation = true
            var caughtCancel = false
            try {
                engine.snapshotNow(TriggerReason.DATA_STALL, detail = "cancel_now")
            } catch (_: CancellationException) {
                caughtCancel = true
            }
            assertTrue("Expected CancellationException to be rethrown", caughtCancel)
            assertEquals(2, runnerCalls)

            // Immediate retry succeeds at the exact same timestamp because cooldown rolled back.
            throwCancellation = false
            shouldSucceed = true
            val recovered = engine.snapshotNow(TriggerReason.DATA_STALL, detail = "retry_ok")
            assertNotNull(recovered)
            assertEquals(3, runnerCalls)

            // Once a capture succeeds, cooldown is enforced normally.
            assertNull(engine.snapshotNow(TriggerReason.DATA_STALL, detail = "cooled"))
            assertEquals(3, runnerCalls)

            // Delayed snapshot failure must also roll back cooldown.
            shouldSucceed = false
            engine.snapshot(TriggerReason.VPN_RESTART, delayMs = 5_000L, detail = "delayed_fail")
            advanceTimeBy(5_000L)
            advanceUntilIdle()
            assertEquals(4, runnerCalls)

            shouldSucceed = true
            engine.snapshot(TriggerReason.VPN_RESTART, delayMs = 0L, detail = "delayed_retry_ok")
            advanceUntilIdle()
            assertEquals(5, runnerCalls)

            // Immediate snapshot failure must also roll back cooldown.
            shouldSucceed = false
            engine.snapshot(TriggerReason.PROXY_ERR, delayMs = 0L, detail = "imm_fail")
            advanceUntilIdle()
            assertEquals(6, runnerCalls)

            shouldSucceed = true
            engine.snapshot(TriggerReason.PROXY_ERR, delayMs = 0L, detail = "imm_retry_ok")
            advanceUntilIdle()
            assertEquals(7, runnerCalls)
        }

    @Test
    fun `DNS_ERR_BURST triggers only on real DNS failure statuses`() {
        assertEquals("dns_err_burst", TriggerReason.DNS_ERR_BURST.slug)

        val triggeringStatuses =
            listOf(
                Transaction.Status.SEND_FAIL,
                Transaction.Status.TRANSPORT_ERROR,
                Transaction.Status.NO_RESPONSE,
                Transaction.Status.BAD_RESPONSE,
                Transaction.Status.INTERNAL_ERROR
            )
        for (status in triggeringStatuses) {
            val summary = mockk<DNSSummary>(relaxed = true)
            every { summary.id } returns Backend.Preferred
            every { summary.status } returns status.id

            var captured: List<Any>? = null
            TunDnsManager.maybeRecordDnsErrorBurst(
                summary = summary,
                msSinceStartOrRestart = TunDnsManager.DNS_ERR_BURST_GRACE_MS
            ) { reason, threshold, windowMs, delayMs, detail ->
                captured = listOf(reason, threshold, windowMs, delayMs, detail)
            }

            assertEquals(
                listOf(
                    TriggerReason.DNS_ERR_BURST,
                    10,
                    30_000L,
                    0L,
                    "dns_err:${status.name}"
                ),
                captured
            )
        }

        // COMPLETE (including NXDOMAIN rCode=3), START, BAD_QUERY, and CLIENT_ERROR must not trigger.
        val ignoredCases =
            listOf(
                Triple(Backend.Preferred, Transaction.Status.COMPLETE.id, 0L),
                Triple(Backend.Preferred, Transaction.Status.COMPLETE.id, 3L),
                Triple(Backend.Preferred, Transaction.Status.START.id, 0L),
                Triple(Backend.Preferred, Transaction.Status.BAD_QUERY.id, 0L),
                Triple(Backend.Preferred, Transaction.Status.CLIENT_ERROR.id, 0L),
                Triple(Backend.BlockAll, Transaction.Status.SEND_FAIL.id, 0L),
                Triple(Backend.Block, Transaction.Status.TRANSPORT_ERROR.id, 0L)
            )
        for ((transportId, statusId, rCode) in ignoredCases) {
            val summary = mockk<DNSSummary>(relaxed = true)
            every { summary.id } returns transportId
            every { summary.status } returns statusId
            every { summary.rCode } returns rCode

            var called = false
            TunDnsManager.maybeRecordDnsErrorBurst(
                summary = summary,
                msSinceStartOrRestart = TunDnsManager.DNS_ERR_BURST_GRACE_MS
            ) { _, _, _, _, _ ->
                called = true
            }
            assertFalse("Expected ignored case ($transportId, $statusId, $rCode)", called)
        }
    }

    @Test
    fun `DNS_ERR_BURST enforces 15s startup and restart grace window`() {
        val summary = mockk<DNSSummary>(relaxed = true)
        every { summary.id } returns Backend.Preferred
        every { summary.status } returns Transaction.Status.TRANSPORT_ERROR.id

        var calls = 0
        TunDnsManager.maybeRecordDnsErrorBurst(summary, msSinceStartOrRestart = 0L) { _, _, _, _, _ -> calls++ }
        TunDnsManager.maybeRecordDnsErrorBurst(summary, msSinceStartOrRestart = 14_999L) { _, _, _, _, _ -> calls++ }
        assertEquals(0, calls)

        TunDnsManager.maybeRecordDnsErrorBurst(summary, msSinceStartOrRestart = 15_000L) { _, _, _, _, _ -> calls++ }
        assertEquals(1, calls)
    }

    @Test
    fun `VpnController markVpnRestarted resets grace timer without resetting uptimeMs`() {
        val service = mockk<BraveVPNService>(relaxed = true)
        every { service.hasTunnel() } returns true
        every { service.applicationContext } returns null

        try {
            VpnController.onVpnCreated(service)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
            assertTrue(VpnController.uptimeMs() >= 20_000L)
            assertTrue(VpnController.msSinceStartOrRestart() >= 20_000L)

            VpnController.markVpnRestarted()
            assertTrue(VpnController.uptimeMs() >= 20_000L)
            assertTrue(VpnController.msSinceStartOrRestart() < 1_000L)

            ShadowSystemClock.advanceBy(Duration.ofSeconds(15))
            assertTrue(VpnController.uptimeMs() >= 35_000L)
            assertTrue(VpnController.msSinceStartOrRestart() >= 15_000L)
        } finally {
            VpnController.onVpnDestroyed()
        }
    }
}
