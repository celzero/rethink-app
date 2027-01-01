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

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon as M3Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.celzero.bravedns.R
import com.celzero.bravedns.customdownloader.RemoteBlocklistCoordinator
import com.celzero.bravedns.database.RethinkRemoteFileTag
import com.celzero.bravedns.download.AppDownloadManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.RethinkBlocklistManager.RethinkBlocklistType
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.tv.ui.rules.RulesConfirmDialog
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

private data class StampRestoreRequest(
    val tags: Set<Int>,
)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RdnsAdvancedBlocklistScreen(navController: NavController? = null) {
    val context = koinInject<android.content.Context>()
    val appDownloadManager = koinInject<AppDownloadManager>()
    val persistentState = koinInject<PersistentState>()
    val appScope = koinInject<CoroutineScope>()
    val scope = rememberCoroutineScope()
    val serialDispatcher = RdnsPlusBlocklistStore.serialDispatcher
    var isMounted by remember { mutableStateOf(true) }
    DisposableEffect(Unit) {
        onDispose { isMounted = false }
    }

    var loadAttempt by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var snapshot by remember { mutableStateOf<RdnsBlocklistSnapshot?>(null) }
    var selectedTags by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var dirty by remember { mutableStateOf(false) }
    var applyError by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var applying by remember { mutableStateOf(false) }
    var mutating by remember { mutableStateOf(false) }
    var applyJob by remember { mutableStateOf<Job?>(null) }

    // Download & update state (shared parity with RdnsPlusBlocklistScreen)
    var downloading by remember { mutableStateOf(false) }
    var needsDownload by remember { mutableStateOf(false) }
    var downloadBusy by remember { mutableStateOf(false) }
    var downloadError by remember { mutableStateOf<String?>(null) }
    var versionLabel by remember { mutableStateOf<String?>(null) }
    var updateAvailable by remember { mutableStateOf(false) }
    var suppressed by remember { mutableStateOf(false) }
    val contextClipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
        as? android.content.ClipboardManager

    var query by remember { mutableStateOf("") }
    var debouncedQuery by remember { mutableStateOf("") }
    var selectedOnly by remember { mutableStateOf(false) }
    var availableSubgroups by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedSubgroups by remember { mutableStateOf<Set<String>>(emptySet()) }
    var draftSubgroups by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showSubgroups by remember { mutableStateOf(false) }

    var restoreText by remember { mutableStateOf("") }
    var restoreError by remember { mutableStateOf<String?>(null) }
    var restoreLoading by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<StampRestoreRequest?>(null) }
    var showRevertConfirm by remember { mutableStateOf(false) }
    var showBackConfirm by remember { mutableStateOf(false) }

    fun refreshDownloadFlags() {
        scope.launch(Dispatchers.IO) {
            val active = RdnsPlusBlocklistStore.isDownloadActive()
            val has = RdnsPlusBlocklistStore.hasBlocklists()
            val vLabel = RdnsPlusBlocklistStore.versionLabel()
            val updAvail = RdnsPlusBlocklistStore.updateAvailable()
            withContext(Dispatchers.Main) {
                downloading = active
                needsDownload = !active && !has
                versionLabel = vLabel
                updateAvailable = updAvail
            }
        }
    }

    LaunchedEffect(Unit) { refreshDownloadFlags() }

    val requiredStatus by appDownloadManager.downloadRequired.observeAsState()
    LaunchedEffect(requiredStatus) {
        val st = requiredStatus ?: return@LaunchedEffect
        when (st) {
            AppDownloadManager.DownloadManagerStatus.NOT_AVAILABLE -> {
                notice = context.getString(R.string.blocklist_not_available_toast)
                appDownloadManager.downloadRequired.postValue(
                    AppDownloadManager.DownloadManagerStatus.NOT_STARTED,
                )
            }
            AppDownloadManager.DownloadManagerStatus.NOT_REQUIRED -> {
                notice = context.getString(R.string.blocklist_update_check_not_required)
                appDownloadManager.downloadRequired.postValue(
                    AppDownloadManager.DownloadManagerStatus.NOT_STARTED,
                )
            }
            AppDownloadManager.DownloadManagerStatus.FAILURE -> {
                applyError = context.getString(R.string.blocklist_update_check_failure)
                appDownloadManager.downloadRequired.postValue(
                    AppDownloadManager.DownloadManagerStatus.NOT_STARTED,
                )
            }
            AppDownloadManager.DownloadManagerStatus.SUCCESS -> {
                notice = context.getString(R.string.rt_chip_update_available)
                updateAvailable = true
                appDownloadManager.downloadRequired.postValue(
                    AppDownloadManager.DownloadManagerStatus.NOT_STARTED,
                )
            }
            else -> {}
        }
    }

    var awaitingDownloadReload by remember { mutableStateOf(false) }
    val downloadState by appDownloadManager
        .getDownloadState(RethinkBlocklistManager.DownloadType.REMOTE)
        .observeAsState()
    LaunchedEffect(downloadState) {
        when (val s = downloadState) {
            is AppDownloadManager.DownloadState.Success -> {
                if (!s.type.isLocal()) {
                    downloadError = null
                    notice = context.getString(R.string.tv_rdns_updated)
                    appDownloadManager.resetDownloadState(RethinkBlocklistManager.DownloadType.REMOTE)
                    val shouldReload = downloading || awaitingDownloadReload
                    downloading = false
                    awaitingDownloadReload = false
                    refreshDownloadFlags()
                    if (shouldReload) {
                        loadAttempt++
                    }
                }
            }
            is AppDownloadManager.DownloadState.Error -> {
                if (!s.type.isLocal()) {
                    downloadError = s.reason
                    downloading = false
                    awaitingDownloadReload = false
                    appDownloadManager.resetDownloadState(RethinkBlocklistManager.DownloadType.REMOTE)
                    refreshDownloadFlags()
                }
            }
            else -> {}
        }
    }

    val remoteWorkInfos by remember {
        WorkManager.getInstance(context)
            .getWorkInfosByTagLiveData(RemoteBlocklistCoordinator.REMOTE_DOWNLOAD_WORKER)
    }.observeAsState()
    LaunchedEffect(remoteWorkInfos) {
        val list = remoteWorkInfos
        if (list != null) {
            val inFlight = list.firstOrNull {
                it.state == WorkInfo.State.ENQUEUED ||
                    it.state == WorkInfo.State.RUNNING ||
                    it.state == WorkInfo.State.BLOCKED
            }
            if (inFlight != null) {
                downloading = true
                awaitingDownloadReload = true
                needsDownload = false
                return@LaunchedEffect
            }
            val terminal = list.sortedBy { it.generation }.lastOrNull { it.state.isFinished }
            if (terminal != null &&
                (terminal.state == WorkInfo.State.FAILED ||
                    terminal.state == WorkInfo.State.CANCELLED) &&
                !suppressed
            ) {
                downloading = false
                awaitingDownloadReload = false
                downloadError = persistentState.lastDownloadFailureReason
                    .ifBlank { context.getString(R.string.tv_rdns_download_failed) }
                WorkManager.getInstance(context).pruneWork()
            } else if (terminal?.state == WorkInfo.State.SUCCEEDED) {
                downloadError = null
                WorkManager.getInstance(context).pruneWork()
                if (downloading || awaitingDownloadReload) {
                    downloading = false
                    awaitingDownloadReload = false
                    loadAttempt++
                }
            }
        }
        refreshDownloadFlags()
    }

    LaunchedEffect(needsDownload, downloadError, suppressed) {
        if (needsDownload && downloadError == null && !downloadBusy && !suppressed) {
            downloadBusy = true
            val started = withContext(Dispatchers.IO) { RdnsPlusBlocklistStore.startDownload() }
            downloadBusy = false
            if (started) {
                downloading = true
                awaitingDownloadReload = true
                needsDownload = false
            }
        }
    }

    LaunchedEffect(loadAttempt) {
        loading = true
        loadError = null
        val result = runCatching {
            withContext(serialDispatcher) { RdnsAdvancedBlocklistStore.initialSnapshot() }
        }
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val loaded = result.getOrNull()
        if (loaded == null) {
            loadError = result.exceptionOrNull()?.message
                ?: context.getString(R.string.tv_rdns_adv_load_err)
        } else {
            snapshot = loaded
            selectedTags = loaded.currentTags
            val needsApply = RdnsAdvancedBlocklistStore.applyPending
            dirty = needsApply
            if (needsApply) RdnsAdvancedBlocklistStore.applyPending = true
        }
        val subRes = runCatching {
            withContext(Dispatchers.IO) { RdnsAdvancedBlocklistStore.subgroups() }
        }
        subRes.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        subRes.getOrNull()?.let { availableSubgroups = it }
        loading = false
    }

    LaunchedEffect(query) {
        delay(250)
        debouncedQuery = query.trim()
    }

    val pagingFlow = remember(debouncedQuery, selectedOnly, selectedSubgroups, loadAttempt) {
        RdnsAdvancedBlocklistStore
            .page(debouncedQuery, selectedOnly, selectedSubgroups)
    }
    val rows = pagingFlow.collectAsLazyPagingItems()

    suspend fun applySelection(successNotice: String? = null): Boolean {
        val result = runCatching {
            withContext(serialDispatcher) {
                RdnsAdvancedBlocklistStore.apply(RdnsAdvancedBlocklistStore.selectedTags())
            }
        }
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val applied = result.getOrNull() == true
        withContext(Dispatchers.Main) {
            RdnsAdvancedBlocklistStore.applyPending = !applied
            if (isMounted) {
                if (applied) {
                    dirty = false
                    applyError = null
                    if (successNotice != null) notice = successNotice
                } else {
                    dirty = true
                    applyError = result.exceptionOrNull()?.message
                        ?: context.getString(R.string.tv_rdns_saved_locally)
                }
            }
        }
        return applied
    }

    fun scheduleApply(successNotice: String? = null) {
        applyJob?.cancel()
        applyJob = appScope.launch {
            delay(APPLY_DEBOUNCE_MS)
            applySelection(successNotice)
        }
    }

    val vpnStatus by VpnController.connectionStatus.observeAsState()
    val hasTunnel = remember(vpnStatus) { VpnController.hasTunnel() }
    LaunchedEffect(vpnStatus, dirty) {
        if (dirty && VpnController.hasTunnel()) scheduleApply()
    }

    fun toggleTag(tag: RethinkRemoteFileTag) {
        if (mutating || loading || loadError != null) return
        mutating = true
        val selected = selectedTags.contains(tag.value)
        scope.launch {
            val result = runCatching {
                withContext(serialDispatcher) {
                    RdnsAdvancedBlocklistStore.setTag(tag.value, !selected)
                    RdnsAdvancedBlocklistStore.selectedTags()
                }
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val next = result.getOrNull()
            if (next == null) {
                applyError = result.exceptionOrNull()?.message
                    ?: context.getString(R.string.tv_rdns_adv_update_err)
            } else {
                selectedTags = next
                dirty = true
                applyError = null
                RdnsAdvancedBlocklistStore.applyPending = true
                scheduleApply()
            }
            mutating = false
        }
    }

    fun submitRestore() {
        if (restoreLoading) return
        restoreError = null
        if (!VpnController.hasTunnel()) {
            restoreError = context.getString(R.string.tv_rdns_adv_start_to_restore)
            return
        }
        val stamp = extractRdnsStamp(restoreText)
        if (stamp == null) {
            restoreError = context.getString(R.string.tv_rdns_adv_invalid_stamp)
            return
        }

        restoreLoading = true
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    RethinkBlocklistManager.getTagsFromStamp(stamp, RethinkBlocklistType.REMOTE)
                }
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val tags = result.getOrNull()
            restoreLoading = false
            when {
                result.isFailure -> restoreError =
                    result.exceptionOrNull()?.message ?: context.getString(R.string.tv_rdns_adv_read_stamp_err)
                tags.isNullOrEmpty() -> restoreError =
                    context.getString(R.string.tv_rdns_adv_empty_stamp)
                else -> pendingRestore = StampRestoreRequest(tags)
            }
        }
    }

    fun confirmRestore(candidate: StampRestoreRequest) {
        pendingRestore = null
        if (mutating) return
        mutating = true
        scope.launch {
            val result = runCatching {
                withContext(serialDispatcher) {
                    RdnsPlusBlocklistStore.ensureRethinkPlusActive()
                    RdnsAdvancedBlocklistStore.replaceTags(candidate.tags)
                    RdnsAdvancedBlocklistStore.selectedTags()
                }
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val next = result.getOrNull()
            if (next == null) {
                restoreError = result.exceptionOrNull()?.message
                    ?: context.getString(R.string.tv_rdns_adv_restore_err)
            } else {
                selectedTags = next
                dirty = true
                applyError = null
                RdnsAdvancedBlocklistStore.applyPending = true
                scheduleApply(successNotice = context.getString(R.string.tv_rdns_adv_restored))
            }
            mutating = false
        }
    }

    fun revertChanges() {
        val initial = snapshot ?: return
        if (mutating || applying) return
        applyJob?.cancel()
        showRevertConfirm = false
        showBackConfirm = false
        mutating = true
        scope.launch {
            val result = runCatching {
                withContext(serialDispatcher) { RdnsAdvancedBlocklistStore.revert(initial) }
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            if (result.isSuccess) {
                selectedTags = initial.tags
                dirty = false
                applyError = null
                RdnsAdvancedBlocklistStore.applyPending = false
                navController?.popBackStack()
            } else {
                applyError = result.exceptionOrNull()?.message
                    ?: context.getString(R.string.tv_rdns_adv_revert_err)
            }
            mutating = false
        }
    }

    fun switchToSimple() {
        if (dirty) {
            applyJob?.cancel()
            appScope.launch { applySelection() }
        }
        navController?.navigate("dns/rdns-plus") {
            popUpTo("dns/rdns-plus/advanced") { inclusive = true }
            launchSingleTop = true
        }
    }

    BackHandler(
        enabled = dirty && !showBackConfirm && !showRevertConfirm &&
            pendingRestore == null && !showSubgroups && !mutating && !applying,
    ) {
        showBackConfirm = true
    }

    val vpnHint = if (hasTunnel) "" else stringResource(R.string.tv_rdns_start_to_apply_suffix)

    TvScreenScaffold(
        title = stringResource(R.string.tv_rdns_title),
        subtitle = stringResource(R.string.tv_rdns_adv_subtitle_fmt, selectedTags.size, vpnHint),
        compactHeader = true,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 1040.dp)
                    .fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
            ) {
                RdnsBlocklistModeToolbar(
                    isAdvanced = true,
                    onSelectSimple = ::switchToSimple,
                    onSelectAdvanced = {},
                    version = versionLabel,
                    updateAvailable = updateAvailable,
                    busy = downloadBusy || downloading,
                    onCheck = {
                        downloadError = null
                        notice = null
                        downloadBusy = true
                        scope.launch(Dispatchers.IO) {
                            RdnsPlusBlocklistStore.checkUpdate()
                            withContext(Dispatchers.Main) { downloadBusy = false }
                        }
                    },
                    onUpdate = {
                        suppressed = false
                        downloadError = null
                        notice = null
                        downloadBusy = true
                        scope.launch(Dispatchers.IO) {
                            val started = RdnsPlusBlocklistStore.download(update = true)
                            withContext(Dispatchers.Main) {
                                downloadBusy = false
                                if (started) {
                                    downloading = true
                                    awaitingDownloadReload = true
                                    needsDownload = false
                                } else {
                                    notice =
                                        context.getString(R.string.blocklist_update_check_not_required)
                                }
                            }
                        }
                    },
                    onRedownload = {
                        suppressed = false
                        downloadError = null
                        notice = null
                        downloadBusy = true
                        scope.launch(Dispatchers.IO) {
                            val started = RdnsPlusBlocklistStore.download(update = false)
                            withContext(Dispatchers.Main) {
                                downloadBusy = false
                                if (started) {
                                    downloading = true
                                    awaitingDownloadReload = true
                                    needsDownload = false
                                } else {
                                    applyError =
                                        context.getString(R.string.blocklist_update_check_failure)
                                }
                            }
                        }
                    },
                )

                if (downloading) {
                    DownloadStatusView(
                        message = stringResource(R.string.notif_download_content_text),
                        error = downloadError,
                        showCancel = true,
                        busy = downloadBusy,
                        onCancel = {
                            suppressed = true
                            RdnsPlusBlocklistStore.cancelDownload()
                            appDownloadManager.resetDownloadState(RethinkBlocklistManager.DownloadType.REMOTE)
                            refreshDownloadFlags()
                        },
                    )
                    return@Column
                }

                if (needsDownload) {
                    DownloadStatusView(
                        message = stringResource(R.string.tv_rdns_not_available),
                        error = downloadError,
                        showCancel = false,
                        busy = downloadBusy,
                        onRetry = {
                            downloadError = null
                            suppressed = false
                            downloadBusy = true
                            scope.launch(Dispatchers.IO) {
                                val started = RdnsPlusBlocklistStore.startDownload()
                                withContext(Dispatchers.Main) {
                                    downloadBusy = false
                                    if (started) {
                                        downloading = true
                                        needsDownload = false
                                    } else {
                                        refreshDownloadFlags()
                                    }
                                }
                            }
                        },
                    )
                    return@Column
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text(stringResource(R.string.search_rethinkplus_file_tag)) },
                        leadingIcon = {
                            M3Icon(
                                imageVector = Icons.Filled.Search,
                                contentDescription = null,
                            )
                        },
                        singleLine = true,
                        enabled = loadError == null,
                        shape = TvShapes.Medium,
                        modifier = Modifier.weight(1.3f),
                        colors = TvSurfaceStyles.outlinedTextFieldColors(),
                    )
                    TvSelectableChip(
                        label = stringResource(R.string.lbl_all),
                        selected = !selectedOnly,
                        onClick = { selectedOnly = false },
                    )
                    TvSelectableChip(
                        label = stringResource(R.string.rt_filter_parent_selected),
                        selected = selectedOnly,
                        onClick = { selectedOnly = true },
                    )
                    TvSelectableChip(
                        label = if (selectedSubgroups.isEmpty()) {
                            stringResource(R.string.tv_rdns_adv_subgroups)
                        } else {
                            stringResource(R.string.tv_rdns_adv_subgroups_fmt, selectedSubgroups.size)
                        },
                        selected = selectedSubgroups.isNotEmpty(),
                        enabled = availableSubgroups.isNotEmpty(),
                        onClick = {
                            draftSubgroups = selectedSubgroups
                            showSubgroups = true
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                ) {
                    OutlinedTextField(
                        value = restoreText,
                        onValueChange = {
                            restoreText = it
                            restoreError = null
                        },
                        label = { Text(stringResource(R.string.tv_rdns_adv_restore_label)) },
                        singleLine = true,
                        enabled = !restoreLoading && !mutating,
                        shape = TvShapes.Medium,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submitRestore() }),
                        modifier = Modifier.weight(1f),
                        colors = TvSurfaceStyles.outlinedTextFieldColors(),
                    )
                    TvButton(
                        text = stringResource(android.R.string.paste),
                        enabled = !restoreLoading && !mutating,
                        onClick = {
                            val pasted = contextClipboard?.primaryClip
                                ?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)
                                ?.coerceToText(context)
                                ?.toString()
                                ?.trim()
                                .orEmpty()
                            if (pasted.isNotEmpty()) {
                                restoreText = pasted
                                restoreError = null
                            } else {
                                restoreError = context.getString(R.string.tv_clipboard_empty)
                            }
                        },
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TvButton(
                        text = stringResource(
                            if (restoreLoading) R.string.tv_rdns_adv_reading else R.string.brbs_restore_title,
                        ),
                        enabled = !restoreLoading && !mutating && restoreText.isNotBlank(),
                        onClick = ::submitRestore,
                    )
                    if (dirty) {
                        TvButton(
                            text = stringResource(
                                if (applying) R.string.tv_rdns_adv_applying else R.string.lbl_apply,
                            ),
                            enabled = !applying && !mutating && loadError == null,
                            onClick = {
                                if (!applying) {
                                    applyJob?.cancel()
                                    scope.launch {
                                        applying = true
                                        val applied = applySelection()
                                        applying = false
                                        if (applied) navController?.popBackStack()
                                    }
                                }
                            },
                        )
                        TvButton(
                            text = stringResource(R.string.socks5_revert),
                            enabled = !applying && !mutating && snapshot != null,
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            onClick = { showRevertConfirm = true },
                        )
                    }
                }
                restoreError?.let { InlineError(it) }
                applyError?.let { InlineError(it) }
                downloadError?.let { InlineError(it) }
                notice?.let {
                    Text(
                        text = it,
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                if (loading) {
                    Text(
                        text = stringResource(R.string.tv_rdns_loading),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                } else if (loadError != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                        InlineError(loadError.orEmpty())
                        TvButton(
                            text = stringResource(R.string.retry),
                            onClick = { loadAttempt++ },
                        )
                    }
                } else {
                    val refreshState = rows.loadState.refresh
                    if (refreshState is LoadState.Error) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                        ) {
                            InlineError(
                                refreshState.error.message ?: stringResource(R.string.tv_rdns_adv_list_load_err),
                                modifier = Modifier.weight(1f),
                            )
                            TvButton(text = stringResource(R.string.retry), onClick = { rows.retry() })
                        }
                    }

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                        contentPadding = PaddingValues(bottom = 24.dp, end = 8.dp),
                    ) {
                        if (rows.itemCount == 0 && refreshState is LoadState.NotLoading) {
                            item(key = "empty-filter") {
                                Text(
                                    text = stringResource(R.string.tv_rdns_adv_empty_filter),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 12.dp, start = 4.dp),
                                )
                            }
                        } else {
                            items(
                                count = rows.itemCount,
                                key = rows.itemKey { it.value },
                            ) { index ->
                                val tag = rows[index] ?: return@items
                                BlocklistRow(
                                    tag = tag,
                                    selected = selectedTags.contains(tag.value),
                                    mutating = mutating,
                                    onClick = { toggleTag(tag) },
                                )
                            }
                        }
                        if (rows.loadState.append is LoadState.Loading) {
                            item(key = "loading-more") {
                                Text(
                                    text = stringResource(R.string.tv_rdns_loading_more),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = TvSpacing.RowGap),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSubgroups) {
        TvSheetDialog(
            title = stringResource(R.string.tv_rdns_adv_filter_subgroup_title),
            onDismiss = { showSubgroups = false },
            confirmLabel = stringResource(R.string.lbl_apply),
            onConfirm = {
                selectedSubgroups = draftSubgroups
                showSubgroups = false
            },
            dismissLabel = stringResource(R.string.lbl_cancel),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                availableSubgroups.forEach { subgroup ->
                    TvSelectableChip(
                        label = subgroup,
                        selected = subgroup in draftSubgroups,
                        onClick = {
                            draftSubgroups = if (subgroup in draftSubgroups) {
                                draftSubgroups - subgroup
                            } else {
                                draftSubgroups + subgroup
                            }
                        },
                    )
                }
                TvButton(
                    text = stringResource(R.string.fapps_filter_clear_btn),
                    onClick = { draftSubgroups = emptySet() },
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    pendingRestore?.let { candidate ->
        RulesConfirmDialog(
            title = stringResource(R.string.tv_rdns_adv_replace_title),
            message = stringResource(R.string.tv_rdns_adv_replace_msg_fmt, candidate.tags.size),
            confirmLabel = stringResource(R.string.brbs_restore_title),
            onConfirm = { confirmRestore(candidate) },
            onDismiss = { pendingRestore = null },
        )
    }

    if (showRevertConfirm) {
        RulesConfirmDialog(
            title = stringResource(R.string.tv_rdns_adv_revert_title),
            message = stringResource(R.string.tv_rdns_adv_revert_msg),
            confirmLabel = stringResource(R.string.socks5_revert),
            onConfirm = ::revertChanges,
            onDismiss = { showRevertConfirm = false },
        )
    }

    if (showBackConfirm) {
        RulesConfirmDialog(
            title = stringResource(R.string.rt_dialog_title),
            message = stringResource(R.string.rt_dialog_message),
            confirmLabel = stringResource(R.string.lbl_apply),
            onConfirm = {
                if (!applying) {
                    applyJob?.cancel()
                    scope.launch {
                        applying = true
                        val applied = applySelection()
                        applying = false
                        showBackConfirm = false
                        if (applied || !hasTunnel) navController?.popBackStack()
                    }
                }
            },
            onDismiss = { showBackConfirm = false },
            neutralLabel = stringResource(R.string.rt_dialog_neutral),
            onNeutral = {
                showBackConfirm = false
                navController?.popBackStack()
            },
            dismissLabel = stringResource(R.string.notif_dialog_pause_dialog_negative),
            confirmDestructive = false,
        )
    }
}

private const val APPLY_DEBOUNCE_MS = 250L

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun BlocklistRow(
    tag: RethinkRemoteFileTag,
    selected: Boolean,
    mutating: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = { if (!mutating) onClick() },
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.selectableRowColors(selected = selected),
        border = TvSurfaceStyles.interactiveBorder(
            restingColor = if (selected) TvColors.Border else TvColors.BorderVariant,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(74.dp)
            .alpha(if (mutating) 0.72f else 1f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = TvSpacing.ContentHorizontal, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = tag.vname,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = listOf(tag.group, tag.subg).filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (selected) {
                        LocalContentColor.current.copy(alpha = 0.8f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(TvSpacing.IconTextGap))
            androidx.tv.material3.Surface(
                shape = TvShapes.ExtraSmall,
                colors = SurfaceDefaults.colors(
                    containerColor = if (selected) TvColors.SuccessContainer
                    else TvColors.SurfaceContainerHighest,
                    contentColor = if (selected) TvColors.Success
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) {
                Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                    Text(
                        text = stringResource(if (selected) R.string.rt_filter_parent_selected else R.string.lbl_off),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun InlineError(message: String, modifier: Modifier = Modifier) {
    Text(
        text = message,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}
