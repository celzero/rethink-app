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
import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Resources
import android.os.Looper
import androidx.lifecycle.Observer
import com.celzero.bravedns.backup.RestoreAgent
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.receiver.NotificationActionReceiver
import com.celzero.bravedns.scheduler.VpnAutoRestartManager.RestartOutcome
import com.celzero.bravedns.service.BraveVPNService
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.VpnState
import com.celzero.bravedns.ui.HomeScreenActivity
import com.celzero.bravedns.ui.activity.AppLockActivity
import com.celzero.bravedns.ui.fragment.HomeScreenFragment
import com.celzero.bravedns.util.Constants
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VpnAutoRestartTest {

    companion object {
        // Captured on first class load before @Before invokes VpnAutoRestartManager.resetTestHooks().
        private val initialEnqueueUniqueWorkHook: ((Context, Int, Long) -> Boolean)? =
            VpnAutoRestartManager.enqueueUniqueWork
    }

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
        VpnAutoRestartManager.isStartInProgress = { false }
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
        // VpnController is a singleton whose Koin inject() delegate caches the first
        // PersistentState seen in the JVM; bind each test's fresh instance explicitly.
        VpnController.setPersistentStateForTest(persistentState)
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
        VpnController.setPersistentStateForTest(null)
    }

    @Test
    fun `1 - default vpnAutoRestartMinutes is 0, scheduledAtMs is 0, and generation is 0`() {
        assertEquals(0, persistentState.vpnAutoRestartMinutes)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0L, persistentState.vpnAutoRestartGeneration)
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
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
    fun `5 - excluded reasons do not schedule and bkup, revoked, or local-network-denied cancel existing schedule`() {
        persistentState.vpnAutoRestartMinutes = 30

        val nonCancellingExcluded = listOf("auto-start-permission-missing")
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

        // Arm a schedule first, then trigger "bkup"
        val armedForBkup =
            VpnAutoRestartManager.scheduleOnUserStop(
                context,
                persistentState,
                reason = "home",
                userInitiated = true
            )
        assertTrue(armedForBkup > 0L)
        enqueueCalls.clear()
        cancelWorkCalls = 0
        cancelNotifCalls = 0

        val bkupResult =
            VpnAutoRestartManager.scheduleOnUserStop(
                context,
                persistentState,
                reason = "bkup",
                userInitiated = true
            )
        assertEquals(0L, bkupResult)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertTrue(enqueueCalls.isEmpty())
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)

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
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(gen > 0L)
        assertEquals(gen, VpnAutoRestartManager.activeScheduledGeneration(persistentState))

        val outcome =
            VpnAutoRestartManager.executeAutoRestart(
                context,
                persistentState,
                workerGen = gen
            )

        assertEquals(RestartOutcome.STARTED, outcome)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertTrue(VpnAutoRestartManager.isAutoStartClaimValid(persistentState, gen))
        assertEquals(1, cancelNotifCalls)
        assertEquals(1, startVpnCalls)
    }

    @Test
    fun `10 - executeAutoRestart skips when cancelled or stale while preserving newer schedule`() {
        // Cancelled schedule with matching generation (e.g. already consumed / timestamp cleared)
        persistentState.vpnAutoRestartMinutes = 60
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.currentGeneration(persistentState)
        persistentState.setVpnAutoRestartScheduledAtMs(0L)

        val cancelledOutcome =
            VpnAutoRestartManager.executeAutoRestart(
                context,
                persistentState,
                workerGen = gen1
            )
        assertEquals(RestartOutcome.SKIPPED_CANCELLED, cancelledOutcome)
        assertEquals(1, cancelNotifCalls)
        assertEquals(0, startVpnCalls)

        // Stale generation preserves newer schedule
        cancelNotifCalls = 0
        val newerSchedule = VpnAutoRestartManager.schedule(context, persistentState, 120)
        val gen2 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(gen2 > gen1)

        val staleOutcome =
            VpnAutoRestartManager.executeAutoRestart(
                context,
                persistentState,
                workerGen = gen1
            )
        assertEquals(RestartOutcome.SKIPPED_STALE, staleOutcome)
        assertEquals(newerSchedule, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(gen2, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertEquals(0, cancelNotifCalls)
        assertEquals(0, startVpnCalls)

        // Non-positive workerGen is always rejected as stale
        assertEquals(
            RestartOutcome.SKIPPED_STALE,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, workerGen = 0L)
        )
    }

    @Test
    fun `11 - executeAutoRestart skips when hasTunnel or isStartInProgress is true`() {
        persistentState.vpnAutoRestartMinutes = 60

        VpnAutoRestartManager.hasTunnel = { true }
        VpnAutoRestartManager.isStartInProgress = { false }
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(
            RestartOutcome.SKIPPED_ALREADY_ACTIVE,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen1)
        )
        assertEquals(0, startVpnCalls)

        VpnAutoRestartManager.hasTunnel = { false }
        VpnAutoRestartManager.isStartInProgress = { true }
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen2 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(
            RestartOutcome.SKIPPED_ALREADY_ACTIVE,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen2)
        )
        assertEquals(0, startVpnCalls)
    }

    @Test
    fun `12 - executeAutoRestart enforces 60s minimum cooldown`() {
        persistentState.vpnAutoRestartMinutes = 60

        // First attempt at monoNowMs = 500_000L succeeds
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(
            RestartOutcome.STARTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen1)
        )
        assertEquals(1, startVpnCalls)

        // Within 60s (t + 30s) -> SKIPPED_COOLDOWN
        nowMs += 30_000L
        monoNowMs += 30_000L
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen2 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(
            RestartOutcome.SKIPPED_COOLDOWN,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen2)
        )
        assertEquals(1, startVpnCalls)

        // At 60s (t + MIN_COOLDOWN_MS) -> STARTED
        nowMs += 30_000L
        monoNowMs += 30_000L
        assertEquals(VpnAutoRestartManager.MIN_COOLDOWN_MS, monoNowMs - 500_000L)
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen3 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(
            RestartOutcome.STARTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen3)
        )
        assertEquals(2, startVpnCalls)
    }

    @Test
    fun `13 - executeAutoRestart handles prepareVpn errors, permission intent, and startVpn exception`() {
        persistentState.vpnAutoRestartMinutes = 60

        // NullPointerException -> ABORTED_UNSUPPORTED (no fallback notif)
        VpnAutoRestartManager.prepareVpn = { throw NullPointerException("no vpn") }
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val g1 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(
            RestartOutcome.ABORTED_UNSUPPORTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, g1)
        )
        assertEquals(0, fallbackNotifCalls)
        assertEquals(0, startVpnCalls)

        // IllegalStateException -> ABORTED_LOCKDOWN (no fallback notif)
        VpnAutoRestartManager.prepareVpn = { throw IllegalStateException("always-on lockdown") }
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val g2 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(
            RestartOutcome.ABORTED_LOCKDOWN,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, g2)
        )
        assertEquals(0, fallbackNotifCalls)
        assertEquals(0, startVpnCalls)

        // Non-null Intent -> ABORTED_NEEDS_PERMISSION + fallback notif
        VpnAutoRestartManager.prepareVpn = { Intent("android.net.VpnService") }
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val g3 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(
            RestartOutcome.ABORTED_NEEDS_PERMISSION,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, g3)
        )
        assertEquals(1, fallbackNotifCalls)
        assertEquals(0, startVpnCalls)

        // startVpn exception -> FAILED_START_RESTRICTED + fallback notif
        VpnAutoRestartManager.prepareVpn = { null }
        VpnAutoRestartManager.startVpn = { throw IllegalStateException("FGS restricted") }
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val g4 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(
            RestartOutcome.FAILED_START_RESTRICTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, g4)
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
    fun `15 - NotificationActionReceiver validates cancel generation and ignores restart-now broadcast`() {
        persistentState.vpnAutoRestartMinutes = 60
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.currentGeneration(persistentState)
        val sched2 = VpnAutoRestartManager.schedule(context, persistentState, 120)
        val gen2 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(sched2, persistentState.getVpnAutoRestartScheduledAtMs())
        assertTrue(gen2 > gen1)

        val receiver = NotificationActionReceiver()

        // Untagged cancel broadcast (missing/0 generation) must NOT cancel active schedule
        val untaggedCancelIntent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                putExtra(Constants.NOTIFICATION_ACTION, Constants.NOTIF_ACTION_CANCEL_AUTO_RESTART)
            }
        receiver.onReceive(context, untaggedCancelIntent)
        assertEquals(sched2, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0, cancelWorkCalls)
        assertEquals(0, cancelNotifCalls)

        // Stale cancel generation must NOT cancel newer schedule
        val staleCancelIntent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                putExtra(Constants.NOTIFICATION_ACTION, Constants.NOTIF_ACTION_CANCEL_AUTO_RESTART)
                putExtra(VpnAutoRestartWorker.INPUT_SCHEDULE_GENERATION, gen1)
            }
        receiver.onReceive(context, staleCancelIntent)
        assertEquals(sched2, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0, cancelWorkCalls)
        assertEquals(0, cancelNotifCalls)

        // Matching cancel generation cancels the schedule
        val cancelIntent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                putExtra(Constants.NOTIFICATION_ACTION, Constants.NOTIF_ACTION_CANCEL_AUTO_RESTART)
                putExtra(VpnAutoRestartWorker.INPUT_SCHEDULE_GENERATION, gen2)
            }
        receiver.onReceive(context, cancelIntent)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)

        // Restart-now broadcast is no longer handled in NotificationActionReceiver (no trampoline)
        val sched3 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen3 = VpnAutoRestartManager.currentGeneration(persistentState)
        cancelWorkCalls = 0
        cancelNotifCalls = 0
        val restartIntent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                putExtra(Constants.NOTIFICATION_ACTION, Constants.NOTIF_ACTION_RESTART_VPN_NOW)
                putExtra(VpnAutoRestartWorker.INPUT_SCHEDULE_GENERATION, gen3)
            }
        receiver.onReceive(context, restartIntent)
        assertEquals(sched3, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0, cancelWorkCalls)
        assertEquals(0, cancelNotifCalls)
        assertEquals(0, startVpnCalls)
    }

    @Test
    fun `16 - monotonic cooldown holds across backward wall-clock jump`() {
        persistentState.vpnAutoRestartMinutes = 60
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(
            RestartOutcome.STARTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen1)
        )
        assertEquals(1, startVpnCalls)

        // Wall clock jumps backward by 10 minutes, but monotonic clock only advanced 30s
        nowMs -= 600_000L
        monoNowMs += 30_000L
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen2 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(
            RestartOutcome.SKIPPED_COOLDOWN,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen2)
        )
        assertEquals(1, startVpnCalls)

        // Once monotonic clock passes 60s, restart is allowed even if wall clock is still behind
        monoNowMs += 30_000L
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen3 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(
            RestartOutcome.STARTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen3)
        )
        assertEquals(2, startVpnCalls)
    }

    @Test
    fun `17 - failed enqueue clears scheduledAtMs, advances generation, and skips notification`() {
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
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertTrue(VpnAutoRestartManager.currentGeneration(persistentState) >= 2L)
        assertEquals(1, enqueueCalls.size)
        assertTrue(scheduledNotifCalls.isEmpty())
    }

    @Test
    fun `18 - startVpn returning false posts fallback notif and returns FAILED_START_RESTRICTED`() {
        persistentState.vpnAutoRestartMinutes = 60
        startVpnResult = false
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen = VpnAutoRestartManager.currentGeneration(persistentState)

        val outcome = VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen)

        assertEquals(RestartOutcome.FAILED_START_RESTRICTED, outcome)
        assertEquals(1, startVpnCalls)
        assertEquals(1, fallbackNotifCalls)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
    }

    @Test
    fun `19 - startVpn returning false does not erase newer schedule or clobber its notification`() {
        persistentState.vpnAutoRestartMinutes = 60
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.currentGeneration(persistentState)
        val newerSchedule = sched1 + 120 * 60_000L
        VpnAutoRestartManager.startVpn = {
            startVpnCalls++
            persistentState.setVpnAutoRestartScheduledAtMs(newerSchedule)
            false
        }

        val outcome = VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen1)

        assertEquals(RestartOutcome.FAILED_START_RESTRICTED, outcome)
        assertEquals(1, startVpnCalls)
        assertEquals(newerSchedule, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0, fallbackNotifCalls)
    }

    @Test
    fun `20 - missing local network permission aborts with ABORTED_NEEDS_PERMISSION and posts fallback notif`() {
        persistentState.vpnAutoRestartMinutes = 60
        localNetworkPermissionGranted = false
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen = VpnAutoRestartManager.currentGeneration(persistentState)

        val outcome = VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen)

        assertEquals(RestartOutcome.ABORTED_NEEDS_PERMISSION, outcome)
        assertEquals(0, startVpnCalls)
        assertEquals(1, fallbackNotifCalls)
    }

    @Test
    fun `21 - cancel rejects stale generation and preserves newer schedule`() {
        persistentState.vpnAutoRestartMinutes = 60
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.currentGeneration(persistentState)
        val sched2 = VpnAutoRestartManager.schedule(context, persistentState, 120)
        val gen2 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(gen2 > gen1)
        assertTrue(sched2 > sched1)

        assertFalse(
            VpnAutoRestartManager.cancel(
                context,
                persistentState,
                "notif_cancel",
                expectedGeneration = gen1
            )
        )
        assertEquals(sched2, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(gen2, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertEquals(0, cancelWorkCalls)
        assertEquals(0, cancelNotifCalls)

        assertTrue(
            VpnAutoRestartManager.cancel(
                context,
                persistentState,
                "notif_cancel",
                expectedGeneration = gen2
            )
        )
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertTrue(VpnAutoRestartManager.currentGeneration(persistentState) > gen2)
        assertFalse(VpnAutoRestartManager.isAutoStartClaimValid(persistentState, gen2))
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
        val expectedGen = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(scheduledAt > 0L)
        assertTrue(expectedGen > 0L)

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
            expectedGen,
            restartShadow.savedIntent.getLongExtra(VpnAutoRestartWorker.INPUT_SCHEDULE_GENERATION, 0L)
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
            expectedGen,
            cancelShadow.savedIntent.getLongExtra(VpnAutoRestartWorker.INPUT_SCHEDULE_GENERATION, 0L)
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
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)
    }

    @Test
    fun `24 - default enqueueUniqueWork hook is initialized non-null before resetTestHooks`() {
        assertNotNull(initialEnqueueUniqueWorkHook)
    }

    @Test
    fun `25 - schedule releases scheduleLock during enqueue so concurrent cancel completes and discards stale enqueue`() {
        val enqueueEntered = CountDownLatch(1)
        val allowEnqueueReturn = CountDownLatch(1)
        val cancelCalls = AtomicInteger(0)
        val notifCalls = AtomicInteger(0)
        val scheduleResult = AtomicLong(-1L)

        VpnAutoRestartManager.cancelUniqueWork = { cancelCalls.incrementAndGet() }
        VpnAutoRestartManager.showScheduledNotif = { _, _ -> notifCalls.incrementAndGet() }
        VpnAutoRestartManager.enqueueUniqueWork = { _, _, _ ->
            enqueueEntered.countDown()
            allowEnqueueReturn.await(5, TimeUnit.SECONDS)
            true
        }

        val scheduleThread = Thread {
            scheduleResult.set(VpnAutoRestartManager.schedule(context, persistentState, 30))
        }
        scheduleThread.start()
        try {
            assertTrue(enqueueEntered.await(5, TimeUnit.SECONDS))

            // Must acquire scheduleLock immediately even while scheduleThread is inside enqueue.
            val cancelCompleted = AtomicBoolean(false)
            val cancelThread = Thread {
                cancelCompleted.set(
                    VpnAutoRestartManager.cancel(context, persistentState, "notif_cancel")
                )
            }
            cancelThread.start()
            cancelThread.join(2_000)
            assertFalse("cancel must not block on in-flight enqueue", cancelThread.isAlive)
            assertTrue(cancelCompleted.get())
            assertEquals(1, cancelCalls.get())
        } finally {
            allowEnqueueReturn.countDown()
            scheduleThread.join(5_000)
        }

        assertFalse(scheduleThread.isAlive)
        assertEquals(0L, scheduleResult.get())
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0, notifCalls.get())
        // Once from cancel(), once from the superseded enqueue cleaning up its cleared WorkManager job.
        assertEquals(2, cancelCalls.get())
    }

    @Test
    fun `26 - executeAutoRestart holds scheduleLock across startVpn dispatch blocking concurrent user stop`() {
        persistentState.vpnAutoRestartMinutes = 60
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.currentGeneration(persistentState)

        val startVpnEntered = CountDownLatch(1)
        val allowStartVpnReturn = CountDownLatch(1)
        val stopFinished = CountDownLatch(1)
        val outcomeRef = AtomicReference<RestartOutcome>()
        val stopResult = AtomicLong(0L)

        VpnAutoRestartManager.startVpn = {
            startVpnEntered.countDown()
            allowStartVpnReturn.await(5, TimeUnit.SECONDS)
            true
        }

        val workerThread = Thread {
            outcomeRef.set(
                VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen1)
            )
        }
        val stopThread = Thread {
            stopResult.set(
                VpnAutoRestartManager.scheduleOnUserStop(
                    context,
                    persistentState,
                    reason = "home",
                    userInitiated = true
                )
            )
            stopFinished.countDown()
        }
        workerThread.start()
        try {
            assertTrue(startVpnEntered.await(5, TimeUnit.SECONDS))
            stopThread.start()

            // Concurrent stop (S2) must wait until startVpn dispatch releases scheduleLock.
            assertFalse(stopFinished.await(150, TimeUnit.MILLISECONDS))
        } finally {
            allowStartVpnReturn.countDown()
            workerThread.join(5_000)
            stopThread.join(5_000)
        }

        assertFalse(workerThread.isAlive)
        assertFalse(stopThread.isAlive)
        assertEquals(RestartOutcome.STARTED, outcomeRef.get())
        assertTrue(stopResult.get() > 0L)
        assertEquals(stopResult.get(), persistentState.getVpnAutoRestartScheduledAtMs())
    }

    @Test
    fun `27 - old worker and in-flight worker return SKIPPED_STALE while replacement from onSettingChanged is in flight`() {
        persistentState.vpnAutoRestartMinutes = 60
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(sched1 > 0L)
        cancelNotifCalls = 0
        startVpnCalls = 0
        scheduledNotifCalls.clear()

        val enqueueEntered = CountDownLatch(1)
        val allowEnqueueReturn = CountDownLatch(1)
        VpnAutoRestartManager.enqueueUniqueWork = { _, _, _ ->
            enqueueEntered.countDown()
            allowEnqueueReturn.await(5, TimeUnit.SECONDS)
            true
        }

        val changeThread = Thread {
            VpnAutoRestartManager.onSettingChanged(
                context,
                persistentState,
                newMinutes = 120,
                isVpnOn = false
            )
        }
        changeThread.start()
        try {
            assertTrue(enqueueEntered.await(5, TimeUnit.SECONDS))

            val replacementGen = VpnAutoRestartManager.currentGeneration(persistentState)
            assertTrue(replacementGen > gen1)

            // Superseded old worker is rejected as SKIPPED_STALE without disturbing replacement.
            val oldOutcome =
                VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen1)
            assertEquals(RestartOutcome.SKIPPED_STALE, oldOutcome)
            assertEquals(0, startVpnCalls)
            assertEquals(0, cancelNotifCalls)
            assertEquals(nowMs + 120 * 60_000L, persistentState.getVpnAutoRestartScheduledAtMs())

            // Executing the already-committed replacement consumes it once; duplicate fires skip,
            // and the returning enqueue does not re-post a stale countdown notification.
            val consumedOutcome =
                VpnAutoRestartManager.executeAutoRestart(context, persistentState, replacementGen)
            val duplicateOutcome =
                VpnAutoRestartManager.executeAutoRestart(context, persistentState, replacementGen)
            assertEquals(RestartOutcome.STARTED, consumedOutcome)
            assertEquals(RestartOutcome.SKIPPED_CANCELLED, duplicateOutcome)
            assertEquals(1, startVpnCalls)
        } finally {
            allowEnqueueReturn.countDown()
            changeThread.join(5_000)
        }

        assertFalse(changeThread.isAlive)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertTrue(scheduledNotifCalls.isEmpty())
    }

    @Test
    fun `28 - failed replacement enqueue advances generation and clears state without phantom restore`() {
        persistentState.vpnAutoRestartMinutes = 60
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(sched1 > 0L)
        cancelNotifCalls = 0
        cancelWorkCalls = 0

        enqueueResult = false
        VpnAutoRestartManager.onSettingChanged(
            context,
            persistentState,
            newMinutes = 120,
            isVpnOn = false
        )

        val genAfterFailure = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(120, persistentState.vpnAutoRestartMinutes)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertTrue(genAfterFailure >= gen1 + 2L)
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)
        assertEquals(
            RestartOutcome.SKIPPED_STALE,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen1)
        )
        assertEquals(0, startVpnCalls)
    }

    @Test
    fun `29 - onSettingChanged supersedes an in-flight initial schedule without clobbering replacement`() {
        persistentState.vpnAutoRestartMinutes = 60
        val initialEntered = CountDownLatch(1)
        val allowInitialReturn = CountDownLatch(1)
        val recordedEnqueues = java.util.Collections.synchronizedList(mutableListOf<Pair<Int, Long>>())
        val initialResult = AtomicLong(-1L)
        val initialGen = AtomicLong(0L)

        VpnAutoRestartManager.enqueueUniqueWork = { _, delayMinutes, scheduledAtMs ->
            recordedEnqueues.add(delayMinutes to scheduledAtMs)
            if (delayMinutes == 60) {
                initialGen.set(VpnAutoRestartManager.currentGeneration(persistentState))
                initialEntered.countDown()
                allowInitialReturn.await(5, TimeUnit.SECONDS)
            }
            true
        }

        val initialThread = Thread {
            initialResult.set(
                VpnAutoRestartManager.scheduleOnUserStop(
                    context,
                    persistentState,
                    reason = "home",
                    userInitiated = true
                )
            )
        }
        initialThread.start()
        try {
            assertTrue(initialEntered.await(5, TimeUnit.SECONDS))
            assertEquals(initialGen.get(), VpnAutoRestartManager.activeScheduledGeneration(persistentState))

            VpnAutoRestartManager.onSettingChanged(
                context,
                persistentState,
                newMinutes = 120,
                isVpnOn = false
            )
        } finally {
            allowInitialReturn.countDown()
            initialThread.join(5_000)
        }

        assertFalse(initialThread.isAlive)
        assertEquals(0L, initialResult.get())
        val expectedReplacement = nowMs + 120 * 60_000L
        val gen2 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(gen2 > initialGen.get())
        assertEquals(gen2, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertEquals(120, persistentState.vpnAutoRestartMinutes)
        assertEquals(expectedReplacement, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(listOf(expectedReplacement), scheduledNotifCalls)
        assertEquals(0, cancelWorkCalls)
        assertEquals(2, recordedEnqueues.size)
        assertEquals(60, recordedEnqueues[0].first)
        assertEquals(120, recordedEnqueues[1].first)
    }

    @Test
    fun `30 - async failure ignores stale callback and clears active schedule without phantom restore`() {
        val capturedFailures = mutableListOf<() -> Unit>()
        VpnAutoRestartManager.resetTestHooks()
        VpnAutoRestartManager.clockMs = { nowMs }
        VpnAutoRestartManager.cancelNotif = { cancelNotifCalls++ }
        VpnAutoRestartManager.cancelUniqueWork = { cancelWorkCalls++ }
        VpnAutoRestartManager.showScheduledNotif = { _, scheduledAtMs ->
            scheduledNotifCalls.add(scheduledAtMs)
        }
        VpnAutoRestartManager.enqueueUniqueWorkAsync = { _, _, _, onAsyncFailure ->
            capturedFailures.add(onAsyncFailure)
            true
        }

        val schedA = VpnAutoRestartManager.schedule(context, persistentState, 30)
        val genA = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(schedA > 0L)
        nowMs += 5_000L
        val schedB = VpnAutoRestartManager.schedule(context, persistentState, 60)
        val genB = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(schedB > schedA)
        assertTrue(genB > genA)
        assertEquals(2, capturedFailures.size)

        // Stale failure callback for A must NOT cancel B.
        capturedFailures[0].invoke()
        assertEquals(schedB, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(genB, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertEquals(0, cancelWorkCalls)
        assertEquals(0, cancelNotifCalls)

        // Async failure for B clears state and advances generation instead of restoring unbacked A.
        capturedFailures[1].invoke()
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertTrue(VpnAutoRestartManager.currentGeneration(persistentState) > genB)
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)
    }

    @Test
    fun `31 - observeEnqueueResult interruption calls scoped onInterrupted instead of cancelUniqueWork`() {
        var interruptedCalled = false
        val neverCompletingFuture =
            object : com.google.common.util.concurrent.ListenableFuture<androidx.work.Operation.State.SUCCESS> {
                override fun cancel(mayInterruptIfRunning: Boolean) = false
                override fun isCancelled() = false
                override fun isDone() = false
                override fun get(): androidx.work.Operation.State.SUCCESS {
                    throw InterruptedException("interrupted")
                }
                override fun get(timeout: Long, unit: TimeUnit): androidx.work.Operation.State.SUCCESS {
                    throw InterruptedException("interrupted")
                }
                override fun addListener(listener: Runnable, executor: java.util.concurrent.Executor) {}
            }

        var result = true
        val bgThread = Thread {
            result =
                VpnAutoRestartManager.observeEnqueueResult(
                    context.applicationContext,
                    neverCompletingFuture,
                    onAsyncFailure = {},
                    onInterrupted = { interruptedCalled = true }
                )
        }
        bgThread.start()
        bgThread.join(5_000)

        assertFalse(result)
        assertTrue(interruptedCalled)
        assertEquals(0, cancelWorkCalls)
    }

    @Test
    fun `32 - U06 wall-clock rollback producing identical scheduledAtMs still rejects older generation`() {
        persistentState.vpnAutoRestartMinutes = 60
        nowMs = 1_000_000L
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals(1_000_000L + 60 * 60_000L, sched1)

        // Simulate wall-clock rollback such that a newer schedule produces the exact same deadline.
        nowMs = 1_000_000L
        val sched2 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen2 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertEquals("Test setup must repeat identical scheduledAtMs", sched1, sched2)
        assertTrue("Generation must strictly advance despite identical deadline", gen2 > gen1)
        assertEquals(gen2, persistentState.vpnAutoRestartGeneration)

        // Older worker and older cancel token must both be rejected even though scheduledAtMs matches.
        assertEquals(
            RestartOutcome.SKIPPED_STALE,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen1)
        )
        assertFalse(
            VpnAutoRestartManager.cancel(
                context,
                persistentState,
                "notif_cancel",
                expectedGeneration = gen1
            )
        )
        assertEquals(sched2, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(gen2, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertEquals(0, cancelNotifCalls)
        assertEquals(0, startVpnCalls)

        // Simulate process death (in-memory mirror cleared while SharedPreferences retains gen2).
        VpnAutoRestartManager.resetTestHooks()
        VpnAutoRestartManager.clockMs = { nowMs }
        VpnAutoRestartManager.monotonicClockMs = { monoNowMs }
        VpnAutoRestartManager.hasTunnel = { false }
        VpnAutoRestartManager.isStartInProgress = { false }
        VpnAutoRestartManager.prepareVpn = { null }
        VpnAutoRestartManager.hasLocalNetworkPermission = { true }
        VpnAutoRestartManager.startVpn = {
            startVpnCalls++
            true
        }
        VpnAutoRestartManager.cancelNotif = { cancelNotifCalls++ }
        assertEquals(gen2, VpnAutoRestartManager.currentGeneration(persistentState))

        // Current generation executes cleanly after process restart and keeps claim valid.
        assertEquals(
            RestartOutcome.STARTED,
            VpnAutoRestartManager.executeAutoRestart(context, persistentState, gen2)
        )
        assertEquals(1, startVpnCalls)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertTrue(VpnAutoRestartManager.isAutoStartClaimValid(persistentState, gen2))
    }

    @Test
    fun `33 - suffixed revoked and excluded stop reasons normalize before matching`() {
        persistentState.vpnAutoRestartMinutes = 30
        val suffixedRevoke = "revoked: onRevoke callback (alwaysOn=false, lockdown=false)"
        assertFalse(VpnAutoRestartManager.shouldScheduleOnStop(suffixedRevoke, true, 30))
        assertFalse(VpnAutoRestartManager.shouldScheduleOnStop("bkup: restore", true, 30))
        assertFalse(
            VpnAutoRestartManager.shouldScheduleOnStop(
                "local-network-permission-denied: missing grant",
                true,
                30
            )
        )
        assertFalse(
            VpnAutoRestartManager.shouldScheduleOnStop(
                "auto-start-permission-missing: blocked",
                true,
                30
            )
        )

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

        val result =
            VpnAutoRestartManager.scheduleOnUserStop(
                context,
                persistentState,
                reason = suffixedRevoke,
                userInitiated = true
            )
        assertEquals(0L, result)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertTrue(enqueueCalls.isEmpty())
        assertEquals(1, cancelWorkCalls)
        assertEquals(1, cancelNotifCalls)
    }

    @Test
    fun `34 - RestoreAgent excludes auto-restart generation and deadline from backups`() {
        assertTrue(
            RestoreAgent.DEVICE_LOCAL_PREF_KEYS.contains(PersistentState.VPN_AUTO_RESTART_GENERATION)
        )
        assertTrue(
            RestoreAgent.DEVICE_LOCAL_PREF_KEYS.contains(
                PersistentState.VPN_AUTO_RESTART_SCHEDULED_AT_MS
            )
        )
        assertFalse(RestoreAgent.isBackupablePref(PersistentState.VPN_AUTO_RESTART_GENERATION))
        assertFalse(RestoreAgent.isBackupablePref(PersistentState.VPN_AUTO_RESTART_SCHEDULED_AT_MS))
    }

    @Test
    fun `35 - persisted generation and scheduledAtMs survive simulated process reset`() {
        persistentState.vpnAutoRestartMinutes = 60
        val scheduledAt = VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(scheduledAt > 0L)
        assertTrue(gen > 0L)

        // Simulate process death: reset manager in-memory state and construct a new PersistentState
        // backed by the same device-local SharedPreferences file.
        VpnAutoRestartManager.resetTestHooks()
        val freshState = PersistentState(context)

        assertEquals(gen, freshState.vpnAutoRestartGeneration)
        assertEquals(scheduledAt, freshState.getVpnAutoRestartScheduledAtMs())
        assertEquals(gen, VpnAutoRestartManager.currentGeneration(freshState))
        assertEquals(gen, VpnAutoRestartManager.activeScheduledGeneration(freshState))

        val deviceLocalPrefs =
            context.getSharedPreferences(
                PersistentState.VPN_AUTO_RESTART_STATE_PREFS,
                Context.MODE_PRIVATE
            )
        assertEquals(gen, deviceLocalPrefs.getLong(PersistentState.VPN_AUTO_RESTART_GENERATION, 0L))
        assertEquals(
            scheduledAt,
            deviceLocalPrefs.getLong(PersistentState.VPN_AUTO_RESTART_SCHEDULED_AT_MS, 0L)
        )
        val defaultPrefs =
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        assertFalse(defaultPrefs.contains(PersistentState.VPN_AUTO_RESTART_GENERATION))
        assertFalse(defaultPrefs.contains(PersistentState.VPN_AUTO_RESTART_SCHEDULED_AT_MS))
    }

    @Test
    fun `36 - app lock omits Cancel action from notification and rejects cancel broadcast`() {
        VpnAutoRestartManager.resetTestHooks()
        VpnAutoRestartManager.clockMs = { nowMs }
        VpnAutoRestartManager.enqueueUniqueWork = { _, _, _ -> true }
        persistentState.vpnAutoRestartMinutes = 30
        persistentState.biometricAuthType =
            com.celzero.bravedns.ui.activity.MiscSettingsActivity.BioMetricType.IMMEDIATE.action

        val realCtx = RuntimeEnvironment.getApplication()
        val scheduledAt = VpnAutoRestartManager.schedule(realCtx, persistentState, 30)
        val expectedGen = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(scheduledAt > 0L)

        val nm = realCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = shadowOf(nm).getNotification(Constants.NOTIF_ID_VPN_AUTO_RESTART)
        assertNotNull(notif)
        assertEquals(1, notif.actions.size)
        val restartShadow = shadowOf(notif.actions[0].actionIntent)
        assertEquals(AppLockActivity::class.java.name, restartShadow.savedIntent.component?.className)

        // Held cancel broadcast must be rejected while app lock is enabled.
        val receiver = NotificationActionReceiver()
        val cancelIntent =
            Intent(realCtx, NotificationActionReceiver::class.java).apply {
                putExtra(Constants.NOTIFICATION_ACTION, Constants.NOTIF_ACTION_CANCEL_AUTO_RESTART)
                putExtra(VpnAutoRestartWorker.INPUT_SCHEDULE_GENERATION, expectedGen)
            }
        receiver.onReceive(realCtx, cancelIntent)
        assertEquals(scheduledAt, persistentState.getVpnAutoRestartScheduledAtMs())
    }

    @Test
    fun `37 - fallback restart-now accepts issued one-time token once, rejects legacy -1L and replay`() {
        persistentState.setVpnEnabled(true)
        persistentState.setVpnAutoRestartScheduledAtMs(0L)

        mockkObject(VpnController)
        every { VpnController.hasTunnel() } returns false
        every { VpnController.state() } returns VpnState(true, false, null)

        val issuedToken = VpnAutoRestartManager.issueFallbackToken(context)
        assertTrue("Issued fallback token must be < -1L", issuedToken < -1L)

        val mockActivity = mockk<HomeScreenActivity>()
        val fragment = spyk(HomeScreenFragment(), recordPrivateCalls = true)
        every { fragment.isAdded } returns true
        every { fragment.requireContext() } returns context
        every { fragment.activity } returns mockActivity
        every { fragment invokeNoArgs "updateAutoRestartBannerUi" } returns Unit
        every { fragment invokeNoArgs "prepareAndStartVpn" } returns Unit

        // Legacy public constant -1L must be rejected.
        every { mockActivity.consumePendingAutoRestartNow() } returns -1L
        every { VpnController.isStartCommandInProgress() } returns false
        fragment.handlePendingAutoRestartNow()
        verify(exactly = 0) { fragment invokeNoArgs "prepareAndStartVpn" }

        // First use of issued token proceeds when no start is in progress.
        every { mockActivity.consumePendingAutoRestartNow() } returns issuedToken
        fragment.handlePendingAutoRestartNow()
        verify(exactly = 1) { fragment invokeNoArgs "prepareAndStartVpn" }

        // Replay of the same token must be rejected.
        every { mockActivity.consumePendingAutoRestartNow() } returns issuedToken
        fragment.handlePendingAutoRestartNow()
        verify(exactly = 1) { fragment invokeNoArgs "prepareAndStartVpn" }

        // Newly issued token is consumed even when start is in progress (does not call prepareAndStartVpn).
        val secondToken = VpnAutoRestartManager.issueFallbackToken(context)
        every { VpnController.isStartCommandInProgress() } returns true
        every { mockActivity.consumePendingAutoRestartNow() } returns secondToken
        fragment.handlePendingAutoRestartNow()
        verify(exactly = 1) { fragment invokeNoArgs "prepareAndStartVpn" }
    }

    @Test
    fun `38 - U14 autoAttempt attaches claim generation without self-cancelling and blocking stops invalidate it`() {
        persistentState.vpnAutoRestartMinutes = 60
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(gen > 0L)

        val capturedIntents = mutableListOf<Intent>()
        val startCtx =
            object : ContextWrapper(context) {
                override fun startForegroundService(service: Intent?): android.content.ComponentName? {
                    if (service != null) capturedIntents.add(service)
                    return null
                }

                override fun startService(service: Intent?): android.content.ComponentName? {
                    if (service != null) capturedIntents.add(service)
                    return null
                }
            }

        // Execute auto-restart (clears scheduledAtMs while retaining generation == gen),
        // then invoke VpnController.start(autoAttempt = true).
        VpnAutoRestartManager.startVpn = { ctx -> VpnController.start(ctx, autoAttempt = true) }
        val outcome = VpnAutoRestartManager.executeAutoRestart(startCtx, persistentState, gen)
        assertEquals(RestartOutcome.STARTED, outcome)
        assertEquals(1, capturedIntents.size)

        val claimGen = capturedIntents[0].getLongExtra(BraveVPNService.EXTRA_AUTO_START_GENERATION, 0L)
        assertEquals(gen, claimGen)
        assertFalse(capturedIntents[0].hasExtra(BraveVPNService.EXTRA_SERVICE_START_EXPECTED_GEN))
        assertTrue(
            "VpnController.start(autoAttempt=true) must not invalidate its own claim",
            VpnAutoRestartManager.isAutoStartClaimValid(persistentState, claimGen)
        )

        // Blocking stop reasons ("bkup", "revoked", "local-network-permission-denied") advance
        // vpnAutoRestartGeneration and invalidate the queued auto-start claim.
        for (reason in listOf("bkup", "revoked", "local-network-permission-denied")) {
            VpnAutoRestartManager.schedule(context, persistentState, 60)
            val activeGen = VpnAutoRestartManager.currentGeneration(persistentState)
            assertTrue(VpnAutoRestartManager.isAutoStartClaimValid(persistentState, activeGen))
            VpnAutoRestartManager.scheduleOnUserStop(
                context,
                persistentState,
                reason = reason,
                userInitiated = true
            )
            assertFalse(
                "reason=$reason must invalidate auto-start claim",
                VpnAutoRestartManager.isAutoStartClaimValid(persistentState, activeGen)
            )
        }
    }

    @Test
    fun `39 - U03 VpnController attaches expected gen only when active and service_start preserves newer schedule`() {
        val capturedIntents = mutableListOf<Intent>()
        val startCtx =
            object : ContextWrapper(context) {
                override fun startForegroundService(service: Intent?): android.content.ComponentName? {
                    if (service != null) capturedIntents.add(service)
                    return null
                }

                override fun startService(service: Intent?): android.content.ComponentName? {
                    if (service != null) capturedIntents.add(service)
                    return null
                }
            }

        // Idle: no EXTRA_SERVICE_START_EXPECTED_GEN attached.
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertTrue(VpnController.start(startCtx, autoAttempt = false))
        assertEquals(1, capturedIntents.size)
        assertFalse(capturedIntents[0].hasExtra(BraveVPNService.EXTRA_SERVICE_START_EXPECTED_GEN))

        // Active schedule with autoAttempt=true: attaches EXTRA_SERVICE_START_EXPECTED_GEN
        // without synchronously advancing the claim generation.
        capturedIntents.clear()
        persistentState.vpnAutoRestartMinutes = 60
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.activeScheduledGeneration(persistentState)
        assertTrue(gen1 > 0L)
        assertTrue(VpnController.start(startCtx, autoAttempt = true))
        assertEquals(1, capturedIntents.size)
        assertEquals(
            gen1,
            capturedIntents[0].getLongExtra(BraveVPNService.EXTRA_SERVICE_START_EXPECTED_GEN, 0L)
        )
        assertEquals(
            gen1,
            capturedIntents[0].getLongExtra(BraveVPNService.EXTRA_AUTO_START_GENERATION, 0L)
        )
        assertTrue(VpnAutoRestartManager.isAutoStartClaimValid(persistentState, gen1))
        assertEquals(sched1, persistentState.getVpnAutoRestartScheduledAtMs())

        // Newer schedule supersedes gen1; delayed service_start carrying gen1 must be a no-op.
        val sched2 = VpnAutoRestartManager.schedule(context, persistentState, 120)
        val gen2 = VpnAutoRestartManager.activeScheduledGeneration(persistentState)
        assertTrue(gen2 > gen1)
        assertFalse(
            VpnAutoRestartManager.cancel(
                context,
                persistentState,
                "service_start",
                expectedGeneration = gen1
            )
        )
        assertEquals(sched2, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(gen2, VpnAutoRestartManager.activeScheduledGeneration(persistentState))

        // Manual start (autoAttempt=false) attaches gen2 and cancels it.
        capturedIntents.clear()
        assertTrue(VpnController.start(startCtx, autoAttempt = false))
        assertEquals(1, capturedIntents.size)
        assertEquals(
            gen2,
            capturedIntents[0].getLongExtra(BraveVPNService.EXTRA_SERVICE_START_EXPECTED_GEN, 0L)
        )
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
    }

    @Test
    fun `40 - U16 handlePendingAutoRestartNow preserves schedule when tunnel is up and skips duplicate start`() {
        persistentState.vpnAutoRestartMinutes = 60
        val sched1 = VpnAutoRestartManager.schedule(context, persistentState, 60)
        val gen1 = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(sched1 > 0L)
        assertTrue(gen1 > 0L)

        mockkObject(VpnController)
        every { VpnController.state() } returns VpnState(true, true, null)
        every { VpnController.isStartCommandInProgress() } returns false

        val mockActivity = mockk<HomeScreenActivity>()
        val fragment = spyk(HomeScreenFragment(), recordPrivateCalls = true)
        every { fragment.isAdded } returns true
        every { fragment.requireContext() } returns context
        every { fragment.activity } returns mockActivity
        every { fragment invokeNoArgs "updateAutoRestartBannerUi" } returns Unit
        every { fragment invokeNoArgs "prepareAndStartVpn" } returns Unit

        // Tunnel still up: keep scheduled auto-restart intact and do not start again.
        every { VpnController.hasTunnel() } returns true
        every { mockActivity.consumePendingAutoRestartNow() } returns gen1
        fragment.handlePendingAutoRestartNow()
        assertEquals(sched1, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(gen1, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertEquals(0, cancelWorkCalls)
        verify(exactly = 0) { fragment invokeNoArgs "prepareAndStartVpn" }

        // Tunnel down and autoStart already initiated: cancel schedule without duplicate start.
        every { VpnController.hasTunnel() } returns false
        every { mockActivity.consumePendingAutoRestartNow() } returns gen1
        fragment.handlePendingAutoRestartNow(vpnStartAlreadyInitiated = true)
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))
        assertEquals(1, cancelWorkCalls)
        verify(exactly = 0) { fragment invokeNoArgs "prepareAndStartVpn" }

        // Fallback token with autoStart already initiated: consume token without duplicate start.
        val fallbackToken = VpnAutoRestartManager.issueFallbackToken(context)
        every { mockActivity.consumePendingAutoRestartNow() } returns fallbackToken
        fragment.handlePendingAutoRestartNow(vpnStartAlreadyInitiated = true)
        assertFalse(VpnAutoRestartManager.consumeFallbackToken(context, fallbackToken))
        verify(exactly = 0) { fragment invokeNoArgs "prepareAndStartVpn" }
    }

    @Test
    fun `41 - start preserves stop race from gen 0 and nonzero`() {
        persistentState.vpnAutoRestartMinutes = 60
        assertEquals(0L, VpnAutoRestartManager.currentGeneration(persistentState))
        assertEquals(0L, VpnAutoRestartManager.activeScheduledGeneration(persistentState))

        var triggerStopOnDispatch = true
        var stopDispatchCount = 0
        val racingCtx =
            object : ContextWrapper(context) {
                override fun startForegroundService(service: Intent?): android.content.ComponentName? {
                    if (triggerStopOnDispatch) {
                        triggerStopOnDispatch = false
                        stopDispatchCount++
                        VpnAutoRestartManager.scheduleOnUserStop(
                            context,
                            persistentState,
                            reason = "user_stop",
                            userInitiated = true
                        )
                    }
                    return null
                }

                override fun startService(service: Intent?): android.content.ComponentName? {
                    return startForegroundService(service)
                }
            }

        // Case 1: idle at generation == 0L; stop arms generation 1 inside startForegroundService.
        assertTrue(VpnController.start(racingCtx, autoAttempt = false))
        assertEquals(1, stopDispatchCount)
        assertTrue(persistentState.getVpnAutoRestartScheduledAtMs() > 0L)
        val genAfterFirst = VpnAutoRestartManager.activeScheduledGeneration(persistentState)
        assertTrue(genAfterFirst > 0L)

        // Verify expectedGeneration = 0L is enforced as a real guard (not "no precondition").
        assertFalse(
            VpnAutoRestartManager.cancel(
                context,
                persistentState,
                "stale_zero",
                expectedGeneration = 0L
            )
        )
        assertEquals(genAfterFirst, VpnAutoRestartManager.activeScheduledGeneration(persistentState))

        // Cancel to reach post-cancel idle state (generation > 0L, scheduledAtMs == 0L).
        assertTrue(VpnAutoRestartManager.cancel(context, persistentState, "reset"))
        assertEquals(0L, persistentState.getVpnAutoRestartScheduledAtMs())
        val idleNonZeroGen = VpnAutoRestartManager.currentGeneration(persistentState)
        assertTrue(idleNonZeroGen > 0L)

        // Case 2: idle at generation > 0L; stop arms next generation inside startForegroundService.
        triggerStopOnDispatch = true
        assertTrue(VpnController.start(racingCtx, autoAttempt = false))
        assertEquals(2, stopDispatchCount)
        assertTrue(persistentState.getVpnAutoRestartScheduledAtMs() > 0L)
        val genAfterSecond = VpnAutoRestartManager.activeScheduledGeneration(persistentState)
        assertTrue(genAfterSecond > idleNonZeroGen)
    }

    @Test
    fun `42 - stale auto-start updates startId and sticky state`() {
        persistentState.vpnAutoRestartMinutes = 60
        VpnAutoRestartManager.schedule(context, persistentState, 60)
        val staleGen = VpnAutoRestartManager.currentGeneration(persistentState)
        // Advance generation so staleGen is no longer valid.
        assertTrue(VpnAutoRestartManager.cancel(context, persistentState, "revoked"))
        assertFalse(VpnAutoRestartManager.isAutoStartClaimValid(persistentState, staleGen))

        val latestStartIdField =
            BraveVPNService::class.java.getDeclaredField("latestStartId").apply {
                isAccessible = true
            }
        val vpnAdapterField =
            BraveVPNService::class.java.getDeclaredField("vpnAdapter").apply {
                isAccessible = true
            }
        val activeStartJobField =
            BraveVPNService::class.java.getDeclaredField("activeStartJob").apply {
                isAccessible = true
            }
        val fgPromotedField =
            BraveVPNService::class.java.getDeclaredField("isForegroundPromoted").apply {
                isAccessible = true
            }

        fun staleIntent(svc: Service): Intent =
            Intent(svc, BraveVPNService::class.java).apply {
                putExtra(BraveVPNService.EXTRA_AUTO_START_GENERATION, staleGen)
            }

        // Active tunnel: record startId, do not stop, return START_STICKY.
        val tunnelSvc = Robolectric.buildService(BraveVPNService::class.java).get()
        val mockAdapter = mockk<GoVpnAdapter>()
        every { mockAdapter.hasTunnel() } returns true
        vpnAdapterField.set(tunnelSvc, mockAdapter)
        assertEquals(Service.START_STICKY, tunnelSvc.onStartCommand(staleIntent(tunnelSvc), 0, 17))
        assertEquals(17, latestStartIdField.getInt(tunnelSvc))
        assertFalse(shadowOf(tunnelSvc).isStoppedBySelf)

        // Start command in progress: record startId, do not stop, return START_STICKY.
        val startingSvc = Robolectric.buildService(BraveVPNService::class.java).get()
        val inFlightJob = CompletableDeferred<Unit>()
        @Suppress("UNCHECKED_CAST")
        (activeStartJobField.get(startingSvc) as AtomicReference<Job?>).set(inFlightJob)
        try {
            assertEquals(
                Service.START_STICKY,
                startingSvc.onStartCommand(staleIntent(startingSvc), 0, 23)
            )
            assertEquals(23, latestStartIdField.getInt(startingSvc))
            assertFalse(shadowOf(startingSvc).isStoppedBySelf)
        } finally {
            inFlightJob.cancel()
        }

        // Neither tunnel nor start in progress: record startId, stopSelf(startId), START_NOT_STICKY.
        val idleSvc = Robolectric.buildService(BraveVPNService::class.java).get()
        (fgPromotedField.get(idleSvc) as AtomicBoolean).set(true)
        assertEquals(Service.START_NOT_STICKY, idleSvc.onStartCommand(staleIntent(idleSvc), 0, 31))
        assertEquals(31, latestStartIdField.getInt(idleSvc))
        assertTrue(shadowOf(idleSvc).isStoppedBySelf)
    }
}
