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
package com.celzero.bravedns.tv.ui.dns

import android.content.Context
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.RemoteBlocklistPacksMap
import com.celzero.bravedns.database.RemoteBlocklistPacksMapDao
import com.celzero.bravedns.database.RethinkRemoteFileTagDao
import com.celzero.bravedns.download.AppDownloadManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.RethinkBlocklistManager.RethinkBlocklistType
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Data access for the TV RDNS Plus blocklist screen: pack reads,
 * selection toggles and the live stamp apply. Mirrors the phone's
 * RethinkBlocklistFragment + RethinkBlocklistViewModel flow minus the
 * Apply/Cancel step — every selection change is applied directly.
 */
internal object RdnsPlusBlocklistStore : KoinComponent {

    @OptIn(ExperimentalCoroutinesApi::class)
    internal val serialDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val appConfig by inject<AppConfig>()
    private val persistentState by inject<PersistentState>()
    private val appDownloadManager by inject<AppDownloadManager>()
    private val remoteBlocklistPacksMapDao by inject<RemoteBlocklistPacksMapDao>()
    private val remoteFileTagDao by inject<RethinkRemoteFileTagDao>()
    private val applicationContext by inject<Context>()

    fun hasBlocklists(): Boolean {
        return Utilities.hasRemoteBlocklists(applicationContext, persistentState.remoteBlocklistTimestamp)
    }

    fun isDownloadActive(): Boolean {
        return appDownloadManager.isDownloadWorkActive(RethinkBlocklistManager.DownloadType.REMOTE)
    }

    suspend fun startDownload(): Boolean {
        return appDownloadManager.downloadRemoteBlocklist(
            persistentState.remoteBlocklistTimestamp,
            isRedownload = true
        )
    }

    fun cancelDownload() {
        appDownloadManager.cancelDownload(RethinkBlocklistManager.DownloadType.REMOTE)
    }

    suspend fun packs(): List<RemoteBlocklistPacksMap> {
        return remoteBlocklistPacksMapDao.getTagsList()
    }

    // Pending edits are authoritative; otherwise the endpoint is authoritative.
    // Never interpret an undecodable nonempty stamp as an empty selection.
    suspend fun initialTags(): Set<Int>? {
        val dbTags = RethinkBlocklistManager.getSelectedFileTagsRemote().toSet()
        if (persistentState.rdnsPlusApplyPending) {
            return resolveRdnsInitialTags(dbTags, null, true, emptySet())
        }
        val endpoint = appConfig.getRethinkPlusEndpoint() ?: return null
        val stamp = Utilities.getRemoteBlocklistStamp(endpoint.url)
        val decoded = if (stamp.isEmpty()) emptySet() else {
            RethinkBlocklistManager.getTagsFromStamp(stamp, RethinkBlocklistType.REMOTE)
                .ifEmpty { null }
        }
        val available = remoteFileTagDao.getAllTags().map { it.value }.toSet()
        val tags = resolveRdnsInitialTags(dbTags, decoded, false, available) ?: return null
        if (dbTags != tags) restoreTags(tags)
        return tags
    }

    internal fun resolveRdnsInitialTags(
        stored: Set<Int>,
        endpoint: Set<Int>?,
        pending: Boolean,
        available: Set<Int>,
    ): Set<Int>? {
        if (pending) return stored
        return endpoint?.takeIf { available.containsAll(it) }
    }

    // Persists the pack's tags, then returns the re-read selection set
    // (DB is the source of truth after the first toggle, same as phone).
    suspend fun ensureRethinkPlusActive() {
        if (!appConfig.isRethinkDnsPlusConnected()) {
            appConfig.enableRethinkDnsPlus()
        }
    }

    suspend fun toggle(tagIds: List<Int>, selected: Boolean): Set<Int> {
        RethinkBlocklistManager.updateFiletagsRemote(tagIds.toSet(), if (selected) 1 else 0)
        return RethinkBlocklistManager.getSelectedFileTagsRemote().toSet()
    }

    // Recomputes the stamp from the selection and writes it onto the
    // RDNS Plus endpoint, activating it as the connected resolver.
    // Returns false when the stamp cannot be encoded (RDNS/Go resolver
    // unavailable, e.g. VPN stopped); the selection stays persisted and a
    // later apply succeeds. An empty selection yields the bare base URL.
    suspend fun apply(tags: Set<Int>, activateEndpoint: Boolean = true): Boolean {
        if (activateEndpoint || appConfig.isRethinkDnsPlusConnected()) {
            ensureRethinkPlusActive()
        }
        val endpoint = appConfig.getRethinkPlusEndpoint() ?: return false
        val stamp = RethinkBlocklistManager.getStamp(tags, RethinkBlocklistType.REMOTE)
        if (stamp.isEmpty() && tags.isNotEmpty()) return false

        val baseUrl = if (endpoint.url.contains(Constants.MAX_ENDPOINT)) {
            Constants.RETHINK_BASE_URL_MAX
        } else {
            Constants.RETHINK_BASE_URL_SKY
        }
        val count = if (stamp.isEmpty()) {
            0
        } else {
            RethinkBlocklistManager.getTagsFromStamp(stamp, RethinkBlocklistType.REMOTE)
                .size
                .takeIf { it > 0 } ?: tags.size
        }
        appConfig.updateRethinkEndpoint(Constants.RETHINK_DNS_PLUS, baseUrl + stamp, count)
        if (activateEndpoint || appConfig.isRethinkDnsPlusConnected()) {
            appConfig.enableRethinkDnsPlus()
        }
        return true
    }

    // -- D5: blocklist update check / update / re-download --

    fun versionLabel(): String? {
        val ts = persistentState.remoteBlocklistTimestamp
        return if (ts == Constants.INIT_TIME_MS) {
            null
        } else {
            Utilities.convertLongToTime(ts, Constants.TIME_FORMAT_2)
        }
    }

    fun updateAvailable(): Boolean {
        val newest = persistentState.newestRemoteBlocklistTimestamp
        return newest != Constants.INIT_TIME_MS &&
            newest > persistentState.remoteBlocklistTimestamp
    }

    suspend fun checkUpdate() {
        appDownloadManager.isDownloadRequired(RethinkBlocklistManager.DownloadType.REMOTE)
    }

    suspend fun download(update: Boolean): Boolean {
        return appDownloadManager.downloadRemoteBlocklist(
            persistentState.remoteBlocklistTimestamp,
            isRedownload = !update,
        )
    }

    // -- D8/D9: advanced per-blocklist helpers --

    suspend fun setTag(value: Int, on: Boolean) {
        ensureRethinkPlusActive()
        RethinkBlocklistManager.updateFiletagsRemote(setOf(value), if (on) 1 else 0)
    }

    suspend fun selectedTags(): Set<Int> = RethinkBlocklistManager.getSelectedFileTagsRemote().toSet()

    suspend fun clearSelection() {
        RethinkBlocklistManager.clearTagsSelectionRemote()
    }

    suspend fun restoreTags(tags: Set<Int>) {
        RethinkBlocklistManager.clearTagsSelectionRemote()
        RethinkBlocklistManager.updateFiletagsRemote(tags, 1)
    }
}
