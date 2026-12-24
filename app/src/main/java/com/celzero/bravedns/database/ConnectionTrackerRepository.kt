/*
 * Copyright 2020 RethinkDNS and its authors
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
package com.celzero.bravedns.database

import androidx.lifecycle.LiveData
import com.celzero.bravedns.data.ConnectionSummary
import com.celzero.bravedns.data.DataUsage
import com.celzero.bravedns.data.RecentRoutedAppRow
import com.celzero.bravedns.service.PersistentState
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class ConnectionTrackerRepository(private val connectionTrackerDAO: ConnectionTrackerDAO) {

    suspend fun insert(connectionTracker: ConnectionTracker) {
        connectionTrackerDAO.insert(connectionTracker)
    }

    suspend fun insertBatch(conns: List<ConnectionTracker>) {
        connectionTrackerDAO.insertBatch(conns)
    }

    suspend fun updateBatch(summary: List<ConnectionSummary>) {
        summary.forEach {
            if (!it.targetIp.isNullOrEmpty()) {
                val flag = it.flag.orEmpty()
                connectionTrackerDAO.updateSummary(
                    it.connId,
                    it.pid,
                    it.rpid,
                    it.downloadBytes,
                    it.uploadBytes,
                    it.duration,
                    it.rtt,
                    it.message,
                    it.targetIp,
                    flag
                )
            } else {
                connectionTrackerDAO.updateSummary(
                    it.connId,
                    it.pid,
                    it.rpid,
                    it.downloadBytes,
                    it.uploadBytes,
                    it.duration,
                    it.rtt,
                    it.message
                )
            }
        }
    }

    suspend fun purgeLogsByDate(date: Long) {
        connectionTrackerDAO.purgeLogsByDate(date)
    }

    suspend fun clearAllData() {
        connectionTrackerDAO.clearAllData()
    }

    fun logsCount(): LiveData<Long> {
        return connectionTrackerDAO.logsCount()
    }

    fun getLeastLoggedTime(): Long {
        return connectionTrackerDAO.getLeastLoggedTime()
    }

    suspend fun getConnIdByUidIpAddress(uid: Int, ipAddress: String, to: Long): List<String> {
        return connectionTrackerDAO.getConnIdByUidIpAddress(uid, ipAddress, to)
    }

    suspend fun clearLogsByUid(uid: Int) {
        connectionTrackerDAO.clearLogsByUid(uid)
    }

    suspend fun clearLogsByRule(rule: String) {
        connectionTrackerDAO.clearLogsByRule(rule)
    }

    suspend fun getDataUsage(before: Long, current: Long): List<DataUsage>? {
        return connectionTrackerDAO.getDataUsage(before, current)
    }

    suspend fun getBlockedUniversalRulesCount(): Map<String, Int> {
        return connectionTrackerDAO.getBlockedUniversalRulesCount()
            .associate { it.blockedByRule to it.count }
    }

    suspend fun getRecentRoutedAppsForProxy(proxyId: String, limit: Int = 3): List<ConnectionTracker> {
        val seen = mutableSetOf<String>()
        return connectionTrackerDAO.getRecentRoutedConnectionsForProxy(proxyId)
            .filter { seen.add(it.appName) }
            .take(limit)
    }

    suspend fun getRecentRoutedAppsWithCount(proxyId: String, limit: Int = 10): List<RecentRoutedAppRow> {
        return connectionTrackerDAO.getRecentRoutedAppsWithCount(proxyId, limit)
    }

    suspend fun getRecentConnectionsByProxyPrefix(prefix: String, limit: Int = 4): List<ConnectionTracker> {
        return connectionTrackerDAO.getRecentConnectionsByProxyPrefix(prefix, limit)
    }

    suspend fun closeConnections( connIds: List<String>, reason: String) {
        connectionTrackerDAO.closeConnections(connIds, reason)
    }

    suspend fun closeConnectionForUids( uids: List<Int>, reason: String) {
        connectionTrackerDAO.closeConnectionForUids(uids, reason)
    }

    suspend fun getActivityBuckets(
        rangeStart: Long,
        rangeEnd: Long,
        bucketMs: Long
    ): List<ActivityBucketRow> {
        return connectionTrackerDAO.getActivityBuckets(rangeStart, rangeEnd, bucketMs)
    }

    suspend fun getWindowCounts(start: Long, end: Long): WindowCountRow {
        return connectionTrackerDAO.getWindowCounts(start, end)
    }

    suspend fun getAppActivity(start: Long, end: Long, limit: Int): List<AppActivityRow> {
        return connectionTrackerDAO.getAppActivity(start, end, limit)
    }

    suspend fun getTopAppsByUsage(start: Long, end: Long, limit: Int): List<AppUsageRow> {
        return connectionTrackerDAO.getTopAppsByUsage(start, end, limit)
    }

    suspend fun getTopBlockedApps(start: Long, end: Long, limit: Int): List<AppBlockedRow> {
        return connectionTrackerDAO.getTopBlockedApps(start, end, limit)
    }

    suspend fun getConnectionsInWindowForUid(
        start: Long,
        end: Long,
        uid: Int,
        limit: Int
    ): List<ConnectionTracker> {
        return connectionTrackerDAO.getConnectionsInWindowForUid(start, end, uid, limit)
    }

    suspend fun getDomainActivityForUid(
        start: Long,
        end: Long,
        uid: Int,
        limit: Int
    ): List<DomainActivityRow> {
        return connectionTrackerDAO.getDomainActivityForUid(start, end, uid, limit)
    }

    suspend fun getRpnActivityBuckets(
        proxyIdFilter: String,
        rangeStart: Long,
        rangeEnd: Long,
        bucketMs: Long
    ): List<ActivityBucketRow> {
        return connectionTrackerDAO.getRpnActivityBuckets(
            proxyIdFilter,
            rangeStart,
            rangeEnd,
            bucketMs
        )
    }

    suspend fun getRpnWindowCounts(
        proxyIdFilter: String,
        start: Long,
        end: Long
    ): WindowCountRow {
        return connectionTrackerDAO.getRpnWindowCounts(proxyIdFilter, start, end)
    }

    suspend fun getRpnAppActivity(
        proxyIdFilter: String,
        start: Long,
        end: Long,
        limit: Int
    ): List<AppActivityRow> {
        return connectionTrackerDAO.getRpnAppActivity(proxyIdFilter, start, end, limit)
    }

    suspend fun getRpnConnectionsInWindowForUid(
        proxyIdFilter: String,
        start: Long,
        end: Long,
        uid: Int,
        limit: Int
    ): List<ConnectionTracker> {
        return connectionTrackerDAO.getRpnConnectionsInWindowForUid(
            proxyIdFilter,
            start,
            end,
            uid,
            limit
        )
    }

    suspend fun getRpnDomainActivityForUid(
        proxyIdFilter: String,
        start: Long,
        end: Long,
        uid: Int,
        limit: Int
    ): List<DomainActivityRow> {
        return connectionTrackerDAO.getRpnDomainActivityForUid(
            proxyIdFilter,
            start,
            end,
            uid,
            limit
        )
    }

    private val BLOCKED_WINDOW_MS = 5 * 60 * 1000L // 5 minutes
    fun getBlockedConnectionsCountLiveData(): LiveData<Int> {
        val since = System.currentTimeMillis() - BLOCKED_WINDOW_MS

        return connectionTrackerDAO.getBlockedConnectionsCountLiveData(since)
    }

    suspend fun getRecentlyBlockedApps(sinceTime: Long): List<BlockedAppResult> {
        return connectionTrackerDAO.getRecentlyBlockedApps(sinceTime)
    }

    suspend fun getAllRecentlyBlockedApps(sinceTime: Long): List<BlockedAppResult> {
        return connectionTrackerDAO.getAllRecentlyBlockedApps(sinceTime)
    }

    suspend fun getAllRecentlyBlockedDomains(sinceTime: Long): List<BlockedDomainResult> {
        return connectionTrackerDAO.getAllRecentlyBlockedDomains(sinceTime)
    }

    suspend fun getByConnId(cid: String): ConnectionTracker? = connectionTrackerDAO.getByConnId(cid)
}
