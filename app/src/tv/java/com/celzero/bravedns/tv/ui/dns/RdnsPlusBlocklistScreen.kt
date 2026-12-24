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

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.celzero.bravedns.R
import com.celzero.bravedns.customdownloader.RemoteBlocklistCoordinator
import com.celzero.bravedns.database.RemoteBlocklistPacksMap
import com.celzero.bravedns.download.AppDownloadManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

/** One display row: a pack plus whether its group header must show. */
private data class RdnsPackRow(val pack: RemoteBlocklistPacksMap, val showHeader: Boolean)

private sealed interface RdnsPlusUiState {
    data object Loading : RdnsPlusUiState
    data object Downloading : RdnsPlusUiState

    // blocklists missing; download not running (failed, cancelled or never attempted)
    data object NeedsDownload : RdnsPlusUiState
    data class Ready(val rows: List<RdnsPackRow>) : RdnsPlusUiState
}

/**
 * TV counterpart of the phone's RDNS Plus blocklist screen's simple
 * "packs" view, paired with [RdnsAdvancedBlocklistScreen] via an inline
 * `Simple packs | Advanced lists` segmented header.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RdnsPlusBlocklistScreen(navController: NavController? = null) {
    val context = koinInject<android.content.Context>()
    val appDownloadManager = koinInject<AppDownloadManager>()
    val persistentState = koinInject<PersistentState>()
    val appScope = koinInject<CoroutineScope>()
    val scope = rememberCoroutineScope()
    var isMounted by remember { mutableStateOf(true) }
    DisposableEffect(Unit) {
        onDispose { isMounted = false }
    }

    var downloadError by remember { mutableStateOf<String?>(null) }
    var applyError by remember { mutableStateOf<String?>(null) }
    var updateNotice by remember { mutableStateOf<String?>(null) }
    var versionLabel by remember { mutableStateOf<String?>(null) }
    var updateAvailable by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    // set by an explicit cancel: suppresses the auto-download until the
    // user asks for a retry or re-download
    var suppressed by remember { mutableStateOf(false) }
    var uiState by remember { mutableStateOf<RdnsPlusUiState>(RdnsPlusUiState.Loading) }

    // Check active downloads BEFORE hasBlocklists() so an explicit
    // "Re-download" or "Update" transitions cleanly into Downloading
    // even while previous blocklist files exist on disk.
    fun refreshState() {
        scope.launch(Dispatchers.IO) {
            val s = when {
                RdnsPlusBlocklistStore.isDownloadActive() -> RdnsPlusUiState.Downloading
                RdnsPlusBlocklistStore.hasBlocklists() -> {
                    RdnsPlusUiState.Ready(buildPackRows(RdnsPlusBlocklistStore.packs()))
                }
                else -> RdnsPlusUiState.NeedsDownload
            }
            val vLabel = RdnsPlusBlocklistStore.versionLabel()
            val updAvail = RdnsPlusBlocklistStore.updateAvailable()
            withContext(Dispatchers.Main) {
                uiState = s
                versionLabel = vLabel
                updateAvailable = updAvail
            }
        }
    }

    LaunchedEffect(Unit) { refreshState() }

    // Selection state, decoded from the endpoint URL stamp on first Ready.
    val selectedTags = remember { mutableStateOf(setOf<Int>()) }
    var selectionInitialized by remember { mutableStateOf(false) }
    val blocklistSerial = RdnsPlusBlocklistStore.serialDispatcher
    LaunchedEffect(uiState) {
        if (uiState is RdnsPlusUiState.Ready) {
            withContext(blocklistSerial) {
                if (!selectionInitialized) {
                    val tags = RdnsPlusBlocklistStore.initialTags()
                    val fallbackDbTags = if (tags == null) {
                        RdnsPlusBlocklistStore.selectedTags()
                    } else {
                        null
                    }
                    withContext(Dispatchers.Main) {
                        if (tags != null) {
                            selectedTags.value = tags
                            selectionInitialized = true
                        } else if (fallbackDbTags != null) {
                            selectedTags.value = fallbackDbTags
                        }
                    }
                }
            }
        }
    }

    // D5: check-for-update status, mirroring the phone's observer.
    val requiredStatus by appDownloadManager.downloadRequired.observeAsState()
    LaunchedEffect(requiredStatus) {
        val st = requiredStatus ?: return@LaunchedEffect
        when (st) {
            AppDownloadManager.DownloadManagerStatus.NOT_AVAILABLE -> {
                updateNotice = context.getString(R.string.blocklist_not_available_toast)
                appDownloadManager.downloadRequired.postValue(
                    AppDownloadManager.DownloadManagerStatus.NOT_STARTED,
                )
            }
            AppDownloadManager.DownloadManagerStatus.NOT_REQUIRED -> {
                updateNotice = context.getString(R.string.blocklist_update_check_not_required)
                appDownloadManager.downloadRequired.postValue(
                    AppDownloadManager.DownloadManagerStatus.NOT_STARTED,
                )
            }
            AppDownloadManager.DownloadManagerStatus.FAILURE -> {
                updateNotice = context.getString(R.string.blocklist_update_check_failure)
                appDownloadManager.downloadRequired.postValue(
                    AppDownloadManager.DownloadManagerStatus.NOT_STARTED,
                )
            }
            AppDownloadManager.DownloadManagerStatus.SUCCESS -> {
                updateNotice = context.getString(R.string.rt_chip_update_available)
                updateAvailable = true
                appDownloadManager.downloadRequired.postValue(
                    AppDownloadManager.DownloadManagerStatus.NOT_STARTED,
                )
            }
            else -> {}
        }
    }

    // downloadState is a sticky, process-wide LiveData; Error/Success left
    // over from an earlier screen must be reconciled, not re-delivered.
    val downloadState by appDownloadManager.downloadState.observeAsState()
    LaunchedEffect(downloadState) {
        when (val s = downloadState) {
            is AppDownloadManager.DownloadState.Success -> {
                if (s.type.isLocal()) {
                    appDownloadManager.resetDownloadState()
                } else {
                    downloadError = null
                    updateNotice = context.getString(R.string.tv_rdns_updated)
                    appDownloadManager.resetDownloadState()
                    refreshState()
                }
            }
            is AppDownloadManager.DownloadState.Error -> {
                if (s.type.isLocal()) {
                    appDownloadManager.resetDownloadState()
                } else {
                    downloadError = s.reason
                    appDownloadManager.resetDownloadState()
                    refreshState()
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
                uiState = RdnsPlusUiState.Downloading
                return@LaunchedEffect
            }
            val terminal = list.sortedBy { it.generation }.lastOrNull { it.state.isFinished }
            if (terminal != null &&
                (terminal.state == WorkInfo.State.FAILED ||
                    terminal.state == WorkInfo.State.CANCELLED) &&
                !suppressed
            ) {
                downloadError = persistentState.lastDownloadFailureReason
                    .ifBlank { context.getString(R.string.tv_rdns_download_failed) }
                WorkManager.getInstance(context).pruneWork()
            } else if (terminal?.state == WorkInfo.State.SUCCEEDED) {
                downloadError = null
                WorkManager.getInstance(context).pruneWork()
            }
        }
        refreshState()
    }

    // Auto-start the first-run download unless the previous attempt
    // failed or the user cancelled.
    LaunchedEffect(uiState, downloadError, suppressed) {
        if (uiState is RdnsPlusUiState.NeedsDownload &&
            downloadError == null && !busy && !suppressed
        ) {
            busy = true
            val started = withContext(Dispatchers.IO) { RdnsPlusBlocklistStore.startDownload() }
            busy = false
            if (started) uiState = RdnsPlusUiState.Downloading
        }
    }

    var applyJob by remember { mutableStateOf<Job?>(null) }
    var dirty by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }

    suspend fun applyNow(): Boolean {
        return withContext(blocklistSerial) {
            val tags = withContext(Dispatchers.Main) { selectedTags.value }
            val ok = RdnsPlusBlocklistStore.apply(tags, activateEndpoint = true)
            withContext(Dispatchers.Main) {
                persistentState.rdnsPlusApplyPending = !ok
                if (isMounted && ok) {
                    dirty = false
                    applyError = null
                }
            }
            ok
        }
    }

    fun scheduleApply(immediate: Boolean = false) {
        applyJob?.cancel()
        applyJob = appScope.launch {
            if (!immediate) delay(APPLY_DEBOUNCE_MS)
            applyNow()
        }
    }

    fun togglePack(row: RdnsPackRow, selected: Boolean) {
        selectionInitialized = true
        appScope.launch(blocklistSerial) {
            RdnsPlusBlocklistStore.ensureRethinkPlusActive()
            val tags = RdnsPlusBlocklistStore.toggle(row.pack.blocklistIds, selected)
            withContext(Dispatchers.Main) {
                persistentState.rdnsPlusApplyPending = true
                if (isMounted) {
                    selectedTags.value = tags
                    dirty = true
                    applyError = null
                }
                scheduleApply()
            }
        }
    }

    LaunchedEffect(selectionInitialized) {
        if (selectionInitialized && persistentState.rdnsPlusApplyPending) {
            scheduleApply(immediate = true)
        }
    }

    val vpnStatus by VpnController.connectionStatus.observeAsState()
    val hasTunnel = remember(vpnStatus) { VpnController.hasTunnel() }
    LaunchedEffect(vpnStatus, dirty) {
        if (dirty && VpnController.hasTunnel()) scheduleApply()
    }

    BackHandler(enabled = dirty) {
        if (applying) return@BackHandler
        applyJob?.cancel()
        if (!VpnController.hasTunnel()) {
            persistentState.rdnsPlusApplyPending = true
            Utilities.showToastUiCentered(
                context,
                context.getString(R.string.tv_rdns_saved_locally),
                Toast.LENGTH_LONG,
            )
            navController?.popBackStack()
        } else {
            scope.launch {
                applying = true
                val ok = applyNow()
                applying = false
                if (ok) {
                    navController?.popBackStack()
                } else {
                    applyError = context.getString(R.string.tv_rdns_plus_apply_error)
                    Utilities.showToastUiCentered(
                        context,
                        context.getString(R.string.tv_rdns_plus_apply_error_saved),
                        Toast.LENGTH_LONG,
                    )
                }
            }
        }
    }

    val vpnHint = if (hasTunnel) "" else stringResource(R.string.tv_rdns_start_to_apply_suffix)
    val selectedCount = (uiState as? RdnsPlusUiState.Ready)?.rows?.count { r ->
        selectedTags.value.containsAll(r.pack.blocklistIds)
    } ?: 0

    fun switchToAdvanced() {
        if (applying) return
        if (dirty) {
            applyJob?.cancel()
            scheduleApply(immediate = true)
        }
        navController?.navigate("dns/rdns-plus/advanced") {
            popUpTo("dns/rdns-plus") { inclusive = true }
            launchSingleTop = true
        }
    }

    TvScreenScaffold(
        title = stringResource(R.string.tv_rdns_title),
        subtitle = when (val s = uiState) {
            is RdnsPlusUiState.Ready ->
                stringResource(R.string.tv_rdns_plus_subtitle_fmt, s.rows.size, selectedCount, vpnHint)
            RdnsPlusUiState.Downloading ->
                stringResource(R.string.notif_download_content_text)
            RdnsPlusUiState.NeedsDownload -> stringResource(R.string.tv_rdns_not_available)
            RdnsPlusUiState.Loading -> stringResource(R.string.tv_rdns_loading)
        },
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
                    isAdvanced = false,
                    onSelectSimple = {},
                    onSelectAdvanced = ::switchToAdvanced,
                    version = versionLabel,
                    updateAvailable = updateAvailable,
                    busy = busy || uiState is RdnsPlusUiState.Downloading,
                    onCheck = {
                        downloadError = null
                        updateNotice = null
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            RdnsPlusBlocklistStore.checkUpdate()
                            withContext(Dispatchers.Main) { busy = false }
                        }
                    },
                    onUpdate = {
                        suppressed = false
                        downloadError = null
                        updateNotice = null
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            val started = RdnsPlusBlocklistStore.download(update = true)
                            withContext(Dispatchers.Main) {
                                busy = false
                                if (started) {
                                    uiState = RdnsPlusUiState.Downloading
                                } else {
                                    updateNotice =
                                        context.getString(R.string.blocklist_update_check_not_required)
                                }
                            }
                        }
                    },
                    onRedownload = {
                        suppressed = false
                        downloadError = null
                        updateNotice = null
                        busy = true
                        scope.launch(Dispatchers.IO) {
                            val started = RdnsPlusBlocklistStore.download(update = false)
                            withContext(Dispatchers.Main) {
                                busy = false
                                if (started) {
                                    uiState = RdnsPlusUiState.Downloading
                                } else {
                                    updateNotice =
                                        context.getString(R.string.blocklist_update_check_failure)
                                }
                            }
                        }
                    },
                )

                val bannerText = applyError ?: downloadError ?: updateNotice
                if (!bannerText.isNullOrBlank() && uiState is RdnsPlusUiState.Ready) {
                    Text(
                        text = bannerText,
                        color = if (applyError != null || downloadError != null) {
                            TvColors.Error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }

                when (val s = uiState) {
                    RdnsPlusUiState.Loading -> {
                        Text(
                            text = stringResource(R.string.tv_rdns_loading),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    RdnsPlusUiState.Downloading -> {
                        DownloadStatusView(
                            message = stringResource(R.string.notif_download_content_text),
                            error = downloadError,
                            showCancel = true,
                            busy = busy,
                            onCancel = {
                                suppressed = true
                                RdnsPlusBlocklistStore.cancelDownload()
                                appDownloadManager.resetDownloadState()
                                refreshState()
                            },
                        )
                    }
                    RdnsPlusUiState.NeedsDownload -> {
                        DownloadStatusView(
                            message = stringResource(R.string.tv_rdns_not_available),
                            error = downloadError,
                            showCancel = false,
                            busy = busy,
                            onRetry = {
                                downloadError = null
                                suppressed = false
                                busy = true
                                scope.launch(Dispatchers.IO) {
                                    val started = RdnsPlusBlocklistStore.startDownload()
                                    withContext(Dispatchers.Main) {
                                        busy = false
                                        if (started) uiState = RdnsPlusUiState.Downloading
                                        else refreshState()
                                    }
                                }
                            },
                        )
                    }
                    is RdnsPlusUiState.Ready -> {
                        if (s.rows.isEmpty()) {
                            Text(
                                text = stringResource(R.string.tv_rdns_plus_empty),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 12.dp),
                            )
                        } else {
                            PackList(
                                rows = s.rows,
                                selectedTags = selectedTags.value,
                                onToggle = ::togglePack,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

private const val APPLY_DEBOUNCE_MS = 750L

/**
 * Shared top toolbar for [RdnsPlusBlocklistScreen] and [RdnsAdvancedBlocklistScreen]:
 * segmented `Simple packs | Advanced lists` mode switch on the left, version badge
 * and `Check updates` / `Update` / `Re-download` pills on the right.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun RdnsBlocklistModeToolbar(
    isAdvanced: Boolean,
    onSelectSimple: () -> Unit,
    onSelectAdvanced: () -> Unit,
    version: String?,
    updateAvailable: Boolean,
    busy: Boolean,
    onCheck: () -> Unit,
    onUpdate: () -> Unit,
    onRedownload: () -> Unit,
) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Large,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Large),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
            // Segmented Simple | Advanced switch
            Row(
                modifier = Modifier
                    .background(TvColors.SurfaceContainerLow, TvShapes.Small)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TvSelectableChip(
                    label = stringResource(R.string.rt_list_simple_btn_txt),
                    selected = !isAdvanced,
                    onClick = onSelectSimple,
                )
                TvSelectableChip(
                    label = stringResource(R.string.lbl_advanced),
                    selected = isAdvanced,
                    onClick = onSelectAdvanced,
                )
            }

            if (version != null) {
                Box(
                    modifier = Modifier
                        .background(TvColors.SurfaceContainer, TvShapes.ExtraSmall)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = version,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            if (updateAvailable) {
                TvSelectableChip(
                    label = stringResource(R.string.tv_rdns_update),
                    selected = true,
                    enabled = !busy,
                    onClick = onUpdate,
                )
            } else {
                TvSelectableChip(
                    label = stringResource(R.string.rt_chip_check_update),
                    selected = false,
                    enabled = !busy,
                    onClick = onCheck,
                )
            }

            TvSelectableChip(
                label = stringResource(if (busy) R.string.tv_rdns_downloading else R.string.rt_re_download),
                selected = false,
                enabled = !busy,
                onClick = onRedownload,
            )
        }
    }
}

private fun buildPackRows(packs: List<RemoteBlocklistPacksMap>): List<RdnsPackRow> {
    return packs.mapIndexed { i, p ->
        RdnsPackRow(p, i == 0 || packs[i - 1].group != p.group)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun DownloadStatusView(
    message: String,
    error: String?,
    showCancel: Boolean,
    busy: Boolean,
    onCancel: () -> Unit = {},
    onRetry: () -> Unit = {},
) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Panel,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Panel),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(TvSpacing.ContentHorizontal),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
            Text(
                text = message,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleMedium,
            )
            if (!error.isNullOrBlank()) {
                Text(
                    text = error,
                    color = TvColors.Error,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                if (showCancel) {
                    TvSelectableChip(
                        label = stringResource(R.string.lbl_cancel),
                        selected = false,
                        enabled = !busy,
                        onClick = onCancel,
                    )
                } else {
                    TvSelectableChip(
                        label = stringResource(R.string.retry),
                        selected = false,
                        enabled = !busy,
                        onClick = onRetry,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PackList(
    rows: List<RdnsPackRow>,
    selectedTags: Set<Int>,
    onToggle: (RdnsPackRow, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        contentPadding = PaddingValues(bottom = 32.dp, end = 8.dp),
        modifier = modifier,
    ) {
        items(rows, key = { it.pack.pack + "/" + it.pack.level }) { row ->
            val selected = selectedTags.containsAll(row.pack.blocklistIds)
            if (row.showHeader) {
                GroupHeader(group = row.pack.group)
            }
            PackRow(
                pack = row.pack,
                selected = selected,
                onToggle = { onToggle(row, !selected) },
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun GroupHeader(group: String) {
    val blockType = blockTypeFor(group) ?: return
    Column(modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)) {
        SettingSectionHeader(text = stringResource(blockType.label))
        Spacer(Modifier.height(2.dp))
        Text(
            text = stringResource(blockType.desc),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PackRow(
    pack: RemoteBlocklistPacksMap,
    selected: Boolean,
    onToggle: () -> Unit,
) {
    Surface(
        onClick = onToggle,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.selectableRowColors(selected = selected),
        border = TvSurfaceStyles.interactiveBorder(
            restingColor = if (selected) TvColors.Border else TvColors.BorderVariant,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(78.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = TvSpacing.ContentHorizontal, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LevelDot(level = pack.level)
            Spacer(Modifier.width(TvSpacing.GroupGap))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = pack.pack.replaceFirstChar(Char::titlecase),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(
                        R.string.rsv_blocklist_count_text,
                        pack.blocklistIds.size.toString(),
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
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
            StatePill(selected = selected)
        }
    }
}

/** Trailing state pill for [PackRow]: the pack's on/off selection. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun StatePill(selected: Boolean) {
    val container: Color = if (selected) TvColors.SuccessContainer else TvColors.SurfaceContainerHighest
    val content: Color = if (selected) TvColors.Success else MaterialTheme.colorScheme.onSurfaceVariant
    androidx.tv.material3.Surface(
        shape = TvShapes.ExtraSmall,
        colors = SurfaceDefaults.colors(containerColor = container),
    ) {
        Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
            Text(
                text = stringResource(if (selected) R.string.lbl_on else R.string.lbl_off),
                color = content,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** Pack aggressiveness cue (0 gray, 1 green, 2 red) — phone parity. */
@Composable
private fun LevelDot(level: Int) {
    val color = when (level) {
        1 -> TvColors.Success
        2 -> TvColors.Error
        else -> TvColors.OnSurfaceVariant
    }
    Box(
        modifier = Modifier
            .size(10.dp)
            .background(color, CircleShape),
    )
}

private fun blockTypeFor(group: String): RethinkBlocklistManager.RethinkBlockType? {
    return when {
        group.equals(RethinkBlocklistManager.PARENTAL_CONTROL.name, true) ->
            RethinkBlocklistManager.PARENTAL_CONTROL
        group.equals(RethinkBlocklistManager.SECURITY.name, true) ->
            RethinkBlocklistManager.SECURITY
        group.equals(RethinkBlocklistManager.PRIVACY.name, true) ->
            RethinkBlocklistManager.PRIVACY
        else -> null
    }
}
