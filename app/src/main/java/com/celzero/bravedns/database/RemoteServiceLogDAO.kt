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
package com.celzero.bravedns.database

import androidx.lifecycle.LiveData
import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

private const val SEARCH_CLAUSE =
    "(clientIp like :query or targetHost like :query or connId like :query or proxyId like :query or serviceId like :query or serviceType like :query or message like :query or network like :query)"

private const val SERVICE_MATCH_CLAUSE =
    "(lower(serviceType) like :servicePattern or lower(serviceId) like :servicePattern)"

@Dao
interface RemoteServiceLogDAO {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(log: RemoteServiceLog): Long

    @Query(
        "update RemoteServiceLog set " +
            "serviceId = case when :serviceId != '' then :serviceId else serviceId end, " +
            "serviceType = case when :serviceType != '' then :serviceType else serviceType end, " +
            "proxyId = case when :proxyId != '' then :proxyId else proxyId end, " +
            "downloadBytes = :downloadBytes, " +
            "uploadBytes = :uploadBytes, " +
            "durationMs = :durationMs, " +
            "message = :message, " +
            "isCompleted = 1 " +
            "where id = (" +
            "select id from RemoteServiceLog " +
            "where connId = :connId and isCompleted = 0 " +
            "order by id desc " +
            "limit 1)"
    )
    fun updateSummary(
        connId: String,
        serviceId: String,
        serviceType: String,
        proxyId: String,
        downloadBytes: Long,
        uploadBytes: Long,
        durationMs: Long,
        message: String,
    ): Int

    @Query("update RemoteServiceLog set isCompleted = 1, message = :message where isCompleted = 0")
    fun markOrphanedActiveClosed(message: String): Int

    @Query(
        "select * from RemoteServiceLog " +
            "where (:onlyActive = 0 or isCompleted = 0) " +
            "and (:servicePattern = '' or $SERVICE_MATCH_CLAUSE) " +
            "and (:query = '' or $SEARCH_CLAUSE) " +
            "order by id desc"
    )
    fun getLogs(
        onlyActive: Int,
        servicePattern: String,
        query: String,
    ): PagingSource<Int, RemoteServiceLog>

    @Query("select * from RemoteServiceLog where connId = :connId order by id desc limit 1")
    fun getByConnId(connId: String): RemoteServiceLog?

    @Query("select count(id) from RemoteServiceLog")
    fun logsCount(): LiveData<Long>

    @Query("select count(id) from RemoteServiceLog where isCompleted = 0")
    fun activeCount(): LiveData<Int>

    @Query("delete from RemoteServiceLog")
    fun clearAllData()

    @Query("delete from RemoteServiceLog where timeStamp < :date and isCompleted = 1")
    fun purgeLogsByDate(date: Long)
}
