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
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.Utilities
import java.util.Date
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
        SKIPPED_DISABLED,
        SKIPPED_ALREADY_ACTIVE,
        SKIPPED_COOLDOWN,
        ABORTED_UNSUPPORTED,
        ABORTED_LOCKDOWN,
        ABORTED_NEEDS_PERMISSION,
        FAILED_START_RESTRICTED
    }

    /** Serializes schedule state transitions, cancellation, token validation, and execution claims. */
    private val scheduleLock = Any()

    /** Monotonic timestamp of the most recent [startVpn] attempt, guarded for cooldown enforcement. */
    @Volatile internal var lastAttemptMs: Long = 0L

    // -------------------------------------------------------------------------
    // Internal test hooks (reset via resetTestHooks())
    // -------------------------------------------------------------------------

    internal var clockMs: () -> Long = defaultClockMs()
    internal var monotonicClockMs: () -> Long = defaultMonotonicClockMs()
    internal var prepareVpn: (Context) -> Intent? = defaultPrepareVpn()
    internal var hasLocalNetworkPermission: (Context) -> Boolean = defaultHasLocalNetworkPermission()
    internal var startVpn: (Context) -> Boolean = defaultStartVpn()
    internal var hasTunnel: () -> Boolean = defaultHasTunnel()
    internal var isActivationRequested: () -> Boolean = defaultIsActivationRequested()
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
        isActivationRequested = defaultIsActivationRequested()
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

    /**
     * Returns true iff a stop event with [reason] and [userInitiated] should arm an auto-restart
     * timer for [durationMinutes].
     */
    fun shouldScheduleOnStop(
        reason: String,
        userInitiated: Boolean,
        durationMinutes: Int
    ): Boolean {
        return userInitiated && durationMinutes > 0 && reason !in NON_RESCHEDULABLE_REASONS
    }

    /**
     * Evaluates a VPN stop event and schedules an auto-restart if eligible, or cancels any pending
     * schedule if the stop was revoked or the feature is disabled.
     *
     * @return The epoch millis at which the restart is scheduled, or `0L` if not scheduled.
     */
    fun scheduleOnUserStop(
        context: Context,
        persistentState: PersistentState,
        reason: String,
        userInitiated: Boolean
    ): Long = synchronized(scheduleLock) {
        val durationMinutes = persistentState.vpnAutoRestartMinutes
        if (!shouldScheduleOnStop(reason, userInitiated, durationMinutes)) {
            if (
                reason == "revoked" ||
                reason == "local-network-permission-denied" ||
                durationMinutes <= 0
            ) {
                cancel(context, persistentState, reason)
            }
            return 0L
        }
        return schedule(context, persistentState, durationMinutes)
    }

    /**
     * Enqueues the unique WorkManager job, then persists a target timestamp [delayMinutes] from
     * now and posts the silent ongoing countdown notification only if enqueue succeeds.
     *
     * @return The scheduled epoch millis, or `0L` if [delayMinutes] <= 0 or enqueue fails.
     */
    fun schedule(
        context: Context,
        persistentState: PersistentState,
        delayMinutes: Int
    ): Long = synchronized(scheduleLock) {
        if (delayMinutes <= 0) {
            cancel(context, persistentState, "disabled")
            return 0L
        }
        val scheduledAtMs = clockMs() + delayMinutes * 60_000L
        val appContext = context.applicationContext
        val onAsyncFailure = {
            cancel(
                appContext,
                persistentState,
                reason = "enqueue_failed",
                expectedScheduledAtMs = scheduledAtMs
            )
            Unit
        }
        val enqueued =
            try {
                if (enqueueUniqueWork === defaultEnqueueUniqueWorkRef) {
                    enqueueUniqueWorkAsync(context, delayMinutes, scheduledAtMs, onAsyncFailure)
                } else {
                    enqueueUniqueWork(context, delayMinutes, scheduledAtMs)
                }
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: enqueueUniqueWork failed: ${e.message}")
                false
            }
        if (!enqueued) {
            Logger.w(
                LOG_TAG_VPN,
                "VpnAutoRestartManager: skipping schedule persistence because enqueue failed"
            )
            return 0L
        }
        persistentState.setVpnAutoRestartScheduledAtMs(scheduledAtMs)
        showScheduledNotif(context, scheduledAtMs)
        Logger.i(
            LOG_TAG_VPN,
            "VpnAutoRestartManager: scheduled auto-restart in ${delayMinutes}m (at=$scheduledAtMs)"
        )
        return scheduledAtMs
    }

    /**
     * Clears any persisted auto-restart timestamp, cancels pending WorkManager work, and dismisses
     * the auto-restart notification.
     *
     * When [expectedScheduledAtMs] > 0, the cancellation is rejected if the active schedule does
     * not match, preventing stale notification actions from erasing a newer countdown.
     *
     * @return `true` if the cancel was applied, `false` if rejected as stale.
     */
    fun cancel(
        context: Context,
        persistentState: PersistentState,
        reason: String = "manual",
        expectedScheduledAtMs: Long = 0L
    ): Boolean = synchronized(scheduleLock) {
        val currentScheduledAt = persistentState.getVpnAutoRestartScheduledAtMs()
        if (expectedScheduledAtMs > 0L && currentScheduledAt != expectedScheduledAtMs) {
            Logger.i(
                LOG_TAG_VPN,
                "VpnAutoRestartManager: ignoring stale cancel (reason=$reason, expected=$expectedScheduledAtMs, current=$currentScheduledAt)"
            )
            return false
        }
        val wasScheduled = currentScheduledAt > 0L
        persistentState.setVpnAutoRestartScheduledAtMs(0L)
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
    ) = synchronized(scheduleLock) {
        persistentState.vpnAutoRestartMinutes = newMinutes
        if (newMinutes <= 0) {
            cancel(context, persistentState, "setting_off")
        } else if (!isVpnOn && persistentState.getVpnAutoRestartScheduledAtMs() > 0L) {
            schedule(context, persistentState, newMinutes)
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
        expectedScheduledAtMs: Long = 0L
    ): RestartOutcome {
        synchronized(scheduleLock) {
            // 1. Check whether a schedule is still active
            val currentScheduledAt = persistentState.getVpnAutoRestartScheduledAtMs()
            if (currentScheduledAt <= 0L) {
                cancelNotif(context)
                return RestartOutcome.SKIPPED_CANCELLED
            }

            // 2. Reject stale workers superseded by a newer schedule without clearing the newer timestamp
            if (expectedScheduledAtMs > 0L && currentScheduledAt != expectedScheduledAtMs) {
                return RestartOutcome.SKIPPED_STALE
            }

            // 3. Consume the schedule and clear the countdown notification
            persistentState.setVpnAutoRestartScheduledAtMs(0L)
            cancelNotif(context)

            // 4. Verify the preference is still enabled
            if (persistentState.vpnAutoRestartMinutes <= 0) {
                return RestartOutcome.SKIPPED_DISABLED
            }

            // 5. Avoid restarting if the VPN is already running or requested
            if (hasTunnel() || isActivationRequested()) {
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

            // Record monotonic attempt timestamp before releasing the lock to call startVpn
            lastAttemptMs = nowMono
        }

        // 8. Attempt to start the VPN service outside scheduleLock; post tap-to-restart fallback if restricted
        val started =
            try {
                startVpn(context)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: startVpn failed: ${e.message}")
                false
            }
        if (!started) {
            Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: startVpn returned false")
            synchronized(scheduleLock) {
                if (persistentState.getVpnAutoRestartScheduledAtMs() <= 0L) {
                    showFallbackNotif(context)
                }
            }
            return RestartOutcome.FAILED_START_RESTRICTED
        }

        // 9. Success
        return RestartOutcome.STARTED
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

    private fun defaultIsActivationRequested(): () -> Boolean = {
        VpnController.state().activationRequested
    }

    private val defaultEnqueueUniqueWorkRef: (Context, Int, Long) -> Boolean = { ctx, delayMinutes, scheduledAtMs ->
        defaultEnqueueUniqueWorkAsync()(ctx, delayMinutes, scheduledAtMs) {
            // No PersistentState reference is available through the legacy 3-arg hook.
        }
    }

    private fun defaultEnqueueUniqueWork(): (Context, Int, Long) -> Boolean = defaultEnqueueUniqueWorkRef

    private fun defaultEnqueueUniqueWorkAsync(): (Context, Int, Long, () -> Unit) -> Boolean =
        { ctx, delayMinutes, scheduledAtMs, onAsyncFailure ->
            try {
                val appCtx = ctx.applicationContext
                val req =
                    OneTimeWorkRequestBuilder<VpnAutoRestartWorker>()
                        .setInitialDelay(delayMinutes.toLong(), TimeUnit.MINUTES)
                        .addTag(VpnAutoRestartWorker.WORK_TAG)
                        .setInputData(
                            workDataOf(VpnAutoRestartWorker.KEY_SCHEDULED_AT_MS to scheduledAtMs)
                        )
                        .build()
                val op: Operation =
                    WorkManager.getInstance(appCtx)
                        .enqueueUniqueWork(
                            VpnAutoRestartWorker.WORK_NAME,
                            ExistingWorkPolicy.REPLACE,
                            req
                        )
                observeEnqueueResult(appCtx, op.result, onAsyncFailure)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: enqueueUniqueWork failed: ${e.message}")
                false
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
                cancelUniqueWork(appCtx)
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

    private fun defaultShowScheduledNotif(): (Context, Long) -> Unit = { ctx, scheduledAtMs ->
        try {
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
                            putExtra(VpnAutoRestartWorker.KEY_SCHEDULED_AT_MS, scheduledAtMs)
                            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        },
                        immutablePendingIntentFlags()
                    )
                val cancelIntent =
                    PendingIntent.getBroadcast(
                        ctx,
                        Constants.NOTIF_ID_VPN_AUTO_RESTART + 2,
                        Intent(ctx, NotificationActionReceiver::class.java).apply {
                            putExtra(
                                Constants.NOTIFICATION_ACTION,
                                Constants.NOTIF_ACTION_CANCEL_AUTO_RESTART
                            )
                            putExtra(VpnAutoRestartWorker.KEY_SCHEDULED_AT_MS, scheduledAtMs)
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
                        .addAction(
                            0,
                            ctx.getString(R.string.notif_auto_restart_action_cancel),
                            cancelIntent
                        )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    builder.setUsesChronometer(true).setChronometerCountDown(true)
                }
                val notif = builder.build()
                nm.notify(Constants.NOTIF_ID_VPN_AUTO_RESTART, notif)
            }
        } catch (e: Exception) {
            Logger.w(LOG_TAG_VPN, "VpnAutoRestartManager: showScheduledNotif failed: ${e.message}")
        }
    }

    private fun defaultShowFallbackNotif(): (Context) -> Unit = { ctx ->
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm != null) {
                ensureMainChannel(ctx, nm)
                val openIntent =
                    PendingIntent.getActivity(
                        ctx,
                        Constants.NOTIF_ID_VPN_AUTO_RESTART,
                        Intent(ctx, AppLockActivity::class.java),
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
