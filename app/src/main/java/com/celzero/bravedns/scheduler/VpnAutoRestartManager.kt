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

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.VpnService
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateFormat
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.common.util.concurrent.ListenableFuture
import com.celzero.bravedns.R
import com.celzero.bravedns.receiver.NotificationActionReceiver
import com.celzero.bravedns.service.BraveVPNService
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.ui.activity.AppLockActivity
import com.celzero.bravedns.ui.activity.MiscSettingsActivity
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.Utilities
import org.koin.core.context.GlobalContext
import java.security.SecureRandom
import java.util.Date
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Coordinates scheduling, cancellation, countdown formatting, and execution of automatic VPN
 * restarts after a user-initiated stop.
 *
 * All side-effecting collaborators (clock, WorkManager, VpnService.prepare, VpnController,
 * NotificationManager) are exposed as `internal var` hooks so unit tests can exercise every
 * branch deterministically without mocking frameworks.
 */
object VpnAutoRestartManager {

    /** Supported auto-restart delay options in minutes (0 disables the feature). */
    val DURATION_OPTIONS_MINUTES = intArrayOf(0, 15, 30, 60, 120, 240, 480)

    /** Minimum interval between consecutive auto-restart attempts to prevent rapid restart loops. */
    const val MIN_COOLDOWN_MS = 60_000L

    /** Sentinel indicating [cancel] should proceed regardless of the current generation. */
    const val NO_EXPECTED_GENERATION = -1L

    /** Device-local preferences holding the one-time fallback notification restart token. */
    private const val FALLBACK_TOKEN_PREFS = "vpn_auto_restart_fallback"
    private const val KEY_FALLBACK_TOKEN = "fallback_restart_token"
    private val secureRandom = SecureRandom()

    /**
     * Stop reasons that must NOT schedule an auto-restart even when [userInitiated] is true:
     * - `bkup`: backup/restore teardown
     * - `revoked`: user revoked VPN permission or switched to another VPN app in system settings
     * - `auto-start-permission-missing` / `local-network-permission-denied`: missing OS grants
     */
    val NON_RESCHEDULABLE_REASONS =
        setOf(
            "bkup",
            "revoked",
            "auto-start-permission-missing",
            "local-network-permission-denied"
        )

    /** Deterministic outcome returned by [executeAutoRestart]. */
    enum class RestartOutcome {
        STARTED,
        SKIPPED_CANCELLED,
        SKIPPED_STALE,
        SKIPPED_PENDING_TRANSITION,
        SKIPPED_DISABLED,
        SKIPPED_ALREADY_ACTIVE,
        SKIPPED_COOLDOWN,
        ABORTED_UNSUPPORTED,
        ABORTED_LOCKDOWN,
        ABORTED_NEEDS_PERMISSION,
        FAILED_START_RESTRICTED
    }

    /**
     * Serializes all schedule state transitions, generation checks, cancellations, and execution
     * claims. This is the single lock guarding the persisted auto-restart state record.
     */
    private val scheduleLock = Any()

    /** Monotonic timestamp of the most recent [startVpn] attempt, guarded for cooldown enforcement. */
    @Volatile internal var lastAttemptMs: Long = 0L

    private val defaultEnqueueUniqueWorkAsyncRef: (Context, Int, Long, () -> Unit) -> Boolean =
        { ctx, delayMinutes, scheduledAtMs, onAsyncFailure ->
            val appCtx = ctx.applicationContext
            val submitted = submitDefaultWork(appCtx, delayMinutes, 0L, scheduledAtMs)
            if (submitted == null) {
                false
            } else {
                observeEnqueueResult(
                    appCtx,
                    submitted.operation.result,
                    onInterrupted = { cancelWorkById(appCtx, submitted.requestId) },
                    onAsyncFailure = onAsyncFailure
                )
            }
        }

    /**
     * Sentinel default implementation for the legacy 3-arg [enqueueUniqueWork] hook.
     * Declared before [enqueueUniqueWork] so Kotlin `object` `<clinit>` initializes it before
     * [enqueueUniqueWork] reads it via [defaultEnqueueUniqueWork].
     */
    private val defaultEnqueueUniqueWorkRef: (Context, Int, Long) -> Boolean =
        { ctx, delayMinutes, scheduledAtMs ->
            defaultEnqueueUniqueWorkAsyncRef(ctx, delayMinutes, scheduledAtMs) {
                // No PersistentState reference is available through the legacy 3-arg hook.
            }
        }

    // -------------------------------------------------------------------------
    // Internal test hooks (reset via resetTestHooks())
    // -------------------------------------------------------------------------

    internal var clockMs: () -> Long = defaultClockMs()
    internal var monotonicClockMs: () -> Long = defaultMonotonicClockMs()
    internal var prepareVpn: (Context) -> Intent? = defaultPrepareVpn()
    internal var hasLocalNetworkPermission: (Context) -> Boolean = defaultHasLocalNetworkPermission()
    internal var startVpn: (Context) -> Boolean = defaultStartVpn()
    internal var hasTunnel: () -> Boolean = defaultHasTunnel()
    internal var isStartInProgress: () -> Boolean = defaultIsStartInProgress()
    /**
     * Hook invoked when a WorkManager enqueue fails asynchronously after [schedule] returned on the
     * Main thread, allowing the stale persisted timestamp and notification to be rolled back.
     */
    internal var enqueueUniqueWorkAsync: (Context, Int, Long, () -> Unit) -> Boolean =
        defaultEnqueueUniqueWorkAsync()
    internal var enqueueUniqueWork: (Context, Int, Long) -> Boolean = defaultEnqueueUniqueWork()
    internal var cancelUniqueWork: (Context) -> Unit = defaultCancelUniqueWork()
    internal var showScheduledNotif: (Context, Long) -> Unit = defaultShowScheduledNotif()
    internal var showFallbackNotif: (Context) -> Unit = defaultShowFallbackNotif()
    internal var cancelNotif: (Context) -> Unit = defaultCancelNotif()

    /** Restores all test hooks and cooldown state to their production defaults. */
    internal fun resetTestHooks() {
        synchronized(scheduleLock) {
            lastAttemptMs = 0L
        }
        clockMs = defaultClockMs()
        monotonicClockMs = defaultMonotonicClockMs()
        prepareVpn = defaultPrepareVpn()
        hasLocalNetworkPermission = defaultHasLocalNetworkPermission()
        startVpn = defaultStartVpn()
        hasTunnel = defaultHasTunnel()
        isStartInProgress = defaultIsStartInProgress()
        enqueueUniqueWorkAsync = defaultEnqueueUniqueWorkAsync()
        enqueueUniqueWork = defaultEnqueueUniqueWork()
        cancelUniqueWork = defaultCancelUniqueWork()
        showScheduledNotif = defaultShowScheduledNotif()
        showFallbackNotif = defaultShowFallbackNotif()
        cancelNotif = defaultCancelNotif()
    }

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    private fun normalizeReason(reason: String): String = reason.substringBefore(':').trim()

    /**
     * Returns true iff a stop event with [reason] and [userInitiated] should arm an auto-restart
     * timer for [durationMinutes].
     */
    fun shouldScheduleOnStop(
        reason: String,
        userInitiated: Boolean,
        durationMinutes: Int
    ): Boolean {
        val normalizedReason = normalizeReason(reason)
        return userInitiated && durationMinutes > 0 && normalizedReason !in NON_RESCHEDULABLE_REASONS
    }

    /** Returns the persisted monotonic generation ID. */
    internal fun currentGeneration(persistentState: PersistentState): Long =
        synchronized(scheduleLock) { persistentState.getVpnAutoRestartState().generation }

    /** Returns the generation of the currently armed schedule, or `0L` when idle. */
    internal fun activeScheduledGeneration(persistentState: PersistentState): Long =
        synchronized(scheduleLock) {
            val state = persistentState.getVpnAutoRestartState()
            if (state.scheduledAtMs > 0L) state.generation else 0L
        }

    internal data class ObservedScheduleState(val generation: Long, val activeGeneration: Long)

    /** Atomically snapshots both the current generation and active scheduled generation under one lock. */
    internal fun observeScheduleState(persistentState: PersistentState): ObservedScheduleState =
        synchronized(scheduleLock) {
            val state = persistentState.getVpnAutoRestartState()
            ObservedScheduleState(
                generation = state.generation,
                activeGeneration = if (state.scheduledAtMs > 0L) state.generation else 0L
            )
        }

    /** Returns true iff [claimGen] is positive and still matches the current monotonic generation. */
    internal fun isAutoStartClaimValid(persistentState: PersistentState, claimGen: Long): Boolean =
        synchronized(scheduleLock) {
            claimGen > 0L && claimGen == persistentState.getVpnAutoRestartState().generation
        }

    /**
     * Evaluates a VPN stop event and schedules an auto-restart if eligible, or cancels any pending
     * schedule if the stop was revoked or the feature is disabled.
     *
     * WorkManager result observation and custom enqueue hooks run outside [scheduleLock] so
     * blocking calls on background threads cannot stall Main-thread callers (e.g.
     * `NotificationActionReceiver`).
     *
     * @return The epoch millis at which the restart is scheduled, or `0L` if not scheduled.
     */
    fun scheduleOnUserStop(
        context: Context,
        persistentState: PersistentState,
        reason: String,
        userInitiated: Boolean
    ): Long {
        val normalizedReason = normalizeReason(reason)
        val reservation =
            synchronized(scheduleLock) {
                val durationMinutes = persistentState.vpnAutoRestartMinutes
                if (!shouldScheduleOnStop(reason, userInitiated, durationMinutes)) {
                    if (
                        normalizedReason == "bkup" ||
                        normalizedReason == "revoked" ||
                        normalizedReason == "local-network-permission-denied" ||
                        durationMinutes <= 0
                    ) {
                        cancelLocked(context, persistentState, reason)
                    }
                    return 0L
                }
                reserveScheduleLocked(persistentState, durationMinutes)
            } ?: return 0L
        return enqueueAndCommit(context, persistentState, reservation)
    }

    /**
     * Advances the persisted monotonic generation ID, persists the display countdown deadline, and
     * submits the unique WorkManager job carrying [VpnAutoRestartWorker.INPUT_SCHEDULE_GENERATION].
     * On enqueue failure, advances the generation again and clears the schedule so stale or
     * unbacked timestamps are never executed or restored.
     *
     * @return The scheduled epoch millis, or `0L` if [delayMinutes] <= 0, enqueue fails, or this
     *   schedule was superseded/cancelled while enqueueing.
     */
    fun schedule(
        context: Context,
        persistentState: PersistentState,
        delayMinutes: Int
    ): Long {
        val reservation =
            synchronized(scheduleLock) {
                if (delayMinutes <= 0) {
                    cancelLocked(context, persistentState, "disabled")
                    return 0L
                }
                reserveScheduleLocked(persistentState, delayMinutes)
            } ?: return 0L
        return enqueueAndCommit(context, persistentState, reservation)
    }

    private data class SubmittedWork(val requestId: UUID, val operation: Operation)

    private data class ScheduleReservation(
        val generation: Long,
        val delayMinutes: Int,
        val scheduledAtMs: Long
    )

    private fun reserveScheduleLocked(
        persistentState: PersistentState,
        delayMinutes: Int
    ): ScheduleReservation? {
        val scheduledAtMs = clockMs() + delayMinutes * 60_000L
        val nextGen = persistentState.getVpnAutoRestartState().generation + 1L
        if (!persistentState.commitVpnAutoRestartState(nextGen, scheduledAtMs)) {
            return null
        }
        return ScheduleReservation(nextGen, delayMinutes, scheduledAtMs)
    }

    private fun enqueueAndCommit(
        context: Context,
        persistentState: PersistentState,
        reservation: ScheduleReservation
    ): Long {
        val (gen, delayMinutes, scheduledAtMs) = reservation
        val appContext = context.applicationContext
        val usingDefaultPath =
            enqueueUniqueWork === defaultEnqueueUniqueWorkRef &&
                enqueueUniqueWorkAsync === defaultEnqueueUniqueWorkAsyncRef
        val submitted: SubmittedWork?
        val enqueued: Boolean
        if (usingDefaultPath) {
            // Serialize the generation check and non-blocking WorkManager submission under
            // scheduleLock so a stale enqueue can never replace a newer request; keep blocking
            // result observation outside scheduleLock.
            submitted =
                synchronized(scheduleLock) {
                    val current = persistentState.getVpnAutoRestartState().generation
                    if (current != gen) {
                        Logger.i(
                            LOG_TAG_VPN,
                            "VpnAutoRestartManager: skipping superseded submission (gen=$gen, current=$current)"
                        )
                        return 0L
                    }
                    submitDefaultWork(appContext, delayMinutes, gen, scheduledAtMs)
                }
            enqueued =
                if (submitted == null) {
                    false
                } else {
                    observeEnqueueResult(
                        appContext,
                        submitted.operation.result,
                        onInterrupted = { cancelWorkById(appContext, submitted.requestId) },
                        onAsyncFailure = {
                            handleAsyncEnqueueFailure(
                                appContext,
                                persistentState,
                                gen,
                                submitted.requestId
                            )
                        }
                    )
                }
        } else {
            submitted = null
            val isCurrent =
                synchronized(scheduleLock) {
                    persistentState.getVpnAutoRestartState().generation == gen
                }
            if (!isCurrent) {
                Logger.i(
                    LOG_TAG_VPN,
                    "VpnAutoRestartManager: skipping superseded hook enqueue (gen=$gen)"
                )
                return 0L
            }
            val onAsyncFailure = {
                handleAsyncEnqueueFailure(appContext, persistentState, gen, null)
            }
            enqueued =
                try {
                    if (enqueueUniqueWork === defaultEnqueueUniqueWorkRef) {
                        enqueueUniqueWorkAsync(
                            context,
                            delayMinutes,
                            scheduledAtMs,
                            onAsyncFailure
                        )
                    } else {
                        enqueueUniqueWork(context, delayMinutes, scheduledAtMs)
                    }
                } catch (e: Exception) {
                    Logger.w(
                        LOG_TAG_VPN,
                        "VpnAutoRestartManager: enqueueUniqueWork failed: ${e.message}"
                    )
                    false
                }
        }
        if (!enqueued) {
            synchronized(scheduleLock) {
                val state = persistentState.getVpnAutoRestartState()
                if (state.generation == gen && state.scheduledAtMs > 0L) {
                    persistentState.commitVpnAutoRestartState(state.generation + 1L, 0L)
                    cancelUniqueWork(appContext)
                    cancelNotif(appContext)
                } else if (state.generation != gen && state.scheduledAtMs <= 0L && submitted != null) {
                    cancelWorkById(appContext, submitted.requestId)
                }
            }
            Logger.w(
                LOG_TAG_VPN,
                "VpnAutoRestartManager: clearing schedule because enqueue failed (gen=$gen)"
            )
            return 0L
        }
        synchronized(scheduleLock) {
            val state = persistentState.getVpnAutoRestartState()
            if (state.generation != gen) {
                Logger.i(
                    LOG_TAG_VPN,
                    "VpnAutoRestartManager: discarding superseded enqueue (gen=$gen, current=${state.generation})"
                )
                // Only cancel WorkManager work if no newer schedule is armed.
                if (state.scheduledAtMs <= 0L) {
                    if (submitted != null) {
                        cancelWorkById(appContext, submitted.requestId)
                    } else {
                        cancelUniqueWork(appContext)
                    }
                }
                return 0L
            }
            if (state.scheduledAtMs <= 0L) {
                Logger.i(
                    LOG_TAG_VPN,
                    "VpnAutoRestartManager: skipping notification for already-consumed schedule (gen=$gen)"
                )
                return 0L
            }
            clearFallbackToken(appContext)
            showScheduledNotif(context, scheduledAtMs)
            Logger.i(
                LOG_TAG_VPN,
                "VpnAutoRestartManager: scheduled auto-restart in ${delayMinutes}m (gen=$gen, at=$scheduledAtMs)"
            )
            return scheduledAtMs
        }
    }

    private fun handleAsyncEnqueueFailure(
        appContext: Context,
        persistentState: PersistentState,
        gen: Long,
        requestId: UUID?
    ) {
        synchronized(scheduleLock) {
            val state = persistentState.getVpnAutoRestartState()
            if (state.generation != gen) {
                Logger.i(
                    LOG_TAG_VPN,
                    "VpnAutoRestartManager: ignoring stale async enqueue failure (gen=$gen, current=${state.generation})"
                )
                if (state.scheduledAtMs <= 0L && requestId != null) {
                    cancelWorkById(appContext, requestId)
                }
                return
            }
            if (state.scheduledAtMs <= 0L) {
                return
            }
            persistentState.commitVpnAutoRestartState(state.generation + 1L, 0L)
            cancelUniqueWork(appContext)
            cancelNotif(appContext)
            Logger.w(
                LOG_TAG_VPN,
                "VpnAutoRestartManager: cleared auto-restart after async enqueue failure (gen=$gen)"
            )
        }
    }

    /**
     * Advances the persisted monotonic generation ID, clears the persisted auto-restart display
     * deadline, cancels pending WorkManager work, and dismisses the auto-restart notification.
     *
     * When [expectedGeneration] != [NO_EXPECTED_GENERATION], the cancellation is rejected if the
     * current generation does not match (including `0L` to guard the initial pre-schedule state),
     * preventing stale notification actions or racing manual starts from erasing a newer schedule.
     *
     * @return `true` if the cancel was applied, `false` if rejected as stale.
     */
    fun cancel(
        context: Context,
        persistentState: PersistentState,
        reason: String = "manual",
        expectedGeneration: Long = NO_EXPECTED_GENERATION
    ): Boolean = synchronized(scheduleLock) {
        cancelLocked(context, persistentState, reason, expectedGeneration)
    }

    private fun cancelLocked(
        context: Context,
        persistentState: PersistentState,
        reason: String = "manual",
        expectedGeneration: Long = NO_EXPECTED_GENERATION
    ): Boolean {
        val state = persistentState.getVpnAutoRestartState()
        if (expectedGeneration != NO_EXPECTED_GENERATION && state.generation != expectedGeneration) {
            Logger.i(
                LOG_TAG_VPN,
                "VpnAutoRestartManager: ignoring stale cancel (reason=$reason, expected=$expectedGeneration, current=${state.generation})"
            )
            return false
        }
        val wasScheduled = state.scheduledAtMs > 0L
        persistentState.commitVpnAutoRestartState(state.generation + 1L, 0L)
        clearFallbackToken(context)
        cancelUniqueWork(context)
        cancelNotif(context)
        if (wasScheduled) {
            Logger.i(LOG_TAG_VPN, "VpnAutoRestartManager: cancelled auto-restart (reason=$reason)")
        }
        return true
    }

    /**
     * Handles a user change to the auto-restart duration preference. Cancels any pending restart if
     * turned off (`newMinutes <= 0`), or reschedules an already-pending countdown to the new delay
     * while the VPN is off.
     */
    fun onSettingChanged(
        context: Context,
        persistentState: PersistentState,
        newMinutes: Int,
        isVpnOn: Boolean
    ) {
        val reservation =
            synchronized(scheduleLock) {
                persistentState.vpnAutoRestartMinutes = newMinutes
                val hasActiveSchedule = persistentState.getVpnAutoRestartState().scheduledAtMs > 0L
                if (newMinutes <= 0) {
                    cancelLocked(context, persistentState, "setting_off")
                    null
                } else if (!isVpnOn && hasActiveSchedule) {
                    reserveScheduleLocked(persistentState, newMinutes)
                } else {
                    null
                }
            }
        if (reservation != null) {
            enqueueAndCommit(context, persistentState, reservation)
        }
    }

    /** Returns milliseconds remaining until the scheduled auto-restart, or `0L` if none. */
    fun getRemainingMs(persistentState: PersistentState): Long {
        val target = persistentState.getVpnAutoRestartScheduledAtMs()
        if (target <= 0L) return 0L
        return (target - clockMs()).coerceAtLeast(0L)
    }

    /** Formats [remainingMs] into a compact human-readable duration (e.g. `"2h"`, `"1h 30m"`, `"45m"`, `"< 1m"`). */
    fun formatRemainingShort(remainingMs: Long): String {
        if (remainingMs < 60_000L) return "< 1m"
        val totalMinutes = remainingMs / 60_000L
        val hours = totalMinutes / 60L
        val mins = totalMinutes % 60L
        return when {
            hours > 0L && mins > 0L -> "${hours}h ${mins}m"
            hours > 0L -> "${hours}h"
            else -> "${mins}m"
        }
    }

    /**
     * Executes a scheduled auto-restart after validating schedule freshness, preference state,
     * active tunnel state, cooldown window, VPN permission, and foreground-service start ability.
     */
    fun executeAutoRestart(
        context: Context,
        persistentState: PersistentState,
        workerGen: Long = 0L
    ): RestartOutcome {
        synchronized(scheduleLock) {
            val state = persistentState.getVpnAutoRestartState()
            // 0. Reject stale workers (including wall-clock rollback where scheduledAtMs repeats).
            if (workerGen <= 0L || workerGen != state.generation) {
                Logger.i(
                    LOG_TAG_VPN,
                    "VpnAutoRestartManager: skipping stale worker (workerGen=$workerGen, current=${state.generation})"
                )
                return RestartOutcome.SKIPPED_STALE
            }

            // 1. Check whether a schedule is still active
            if (state.scheduledAtMs <= 0L) {
                cancelNotif(context)
                return RestartOutcome.SKIPPED_CANCELLED
            }

            // 2. Consume the schedule and clear the countdown notification while keeping
            //    generation == workerGen as the active auto-start claim generation.
            persistentState.commitVpnAutoRestartState(state.generation, 0L)
            cancelNotif(context)

            // 4. Verify the preference is still enabled
            if (persistentState.vpnAutoRestartMinutes <= 0) {
                return RestartOutcome.SKIPPED_DISABLED
            }

            // 5. Avoid restarting if the VPN is already running or a start command is in progress
            if (hasTunnel() || isStartInProgress()) {
                return RestartOutcome.SKIPPED_ALREADY_ACTIVE
            }

            // 6. Enforce cooldown between consecutive restart attempts using a monotonic clock
            val nowMono = monotonicClockMs()
            if (lastAttemptMs > 0L && (nowMono - lastAttemptMs) in 0 until MIN_COOLDOWN_MS) {
                return RestartOutcome.SKIPPED_COOLDOWN
            }

            // 7. Verify VPN consent / Always-On lockdown / device support / API 37 local network grant
            val prepareIntent =
                try {
                    prepareVpn(context)
                } catch (_: NullPointerException) {
                    return RestartOutcome.ABORTED_UNSUPPORTED
                } catch (_: IllegalStateException) {
                    return RestartOutcome.ABORTED_LOCKDOWN
                }
            if (prepareIntent != null) {
                showFallbackNotif(context)
                return RestartOutcome.ABORTED_NEEDS_PERMISSION
            }
            if (!hasLocalNetworkPermission(context)) {
                Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: local network permission missing")
                showFallbackNotif(context)
                return RestartOutcome.ABORTED_NEEDS_PERMISSION
            }

            // Record monotonic attempt timestamp and keep scheduleLock held across startVpn(context)
            // dispatch so a concurrent user stop (S2) cannot race in and be cancelled/restarted by S1.
            lastAttemptMs = nowMono

            // 8. Dispatch VPN service start under scheduleLock; post tap-to-restart fallback if restricted
            val started =
                try {
                    startVpn(context)
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: startVpn failed: ${e.message}")
                    false
                }
            if (!started) {
                Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: startVpn returned false")
                if (persistentState.getVpnAutoRestartState().scheduledAtMs <= 0L) {
                    showFallbackNotif(context)
                }
                return RestartOutcome.FAILED_START_RESTRICTED
            }

            // 9. Success
            return RestartOutcome.STARTED
        }
    }

    // -------------------------------------------------------------------------
    // Default production hook implementations
    // -------------------------------------------------------------------------

    private fun defaultClockMs(): () -> Long = { System.currentTimeMillis() }

    private fun defaultMonotonicClockMs(): () -> Long = { SystemClock.elapsedRealtime() }

    private fun defaultPrepareVpn(): (Context) -> Intent? = { VpnService.prepare(it) }

    private fun defaultHasLocalNetworkPermission(): (Context) -> Boolean = { ctx ->
        if (Utilities.isAtleast37()) {
            checkLocalNetworkPermission(ctx)
        } else {
            true
        }
    }

    @RequiresApi(Build.VERSION_CODES.CINNAMON_BUN)
    private fun checkLocalNetworkPermission(ctx: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.ACCESS_LOCAL_NETWORK
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun defaultStartVpn(): (Context) -> Boolean = {
        VpnController.start(it, autoAttempt = true)
    }

    private fun defaultHasTunnel(): () -> Boolean = { VpnController.hasTunnel() }

    private fun defaultIsStartInProgress(): () -> Boolean = {
        VpnController.isStartCommandInProgress()
    }

    private fun defaultEnqueueUniqueWork(): (Context, Int, Long) -> Boolean = defaultEnqueueUniqueWorkRef

    private fun defaultEnqueueUniqueWorkAsync(): (Context, Int, Long, () -> Unit) -> Boolean =
        defaultEnqueueUniqueWorkAsyncRef

    private fun submitDefaultWork(
        appCtx: Context,
        delayMinutes: Int,
        generation: Long,
        scheduledAtMs: Long
    ): SubmittedWork? {
        return try {
            val req =
                OneTimeWorkRequestBuilder<VpnAutoRestartWorker>()
                    .setInitialDelay(delayMinutes.toLong(), TimeUnit.MINUTES)
                    .addTag(VpnAutoRestartWorker.WORK_TAG)
                    .setInputData(
                        workDataOf(
                            VpnAutoRestartWorker.INPUT_SCHEDULE_GENERATION to generation,
                            VpnAutoRestartWorker.KEY_SCHEDULED_AT_MS to scheduledAtMs
                        )
                    )
                    .build()
            val op: Operation =
                WorkManager.getInstance(appCtx)
                    .enqueueUniqueWork(
                        VpnAutoRestartWorker.WORK_NAME,
                        ExistingWorkPolicy.REPLACE,
                        req
                    )
            SubmittedWork(req.id, op)
        } catch (e: Exception) {
            Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: enqueueUniqueWork failed: ${e.message}")
            null
        }
    }

    private fun cancelWorkById(appCtx: Context, requestId: UUID) {
        try {
            WorkManager.getInstance(appCtx).cancelWorkById(requestId)
        } catch (e: Exception) {
            Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: cancelWorkById failed: ${e.message}")
        }
    }

    /**
     * Observes the asynchronous WorkManager [Operation.getResult] future. On background threads,
     * awaits completion synchronously so failures prevent persisting `scheduledAtMs`. On the Main
     * thread, attaches a listener to avoid blocking UI work and invokes [onAsyncFailure] if the
     * Room write fails asynchronously.
     */
    internal fun observeEnqueueResult(
        appCtx: Context,
        resultFuture: ListenableFuture<Operation.State.SUCCESS>,
        onInterrupted: () -> Unit = {},
        onAsyncFailure: () -> Unit
    ): Boolean {
        return if (Looper.myLooper() != Looper.getMainLooper()) {
            try {
                resultFuture.get()
                true
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                Logger.w(
                    LOG_TAG_VPN,
                    "VpnAutoRestartManager: enqueueUniqueWork interrupted: ${e.message}"
                )
                onInterrupted()
                false
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: enqueueUniqueWork failed: ${e.message}")
                false
            }
        } else {
            resultFuture.addListener(
                {
                    try {
                        resultFuture.get()
                    } catch (e: Exception) {
                        Logger.w(
                            LOG_TAG_VPN,
                            "VpnAutoRestartManager: enqueueUniqueWork failed asynchronously: ${e.message}"
                        )
                        onAsyncFailure()
                    }
                },
                ContextCompat.getMainExecutor(appCtx)
            )
            true
        }
    }

    private fun defaultCancelUniqueWork(): (Context) -> Unit = { ctx ->
        try {
            WorkManager.getInstance(ctx.applicationContext)
                .cancelUniqueWork(VpnAutoRestartWorker.WORK_NAME)
        } catch (e: Exception) {
            Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: cancelUniqueWork failed: ${e.message}")
        }
    }

    /**
     * Matches `BraveVPNService.isAppLockEnabled()`: disabled on TV devices, otherwise enabled when
     * biometric app lock is configured.
     */
    internal fun isAppLockEnabled(context: Context, persistentState: PersistentState): Boolean {
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        if (uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) {
            return false
        }
        return MiscSettingsActivity.BioMetricType.fromValue(persistentState.biometricAuthType)
            .enabled()
    }

    private fun isAppLockEnabled(context: Context): Boolean {
        val ps = GlobalContext.getOrNull()?.getOrNull<PersistentState>() ?: return true
        return isAppLockEnabled(context, ps)
    }

    private fun defaultShowScheduledNotif(): (Context, Long) -> Unit = { ctx, scheduledAtMs ->
        try {
            val scheduleGen =
                synchronized(scheduleLock) {
                    val ps = GlobalContext.getOrNull()?.getOrNull<PersistentState>()
                    if (ps != null) {
                        val state = ps.getVpnAutoRestartState()
                        if (state.scheduledAtMs > 0L) state.generation else 0L
                    } else {
                        val prefs =
                            ctx.applicationContext.getSharedPreferences(
                                PersistentState.VPN_AUTO_RESTART_STATE_PREFS,
                                Context.MODE_PRIVATE
                            )
                        val scheduled =
                            prefs.getLong(PersistentState.VPN_AUTO_RESTART_SCHEDULED_AT_MS, 0L)
                        if (scheduled > 0L) {
                            prefs.getLong(PersistentState.VPN_AUTO_RESTART_GENERATION, 0L)
                        } else {
                            0L
                        }
                    }
                }
            if (scheduleGen <= 0L) {
                Logger.w(
                    LOG_TAG_VPN,
                    "VpnAutoRestartManager: skipping scheduled notif with no active generation"
                )
            } else {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (nm != null) {
                    ensureMainChannel(ctx, nm)
                    val scheduledTimeText = DateFormat.getTimeFormat(ctx).format(Date(scheduledAtMs))
                    val openIntent =
                        PendingIntent.getActivity(
                            ctx,
                            Constants.NOTIF_ID_VPN_AUTO_RESTART,
                            Intent(ctx, AppLockActivity::class.java),
                            immutablePendingIntentFlags()
                        )
                    val restartNowIntent =
                        PendingIntent.getActivity(
                            ctx,
                            Constants.NOTIF_ID_VPN_AUTO_RESTART + 1,
                            Intent(ctx, AppLockActivity::class.java).apply {
                                putExtra(
                                    Constants.NOTIFICATION_ACTION,
                                    Constants.NOTIF_ACTION_RESTART_VPN_NOW
                                )
                                putExtra(
                                    VpnAutoRestartWorker.INPUT_SCHEDULE_GENERATION,
                                    scheduleGen
                                )
                                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            },
                            immutablePendingIntentFlags()
                        )
                    val builder =
                        NotificationCompat.Builder(ctx, BraveVPNService.MAIN_CHANNEL_ID)
                            .setSmallIcon(R.drawable.ic_notification_icon)
                            .setContentTitle(ctx.getString(R.string.notif_auto_restart_title))
                            .setContentText(
                                ctx.getString(R.string.notif_auto_restart_text, scheduledTimeText)
                            )
                            .setWhen(scheduledAtMs)
                            .setShowWhen(true)
                            .setPriority(NotificationCompat.PRIORITY_LOW)
                            .setOngoing(true)
                            .setSilent(true)
                            .setOnlyAlertOnce(true)
                            .setContentIntent(openIntent)
                            .addAction(
                                0,
                                ctx.getString(R.string.notif_auto_restart_action_now),
                                restartNowIntent
                            )
                    // Mirror BraveVPNService's app-lock rule: omit direct broadcast actions while
                    // app lock is enabled (Restart Now still routes through AppLockActivity).
                    if (!isAppLockEnabled(ctx)) {
                        val cancelIntent =
                            PendingIntent.getBroadcast(
                                ctx,
                                Constants.NOTIF_ID_VPN_AUTO_RESTART + 2,
                                Intent(ctx, NotificationActionReceiver::class.java).apply {
                                    putExtra(
                                        Constants.NOTIFICATION_ACTION,
                                        Constants.NOTIF_ACTION_CANCEL_AUTO_RESTART
                                    )
                                    putExtra(
                                        VpnAutoRestartWorker.INPUT_SCHEDULE_GENERATION,
                                        scheduleGen
                                    )
                                },
                                immutablePendingIntentFlags()
                            )
                        builder.addAction(
                            0,
                            ctx.getString(R.string.notif_auto_restart_action_cancel),
                            cancelIntent
                        )
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        builder.setUsesChronometer(true).setChronometerCountDown(true)
                    }
                    val notif = builder.build()
                    nm.notify(Constants.NOTIF_ID_VPN_AUTO_RESTART, notif)
                }
            }
        } catch (e: Exception) {
            Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: showScheduledNotif failed: ${e.message}")
        }
    }

    /**
     * Generates and persists a one-time cryptographically random negative token (`<= -2L`) for
     * the fallback notification's restart intent so exported `AppLockActivity` cannot be spoofed
     * with a well-known constant.
     */
    internal fun issueFallbackToken(context: Context): Long {
        val magnitude = secureRandom.nextLong() and 0x3FFF_FFFF_FFFF_FFFFL
        val token = -(magnitude + 2L)
        synchronized(scheduleLock) {
            context.applicationContext
                .getSharedPreferences(FALLBACK_TOKEN_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_FALLBACK_TOKEN, token)
                .commit()
        }
        return token
    }

    /**
     * Validates and atomically consumes a one-time fallback notification restart token.
     *
     * @return `true` iff [token] matches the persisted unconsumed fallback token.
     */
    internal fun consumeFallbackToken(context: Context, token: Long): Boolean {
        if (token >= -1L) return false
        synchronized(scheduleLock) {
            val prefs =
                context.applicationContext.getSharedPreferences(
                    FALLBACK_TOKEN_PREFS,
                    Context.MODE_PRIVATE
                )
            val stored = prefs.getLong(KEY_FALLBACK_TOKEN, 0L)
            if (stored != token) return false
            prefs.edit().remove(KEY_FALLBACK_TOKEN).commit()
            return true
        }
    }

    private fun clearFallbackToken(context: Context) {
        runCatching {
            context.applicationContext
                .getSharedPreferences(FALLBACK_TOKEN_PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_FALLBACK_TOKEN)
                .commit()
        }
    }

    private fun defaultShowFallbackNotif(): (Context) -> Unit = { ctx ->
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm != null) {
                ensureMainChannel(ctx, nm)
                val fallbackToken = issueFallbackToken(ctx)
                val openIntent =
                    PendingIntent.getActivity(
                        ctx,
                        Constants.NOTIF_ID_VPN_AUTO_RESTART + 3,
                        Intent(ctx, AppLockActivity::class.java).apply {
                            putExtra(
                                Constants.NOTIFICATION_ACTION,
                                Constants.NOTIF_ACTION_RESTART_VPN_NOW
                            )
                            putExtra(
                                VpnAutoRestartWorker.KEY_SCHEDULED_AT_MS,
                                fallbackToken
                            )
                            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        },
                        immutablePendingIntentFlags()
                    )
                val notif =
                    NotificationCompat.Builder(ctx, BraveVPNService.MAIN_CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_notification_icon)
                        .setContentTitle(ctx.getString(R.string.notif_auto_restart_fallback_title))
                        .setContentText(ctx.getString(R.string.notif_auto_restart_fallback_text))
                        .setPriority(NotificationCompat.PRIORITY_LOW)
                        .setAutoCancel(true)
                        .setContentIntent(openIntent)
                        .build()
                nm.notify(Constants.NOTIF_ID_VPN_AUTO_RESTART, notif)
            }
        } catch (e: Exception) {
            Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: showFallbackNotif failed: ${e.message}")
        }
    }

    private fun defaultCancelNotif(): (Context) -> Unit = { ctx ->
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(Constants.NOTIF_ID_VPN_AUTO_RESTART)
        } catch (e: Exception) {
            Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: cancelNotif failed: ${e.message}")
        }
    }

    private fun ensureMainChannel(ctx: Context, nm: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (nm.getNotificationChannel(BraveVPNService.MAIN_CHANNEL_ID) != null) return
        val name: CharSequence = ctx.getString(R.string.notif_channel_vpn_notification)
        val channel =
            NotificationChannel(
                BraveVPNService.MAIN_CHANNEL_ID,
                name,
                NotificationManager.IMPORTANCE_LOW
            )
        channel.description = ctx.getString(R.string.notif_channel_desc_vpn_notification)
        nm.createNotificationChannel(channel)
    }

    private fun immutablePendingIntentFlags(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
    }
}
