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
    fun `8 consecutive live failures over at least 10s within 60s after warmup triggers ProbeConnectivity`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })

        // Advance past default warmupMs (15s)
        now += BootstrapDnsHealthMonitor.DEFAULT_WARMUP_MS

        val statuses = listOf(
            Backend.SendFailed,
            Backend.NoResponse,
            Backend.TransportError,
            Backend.SendFailed,
            Backend.NoResponse,
            Backend.TransportError,
            Backend.SendFailed
        )

        statuses.forEachIndexed { idx, status ->
            now += 2_000L
            val action = monitor.onDnsResponse(Backend.Default, status, cached = false)
            assertEquals("Expected None on failure #${idx + 1}", BootstrapDnsHealthMonitor.ResponseAction.None, action)
        }

        // 8th failure: 14s span >= 10s minFailureSpanMs, inside 60s window
        now += 2_000L
        val eighth = monitor.onDnsResponse(Backend.Default, Backend.NoResponse, cached = false)
        assertTrue(eighth is BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity)
        eighth as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertEquals(8, eighth.failureCount)
        assertEquals(Backend.NoResponse, eighth.lastStatus)
    }

    @Test
    fun `warmup window ignores failures on startup and after reset while Complete still clears`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })

        // 10 failures spread across warmup (1s..15.5s < 16s) must all be ignored
        repeat(10) {
            now += 1_450L
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }

        // Live Complete during warmup is still processed cleanly
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.Default, Backend.Complete, cached = false)
        )

        // Past warmup (now >= 16s): 8 failures spanning >= 10s trigger probe
        now = 20_000L
        repeat(7) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
            now += 2_000L
        }
        val probe = monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.ShowNotification,
            monitor.onProbeResult(probe.generation, isOnlineWithoutDns = true)
        )

        // reset() restarts warmup from now (40s + 15s = 55s)
        now = 40_000L
        assertTrue(monitor.reset())
        repeat(10) {
            now += 1_400L // t reaches 54s (< 55s)
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }

        // Once post-reset warmup elapses (>= 55s), 8 failures over >= 10s trigger again
        now = 55_000L
        repeat(7) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
            now += 2_000L
        }
        assertTrue(
            monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
                is BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        )
    }

    @Test
    fun `burst of 8+ failures under minFailureSpanMs does not trigger until span is met`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })
        now = 20_000L // past warmup

        // 10 failures within 9s (< 10s minFailureSpanMs) must not trigger
        repeat(10) { idx ->
            assertEquals(
                "Burst failure #${idx + 1} within 9s should not trigger",
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
            if (idx < 9) now += 1_000L
        }

        // At now = 29_000 (span = 9s), advance +1_000ms -> now = 30_000 (span = 10s >= 10s)
        now += 1_000L
        val probe = monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        assertTrue(probe is BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity)
        probe as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertEquals(11, probe.failureCount)
    }

    @Test
    fun `sparse failures outside 60s window age out and do not trigger`() {
        var now = 0L
        val monitor = BootstrapDnsHealthMonitor(warmupMs = 0L, nowMs = { now })

        // Failures at t = 10s, 20s, 30s, 40s, 50s, 60s, 69s (7 failures within 60s)
        listOf(10_000L, 10_000L, 10_000L, 10_000L, 10_000L, 10_000L, 9_000L).forEach { delta ->
            now += delta
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }

        // At t = 70_010ms, t = 10_000ms is 60_010ms old (> 60s) and is pruned -> stays at 7!
        now = 70_010L
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        )

        // One more immediately at t = 70_010 -> 8 failures in window [20s..70.01s], span 50.01s >= 10s
        val action = monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        assertTrue(action is BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity)
    }

    @Test
    fun `matches Default, CT+Default, Bootstrap, CT+Bootstrap and ignores other transports`() {
        var now = 20_000L
        val monitor = BootstrapDnsHealthMonitor(warmupMs = 0L, nowMs = { now })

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
            repeat(8) {
                now += 2_000L
                assertEquals(
                    BootstrapDnsHealthMonitor.ResponseAction.None,
                    monitor.onDnsResponse(id, Backend.SendFailed, cached = false)
                )
            }
        }

        val validCases = listOf(
            Backend.Default to Backend.SendFailed,
            (Backend.CT + Backend.Default) to Backend.NoResponse,
            Backend.Bootstrap to Backend.TransportError,
            (Backend.CT + Backend.Bootstrap) to Backend.SendFailed,
            Backend.Default to Backend.NoResponse,
            (Backend.CT + Backend.Default) to Backend.TransportError,
            Backend.Bootstrap to Backend.SendFailed
        )
        validCases.forEach { (id, status) ->
            now += 2_000L
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(id, status, cached = false)
            )
        }
        now += 2_000L
        val eighth = monitor.onDnsResponse(Backend.Bootstrap, Backend.SendFailed, cached = false)
        assertTrue(eighth is BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity)
    }

    @Test
    fun `cached failures and cached successes are ignored`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })
        now = 20_000L

        // Cached hangover SendFailed must not increment streak
        repeat(10) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.CT + Backend.Default, Backend.SendFailed, cached = true)
            )
            now += 2_000L
        }

        // 7 live failures spanning 12s
        repeat(7) {
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
            now += 2_000L
        }

        // Cached Complete must not clear the 7-failure streak
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.CT + Backend.Default, Backend.Complete, cached = true)
        )

        // 8th live failure triggers probe
        now += 2_000L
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
    fun `non-unreachable statuses including BadResponse do not count as failures or clear active alerts`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })
        now = 20_000L

        val nonFailureStatuses = listOf(
            Backend.Start,
            Backend.BadQuery,
            Backend.BadResponse,
            Backend.ClientError,
            Backend.InternalError
        )
        nonFailureStatuses.forEach { status ->
            repeat(10) {
                now += 2_000L
                assertEquals(
                    BootstrapDnsHealthMonitor.ResponseAction.None,
                    monitor.onDnsResponse(Backend.Default, status, cached = false)
                )
            }
        }

        repeat(7) {
            now += 2_000L
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.TransportError, cached = false)
            )
        }
        // BadQuery/BadResponse/Start/ClientError/InternalError in the middle neither clears nor trips threshold
        nonFailureStatuses.forEach { status ->
            now += 1_000L
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, status, cached = false)
            )
        }

        now += 2_000L
        val probe = monitor.onDnsResponse(Backend.Default, Backend.TransportError, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.ShowNotification,
            monitor.onProbeResult(probe.generation, isOnlineWithoutDns = true)
        )

        // Still active despite Start/BadQuery/BadResponse/ClientError/InternalError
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
        now = 20_000L

        // Build 7 failures then recover with live Complete
        repeat(7) {
            now += 2_000L
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }
        assertEquals(
            BootstrapDnsHealthMonitor.ResponseAction.None,
            monitor.onDnsResponse(Backend.Default, Backend.Complete, cached = false)
        )

        // Need 8 fresh failures over >= 10s again after recovery
        repeat(7) {
            now += 2_000L
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }
        now += 2_000L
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
        now = 20_000L

        repeat(7) {
            now += 2_000L
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }
        now += 2_000L
        val probe = monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        assertTrue(probe is BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity)

        // Subsequent failures while probe is running must return None
        repeat(5) {
            now += 2_000L
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
            )
        }
    }

    @Test
    fun `failed offline probe clears streak and requires fresh failures while alerted suppresses repeats`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })
        now = 20_000L

        repeat(7) {
            now += 2_000L
            monitor.onDnsResponse(Backend.Default, Backend.NoResponse, cached = false)
        }
        now += 2_000L
        val probe1 = monitor.onDnsResponse(Backend.Default, Backend.NoResponse, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity

        // Device is offline -> probe fails, do not notify
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.None,
            monitor.onProbeResult(probe1.generation, isOnlineWithoutDns = false)
        )
        assertFalse(monitor.isAlertActive())

        // Requires 8 fresh failures over >= 10s before probing again
        repeat(7) {
            now += 2_000L
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.NoResponse, cached = false)
            )
        }
        now += 2_000L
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
            now += 2_000L
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.NoResponse, cached = false)
            )
        }
    }

    @Test
    fun `stale probe result after live recovery or reset is ignored`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })
        now = 20_000L

        repeat(7) {
            now += 2_000L
            monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        }
        now += 2_000L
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
        repeat(7) {
            now += 2_000L
            monitor.onDnsResponse(Backend.Default, Backend.SendFailed, cached = false)
        }
        now += 2_000L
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
    fun `reset returns whether alert was active and allows fresh detection after warmup`() {
        var now = 1_000L
        val monitor = BootstrapDnsHealthMonitor(nowMs = { now })
        assertFalse(monitor.reset())

        now = 20_000L
        repeat(7) {
            now += 2_000L
            monitor.onDnsResponse(Backend.Default, Backend.TransportError, cached = false)
        }
        now += 2_000L
        val probe1 = monitor.onDnsResponse(Backend.Default, Backend.TransportError, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.ShowNotification,
            monitor.onProbeResult(probe1.generation, isOnlineWithoutDns = true)
        )
        assertTrue(monitor.isAlertActive())

        assertTrue(monitor.reset())
        assertFalse(monitor.isAlertActive())
        assertFalse(monitor.reset())

        // Advance past post-reset warmup (now was 36s -> warmupUntilMs = 51s)
        now = 55_000L
        repeat(7) {
            now += 2_000L
            assertEquals(
                BootstrapDnsHealthMonitor.ResponseAction.None,
                monitor.onDnsResponse(Backend.Default, Backend.TransportError, cached = false)
            )
        }
        now += 2_000L
        val probe2 = monitor.onDnsResponse(Backend.Default, Backend.TransportError, cached = false)
                as BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
        assertEquals(
            BootstrapDnsHealthMonitor.ProbeAction.ShowNotification,
            monitor.onProbeResult(probe2.generation, isOnlineWithoutDns = true)
        )
        assertTrue(monitor.isAlertActive())
    }
}

