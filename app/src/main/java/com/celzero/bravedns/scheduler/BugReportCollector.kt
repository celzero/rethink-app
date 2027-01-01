/*
 * Copyright 2021 RethinkDNS and its authors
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
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.preference.PreferenceManager
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.celzero.bravedns.database.ConsoleLogRepository
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_SCHEDULER
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastO
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class BugReportCollector(val context: Context, workerParameters: WorkerParameters) :
    CoroutineWorker(context, workerParameters), KoinComponent {

    private val persistentState by inject<PersistentState>()
    private val consoleLogRepo by inject<ConsoleLogRepository>()

    @VisibleForTesting internal var logcatCommand: List<String> = buildLogcatCommand()
    @VisibleForTesting internal var logcatTimeoutMs: Long = LOGCAT_DUMP_TIMEOUT_MS
    @VisibleForTesting internal var logcatDestroyWaitMs: Long = LOGCAT_DESTROY_WAIT_MS
    @VisibleForTesting
    internal var logcatProcessStarter: (command: List<String>, outputFile: File) -> Process = {
        command,
        outputFile ->
        ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(outputFile))
            .start()
    }

    companion object {
        private const val LOGCAT_CMD = "logcat"
        private const val LOGCAT_OPTIONS_D = "-d"
        private const val LOGCAT_OPTIONS_B = "-b"
        private const val LOGCAT_OPTIONS_V = "-v"
        private const val LOGCAT_FORMAT = "threadtime,printable,uid,year,descriptive"
        private const val EVENT_TYPES = "main,crash,events,system"
        private const val LOGCAT_TEMP_FILE_NAME = "logcat_tmp.txt"
        internal const val MAX_LOGCAT_BYTES = 4L * 1024L * 1024L
        private const val LOGCAT_LINE_SCAN_BYTES = 4096
        private const val COPY_BUFFER_SIZE = 8192
        private const val LOGCAT_DUMP_TIMEOUT_MS = 30_000L
        private const val LOGCAT_DESTROY_WAIT_MS = 5_000L
        private const val LOGCAT_FORCE_DESTROY_WAIT_MS = 1_000L

        private val runMutex = Mutex()

        internal fun buildLogcatCommand(): List<String> =
            listOf(
                LOGCAT_CMD,
                LOGCAT_OPTIONS_D,
                LOGCAT_OPTIONS_V,
                LOGCAT_FORMAT,
                LOGCAT_OPTIONS_B,
                EVENT_TYPES,
            )

        @RequiresApi(Build.VERSION_CODES.O)
        internal fun destroyProcess(proc: Process, waitMs: Long = LOGCAT_DESTROY_WAIT_MS) {
            if (!proc.isAlive) return
            val wasInterrupted = Thread.interrupted()
            try {
                proc.destroy()
                if (!proc.waitFor(waitMs, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                    proc.waitFor(LOGCAT_FORCE_DESTROY_WAIT_MS, TimeUnit.MILLISECONDS)
                }
            } catch (_: InterruptedException) {
                proc.destroyForcibly()
                Thread.currentThread().interrupt()
            } finally {
                if (wasInterrupted) Thread.currentThread().interrupt()
            }
        }

        internal fun appendTailToFile(src: File, dst: File, maxBytes: Long) {
            if (!src.exists() || maxBytes <= 0L) return
            val length = src.length()
            if (length <= 0L) return

            RandomAccessFile(src, "r").use { raf ->
                var startOffset = (length - maxBytes).coerceAtLeast(0L)
                if (startOffset > 0L) {
                    raf.seek(startOffset)
                    val scanLen =
                        minOf(LOGCAT_LINE_SCAN_BYTES.toLong(), length - startOffset).toInt()
                    val scanBuf = ByteArray(scanLen)
                    val read = raf.read(scanBuf)
                    if (read > 0) {
                        val newlineIdx =
                            (0 until read).firstOrNull { scanBuf[it] == '\n'.code.toByte() }
                        if (newlineIdx != null && startOffset + newlineIdx + 1 < length) {
                            startOffset += newlineIdx + 1
                        }
                    }
                }
                raf.seek(startOffset)
                FileOutputStream(dst, true).use { out ->
                    val buf = ByteArray(COPY_BUFFER_SIZE)
                    var remaining = length - startOffset
                    while (remaining > 0L) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val n = raf.read(buf, 0, toRead)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        remaining -= n
                    }
                }
            }
        }
    }

    override suspend fun doWork(): Result {
        Logger.d(LOG_TAG_SCHEDULER, "starting app-exit-info job")
        if (!isAtleastO()) {
            // support for zip file creation for devices below Oreo is not straightforward
            // hence, we are not supporting it for now
            return Result.success()
        }

        return withContext(Dispatchers.IO) {
            runMutex.withLock {
                try {
                    val fout = prepare()
                    storePrefs(fout)
                    currentCoroutineContext().ensureActive()
                    val consoleLogFile = prepareConsoleLogFile(fout)
                    BugReportZipper.dumpConsoleLogs(consoleLogRepo, consoleLogFile)
                    currentCoroutineContext().ensureActive()
                    val ts = dumpLogsAndAppExits(fout)
                    currentCoroutineContext().ensureActive()
                    val reportZipped = addToZip(fout, consoleLogFile)
                    if (reportZipped && ts > persistentState.lastAppExitInfoTimestamp) {
                        persistentState.lastAppExitInfoTimestamp = ts
                    }
                    Result.success()
                } finally {
                    BugReportZipper.deleteAll(applicationContext.filesDir)
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun prepare(): File {
        val path = BugReportZipper.prepare(applicationContext.filesDir)
        Logger.i(LOG_TAG_SCHEDULER, "app-exit-info job path: $path")
        val file = File(path)
        Logger.i(LOG_TAG_SCHEDULER, "app-exit-info job file: ${file.name}, ${file.absolutePath}")
        return file
    }

    private suspend fun storePrefs(file: File) {
        try {
            // write all the shared preferences values into the file
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            BugReportZipper.dumpPrefs(prefs, file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(LOG_TAG_SCHEDULER, "err while dumping prefs: ${e.message}", e)
        }
    }

    private fun prepareConsoleLogFile(reportFile: File): File {
        val parent = reportFile.parentFile ?: applicationContext.filesDir
        return BugReportZipper.consoleLogFile(parent)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun dumpLogsAndAppExits(file: File): Long {
        // use the logcat dumper to get the default info
        dumpLogcat(file)
        currentCoroutineContext().ensureActive()

        // app exit info is available only on Android R and above, normal process builder
        // for logcat is used for all the other versions
        if (!Utilities.isAtleastR()) {
            Logger.i(LOG_TAG_SCHEDULER, "app-exit-info job not supported on this device")
            return -1L
        }

        val appExitInfo =
            try {
                val am = context.getSystemService(ActivityManager::class.java) ?: return -1L
                // gets all the historical process exit reasons.
                am.getHistoricalProcessExitReasons(null, 0, 0)
            } catch (e: Exception) {
                // Some OEM Android 11 builds (e.g., Samsung API 30, b/189975360) throw
                // IllegalArgumentException or SecurityException here.
                Logger.w(LOG_TAG_SCHEDULER, "err fetching app exit reasons: ${e.message}", e)
                return -1L
            }

        if (appExitInfo.isEmpty()) return -1L

        var maxTimestamp = -1L
        appExitInfo.forEach {
            maxTimestamp = maxTimestamp.coerceAtLeast(it.timestamp)

            // Write exit infos past the previously recorded checkpoint
            if (persistentState.lastAppExitInfoTimestamp >= it.timestamp) return@forEach

            // appends the exit info to the file
            BugReportZipper.dumpAppExit(it, file)
        }

        return maxTimestamp
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun addToZip(reportFile: File, consoleLogFile: File): Boolean {
        val dir = applicationContext.filesDir
        val reportZipped = BugReportZipper.rezipAll(dir, reportFile)
        if ((consoleLogFile.exists()) && (consoleLogFile.length() > 0L)) {
            BugReportZipper.rezipAll(dir, consoleLogFile)
        }
        return reportZipped
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @Suppress("BlockingMethodInNonBlockingContext")
    private suspend fun dumpLogcat(file: File) {
        val parent = file.parentFile ?: applicationContext.filesDir
        val tempLogcatFile = File(parent, LOGCAT_TEMP_FILE_NAME)
        if (tempLogcatFile.exists() && !tempLogcatFile.delete()) {
            Logger.w(LOG_TAG_SCHEDULER, "failed to delete stale temp logcat file")
        }
        var proc: Process? = null
        try {
            // write logcat output directly to a temp file; piping it through this
            // process can deadlock when logcat never exits (seen on some ROMs
            // where logcat -d spins at 100% cpu instead of dumping and exiting)
            val started = logcatProcessStarter(logcatCommand, tempLogcatFile)
            proc = started
            runCatching { started.outputStream.close() }
            val finished =
                runInterruptible {
                    started.waitFor(logcatTimeoutMs, TimeUnit.MILLISECONDS)
                }
            if (!finished) {
                destroyProcess(started, logcatDestroyWaitMs)
                Logger.e(
                    LOG_TAG_SCHEDULER,
                    "logcat dump timed out after ${logcatTimeoutMs}ms; process destroyed",
                )
            } else {
                val exitcode = started.exitValue()
                if (exitcode != 0) {
                    Logger.e(LOG_TAG_SCHEDULER, "logcat process exited with $exitcode")
                }
            }
            val maxBytes =
                minOf(
                    MAX_LOGCAT_BYTES,
                    (BugReportZipper.MAX_ZIP_SIZE_BYTES - file.length()).coerceAtLeast(0L),
                )
            appendTailToFile(tempLogcatFile, file, maxBytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Logger.w(LOG_TAG_SCHEDULER, "logcat dump interrupted", e)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_SCHEDULER, "err while dumping logs", e)
        } finally {
            proc?.let { destroyProcess(it, logcatDestroyWaitMs) }
            if (tempLogcatFile.exists()) {
                tempLogcatFile.delete()
            }
        }
    }
}
