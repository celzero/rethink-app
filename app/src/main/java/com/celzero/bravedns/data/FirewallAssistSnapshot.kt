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
import com.celzero.bravedns.database.AppInfoRepository
import com.celzero.bravedns.database.BlockedAppResult
import com.celzero.bravedns.database.BlockedDnsAppResult
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.DnsLogRepository
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_FIREWALL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil

const val FIREWALL_ASSIST_WINDOW_MS = 15 * 60 * 1000L
const val FIREWALL_ASSIST_MAX_BLOCKED_APPS = 10
const val FIREWALL_ASSIST_HOME_ICON_LIMIT = 3

/** Layer(s) responsible for blocking an app's recent activity. */
enum class BlockSource {
    FIREWALL,
    DNS,
    BOTH
}

/** Aggregated recently-blocked app entry displayed in Firewall Assist. */
data class FirewallAssistBlockedApp(
    val uid: Int,
    val packageName: String,
    val appName: String,
    val otherAppsCount: Int,
    val blockCount: Int,
    val lastBlockedMs: Long,
    val source: BlockSource
)

/** Active temporary-allow entry displayed in Firewall Assist. */
data class FirewallAssistAllowedApp(
    val uid: Int,
    val packageName: String,
    val appName: String,
    val otherAppsCount: Int,
    val expiryTimeMs: Long
)

/** Point-in-time snapshot powering the Home Assist widget and bottom sheet. */
data class FirewallAssistSnapshot(
    val blockedApps: List<FirewallAssistBlockedApp>,
    val allowedApps: List<FirewallAssistAllowedApp>,
    val capturedAtMs: Long,
    val totalBlockedAppsCount: Int = blockedApps.size
)

private data class MergedBlockedUid(
    val uid: Int,
    var lastBlockedMs: Long,
    var count: Int,
    var hasFirewall: Boolean,
    var hasDns: Boolean
)

/**
 * Combines recent firewall and DNS blocks with active temporary-allow rows into a deduplicated,
 * timestamp-ordered [FirewallAssistSnapshot]. Temporarily allowed UIDs are filtered out before
 * capping to [FIREWALL_ASSIST_MAX_BLOCKED_APPS] so active exceptions never shrink the blocked list.
 */
fun buildFirewallAssistSnapshot(
    nowMs: Long,
    connBlocked: List<BlockedAppResult>,
    dnsBlocked: List<BlockedDnsAppResult>,
    tempAllowedRows: List<AppInfo>,
    packageNamesForUid: (Int) -> List<String>,
    appNamesForUid: (Int) -> List<String>,
    unknownAppLabel: String
): FirewallAssistSnapshot {
    val activeAllowed = tempAllowedRows.filter { it.tempAllowExpiryTime > nowMs }
    val allowedApps =
        activeAllowed
            .groupBy { it.uid }
            .values
            .mapNotNull { rows ->
                val primary = rows.firstOrNull() ?: return@mapNotNull null
                val otherCount = (rows.size - 1).coerceAtLeast(0)
                val expiryTimeMs = rows.maxOfOrNull { it.tempAllowExpiryTime } ?: primary.tempAllowExpiryTime
                FirewallAssistAllowedApp(
                    uid = primary.uid,
                    packageName = primary.packageName.ifBlank { unknownAppLabel },
                    appName = primary.appName.ifBlank { unknownAppLabel },
                    otherAppsCount = otherCount,
                    expiryTimeMs = expiryTimeMs
                )
            }
            .sortedByDescending { it.expiryTimeMs }

    val tempAllowedUids = allowedApps.map { it.uid }.toSet()
    val merged = LinkedHashMap<Int, MergedBlockedUid>()

    fun record(uid: Int, lastBlocked: Long, count: Int, fromFirewall: Boolean, fromDns: Boolean) {
        if (uid < 0) return
        val existing = merged[uid]
        if (existing == null) {
            merged[uid] =
                MergedBlockedUid(
                    uid = uid,
                    lastBlockedMs = lastBlocked,
                    count = count,
                    hasFirewall = fromFirewall,
                    hasDns = fromDns
                )
        } else {
            existing.lastBlockedMs = maxOf(existing.lastBlockedMs, lastBlocked)
            existing.count += count
            existing.hasFirewall = existing.hasFirewall || fromFirewall
            existing.hasDns = existing.hasDns || fromDns
        }
    }

    connBlocked.forEach { record(it.uid, it.lastBlocked, it.count, fromFirewall = true, fromDns = false) }
    dnsBlocked.forEach { record(it.uid, it.lastBlocked, it.count, fromFirewall = false, fromDns = true) }

    val filteredBlocked = merged.values.filter { !tempAllowedUids.contains(it.uid) }
    val blockedApps =
        filteredBlocked
            .asSequence()
            .sortedByDescending { it.lastBlockedMs }
            .take(FIREWALL_ASSIST_MAX_BLOCKED_APPS)
            .map { entry ->
                val packageNames = packageNamesForUid(entry.uid)
                val appNames = appNamesForUid(entry.uid)
                val otherCount = (packageNames.size - 1).coerceAtLeast(0)
                val source =
                    when {
                        entry.hasFirewall && entry.hasDns -> BlockSource.BOTH
                        entry.hasFirewall -> BlockSource.FIREWALL
                        else -> BlockSource.DNS
                    }
                FirewallAssistBlockedApp(
                    uid = entry.uid,
                    packageName = packageNames.firstOrNull()?.takeIf { it.isNotBlank() } ?: unknownAppLabel,
                    appName = appNames.firstOrNull()?.takeIf { it.isNotBlank() } ?: unknownAppLabel,
                    otherAppsCount = otherCount,
                    blockCount = entry.count,
                    lastBlockedMs = entry.lastBlockedMs,
                    source = source
                )
            }
            .toList()

    return FirewallAssistSnapshot(
        blockedApps = blockedApps,
        allowedApps = allowedApps,
        capturedAtMs = nowMs,
        totalBlockedAppsCount = filteredBlocked.size
    )
}

/** Returns remaining temporary-allow minutes rounded up, or `0` once expired. */
fun remainingTempAllowMinutes(expiryTimeMs: Long, nowMs: Long): Int {
    if (expiryTimeMs <= nowMs) return 0
    return ceil((expiryTimeMs - nowMs) / 60_000.0).toInt().coerceAtLeast(1)
}

/**
 * Cycles the quick-fix IP mode between IPv4-only and IPv4+IPv6 without clobbering IPv6-only
 * into IPv4-only on the first tap.
 */
fun nextInternetProtocolId(currentId: Int): Int {
    return when (currentId) {
        InternetProtocol.IPv4.id -> InternetProtocol.IPv46.id
        InternetProtocol.IPv6.id -> InternetProtocol.IPv46.id
        InternetProtocol.IPv46.id -> InternetProtocol.IPv4.id
        InternetProtocol.ALWAYSv46.id -> InternetProtocol.IPv4.id
        else -> InternetProtocol.IPv46.id
    }
}

/** Loads a fresh [FirewallAssistSnapshot] on [Dispatchers.IO] using current DB and app state. */
suspend fun loadFirewallAssistSnapshot(
    connectionTrackerRepository: ConnectionTrackerRepository,
    dnsLogRepository: DnsLogRepository,
    appInfoRepository: AppInfoRepository,
    unknownAppLabel: String,
    nowMs: Long = System.currentTimeMillis()
): FirewallAssistSnapshot =
    withContext(Dispatchers.IO) {
        val sinceTime = nowMs - FIREWALL_ASSIST_WINDOW_MS
        val tempAllowedRows =
            runCatching { appInfoRepository.getAllTempAllowedApps(nowMs) }
                .getOrElse {
                    Logger.w(LOG_TAG_FIREWALL, "assist temp-allow query failed: ${it.message}")
                    emptyList()
                }
        val connBlocked =
            runCatching { connectionTrackerRepository.getAllRecentlyBlockedApps(sinceTime) }
                .getOrElse {
                    Logger.w(LOG_TAG_FIREWALL, "assist conn-blocked query failed: ${it.message}")
                    emptyList()
                }
        val dnsBlocked =
            runCatching { dnsLogRepository.getAllRecentlyBlockedDnsApps(sinceTime) }
                .getOrElse {
                    Logger.w(LOG_TAG_FIREWALL, "assist dns-blocked query failed: ${it.message}")
                    emptyList()
                }

        val tempAllowedUids =
            tempAllowedRows.asSequence()
                .filter { it.tempAllowExpiryTime > nowMs }
                .map { it.uid }
                .toSet()
        val latestByUid = LinkedHashMap<Int, Long>()
        fun recordLatest(uid: Int, lastBlocked: Long) {
            if (uid < 0 || tempAllowedUids.contains(uid)) return
            val prev = latestByUid[uid]
            if (prev == null || lastBlocked > prev) {
                latestByUid[uid] = lastBlocked
            }
        }
        connBlocked.forEach { recordLatest(it.uid, it.lastBlocked) }
        dnsBlocked.forEach { recordLatest(it.uid, it.lastBlocked) }

        val displayUids =
            latestByUid.entries
                .sortedByDescending { it.value }
                .take(FIREWALL_ASSIST_MAX_BLOCKED_APPS)
                .map { it.key }
        val pkgByUid = HashMap<Int, List<String>>(displayUids.size)
        val nameByUid = HashMap<Int, List<String>>(displayUids.size)
        for (uid in displayUids) {
            pkgByUid[uid] = FirewallManager.getPackageNamesByUid(uid)
            nameByUid[uid] = FirewallManager.getAppNamesByUid(uid)
        }

        buildFirewallAssistSnapshot(
            nowMs = nowMs,
            connBlocked = connBlocked,
            dnsBlocked = dnsBlocked,
            tempAllowedRows = tempAllowedRows,
            packageNamesForUid = { uid -> pkgByUid[uid].orEmpty() },
            appNamesForUid = { uid -> nameByUid[uid].orEmpty() },
            unknownAppLabel = unknownAppLabel
        )
    }
