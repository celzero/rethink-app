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
package com.celzero.bravedns.viewmodel

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asLiveData
import androidx.lifecycle.switchMap
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.celzero.bravedns.database.RemoteServiceLog
import com.celzero.bravedns.database.RemoteServiceLogRepository
import com.celzero.bravedns.util.Constants.Companion.LIVEDATA_PAGE_SIZE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class RemoteServiceLogsViewModel(
    private val repository: RemoteServiceLogRepository,
) : ViewModel() {

    enum class Filter(val onlyActive: Boolean = false, val servicePattern: String = "") {
        ALL,
        CONNECTED(onlyActive = true),
        SOCKS5(servicePattern = "%socks%"),
        HTTP(servicePattern = "%http%"),
    }

    private data class QueryState(
        val query: String = "",
        val filter: Filter = Filter.ALL,
    )

    private val queryState = MutableLiveData(QueryState())

    val activeCount: LiveData<Int> = repository.activeCount()
    val totalCount: LiveData<Long> = repository.logsCount()

    val logs: LiveData<PagingData<RemoteServiceLog>> = queryState.switchMap { (query, filter) ->
        Pager(
            PagingConfig(
                pageSize = LIVEDATA_PAGE_SIZE,
                enablePlaceholders = false,
            ),
        ) {
            repository.getLogs(
                query = query,
                onlyActive = filter.onlyActive,
                servicePattern = filter.servicePattern,
            )
        }.flow.cachedIn(viewModelScope).asLiveData()
    }

    fun setSearchQuery(query: String) {
        val current = queryState.value ?: QueryState()
        if (current.query == query) return
        queryState.value = current.copy(query = query)
    }

    fun setFilter(filter: Filter) {
        val current = queryState.value ?: QueryState()
        if (current.filter == filter) return
        queryState.value = current.copy(filter = filter)
    }

    fun clearLogs() {
        viewModelScope.launch(Dispatchers.IO) {
            repository.clearAllData()
        }
    }
}
