/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.dns

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.RethinkRemoteFileTag
import com.celzero.bravedns.database.RethinkRemoteFileTagDao
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.RethinkBlocklistManager.RethinkBlocklistType
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.flow.Flow
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

internal data class RdnsBlocklistSnapshot(
    val url: String,
    val blocklistCount: Int,
    val tags: Set<Int>,
    val currentTags: Set<Int>,
)

internal object RdnsAdvancedBlocklistStore : KoinComponent {

    private val dao by inject<RethinkRemoteFileTagDao>()
    private val appConfig by inject<AppConfig>()
    private val persistentState by inject<PersistentState>()

    suspend fun subgroups(): List<String> {
        return dao.getAllTags()
            .map { it.subg }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
    }

    fun page(
        query: String,
        selectedOnly: Boolean,
        subgroups: Set<String>,
    ): Flow<PagingData<RethinkRemoteFileTag>> {
        val selected = if (selectedOnly) setOf(1) else setOf(0, 1)
        val queryPattern = "%$query%"
        return Pager(
            config = PagingConfig(pageSize = 50, enablePlaceholders = false),
        ) {
            when {
                subgroups.isNotEmpty() ->
                    dao.getRemoteFileTagsSubg(queryPattern, selected, subgroups)
                query.isNotBlank() || selectedOnly ->
                    dao.getRemoteFileTagsWithFilter(queryPattern, selected)
                else -> dao.getRemoteFileTags()
            }
        }.flow
    }

    suspend fun initialSnapshot(): RdnsBlocklistSnapshot? {
        val endpoint = appConfig.getRethinkPlusEndpoint() ?: return null
        val resolvedCurrent = RdnsPlusBlocklistStore.initialTags()
        if (resolvedCurrent != null) {
            val stamp = Utilities.getRemoteBlocklistStamp(endpoint.url)
            val restoredTags = if (stamp.isBlank()) {
                emptySet()
            } else {
                RethinkBlocklistManager.getTagsFromStamp(stamp, RethinkBlocklistType.REMOTE)
                    .ifEmpty { resolvedCurrent }
            }
            return RdnsBlocklistSnapshot(
                url = endpoint.url,
                blocklistCount = endpoint.blocklistCount,
                tags = restoredTags,
                currentTags = resolvedCurrent,
            )
        }
        // When the VPN tunnel is stopped, Go RDNS cannot decode a non-empty stamp.
        // Fall back to the Room-persisted tag selection for read/edit display without
        // overwriting endpoint.url; revert still restores snapshot.url verbatim.
        val dbTags = selectedTags()
        return RdnsBlocklistSnapshot(
            url = endpoint.url,
            blocklistCount = endpoint.blocklistCount,
            tags = dbTags,
            currentTags = dbTags,
        )
    }

    suspend fun setTag(value: Int, on: Boolean) {
        RethinkBlocklistManager.updateFiletagsRemote(setOf(value), if (on) 1 else 0)
    }

    suspend fun selectedTags(): Set<Int> {
        return RethinkBlocklistManager.getSelectedFileTagsRemote().toSet()
    }

    suspend fun replaceTags(tags: Set<Int>) {
        RdnsPlusBlocklistStore.restoreTags(tags)
    }

    suspend fun apply(tags: Set<Int>): Boolean {
        return RdnsPlusBlocklistStore.apply(tags, activateEndpoint = true)
    }

    suspend fun revert(snapshot: RdnsBlocklistSnapshot) {
        replaceTags(snapshot.tags)
        appConfig.updateRethinkEndpoint(
            Constants.RETHINK_DNS_PLUS,
            snapshot.url,
            snapshot.blocklistCount,
        )
        if (appConfig.isRethinkDnsPlusConnected()) {
            appConfig.enableRethinkDnsPlus()
        }
    }

    var applyPending: Boolean
        get() = persistentState.rdnsPlusApplyPending
        set(value) {
            persistentState.rdnsPlusApplyPending = value
        }
}
