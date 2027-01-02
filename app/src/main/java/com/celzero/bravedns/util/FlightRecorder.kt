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
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.celzero.bravedns.BuildConfig
import com.celzero.bravedns.scheduler.BugReportZipper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.EnumMap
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
    internal const val SHARE_CACHE_DIR_NAME = "flightrec_share"
    internal const val SHARE_CACHE_MAX_AGE_MS = 24L * 60L * 60L * 1000L
    internal const val SHARE_CACHE_MAX_FILES = 16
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

    @Volatile
    private var autoCaptureEnabled: Boolean = true

    private val shareDirLock = Any()

    private val engine: FlightRecorderEngine =
        FlightRecorderEngine(
            enabled = { BuildConfig.ENABLE_FLIGHT_RECORDER },
            clockMs = { System.currentTimeMillis() },
            monotonicClockMs = { SystemClock.elapsedRealtime() },
            dirProvider = {
                val ctx = appContext ?: return@FlightRecorderEngine null
                resolveArchiveDir(ctx)
            },
            readLogsGranted = { isReadLogsGranted() },
            logcatRunner = { outFile, hasReadLogs -> runLogcatDump(outFile, hasReadLogs) },
            maxTotalBytes = DEFAULT_MAX_TOTAL_BYTES,
            defaultCooldownMs = DEFAULT_COOLDOWN_MS,
            metaProvider = { buildDefaultMeta() },
            autoEnabled = { autoCaptureEnabled },
            shareCacheDirProvider = {
                appContext?.let { File(it.cacheDir, SHARE_CACHE_DIR_NAME) }
            }
        )

    /**
     * Enables or disables automatic (non-manual) flight recorder captures at runtime.
     * Turning it off immediately cancels any delayed automatic captures still queued.
     */
    fun setAutoCaptureEnabled(enabled: Boolean) {
        if (!BuildConfig.ENABLE_FLIGHT_RECORDER) return
        autoCaptureEnabled = enabled
        if (!enabled) {
            engine.cancelPendingAutoCaptures()
        }
    }

    /** Returns whether automatic (non-manual) flight recorder captures are enabled at runtime. */
    fun isAutoCaptureEnabled(): Boolean {
        if (!BuildConfig.ENABLE_FLIGHT_RECORDER) return false
        return autoCaptureEnabled
    }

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
     * Deletes a single archive file and purges its cached share copy under
     * `cacheDir/flightrec_share/`. Returns `true` if deleted or already absent, `false` on failure.
     */
    fun deleteArchive(context: Context, file: File): Boolean {
        if (!BuildConfig.ENABLE_FLIGHT_RECORDER) return false
        return deleteArchiveAndShareCopy(file, File(context.cacheDir, SHARE_CACHE_DIR_NAME))
    }

    @VisibleForTesting
    internal fun deleteArchiveAndShareCopy(file: File, shareDir: File?): Boolean {
        val result = runCatching { file.delete() }
        result.onFailure { err ->
            Logger.w(
                TAG,
                "err deleting flight recorder archive ${file.name}: ${err.message}",
                err as? Exception
            )
        }
        val deleted = result.getOrDefault(false)
        val gone = deleted || !runCatching { file.exists() }.getOrDefault(true)
        if (gone && shareDir != null) {
            deleteCachedShareCopy(shareDir, file.name)
        }
        return gone
    }

    /**
     * Resolves a shareable [Uri] for [file] via [FileProvider].
     *
     * Archives stored under `externalMediaDirs` may lie outside `file_provider_paths.xml`,
     * causing [FileProvider.getUriForFile] to throw [IllegalArgumentException]. On that fallback,
     * this atomically copies [file] into `cacheDir/flightrec_share/` (preserving recently shared
     * sibling archives so concurrent share intents remain readable), prunes only stale copies, and
     * returns the [FileProvider] URI for the copied file.
     */
    fun resolveShareableUri(context: Context, file: File): Uri =
        resolveShareableUri(context, file) { ctx, target ->
            FileProvider.getUriForFile(ctx, BugReportZipper.FILE_PROVIDER_NAME, target)
        }

    @VisibleForTesting
    internal fun resolveShareableUri(
        context: Context,
        file: File,
        uriProvider: (Context, File) -> Uri
    ): Uri = resolveShareableUri(context, file, uriProvider, ::copyFileWithSync)

    @VisibleForTesting
    internal fun resolveShareableUri(
        context: Context,
        file: File,
        uriProvider: (Context, File) -> Uri,
        fileCopier: (File, File) -> Unit
    ): Uri {
        return try {
            uriProvider(context, file)
        } catch (_: IllegalArgumentException) {
            val shareDir = File(context.cacheDir, SHARE_CACHE_DIR_NAME)
            val copyTarget = copyToShareCache(file, shareDir, fileCopier)
            uriProvider(context, copyTarget)
        }
    }

    /**
     * Atomically copies [source] into [shareDir] via a `.tmp` sibling (flushed and fsynced before
     * rename/replace) while holding [shareDirLock]. Only stale/overflow sibling copies are pruned
     * so other active share intents stay readable.
     */
    @VisibleForTesting
    internal fun copyToShareCache(
        source: File,
        shareDir: File,
        fileCopier: (File, File) -> Unit = ::copyFileWithSync,
        nowMs: Long = System.currentTimeMillis()
    ): File =
        synchronized(shareDirLock) {
            if (shareDir.exists()) {
                if (!shareDir.isDirectory) {
                    throw IOException(
                        "Share cache path is not a directory: ${shareDir.absolutePath}"
                    )
                }
            } else if (!shareDir.mkdirs() && !shareDir.isDirectory) {
                throw IOException(
                    "Failed to create share cache directory: ${shareDir.absolutePath}"
                )
            }

            val shareDirCanonical = shareDir.canonicalFile
            val copyTarget = File(shareDir, source.name)
            if (copyTarget.canonicalFile.parentFile != shareDirCanonical) {
                throw IOException("Invalid share cache target name: ${source.name}")
            }

            pruneShareCacheLocked(
                shareDir = shareDir,
                excludeName = copyTarget.name,
                nowMs = nowMs
            )

            val tmpTarget = File(shareDir, "${copyTarget.name}.tmp")
            var moved = false
            try {
                if (tmpTarget.exists() && !tmpTarget.delete()) {
                    throw IOException("Failed to delete stale temp file: ${tmpTarget.name}")
                }
                fileCopier(source, tmpTarget)
                if (!tmpTarget.isFile) {
                    throw IOException("Staged share copy was not created: ${tmpTarget.name}")
                }
                if (!moveFileAtomically(tmpTarget, copyTarget)) {
                    throw IOException("Failed to replace cached share copy: ${copyTarget.name}")
                }
                moved = true
                copyTarget
            } finally {
                if (!moved && tmpTarget.exists()) {
                    if (!tmpTarget.delete() && tmpTarget.exists()) {
                        Logger.w(TAG, "failed to delete share temp file: ${tmpTarget.name}")
                    }
                }
            }
        }

    private fun pruneShareCacheLocked(shareDir: File, excludeName: String, nowMs: Long) {
        val entries = shareDir.listFiles() ?: return
        val activeFiles = mutableListOf<File>()
        for (entry in entries) {
            if (!entry.isFile || entry.name == excludeName) continue
            val isOrphanTmp = entry.name.endsWith(".tmp")
            val isExpired = (nowMs - entry.lastModified()) > SHARE_CACHE_MAX_AGE_MS
            if (isOrphanTmp || isExpired) {
                if (!entry.delete() && entry.exists()) {
                    Logger.w(TAG, "failed to prune cached share file: ${entry.name}")
                }
            } else {
                activeFiles.add(entry)
            }
        }
        val overflow = activeFiles.size - (SHARE_CACHE_MAX_FILES - 1)
        if (overflow <= 0) return
        val oldestFirst =
            activeFiles.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        for (idx in 0 until overflow) {
            val stale = oldestFirst[idx]
            if (!stale.delete() && stale.exists()) {
                Logger.w(TAG, "failed to prune overflow share file: ${stale.name}")
            }
        }
    }

    /** Deletes all regular files inside [shareDir] under [shareDirLock]. */
    @VisibleForTesting
    internal fun clearShareCacheDir(shareDir: File): Int =
        synchronized(shareDirLock) {
            if (!shareDir.exists()) return 0
            val files = shareDir.listFiles() ?: return 0
            var deleted = 0
            for (entry in files) {
                if (!entry.isFile) continue
                if (entry.delete()) {
                    deleted++
                } else if (entry.exists()) {
                    Logger.w(TAG, "failed to delete cached share file: ${entry.name}")
                }
            }
            deleted
        }

    /** Deletes the cached share copy (and any `.tmp` sibling) matching [fileName] under [shareDirLock]. */
    @VisibleForTesting
    internal fun deleteCachedShareCopy(shareDir: File, fileName: String): Boolean =
        synchronized(shareDirLock) {
            if (!shareDir.exists()) return true
            val shareDirCanonical = shareDir.canonicalFile
            var allCleared = true
            for (name in listOf(fileName, "$fileName.tmp")) {
                val target = File(shareDir, name)
                if (target.canonicalFile.parentFile != shareDirCanonical) {
                    Logger.w(TAG, "ignoring invalid share cache delete target: $name")
                    allCleared = false
                    continue
                }
                if (!target.exists()) continue
                if (!target.delete() && target.exists()) {
                    Logger.w(TAG, "failed to delete cached share copy: ${target.name}")
                    allCleared = false
                }
            }
            allCleared
        }

    private fun copyFileWithSync(src: File, dst: File) {
        FileInputStream(src).buffered().use { input ->
            FileOutputStream(dst).use { rawOut ->
                input.copyTo(rawOut)
                rawOut.flush()
                rawOut.fd.sync()
            }
        }
    }

    internal fun moveFileAtomically(src: File, dst: File): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            moveFileAtomicallyApi26(src, dst)
        } else {
            src.renameTo(dst)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun moveFileAtomicallyApi26(src: File, dst: File): Boolean {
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
     * Stores the application context for lazy directory lookup and permission checks.
     * Performs no disk I/O so it is safe to call from `Application.onCreate()` under StrictMode.
     */
    fun init(context: Context) {
        if (!BuildConfig.ENABLE_FLIGHT_RECORDER) return
        appContext = context.applicationContext
    }

    /**
     * Requests an asynchronous logcat snapshot for [reason].
     *
     * Respects per-reason cooldown (except [TriggerReason.MANUAL]) and coalesces duplicate
     * delayed captures for the same [TriggerReason] while one is already pending.
     */
    fun snapshot(
        reason: TriggerReason,
        delayMs: Long = 0L,
        detail: String? = null
    ) {
        if (!BuildConfig.ENABLE_FLIGHT_RECORDER) return
        engine.snapshot(reason, delayMs, detail)
    }

    /**
     * Runs a snapshot on [Dispatchers.IO] and returns the created zip file, or `null` if disabled,
     * cooled down, uninitialized, or capture failed. Used by the About screen "Save logs" action.
     */
    suspend fun snapshotNow(
        reason: TriggerReason,
        detail: String? = null
    ): File? {
        if (!BuildConfig.ENABLE_FLIGHT_RECORDER) return null
        return engine.snapshotNow(reason, detail)
    }

    /**
     * Counts a hot-path event toward a sliding-window burst trigger.
     * Triggers [snapshot] and resets the window once [threshold] events occur within [windowMs].
     * Safe to call in plain JVM/Robolectric tests without calling [init].
     */
    fun recordBurst(
        reason: TriggerReason,
        threshold: Int,
        windowMs: Long,
        delayMs: Long = 0L,
        detail: String? = null
    ) {
        if (!BuildConfig.ENABLE_FLIGHT_RECORDER) return
        engine.recordBurst(reason, threshold, windowMs, delayMs, detail)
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
    private val autoEnabled: () -> Boolean = { true },
    private val monotonicClockMs: () -> Long = clockMs,
    private val shareCacheDirProvider: () -> File? = { null }
) {
    private val stateLock = Any()
    private val captureMutex = Mutex()
    private val lastTriggerMs =
        EnumMap<FlightRecorder.TriggerReason, Long>(FlightRecorder.TriggerReason::class.java)
    private val pendingJobs =
        EnumMap<FlightRecorder.TriggerReason, Job>(FlightRecorder.TriggerReason::class.java)
    private val burstWindows =
        EnumMap<FlightRecorder.TriggerReason, ArrayDeque<Long>>(
            FlightRecorder.TriggerReason::class.java
        )

    /** Schedules an immediate or delayed snapshot subject to cooldown and coalescing. */
    fun snapshot(
        reason: FlightRecorder.TriggerReason,
        delayMs: Long = 0L,
        detail: String? = null
    ) {
        if (!enabled()) return
        if (reason != FlightRecorder.TriggerReason.MANUAL && !autoEnabled()) return

        val shouldLaunchImmediate: Boolean
        var immediateStamp: Pair<Long, Long?>? = null
        synchronized(stateLock) {
            val now = monotonicClockMs()
            // Coalesce duplicate delayed captures for the same trigger reason while pending.
            if (delayMs > 0L && pendingJobs[reason]?.isActive == true) {
                return
            }
            if (isCoolingDownLocked(reason, now)) {
                return
            }
            if (delayMs > 0L) {
                lateinit var job: Job
                job =
                    scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            delay(delayMs)
                            var stampedAtMs: Long? = null
                            var previousTriggerMs: Long? = null
                            val proceed =
                                synchronized(stateLock) {
                                    if (reason != FlightRecorder.TriggerReason.MANUAL && !autoEnabled()) {
                                        false
                                    } else {
                                        val wakeNow = monotonicClockMs()
                                        if (isCoolingDownLocked(reason, wakeNow)) {
                                            false
                                        } else {
                                            previousTriggerMs = markTriggeredLocked(reason, wakeNow)
                                            stampedAtMs = wakeNow
                                            true
                                        }
                                    }
                                }
                            if (proceed) {
                                var captured = false
                                try {
                                    captured = captureInternal(reason, detail) != null
                                } finally {
                                    if (!captured) {
                                        stampedAtMs?.let {
                                            rollbackCooldown(reason, it, previousTriggerMs)
                                        }
                                    }
                                }
                            }
                        } finally {
                            // Keep job registered while waiting on captureMutex so
                            // cancelPendingAutoCaptures() can still cancel it; only clear if
                            // this entry has not been replaced by a newer job.
                            synchronized(stateLock) {
                                if (pendingJobs[reason] === job) {
                                    pendingJobs.remove(reason)
                                }
                            }
                        }
                    }
                pendingJobs[reason] = job
                job.start()
                shouldLaunchImmediate = false
            } else {
                val previous = markTriggeredLocked(reason, now)
                immediateStamp = now to previous
                shouldLaunchImmediate = true
            }
        }

        if (shouldLaunchImmediate) {
            val stamp = immediateStamp
            scope.launch {
                var captured = false
                try {
                    captured = captureInternal(reason, detail) != null
                } finally {
                    if (!captured && stamp != null) {
                        rollbackCooldown(reason, stamp.first, stamp.second)
                    }
                }
            }
        }
    }

    /** Executes a snapshot immediately on [ioDispatcher] and returns the resulting archive. */
    suspend fun snapshotNow(
        reason: FlightRecorder.TriggerReason,
        detail: String? = null
    ): File? {
        if (!enabled()) return null
        if (reason != FlightRecorder.TriggerReason.MANUAL && !autoEnabled()) return null
        var stampedAtMs: Long? = null
        var previousTriggerMs: Long? = null
        val allowed =
            synchronized(stateLock) {
                val now = monotonicClockMs()
                if (isCoolingDownLocked(reason, now)) {
                    false
                } else {
                    previousTriggerMs = markTriggeredLocked(reason, now)
                    stampedAtMs = now
                    true
                }
            }
        if (!allowed) return null
        var file: File? = null
        try {
            file = captureInternal(reason, detail)
            return file
        } finally {
            if (file == null) {
                stampedAtMs?.let { rollbackCooldown(reason, it, previousTriggerMs) }
            }
        }
    }

    /** Records an event in a sliding window and fires [snapshot] once [threshold] is reached. */
    fun recordBurst(
        reason: FlightRecorder.TriggerReason,
        threshold: Int,
        windowMs: Long,
        delayMs: Long = 0L,
        detail: String? = null
    ) {
        if (!enabled()) return
        if (reason != FlightRecorder.TriggerReason.MANUAL && !autoEnabled()) return
        if (threshold <= 0) return

        val shouldTrigger =
            synchronized(stateLock) {
                val now = monotonicClockMs()
                val timestamps = burstWindows.getOrPut(reason) { ArrayDeque() }
                // Reset on backward monotonic-clock jumps or negative window durations.
                if (timestamps.isNotEmpty() && (now < timestamps.last() || windowMs < 0L)) {
                    timestamps.clear()
                }
                while (timestamps.isNotEmpty() && (now - timestamps.first()) > windowMs) {
                    timestamps.removeFirst()
                }
                timestamps.addLast(now)
                if (timestamps.size >= threshold) {
                    burstWindows.remove(reason)
                    true
                } else {
                    false
                }
            }

        if (shouldTrigger) {
            snapshot(reason, delayMs, detail)
        }
    }

    /** Cancels any pending delayed jobs scheduled for automatic (non-MANUAL) trigger reasons. */
    fun cancelPendingAutoCaptures() {
        synchronized(stateLock) {
            val iter = pendingJobs.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key != FlightRecorder.TriggerReason.MANUAL) {
                    entry.value.cancel()
                    iter.remove()
                }
            }
            burstWindows.entries.removeAll { it.key != FlightRecorder.TriggerReason.MANUAL }
        }
    }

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

    /** Deletes only `flightrec_*.zip` archives (and any cached share copies) and returns the count removed. */
    fun clearArchives(): Int {
        var deleted = 0
        val dir = dirProvider()
        if (dir != null && dir.exists()) {
            dir.listFiles { file -> isArchiveFile(file) }.orEmpty().forEach { file ->
                if (file.delete()) {
                    deleted++
                }
            }
        }
        shareCacheDirProvider()?.let { FlightRecorder.clearShareCacheDir(it) }
        return deleted
    }

    /** Cancels pending delayed jobs and clears cooldown/burst state (for unit tests). */
    @VisibleForTesting
    internal fun reset() {
        synchronized(stateLock) {
            pendingJobs.values.forEach { it.cancel() }
            pendingJobs.clear()
            lastTriggerMs.clear()
            burstWindows.clear()
        }
    }

    private fun isCoolingDownLocked(reason: FlightRecorder.TriggerReason, nowMs: Long): Boolean {
        if (reason == FlightRecorder.TriggerReason.MANUAL) return false
        val last = lastTriggerMs[reason] ?: return false
        val elapsed = nowMs - last
        return elapsed in 0L until defaultCooldownMs
    }

    private fun markTriggeredLocked(reason: FlightRecorder.TriggerReason, nowMs: Long): Long? {
        if (reason == FlightRecorder.TriggerReason.MANUAL) return null
        return lastTriggerMs.put(reason, nowMs)
    }

    private fun rollbackCooldown(
        reason: FlightRecorder.TriggerReason,
        stampedAtMs: Long,
        previousMs: Long?
    ) {
        if (reason == FlightRecorder.TriggerReason.MANUAL) return
        synchronized(stateLock) {
            if (lastTriggerMs[reason] == stampedAtMs) {
                if (previousMs == null) {
                    lastTriggerMs.remove(reason)
                } else {
                    lastTriggerMs[reason] = previousMs
                }
            }
        }
    }

    @VisibleForTesting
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

                    if (!FlightRecorder.moveFileAtomically(tmpZipFile, targetFile)) {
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
