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
import com.celzero.bravedns.database.BlockedDnsDomainResult
import com.celzero.bravedns.database.BlockedDomainResult
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.InternetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun `orderEnabledFirst preserves canonical order when none or all enabled`() {
        assertEquals(4, FIREWALL_ASSIST_PRIMARY_QUICK_FIX_COUNT)
        val items = (1..12).toList()

        val noneEnabled = orderEnabledFirst(items) { false }
        assertEquals(items, noneEnabled)
        assertEquals(listOf(1, 2, 3, 4), noneEnabled.take(FIREWALL_ASSIST_PRIMARY_QUICK_FIX_COUNT))
        assertEquals((5..12).toList(), noneEnabled.drop(FIREWALL_ASSIST_PRIMARY_QUICK_FIX_COUNT))

        val allEnabled = orderEnabledFirst(items) { true }
        assertEquals(items, allEnabled)
    }

    @Test
    fun `orderEnabledFirst places sparse enabled items first while keeping relative order`() {
        val items = (1..12).toList()
        val enabled = setOf(2, 7, 11)

        val ordered = orderEnabledFirst(items) { it in enabled }

        assertEquals(listOf(2, 7, 11, 1, 3, 4, 5, 6, 8, 9, 10, 12), ordered)
        assertEquals(listOf(2, 7, 11, 1), ordered.take(FIREWALL_ASSIST_PRIMARY_QUICK_FIX_COUNT))
        assertEquals(listOf(3, 4, 5, 6, 8, 9, 10, 12), ordered.drop(FIREWALL_ASSIST_PRIMARY_QUICK_FIX_COUNT))
    }

    @Test
    fun `orderEnabledFirst puts first 4 enabled in primary and remaining enabled first in extra`() {
        val items = (1..12).toList()
        val enabled = setOf(3, 5, 6, 8, 10, 12)

        val ordered = orderEnabledFirst(items) { it in enabled }

        assertEquals(listOf(3, 5, 6, 8), ordered.take(FIREWALL_ASSIST_PRIMARY_QUICK_FIX_COUNT))
        assertEquals(
            listOf(10, 12, 1, 2, 4, 7, 9, 11),
            ordered.drop(FIREWALL_ASSIST_PRIMARY_QUICK_FIX_COUNT)
        )
    }

    @Test
    fun `merges blocked domains from connection tracker and dns logs with normalization`() {
        val now = 6_000_000L
        val connDomains =
            listOf(
                BlockedDomainResult(
                    uid = 6001,
                    domain = "API.Example.COM.,fallback.example.org",
                    lastBlocked = now - 5_000L,
                    count = 3
                ),
                BlockedDomainResult(
                    uid = 6002,
                    domain = "fw.only.net",
                    lastBlocked = now - 2_000L,
                    count = 2
                )
            )
        val dnsDomains =
            listOf(
                BlockedDnsDomainResult(
                    uid = 6001,
                    domain = "api.example.com.",
                    lastBlocked = now - 1_000L,
                    count = 4
                ),
                BlockedDnsDomainResult(
                    uid = 6003,
                    domain = "dns.only.org",
                    lastBlocked = now - 3_000L,
                    count = 5
                )
            )

        val snapshot =
            buildFirewallAssistSnapshot(
                nowMs = now,
                connBlocked = emptyList(),
                dnsBlocked = emptyList(),
                tempAllowedRows = emptyList(),
                packageNamesForUid = { uid -> listOf("pkg.$uid") },
                appNamesForUid = { uid -> listOf("App $uid") },
                unknownAppLabel = "Unknown",
                connBlockedDomains = connDomains,
                dnsBlockedDomains = dnsDomains
            )

        assertEquals(
            listOf("api.example.com", "fw.only.net", "dns.only.org"),
            snapshot.blockedDomains.map { it.domain }
        )
        val merged = snapshot.blockedDomains[0]
        assertEquals(6001, merged.targetRuleUid)
        assertFalse(merged.isUniversalScope)
        assertEquals(7, merged.blockCount)
        assertEquals(now - 1_000L, merged.lastBlockedMs)
        assertEquals(BlockSource.BOTH, merged.source)
        assertEquals(BlockSource.FIREWALL, snapshot.blockedDomains[1].source)
        assertEquals(BlockSource.DNS, snapshot.blockedDomains[2].source)
    }

    @Test
    fun `same blocked domain for two distinct known apps yields separate app-scoped rows`() {
        val now = 7_000_000L
        val dnsDomains =
            listOf(
                BlockedDnsDomainResult(uid = 7001, domain = "ads.example.com", lastBlocked = now - 1_000L, count = 2),
                BlockedDnsDomainResult(uid = 7002, domain = "ads.example.com", lastBlocked = now - 2_000L, count = 3)
            )

        val snapshot =
            buildFirewallAssistSnapshot(
                nowMs = now,
                connBlocked = emptyList(),
                dnsBlocked = emptyList(),
                tempAllowedRows = emptyList(),
                packageNamesForUid = { uid -> listOf("pkg.$uid") },
                appNamesForUid = { uid -> listOf("App $uid") },
                unknownAppLabel = "Unknown",
                dnsBlockedDomains = dnsDomains
            )

        assertEquals(2, snapshot.blockedDomains.size)
        assertEquals(listOf(7001, 7002), snapshot.blockedDomains.map { it.targetRuleUid })
        assertEquals(listOf("App 7001", "App 7002"), snapshot.blockedDomains.map { it.appName })
        assertTrue(snapshot.blockedDomains.all { !it.isUniversalScope && it.domain == "ads.example.com" })
    }

    @Test
    fun `unknown and untracked uids fall back to UID_EVERYBODY and merge by domain`() {
        val now = 8_000_000L
        val connDomains =
            listOf(
                BlockedDomainResult(
                    uid = Constants.INVALID_UID,
                    domain = "telemetry.example.com",
                    lastBlocked = now - 4_000L,
                    count = 2
                )
            )
        val dnsDomains =
            listOf(
                BlockedDnsDomainResult(
                    uid = 99999,
                    domain = "Telemetry.Example.com.",
                    lastBlocked = now - 1_000L,
                    count = 5
                )
            )

        val snapshot =
            buildFirewallAssistSnapshot(
                nowMs = now,
                connBlocked = emptyList(),
                dnsBlocked = emptyList(),
                tempAllowedRows = emptyList(),
                packageNamesForUid = { emptyList() },
                appNamesForUid = { emptyList() },
                unknownAppLabel = "Unknown",
                connBlockedDomains = connDomains,
                dnsBlockedDomains = dnsDomains,
                isAppKnown = { false }
            )

        assertEquals(1, snapshot.blockedDomains.size)
        val entry = snapshot.blockedDomains.single()
        assertEquals("telemetry.example.com", entry.domain)
        assertEquals(Constants.UID_EVERYBODY, entry.targetRuleUid)
        assertTrue(entry.isUniversalScope)
        assertEquals("", entry.packageName)
        assertEquals("Unknown", entry.appName)
        assertEquals(7, entry.blockCount)
        assertEquals(BlockSource.BOTH, entry.source)
    }

    @Test
    fun `filters already trusted domains before capping to 10 while preserving total count`() {
        val now = 9_000_000L
        val dnsDomains =
            (1..14).map { idx ->
                BlockedDnsDomainResult(
                    uid = 9001,
                    domain = "host$idx.example.com",
                    lastBlocked = now - idx * 1_000L,
                    count = 1
                )
            }
        val trusted = setOf("host1.example.com" to 9001, "host2.example.com" to 9001)

        val snapshot =
            buildFirewallAssistSnapshot(
                nowMs = now,
                connBlocked = emptyList(),
                dnsBlocked = emptyList(),
                tempAllowedRows = emptyList(),
                packageNamesForUid = { uid -> listOf("pkg.$uid") },
                appNamesForUid = { uid -> listOf("App $uid") },
                unknownAppLabel = "Unknown",
                dnsBlockedDomains = dnsDomains,
                isDomainTrusted = { domain, targetUid -> trusted.contains(domain to targetUid) }
            )

        assertEquals(FIREWALL_ASSIST_MAX_BLOCKED_DOMAINS, snapshot.blockedDomains.size)
        assertEquals(12, snapshot.totalBlockedDomainsCount)
        assertEquals(
            (3..12).map { "host$it.example.com" },
            snapshot.blockedDomains.map { it.domain }
        )
    }

    @Test
    fun `isDomainEffectivelyTrusted respects app block overriding universal trust`() {
        val rules =
            mapOf(
                ("shared.example.com" to Constants.UID_EVERYBODY) to DomainRulesManager.Status.TRUST,
                ("shared.example.com" to 1001) to DomainRulesManager.Status.BLOCK,
                ("shared.example.com" to 1002) to DomainRulesManager.Status.NONE,
                ("app-only.example.com" to 1001) to DomainRulesManager.Status.TRUST
            )
        val lookup: (String, Int) -> DomainRulesManager.Status = { domain, uid ->
            rules[domain to uid] ?: DomainRulesManager.Status.NONE
        }

        assertFalse(isDomainEffectivelyTrusted("shared.example.com", 1001, lookup))
        assertTrue(isDomainEffectivelyTrusted("shared.example.com", 1002, lookup))
        assertTrue(isDomainEffectivelyTrusted("shared.example.com", Constants.UID_EVERYBODY, lookup))
        assertTrue(isDomainEffectivelyTrusted("app-only.example.com", 1001, lookup))
        assertFalse(isDomainEffectivelyTrusted("app-only.example.com", 1002, lookup))
    }

    @Test
    fun `rejects blank domains and bare IP literals from blocked domains`() {
        val now = 10_000_000L
        val connDomains =
            listOf(
                BlockedDomainResult(uid = 10001, domain = "", lastBlocked = now - 100L, count = 1),
                BlockedDomainResult(uid = 10001, domain = "   ", lastBlocked = now - 200L, count = 1),
                BlockedDomainResult(uid = 10001, domain = "1.1.1.1", lastBlocked = now - 300L, count = 2),
                BlockedDomainResult(uid = 10001, domain = "2001:db8::1", lastBlocked = now - 400L, count = 3),
                BlockedDomainResult(uid = 10001, domain = "valid.example.com", lastBlocked = now - 500L, count = 4)
            )

        val snapshot =
            buildFirewallAssistSnapshot(
                nowMs = now,
                connBlocked = emptyList(),
                dnsBlocked = emptyList(),
                tempAllowedRows = emptyList(),
                packageNamesForUid = { uid -> listOf("pkg.$uid") },
                appNamesForUid = { uid -> listOf("App $uid") },
                unknownAppLabel = "Unknown",
                connBlockedDomains = connDomains
            )

        assertEquals(listOf("valid.example.com"), snapshot.blockedDomains.map { it.domain })
        assertEquals(1, snapshot.totalBlockedDomainsCount)
    }
}
