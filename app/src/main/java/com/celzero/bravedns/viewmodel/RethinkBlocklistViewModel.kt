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
import androidx.lifecycle.viewModelScope
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.RethinkBlocklistManager.RethinkBlocklistType.LOCAL
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.regex.Pattern

class RethinkBlocklistViewModel(
    private val persistentState: PersistentState,
    private val appConfig: AppConfig
) : ViewModel() {

    enum class BlocklistSelectionFilter(val id: Int) {
        ALL(0),
        SELECTED(1)
    }

    class Filters {
        var query: String = "%%"
        var filterSelected: BlocklistSelectionFilter = BlocklistSelectionFilter.ALL
        var subGroups: MutableSet<String> = mutableSetOf()
    }

    private var type: RethinkBlocklistManager.RethinkBlocklistType =
        RethinkBlocklistManager.RethinkBlocklistType.REMOTE
    private var remoteName: String = ""
    private var remoteUrl: String = ""

    val filters = MutableLiveData<Filters>()

    private val _selectedFileTags = MutableLiveData<Set<Int>>()
    val selectedFileTags: LiveData<Set<Int>> get() = _selectedFileTags

    // read from the main thread (isStampChanged) and written from IO
    // (updateSelectedFileTags/applyStamp), so publish writes safely
    @Volatile
    var modifiedStamp: String = ""
        private set

    // base64 stamp: appears as a URL path segment, e.g. https://max.rethinkdns.com/1:IAAgAA==
    // anchored with / before and end-of-string/. / ? / # after so it can't match mid-path
    private val base64StampRegex =
        Pattern.compile("/1:([A-Za-z0-9+/=]+)(?:[.?#]|$)")

    // base32 stamp: appears as a subdomain prefix, e.g. //1-acaabaa.max.rethinkdns.com
    // or 1-acaabaa.max.rethinkdns.com (bare); an optional subdomain (max/sky) sits
    // between the stamp and .rethinkdns.com
    private val base32StampRegex =
        Pattern.compile("(?:^|//)1-([a-z2-7]+)(?:\\.[^/]+)?\\.rethinkdns\\.com")

    private var isConfigured = false

    // confined dispatcher: stampJob is only ever read/written here, so the
    // cancel-then-launch pair stays atomic across callers
    private val stampJobSerializer = Dispatchers.Default.limitedParallelism(1)
    private var stampJob: Job? = null
    private var initJob: Job? = null

    // Initial local DB tag selection captured when configure() starts, so Cancel can
    // restore persisted adapter edits even if local RDNS becomes unavailable.
    @Volatile
    private var initialLocalTagsSnapshot: Set<Int>? = null

    // Initial and latest tag selections tracked independently of modifiedStamp so
    // isStampChanged() still detects unsaved edits when RDNS is unavailable.
    @Volatile
    private var initialSelectedTagsSnapshot: Set<Int>? = null

    @Volatile
    private var currentSelectedTags: Set<Int>? = null

    private suspend fun isLocalRdnsUnavailable(): Boolean =
        type.isLocal() && VpnController.getRDNS(LOCAL) == null

    // Allow RDNS-free Apply only for initial empty-stamp local setup while disabled, so a
    // disabled configuration carrying a previous non-empty stamp cannot overwrite edited tags.
    private fun isEmptyLocalSetupWhileDisabled(): Boolean =
        type.isLocal() &&
            !persistentState.blocklistEnabled &&
            persistentState.localBlocklistStamp.isEmpty() &&
            modifiedStamp.isEmpty()

    fun reconfigure(type: RethinkBlocklistManager.RethinkBlocklistType, name: String, url: String) {
        stampJob?.cancel()
        initJob?.cancel()
        isConfigured = false
        configure(type, name, url)
    }

    fun configure(type: RethinkBlocklistManager.RethinkBlocklistType, name: String, url: String) {
        // The ViewModel survives configuration changes (rotation, view recreation),
        // while onCreateView() re-invokes configure(). Re-running initialization here
        // would overwrite the in-progress modifiedStamp and selectedFileTags with the
        // persisted state. Guard so it runs only once per ViewModel instance.
        if (isConfigured) {
            Logger.d(LOG_TAG_UI, "configure already initialized; skipping re-init for ${type.name}")
            return
        }
        isConfigured = true
        this.type = type
        this.remoteName = name
        this.remoteUrl = url
        this.modifiedStamp = getInitialStamp()
        this.initialLocalTagsSnapshot = null
        this.initialSelectedTagsSnapshot = null
        this.currentSelectedTags = null
        initJob?.cancel()
        initJob = viewModelScope.launch(Dispatchers.IO) {
            if (isLocalRdnsUnavailable()) {
                // Stasis mode: RDNS is absent (missing local blocklist files), so do not
                // decode the stamp (which would return empty and clobber modifiedStamp).
                // Populate UI selections directly from the backing DB instead.
                val dbTags = RethinkBlocklistManager.getSelectedFileTagsLocal().toSet()
                ensureActive()
                initialLocalTagsSnapshot = dbTags
                initialSelectedTagsSnapshot = dbTags
                currentSelectedTags = dbTags
                _selectedFileTags.postValue(dbTags)
                Logger.i(
                    LOG_TAG_UI,
                    "configure: local RDNS unavailable; loaded ${dbTags.size} DB tags without clobbering stamp"
                )
                return@launch
            }
            if (type.isLocal()) {
                val dbTags = RethinkBlocklistManager.getSelectedFileTagsLocal().toSet()
                ensureActive()
                initialLocalTagsSnapshot = dbTags
            }
            val decoded = RethinkBlocklistManager.getTagsFromStamp(modifiedStamp, type)
            val tags = if (decoded.isEmpty() && modifiedStamp.isNotEmpty()) {
                val fallback = if (type.isLocal()) {
                    RethinkBlocklistManager.getSelectedFileTagsLocal()
                } else {
                    RethinkBlocklistManager.getSelectedFileTagsRemote()
                }
                fallback.toSet()
            } else {
                decoded
            }
            ensureActive()
            val initialTags = tags.toSet()
            initialSelectedTagsSnapshot = initialTags
            currentSelectedTags = initialTags
            updateSelectedFileTags(initialTags.toMutableSet())
        }
    }

    private fun getInitialStamp(): String {
        return if (type.isLocal()) {
            persistentState.localBlocklistStamp
        } else {
            Utilities.getRemoteBlocklistStamp(remoteUrl)
        }
    }

    fun isLocal() = type.isLocal()
    fun isRemote() = type.isRemote()
    fun getType() = type

    fun updateSelectedFileTags(tags: Set<Int>) {
        val immutableTags = tags.toSet()
        currentSelectedTags = immutableTags
        if (_selectedFileTags.value == immutableTags) return

        _selectedFileTags.postValue(immutableTags)
        viewModelScope.launch(stampJobSerializer) {
            stampJob?.cancel()
            stampJob = launch(Dispatchers.IO) {
                if (isLocalRdnsUnavailable()) {
                    if (immutableTags.isEmpty()) {
                        // Serialize commit with stampJob replacement so a cancelled job cannot clear a newer stamp.
                        withContext(stampJobSerializer) {
                            ensureActive()
                            modifiedStamp = ""
                        }
                        Logger.i(
                            LOG_TAG_UI,
                            "local RDNS unavailable with explicit empty selection; cleared modifiedStamp"
                        )
                    } else if (immutableTags == initialSelectedTagsSnapshot) {
                        val initialStamp = getInitialStamp()
                        val restored = withContext(stampJobSerializer) {
                            ensureActive()
                            if (modifiedStamp != initialStamp) {
                                modifiedStamp = initialStamp
                                true
                            } else {
                                false
                            }
                        }
                        if (restored) {
                            Logger.i(
                                LOG_TAG_UI,
                                "local RDNS unavailable with initial selection restored; restored initial modifiedStamp"
                            )
                        }
                    } else {
                        Logger.w(
                            LOG_TAG_UI,
                            "skip stamp overwrite: local RDNS unavailable for ${type.name}; keeping modifiedStamp='${modifiedStamp.take(32)}'"
                        )
                    }
                    return@launch
                }
                val recomputed = RethinkBlocklistManager.getStamp(immutableTags, type)
                // Serialize commit with stampJob replacement and stasis updates so a cancelled job cannot overwrite a newer stamp.
                withContext(stampJobSerializer) {
                    ensureActive()
                    if (recomputed.isNotEmpty()) {
                        modifiedStamp = recomputed
                    } else if (immutableTags.isNotEmpty()) {
                        // RDNS unavailable (e.g. Remote DNS configured while the VPN
                        // is stopped). Keep the previously known good stamp instead
                        // of overwriting it with "" and losing the user's selection.
                        // The authoritative selection set is `selectedFileTags`; the
                        // stamp is recomputed at Apply time (see setStamp/Apply).
                        Logger.w(
                            LOG_TAG_UI,
                            "skip stamp overwrite: ${immutableTags.size} tags selected but stamp encode failed for ${type.name}; keeping modifiedStamp='${modifiedStamp.take(32)}'"
                        )
                    } else {
                        // user genuinely cleared the selection
                        modifiedStamp = recomputed
                    }
                }
            }
        }
    }

    fun isStampChanged(): Boolean {
        if (Constants.DEFAULT_RDNS_REMOTE_DNS_NAMES.contains(remoteName)) {
            return false
        }
        val initialTags = initialSelectedTagsSnapshot
        val currentTags = currentSelectedTags ?: _selectedFileTags.value
        if (initialTags != null && currentTags != null && initialTags != currentTags) {
            return true
        }
        return getInitialStamp() != modifiedStamp
    }

    suspend fun updateFileTagsInBackingStore(selectedTags: Set<Int>) {
        withContext(Dispatchers.IO) {
            if (selectedTags.isEmpty()) {
                if (type.isLocal()) {
                    RethinkBlocklistManager.clearTagsSelectionLocal()
                } else {
                    RethinkBlocklistManager.clearTagsSelectionRemote()
                }
                return@withContext
            }

            if (type.isLocal()) {
                RethinkBlocklistManager.clearTagsSelectionLocal()
                RethinkBlocklistManager.updateFiletagsLocal(selectedTags, 1)
                val list = RethinkBlocklistManager.getSelectedFileTagsLocal().toSet()
                // guard: never replace a non-empty selection with an empty read
                // (happens when the stamp contained a phantom "0" or when RDNS was
                // unavailable while decoding). Keep the caller's selection intact.
                _selectedFileTags.postValue(if (list.isEmpty()) selectedTags else list)
            } else {
                RethinkBlocklistManager.clearTagsSelectionRemote()
                RethinkBlocklistManager.updateFiletagsRemote(selectedTags, 1)
                val list = RethinkBlocklistManager.getSelectedFileTagsRemote().toSet()
                _selectedFileTags.postValue(if (list.isEmpty()) selectedTags else list)
            }
        }
    }

    suspend fun applyStamp(): Boolean {
        return withContext(Dispatchers.IO) {
            if (isLocalRdnsUnavailable() && !isEmptyLocalSetupWhileDisabled()) {
                Logger.w(LOG_TAG_UI, "Apply: local RDNS unavailable; preserving stasis stamp and selections")
                return@withContext false
            }
            // Always recompute from the authoritative selection set so that a stale
            // non-empty `modifiedStamp` (left over after toggling tags while RDNS was
            // briefly unavailable) is never applied on retry after VPN restart.
            val tags = currentSelectedTags ?: selectedFileTags.value
            if (tags == null) {
                Logger.w(
                    LOG_TAG_UI,
                    "Apply: selectedFileTags not initialized for ${type.name}; skipping stamp overwrite"
                )
                return@withContext false
            }
            // Empty selections encode to "" without an RDNS encoder; only block
            // non-empty selections when RDNS is unavailable, except for initial
            // empty-stamp local setup while disabled so setStamp() can enable local blocklists.
            if (tags.isNotEmpty() &&
                VpnController.getRDNS(type) == null &&
                !isEmptyLocalSetupWhileDisabled()
            ) {
                Logger.w(
                    LOG_TAG_UI,
                    "Apply: RDNS unavailable for ${type.name}; preserving stamp and selections"
                )
                return@withContext false
            }
            val recomputed = RethinkBlocklistManager.getStamp(tags, type)
            val stampToApply = if (recomputed.isNotEmpty() || tags.isEmpty()) {
                modifiedStamp = recomputed
                recomputed
            } else if (isEmptyLocalSetupWhileDisabled() && VpnController.getRDNS(LOCAL) == null) {
                Logger.w(
                    LOG_TAG_UI,
                    "Apply: empty-stamp local setup without RDNS for ${tags.size} selected tags; deferring stamp encode"
                )
                ""
            } else {
                Logger.w(
                    LOG_TAG_UI,
                    "Apply: cannot encode ${tags.size} selected tags for ${type.name}; preserving persisted stamp"
                )
                return@withContext false
            }

            setStamp(stampToApply)
            true
        }
    }

    private suspend fun setStamp(stamp: String) {
        withContext(Dispatchers.IO) {
            val isEmptyLocalWithoutRdns =
                isEmptyLocalSetupWhileDisabled() &&
                    VpnController.getRDNS(LOCAL) == null &&
                    stamp.isEmpty()
            val blocklistCount =
                if (isEmptyLocalWithoutRdns) {
                    (currentSelectedTags ?: selectedFileTags.value)?.size ?: 0
                } else {
                    RethinkBlocklistManager.getTagsFromStamp(stamp, type).size
                }
            if (type.isLocal()) {
                persistentState.localBlocklistStamp = stamp
                persistentState.numberOfLocalBlocklists = blocklistCount
                persistentState.blocklistEnabled = true
            } else {
                appConfig.updateRethinkEndpoint(
                    Constants.RETHINK_DNS_PLUS,
                    getRemoteUrlWithStamp(stamp),
                    blocklistCount
                )
                appConfig.enableRethinkDnsPlus()
            }
        }
    }

    private fun getRemoteUrlWithStamp(stamp: String): String {
        return if (remoteUrl.contains(Constants.MAX_ENDPOINT)) {
            Constants.RETHINK_BASE_URL_MAX + stamp
        } else {
            Constants.RETHINK_BASE_URL_SKY + stamp
        }
    }

    suspend fun revertStamp() {
        withContext(Dispatchers.IO) {
            if (isLocalRdnsUnavailable()) {
                val snapshot = initialLocalTagsSnapshot
                if (snapshot != null) {
                    val currentDbTags = RethinkBlocklistManager.getSelectedFileTagsLocal().toSet()
                    if (currentDbTags != snapshot) {
                        updateFileTagsInBackingStore(snapshot)
                        Logger.i(
                            LOG_TAG_UI,
                            "Revert: local RDNS unavailable; restored ${snapshot.size} initial DB selections without overwriting stamp"
                        )
                    } else {
                        Logger.i(
                            LOG_TAG_UI,
                            "Revert: local RDNS unavailable; DB selections already match initial snapshot"
                        )
                    }
                } else {
                    Logger.w(
                        LOG_TAG_UI,
                        "Revert: local RDNS unavailable and no snapshot captured; preserving stasis stamp and selections"
                    )
                }
                return@withContext
            }
            // Revert to the old stamp for the blocklist type
            val stamp = getInitialStamp()
            val tags = RethinkBlocklistManager.getTagsFromStamp(stamp, type)
            updateFileTagsInBackingStore(tags)
            setStamp(stamp)
            Logger.i(LOG_TAG_UI, "revert to old stamp for blocklist type: ${type.name}, $stamp, $tags")
        }
    }

    override fun onCleared() {
        // viewModelScope cancellation already propagates to stampJob/initJob (they are
        // children); this is defensive and idempotent.
        stampJob?.cancel()
        initJob?.cancel()
    }

    fun extractStamp(t: String): String? {
        // format 1: https://max.rethinkdns.com/1:IAAgAA== (base64 after ":")
        // format 2: //1-acaabaa.max.rethinkdns.com (base32 after "-")
        val base64Match = base64StampRegex.matcher(t)
        if (base64Match.find()) {
            return "${Constants.RETHINK_STAMP_VERSION}:${base64Match.group(1)}"
        }

        val base32Match = base32StampRegex.matcher(t)
        if (base32Match.find()) {
            return "${Constants.RETHINK_STAMP_VERSION}-${base32Match.group(1)}"
        }
        return null
    }

    fun isRethinkStampSearch(t: String): Boolean {
        // do not proceed if rethinkdns.com is not available
        return t.contains(Constants.RETHINKDNS_DOMAIN)
    }

    fun restoreStamp(query: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val stamp = extractStamp(query)
            if (stamp != null) {
                val tags = RethinkBlocklistManager.getTagsFromStamp(stamp, type)
                updateSelectedFileTags(tags)
            }
        }
    }

    fun addQueryToFilters(query: String) {
        val currentFilters = filters.value ?: Filters()
        currentFilters.query = "%$query%"
        filters.postValue(currentFilters)
    }

    fun applySelectionFilter(filterId: Int) {
        val currentFilters = filters.value ?: Filters()
        currentFilters.filterSelected = if (filterId == BlocklistSelectionFilter.ALL.id) {
            BlocklistSelectionFilter.ALL
        } else {
            BlocklistSelectionFilter.SELECTED
        }
        filters.postValue(currentFilters)
    }
}
