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
package com.celzero.bravedns.data

import com.celzero.bravedns.database.AppInfo
import com.celzero.bravedns.database.BlockedAppResult
import com.celzero.bravedns.database.BlockedDnsAppResult
import com.celzero.bravedns.util.InternetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallAssistSnapshotTest {

    private fun appInfoRow(uid: Int, pkg: String, name: String, expiryMs: Long): AppInfo {
        return AppInfo(
            packageName = pkg,
            appName = name,
            uid = uid,
            isSystemApp = false,
            firewallStatus = 0,
            appCategory = "",
            wifiDataUsed = 0L,
            mobileDataUsed = 0L,
            connectionStatus = 0,
            isProxyExcluded = false,
            screenOffAllowed = false,
            backgroundAllowed = false
        ).apply {
            tempAllowEnabled = true
            tempAllowExpiryTime = expiryMs
        }
    }

    @Test
    fun `merges firewall and dns blocks by uid with attribution and latest timestamp`() {
        val now = 1_000_000L
        val connBlocked =
            listOf(
                BlockedAppResult(uid = 1001, lastBlocked = now - 5_000L, count = 4),
                BlockedAppResult(uid = 1002, lastBlocked = now - 2_000L, count = 2)
            )
        val dnsBlocked =
            listOf(
                BlockedDnsAppResult(uid = 1001, lastBlocked = now - 1_000L, count = 3),
                BlockedDnsAppResult(uid = 1003, lastBlocked = now - 3_000L, count = 7)
            )

        val snapshot =
            buildFirewallAssistSnapshot(
                nowMs = now,
                connBlocked = connBlocked,
                dnsBlocked = dnsBlocked,
                tempAllowedRows = emptyList(),
                packageNamesForUid = { uid -> listOf("pkg.$uid") },
                appNamesForUid = { uid -> listOf("App $uid") },
                unknownAppLabel = "Unknown"
            )

        assertEquals(listOf(1001, 1002, 1003), snapshot.blockedApps.map { it.uid })
        val merged1001 = snapshot.blockedApps[0]
        assertEquals(7, merged1001.blockCount)
        assertEquals(now - 1_000L, merged1001.lastBlockedMs)
        assertEquals(BlockSource.BOTH, merged1001.source)
        assertEquals(BlockSource.FIREWALL, snapshot.blockedApps[1].source)
        assertEquals(BlockSource.DNS, snapshot.blockedApps[2].source)
    }

    @Test
    fun `filters temp allowed uids before capping blocked list to 10`() {
        val now = 2_000_000L
        val connBlocked =
            (1..12).map { idx ->
                BlockedAppResult(uid = 2000 + idx, lastBlocked = now - idx * 1_000L, count = 1)
            }
        val tempAllowed =
            listOf(1, 2, 3).map { idx ->
                appInfoRow(
                    uid = 2000 + idx,
                    pkg = "com.example.a$idx",
                    name = "Allowed $idx",
                    expiryMs = now + 600_000L
                )
            }

        val snapshot =
            buildFirewallAssistSnapshot(
                nowMs = now,
                connBlocked = connBlocked,
                dnsBlocked = emptyList(),
                tempAllowedRows = tempAllowed,
                packageNamesForUid = { uid -> listOf("pkg.$uid") },
                appNamesForUid = { uid -> listOf("App $uid") },
                unknownAppLabel = "Unknown"
            )

        assertEquals(9, snapshot.blockedApps.size)
        assertEquals(9, snapshot.totalBlockedAppsCount)
        assertEquals((4..12).map { 2000 + it }, snapshot.blockedApps.map { it.uid })
        assertEquals(3, snapshot.allowedApps.size)
    }

    @Test
    fun `caps blocked list to 10 while preserving uncapped totalBlockedAppsCount`() {
        val now = 2_500_000L
        val connBlocked =
            (1..15).map { idx ->
                BlockedAppResult(uid = 2500 + idx, lastBlocked = now - idx * 1_000L, count = 1)
            }
        val tempAllowed =
            listOf(1, 2).map { idx ->
                appInfoRow(
                    uid = 2500 + idx,
                    pkg = "com.example.allowed$idx",
                    name = "Allowed $idx",
                    expiryMs = now + 600_000L
                )
            }

        val snapshot =
            buildFirewallAssistSnapshot(
                nowMs = now,
                connBlocked = connBlocked,
                dnsBlocked = emptyList(),
                tempAllowedRows = tempAllowed,
                packageNamesForUid = { uid -> listOf("pkg.$uid") },
                appNamesForUid = { uid -> listOf("App $uid") },
                unknownAppLabel = "Unknown"
            )

        assertEquals(FIREWALL_ASSIST_MAX_BLOCKED_APPS, snapshot.blockedApps.size)
        assertEquals(13, snapshot.totalBlockedAppsCount)
        assertEquals((3..12).map { 2500 + it }, snapshot.blockedApps.map { it.uid })
    }

    @Test
    fun `skips negative uids and falls back to unknown label when metadata missing`() {
        val now = 3_000_000L
        val connBlocked =
            listOf(
                BlockedAppResult(uid = -1, lastBlocked = now - 500L, count = 9),
                BlockedAppResult(uid = 3001, lastBlocked = now - 1_000L, count = 1)
            )
        val dnsBlocked =
            listOf(BlockedDnsAppResult(uid = -5, lastBlocked = now - 200L, count = 3))

        val snapshot =
            buildFirewallAssistSnapshot(
                nowMs = now,
                connBlocked = connBlocked,
                dnsBlocked = dnsBlocked,
                tempAllowedRows = emptyList(),
                packageNamesForUid = { emptyList() },
                appNamesForUid = { emptyList() },
                unknownAppLabel = "Unknown"
            )

        assertEquals(1, snapshot.blockedApps.size)
        val entry = snapshot.blockedApps.single()
        assertEquals(3001, entry.uid)
        assertEquals("Unknown", entry.packageName)
        assertEquals("Unknown", entry.appName)
        assertEquals(0, entry.otherAppsCount)
    }

    @Test
    fun `groups multi-package uids and excludes expired temp-allow rows`() {
        val now = 4_000_000L
        val tempAllowedRows =
            listOf(
                appInfoRow(4001, "com.shared.one", "Shared One", expiryMs = now + 120_000L),
                appInfoRow(4001, "com.shared.two", "Shared Two", expiryMs = now + 300_000L),
                appInfoRow(4002, "com.expired.app", "Expired App", expiryMs = now - 1L),
                appInfoRow(4003, "com.boundary.app", "Boundary App", expiryMs = now)
            )

        val snapshot =
            buildFirewallAssistSnapshot(
                nowMs = now,
                connBlocked = listOf(BlockedAppResult(uid = 4001, lastBlocked = now - 500L, count = 2)),
                dnsBlocked = emptyList(),
                tempAllowedRows = tempAllowedRows,
                packageNamesForUid = { listOf("com.shared.one", "com.shared.two") },
                appNamesForUid = { listOf("Shared One", "Shared Two") },
                unknownAppLabel = "Unknown"
            )

        assertEquals(1, snapshot.allowedApps.size)
        val allowed = snapshot.allowedApps.single()
        assertEquals(4001, allowed.uid)
        assertEquals(1, allowed.otherAppsCount)
        assertEquals(now + 300_000L, allowed.expiryTimeMs)
        assertTrue(snapshot.blockedApps.isEmpty())
    }

    @Test
    fun `remainingTempAllowMinutes rounds up positive durations and returns zero once expired`() {
        val now = 5_000_000L
        assertEquals(0, remainingTempAllowMinutes(now - 1_000L, now))
        assertEquals(0, remainingTempAllowMinutes(now, now))
        assertEquals(1, remainingTempAllowMinutes(now + 1L, now))
        assertEquals(13, remainingTempAllowMinutes(now + 12 * 60_000L + 6_000L, now))
        assertEquals(15, remainingTempAllowMinutes(now + 15 * 60_000L, now))
    }

    @Test
    fun `nextInternetProtocolId preserves IPv6 by stepping to IPv46 first`() {
        assertEquals(InternetProtocol.IPv46.id, nextInternetProtocolId(InternetProtocol.IPv4.id))
        assertEquals(InternetProtocol.IPv46.id, nextInternetProtocolId(InternetProtocol.IPv6.id))
        assertEquals(InternetProtocol.IPv4.id, nextInternetProtocolId(InternetProtocol.IPv46.id))
        assertEquals(InternetProtocol.IPv4.id, nextInternetProtocolId(InternetProtocol.ALWAYSv46.id))
    }
}
