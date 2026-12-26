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

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.celzero.bravedns.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Debug-only auto-logcat flight recorder.
 *
 * Captures `logcat` snapshots paired with concise metadata into timestamped zip archives under
 * `/sdcard/Android/media/<pkg>/flightrec/` (`externalMediaDirs`, browsable in phone file managers
 * on Android 11+ and via `adb pull`, with fallback to `getExternalFilesDir(null)/flightrec/`) when
 * [BuildConfig.ENABLE_FLIGHT_RECORDER] is `true`.
 * In production `release` and `alpha` builds the flag is a compile-time `false`, so call sites
 * guarded by `if (BuildConfig.ENABLE_FLIGHT_RECORDER)` are stripped completely by R8.
 *
 * Distinct from [com.celzero.bravedns.scheduler.BugReportZipper.FLIGHT_RECORDER_DIR_NAME]
 * (`"flight_recorder"`): this utility intentionally writes to `"flightrec"`.
 */
object FlightRecorder {
    private const val TAG = "FlightRecorder"
    internal const val DIR_NAME = "flightrec"
    internal const val FILE_PREFIX = "flightrec_"
    internal const val FILE_SUFFIX = ".zip"
    internal const val DEFAULT_MAX_TOTAL_BYTES = 128L * 1024L * 1024L
    internal const val DEFAULT_COOLDOWN_MS = 5L * 60L * 1000L

    private const val LOGCAT_CMD = "logcat"
    private val LOGCAT_BUFFERS = listOf("main", "system", "crash")
    private const val LOGCAT_TIMEOUT_SECS = 30L
    private const val LOGCAT_DESTROY_WAIT_SECS = 5L

    /** High-level event category that triggered a flight recorder snapshot. */
    enum class TriggerReason(val slug: String) {
        NET_CHANGE("net_change"),
        VPN_RESTART("vpn_restart"),
        DATA_STALL("data_stall"),
        PROXY_ERR("proxy_err"),
        DNS_ERR_BURST("dns_err_burst"),
        FLOW_ERR("flow_err"),
        MANUAL("manual")
    }

    @Volatile
    private var appContext: Context? = null

    private val engine: FlightRecorderEngine =
        FlightRecorderEngine(
            enabled = { BuildConfig.ENABLE_FLIGHT_RECORDER },
            clockMs = { System.currentTimeMillis() },
            dirProvider = {
                val ctx = appContext ?: return@FlightRecorderEngine null
                resolveArchiveDir(ctx)
            },
            readLogsGranted = { isReadLogsGranted() },
            logcatRunner = { outFile, hasReadLogs -> runLogcatDump(outFile, hasReadLogs) },
            maxTotalBytes = DEFAULT_MAX_TOTAL_BYTES,
            defaultCooldownMs = DEFAULT_COOLDOWN_MS,
            metaProvider = { buildDefaultMeta() }
        )

    /** Returns all `flightrec_*.zip` archives sorted newest-first. */
    fun listArchives(): List<File> {
        if (!BuildConfig.ENABLE_FLIGHT_RECORDER) return emptyList()
        return engine.listArchives()
    }

    /** Returns the combined byte size of all `flightrec_*.zip` archives. */
    fun totalArchiveBytes(): Long {
        if (!BuildConfig.ENABLE_FLIGHT_RECORDER) return 0L
        return engine.totalArchiveBytes()
    }

    /** Deletes all `flightrec_*.zip` archives and returns the number of files deleted. */
    fun clearArchives(): Int {
        if (!BuildConfig.ENABLE_FLIGHT_RECORDER) return 0
        return engine.clearArchives()
    }

    /** Returns the flight recorder archive directory, or `null` if unavailable/uninitialized. */
    fun getArchiveDir(): File? {
        if (!BuildConfig.ENABLE_FLIGHT_RECORDER) return null
        return engine.getArchiveDir()
    }

    /**
     * Resolves the flight recorder archive directory, preferring `externalMediaDirs`
     * (`/sdcard/Android/media/<pkg>/flightrec/`, directly browsable on Android 11+ without
     * special storage permissions) and falling back to `getExternalFilesDir(null)/flightrec/`.
     */
    @Suppress("DEPRECATION")
    internal fun resolveArchiveDir(context: Context): File? {
        val mediaRoot = context.externalMediaDirs?.firstOrNull { it != null }
        val baseDir = mediaRoot ?: context.getExternalFilesDir(null) ?: return null
        return File(baseDir, DIR_NAME)
    }

    /**
     * Stores the application context for lazy directory lookup and permission checks.
     * Performs no disk I/O so it is safe to call from `Application.onCreate()` under StrictMode.
     */
    fun init(context: Context) {
        if (!BuildConfig.ENABLE_FLIGHT_RECORDER) return
        appContext = context.applicationContext
    }

    /**
     * Builds the `logcat` argument list. When `READ_LOGS` is granted we capture cross-process
     * buffers; otherwise on API 24+ we restrict to the current PID via `--pid` (API 23 `logcat`
     * rejects `--pid`, where Android already limits output to the app's own UID without
     * `READ_LOGS`). Each buffer is passed via its own `-b` flag because API 23 treats
     * comma-separated names like `main,system,crash` as a single invalid buffer name.
     */
    @VisibleForTesting
    internal fun buildLogcatCommand(
        hasReadLogs: Boolean,
        pid: Int,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): List<String> {
        val cmd = mutableListOf(LOGCAT_CMD, "-d", "-v", "threadtime")
        if (!hasReadLogs && sdkInt >= Build.VERSION_CODES.N) {
            cmd.add("--pid=$pid")
        }
        for (buffer in LOGCAT_BUFFERS) {
            cmd.add("-b")
            cmd.add(buffer)
        }
        return cmd
    }

    private fun isReadLogsGranted(): Boolean {
        val ctx = appContext ?: return false
        return runCatching {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_LOGS) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    /**
     * Executes `logcat -d` redirecting combined stdout/stderr directly into [outFile].
     * Mirrors `BugReportCollector.dumpLogcat`: on API 26+ direct file redirection prevents pipe
     * deadlocks when `logcat -d` stalls on buggy ROMs, and the timeout kills runaway processes.
     * On API 23-25, falls back to draining `inputStream` on a daemon thread with a timed join.
     */
    private fun runLogcatDump(outFile: File, hasReadLogs: Boolean): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runLogcatDumpApi26(outFile, hasReadLogs)
            } else {
                runLogcatDumpLegacy(outFile, hasReadLogs)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Logger.w(TAG, "logcat dump interrupted: ${e.message}", e)
            false
        } catch (e: Exception) {
            Logger.w(TAG, "err dumping logcat: ${e.message}", e)
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun runLogcatDumpApi26(outFile: File, hasReadLogs: Boolean): Boolean {
        val cmd = buildLogcatCommand(hasReadLogs, Process.myPid())
        val pb = ProcessBuilder(cmd)
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(outFile))
        val proc = pb.start()
        val finished =
            try {
                proc.waitFor(LOGCAT_TIMEOUT_SECS, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                proc.destroy()
                throw e
            }
        if (!finished) {
            proc.destroy()
            if (!proc.waitFor(LOGCAT_DESTROY_WAIT_SECS, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
            }
            Logger.w(TAG, "logcat dump timed out after ${LOGCAT_TIMEOUT_SECS}s; destroyed")
            return outFile.exists() && outFile.length() > 0L
        }
        val exitCode = proc.exitValue()
        if (exitCode != 0) {
            Logger.w(TAG, "logcat process exited with code $exitCode")
            return false
        }
        return true
    }

    private fun terminateProcess(proc: java.lang.Process) {
        // Destroy first to signal the child, then close all streams so blocked readers unblock and FDs do not leak.
        runCatching { proc.destroy() }
        runCatching { proc.inputStream.close() }
        runCatching { proc.errorStream.close() }
        runCatching { proc.outputStream.close() }
    }

    private fun runLogcatDumpLegacy(outFile: File, hasReadLogs: Boolean): Boolean {
        val cmd = buildLogcatCommand(hasReadLogs, Process.myPid())
        val pb = ProcessBuilder(cmd)
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val copyError = AtomicReference<Exception?>(null)
        val exitCode = AtomicReference<Int?>(null)
        var succeeded = false
        try {
            val reader =
                Thread(
                    {
                        try {
                            FileOutputStream(outFile, true).use { out ->
                                proc.inputStream.use { input -> input.copyTo(out) }
                            }
                            exitCode.set(proc.waitFor())
                        } catch (e: Exception) {
                            copyError.set(e)
                            // Ensure the child cannot remain blocked on an undrained pipe when opening or copying fails.
                            terminateProcess(proc)
                        }
                    },
                    "FlightRecorder-logcat"
                ).apply {
                    isDaemon = true
                    start()
                }
            reader.join(TimeUnit.SECONDS.toMillis(LOGCAT_TIMEOUT_SECS))
            if (reader.isAlive) {
                terminateProcess(proc)
                reader.join(TimeUnit.SECONDS.toMillis(LOGCAT_DESTROY_WAIT_SECS))
                Logger.w(TAG, "logcat dump timed out after ${LOGCAT_TIMEOUT_SECS}s; destroyed")
                return outFile.exists() && outFile.length() > 0L
            }
            val err = copyError.get()
            if (err != null) {
                Logger.w(TAG, "err dumping logcat: ${err.message}", err)
                return false
            }
            val code = exitCode.get() ?: -1
            if (code != 0) {
                Logger.w(TAG, "logcat process exited with code $code")
                return false
            }
            succeeded = true
            return true
        } finally {
            if (!succeeded) {
                terminateProcess(proc)
            }
        }
    }

    @VisibleForTesting
    internal fun buildDefaultMeta(): Map<String, String> {
        val ctx = appContext
        val meta = linkedMapOf<String, String>()
        if (ctx != null) {
            meta["package"] = ctx.packageName
            runCatching {
                val pInfo =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        ctx.packageManager.getPackageInfo(
                            ctx.packageName,
                            PackageManager.PackageInfoFlags.of(0L)
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                    }
                meta["versionName"] = pInfo.versionName.orEmpty()
                val versionCode =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        pInfo.longVersionCode
                    } else {
                        @Suppress("DEPRECATION")
                        pInfo.versionCode.toLong()
                    }
                meta["versionCode"] = versionCode.toString()
            }
        }
        meta["pid"] = Process.myPid().toString()
        // Note: readLogsGranted is written once by FlightRecorderEngine.buildMetaContent().
        meta["sdkInt"] = Build.VERSION.SDK_INT.toString()
        meta["manufacturer"] = Build.MANUFACTURER.orEmpty()
        meta["model"] = Build.MODEL.orEmpty()
        meta["device"] = Build.DEVICE.orEmpty()
        return meta
    }
}

/**
 * Testable core engine backing [FlightRecorder].
 *
 * All time, storage, permission, and logcat dependencies are injected so Robolectric unit tests
 * can exercise cooldown, coalescing, burst windows, zip integrity, and size-only pruning
 * deterministically without touching real `logcat`.
 */
internal class FlightRecorderEngine(
    private val enabled: () -> Boolean,
    private val clockMs: () -> Long,
    private val dirProvider: () -> File?,
    private val readLogsGranted: () -> Boolean,
    private val logcatRunner: (File, Boolean) -> Boolean,
    private val maxTotalBytes: Long = FlightRecorder.DEFAULT_MAX_TOTAL_BYTES,
    private val defaultCooldownMs: Long = FlightRecorder.DEFAULT_COOLDOWN_MS,
    private val metaProvider: () -> Map<String, String> = { emptyMap() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val autoEnabled: () -> Boolean = { true }
) {
    private val captureMutex = Mutex()

    /** Returns the configured archive directory, or `null` when unavailable. */
    fun getArchiveDir(): File? = dirProvider()

    /** Lists all `flightrec_*.zip` archives sorted newest-first. */
    fun listArchives(): List<File> {
        val dir = dirProvider() ?: return emptyList()
        if (!dir.exists()) return emptyList()
        return dir.listFiles { file -> isArchiveFile(file) }
            .orEmpty()
            .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
    }

    /** Sums the byte size of all `flightrec_*.zip` archives. */
    fun totalArchiveBytes(): Long = listArchives().sumOf { it.length() }

    /** Deletes only `flightrec_*.zip` archives and returns the count successfully removed. */
    fun clearArchives(): Int {
        val dir = dirProvider() ?: return 0
        if (!dir.exists()) return 0
        var deleted = 0
        dir.listFiles { file -> isArchiveFile(file) }.orEmpty().forEach { file ->
            if (file.delete()) {
                deleted++
            }
        }
        return deleted
    }

    internal suspend fun captureInternal(
        reason: FlightRecorder.TriggerReason,
        detail: String?
    ): File? =
        withContext(ioDispatcher) {
            captureMutex.withLock {
                if (!enabled()) return@withLock null
                if (reason != FlightRecorder.TriggerReason.MANUAL && !autoEnabled()) {
                    return@withLock null
                }
                val dir = dirProvider() ?: return@withLock null
                if (!dir.exists() && !dir.mkdirs()) {
                    return@withLock null
                }
                pruneStaleTempFiles(dir)

                val nowMs = clockMs()
                val targetFile = nextUniqueZipFile(dir, nowMs, reason.slug)
                val tmpZipFile = File(dir, "${targetFile.name}.tmp")
                val rawLogFile = File(dir, "${targetFile.nameWithoutExtension}.raw.tmp")

                try {
                    val hasReadLogs = readLogsGranted()
                    val ok = logcatRunner(rawLogFile, hasReadLogs)
                    if (!ok) {
                        return@withLock null
                    }

                    writeZipArchive(
                        tmpZipFile = tmpZipFile,
                        rawLogFile = rawLogFile,
                        nowMs = nowMs,
                        reason = reason,
                        detail = detail,
                        hasReadLogs = hasReadLogs
                    )

                    if (!moveAtomically(tmpZipFile, targetFile)) {
                        return@withLock null
                    }

                    pruneBySizeOnly(dir, keepFile = targetFile)
                    targetFile
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w("FlightRecorder", "snapshot failed for ${reason.slug}: ${e.message}", e)
                    null
                } finally {
                    if (rawLogFile.exists()) {
                        rawLogFile.delete()
                    }
                    if (tmpZipFile.exists()) {
                        tmpZipFile.delete()
                    }
                }
            }
        }

    private fun pruneStaleTempFiles(dir: File) {
        val stale =
            dir.listFiles { f ->
                f.isFile &&
                    f.name.startsWith(FlightRecorder.FILE_PREFIX) &&
                    (f.name.endsWith(".tmp") || f.name.endsWith(".raw.tmp"))
            } ?: return
        for (file in stale) {
            if (!file.delete() && file.exists()) {
                Logger.w("FlightRecorder", "failed to prune stale temp file: ${file.name}")
            }
        }
    }

    private fun nextUniqueZipFile(dir: File, nowMs: Long, slug: String): File {
        val stamp = formatUtcTimestamp(nowMs)
        val base = "${FlightRecorder.FILE_PREFIX}${stamp}_$slug"
        var candidate = File(dir, "$base${FlightRecorder.FILE_SUFFIX}")
        var suffix = 1
        while (candidate.exists() || File(dir, "${candidate.name}.tmp").exists()) {
            candidate = File(dir, "${base}_${suffix}${FlightRecorder.FILE_SUFFIX}")
            suffix++
        }
        return candidate
    }

    private fun writeZipArchive(
        tmpZipFile: File,
        rawLogFile: File,
        nowMs: Long,
        reason: FlightRecorder.TriggerReason,
        detail: String?,
        hasReadLogs: Boolean
    ) {
        val metaText = buildMetaContent(nowMs, reason, detail, hasReadLogs)
        ZipOutputStream(FileOutputStream(tmpZipFile).buffered()).use { zos ->
            zos.putNextEntry(ZipEntry("meta.txt"))
            zos.write(metaText.toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("logcat.txt"))
            if (rawLogFile.exists() && rawLogFile.length() > 0L) {
                FileInputStream(rawLogFile).buffered().use { input ->
                    input.copyTo(zos)
                }
            }
            zos.closeEntry()
            zos.flush()
        }
    }

    private fun buildMetaContent(
        nowMs: Long,
        reason: FlightRecorder.TriggerReason,
        detail: String?,
        hasReadLogs: Boolean
    ): String {
        val utcIso =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(Date(nowMs))
        val localIso =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)
                .format(Date(nowMs))

        val sb = StringBuilder()
        sb.appendLine("timestampUtc=$utcIso")
        sb.appendLine("timestampLocal=$localIso")
        sb.appendLine("reason=${reason.slug}")
        sb.appendLine("detail=${detail.orEmpty()}")
        sb.appendLine("readLogsGranted=$hasReadLogs")
        metaProvider().forEach { (k, v) ->
            sb.appendLine("$k=$v")
        }
        return sb.toString()
    }

    private fun moveAtomically(src: File, dst: File): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            moveAtomicallyApi26(src, dst)
        } else {
            src.renameTo(dst)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun moveAtomicallyApi26(src: File, dst: File): Boolean {
        return try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
            true
        } catch (_: AtomicMoveNotSupportedException) {
            try {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
                true
            } catch (_: Exception) {
                src.renameTo(dst)
            }
        } catch (_: Exception) {
            src.renameTo(dst)
        }
    }

    /**
     * Size-only pruning: deletes the oldest `flightrec_*.zip` archives until total size is at or
     * below [maxTotalBytes]. There is intentionally NO file-count cap. Always retains [keepFile]
     * and never touches unrelated files in [dir].
     */
    private fun isArchiveFile(file: File): Boolean =
        file.isFile &&
            file.name.startsWith(FlightRecorder.FILE_PREFIX) &&
            file.name.endsWith(FlightRecorder.FILE_SUFFIX)

    private fun pruneBySizeOnly(dir: File, keepFile: File) {
        val files = dir.listFiles { file -> isArchiveFile(file) } ?: return

        val keepCanonical = keepFile.canonicalPath
        var totalBytes = files.sumOf { it.length() }
        if (totalBytes <= maxTotalBytes) return

        val oldestFirst =
            files.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        for (file in oldestFirst) {
            if (totalBytes <= maxTotalBytes) break
            if (file.canonicalPath == keepCanonical) continue
            val size = file.length()
            if (file.delete()) {
                totalBytes -= size
            }
        }
    }

    private fun formatUtcTimestamp(nowMs: Long): String {
        return SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(nowMs))
    }
}
