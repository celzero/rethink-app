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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.paging.LoadState
import androidx.paging.cachedIn
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.database.RethinkRemoteFileTag
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.RethinkBlocklistManager.RethinkBlocklistType
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.tv.ui.rules.RulesConfirmDialog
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
    val appScope = koinInject<CoroutineScope>()
    val scope = rememberCoroutineScope()
    val serialDispatcher = remember { Dispatchers.IO.limitedParallelism(1) }

    var loadAttempt by remember { mutableStateOf(0) }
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
                ?: "Could not load the current blocklist selection. Start Rethink and retry."
        } else {
            snapshot = loaded
            selectedTags = loaded.currentTags
            val needsApply = RdnsAdvancedBlocklistStore.applyPending
            dirty = needsApply
            if (needsApply) RdnsAdvancedBlocklistStore.applyPending = true
        }
        loading = false
    }

    LaunchedEffect(Unit) {
        val result = runCatching {
            withContext(Dispatchers.IO) { RdnsAdvancedBlocklistStore.subgroups() }
        }
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        result.getOrNull()?.let { availableSubgroups = it }
    }

    LaunchedEffect(query) {
        delay(250)
        debouncedQuery = query.trim()
    }

    val pagingFlow = remember(debouncedQuery, selectedOnly, selectedSubgroups) {
        RdnsAdvancedBlocklistStore
            .page(debouncedQuery, selectedOnly, selectedSubgroups)
            .cachedIn(scope)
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
            if (applied) {
                dirty = false
                applyError = null
                RdnsAdvancedBlocklistStore.applyPending = false
                if (successNotice != null) notice = successNotice
            } else {
                dirty = true
                RdnsAdvancedBlocklistStore.applyPending = true
                applyError = result.exceptionOrNull()?.message
                    ?: "Could not apply the selection. Start Rethink and try again."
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
                    ?: "Could not update the blocklist selection."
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
            restoreError = "Start Rethink to restore blocklists."
            return
        }
        val stamp = extractRdnsStamp(restoreText)
        if (stamp == null) {
            restoreError = "Not a valid rethinkdns.com link or stamp."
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
                    result.exceptionOrNull()?.message ?: "Could not read the blocklist stamp."
                tags.isNullOrEmpty() -> restoreError =
                    "Nothing to restore: the stamp is empty or unreadable."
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
                    RdnsAdvancedBlocklistStore.replaceTags(candidate.tags)
                    RdnsAdvancedBlocklistStore.selectedTags()
                }
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val next = result.getOrNull()
            if (next == null) {
                restoreError = result.exceptionOrNull()?.message
                    ?: "Could not restore the blocklist selection."
            } else {
                selectedTags = next
                dirty = true
                applyError = null
                RdnsAdvancedBlocklistStore.applyPending = true
                scheduleApply(successNotice = "Blocklists restored")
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
                    ?: "Could not restore the previous blocklist selection."
            }
            mutating = false
        }
    }

    BackHandler(
        enabled = dirty && !showBackConfirm && !showRevertConfirm &&
            pendingRestore == null && !showSubgroups && !mutating && !applying,
    ) {
        showBackConfirm = true
    }

    TvScreenScaffold(
        title = "Advanced RDNS blocklists",
        subtitle = "Choose individual blocklists and restore a selection from a stamp.",
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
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
                    label = { Text("Restore from link or stamp") },
                    singleLine = true,
                    enabled = !restoreLoading && !mutating,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submitRestore() }),
                    modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = MaterialTheme.colorScheme.onSurface,
                        unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                        cursorColor = MaterialTheme.colorScheme.primary,
                    ),
                )
                TvButton(
                    text = if (restoreLoading) "Reading…" else "Restore",
                    enabled = !restoreLoading && !mutating && restoreText.isNotBlank(),
                    onClick = ::submitRestore,
                )
            }
            restoreError?.let { InlineError(it) }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search blocklists") },
                    singleLine = true,
                    enabled = loadError == null,
                    modifier = Modifier.weight(1f),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = MaterialTheme.colorScheme.onSurface,
                        unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                        cursorColor = MaterialTheme.colorScheme.primary,
                    ),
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
                    label = if (selectedSubgroups.isEmpty()) "Subgroups" else
                        "Subgroups (${selectedSubgroups.size})",
                    selected = selectedSubgroups.isNotEmpty(),
                    enabled = availableSubgroups.isNotEmpty(),
                    onClick = {
                        draftSubgroups = selectedSubgroups
                        showSubgroups = true
                    },
                )
            }

            val caption = if (selectedSubgroups.isEmpty()) {
                stringResource(R.string.rt_filter_desc, rows.itemCount.toString())
                    .replace("<u>", "")
                    .replace("</u>", "")
            } else {
                stringResource(
                    R.string.rt_filter_desc_subgroups,
                    rows.itemCount.toString(),
                    stringResource(R.string.lbl_all),
                    selectedSubgroups.sorted().joinToString(),
                ).replace("<u>", "").replace("</u>", "")
            }
            Text(
                text = caption,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            if (loading) {
                Text(
                    text = "Loading blocklists…",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyLarge,
                )
            } else if (loadError != null) {
                Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                    InlineError(loadError.orEmpty())
                    TvButton(
                        text = "Retry",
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
                            refreshState.error.message ?: "Could not load blocklists.",
                            modifier = Modifier.weight(1f),
                        )
                        TvButton(text = "Retry", onClick = { rows.retry() })
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    contentPadding = PaddingValues(bottom = TvSpacing.RowGap),
                ) {
                    items(
                        count = rows.itemCount,
                        key = rows.itemKey { it.value },
                    ) { index ->
                        val tag = rows[index] ?: return@items
                        BlocklistRow(
                            tag = tag,
                            selected = selectedTags.contains(tag.value),
                            enabled = !mutating,
                            onClick = { toggleTag(tag) },
                        )
                    }
                    if (rows.loadState.append is LoadState.Loading) {
                        item(key = "loading-more") {
                            Text(
                                text = "Loading more blocklists…",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = TvSpacing.RowGap),
                            )
                        }
                    }
                }
            }

            applyError?.let { InlineError(it) }
            notice?.let {
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
            ) {
                TvButton(
                    text = if (applying) "Applying…" else stringResource(R.string.lbl_apply),
                    enabled = dirty && !applying && !mutating && loadError == null,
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
                    text = "Revert",
                    enabled = dirty && !applying && !mutating && snapshot != null,
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    onClick = { showRevertConfirm = true },
                )
            }
        }
    }

    if (showSubgroups) {
        TvSheetDialog(
            title = "Filter by subgroup",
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
                    text = "Clear",
                    onClick = { draftSubgroups = emptySet() },
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    pendingRestore?.let { candidate ->
        RulesConfirmDialog(
            title = "Replace current blocklists?",
            message = "This replaces your current selection with ${candidate.tags.size} blocklists.",
            confirmLabel = "Restore",
            onConfirm = { confirmRestore(candidate) },
            onDismiss = { pendingRestore = null },
        )
    }

    if (showRevertConfirm) {
        RulesConfirmDialog(
            title = "Revert blocklists?",
            message = "Changes you made will be discarded.",
            confirmLabel = "Revert",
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
                        if (applied) navController?.popBackStack()
                    }
                }
            },
            onDismiss = { showBackConfirm = false },
            neutralLabel = stringResource(R.string.rt_dialog_neutral),
            onNeutral = { showBackConfirm = false },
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
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.rowColors(),
        modifier = Modifier
            .fillMaxWidth()
            .height(84.dp),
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
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = listOf(tag.group, tag.subg).filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(TvSpacing.IconTextGap))
            androidx.tv.material3.Surface(
                shape = TvShapes.Pill,
                colors = SurfaceDefaults.colors(
                    containerColor = if (selected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surface,
                    contentColor = if (selected) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) {
                Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                    Text(
                        text = if (selected) "Selected" else "Not selected",
                        style = MaterialTheme.typography.labelMedium,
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
