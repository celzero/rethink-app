/*
 * Copyright 2021 RethinkDNS and its authors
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

package com.celzero.bravedns.download

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_DNS
import com.celzero.bravedns.util.Logger.LOG_TAG_DOWNLOAD
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.workDataOf
import com.celzero.bravedns.R
import com.celzero.bravedns.backup.BackupHelper
import com.celzero.bravedns.customdownloader.LocalBlocklistCoordinator
import com.celzero.bravedns.customdownloader.RemoteBlocklistCoordinator
import com.celzero.bravedns.download.BlocklistDownloadHelper.Companion.checkBlocklistUpdate
import com.celzero.bravedns.download.BlocklistDownloadHelper.Companion.getDownloadableTimestamp
import com.celzero.bravedns.download.DownloadConstants.Companion.DOWNLOAD_TAG
import com.celzero.bravedns.download.DownloadConstants.Companion.FILE_TAG
import com.celzero.bravedns.scheduler.WorkScheduler
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.RethinkBlocklistManager.DownloadType
import com.celzero.bravedns.util.Constants.Companion.INIT_TIME_MS
import com.celzero.bravedns.util.Constants.Companion.ONDEVICE_BLOCKLISTS_ADM
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.hasLocalBlocklists
import java.util.concurrent.TimeUnit
import androidx.core.net.toUri

/**
 * Generic class responsible for downloading the block list for both remote and local. As of now,
 * the download manager will download the local blocklist and initiate thw workers to listen for the
 * download complete and for copying the files from external to canonical path. TODO remote
 * blocklist - implementation pending.
 */
class AppDownloadManager(
    private val context: Context,
    private val persistentState: PersistentState
) {

    private lateinit var downloadManager: DownloadManager
    private val workManager = WorkManager.getInstance(context)

    // live data to initiate the download, contains time stamp if the download is required,
    // else will have
    val downloadRequired: MutableLiveData<DownloadManagerStatus> = MutableLiveData()

    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Starting(val type: DownloadType) : DownloadState
        data class Downloading(val progress: Int, val type: DownloadType) : DownloadState
        data class Processing(val type: DownloadType) : DownloadState
        data class Success(val type: DownloadType) : DownloadState
        data class Error(val reason: String, val type: DownloadType) : DownloadState
    }

    private val localDownloadState: MutableLiveData<DownloadState> =
        MutableLiveData(DownloadState.Idle)
    private val remoteDownloadState: MutableLiveData<DownloadState> =
        MutableLiveData(DownloadState.Idle)

    /** Returns the isolated sticky [LiveData] stream for the requested [DownloadType]. */
    fun getDownloadState(type: DownloadType): LiveData<DownloadState> = stateLiveData(type)

    private fun stateLiveData(type: DownloadType): MutableLiveData<DownloadState> {
        return if (type.isLocal()) localDownloadState else remoteDownloadState
    }

    /**
     * Resets only [type]'s download state to [DownloadState.Idle]. Preserves the shared
     * [PersistentState.lastDownloadFailureReason] while the sibling download stream is
     * still displaying an [DownloadState.Error].
     */
    fun resetDownloadState(type: DownloadType) {
        stateLiveData(type).postValue(DownloadState.Idle)
        val siblingType = if (type.isLocal()) DownloadType.REMOTE else DownloadType.LOCAL
        if (stateLiveData(siblingType).value !is DownloadState.Error) {
            persistentState.lastDownloadFailureReason = ""
        }
    }


    fun isDownloadWorkActive(type: DownloadType): Boolean {
        return if (type.isLocal()) {
            WorkScheduler.isWorkScheduled(context, DOWNLOAD_TAG) ||
                WorkScheduler.isWorkScheduled(context, FILE_TAG) ||
                WorkScheduler.isWorkScheduled(context, LocalBlocklistCoordinator.CUSTOM_DOWNLOAD) ||
                WorkScheduler.isWorkRunning(context, LocalBlocklistCoordinator.CUSTOM_DOWNLOAD)
        } else {
            WorkScheduler.isWorkScheduled(context, RemoteBlocklistCoordinator.REMOTE_DOWNLOAD_WORKER) ||
                WorkScheduler.isWorkRunning(context, RemoteBlocklistCoordinator.REMOTE_DOWNLOAD_WORKER)
        }
    }

    /**
     * A sticky per-type [LiveData] can be left in an in-progress state (Starting/Downloading/
     * Processing) when the download finished while no screen observing [observeWorkManager]
     * was alive eg, the download was started from LocalBlocklistsBottomSheet, whose own
     * observers prune the finished WorkInfos. The terminal (Success/Error) transition is
     * then lost forever and every later screen misreads the stale value as "download in
     * progress". Reconcile: if [type]'s sticky state claims a download is in flight but no
     * download work for [type] actually is, reset only [type] to Idle.
     *
     * Blocking WorkManager queries: must not be called on the main thread.
     */
    fun reconcileStaleInFlightDownloadState(type: DownloadType) {
        val state = stateLiveData(type).value ?: return
        val stateType =
            when (state) {
                is DownloadState.Starting -> state.type
                is DownloadState.Downloading -> state.type
                is DownloadState.Processing -> state.type
                else -> return
            }
        if (stateType != type || isDownloadWorkActive(stateType)) return

        Logger.i(
            LOG_TAG_DOWNLOAD,
            "reconciling stale in-flight download state: $state, no download work active for ${stateType.name}"
        )
        resetDownloadState(type)
    }

    private fun mapWorkInfoToDownloadState(tag: String, workInfo: androidx.work.WorkInfo): DownloadState {
        val type = if (tag == RemoteBlocklistCoordinator.REMOTE_DOWNLOAD_WORKER) {
            DownloadType.REMOTE
        } else {
            DownloadType.LOCAL
        }
        return when (workInfo.state) {
            androidx.work.WorkInfo.State.ENQUEUED, androidx.work.WorkInfo.State.RUNNING -> {
                val progress = workInfo.progress.getInt("progress", -1)
                val processing = workInfo.progress.getBoolean("processing", false)
                if (processing || tag == FILE_TAG) {
                    DownloadState.Processing(type)
                } else if (progress >= 0) {
                    DownloadState.Downloading(progress, type)
                } else {
                    DownloadState.Starting(type)
                }
            }
            androidx.work.WorkInfo.State.SUCCEEDED -> {
                if (tag == FILE_TAG || tag == LocalBlocklistCoordinator.CUSTOM_DOWNLOAD) {
                    DownloadState.Success(DownloadType.LOCAL)
                } else if (tag == RemoteBlocklistCoordinator.REMOTE_DOWNLOAD_WORKER) {
                    DownloadState.Success(DownloadType.REMOTE)
                } else {
                    // DOWNLOAD_TAG succeeded, wait for FILE_TAG
                    DownloadState.Processing(DownloadType.LOCAL)
                }
            }
            androidx.work.WorkInfo.State.FAILED, androidx.work.WorkInfo.State.CANCELLED -> {
                val reason = persistentState.lastDownloadFailureReason
                DownloadState.Error(
                    reason.ifEmpty { context.getString(R.string.download_err_internal) },
                    type
                )
            }
            else -> DownloadState.Idle
        }
    }

    fun observeWorkManager(lifecycleOwner: androidx.lifecycle.LifecycleOwner) {
        val tags = listOf(DOWNLOAD_TAG, FILE_TAG, LocalBlocklistCoordinator.CUSTOM_DOWNLOAD, RemoteBlocklistCoordinator.REMOTE_DOWNLOAD_WORKER)
        tags.forEach { tag ->
            val tagType = if (tag == RemoteBlocklistCoordinator.REMOTE_DOWNLOAD_WORKER) {
                DownloadType.REMOTE
            } else {
                DownloadType.LOCAL
            }
            val targetState = stateLiveData(tagType)
            workManager.getWorkInfosByTagLiveData(tag).observe(lifecycleOwner) { workInfoList ->
                // Finished WorkInfos linger in WorkManager until pruned; they must not
                // shadow a newer attempt for the same tag (a stale FAILED entry would
                // replay the error dialog over a live download and, once current, block
                // any further transition via shouldUpdateState). Prefer an in-flight info.
                val active = workInfoList?.firstOrNull {
                    it.state == androidx.work.WorkInfo.State.ENQUEUED ||
                            it.state == androidx.work.WorkInfo.State.RUNNING ||
                            it.state == androidx.work.WorkInfo.State.BLOCKED
                }
                val workInfo = active ?: workInfoList?.lastOrNull() ?: return@observe
                val newState = mapWorkInfoToDownloadState(tag, workInfo)
                val currentState = targetState.value
                if (shouldUpdateState(currentState, newState)) {
                    targetState.postValue(newState)
                    if (newState is DownloadState.Error || newState is DownloadState.Success) {
                        // Drop finished entries (incl. stale ones) so terminal states
                        // cannot be re-delivered as duplicate/spurious dialogs later.
                        workManager.pruneWork()
                    }
                }
            }
        }
    }

    private fun downloadTypeOf(state: DownloadState): DownloadType? =
        when (state) {
            is DownloadState.Starting -> state.type
            is DownloadState.Downloading -> state.type
            is DownloadState.Processing -> state.type
            is DownloadState.Success -> state.type
            is DownloadState.Error -> state.type
            is DownloadState.Idle -> null
        }

    private fun shouldUpdateState(current: DownloadState?, next: DownloadState): Boolean {
        if (current == null) return true
        val currentType = downloadTypeOf(current)
        val nextType = downloadTypeOf(next)
        // Each DownloadType has an isolated LiveData stream; reject cross-type updates
        // defensively so one type can never bypass the other's terminal-state finality.
        if (currentType != null && nextType != null && currentType != nextType) return false
        // Terminal states are final within their DownloadType stream until explicitly reset
        // or a new download starts: a later WorkManager tag callback (e.g. a finished
        // WorkInfo observed before pruneWork() takes effect) must not flip Success ->
        // Error or Error -> Success, which would trigger the wrong dialog or toast.
        // Reject any transition out of a terminal state before evaluating next.
        if (current is DownloadState.Error || current is DownloadState.Success) return false
        // Only transition *into* Error/Success once. This avoids re-triggering the error
        // dialog (or success toast) when multiple WorkManager tag-observers each report
        // the same terminal state.
        if (next is DownloadState.Error) return true
        if (next is DownloadState.Success) return true

        return when (current) {
            is DownloadState.Idle -> next !is DownloadState.Idle
            is DownloadState.Starting -> next !is DownloadState.Starting && next !is DownloadState.Idle
            is DownloadState.Downloading -> {
                if (next is DownloadState.Downloading) {
                    next.progress >= current.progress
                } else {
                    next is DownloadState.Processing
                }
            }
            is DownloadState.Processing -> next is DownloadState.Processing
            else -> false
        }
    }

    // various download status used as part of Work manager.
    enum class DownloadManagerStatus(val id: Int) {
        NOT_AVAILABLE(STATUS_NOT_AVAILABLE),
        NOT_STARTED(STATUS_NOT_STARTED),
        FAILURE(STATUS_FAILURE),
        NOT_REQUIRED(STATUS_NOT_REQUIRED),
        IN_PROGRESS(STATUS_IN_PROGRESS),
        STARTED(STATUS_STARTED),
        SUCCESS(STATUS_SUCCESS)
    }

    enum class AutoDownloadResult {
        STARTED,
        NOT_REQUIRED,
        IN_PROGRESS,
        DEFERRED,
        FAILURE
    }

    companion object {
        private const val INVALID_DOWNLOAD_ID = -1L

        // Download status constants
        private const val STATUS_NOT_AVAILABLE = -5
        private const val STATUS_NOT_STARTED = -4
        private const val STATUS_FAILURE = -3
        private const val STATUS_NOT_REQUIRED = -2
        private const val STATUS_IN_PROGRESS = -1
        private const val STATUS_STARTED = 0
        private const val STATUS_SUCCESS = 1

        // WorkManager delay constant
        private const val WORK_INITIAL_DELAY_SECONDS = 10L
    }

    suspend fun isDownloadRequired(type: DownloadType) {
        downloadRequired.postValue(DownloadManagerStatus.IN_PROGRESS)
        val ts = getCurrentBlocklistTimestamp(type)
        val filesExist = if (type.isLocal()) hasLocalBlocklists(context, ts) else true
        val queryTs = if (!filesExist) INIT_TIME_MS else ts
        val response = checkBlocklistUpdate(queryTs, persistentState.appVersion, retryCount = 0, persistentState.routeRethinkInRethink)
        // if received response for update is null
        if (response == null) {
            Logger.w(
                LOG_TAG_DNS,
                "blocklist update is check response is null for ${type.name}, ts: $ts, app version: ${persistentState.appVersion}"
            )
            downloadRequired.postValue(DownloadManagerStatus.FAILURE)
            return
        }

        // new case: timestamp value is greater than current & update is set to false
        // in this case, we need to prompt user stating that the update for blocklist
        // is available but not suitable for the current version of the app
        if (!response.update && queryTs < response.timestamp) {
            downloadRequired.postValue(DownloadManagerStatus.NOT_AVAILABLE)
            return
        }

        val updatableTs = getDownloadableTimestamp(response)
        Logger.i(
            LOG_TAG_DNS,
            "Updatable ts: $updatableTs, current ts: $ts, filesExist: $filesExist, blocklist type: ${type.name}"
        )

        if (updatableTs == INIT_TIME_MS) {
            downloadRequired.postValue(DownloadManagerStatus.FAILURE)
        } else if (!filesExist || updatableTs > ts) {
            setUpdatableTimestamp(updatableTs, type)
            downloadRequired.postValue(DownloadManagerStatus.SUCCESS)
        } else {
            downloadRequired.postValue(DownloadManagerStatus.NOT_REQUIRED)
        }
    }

    fun cancelDownload(type: DownloadType) {
        if (type.isLocal()) {
            cancelLocalBlocklistDownload()
        } else {
            cancelRemoteBlocklistDownload()
        }
    }

    private fun cancelLocalBlocklistDownload() {
        // Always cancel the in-app worker as well: forceInApp=true downloads (e.g. VPN active
        // or automatic missing-file recovery) run under CUSTOM_DOWNLOAD even when
        // useCustomDownloadManager is false.
        val wm = WorkManager.getInstance(context.applicationContext)
        wm.cancelAllWorkByTag(LocalBlocklistCoordinator.CUSTOM_DOWNLOAD)
        if (!persistentState.useCustomDownloadManager) {
            // cancel android download manager downloads
            cancelAndroidDownloadManagerDownloads()
            // cancel the download check workers
            wm.cancelAllWorkByTag(DOWNLOAD_TAG)
            wm.cancelAllWorkByTag(FILE_TAG)
        }
    }

    private fun cancelAndroidDownloadManagerDownloads() {
        val idsStr = persistentState.androidDownloadManagerIds
        if (idsStr.isEmpty()) {
            Logger.i(LOG_TAG_DOWNLOAD, "no andr-down-mgr downloads to cancel")
            return
        }
        val ids = idsStr.split(",").mapNotNull { it.toLongOrNull() }
        cancelAndroidDownloadManagerDownloads(ids)
        persistentState.androidDownloadManagerIds = ""
    }

    /**
     * Cancels a specific set of Android Download Manager downloads (e.g. partially-enqueued
     * orphans) without touching [PersistentState.androidDownloadManagerIds].
     */
    private fun cancelAndroidDownloadManagerDownloads(ids: List<Long>) {
        if (ids.isEmpty()) {
            Logger.i(LOG_TAG_DOWNLOAD, "no valid download IDs provided to cancel")
            return
        }
        try {
            downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            var cancelledCount = 0
            ids.forEach { downloadId ->
                try {
                    val removed = downloadManager.remove(downloadId)
                    if (removed > 0) {
                        cancelledCount++
                        Logger.i(LOG_TAG_DOWNLOAD, "cancelled download with id: $downloadId")
                    }
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_DOWNLOAD, "failed to cancel download id: $downloadId", e)
                }
            }
            Logger.i(LOG_TAG_DOWNLOAD, "cancelled $cancelledCount andr-down-mgr downloads")
        } catch (e: Exception) {
            Logger.e(LOG_TAG_DOWNLOAD, "err cancelling andr-down-mgr downloads", e)
        }
    }

    private fun cancelRemoteBlocklistDownload() {
        WorkManager.getInstance(context.applicationContext)
            .cancelAllWorkByTag(RemoteBlocklistCoordinator.REMOTE_DOWNLOAD_WORKER)
    }

    private fun setUpdatableTimestamp(timestamp: Long, type: DownloadType) {
        if (type.isLocal()) {
            persistentState.newestLocalBlocklistTimestamp = timestamp
        } else {
            persistentState.newestRemoteBlocklistTimestamp = timestamp
        }
    }

    private fun getCurrentBlocklistTimestamp(type: DownloadType): Long {
        return if (type == DownloadType.LOCAL) {
            persistentState.localBlocklistTimestamp
        } else {
            persistentState.remoteBlocklistTimestamp
        }
    }

    /**
     * Responsible for downloading the local blocklist files. For local blocklist, we need
     * filetag.json, basicconfig.json, rd.txt and td.txt
     */
    suspend fun downloadLocalBlocklist(
        currentTs: Long,
        isRedownload: Boolean,
        forceInApp: Boolean = false,
        enableOnSuccess: Boolean = true
    ): DownloadManagerStatus {
        // local blocklist available only in fdroid and website version
        if ((!Utilities.isWebsiteFlavour() && !Utilities.isFdroidFlavour()) || Utilities.isTvFlavour()) {
            val msg = context.getString(R.string.download_err_flavor_not_supported)
            localDownloadState.postValue(DownloadState.Error(msg, DownloadType.LOCAL))
            return DownloadManagerStatus.FAILURE
        }

        if (isDownloadWorkActive(DownloadType.LOCAL)) {
            if (enableOnSuccess) {
                persistentState.pendingEnableLocalBlocklistOnDownload = true
            }
            Logger.i(
                LOG_TAG_DNS,
                "local blocklist download already active, skipping duplicate (enableOnSuccess=$enableOnSuccess)"
            )
            return DownloadManagerStatus.IN_PROGRESS
        }

        val filesExist = hasLocalBlocklists(context, currentTs)
        val queryTs = if (!filesExist) INIT_TIME_MS else currentTs
        val response = checkBlocklistUpdate(queryTs, persistentState.appVersion, retryCount = 0, persistentState.routeRethinkInRethink)
        // if received response for update is null
        if (response == null) {
            val msg = context.getString(R.string.download_err_network)
            Logger.w(
                LOG_TAG_DNS,
                "local blocklist update check is null, ts: $currentTs, app version: ${persistentState.appVersion}"
            )
            localDownloadState.postValue(DownloadState.Error(msg, DownloadType.LOCAL))
            return DownloadManagerStatus.FAILURE
        }

        val updatableTs = getDownloadableTimestamp(response)
        if (updatableTs == INIT_TIME_MS) {
            val msg = context.getString(R.string.download_err_internal)
            Logger.w(LOG_TAG_DNS, "local blocklist: updatableTs is (0), aborting download")
            localDownloadState.postValue(DownloadState.Error(msg, DownloadType.LOCAL))
            return DownloadManagerStatus.FAILURE
        }

        val isBlocklistAvailable = hasLocalBlocklists(context, updatableTs)

        // no need to proceed if the current and received timestamp is same
        if (updatableTs <= currentTs && isBlocklistAvailable && !isRedownload) {
            Logger.i(
                LOG_TAG_DNS,
                "local blocklist update not required, current ts: $currentTs, updatable ts: $updatableTs"
            )
            localDownloadState.postValue(DownloadState.Idle)
            return DownloadManagerStatus.NOT_REQUIRED
        } else {
            // no-op
        }

        // A download is about to start; publish the Starting state only now (posting it
        // earlier would make the Idle transitions above get rejected by shouldUpdateState,
        // leaving the UI stuck on "Starting").
        localDownloadState.postValue(DownloadState.Starting(DownloadType.LOCAL))
        if (forceInApp || persistentState.useCustomDownloadManager) {
            if (forceInApp) {
                Logger.i(
                    LOG_TAG_DNS,
                    "vpn active; forcing local blocklist download with custom download mgr"
                )
            }
            Logger.i(LOG_TAG_DNS, "initiating local blocklist download with custom download mgr")
            return initiateCustomDownloadManager(updatableTs, enableOnSuccess)
        }

        Logger.i(LOG_TAG_DNS, "initiating local blocklist download with Android download mgr")
        return initiateAndroidDownloadManager(updatableTs)
    }

    private fun initiateAndroidDownloadManager(timestamp: Long): DownloadManagerStatus {

        if (
            WorkScheduler.isWorkScheduled(context, DOWNLOAD_TAG) ||
                WorkScheduler.isWorkScheduled(context, FILE_TAG)
        ) {
            Logger.i(LOG_TAG_DNS, "local blocklist download is already in progress, returning")
            // downloadState will be updated by observeWorkManager
            return DownloadManagerStatus.FAILURE
        }

        // If a previous run left stale download IDs (e.g. the app/process died before the
        // worker ran, or the device rebooted), those downloads are orphaned and will never be
        // processed by FileHandleWorker. Cancel and clear them so we start clean.
        if (persistentState.androidDownloadManagerIds.isNotEmpty()) {
            Logger.w(
                LOG_TAG_DNS,
                "stale android-download-mgr ids found at start; clearing orphans"
            )
            cancelAndroidDownloadManagerDownloads()
        }

        Logger.i(LOG_TAG_DNS, "local blocklist download is not in progress, starting the download")
        purge(context, timestamp, DownloadType.LOCAL)
        val downloadIds = LongArray(ONDEVICE_BLOCKLISTS_ADM.count())
        val enqueued = mutableListOf<Long>()
        var enqueueFailed = false
        ONDEVICE_BLOCKLISTS_ADM.forEachIndexed { i, it ->
            val fileName = it.filename
            // url: https://dl.rethinkdns.com/update/blocklists?tstamp=1696197375609&vcode=33
            Logger.d(LOG_TAG_DOWNLOAD, "v: ($timestamp), f: $fileName, u: ${it.url}")
            val id = enqueueDownload(it.url, fileName, timestamp.toString())
            if (id == INVALID_DOWNLOAD_ID) {
                enqueueFailed = true
                return@forEachIndexed
            }
            enqueued.add(id)
            downloadIds[i] = id
        }

        if (enqueueFailed) {
            // A partial enqueue would leave already-started downloads running with no worker
            // observing them. Cancel the ones we managed to start before reporting failure.
            Logger.w(LOG_TAG_DNS, "partial local blocklist enqueue; cancelling orphans")
            cancelAndroidDownloadManagerDownloads(enqueued)
            val msg = context.getString(R.string.download_err_system_manager)
            localDownloadState.postValue(DownloadState.Error(msg, DownloadType.LOCAL))
            persistentState.lastDownloadFailureReason = msg
            return DownloadManagerStatus.FAILURE
        }

        // Store download IDs for later cancellation
        persistentState.androidDownloadManagerIds = downloadIds.joinToString(",")
        initiateDownloadStatusCheck(downloadIds, timestamp)
        return DownloadManagerStatus.STARTED
    }

    private fun initiateCustomDownloadManager(
        timestamp: Long,
        enableOnSuccess: Boolean = true
    ): DownloadManagerStatus {
        if (
            WorkScheduler.isWorkScheduled(context, LocalBlocklistCoordinator.CUSTOM_DOWNLOAD) ||
                WorkScheduler.isWorkRunning(context, LocalBlocklistCoordinator.CUSTOM_DOWNLOAD)
        )
            return DownloadManagerStatus.FAILURE

        startLocalBlocklistCoordinator(timestamp, enableOnSuccess)
        return DownloadManagerStatus.STARTED
    }

    suspend fun downloadRemoteBlocklist(currentTs: Long, isRedownload: Boolean): Boolean {
        val response = checkBlocklistUpdate(currentTs, persistentState.appVersion, retryCount = 0, persistentState.routeRethinkInRethink)
        // if received response for update is null
        if (response == null) {
            val msg = context.getString(R.string.download_err_network)
            Logger.w(LOG_TAG_DNS, "remote blocklist update check is null")
            remoteDownloadState.postValue(DownloadState.Error(msg, DownloadType.REMOTE))
            downloadRequired.postValue(DownloadManagerStatus.FAILURE)
            return false
        }

        val updatableTs = getDownloadableTimestamp(response)

        // Guard: an INIT_TIME_MS (0) timestamp means the server returned an unexpected version.
        if (updatableTs == INIT_TIME_MS) {
            val msg = context.getString(R.string.download_err_internal)
            Logger.w(LOG_TAG_DNS, "remote blocklist: updatableTs is (0), aborting download")
            remoteDownloadState.postValue(DownloadState.Error(msg, DownloadType.REMOTE))
            return false
        }

        if (updatableTs <= currentTs && !isRedownload) {
            Logger.i(
                LOG_TAG_DNS,
                "remote blocklist update not required, current ts: $currentTs, updatable ts: $updatableTs"
            )
            remoteDownloadState.postValue(DownloadState.Idle)
            return false
        } else {
            // no-op
        }

        // A download is about to start; publish the Starting state only now (posting it
        // earlier would make the Idle transition above get rejected by shouldUpdateState,
        // leaving the UI stuck on "Starting").
        remoteDownloadState.postValue(DownloadState.Starting(DownloadType.REMOTE))
        return initiateRemoteBlocklistDownload(updatableTs)
    }

    private fun initiateRemoteBlocklistDownload(timestamp: Long): Boolean {
        if (
            WorkScheduler.isWorkScheduled(
                context,
                RemoteBlocklistCoordinator.REMOTE_DOWNLOAD_WORKER
            ) ||
                WorkScheduler.isWorkRunning(
                    context,
                    RemoteBlocklistCoordinator.REMOTE_DOWNLOAD_WORKER
                )
        ) {
            Logger.i(LOG_TAG_DNS, "remote blocklist download is already in progress, returning")
            return false
        }

        startRemoteBlocklistCoordinator(timestamp)
        return true
    }

    private fun startRemoteBlocklistCoordinator(timestamp: Long) {
        val data = Data.Builder()
        data.putLong("workerStartTime", SystemClock.elapsedRealtime())
        data.putLong("blocklistTimestamp", timestamp)
        val downloadWatcher =
            OneTimeWorkRequestBuilder<RemoteBlocklistCoordinator>()
                .setInputData(data.build())
                .setBackoffCriteria(
                    BackoffPolicy.LINEAR,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS
                )
                .addTag(RemoteBlocklistCoordinator.REMOTE_DOWNLOAD_WORKER)
                .build()

        WorkManager.getInstance(context).beginWith(downloadWatcher).enqueue()
    }

    /**
     * Triggers an in-app local blocklist download when local blocklists are enabled or have a
     * persisted stamp, but the on-disk files are missing.
     */
    suspend fun autoDownloadLocalBlocklistIfMissing(): AutoDownloadResult {
        if (Utilities.isPlayStoreFlavour() || Utilities.isTvFlavour()) {
            return AutoDownloadResult.NOT_REQUIRED
        }
        if (BackupHelper.isBackupRestoreActive(context) ||
            BackupHelper.isRestoreDbSwapInProgress ||
            BackupHelper.isRestoreRestartPending
        ) {
            return AutoDownloadResult.DEFERRED
        }
        if (!persistentState.blocklistEnabled && persistentState.localBlocklistStamp.isEmpty()) {
            return AutoDownloadResult.NOT_REQUIRED
        }
        if (hasLocalBlocklists(context, persistentState.localBlocklistTimestamp)) {
            return AutoDownloadResult.NOT_REQUIRED
        }
        if (isDownloadWorkActive(DownloadType.LOCAL)) {
            return AutoDownloadResult.IN_PROGRESS
        }

        val status = downloadLocalBlocklist(
            INIT_TIME_MS,
            isRedownload = true,
            forceInApp = true,
            enableOnSuccess = false
        )
        return when (status) {
            DownloadManagerStatus.STARTED,
            DownloadManagerStatus.SUCCESS -> AutoDownloadResult.STARTED
            DownloadManagerStatus.IN_PROGRESS -> AutoDownloadResult.IN_PROGRESS
            DownloadManagerStatus.NOT_REQUIRED,
            DownloadManagerStatus.NOT_AVAILABLE -> AutoDownloadResult.NOT_REQUIRED
            DownloadManagerStatus.FAILURE,
            DownloadManagerStatus.NOT_STARTED -> AutoDownloadResult.FAILURE
        }
    }

    private fun startLocalBlocklistCoordinator(timestamp: Long, enableOnSuccess: Boolean = true) {
        val data = Data.Builder()
        data.putLong("workerStartTime", SystemClock.elapsedRealtime())
        data.putLong("blocklistTimestamp", timestamp)
        data.putBoolean(LocalBlocklistCoordinator.KEY_ENABLE_ON_SUCCESS, enableOnSuccess)
        val downloadWatcher =
            OneTimeWorkRequestBuilder<LocalBlocklistCoordinator>()
                .setInputData(data.build())
                .setBackoffCriteria(
                    BackoffPolicy.LINEAR,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS
                )
                .addTag(LocalBlocklistCoordinator.CUSTOM_DOWNLOAD)
                .build()

        WorkManager.getInstance(context)
            .enqueueUniqueWork(
                LocalBlocklistCoordinator.CUSTOM_DOWNLOAD,
                ExistingWorkPolicy.KEEP,
                downloadWatcher
            )
    }

    private fun initiateDownloadStatusCheck(downloadIds: LongArray, timestamp: Long) {
        val data = Data.Builder()
        data.putLong("workerStartTime", SystemClock.elapsedRealtime())
        data.putLongArray("downloadIds", downloadIds)
        data.putLong("blocklistTimestamp", timestamp)

        val downloadWatcher =
            OneTimeWorkRequestBuilder<DownloadWatcher>()
                .setInputData(data.build())
                .setBackoffCriteria(
                    BackoffPolicy.LINEAR,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS
                )
                .addTag(DOWNLOAD_TAG)
                .setInitialDelay(WORK_INITIAL_DELAY_SECONDS, TimeUnit.SECONDS)
                .build()

        val timestampWorkerData = workDataOf(
            "blocklistDownloadInitiatedTime" to timestamp,
            "blocklistTimestamp" to timestamp
        )

        val fileHandler =
            OneTimeWorkRequestBuilder<FileHandleWorker>()
                .setInputData(timestampWorkerData)
                .setBackoffCriteria(
                    BackoffPolicy.LINEAR,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS
                )
                .addTag(FILE_TAG)
                .build()

        WorkManager.getInstance(context).beginWith(downloadWatcher).then(fileHandler).enqueue()
    }

    /**
     * delete all the old files which are available in the download path (android download manager's
     * default download path).
     */
    private fun purge(context: Context, timestamp: Long, type: DownloadType) {
        BlocklistDownloadHelper.deleteOldFiles(context, timestamp, type)
    }

    private fun enqueueDownload(url: String, fileName: String, timestamp: String): Long {
        try {
            downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val downloadUri = url.toUri()
            val request = DownloadManager.Request(downloadUri)
            request.apply {
                setTitle(fileName)
                setDescription(fileName)
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setDestinationInExternalFilesDir(
                    context,
                    BlocklistDownloadHelper.getExternalFilePath(timestamp),
                    fileName
                )
                val downloadId = downloadManager.enqueue(this)
                Logger.d(LOG_TAG_DOWNLOAD, "filename: $fileName, downloadID: $downloadId")
                return downloadId
            }
        } catch (e: Exception) {
            Logger.w(LOG_TAG_DOWNLOAD, "Exception while downloading the file: $fileName", e)
        }
        return INVALID_DOWNLOAD_ID
    }
}
