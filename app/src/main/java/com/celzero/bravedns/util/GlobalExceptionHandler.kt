/*
 * Copyright 2025 RethinkDNS and its authors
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

import com.celzero.bravedns.util.Logger.LOG_TAG_APP
import android.content.Context
import com.celzero.bravedns.scheduler.EnhancedBugReport
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.util.Utilities.isFdroidFlavour
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.lang.ref.WeakReference
import kotlin.system.exitProcess

/**
 * Global Exception Handler for catching all uncaught exceptions
 * and reporting them to Firebase Analytics/Crashlytics
 */
class GlobalExceptionHandler private constructor(
    private val defaultHandler: Thread.UncaughtExceptionHandler?,
    contextRef: Context?
) : Thread.UncaughtExceptionHandler, KoinComponent {

    private val contextRef: WeakReference<Context>? = contextRef?.let { WeakReference(it) }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val persistentState by inject<PersistentState>()
    companion object {
        private const val MAX_CAUSE_DEPTH = 5
        private const val BYTES_PER_MB = 1024L * 1024L
        private var instance: GlobalExceptionHandler? = null

        internal data class OomSnapshot(
            val heapUsedMb: Long,
            val heapTotalMb: Long,
            val heapMaxMb: Long,
            val activeThreads: Int
        ) {
            fun formatLine(): String =
                "OOM diagnostics: heapUsedMB=$heapUsedMb, heapTotalMB=$heapTotalMb, heapMaxMB=$heapMaxMb, activeThreads=$activeThreads"
        }

        internal fun isOutOfMemoryError(throwable: Throwable?): Boolean {
            var cur = throwable
            var depth = 0
            while (cur != null && depth <= MAX_CAUSE_DEPTH) {
                if (cur is OutOfMemoryError) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        internal fun collectOomSnapshot(throwable: Throwable): OomSnapshot? {
            if (!isOutOfMemoryError(throwable)) return null
            return try {
                val rt = Runtime.getRuntime()
                val totalMem = rt.totalMemory()
                val freeMem = rt.freeMemory()
                val maxMem = rt.maxMemory()
                OomSnapshot(
                    heapUsedMb = (totalMem - freeMem) / BYTES_PER_MB,
                    heapTotalMb = totalMem / BYTES_PER_MB,
                    heapMaxMb = maxMem / BYTES_PER_MB,
                    activeThreads = Thread.activeCount()
                )
            } catch (_: Throwable) {
                null
            }
        }

        internal fun collectOomDiagnostics(throwable: Throwable): String? =
            collectOomSnapshot(throwable)?.formatLine()

        /**
         * Initialize the global exception handler
         * This should be called early in the application lifecycle
         */
        fun initialize(ctx: Context) {
            if (instance != null) {
                Logger.w(LOG_TAG_APP, "err-handler already initialized")
                return
            }

            val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
            instance = GlobalExceptionHandler(defaultHandler, ctx.applicationContext)
            Thread.setDefaultUncaughtExceptionHandler(instance)

            Logger.i(LOG_TAG_APP, "err-handler initialized successfully")
        }

        /**
         * Get the current instance of the global exception handler
         */
        fun getInstance(): GlobalExceptionHandler? = instance
    }

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        try {
            val oomSnapshot = collectOomSnapshot(throwable)
            val oomDiag = oomSnapshot?.formatLine()
            val exception = Logger.throwableToException(throwable)
            Logger.e(LOG_TAG_APP, "uncaught exception in thread ${thread.name}", exception)

            // Report to Firebase if available
            reportToFirebase(exception, oomSnapshot, oomDiag)

            // Add some custom context information
            logExceptionContext(thread, exception, oomDiag)

        } catch (t: Throwable) {
            try {
                Logger.e(LOG_TAG_APP, "err while handling uncaught exception", Logger.throwableToException(t))
            } catch (_: Throwable) {
                // Best-effort under OOM; defaultHandler must still execute in finally.
            }
        } finally {
            // Call the default handler to ensure proper app termination
            defaultHandler?.uncaughtException(thread, throwable) ?: run {
                // If no default handler, terminate the process
                Logger.e(LOG_TAG_APP, "no default exception handler found, terminating process")
                exitProcess(1)
            }
        }
    }

    /**
     * Report the uncaught exception to Firebase
     */
    private fun reportToFirebase(exception: Exception, oomSnapshot: OomSnapshot?, oomDiag: String?) {
        if (isFdroidFlavour()) return

        try {
            if (oomSnapshot != null) {
                try {
                    FirebaseErrorReporting.setCustomKey("oom_heap_used_mb", oomSnapshot.heapUsedMb.toString())
                    FirebaseErrorReporting.setCustomKey("oom_heap_total_mb", oomSnapshot.heapTotalMb.toString())
                    FirebaseErrorReporting.setCustomKey("oom_heap_max_mb", oomSnapshot.heapMaxMb.toString())
                    FirebaseErrorReporting.setCustomKey("oom_active_threads", oomSnapshot.activeThreads.toString())
                    oomDiag?.let { FirebaseErrorReporting.log(it) }
                } catch (_: Throwable) {
                    // Best-effort diagnostics; never block recording the exception.
                }
            }
            FirebaseErrorReporting.recordException(exception)
        } catch (t: Throwable) {
            // Firebase might not be available in all build variants (e.g., fdroid)
            Logger.w(LOG_TAG_APP, "crashlytics reporting not available: ${t.message}")
        }
    }

    /**
     * Log additional context information about the exception
     */
    private fun logExceptionContext(thread: Thread, exception: Throwable, oomDiag: String?) {
        try {
            val stackTrace = exception.stackTraceToString()
            val threadInfo = "Thread: ${thread.name} (State: ${thread.state})"

            val stringBuilder = StringBuilder()
            stringBuilder.appendLine("---Uncaught Exception ${thread.name}---")
            stringBuilder.appendLine("Date: ${Utilities.convertLongToTime(System.currentTimeMillis(),
                Constants.TIME_FORMAT_3)}")
            stringBuilder.appendLine("App version: ${persistentState.appVersion}")
            stringBuilder.appendLine("Exception Type: ${exception.javaClass.name}")
            stringBuilder.appendLine("Exception Message: ${exception.message}")
            stringBuilder.appendLine(threadInfo)
            if (oomDiag != null) {
                stringBuilder.appendLine(oomDiag)
            }
            stringBuilder.appendLine("Stack Trace:")
            stringBuilder.appendLine(stackTrace)
            stringBuilder.appendLine("--------------------------------------------")
            val msg = stringBuilder.toString()

            // Log cause chain if available
            var cause = exception.cause
            var causeLevel = 1
            while (cause != null && causeLevel <= 5) { // Limit to 5 levels to avoid infinite loops
                Logger.e(LOG_TAG_APP, "caused by (level $causeLevel): ${cause.javaClass.name}: ${cause.message}")
                cause = cause.cause
                causeLevel++
            }
            val ex = Logger.throwableToException(exception)
            Logger.crash(LOG_TAG_APP, msg, ex)

            // Try to write logs to file with context
            writeLogsToFileWithFallback(msg)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_APP, "err while logging exception context", e)
        }
    }

    /**
     * Attempt to write logs to file with fallback options when context is unavailable
     */
    private fun writeLogsToFileWithFallback(msg: String) {
        scope.launch {
            try {
                // First try: get context from WeakReference
                val context = contextRef?.get()
                if (context != null) {
                    val token = persistentState.firebaseUserToken
                    EnhancedBugReport.writeLogsToFile(context, token, msg)
                    Logger.i(LOG_TAG_APP, "crash logs written to file successfully")
                    return@launch
                }

                // Fallback: log warning and ensure the crash info is at least logged
                Logger.w(
                    LOG_TAG_APP,
                    "context is null or has been garbage collected during crash handling"
                )
                Logger.w(LOG_TAG_APP, "attempting to preserve crash info in system logs")

                // Additional fallback: try to write to standard error as last resort
                try {
                    System.err.println("=== CRITICAL CRASH INFO (Context Unavailable) ===")
                    System.err.println(msg)
                    System.err.println("=== END CRITICAL CRASH INFO ===")
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_APP, "failed to write crash info to stderr", e)
                }

            } catch (e: Exception) {
                Logger.e(LOG_TAG_APP, "err in writeLogsToFileWithFallback", e)
            }
        }
    }
}
