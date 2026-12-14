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
package com.celzero.bravedns.service

import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.firestack.backend.Backend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [ShadowBackend::class])
class BootstrapDnsHealthMonitorTest {

    @Test
    fun `5 consecutive live failures within 60s triggers ProbeConnectivity on 5th failure`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })

        val statuses = listOf(
            Backend.SendFailed,
            Backend.NoResponse,
            Backend.TransportError,
            Backend.BadResponse
        )

        statuses.forEachIndexed { idx, status ->
            now += 10_000L
            val action = monitor.onDnsResponse(Backend.Default, status, cached = false)
            assertEquals("Expected None on failure #${idx + 1}", BootstrapDnsHealthMonitor.ResponseAction.None, action)
        }

        now += 5_000L
        val fifth = monitor.onDnsResponse(Backend.Default, Backend.NoResponse, cached = false)
        assertTrue(fifth is BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity)
        fifth as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertEquals(5, fifth.failureCount)
        assertEquals(Backend.NoResponse, fifth.lastStatus)
    }

    @Test
    fun `sparse failures outside 60s window age out and do not trigger`() {
        var now = 0L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })

        repeat(4) {
            now += 20_000L // t = 20s, 40s, 60s, 80s
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }

        // At t = 100s, t = 20s is 80s old (> 60s) and is pruned -> 4 remaining (40s, 60s, 80s, 100s)
        now += 20_000L
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        )

        // At t = 100s + 1ms -> still within 60s of 40s? (100001 - 40000 = 60001 > 60000), wait:
        // Use t = 100_001L? No, keep within 60s of t = 40_000L:
        now += 10L // t = 100_010 -> prunes 40_000 (60_010ms old), so stays at 4!
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        )

        // One more immediately at t = 100_010 -> 5 failures within 60s (60s, 80s, 100s, 100.01s, 100.01s)
        val action = monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        assertTrue(action is BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity)
    }

    @Test
    fun `matches Default, CT+Default, Bootstrap, CT+Bootstrap and ignores other transports`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })

        val ignoredIds = listOf(
            null,
            "",
            Backend.Preferred,
            Backend.Plus,
            Backend.System,
            Backend.BlockAll,
            Backend.CT + Backend.Preferred
        )
        ignoredIds.forEach { id ->
            repeat(6) {
                assertEquals(
                    BootstrapDnsHealthMonitor.ResponseAction.None,
                    monitor.onDnsResponse(id, Backend.SendFailed, cached = false)
                )
            }
        }

        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        )
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.CT + Backend.Default, Backend.NoResponse, cached = false)
        )
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.Bootstrap, Backend.TransportError, cached = false)
        )
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.CT + Backend.Bootstrap, Backend.BadResponse, cached = false)
        )
        val fifth = monitor.onDnsResponse(Backend.Bootstrap, Backend.SendFailed, cached = false)
        assertTrue(fifth is BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity)
    }

    @Test
    fun `cached failures and cached successes are ignored`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })

        // Cached hangover SendFailed must not increment streak
        repeat(10) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.CT + Backend.Default, Backend.SendFailed, cached = true)
            )
        }

        // 4 live failures
        repeat(4) {
            now += 1_000L
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }

        // Cached Complete must not clear the 4-failure streak
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.CT + Backend.Default, Backend.Complete, cached = true)
        )

        // 5th live failure triggers probe
        now += 1_000L
        val probe = monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.ShowNotification,
            monitor.onProbeResult(probe.generation, isOnlineWithoutDns = true)
        )
        assertTrue(monitor.isAlertActive())

        // Cached Complete must not dismiss active notification
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.CT + Backend.Default, Backend.Complete, cached = true)
        )
        assertTrue(monitor.isAlertActive())
    }

    @Test
    fun `non-unreachable statuses do not count as failures or clear active alerts`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })

        val nonFailureStatuses = listOf(
            Backend.Start,
            Backend.BadQuery,
            Backend.ClientError,
            Backend.InternalError
        )
        nonFailureStatuses.forEach { status ->
            repeat(5) {
                assertEquals(
                    BootstrapDnsHealthMonitor.ResponseAction.None,
                    monitor.onDnsResponse(Backend.Default, status, cached = false)
                )
            }
        }

        repeat(4) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.TransportError, cached = false)
            )
        }
        // BadQuery/Start/ClientError/InternalError in the middle neither clears nor trips threshold
        nonFailureStatuses.forEach { status ->
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, status, cached = false)
            )
        }

        val probe = monitor.onDnsResponse(Backend.Default, Backend.TransportError, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.ShowNotification,
            monitor.onProbeResult(probe.generation, isOnlineWithoutDns = true)
        )

        // Still active despite Start/BadQuery/ClientError/InternalError
        nonFailureStatuses.forEach { status ->
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, status, cached = false)
            )
        }
        assertTrue(monitor.isAlertActive())
    }

    @Test
    fun `live Complete clears failure streak and dismisses active notification`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })

        // Build 4 failures then recover with live Complete
        repeat(4) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.Default, Backend.Complete, cached = false)
        )

        // Need 5 fresh failures again after recovery
        repeat(4) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }
        val probe = monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.ShowNotification,
            monitor.onProbeResult(probe.generation, isOnlineWithoutDns = true)
        )
        assertTrue(monitor.isAlertActive())

        // Live Complete dismisses notification
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.DismissNotification,
            monitor.onDnsResponse(Backend.Default, Backend.Complete, cached = false)
        )
        assertFalse(monitor.isAlertActive())
    }

    @Test
    fun `probe in flight deduplicates additional failures`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })

        repeat(4) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }
        val probe = monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        assertTrue(probe is BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity)

        // Subsequent failures while probe is running must return None
        repeat(5) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }
    }

    @Test
    fun `failed offline probe clears streak and requires 5 fresh failures while alerted suppresses repeats`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })

        repeat(4) {
            monitor.onDnsResponse(Backend.Default, Backend.NoResponse, cached = false)
        }
        val probe1 = monitor.onDnsResponse(Backend.Default, Backend.NoResponse, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity

        // Device is offline -> probe fails, do not notify
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.None,
            monitor.onProbeResult(probe1.generation, isOnlineWithoutDns = false)
        )
        assertFalse(monitor.isAlertActive())

        // Requires 5 fresh failures before probing again
        repeat(4) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.NoResponse, cached = false)
            )
        }
        val probe2 = monitor.onDnsResponse(Backend.Default, Backend.NoResponse, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity

        // Online without DNS -> show notification once
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.ShowNotification,
            monitor.onProbeResult(probe2.generation, isOnlineWithoutDns = true)
        )
        assertTrue(monitor.isAlertActive())

        // Further failures while alerted do not trigger another probe
        repeat(10) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.NoResponse, cached = false)
            )
        }
    }

    @Test
    fun `stale probe result after live recovery or reset is ignored`() {
        val monitor = BootstrapDnsHealthMonitor(nowMs = { 1_000L })

        repeat(4) {
            monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        }
        val staleProbe = monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity

        // Live recovery arrives before probe finishes
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.Default, Backend.Complete, cached = false)
        )
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.None,
            monitor.onProbeResult(staleProbe.generation, isOnlineWithoutDns = true)
        )
        assertFalse(monitor.isAlertActive())

        // Trigger another probe, then reset() before completion
        repeat(4) {
            monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        }
        val resetProbe = monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertFalse(monitor.reset())
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.None,
            monitor.onProbeResult(resetProbe.generation, isOnlineWithoutDns = true)
        )
        assertFalse(monitor.isAlertActive())
    }

    @Test
    fun `reset returns whether alert was active and allows fresh detection afterwards`() {
        val monitor = BootstrapDnsHealthMonitor(nowMs = { 1_000L })
        assertFalse(monitor.reset())

        repeat(4) {
            monitor.onDnsResponse(Backend.Default, Backend.BadResponse, cached = false)
        }
        val probe1 = monitor.onDnsResponse(Backend.Default, Backend.BadResponse, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.ShowNotification,
            monitor.onProbeResult(probe1.generation, isOnlineWithoutDns = true)
        )
        assertTrue(monitor.isAlertActive())

        assertTrue(monitor.reset())
        assertFalse(monitor.isAlertActive())
        assertFalse(monitor.reset())

        repeat(4) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.BadResponse, cached = false)
            )
        }
        val probe2 = monitor.onDnsResponse(Backend.Default, Backend.BadResponse, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.ShowNotification,
            monitor.onProbeResult(probe2.generation, isOnlineWithoutDns = true)
        )
        assertTrue(monitor.isAlertActive())
    }
}

