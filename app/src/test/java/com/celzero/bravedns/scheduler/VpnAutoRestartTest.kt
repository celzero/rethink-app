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

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Resources
import android.os.Looper
import androidx.lifecycle.Observer
import com.celzero.bravedns.receiver.NotificationActionReceiver
import com.celzero.bravedns.scheduler.VpnAutoRestartManager.RestartOutcome
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.ui.activity.AppLockActivity
import com.celzero.bravedns.util.Constants
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.spyk
import io.mockk.unmockkAll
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VpnAutoRestartTest {

    private lateinit var context: Context
    private lateinit var persistentState: PersistentState

    private var nowMs: Long = 1_000_000L
    private var monoNowMs: Long = 500_000L
    private var enqueueCalls = mutableListOf<Pair<Int, Long>>()
    private var enqueueResult = true
    private var cancelWorkCalls = 0
    private var scheduledNotifCalls = mutableListOf<Long>()
    private var fallbackNotifCalls = 0
    private var cancelNotifCalls = 0
    private var startVpnCalls = 0
    private var startVpnResult = true
    private var localNetworkPermissionGranted = true

    @Before
    fun setUp() {
        VpnAutoRestartManager.resetTestHooks()
        val baseContext = RuntimeEnvironment.getApplication()
        val res = spyk(baseContext.resources)
        every { res.getString(any<Int>()) } returns "stub"
        every { res.getString(any<Int>(), *anyVararg()) } returns "stub"
        every { res.getText(any<Int>()) } returns "stub"
        context =
            object : ContextWrapper(baseContext) {
                override fun getResources(): Resources = res
            }
        persistentState = PersistentState(context)

        nowMs = 1_000_000L
        monoNowMs = 500_000L
        enqueueCalls.clear()
        enqueueResult = true
        cancelWorkCalls = 0
        scheduledNotifCalls.clear()
        fallbackNotifCalls = 0
        cancelNotifCalls = 0
        startVpnCalls = 0
        startVpnResult = true
        localNetworkPermissionGranted = true

        VpnAutoRestartManager.clockMs = { nowMs }
        VpnAutoRestartManager.monotonicClockMs = { monoNowMs }
        VpnAutoRestartManager.hasTunnel = { false }
        VpnAutoRestartManager.isActivationRequested = { false }
        VpnAutoRestartManager.prepareVpn = { null }
        VpnAutoRestartManager.hasLocalNetworkPermission = { localNetworkPermissionGranted }
        VpnAutoRestartManager.startVpn = {
            startVpnCalls++
            startVpnResult
        }
        VpnAutoRestartManager.enqueueUniqueWork = { _, delayMinutes, scheduledAtMs ->
            enqueueCalls.add(delayMinutes to scheduledAtMs)
            enqueueResult
        }
        VpnAutoRestartManager.cancelUniqueWork = { cancelWorkCalls++ }
        VpnAutoRestartManager.showScheduledNotif = { _, scheduledAtMs ->
            scheduledNotifCalls.add(scheduledAtMs)
        }
        VpnAutoRestartManager.showFallbackNotif = { fallbackNotifCalls++ }
        VpnAutoRestartManager.cancelNotif = { cancelNotifCalls++ }

        try {
            stopKoin()
        } catch (_: Exception) {
        }
        startKoin {
            modules(
                module {
                    single { persistentState }
                }
            )
        }
    }

    @After
    fun tearDown() {
        VpnAutoRestartManager.resetTestHooks()
        try {
            stopKoin()
        } catch (_: Exception) {
        }
        unmockkAll()
        clearAllMocks()
    }

    @Test
    fun `1 - default vpnAutoRestartMinutes is 0 and scheduledAtMs is 0`() {
        assertEquals(0, persistentState.vpnAutoRestartMinutes)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
    }

    @Test
    fun `2 - scheduleOnUserStop when Off does not schedule work or post positive LiveData`() {
        persistentState.vpnAutoRestartMinutes = 0
        val observed = mutableListOf<Long>()
        val observer = Observer<Long> { observed.add(it) }
        persistentState.vpnAutoRestartScheduledAtLiveData.observeForever(observer)
        try {
            val result =
                VpnAutoRestartManager.scheduleOnUserStop(
                    context,
                    persistentState,
                    reason = "home",
                    userInitiated = true
                )
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(0L, result)
            assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
            assertTrue(enqueueCalls.isEmpty())
            assertTrue(scheduledNotifCalls.isEmpty())
            assertTrue(observed.all { it == 0L })
        } finally {
            persistentState.vpnAutoRestartScheduledAtLiveData.removeObserver(observer)
        }
    }

    @Test
    fun `3 - scheduleOnUserStop with 120m sets scheduledAtMs, posts LiveData, enqueues work, and posts notif`() {
        persistentState.vpnAutoRestartMinutes = 120
        val expectedAt = nowMs + 120 * 60_000L

        val result =
            VpnAutoRestartManager.scheduleOnUserStop(
                context,
                persistentState,
                reason = "home",
                userInitiated = true
            )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(expectedAt, result)
        assertEquals(expectedAt, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(expectedAt, persistentState.vpnAutoRestartScheduledAtLiveData.value)
        assertEquals(listOf(120 to expectedAt), enqueueCalls)
        assertEquals(listOf(expectedAt), scheduledNotifCalls)
    }

    @Test
    fun `4 - all 4 user-initiated stop reasons schedule auto-restart`() {
        val reasons = listOf("home", "notif", "tile", "tasker_stop")
        persistentState.vpnAutoRestartMinutes = 30
        val expectedAt = nowMs + 30 * 60_000L

        for (reason in reasons) {
            enqueueCalls.clear()
            scheduledNotifCalls.clear()
            persistentState.setVpnAutoRestartScheduledAtMs(0L)

            val result =
                VpnAutoRestartManager.scheduleOnUserStop(
                    context,
                    persistentState,
                    reason = reason,
                    userInitiated = true
                )

            assertEquals("Expected schedule for reason=$reason", expectedAt, result)
            assertEquals(expectedAt, persistentState.getVpnAutoRestartScheduledAtMs())
            assertEquals(1, enqueueCalls.size)
            assertEquals(1, scheduledNotifCalls.size)
        }
    }

    @Test
    fun `5 - excluded reasons do not schedule and revoked or local-network-denied cancel existing schedule`() {
        persistentState.vpnAutoRestartMinutes = 30

        val nonCancellingExcluded = listOf("bkup", "auto-start-permission-missing")
        for (reason in nonCancellingExcluded) {
            enqueueCalls.clear()
            val result =
                VpnAutoRestartManager.scheduleOnUserStop(
                    context,
                    persistentState,
                    reason = reason,
                    userInitiated = true
                )
            assertEquals("Expected 0L for reason=$reason", 0L, result)
            assertTrue("Expected no work enqueued for reason=$reason", enqueueCalls.isEmpty())
            assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        }

        // Arm a schedule first, then trigger "revoked"
        val armedAt =
            VpnAutoRestartManager.scheduleOnUserStop(
                context,
                persistentState,
                reason = "home",
                userInitiated = true
            )
        assertTrue(armedAt > 0L)
        enqueueCalls.clear()
        cancelWorkCalls = 0
        cancelNotifCalls = 0

        val revokedResult =
            VpnAutoRestartManager.scheduleOnUserStop(
                context,
                persistentState,
                reason = "revoked",
                userInitiated = true
            )
        assertEquals(0L, revokedResult)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertTrue(enqueueCalls.isEmpty())
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)

        // Arm a schedule again, then trigger "local-network-permission-denied"
        val armedAgain =
            VpnAutoRestartManager.scheduleOnUserStop(
                context,
                persistentState,
                reason = "home",
                userInitiated = true
            )
        assertTrue(armedAgain > 0L)
        enqueueCalls.clear()
        cancelWorkCalls = 0
        cancelNotifCalls = 0

        val localNetDeniedResult =
            VpnAutoRestartManager.scheduleOnUserStop(
                context,
                persistentState,
                reason = "local-network-permission-denied",
                userInitiated = true
            )
        assertEquals(0L, localNetDeniedResult)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertTrue(enqueueCalls.isEmpty())
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)
    }

    @Test
    fun `6 - userInitiated false never schedules auto-restart`() {
        persistentState.vpnAutoRestartMinutes = 60

        val result =
            VpnAutoRestartManager.scheduleOnUserStop(
                context,
                persistentState,
                reason = "home",
                userInitiated = false
            )

        assertEquals(0L, result)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertTrue(enqueueCalls.isEmpty())
        assertTrue(scheduledNotifCalls.isEmpty())
    }

    @Test
    fun `7 - cancel clears scheduledAtMs, posts 0L to LiveData, cancels work, and cancels notif`() {
        persistentState.vpnAutoRestartMinutes = 60
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(persistentState.getVpnAutoRestartScheduledAtMs() > 0L)

        VpnAutoRestartManager.cancel(context, persistentState, "manual")
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0L, persistentState.vpnAutoRestartScheduledAtLiveData.value)
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)
    }

    @Test
    fun `8 - onSettingChanged cancels on 0, reschedules when VPN off & scheduled, no-op schedule when VPN on`() {
        // Setting to 0 cancels active schedule
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertTrue(persistentState.getVpnAutoRestartScheduledAtMs() > 0L)

        VpnAutoRestartManager.onSettingChanged(context, persistentState, newMinutes = 0, isVpnOn = false)
        assertEquals(0, persistentState.vpnAutoRestartMinutes)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)

        // Setting to new duration while VPN is off & already scheduled reschedules
        enqueueCalls.clear()
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        enqueueCalls.clear()

        VpnAutoRestartManager.onSettingChanged(context, persistentState, newMinutes = 120, isVpnOn = false)
        val expectedRescheduled = nowMs + 120 * 60_000L
        assertEquals(120, persistentState.vpnAutoRestartMinutes)
        assertEquals(expectedRescheduled, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(listOf(120 to expectedRescheduled), enqueueCalls)

        // Setting to new duration while VPN is on does NOT schedule immediately
        VpnAutoRestartManager.cancel(context, persistentState, "reset")
        enqueueCalls.clear()

        VpnAutoRestartManager.onSettingChanged(context, persistentState, newMinutes = 240, isVpnOn = true)
        assertEquals(240, persistentState.vpnAutoRestartMinutes)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertTrue(enqueueCalls.isEmpty())
    }

    @Test
    fun `9 - executeAutoRestart happy path returns STARTED, clears scheduledAtMs, cancels notif, calls startVpn`() {
        persistentState.vpnAutoRestartMinutes = 60
        val scheduledAt = VpnAutoRestartManager.schedule(context, persistentState, 60)

        val outcome =
            VpnAutoRestartManager.executeAutoRestart(
                context,
                persistentState,
                expectedScheduledAtMs = scheduledAt
            )

        assertEquals(RestartOutcome.STARTED, outcome)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(1, cancelNotifCalls)
        assertEquals(1, startVpnCalls)
    }

    @Test
    fun `10 - executeAutoRestart skips when cancelled or stale while preserving newer schedule`() {
        // Cancelled
        persistentState.vpnAutoRestartMinutes = 60
        persistentState.setVpnAutoRestartScheduledAtMs(0L)

        val cancelledOutcome =
            VpnAutoRestartManager.executeAutoRestart(
                context,
                persistentState,
                expectedScheduledAtMs = 12_345L
            )
        assertEquals(RestartOutcome.SKIPPED_CANCELLED, cancelledOutcome)
        assertEquals(1, cancelNotifCalls)
        assertEquals(0, startVpnCalls)

        // Stale token preserves newer schedule
        cancelNotifCalls = 0
        val newerSchedule = 9_999_999L
        persistentState.setVpnAutoRestartScheduledAtMs(newerSchedule)

        val staleOutcome =
            VpnAutoRestartManager.executeAutoRestart(
                context,
                persistentState,
                expectedScheduledAtMs = 12_345L
            )
        assertEquals(RestartOutcome.SKIPPED_STALE, staleOutcome)
        assertEquals(newerSchedule, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0, cancelNotifCalls)
        assertEquals(0, startVpnCalls)
    }

    @Test
    fun `11 - executeAutoRestart skips when hasTunnel or isActivationRequested is true`() {
        persistentState.vpnAutoRestartMinutes = 60

        VpnAutoRestartManager.hasTunnel = { true }
        VpnAutoRestartManager.isActivationRequested = { false }
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.SKIPPED_ALREADY_ACTIVE,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched1)
        )
        assertEquals(0, startVpnCalls)

        VpnAutoRestartManager.hasTunnel = { false }
        VpnAutoRestartManager.isActivationRequested = { true }
        val sched2 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.SKIPPED_ALREADY_ACTIVE,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched2)
        )
        assertEquals(0, startVpnCalls)
    }

    @Test
    fun `12 - executeAutoRestart enforces 60s minimum cooldown`() {
        persistentState.vpnAutoRestartMinutes = 60

        // First attempt at monoNowMs = 500_000L succeeds
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.STARTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched1)
        )
        assertEquals(1, startVpnCalls)

        // Within 60s (t + 30s) -> SKIPPED_COOLDOWN
        nowMs += 30_000L
        monoNowMs += 30_000L
        val sched2 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.SKIPPED_COOLDOWN,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched2)
        )
        assertEquals(1, startVpnCalls)

        // At 60s (t + MIN_COOLDOWN_MS) -> STARTED
        nowMs += 30_000L
        monoNowMs += 30_000L
        assertEquals(VpnAutoRestartManager.MIN_COOLDOWN_MS, monoNowMs - 500_000L)
        val sched3 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.STARTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched3)
        )
        assertEquals(2, startVpnCalls)
    }

    @Test
    fun `13 - executeAutoRestart handles prepareVpn errors, permission intent, and startVpn exception`() {
        persistentState.vpnAutoRestartMinutes = 60

        // NullPointerException -> ABORTED_UNSUPPORTED (no fallback notif)
        VpnAutoRestartManager.prepareVpn = { throw NullPointerException("no vpn") }
        val s1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.ABORTED_UNSUPPORTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, s1)
        )
        assertEquals(0, fallbackNotifCalls)
        assertEquals(0, startVpnCalls)

        // IllegalStateException -> ABORTED_LOCKDOWN (no fallback notif)
        VpnAutoRestartManager.prepareVpn = { throw IllegalStateException("always-on lockdown") }
        val s2 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.ABORTED_LOCKDOWN,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, s2)
        )
        assertEquals(0, fallbackNotifCalls)
        assertEquals(0, startVpnCalls)

        // Non-null Intent -> ABORTED_NEEDS_PERMISSION + fallback notif
        VpnAutoRestartManager.prepareVpn = { Intent("android.net.VpnService") }
        val s3 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.ABORTED_NEEDS_PERMISSION,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, s3)
        )
        assertEquals(1, fallbackNotifCalls)
        assertEquals(0, startVpnCalls)

        // startVpn exception -> FAILED_START_RESTRICTED + fallback notif
        VpnAutoRestartManager.prepareVpn = { null }
        VpnAutoRestartManager.startVpn = { throw IllegalStateException("FGS restricted") }
        val s4 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.FAILED_START_RESTRICTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, s4)
        )
        assertEquals(2, fallbackNotifCalls)
    }

    @Test
    fun `14 - formatRemainingShort formats hours, minutes, and sub-minute durations`() {
        assertEquals("2h", VpnAutoRestartManager.formatRemainingShort(120 * 60_000L))
        assertEquals("1h 30m", VpnAutoRestartManager.formatRemainingShort(90 * 60_000L))
        assertEquals("45m", VpnAutoRestartManager.formatRemainingShort(45 * 60_000L))
        assertEquals("< 1m", VpnAutoRestartManager.formatRemainingShort(30_000L))
    }

    @Test
    fun `15 - NotificationActionReceiver validates cancel token and ignores restart-now broadcast`() {
        persistentState.vpnAutoRestartMinutes = 60
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(sched1, persistentState.getVpnAutoRestartScheduledAtMs())

        val receiver = NotificationActionReceiver()

        // Stale cancel token must NOT cancel newer schedule
        val staleCancelIntent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                putExtra(Constants.NOTIFICATION_ACTION, Constants.NOTIF_ACTION_CANCEL_AUTO_RESTART)
                putExtra(VpnAutoRestartWorker.KEY_SCHEDULED_AT_MS, sched1 - 1_000L)
            }
        receiver.onReceive(context, staleCancelIntent)
        assertEquals(sched1, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0, cancelWorkCalls)
        assertEquals(0, cancelNotifCalls)

        // Matching cancel token cancels the schedule
        val cancelIntent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                putExtra(Constants.NOTIFICATION_ACTION, Constants.NOTIF_ACTION_CANCEL_AUTO_RESTART)
                putExtra(VpnAutoRestartWorker.KEY_SCHEDULED_AT_MS, sched1)
            }
        receiver.onReceive(context, cancelIntent)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)

        // Restart-now broadcast is no longer handled in NotificationActionReceiver (no trampoline)
        val sched2 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        cancelWorkCalls = 0
        cancelNotifCalls = 0
        val restartIntent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                putExtra(Constants.NOTIFICATION_ACTION, Constants.NOTIF_ACTION_RESTART_VPN_NOW)
                putExtra(VpnAutoRestartWorker.KEY_SCHEDULED_AT_MS, sched2)
            }
        receiver.onReceive(context, restartIntent)
        assertEquals(sched2, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0, cancelWorkCalls)
        assertEquals(0, cancelNotifCalls)
        assertEquals(0, startVpnCalls)
    }

    @Test
    fun `16 - monotonic cooldown holds across backward wall-clock jump`() {
        persistentState.vpnAutoRestartMinutes = 60
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.STARTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched1)
        )
        assertEquals(1, startVpnCalls)

        // Wall clock jumps backward by 10 minutes, but monotonic clock only advanced 30s
        nowMs -= 600_000L
        monoNowMs += 30_000L
        val sched2 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.SKIPPED_COOLDOWN,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched2)
        )
        assertEquals(1, startVpnCalls)

        // Once monotonic clock passes 60s, restart is allowed even if wall clock is still behind
        monoNowMs += 30_000L
        val sched3 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.STARTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched3)
        )
        assertEquals(2, startVpnCalls)
    }

    @Test
    fun `17 - failed enqueue does not persist scheduledAtMs or show notification`() {
        persistentState.vpnAutoRestartMinutes = 60
        enqueueResult = false

        val result =
            VpnAutoRestartManager.scheduleOnUserStop(
                context,
                persistentState,
                reason = "home",
                userInitiated = true
            )

        assertEquals(0L, result)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(1, enqueueCalls.size)
        assertTrue(scheduledNotifCalls.isEmpty())
    }

    @Test
    fun `18 - startVpn returning false posts fallback notif and returns FAILED_START_RESTRICTED`() {
        persistentState.vpnAutoRestartMinutes = 60
        startVpnResult = false
        val sched = VpnAutoRestartManager.schedule(context, persistentState, 60)

        val outcome = VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched)

        assertEquals(RestartOutcome.FAILED_START_RESTRICTED, outcome)
        assertEquals(1, startVpnCalls)
        assertEquals(1, fallbackNotifCalls)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
    }

    @Test
    fun `19 - startVpn returning false does not erase newer schedule or clobber its notification`() {
        persistentState.vpnAutoRestartMinutes = 60
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        val newerSchedule = sched1 + 120 * 60_000L
        VpnAutoRestartManager.startVpn = {
            startVpnCalls++
            persistentState.setVpnAutoRestartScheduledAtMs(newerSchedule)
            false
        }

        val outcome = VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched1)

        assertEquals(RestartOutcome.FAILED_START_RESTRICTED, outcome)
        assertEquals(1, startVpnCalls)
        assertEquals(newerSchedule, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0, fallbackNotifCalls)
    }

    @Test
    fun `20 - missing local network permission aborts with ABORTED_NEEDS_PERMISSION and posts fallback notif`() {
        persistentState.vpnAutoRestartMinutes = 60
        localNetworkPermissionGranted = false
        val sched = VpnAutoRestartManager.schedule(context, persistentState, 60)

        val outcome = VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched)

        assertEquals(RestartOutcome.ABORTED_NEEDS_PERMISSION, outcome)
        assertEquals(0, startVpnCalls)
        assertEquals(1, fallbackNotifCalls)
    }

    @Test
    fun `21 - cancel rejects stale token and preserves newer schedule`() {
        persistentState.vpnAutoRestartMinutes = 60
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)

        assertFalse(
            VpnAutoRestartManager.cancel(
                context,
                persistentState,
                "notif_cancel",
                expectedScheduledAtMs = sched1 - 5_000L
            )
        )
        assertEquals(sched1, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0, cancelWorkCalls)
        assertEquals(0, cancelNotifCalls)

        assertTrue(
            VpnAutoRestartManager.cancel(
                context,
                persistentState,
                "notif_cancel",
                expectedScheduledAtMs = sched1
            )
        )
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)
    }

    @Test
    fun `22 - scheduled countdown notification is ongoing and routes via AppLockActivity with tokens`() {
        VpnAutoRestartManager.resetTestHooks()
        VpnAutoRestartManager.clockMs = { nowMs }
        VpnAutoRestartManager.enqueueUniqueWork = { _, _, _ -> true }
        persistentState.vpnAutoRestartMinutes = 30

        val realCtx = RuntimeEnvironment.getApplication()
        val scheduledAt = VpnAutoRestartManager.schedule(realCtx, persistentState, 30)
        assertTrue(scheduledAt > 0L)

        val nm = realCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = shadowOf(nm).getNotification(Constants.NOTIF_ID_VPN_AUTO_RESTART)
        assertNotNull(notif)
        assertTrue((notif.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertEquals(scheduledAt, notif.`when`)
        assertTrue(notif.extras.getBoolean(Notification.EXTRA_SHOW_WHEN, false))
        assertTrue(notif.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false))
        assertTrue(notif.extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false))
        val expectedTime =
            android.text.format.DateFormat.getTimeFormat(realCtx).format(java.util.Date(scheduledAt))
        val expectedText =
            realCtx.getString(com.celzero.bravedns.R.string.notif_auto_restart_text, expectedTime)
        val contentText = notif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertEquals(expectedText, contentText)

        val contentShadow = shadowOf(notif.contentIntent)
        assertTrue(contentShadow.isActivityIntent)
        assertEquals(AppLockActivity::class.java.name, contentShadow.savedIntent.component?.className)

        assertEquals(2, notif.actions.size)
        val restartShadow = shadowOf(notif.actions[0].actionIntent)
        assertTrue(restartShadow.isActivityIntent)
        assertEquals(AppLockActivity::class.java.name, restartShadow.savedIntent.component?.className)
        assertEquals(
            Constants.NOTIF_ACTION_RESTART_VPN_NOW,
            restartShadow.savedIntent.getStringExtra(Constants.NOTIFICATION_ACTION)
        )
        assertEquals(
            scheduledAt,
            restartShadow.savedIntent.getLongExtra(VpnAutoRestartWorker.KEY_SCHEDULED_AT_MS, 0L)
        )

        val cancelShadow = shadowOf(notif.actions[1].actionIntent)
        assertTrue(cancelShadow.isBroadcastIntent)
        assertEquals(
            NotificationActionReceiver::class.java.name,
            cancelShadow.savedIntent.component?.className
        )
        assertEquals(
            Constants.NOTIF_ACTION_CANCEL_AUTO_RESTART,
            cancelShadow.savedIntent.getStringExtra(Constants.NOTIFICATION_ACTION)
        )
        assertEquals(
            scheduledAt,
            cancelShadow.savedIntent.getLongExtra(VpnAutoRestartWorker.KEY_SCHEDULED_AT_MS, 0L)
        )
    }

    @Test
    fun `23 - observeEnqueueResult returns false off Main and triggers rollback on Main async failure`() {
        val failedFuture =
            com.google.common.util.concurrent.Futures.immediateFailedFuture<
                androidx.work.Operation.State.SUCCESS
            >(RuntimeException("db write failed"))

        // Background thread: awaits synchronously and returns false without calling async rollback.
        var bgRollbackCalled = false
        var bgResult = true
        val bgThread =
            Thread {
                bgResult =
                    VpnAutoRestartManager.observeEnqueueResult(
                        context.applicationContext,
                        failedFuture
                    ) {
                        bgRollbackCalled = true
                    }
            }
        bgThread.start()
        bgThread.join()
        assertFalse(bgResult)
        assertFalse(bgRollbackCalled)

        // Main thread: returns true without blocking, then runs async rollback when listener fires.
        var mainRollbackCalled = false
        val mainResult =
            VpnAutoRestartManager.observeEnqueueResult(
                context.applicationContext,
                failedFuture
            ) {
                mainRollbackCalled = true
            }
        assertTrue(mainResult)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(mainRollbackCalled)

        // schedule() rolls back persisted timestamp and cancels notif if enqueueUniqueWorkAsync fails later.
        VpnAutoRestartManager.resetTestHooks()
        VpnAutoRestartManager.clockMs = { nowMs }
        VpnAutoRestartManager.cancelNotif = { cancelNotifCalls++ }
        VpnAutoRestartManager.cancelUniqueWork = { cancelWorkCalls++ }
        VpnAutoRestartManager.showScheduledNotif = { _, scheduledAtMs ->
            scheduledNotifCalls.add(scheduledAtMs)
        }
        var capturedFailure: (() -> Unit)? = null
        VpnAutoRestartManager.enqueueUniqueWorkAsync = { _, _, _, onAsyncFailure ->
            capturedFailure = onAsyncFailure
            true
        }
        val scheduledAt = VpnAutoRestartManager.schedule(context, persistentState, 30)
        assertTrue(scheduledAt > 0L)
        assertEquals(scheduledAt, persistentState.getVpnAutoRestartScheduledAtMs())
        assertNotNull(capturedFailure)

        capturedFailure?.invoke()
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)
    }
}
