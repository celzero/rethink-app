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

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Resources
import android.net.VpnService
import android.os.Looper
import androidx.lifecycle.Observer
import com.celzero.bravedns.receiver.NotificationActionReceiver
import com.celzero.bravedns.scheduler.VpnAutoRestartManager.RestartOutcome
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.Constants
import io.mockk.Runs
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private var enqueueCalls = mutableListOf<Pair<Int, Long>>()
    private var cancelWorkCalls = 0
    private var scheduledNotifCalls = mutableListOf<Long>()
    private var fallbackNotifCalls = 0
    private var cancelNotifCalls = 0
    private var startVpnCalls = 0

    @Before
    fun setUp() {
        VpnAutoRestartManager.resetTestHooks()
        val baseContext = RuntimeEnvironment.getApplication()
        val res = spyk(baseContext.resources)
        every { res.getString(any<Int>()) } returns "stub"
        every { res.getString(any<Int>(), *anyVararg()) } returns "stub"
        every { res.getText(any<Int>()) } returns "stub"
        context = object : ContextWrapper(baseContext) {
            override fun getResources(): Resources = res
        }
        persistentState = PersistentState(context)

        nowMs = 1_000_000L
        enqueueCalls.clear()
        cancelWorkCalls = 0
        scheduledNotifCalls.clear()
        fallbackNotifCalls = 0
        cancelNotifCalls = 0
        startVpnCalls = 0

        VpnAutoRestartManager.clockMs = { nowMs }
        VpnAutoRestartManager.hasTunnel = { false }
        VpnAutoRestartManager.isActivationRequested = { false }
        VpnAutoRestartManager.prepareVpn = { null }
        VpnAutoRestartManager.startVpn = { startVpnCalls++ }
        VpnAutoRestartManager.enqueueUniqueWork = { _, delayMinutes, scheduledAtMs ->
            enqueueCalls.add(delayMinutes to scheduledAtMs)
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
    fun `5 - excluded reasons do not schedule and revoked cancels existing schedule`() {
        persistentState.vpnAutoRestartMinutes = 30

        val nonCancellingExcluded =
            listOf("bkup", "auto-start-permission-missing", "local-network-permission-denied")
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

        // First attempt at t = 1_000_000L succeeds
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.STARTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched1)
        )
        assertEquals(1, startVpnCalls)

        // Within 60s (t + 30s) -> SKIPPED_COOLDOWN
        nowMs += 30_000L
        val sched2 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertEquals(
            RestartOutcome.SKIPPED_COOLDOWN,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, sched2)
        )
        assertEquals(1, startVpnCalls)

        // At 60s (t + MIN_COOLDOWN_MS) -> STARTED
        nowMs += 30_000L
        assertEquals(VpnAutoRestartManager.MIN_COOLDOWN_MS, nowMs - 1_000_000L)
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
    fun `15 - NotificationActionReceiver handles cancel and restart-now actions`() {
        persistentState.vpnAutoRestartMinutes = 60
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertTrue(persistentState.getVpnAutoRestartScheduledAtMs() > 0L)

        val receiver = NotificationActionReceiver()

        // Cancel auto-restart action
        val cancelIntent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                putExtra(Constants.NOTIFICATION_ACTION, Constants.NOTIF_ACTION_CANCEL_AUTO_RESTART)
            }
        receiver.onReceive(context, cancelIntent)

        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)

        // Restart VPN now action: cancels schedule and invokes VpnController.start
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        assertTrue(persistentState.getVpnAutoRestartScheduledAtMs() > 0L)
        cancelWorkCalls = 0
        cancelNotifCalls = 0

        mockkStatic(VpnService::class)
        mockkObject(VpnController)
        every { VpnService.prepare(any()) } returns null
        every { VpnController.start(any(), any()) } just Runs

        val restartIntent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                putExtra(Constants.NOTIFICATION_ACTION, Constants.NOTIF_ACTION_RESTART_VPN_NOW)
            }
        receiver.onReceive(context, restartIntent)

        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)
        verify(exactly = 1) { VpnController.start(context, false) }
        assertFalse(persistentState.getVpnAutoRestartScheduledAtMs() > 0L)
    }
}
