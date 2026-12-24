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
import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.celzero.bravedns.data.AppConnection
import com.celzero.bravedns.data.DataUsage
import com.celzero.bravedns.util.Constants.Companion.MAX_LOGS

@Dao
interface RethinkLogDao {

    @Update fun update(log: RethinkLog)

    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insert(log: RethinkLog)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertBatch(logs: List<RethinkLog>)

    // bucket aggregation for the activity wall (LogActivityAggregator);
    // bucketIndex = (timeStamp - rangeStart) / bucketMs, grouped per blocked
    // classification. Pass bucketMs=600000 (10 min) for the trailing-24h
    // ten-minute wall slots.
    @Query(
        "select cast((timeStamp - :rangeStart)/:bucketMs as integer) as bucketIndex, isBlocked as blocked, count(id) as total from RethinkLog where timeStamp >= :rangeStart and timeStamp < :rangeEnd group by bucketIndex, blocked"
    )
    suspend fun getActivityBuckets(
        rangeStart: Long,
        rangeEnd: Long,
        bucketMs: Long
    ): List<ActivityBucketRow>

    @Query(
        "select cast((timeStamp - :rangeStart)/:bucketMs as integer) as bucketIndex, isBlocked as blocked, count(id) as total from RethinkLog where timeStamp >= :rangeStart and timeStamp < :rangeEnd and proxyDetails like :proxyIdFilter group by bucketIndex, blocked"
    )
    suspend fun getRpnActivityBuckets(
        proxyIdFilter: String,
        rangeStart: Long,
        rangeEnd: Long,
        bucketMs: Long
    ): List<ActivityBucketRow>

    @Query(
        "select coalesce(sum(case when isBlocked then 1 else 0 end), 0) as blocked, count(*) as total from RethinkLog where timeStamp >= :start and timeStamp < :end"
    )
    suspend fun getWindowCounts(start: Long, end: Long): WindowCountRow

    @Query(
        "select * from RethinkLog where timeStamp >= :start and timeStamp < :end order by id desc limit :limit"
    )
    suspend fun getRethinkLogsInWindow(start: Long, end: Long, limit: Int): List<RethinkLog>

    @Query(
        "select uid as uid, appName as appName, count(id) as total, sum(case when isBlocked then 1 else 0 end) as blocked from RethinkLog where timeStamp >= :start and timeStamp < :end group by uid, appName order by total desc limit :limit"
    )
    suspend fun getAppActivity(start: Long, end: Long, limit: Int): List<AppActivityRow>

    @Query(
        "select * from RethinkLog where timeStamp >= :start and timeStamp < :end and uid = :uid order by id desc limit :limit"
    )
    suspend fun getRethinkLogsInWindowForUid(
        start: Long,
        end: Long,
        uid: Int,
        limit: Int
    ): List<RethinkLog>

    @Query(
        "select coalesce(nullif(dnsQuery, ''), ipAddress) as label, count(id) as total, sum(case when isBlocked then 1 else 0 end) as blocked, max(timeStamp) as lastSeen, substr(max(printf('%016d', timeStamp) || flag), 17) as flag from RethinkLog where timeStamp >= :start and timeStamp < :end and uid = :uid group by label order by total desc limit :limit"
    )
    suspend fun getDomainActivityForUid(
        start: Long,
        end: Long,
        uid: Int,
        limit: Int
    ): List<DomainActivityRow>

    @Query(
        "update RethinkLog set proxyDetails = :pid, rpid = :rpid, downloadBytes = :downloadBytes, uploadBytes = :uploadBytes, duration = :duration, synack = :synack, message = :message where connId = :connId"
    )
    fun updateSummary(
        connId: String,
        pid: String,
        rpid: String,
        downloadBytes: Long,
        uploadBytes: Long,
        duration: Int,
        synack: Long,
        message: String
    )

    @Delete fun delete(log: RethinkLog)

    // replace order by timeStamp desc with order by id desc, as order by timeStamp desc is building
    // the query with temporary index on the table. This is causing the query to be slow.
    // ref: https://stackoverflow.com/a/50776662 (auto covering index)
    // explain QUERY plan SELECT * from RethinkLog ORDER by timeStamp desc
    // add LIMIT 35000 (Constants.MAX_LOGS) to the query to avoid the query to be slow
    @Query("select * from RethinkLog order by id desc LIMIT $MAX_LOGS")
    fun getRethinkLogByName(): PagingSource<Int, RethinkLog>

    @Query(
        "select * from RethinkLog where (appName like :query or ipAddress like :query or dnsQuery like :query or flag like :query) order by id desc LIMIT $MAX_LOGS"
    )
    fun getRethinkLogByName(query: String): PagingSource<Int, RethinkLog>

    @Query("select * from RethinkLog where isBlocked = 1 order by id desc LIMIT $MAX_LOGS")
    fun getBlockedConnections(): PagingSource<Int, RethinkLog>

    @Query(
        "select * from RethinkLog where  (appName like :query or ipAddress like :query or dnsQuery like :query or flag like :query) and isBlocked = 1 order by id desc LIMIT $MAX_LOGS"
    )
    fun getBlockedConnections(query: String): PagingSource<Int, RethinkLog>

    @Query(
        "select uid as uid, ipAddress as ipAddress, port as port, count(ipAddress) as count, flag, 0 as blocked, GROUP_CONCAT(DISTINCT dnsQuery) as appOrDnsName, SUM(downloadBytes) as downloadBytes, SUM(uploadBytes) as uploadBytes, SUM(downloadBytes + uploadBytes) as totalBytes from RethinkLog where uid = :uid group by ipAddress order by count desc"
    )
    fun getLogsForApp(uid: Int): PagingSource<Int, AppConnection>

    @Query(
        "select uid as uid, ipAddress as ipAddress, port as port, count(ipAddress) as count, flag, 0 as blocked, GROUP_CONCAT(DISTINCT dnsQuery) as appOrDnsName, SUM(downloadBytes) as downloadBytes, SUM(uploadBytes) as uploadBytes, SUM(downloadBytes + uploadBytes) as totalBytes from RethinkLog where uid = :uid and ipAddress like :ipAddress group by ipAddress order by count desc"
    )
    fun getLogsForAppFiltered(uid: Int, ipAddress: String): PagingSource<Int, AppConnection>

    @Query("select * from RethinkLog where isBlocked = 1 order by id desc LIMIT $MAX_LOGS")
    fun getBlockedConnectionsFiltered(): PagingSource<Int, RethinkLog>

    @Query(
        "select * from RethinkLog where isBlocked = 1 and (appName like :query or ipAddress like :query or dnsQuery like :query or flag like :query) order by id desc LIMIT $MAX_LOGS"
    )
    fun getBlockedConnectionsFiltered(query: String): PagingSource<Int, RethinkLog>

    @Query("delete from RethinkLog") fun clearAllData()

    @Query("delete from RethinkLog where uid = :uid") fun clearLogsByUid(uid: Int)

    @Query("delete from RethinkLog where blockedByRule = :rule") fun clearLogsByRule(rule: String)

    @Query("DELETE FROM RethinkLog WHERE  timeStamp < :date") fun purgeLogsByDate(date: Long)

    @Query(
        "select * from RethinkLog where isBlocked = 0 and  (appName like :query or ipAddress like :query or dnsQuery like :query or flag like :query) order by id desc LIMIT $MAX_LOGS"
    )
    fun getAllowedConnections(query: String): PagingSource<Int, RethinkLog>

    @Query("select * from RethinkLog where isBlocked = 0 order by id desc LIMIT $MAX_LOGS")
    fun getAllowedConnections(): PagingSource<Int, RethinkLog>

    @Query("select count(id) from RethinkLog") fun logsCount(): LiveData<Long>

    @Query("select timeStamp from RethinkLog where id = (select min(id) from RethinkLog)")
    fun getLeastLoggedTime(): Long

    @Query(
        "SELECT uid, SUM(uploadBytes) AS uploadBytes, SUM(downloadBytes) AS downloadBytes FROM RethinkLog where timeStamp >= :fromTime and timeStamp <= :toTime"
    )
    fun getDataUsage(fromTime: Long, toTime: Long): DataUsage?

    @Query(
        "SELECT uid, '' as ipAddress, port, COUNT(dnsQuery) as count, flag as flag, 0 as blocked, dnsQuery as appOrDnsName, SUM(downloadBytes) as downloadBytes, SUM(uploadBytes) as uploadBytes, SUM(downloadBytes + uploadBytes) as totalBytes FROM RethinkLog WHERE timeStamp > :to and dnsQuery != '' GROUP BY dnsQuery ORDER BY count DESC LIMIT 3"
    )
    fun getDomainLogsLimited(to: Long): PagingSource<Int, AppConnection>

    @Query(
        "SELECT uid, '' as ipAddress, port, COUNT(dnsQuery) as count, flag as flag, 1 as blocked, dnsQuery as appOrDnsName, SUM(downloadBytes) as downloadBytes, SUM(uploadBytes) as uploadBytes, SUM(downloadBytes + uploadBytes) as totalBytes FROM RethinkLog WHERE timeStamp > :to and dnsQuery != '' and isBlocked = 1 GROUP BY dnsQuery ORDER BY count DESC LIMIT 3"
    )
    fun getBlockedDomainLogsLimited(to: Long): PagingSource<Int, AppConnection>

    @Query(
        "SELECT uid, ipAddress, port, COUNT(ipAddress) as count, flag as flag, 0 as blocked, '' as appOrDnsName, SUM(downloadBytes) as downloadBytes, SUM(uploadBytes) as uploadBytes, SUM(downloadBytes + uploadBytes) as totalBytes FROM RethinkLog WHERE timeStamp > :to GROUP BY uid, ipAddress, port ORDER BY count DESC LIMIT 3"
    )
    fun getIpLogsLimited(to: Long): PagingSource<Int, AppConnection>

    @Query(
        "SELECT uid, ipAddress, port, COUNT(ipAddress) as count, flag as flag, 1 as blocked, '' as appOrDnsName, SUM(downloadBytes) as downloadBytes, SUM(uploadBytes) as uploadBytes, SUM(downloadBytes + uploadBytes) as totalBytes FROM RethinkLog WHERE timeStamp > :to and isBlocked = 1 GROUP BY uid, ipAddress, port ORDER BY count DESC LIMIT 3"
    )
    fun getBlockedIpLogsLimited(to: Long): PagingSource<Int, AppConnection>

    @Query(
        "SELECT uid, ipAddress, port, COUNT(ipAddress) as count, flag as flag, 0 as blocked, GROUP_CONCAT(DISTINCT dnsQuery) as appOrDnsName, SUM(downloadBytes) as downloadBytes, SUM(uploadBytes) as uploadBytes, SUM(downloadBytes + uploadBytes) as totalBytes FROM RethinkLog WHERE timeStamp > :to GROUP BY uid, ipAddress, port ORDER BY count DESC"
    )
    fun getIpLogs(to: Long): PagingSource<Int, AppConnection>

    @Query(
        "SELECT 0 as uid, '' as ipAddress, 0 as port, COUNT(id) as count, flag as flag, 0 as blocked, '' as appOrDnsName, 0 as downloadBytes, 0 as uploadBytes, 0 as totalBytes FROM RethinkLog WHERE timeStamp > :to AND LENGTH(flag) = 2 AND unicode(flag) BETWEEN 127462 AND 127487 AND flag != '🇿🇿' GROUP BY flag ORDER BY count DESC LIMIT 3"
    )
    fun getCountryLogsLimited(to: Long): PagingSource<Int, AppConnection>

    @Query(
        "SELECT 0 as uid, '' as ipAddress, 0 as port, COUNT(id) as count, flag as flag, 0 as blocked, '' as appOrDnsName, 0 as downloadBytes, 0 as uploadBytes, 0 as totalBytes FROM RethinkLog WHERE timeStamp > :to AND LENGTH(flag) = 2 AND unicode(flag) BETWEEN 127462 AND 127487 AND flag != '🇿🇿' GROUP BY flag ORDER BY count DESC"
    )
    fun getAllCountryLogs(to: Long): PagingSource<Int, AppConnection>

    @Query(
        "SELECT uid, ipAddress, port, COUNT(ipAddress) as count, flag as flag, MAX(isBlocked) as blocked, GROUP_CONCAT(DISTINCT dnsQuery) as appOrDnsName, SUM(downloadBytes) as downloadBytes, SUM(uploadBytes) as uploadBytes, SUM(downloadBytes + uploadBytes) as totalBytes FROM RethinkLog WHERE timeStamp > :to and ipAddress like :query and (:isBlocked IS NULL OR isBlocked = :isBlocked) GROUP BY  uid, ipAddress, port ORDER BY count DESC"
    )
    fun getIpLogsFiltered(
        to: Long,
        query: String,
        isBlocked: Boolean?
    ): PagingSource<Int, AppConnection>

    @Query(
        "SELECT uid, GROUP_CONCAT(DISTINCT ipAddress) as ipAddress, port, COUNT(dnsQuery) as count, flag as flag, 0 as blocked, dnsQuery as appOrDnsName, SUM(downloadBytes) as downloadBytes, SUM(uploadBytes) as uploadBytes, SUM(downloadBytes + uploadBytes) as totalBytes FROM RethinkLog WHERE timeStamp > :to and dnsQuery != '' GROUP BY dnsQuery ORDER BY count DESC"
    )
    fun getDomainLogs(to: Long): PagingSource<Int, AppConnection>


    @Query(
        "SELECT uid, GROUP_CONCAT(DISTINCT ipAddress) as ipAddress, port, COUNT(dnsQuery) as count, flag as flag, MAX(isBlocked) as blocked, dnsQuery as appOrDnsName, SUM(downloadBytes) as downloadBytes, SUM(uploadBytes) as uploadBytes, SUM(downloadBytes + uploadBytes) as totalBytes FROM RethinkLog WHERE timeStamp > :to and dnsQuery != '' and dnsQuery like :query and (:isBlocked IS NULL OR isBlocked = :isBlocked) GROUP BY dnsQuery ORDER BY count DESC"
    )
    fun getDomainLogsFiltered(
        to: Long,
        query: String,
        isBlocked: Boolean?
    ): PagingSource<Int, AppConnection>

    @Query("select * from RethinkLog where connId = :cid order by id desc limit 1")
    suspend fun getByConnId(cid: String): RethinkLog?
}
