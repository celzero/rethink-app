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
import java.util.Locale

class RemoteServiceLogRepository(private val dao: RemoteServiceLogDAO) {

    fun insert(log: RemoteServiceLog): Long = dao.insert(log)

    fun updateSummary(
        connId: String,
        serviceId: String,
        serviceType: String,
        proxyId: String,
        downloadBytes: Long,
        uploadBytes: Long,
        durationMs: Long,
        message: String,
    ): Int {
        return dao.updateSummary(
            connId = connId,
            serviceId = serviceId,
            serviceType = serviceType,
            proxyId = proxyId,
            downloadBytes = downloadBytes,
            uploadBytes = uploadBytes,
            durationMs = durationMs,
            message = message,
        )
    }

    fun markOrphanedActiveClosed(message: String): Int =
        dao.markOrphanedActiveClosed(message)

    fun getByConnId(connId: String): RemoteServiceLog? = dao.getByConnId(connId)

    fun getLogs(
        query: String = "",
        onlyActive: Boolean = false,
        servicePattern: String = "",
    ): PagingSource<Int, RemoteServiceLog> {
        val normalizedQuery = query.trim().let { if (it.isEmpty()) "" else "%$it%" }
        return dao.getLogs(
            onlyActive = if (onlyActive) 1 else 0,
            servicePattern = servicePattern.lowercase(Locale.ROOT),
            query = normalizedQuery,
        )
    }

    fun logsCount(): LiveData<Long> = dao.logsCount()

    fun activeCount(): LiveData<Int> = dao.activeCount()

    fun clearAllData() = dao.clearAllData()

    fun purgeLogsByDate(date: Long) = dao.purgeLogsByDate(date)
}
