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
package com.celzero.bravedns.scheduler

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.celzero.bravedns.database.ConsoleLog
import com.celzero.bravedns.database.ConsoleLogRepository
import com.celzero.bravedns.service.PersistentState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
class BugReportCollectorTest {

    private lateinit var appContext: Context
    private lateinit var persistentState: PersistentState
    private lateinit var consoleLogRepo: ConsoleLogRepository
    private var checkpointTs: Long = 0L

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        appContext.filesDir.deleteRecursively()
        appContext.filesDir.mkdirs()

        checkpointTs = 0L
        persistentState = mockk(relaxed = true)
        every { persistentState.lastAppExitInfoTimestamp } answers { checkpointTs }
        every { persistentState.lastAppExitInfoTimestamp = any() } answers {
            checkpointTs = firstArg()
        }

        consoleLogRepo = mockk(relaxed = true)
        coEvery { consoleLogRepo.getLogCount() } returns 0

        stopKoin()
        startKoin {
            modules(
                module {
                    single { persistentState }
                    single { consoleLogRepo }
                }
            )
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        unmockkAll()
        appContext.filesDir.deleteRecursively()
    }

    private fun contextWithActivityManager(am: ActivityManager?): Context =
        object : ContextWrapper(appContext) {
            override fun getApplicationContext(): Context = appContext

            override fun getSystemService(name: String): Any? {
                if (name == ACTIVITY_SERVICE) return am
                return super.getSystemService(name)
            }
        }

    private class FakeProcess(
        private val exitCode: Int = 0,
        private val initialOutput: ByteArray = ByteArray(0),
        private val sourceFile: File? = null,
        private val outputFile: File? = null,
        private val blockUntilDestroyed: Boolean = false,
        private val sleepMs: Long = 0L,
        private val onStart: (() -> Unit)? = null,
    ) : Process() {
        private val destroyedLatch = CountDownLatch(1)
        @Volatile
        var alive: Boolean = true
            private set
        @Volatile
        var destroyed: Boolean = false
            private set
        private val closedOutput = ByteArrayOutputStream()
        private val emptyInput = ByteArrayInputStream(ByteArray(0))

        init {
            if (outputFile != null) {
                if (initialOutput.isNotEmpty()) {
                    outputFile.appendBytes(initialOutput)
                }
                if (sourceFile != null) {
                    sourceFile.inputStream().use { input ->
                        outputFile.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
            onStart?.invoke()
            if (!blockUntilDestroyed && sleepMs <= 0L) {
                alive = false
                destroyedLatch.countDown()
            }
        }

        override fun getOutputStream(): OutputStream = closedOutput

        override fun getInputStream(): InputStream = emptyInput

        override fun getErrorStream(): InputStream = emptyInput

        override fun isAlive(): Boolean = alive

        override fun waitFor(): Int {
            if (!alive) return exitCode
            if (blockUntilDestroyed) {
                destroyedLatch.await()
            } else if (sleepMs > 0L && !destroyedLatch.await(sleepMs, TimeUnit.MILLISECONDS)) {
                alive = false
            }
            return exitCode
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (!alive) return true
            if (blockUntilDestroyed) {
                return destroyedLatch.await(timeout, unit)
            }
            val timeoutNs = unit.toNanos(timeout)
            val sleepNs = TimeUnit.MILLISECONDS.toNanos(sleepMs)
            val waitNs = minOf(timeoutNs, sleepNs)
            if (destroyedLatch.await(waitNs, TimeUnit.NANOSECONDS)) return true
            if (sleepNs > timeoutNs) return false
            alive = false
            return true
        }

        override fun exitValue(): Int {
            if (alive) throw IllegalThreadStateException("process has not exited")
            return exitCode
        }

        override fun destroy() {
            destroyed = true
            alive = false
            destroyedLatch.countDown()
        }

        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
    }

    private fun mockExitInfo(
        timestamp: Long,
        reason: Int = ApplicationExitInfo.REASON_CRASH,
        description: String = "exit-$timestamp",
        traceStream: (() -> InputStream?)? = null,
    ): ApplicationExitInfo {
        val info = mockk<ApplicationExitInfo>(relaxed = true)
        every { info.packageUid } returns 10123
        every { info.reason } returns reason
        every { info.description } returns description
        every { info.importance } returns ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        every { info.pss } returns 1024L
        every { info.rss } returns 2048L
        every { info.timestamp } returns timestamp
        every { info.traceInputStream } answers { traceStream?.invoke() }
        return info
    }

    @Test
    fun `buildLogcatCommand formats -v verb and modifiers as single comma-separated argument`() {
        assertEquals(
            listOf(
                "logcat",
                "-d",
                "-v",
                "threadtime,printable,uid,year,descriptive",
                "-b",
                "main,crash,events,system",
            ),
            BugReportCollector.buildLogcatCommand(),
        )
    }

    @Test
    @Config(sdk = [24])
    fun `doWork returns success immediately below Android O without creating report files`() =
        runBlocking {
            val worker = TestListenableWorkerBuilder<BugReportCollector>(appContext).build()
            val result = worker.doWork()

            assertEquals(ListenableWorker.Result.success(), result)
            val zipFile = File(BugReportZipper.getZipFileName(appContext.filesDir))
            assertFalse(zipFile.exists())
            assertFalse(File(appContext.filesDir, BugReportZipper.BUG_REPORT_DIR_NAME).exists())
        }

    @Test
    fun `doWork collects prefs console logs logcat and exit infos into zip and advances checkpoint`() =
        runBlocking {
            PreferenceManager.getDefaultSharedPreferences(appContext)
                .edit()
                .putString("test_pref_key", "test_pref_val")
                .commit()

            coEvery { consoleLogRepo.getLogCount() } returns 1
            coEvery { consoleLogRepo.getLogsChunked(any(), any(), any()) } returns
                listOf(ConsoleLog(id = 1, message = "hello-console-log", level = 3L, timestamp = 12345L))

            checkpointTs = 1500L
            val am = mockk<ActivityManager>()
            // Deliberately out of strict timestamp order to verify all entries > checkpoint are kept
            every { am.getHistoricalProcessExitReasons(null, 0, 0) } returns
                listOf(
                    mockExitInfo(timestamp = 3000L, description = "newest-crash"),
                    mockExitInfo(timestamp = 1000L, description = "already-recorded"),
                    mockExitInfo(timestamp = 2000L, description = "out-of-order-newer"),
                )

            val worker =
                TestListenableWorkerBuilder<BugReportCollector>(contextWithActivityManager(am))
                    .build()
            worker.logcatProcessStarter = { _, outputFile ->
                FakeProcess(
                    initialOutput = "logcat-sample-line\n".toByteArray(),
                    outputFile = outputFile,
                )
            }

            val result = worker.doWork()
            assertEquals(ListenableWorker.Result.success(), result)
            assertEquals(3000L, checkpointTs)
            assertFalse(File(appContext.filesDir, BugReportZipper.BUG_REPORT_DIR_NAME).exists())

            val zipFile = File(BugReportZipper.getZipFileName(appContext.filesDir))
            assertTrue(zipFile.exists())
            ZipFile(zipFile).use { zf ->
                val reportEntry = zf.getEntry("bugreport_0.txt")
                assertNotNull(reportEntry)
                val reportText = zf.getInputStream(reportEntry).bufferedReader().readText()
                assertTrue(reportText.contains("test_pref_key=test_pref_val"))
                assertTrue(reportText.contains("logcat-sample-line"))
                assertTrue(reportText.contains("newest-crash"))
                assertTrue(reportText.contains("out-of-order-newer"))
                assertFalse(reportText.contains("already-recorded"))

                val consoleEntry = zf.getEntry(BugReportZipper.CONSOLE_LOG_ENTRY_NAME)
                assertNotNull(consoleEntry)
                val consoleText = zf.getInputStream(consoleEntry).bufferedReader().readText()
                assertTrue(consoleText.contains("hello-console-log"))
            }
        }

    @Test
    fun `doWork bounds hung logcat process with timeout preserves partial output and still zips`() =
        runBlocking {
            val am = mockk<ActivityManager>()
            every { am.getHistoricalProcessExitReasons(null, 0, 0) } returns
                listOf(mockExitInfo(timestamp = 4200L, description = "after-timeout-exit"))

            lateinit var fakeProc: FakeProcess
            val worker =
                TestListenableWorkerBuilder<BugReportCollector>(contextWithActivityManager(am))
                    .build()
            worker.logcatProcessStarter = { _, outputFile ->
                FakeProcess(
                        initialOutput = "partial-before-hang\n".toByteArray(),
                        outputFile = outputFile,
                        blockUntilDestroyed = true,
                    )
                    .also { fakeProc = it }
            }
            worker.logcatTimeoutMs = 200L
            worker.logcatDestroyWaitMs = 150L

            val result = withTimeout(5_000L) { worker.doWork() }
            assertEquals(ListenableWorker.Result.success(), result)
            assertEquals(4200L, checkpointTs)
            assertFalse(File(appContext.filesDir, BugReportZipper.BUG_REPORT_DIR_NAME).exists())
            assertTrue("Hung fake process must be destroyed", fakeProc.destroyed)
            assertFalse("Hung fake process must not remain alive", fakeProc.alive)

            val zipFile = File(BugReportZipper.getZipFileName(appContext.filesDir))
            assertTrue(zipFile.exists())
            ZipFile(zipFile).use { zf ->
                val reportText =
                    zf.getInputStream(zf.getEntry("bugreport_0.txt")).bufferedReader().readText()
                assertTrue(reportText.contains("partial-before-hang"))
                assertTrue(reportText.contains("after-timeout-exit"))
            }
        }

    @Test
    fun `cancelling doWork during hung logcat destroys child process cleans temp dir and skips checkpoint`() =
        runBlocking {
            val startedLatch = CountDownLatch(1)
            checkpointTs = 500L

            val am = mockk<ActivityManager>()
            every { am.getHistoricalProcessExitReasons(null, 0, 0) } returns
                listOf(mockExitInfo(timestamp = 9999L, description = "should-not-commit"))

            lateinit var fakeProc: FakeProcess
            val worker =
                TestListenableWorkerBuilder<BugReportCollector>(contextWithActivityManager(am))
                    .build()
            worker.logcatProcessStarter = { _, _ ->
                FakeProcess(
                        blockUntilDestroyed = true,
                        onStart = { startedLatch.countDown() },
                    )
                    .also { fakeProc = it }
            }
            worker.logcatTimeoutMs = 30_000L
            worker.logcatDestroyWaitMs = 200L

            var threwCancellation = false
            val job =
                launch(Dispatchers.Default) {
                    try {
                        worker.doWork()
                    } catch (_: CancellationException) {
                        threwCancellation = true
                    }
                }

            // Wait until the fake process has actually started
            withTimeout(5_000L) {
                while (!startedLatch.await(0L, TimeUnit.MILLISECONDS)) {
                    delay(20L)
                }
            }

            // Cancel well before the 30s timeout and verify prompt cleanup
            withTimeout(5_000L) {
                job.cancel()
                job.join()
            }

            assertTrue(threwCancellation)
            assertEquals(500L, checkpointTs)
            assertFalse(File(appContext.filesDir, BugReportZipper.BUG_REPORT_DIR_NAME).exists())

            assertTrue("Cancelled logcat fake process must be destroyed", fakeProc.destroyed)
            assertFalse("Cancelled logcat fake process must not remain alive", fakeProc.alive)
        }

    @Test
    fun `oversized logcat output is tail-capped so report and exit infos are preserved`() =
        runBlocking<Unit> {
            val oversizedSrc = File(appContext.cacheDir, "oversized_logcat.txt")
            // ~5 MB file (> MAX_LOGCAT_BYTES = 4 MB) with numbered lines
            oversizedSrc.bufferedWriter().use { writer ->
                repeat(90_000) { idx ->
                    writer.write("01-01 00:00:00.000  1000  1000 I Tag: log-line-number-$idx-padding- text\n")
                }
            }
            assertTrue(oversizedSrc.length() > BugReportCollector.MAX_LOGCAT_BYTES)

            val am = mockk<ActivityManager>()
            every { am.getHistoricalProcessExitReasons(null, 0, 0) } returns
                listOf(mockExitInfo(timestamp = 7777L, description = "preserved-exit-after-huge-logcat"))

            val worker =
                TestListenableWorkerBuilder<BugReportCollector>(contextWithActivityManager(am))
                    .build()
            worker.logcatProcessStarter = { _, outputFile ->
                FakeProcess(sourceFile = oversizedSrc, outputFile = outputFile)
            }

            val result = worker.doWork()
            assertEquals(ListenableWorker.Result.success(), result)
            assertEquals(7777L, checkpointTs)

            val zipFile = File(BugReportZipper.getZipFileName(appContext.filesDir))
            assertTrue(zipFile.exists())
            ZipFile(zipFile).use { zf ->
                val entry = zf.getEntry("bugreport_0.txt")
                assertNotNull("Report file must not be dropped when logcat exceeds 4MB", entry)
                val reportText = zf.getInputStream(entry).bufferedReader().readText()
                // Tail (newest lines) + ApplicationExitInfo must be present; oldest head line trimmed
                assertTrue(reportText.contains("log-line-number-89999-padding-"))
                assertFalse(reportText.contains("log-line-number-0-padding-"))
                assertTrue(reportText.contains("preserved-exit-after-huge-logcat"))
            }
            oversizedSrc.delete()
        }

    @Test
    fun `oversized ApplicationExitInfo native crash trace is bounded to MAX_ZIP_SIZE_BYTES`() =
        runBlocking {
            val hugeTraceLen = (BugReportZipper.MAX_ZIP_SIZE_BYTES + 1024L * 1024L).toInt()
            val hugeTrace = ByteArray(hugeTraceLen) { 'T'.code.toByte() }

            val am = mockk<ActivityManager>()
            every { am.getHistoricalProcessExitReasons(null, 0, 0) } returns
                listOf(
                    mockExitInfo(
                        timestamp = 8888L,
                        reason = ApplicationExitInfo.REASON_CRASH_NATIVE,
                        description = "huge-native-tombstone",
                        traceStream = { ByteArrayInputStream(hugeTrace) },
                    )
                )

            val worker =
                TestListenableWorkerBuilder<BugReportCollector>(contextWithActivityManager(am))
                    .build()
            worker.logcatProcessStarter = { _, outputFile ->
                FakeProcess(
                    initialOutput = "short-logcat\n".toByteArray(),
                    outputFile = outputFile,
                )
            }

            val result = worker.doWork()
            assertEquals(ListenableWorker.Result.success(), result)
            assertEquals(8888L, checkpointTs)

            val zipFile = File(BugReportZipper.getZipFileName(appContext.filesDir))
            assertTrue(zipFile.exists())
            ZipFile(zipFile).use { zf ->
                val entry = zf.getEntry("bugreport_0.txt")
                assertNotNull("Report must be capped to MAX_ZIP_SIZE_BYTES rather than skipped", entry)
                assertTrue(entry.size <= BugReportZipper.MAX_ZIP_SIZE_BYTES)
            }
        }

    @Test
    fun `getHistoricalProcessExitReasons throwing OEM exception still zips logs without advancing checkpoint`() =
        runBlocking {
            checkpointTs = 1200L
            val am = mockk<ActivityManager>()
            // Simulates Samsung Android 11 b/189975360
            every { am.getHistoricalProcessExitReasons(null, 0, 0) } throws
                IllegalArgumentException("OEM ActivityManager bug")

            val worker =
                TestListenableWorkerBuilder<BugReportCollector>(contextWithActivityManager(am))
                    .build()
            worker.logcatProcessStarter = { _, outputFile ->
                FakeProcess(
                    initialOutput = "logcat-survives-oem-throw\n".toByteArray(),
                    outputFile = outputFile,
                )
            }

            val result = worker.doWork()
            assertEquals(ListenableWorker.Result.success(), result)
            assertEquals(1200L, checkpointTs)
            assertFalse(File(appContext.filesDir, BugReportZipper.BUG_REPORT_DIR_NAME).exists())

            val zipFile = File(BugReportZipper.getZipFileName(appContext.filesDir))
            assertTrue(zipFile.exists())
            ZipFile(zipFile).use { zf ->
                val reportText =
                    zf.getInputStream(zf.getEntry("bugreport_0.txt")).bufferedReader().readText()
                assertTrue(reportText.contains("logcat-survives-oem-throw"))
            }
        }

    @Test
    fun `concurrent doWork invocations serialize cleanly without FileNotFoundException or corruption`() =
        runBlocking {
            val am = mockk<ActivityManager>()
            every { am.getHistoricalProcessExitReasons(null, 0, 0) } returns
                listOf(mockExitInfo(timestamp = 6000L, description = "concurrent-exit"))

            val ctx = contextWithActivityManager(am)
            val worker1 = TestListenableWorkerBuilder<BugReportCollector>(ctx).build()
            val worker2 = TestListenableWorkerBuilder<BugReportCollector>(ctx).build()
            worker1.logcatProcessStarter = { _, outputFile ->
                FakeProcess(
                    initialOutput = "worker-one-log\n".toByteArray(),
                    outputFile = outputFile,
                    sleepMs = 150L,
                )
            }
            worker2.logcatProcessStarter = { _, outputFile ->
                FakeProcess(
                    initialOutput = "worker-two-log\n".toByteArray(),
                    outputFile = outputFile,
                    sleepMs = 50L,
                )
            }

            val d1 = async(Dispatchers.Default) { worker1.doWork() }
            val d2 = async(Dispatchers.Default) { worker2.doWork() }

            assertEquals(ListenableWorker.Result.success(), d1.await())
            assertEquals(ListenableWorker.Result.success(), d2.await())
            assertFalse(File(appContext.filesDir, BugReportZipper.BUG_REPORT_DIR_NAME).exists())

            val zipFile = File(BugReportZipper.getZipFileName(appContext.filesDir))
            assertTrue(zipFile.exists())
            ZipFile(zipFile).use { zf ->
                assertNotNull(zf.getEntry("bugreport_0.txt"))
                assertNotNull(zf.getEntry("bugreport_1.txt"))
            }
        }

    @Test
    fun `appendTailToFile handles newline-less oversized input and small input`() {
        val src = File(appContext.cacheDir, "no_newline_src.txt")
        val dst = File(appContext.cacheDir, "no_newline_dst.txt")
        src.writeBytes(ByteArray(10_000) { idx -> ('A'.code + (idx % 26)).toByte() })
        dst.writeText("HEADER\n")

        BugReportCollector.appendTailToFile(src, dst, maxBytes = 1000L)
        assertEquals("HEADER\n".length + 1000, dst.length().toInt())

        src.delete()
        dst.delete()
    }

    @Test
    fun `scheduleOneTimeWorkForAppExitInfo keeps in-flight work instead of cancelling it`() {
        val factory =
            object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ): ListenableWorker {
                    return BugReportCollector(appContext, workerParameters).apply {
                        logcatProcessStarter = { _, _ -> FakeProcess(blockUntilDestroyed = true) }
                        logcatDestroyWaitMs = 100L
                    }
                }
            }
        val config =
            Configuration.Builder()
                .setExecutor(SynchronousExecutor())
                .setWorkerFactory(factory)
                .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(appContext, config)

        val wm = WorkManager.getInstance(appContext)
        try {
            val scheduler = WorkScheduler(appContext, persistentState)
            scheduler.scheduleOneTimeWorkForAppExitInfo()

            val firstInfos =
                wm.getWorkInfosForUniqueWork(WorkScheduler.APP_EXIT_INFO_ONE_TIME_JOB_TAG).get()
            assertEquals(1, firstInfos.size)
            val firstId = firstInfos[0].id
            assertTrue(firstInfos[0].state == WorkInfo.State.ENQUEUED || firstInfos[0].state == WorkInfo.State.RUNNING)

            // Triggering again while ENQUEUED/RUNNING must keep the existing request, not cancel it
            scheduler.scheduleOneTimeWorkForAppExitInfo()
            val secondInfos =
                wm.getWorkInfosForUniqueWork(WorkScheduler.APP_EXIT_INFO_ONE_TIME_JOB_TAG).get()
            assertEquals(1, secondInfos.size)
            assertEquals(firstId, secondInfos[0].id)
            assertTrue(secondInfos[0].state == WorkInfo.State.ENQUEUED || secondInfos[0].state == WorkInfo.State.RUNNING)
        } finally {
            wm.cancelAllWork().result.get()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `dumpPrefs redacts credentials and strips proxy userinfo`() = runBlocking {
        val prefs = appContext.getSharedPreferences("bugreport_redact_test", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("socks5_password", "super-secret")
            .putString("auth_token", "tok-123")
            .putString("remote_svc_socks5_user", "alice")
            .putString("http_proxy_ipaddress", "http://bob:p@ss@192.168.1.50:8080")
            .putString("safe_setting", "enabled")
            .commit()

        val outFile = File(appContext.filesDir, "prefs_dump.txt")
        BugReportZipper.dumpPrefs(prefs, outFile)
        val text = outFile.readText()

        assertTrue(text.contains("socks5_password=[REDACTED]"))
        assertTrue(text.contains("auth_token=[REDACTED]"))
        assertTrue(text.contains("remote_svc_socks5_user=[REDACTED]"))
        assertTrue(text.contains("http_proxy_ipaddress=http://192.168.1.50:8080"))
        assertTrue(text.contains("safe_setting=enabled"))
        assertFalse(text.contains("super-secret"))
        assertFalse(text.contains("tok-123"))
        assertFalse(text.contains("alice"))
        assertFalse(text.contains("bob:p@ss"))
    }
}
