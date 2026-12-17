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
import com.celzero.bravedns.database.BlockedDnsDomainResult
import com.celzero.bravedns.database.BlockedDomainResult
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.CustomDomain
import com.celzero.bravedns.database.DnsLogRepository
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_FIREWALL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.ceil

const val FIREWALL_ASSIST_WINDOW_MS = 15 * 60 * 1000L
const val FIREWALL_ASSIST_MAX_BLOCKED_APPS = 10
const val FIREWALL_ASSIST_MAX_BLOCKED_DOMAINS = 25
const val FIREWALL_ASSIST_INITIAL_VISIBLE_DOMAINS = 10
const val FIREWALL_ASSIST_HOME_ICON_LIMIT = 3
const val FIREWALL_ASSIST_PRIMARY_QUICK_FIX_COUNT = 4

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

/** Aggregated recently-blocked domain entry displayed in Firewall Assist. */
data class FirewallAssistBlockedDomain(
    val domain: String,
    val targetRuleUid: Int,
    val isUniversalScope: Boolean,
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
    val totalBlockedAppsCount: Int = blockedApps.size,
    val blockedDomains: List<FirewallAssistBlockedDomain> = emptyList(),
    val totalBlockedDomainsCount: Int = blockedDomains.size
)

/** Computed display slice and footer metadata for the blocked domains tab. */
data class FirewallAssistDomainListState(
    val visibleDomains: List<FirewallAssistBlockedDomain>,
    val matchedCount: Int,
    val remainingLoadedCount: Int,
    val overflowBeyondCapCount: Int,
    val showSearchBar: Boolean,
    val isFiltered: Boolean
)

/** Snapshot of how a domain trust action can be undone cleanly without leaving stale `NONE` rows. */
sealed class DomainRuleUndoTarget {
    data object Delete : DomainRuleUndoTarget()

    data class Restore(
        val domain: String,
        val uid: Int,
        val ips: String,
        val type: Int,
        val status: Int,
        val proxyId: String,
        val proxyCC: String,
        val modifiedTs: Long,
        val deletedTs: Long,
        val version: Long
    ) : DomainRuleUndoTarget()
}

private data class MergedBlockedUid(
    val uid: Int,
    var lastBlockedMs: Long,
    var count: Int,
    var hasFirewall: Boolean,
    var hasDns: Boolean
)

private data class MergedBlockedDomain(
    val domain: String,
    val targetRuleUid: Int,
    val isUniversalScope: Boolean,
    var lastBlockedMs: Long,
    var count: Int,
    var hasFirewall: Boolean,
    var hasDns: Boolean
)

/**
 * Evaluates whether [domain] is effectively trusted for [targetRuleUid]. Explicit per-app
 * `BLOCK` overrides universal `TRUST`; otherwise per-app `NONE` inherits universal `TRUST`.
 */
fun isDomainEffectivelyTrusted(
    domain: String,
    targetRuleUid: Int,
    statusFor: (String, Int) -> DomainRulesManager.Status
): Boolean {
    val appStatus = statusFor(domain, targetRuleUid)
    if (appStatus == DomainRulesManager.Status.TRUST) return true
    if (appStatus == DomainRulesManager.Status.BLOCK) return false
    return targetRuleUid != Constants.UID_EVERYBODY &&
        statusFor(domain, Constants.UID_EVERYBODY) == DomainRulesManager.Status.TRUST
}

private fun normalizeBlockedDomain(rawDomain: String): String {
    return rawDomain.substringBefore(',').trim().trimEnd('.').lowercase(Locale.ROOT)
}

private fun resolveBlockSource(hasFirewall: Boolean, hasDns: Boolean): BlockSource {
    return when {
        hasFirewall && hasDns -> BlockSource.BOTH
        hasFirewall -> BlockSource.FIREWALL
        else -> BlockSource.DNS
    }
}

/**
 * Combines recent firewall and DNS blocks with active temporary-allow rows into a deduplicated,
 * timestamp-ordered [FirewallAssistSnapshot]. Temporarily allowed UIDs are filtered out before
 * capping to [FIREWALL_ASSIST_MAX_BLOCKED_APPS] so active exceptions never shrink the blocked list.
 * Blocked domains are grouped by `(normalizedDomain, targetRuleUid)` (falling back to
 * [Constants.UID_EVERYBODY] when the source app is unknown), filtered to exclude already-trusted
 * domains, and capped to [FIREWALL_ASSIST_MAX_BLOCKED_DOMAINS].
 */
fun buildFirewallAssistSnapshot(
    nowMs: Long,
    connBlocked: List<BlockedAppResult>,
    dnsBlocked: List<BlockedDnsAppResult>,
    tempAllowedRows: List<AppInfo>,
    packageNamesForUid: (Int) -> List<String>,
    appNamesForUid: (Int) -> List<String>,
    unknownAppLabel: String,
    connBlockedDomains: List<BlockedDomainResult> = emptyList(),
    dnsBlockedDomains: List<BlockedDnsDomainResult> = emptyList(),
    isAppKnown: (Int) -> Boolean = { uid ->
        uid >= 0 && uid != Constants.UID_EVERYBODY && appNamesForUid(uid).isNotEmpty()
    },
    isDomainValid: (String) -> Boolean = DomainRulesManager::isValidDomain,
    isDomainTrusted: (String, Int) -> Boolean = { _, _ -> false }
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
                FirewallAssistBlockedApp(
                    uid = entry.uid,
                    packageName = packageNames.firstOrNull()?.takeIf { it.isNotBlank() } ?: unknownAppLabel,
                    appName = appNames.firstOrNull()?.takeIf { it.isNotBlank() } ?: unknownAppLabel,
                    otherAppsCount = otherCount,
                    blockCount = entry.count,
                    lastBlockedMs = entry.lastBlockedMs,
                    source = resolveBlockSource(entry.hasFirewall, entry.hasDns)
                )
            }
            .toList()

    val mergedDomains = LinkedHashMap<Pair<String, Int>, MergedBlockedDomain>()

    fun recordDomain(
        rawUid: Int,
        rawDomain: String,
        lastBlocked: Long,
        count: Int,
        fromFirewall: Boolean,
        fromDns: Boolean
    ) {
        val domain = normalizeBlockedDomain(rawDomain)
        if (domain.isEmpty() || !isDomainValid(domain)) return
        val isKnown = rawUid >= 0 && rawUid != Constants.UID_EVERYBODY && isAppKnown(rawUid)
        val targetRuleUid = if (isKnown) rawUid else Constants.UID_EVERYBODY
        val isUniversalScope = !isKnown
        val key = domain to targetRuleUid
        val existing = mergedDomains[key]
        if (existing == null) {
            mergedDomains[key] =
                MergedBlockedDomain(
                    domain = domain,
                    targetRuleUid = targetRuleUid,
                    isUniversalScope = isUniversalScope,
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

    connBlockedDomains.forEach {
        recordDomain(it.uid, it.domain, it.lastBlocked, it.count, fromFirewall = true, fromDns = false)
    }
    dnsBlockedDomains.forEach {
        recordDomain(it.uid, it.domain, it.lastBlocked, it.count, fromFirewall = false, fromDns = true)
    }

    val filteredDomains =
        mergedDomains.values.filter { !isDomainTrusted(it.domain, it.targetRuleUid) }
    val blockedDomains =
        filteredDomains
            .asSequence()
            .sortedByDescending { it.lastBlockedMs }
            .take(FIREWALL_ASSIST_MAX_BLOCKED_DOMAINS)
            .map { entry ->
                val packageNames =
                    if (entry.isUniversalScope) emptyList() else packageNamesForUid(entry.targetRuleUid)
                val appNames =
                    if (entry.isUniversalScope) emptyList() else appNamesForUid(entry.targetRuleUid)
                val otherCount =
                    if (entry.isUniversalScope) 0 else (packageNames.size - 1).coerceAtLeast(0)
                val pkg =
                    if (entry.isUniversalScope) {
                        ""
                    } else {
                        packageNames.firstOrNull()?.takeIf { it.isNotBlank() } ?: unknownAppLabel
                    }
                val app =
                    if (entry.isUniversalScope) {
                        unknownAppLabel
                    } else {
                        appNames.firstOrNull()?.takeIf { it.isNotBlank() } ?: unknownAppLabel
                    }
                FirewallAssistBlockedDomain(
                    domain = entry.domain,
                    targetRuleUid = entry.targetRuleUid,
                    isUniversalScope = entry.isUniversalScope,
                    packageName = pkg,
                    appName = app,
                    otherAppsCount = otherCount,
                    blockCount = entry.count,
                    lastBlockedMs = entry.lastBlockedMs,
                    source = resolveBlockSource(entry.hasFirewall, entry.hasDns)
                )
            }
            .toList()

    return FirewallAssistSnapshot(
        blockedApps = blockedApps,
        allowedApps = allowedApps,
        capturedAtMs = nowMs,
        totalBlockedAppsCount = filteredBlocked.size,
        blockedDomains = blockedDomains,
        totalBlockedDomainsCount = filteredDomains.size
    )
}

/**
 * Computes the visible blocked-domain slice, inline search availability, and footer counters
 * for [loadedDomains] (capped at [FIREWALL_ASSIST_MAX_BLOCKED_DOMAINS]) given the current [query]
 * and [isExpanded] state.
 */
fun computeVisibleBlockedDomains(
    loadedDomains: List<FirewallAssistBlockedDomain>,
    totalBlockedDomainsCount: Int,
    query: String,
    isExpanded: Boolean,
    initialVisibleLimit: Int = FIREWALL_ASSIST_INITIAL_VISIBLE_DOMAINS
): FirewallAssistDomainListState {
    val safeLimit = initialVisibleLimit.coerceAtLeast(1)
    val trimmed = query.trim()
    val showSearchBar =
        trimmed.isNotEmpty() || loadedDomains.size > safeLimit || totalBlockedDomainsCount > safeLimit
    val overflowBeyondCapCount = (totalBlockedDomainsCount - loadedDomains.size).coerceAtLeast(0)

    if (trimmed.isNotEmpty()) {
        val matches =
            loadedDomains.filter {
                it.domain.contains(trimmed, ignoreCase = true) ||
                    it.appName.contains(trimmed, ignoreCase = true)
            }
        return FirewallAssistDomainListState(
            visibleDomains = matches,
            matchedCount = matches.size,
            remainingLoadedCount = 0,
            overflowBeyondCapCount = overflowBeyondCapCount,
            showSearchBar = showSearchBar,
            isFiltered = true
        )
    }

    if (isExpanded || loadedDomains.size <= safeLimit) {
        return FirewallAssistDomainListState(
            visibleDomains = loadedDomains,
            matchedCount = loadedDomains.size,
            remainingLoadedCount = 0,
            overflowBeyondCapCount = overflowBeyondCapCount,
            showSearchBar = showSearchBar,
            isFiltered = false
        )
    }

    val visible = loadedDomains.take(safeLimit)
    return FirewallAssistDomainListState(
        visibleDomains = visible,
        matchedCount = loadedDomains.size,
        remainingLoadedCount = loadedDomains.size - visible.size,
        overflowBeyondCapCount = overflowBeyondCapCount,
        showSearchBar = showSearchBar,
        isFiltered = false
    )
}

/**
 * Captures the undo strategy for a [CustomDomain] row **before** `DomainRulesManager.trust()`
 * mutates it. New rows or bare `NONE` rows without proxy settings delete cleanly on Undo;
 * pre-existing `BLOCK` or proxy-carrying rules restore their original state.
 */
fun classifyDomainUndoTarget(existing: CustomDomain?): DomainRuleUndoTarget {
    if (
        existing == null ||
            (existing.status == DomainRulesManager.Status.NONE.id &&
                existing.proxyId.isBlank() &&
                existing.proxyCC.isBlank())
    ) {
        return DomainRuleUndoTarget.Delete
    }
    return DomainRuleUndoTarget.Restore(
        domain = existing.domain,
        uid = existing.uid,
        ips = existing.ips,
        type = existing.type,
        status = existing.status,
        proxyId = existing.proxyId,
        proxyCC = existing.proxyCC,
        modifiedTs = existing.modifiedTs,
        deletedTs = existing.deletedTs,
        version = existing.version
    )
}

/**
 * Undoes a domain trust action by either deleting the created rule from Room and Firestack
 * tries or restoring the previous rule state captured by [classifyDomainUndoTarget].
 */
suspend fun executeDomainTrustUndo(
    targetRuleUid: Int,
    domain: String,
    undoTarget: DomainRuleUndoTarget,
    getObj: suspend (Int, String) -> CustomDomain? = DomainRulesManager::getObj,
    deleteDomain: suspend (CustomDomain) -> Unit = DomainRulesManager::deleteDomain,
    updateDomainRule: suspend (
        String,
        DomainRulesManager.Status,
        DomainRulesManager.DomainType,
        CustomDomain
    ) -> Unit = DomainRulesManager::updateDomainRule,
    bulkUpsertDomains: suspend (List<CustomDomain>) -> Unit = {
        DomainRulesManager.bulkUpsertDomains(it)
    }
) {
    when (undoTarget) {
        is DomainRuleUndoTarget.Delete -> {
            val current = getObj(targetRuleUid, domain) ?: return
            deleteDomain(current)
        }
        is DomainRuleUndoTarget.Restore -> {
            val current = getObj(targetRuleUid, domain)
            if (current != null) {
                updateDomainRule(
                    undoTarget.domain,
                    DomainRulesManager.Status.getStatus(undoTarget.status),
                    DomainRulesManager.DomainType.getType(undoTarget.type),
                    current
                )
            } else {
                val restored =
                    CustomDomain(
                        domain = undoTarget.domain,
                        uid = undoTarget.uid,
                        ips = undoTarget.ips,
                        type = undoTarget.type,
                        status = undoTarget.status,
                        proxyId = undoTarget.proxyId,
                        proxyCC = undoTarget.proxyCC,
                        modifiedTs = undoTarget.modifiedTs,
                        deletedTs = undoTarget.deletedTs,
                        version = undoTarget.version
                    )
                bulkUpsertDomains(listOf(restored))
            }
        }
    }
}

/**
 * Merges blocked domains from the latest snapshot with domains trusted during the current
 * Firewall Assist session so trusted rows stay in-place with an Undo button across refreshes.
 */
fun mergeSessionTrustedDomains(
    snapshotDomains: List<FirewallAssistBlockedDomain>,
    sessionTrusted: Collection<FirewallAssistBlockedDomain>
): List<FirewallAssistBlockedDomain> {
    if (sessionTrusted.isEmpty()) return snapshotDomains
    val merged = ArrayList<FirewallAssistBlockedDomain>(snapshotDomains.size + sessionTrusted.size)
    val seenKeys = HashSet<Pair<Int, String>>(snapshotDomains.size + sessionTrusted.size)
    for (entry in snapshotDomains) {
        if (seenKeys.add(entry.targetRuleUid to entry.domain)) {
            merged.add(entry)
        }
    }
    for (entry in sessionTrusted) {
        if (seenKeys.add(entry.targetRuleUid to entry.domain)) {
            merged.add(entry)
        }
    }
    return merged.sortedByDescending { it.lastBlockedMs }
}

/** Returns remaining temporary-allow minutes rounded up, or `0` once expired. */
fun remainingTempAllowMinutes(expiryTimeMs: Long, nowMs: Long): Int {
    if (expiryTimeMs <= nowMs) return 0
    return ceil((expiryTimeMs - nowMs) / 60_000.0).toInt().coerceAtLeast(1)
}

/**
 * Stably partitions [items] so entries matching [isEnabled] appear first in their original
 * relative order, followed by the remaining entries in their original relative order.
 */
fun <T> orderEnabledFirst(items: List<T>, isEnabled: (T) -> Boolean): List<T> {
    val enabled = ArrayList<T>(items.size)
    val disabled = ArrayList<T>(items.size)
    for (item in items) {
        if (isEnabled(item)) enabled.add(item) else disabled.add(item)
    }
    enabled.addAll(disabled)
    return enabled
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
        DomainRulesManager.ensureLoaded()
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
        val connBlockedDomains =
            runCatching { connectionTrackerRepository.getAllRecentlyBlockedDomains(sinceTime) }
                .getOrElse {
                    Logger.w(LOG_TAG_FIREWALL, "assist conn-blocked-domains query failed: ${it.message}")
                    emptyList()
                }
        val dnsBlockedDomains =
            runCatching { dnsLogRepository.getAllRecentlyBlockedDnsDomains(sinceTime) }
                .getOrElse {
                    Logger.w(LOG_TAG_FIREWALL, "assist dns-blocked-domains query failed: ${it.message}")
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

        val domainCandidateUids = LinkedHashSet<Int>()
        connBlockedDomains.forEach {
            if (it.uid >= 0 && it.uid != Constants.UID_EVERYBODY) domainCandidateUids.add(it.uid)
        }
        dnsBlockedDomains.forEach {
            if (it.uid >= 0 && it.uid != Constants.UID_EVERYBODY) domainCandidateUids.add(it.uid)
        }
        val knownUids = HashSet<Int>(domainCandidateUids.size)
        val appBlockedDomainUids = HashSet<Int>()
        for (uid in domainCandidateUids) {
            if (FirewallManager.hasUid(uid)) {
                knownUids.add(uid)
                if (
                    FirewallManager.appStatus(uid) == FirewallManager.FirewallStatus.ISOLATE ||
                        FirewallManager.connectionStatus(uid) == FirewallManager.ConnectionStatus.BOTH
                ) {
                    appBlockedDomainUids.add(uid)
                }
            }
        }
        val domainEligibleConn = connBlockedDomains.filter { it.uid !in appBlockedDomainUids }
        val domainEligibleDns = dnsBlockedDomains.filter { it.uid !in appBlockedDomainUids }

        val metadataUids = LinkedHashSet<Int>(displayUids.size + knownUids.size)
        metadataUids.addAll(displayUids)
        metadataUids.addAll(knownUids)
        val pkgByUid = HashMap<Int, List<String>>(metadataUids.size)
        val nameByUid = HashMap<Int, List<String>>(metadataUids.size)
        for (uid in metadataUids) {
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
            unknownAppLabel = unknownAppLabel,
            connBlockedDomains = domainEligibleConn,
            dnsBlockedDomains = domainEligibleDns,
            isAppKnown = { uid -> knownUids.contains(uid) },
            isDomainValid = DomainRulesManager::isValidDomain,
            isDomainTrusted = { domain, targetUid ->
                isDomainEffectivelyTrusted(domain, targetUid, DomainRulesManager::status)
            }
        )
    }
