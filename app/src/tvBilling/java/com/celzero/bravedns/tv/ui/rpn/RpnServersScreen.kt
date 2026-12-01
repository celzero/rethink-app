/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.rpn

import android.content.Context
import android.net.Uri
import android.widget.Toast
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import com.celzero.bravedns.R
import com.celzero.bravedns.database.CountryConfig
import com.celzero.bravedns.database.CountryConfigRepository
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.rpnproxy.RpnProxyManager.AUTO_SERVER_ID
import com.celzero.bravedns.service.BraveVPNService
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import androidx.tv.material3.Text
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.viewmodel.ServerSelectionViewModel
import com.celzero.firestack.backend.Backend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "RpnTvServers"

/** Same cap and identity rules as the phone ServerSelectionFragment. */
private const val MAX_SELECTIONS = RpnProxyManager.MAX_WIN_SERVERS
private const val REGISTRATION_TIMEOUT_MS = 20_000L
private const val REGISTRATION_POLL_MS = 1_500L
private const val PENDING_TUNNEL_TIMEOUT_MS = 10_000L
private const val PENDING_TUNNEL_POLL_MS = 1_500L
private const val START_TUNNEL_TIMEOUT_MS = 20_000L
private const val START_TUNNEL_POLL_MS = 500L

/** One selectable city (endpoint key) — the TV unit of server selection. */
private data class CityRow(
    val cc: String,
    val countryName: String,
    val flagEmoji: String,
    val key: String,
    val city: String,
    val load: Int,
    val link: Int,
    val isEnabled: Boolean,
    val isPendingTunnel: Boolean,
)

private data class CountryRow(
    val cc: String,
    val countryName: String,
    val flagEmoji: String,
    val isFavourite: Boolean,
    val isEnabled: Boolean,
    val cities: List<CityRow>,
)

private data class ServersUi(
    val proxyStopped: Boolean,
    val hasTunnel: Boolean,
    val auto: CityRow?,
    val selected: List<CityRow>,
    val countries: List<CountryRow>,
    val frequentCcs: List<String>,
    val relayOn: Int,
    val relayTotal: Int,
    val autoAutomation: Boolean,
    val expiryMs: Long,
) {
    val selectedCount: Int get() = selected.size
    val relayAll: Boolean get() = relayTotal > 0 && relayOn == relayTotal
}

/** Full-list states, mirroring the phone screen's error / empty cards. */
private sealed interface ServersState {
    data object Loading : ServersState
    data class Ready(val ui: ServersUi) : ServersState
    data object Registering : ServersState
    data object NoTunnel : ServersState
    data object FetchError : ServersState
    data object Empty : ServersState
    data object StoppedEmpty : ServersState
}

private enum class LoadTier(val label: String, val range: IntRange?) {
    ANY("Any", null),
    LOW("40% or less", 1..40),
    MEDIUM("41 - 80%", 41..80),
    HIGH("Over 80%", 81..Int.MAX_VALUE),
}

private data class ServersFilter(
    val query: String = "",
    val tier: LoadTier = LoadTier.ANY,
    val minSpeed: Int = 0,
    val favouritesOnly: Boolean = false,
) {
    fun isEmpty(): Boolean =
        query.isBlank() && tier == LoadTier.ANY && minSpeed == 0 && !favouritesOnly
}

/**
 * TV counterpart of `ServerSelectionFragment`: RPN start/stop, the
 * recovery cards (VPN stopped / fetch error / empty), country-to-city
 * server selection with search, filters, favourites and frequent chips,
 * the relay-all toggle, the server-removed notice and the RPN reset
 * flow. Selection, relay and reset all go through the same
 * [RpnProxyManager] calls as the phone screen.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnServersScreen(navController: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val vm: ServerSelectionViewModel = viewModel()
    val countryRepo = koinInject<CountryConfigRepository>()

    var reloadKey by remember { mutableIntStateOf(0) }
    var busyKeys by remember { mutableStateOf(setOf<String>()) }
    var toggleInFlight by remember { mutableStateOf(false) }
    var relayInFlight by remember { mutableStateOf(false) }
    var pendingRelayTarget by remember { mutableStateOf<Boolean?>(null) }
    var expandedCcs by remember { mutableStateOf(setOf<String>()) }
    var filter by remember { mutableStateOf(ServersFilter()) }
    var showFilter by remember { mutableStateOf(false) }
    var pendingRemove by remember { mutableStateOf<CityRow?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    var resetInProgress by remember { mutableStateOf(false) }
    var removedNotice by remember { mutableStateOf<List<CountryConfig>?>(null) }
    var waitingTunnel by remember { mutableStateOf(false) }
    val startFocus = remember { FocusRequester() }

    val vpnState by VpnController.connectionStatus.observeAsState()

    val state by produceState<ServersState>(ServersState.Loading, reloadKey, vpnState) {
        value = ServersState.Loading
        value = loadServersUi(retryFetch = false, countryRepo) { value = it }
    }

    // Re-derive on re-entry, like the phone's onResume redrive.
    LaunchedEffect(Unit) { reloadKey++ }

    // Server-removed notice: the manager emits when a refresh drops a
    // selected location; also poll once per entry (the shared flow has
    // no replay, so a removal while this screen is closed is only
    // observable through refreshWinServers).
    LaunchedEffect(Unit) {
        RpnProxyManager.serverRemovedEvent.collect { removed ->
            if (removed.isNotEmpty() && removedNotice == null) {
                removedNotice = removed
                reloadKey++
            }
        }
    }
    LaunchedEffect(Unit) {
        val removed = withContext(Dispatchers.IO) {
            runCatching {
                if (RpnProxyManager.isRpnActive()) RpnProxyManager.refreshWinServers().second
                else emptyList()
            }.getOrDefault(emptyList())
        }
        if (removed.isNotEmpty() && removedNotice == null) {
            removedNotice = removed
            reloadKey++
        }
    }

    LaunchedEffect(Unit) {
        vm.refreshState.collect { st ->
            when (st) {
                is ServerSelectionViewModel.RefreshState.InProgress -> {}
                is ServerSelectionViewModel.RefreshState.Done -> {
                    vm.onRefreshConsumed()
                    reloadKey++
                }
                is ServerSelectionViewModel.RefreshState.NeedsLoading -> {
                    vm.onRefreshConsumed()
                    reloadKey++
                }
                is ServerSelectionViewModel.RefreshState.NoTunnel -> {
                    vm.onRefreshConsumed()
                    tvToast(context, context.getString(R.string.ssv_toast_start_rethink))
                }
                is ServerSelectionViewModel.RefreshState.Idle -> {}
            }
        }
    }

    LaunchedEffect(Unit) {
        vm.resetState.collect { st ->
            when (st) {
                is ServerSelectionViewModel.ResetState.InProgress -> resetInProgress = true
                is ServerSelectionViewModel.ResetState.Done -> {
                    vm.onResetConsumed()
                    resetInProgress = false
                    when (val result = st.result) {
                        is RpnProxyManager.ResetResult.Success ->
                            tvToast(context, context.getString(R.string.rpn_restore_success))
                        is RpnProxyManager.ResetResult.Failure ->
                            tvToast(context, context.getString(R.string.rpn_restore_failure, result.reason))
                    }
                    reloadKey++
                }
                is ServerSelectionViewModel.ResetState.NoTunnel -> {
                    vm.onResetConsumed()
                    resetInProgress = false
                    tvToast(context, context.getString(R.string.ssv_toast_start_rethink))
                }
                is ServerSelectionViewModel.ResetState.Idle -> {}
            }
        }
    }

    // The FetchError card offers Reset only when the proxy itself is
    // reachable (same gate as the phone's error card).
    val resetAvailable by produceState(false, state) {
        value = if (state is ServersState.FetchError) {
            withContext(Dispatchers.IO) {
                runCatching { VpnController.testRpnProxy() }.getOrDefault(false)
            }
        } else {
            false
        }
    }

    // Tunnel-wait after "Start Rethink" on the recovery card.
    LaunchedEffect(waitingTunnel) {
        if (!waitingTunnel) return@LaunchedEffect
        val deadline = System.currentTimeMillis() + START_TUNNEL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            delay(START_TUNNEL_POLL_MS)
            if (VpnController.hasTunnel()) {
                waitingTunnel = false
                reloadKey++
                return@LaunchedEffect
            }
        }
        waitingTunnel = false
    }

    // Pending-tunnel watch for freshly added locations.
    val pendingKeys = (state as? ServersState.Ready)?.ui?.selected
        ?.filter { it.isPendingTunnel }?.map { it.key }.orEmpty()
    LaunchedEffect(pendingKeys) {
        if (pendingKeys.isEmpty()) return@LaunchedEffect
        val deadline = System.currentTimeMillis() + PENDING_TUNNEL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            delay(PENDING_TUNNEL_POLL_MS)
            val stillPending = withContext(Dispatchers.IO) {
                pendingKeys.filter {
                    runCatching { VpnController.getWinByKey(Backend.RpnWin + it) }.getOrNull() == null
                }
            }
            if (stillPending.isEmpty()) {
                reloadKey++
                return@LaunchedEffect
            }
        }
    }

    val ui = (state as? ServersState.Ready)?.ui
    val speedOptions = remember(ui) {
        ui?.countries?.flatMap { c -> c.cities.map { it.link } }?.filter { it > 0 }?.distinct()?.sorted()
            .orEmpty()
    }

    fun performRpnToggle() {
        if (toggleInFlight) return
        toggleInFlight = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) { toggleRpn() }
            toggleInFlight = false
            if (ok) {
                reloadKey++
            } else {
                tvToast(context, context.getString(R.string.something_went_wrong))
            }
        }
    }

    fun retryLoading() {
        // Phone parity: retry re-fetches the catalog through updateWinProxy,
        // then the normal reload path re-derives the states.
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { RpnProxyManager.updateWinProxy() }
            }
            reloadKey++
        }
    }

    fun selectCity(row: CityRow) {
        val current = ui ?: return
        if (current.proxyStopped) {
            tvToast(context, context.getString(R.string.server_settings_proxy_stopped))
            return
        }
        if (row.key in busyKeys) return
        if (current.selected.any { it.key == row.key }) {
            tvToast(
                context,
                context.getString(
                    R.string.two_argument_colon,
                    row.city,
                    context.getString(R.string.rt_filter_parent_selected),
                ),
            )
            return
        }
        if (current.selectedCount >= MAX_SELECTIONS) {
            tvToast(context, context.getString(R.string.server_selection_max_reached, MAX_SELECTIONS))
            return
        }
        busyKeys = busyKeys + row.key
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { RpnProxyManager.enableWinServer(row.key) }
                    .getOrDefault(Pair(false, "error"))
            }
            busyKeys = busyKeys - row.key
            if (!res.first) {
                tvToast(
                    context,
                    context.getString(
                        R.string.two_argument_colon,
                        context.getString(R.string.ping_status_failed),
                        res.second,
                    ),
                )
            }
            reloadKey++
        }
    }

    fun deselectCity(row: CityRow) {
        if (row.key in busyKeys) return
        busyKeys = busyKeys + row.key
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { RpnProxyManager.disableWinServer(row.key) }
                    .getOrDefault(Pair(false, "error"))
            }
            busyKeys = busyKeys - row.key
            if (!res.first) {
                tvToast(
                    context,
                    context.getString(
                        R.string.two_argument_colon,
                        context.getString(R.string.ping_status_failed),
                        res.second,
                    ),
                )
            } else {
                tvToast(
                    context,
                    context.getString(
                        R.string.two_argument_colon,
                        row.countryName,
                        context.getString(R.string.server_removed),
                    ),
                )
            }
            reloadKey++
        }
    }

    fun toggleFavourite(row: CountryRow) {
        scope.launch {
            val next = !row.isFavourite
            withContext(Dispatchers.IO) {
                runCatching { countryRepo.updateFavourite(row.cc, next) }
            }
            tvToast(
                context,
                context.getString(
                    if (next) R.string.server_favourite_added else R.string.server_favourite_removed,
                    row.countryName,
                ),
            )
            reloadKey++
        }
    }

    fun runBulkRelay(target: Boolean) {
        if (relayInFlight) return
        relayInFlight = true
        scope.launch {
            val failures = withContext(Dispatchers.IO) {
                val cfgs = runCatching { RpnProxyManager.getEnabledConfigs() }
                    .getOrDefault(emptySet())
                    .filter { !it.id.equals(AUTO_SERVER_ID, true) && it.hopEnabled != target }
                var thrown = 0
                cfgs.forEach { c ->
                    runCatching { RpnProxyManager.setHopForWinServer(c.key, target) }
                        .onFailure { thrown++ }
                }
                // setHopForWinServer swallows tunnel-side failures; re-read for truth
                val stillWrong = runCatching { RpnProxyManager.getEnabledConfigs() }
                    .getOrDefault(emptySet())
                    .count { !it.id.equals(AUTO_SERVER_ID, true) && it.hopEnabled != target }
                maxOf(thrown, stillWrong)
            }
            relayInFlight = false
            pendingRelayTarget = null
            if (failures > 0) {
                tvToast(context, context.getString(R.string.qs_relay_failure_toast, failures))
            } else {
                tvToast(
                    context,
                    context.getString(
                        if (target) R.string.qs_relay_enabled_toast else R.string.qs_relay_disabled_toast,
                    ),
                )
            }
            reloadKey++
        }
    }

    when (val s = state) {
        is ServersState.Loading -> {
            TvScreenScaffold(title = "RPN servers", subtitle = null) {
                CenteredMessage(stringResource(R.string.rpn_restore_dialog_status_registering))
            }
        }

        is ServersState.NoTunnel, is ServersState.FetchError, is ServersState.Empty, is ServersState.StoppedEmpty -> {
            TvScreenScaffold(title = "RPN servers", subtitle = null) {
                val fetch = s is ServersState.FetchError
                val stoppedEmpty = s is ServersState.StoppedEmpty
                RecoveryCard(
                    title = when {
                        stoppedEmpty -> stringResource(R.string.server_settings_proxy_stopped)
                        fetch -> stringResource(R.string.server_selection_error_title)
                        s is ServersState.NoTunnel -> stringResource(R.string.server_selection_vpn_stopped_title)
                        else -> stringResource(R.string.server_selection_no_servers)
                    },
                    hint = when {
                        stoppedEmpty -> stringResource(R.string.server_selection_tap_to_select)
                        fetch -> stringResource(R.string.server_selection_error_hint)
                        s is ServersState.NoTunnel -> stringResource(R.string.server_selection_vpn_stopped_hint)
                        else -> stringResource(R.string.server_selection_no_servers_hint)
                    },
                    primaryLabel = when {
                        stoppedEmpty -> stringResource(R.string.server_settings_start_rpn)
                        s is ServersState.NoTunnel -> stringResource(R.string.ssv_toast_start_rethink) +
                            if (waitingTunnel) "…" else ""
                        else -> stringResource(R.string.server_selection_error_retry)
                    },
                    onPrimary = {
                        when {
                            stoppedEmpty -> performRpnToggle()
                            s is ServersState.NoTunnel -> {
                                if (!waitingTunnel) {
                                    waitingTunnel = true
                                    VpnController.start(context)
                                }
                            }
                            else -> retryLoading()
                        }
                    },
                    showReset = fetch && resetAvailable,
                    onReset = { confirmReset = true },
                    onReport = { navController.navigate("rpn/support") },
                    primaryFocus = startFocus,
                )
            }
        }

        is ServersState.Registering -> {
            TvScreenScaffold(title = "RPN servers", subtitle = null) {
                CenteredMessage(stringResource(R.string.rpn_restore_dialog_status_registering))
            }
        }

        is ServersState.Ready -> {
            val u = s.ui
            val status = when {
                u.proxyStopped -> stringResource(R.string.server_settings_proxy_stopped)
                vpnState == BraveVPNService.State.NEW -> stringResource(R.string.lbl_connecting)
                u.hasTunnel -> stringResource(R.string.lbl_active)
                else -> stringResource(R.string.lbl_inactive)
            }
            val expiryText = if (u.expiryMs > 0) {
                SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(u.expiryMs))
            } else {
                ""
            }
            val subtitle = buildString {
                append(
                    context.resources.getQuantityString(
                        R.plurals.server_selection_locations_connected,
                        u.selectedCount,
                        u.selectedCount,
                    ),
                )
                if (expiryText.isNotEmpty()) {
                    append(" · ")
                    append(
                        stringResource(
                            R.string.two_argument_space,
                            stringResource(R.string.lbl_expires_on),
                            expiryText,
                        ),
                    )
                }
            }

            val visibleCountries = remember(u.countries, filter) { filterCountries(u.countries, filter) }
            val visibleSelected = remember(u.selected, filter) { u.selected.filter { it.matches(filter) } }

            TvScreenScaffold(title = "RPN servers", subtitle = subtitle) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    ) {
                        TvButton(
                            text = if (u.proxyStopped) {
                                stringResource(R.string.server_settings_start_rpn)
                            } else {
                                stringResource(R.string.server_settings_stop_proxies)
                            },
                            onClick = { performRpnToggle() },
                            enabled = !toggleInFlight,
                            destructive = !u.proxyStopped,
                            modifier = Modifier.focusRequester(startFocus),
                        )
                        com.celzero.bravedns.tv.ui.common.TvStatusPill(text = status, active = !u.proxyStopped)
                    }
                    Spacer(Modifier.height(TvSpacing.CardGap))

                    SettingSectionHeader("Manage")
                    RpnActionRow(
                        label = "Refresh servers",
                        icon = Icons.Filled.Autorenew,
                        onClick = { vm.refresh() },
                    )
                    RpnActionRow(
                        label = stringResource(R.string.server_settings_title),
                        support = stringResource(R.string.server_settings_sheet_subtitle),
                        onClick = { navController.navigate("rpn/settings") },
                    )
                    RpnActionRow(
                        label = "Bypass apps",
                        support = "Apps excluded from RPN proxying",
                        onClick = { navController.navigate("proxy/rpn-bypass") },
                    )

                    SettingToggleRow(
                        title = stringResource(R.string.cd_dns_crypt_relay_heading) +
                            " · ${u.relayOn}/${u.relayTotal}",
                        description = stringResource(R.string.relay_rpn_desc),
                        checked = u.relayAll,
                        enabled = u.relayTotal > 0 && !u.proxyStopped && !relayInFlight,
                        onCheckedChange = { next ->
                            pendingRelayTarget = next
                            if (next && u.autoAutomation) {
                                // confirmation dialog rendered below
                            } else {
                                runBulkRelay(next)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (pendingRelayTarget != null && u.autoAutomation) {
                        TvMessageDialog(
                            title = stringResource(R.string.qs_relay_automation_dialog_title),
                            message = stringResource(R.string.qs_relay_automation_dialog_message),
                            onDismiss = { pendingRelayTarget = null },
                            confirmLabel = stringResource(R.string.lbl_proceed),
                            onConfirm = {
                                val target = pendingRelayTarget
                                pendingRelayTarget = null
                                if (target != null) runBulkRelay(target)
                            },
                            dismissLabel = stringResource(R.string.lbl_cancel),
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                        modifier = Modifier.padding(top = TvSpacing.CardGap),
                    ) {
                        TvSelectableChip(
                            label = stringResource(R.string.server_selection_filter_locations),
                            selected = false,
                            onClick = { showFilter = true },
                        )
                        if (!filter.isEmpty()) {
                            TvSelectableChip(
                                label = stringResource(
                                    R.string.server_selection_filter_active_desc, describeFilter(filter),
                                ),
                                selected = true,
                                onClick = { filter = ServersFilter() },
                            )
                        }
                    }

                    if (u.countries.isEmpty()) {
                        EmptyListBody(
                            onOpenFilter = { showFilter = true },
                            onRefresh = { vm.refresh() },
                        )
                    } else {
                        val selectedFiltered = visibleSelected
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                            contentPadding = PaddingValues(bottom = 32.dp, end = 24.dp),
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(top = TvSpacing.CardGap),
                        ) {
                            val auto = u.auto
                            if (auto != null) {
                                item(key = "auto") {
                                    SettingSectionHeader("Automatic")
                                    SelectedCityCard(
                                        row = auto,
                                        busy = false,
                                        isAuto = true,
                                        onClick = { navController.navigate("rpn/server/" + Uri.encode(auto.key)) },
                                        onRemove = { tvToast(context, context.getString(R.string.server_selection_auto_always_on)) },
                                    )
                                }
                            }
                            if (selectedFiltered.isNotEmpty()) {
                                item(key = "sel-header") {
                                    SettingSectionHeader(
                                        stringResource(
                                            R.string.two_argument_parenthesis,
                                            stringResource(R.string.rt_filter_parent_selected),
                                            selectedFiltered.size.toString(),
                                        ),
                                    )
                                }
                                items(selectedFiltered, key = { "sel-" + it.key }) { row ->
                                    SelectedCityCard(
                                        row = row,
                                        busy = row.key in busyKeys,
                                        isAuto = false,
                                        pending = row.isPendingTunnel,
                                        onClick = { navController.navigate("rpn/server/" + Uri.encode(row.key)) },
                                        onRemove = { pendingRemove = row },
                                    )
                                }
                            }
                            if (u.selectedCount < MAX_SELECTIONS) {
                                item(key = "add-location") {
                                    RpnActionRow(
                                        label = stringResource(R.string.server_selection_add_tile),
                                        onClick = { showFilter = true },
                                    )
                                }
                            }
                            val frequent = u.frequentCcs.filter { fcc ->
                                u.selected.none { it.cc == fcc }
                            }
                            if (frequent.isNotEmpty()) {
                                item(key = "freq-header") { SettingSectionHeader("Frequent") }
                                item(key = "freq-chips") {
                                    Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                                        frequent.forEach { fcc ->
                                            val cr = u.countries.firstOrNull { it.cc == fcc }
                                            if (cr != null) {
                                                TvSelectableChip(
                                                    label = "${cr.flagEmoji} ${cr.countryName}",
                                                    selected = false,
                                                    onClick = {
                                                        cr.cities.minByOrNull { it.load }?.let { selectCity(it) }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            item(key = "all-header") {
                                SettingSectionHeader(
                                    stringResource(
                                        R.string.two_argument_parenthesis,
                                        stringResource(R.string.lbl_all),
                                        visibleCountries.size.toString(),
                                    ),
                                )
                            }
                            items(visibleCountries, key = { it.cc }) { country ->
                                CountryCard(
                                    country = country,
                                    expanded = country.cc in expandedCcs,
                                    busyKeys = busyKeys,
                                    onToggleExpand = {
                                        expandedCcs = if (country.cc in expandedCcs) {
                                            expandedCcs - country.cc
                                        } else {
                                            expandedCcs + country.cc
                                        }
                                    },
                                    onFavourite = { toggleFavourite(country) },
                                    onSelectCity = { selectCity(it) },
                                    onOpenCity = { navController.navigate("rpn/server/" + Uri.encode(it.key)) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // region dialogs

    if (showFilter) {
        TvSheetDialog(
            title = stringResource(R.string.server_selection_filter_locations),
            onDismiss = { showFilter = false },
            confirmLabel = stringResource(R.string.lbl_apply),
            onConfirm = { showFilter = false },
            dismissLabel = stringResource(R.string.lbl_cancel),
        ) {
            var draft by remember { mutableStateOf(filter) }
            androidx.compose.material3.OutlinedTextField(
                value = draft.query,
                onValueChange = { draft = draft.copy(query = it) },
                label = { Text(stringResource(R.string.lbl_search)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(TvSpacing.CardGap))
            SettingSectionHeader(stringResource(R.string.server_selection_filter_by_load))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                LoadTier.entries.forEach { tier ->
                    TvSelectableChip(
                        label = tier.label,
                        selected = draft.tier == tier,
                        onClick = { draft = draft.copy(tier = tier) },
                    )
                }
            }
            Spacer(Modifier.height(TvSpacing.CardGap))
            SettingSectionHeader(stringResource(R.string.server_selection_filter_by_speed))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                TvSelectableChip(
                    label = stringResource(R.string.server_selection_filter_load_any),
                    selected = draft.minSpeed == 0,
                    onClick = { draft = draft.copy(minSpeed = 0) },
                )
                speedOptions.forEach { speed ->
                    TvSelectableChip(
                        label = "$speed Mbps+",
                        selected = draft.minSpeed == speed,
                        onClick = { draft = draft.copy(minSpeed = speed) },
                    )
                }
            }
            Spacer(Modifier.height(TvSpacing.CardGap))
            TvSelectableChip(
                label = stringResource(R.string.server_selection_filter_favourites_only),
                selected = draft.favouritesOnly,
                onClick = { draft = draft.copy(favouritesOnly = !draft.favouritesOnly) },
            )
            Spacer(Modifier.height(TvSpacing.CardGap))
            TvSelectableChip(
                label = stringResource(R.string.lbl_reset),
                selected = false,
                onClick = { draft = ServersFilter() },
            )
            // publish the draft live so the list behind previews the result
            LaunchedEffect(draft) { filter = draft }
        }
    }

    pendingRemove?.let { row ->
        TvMessageDialog(
            title = stringResource(R.string.server_selection_remove_title),
            message = stringResource(R.string.server_selection_remove_message, row.countryName, row.city),
            onDismiss = { pendingRemove = null },
            confirmLabel = stringResource(R.string.lbl_remove),
            onConfirm = {
                pendingRemove = null
                deselectCity(row)
            },
            dismissLabel = stringResource(R.string.lbl_cancel),
            destructive = true,
        )
    }

    if (confirmReset) {
        TvMessageDialog(
            title = stringResource(R.string.rpn_restore_confirm_title),
            message = stringResource(R.string.rpn_restore_confirm_message),
            onDismiss = { confirmReset = false },
            confirmLabel = stringResource(R.string.brbs_restore_dialog_positive),
            onConfirm = {
                confirmReset = false
                vm.reset()
            },
            dismissLabel = stringResource(R.string.lbl_cancel),
        )
    }

    if (resetInProgress) {
        TvMessageDialog(
            title = stringResource(R.string.rpn_restore_dialog_title),
            message = stringResource(R.string.rpn_restore_dialog_hint) + "\n" +
                stringResource(R.string.rpn_restore_dialog_status_registering),
            onDismiss = {},
            confirmLabel = "",
            onConfirm = null,
            spinner = true,
        )
    }

    removedNotice?.let { removed ->
        val title = if (removed.size == 1) {
            stringResource(R.string.server_removal_title)
        } else {
            stringResource(R.string.server_removal_title).replace("Location", "Locations")
        }
        val message = if (removed.size == 1) {
            stringResource(R.string.server_removal_subtitle)
        } else {
            "${removed.size} locations are no longer available"
        } + "\n" + removed.joinToString("\n") {
            "${it.flagEmoji} ${it.countryName} · ${it.serverLocation}"
        }
        TvMessageDialog(
            title = title,
            message = message,
            onDismiss = {
                removedNotice = null
                reloadKey++
            },
            confirmLabel = stringResource(R.string.fapps_info_dialog_positive_btn),
            onConfirm = {
                removedNotice = null
                reloadKey++
            },
        )
    }

    // endregion
}

/** The recovery card shown instead of the list when RPN cannot be listed. */
@Composable
private fun RecoveryCard(
    title: String,
    hint: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    showReset: Boolean,
    onReset: () -> Unit,
    onReport: () -> Unit,
    primaryFocus: FocusRequester,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 48.dp),
    ) {
        Text(text = title, style = MaterialTheme.typography.headlineSmall)
        Text(
            text = hint,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(8.dp))
        TvButton(
            text = primaryLabel,
            onClick = onPrimary,
            modifier = Modifier
                .width(320.dp)
                .focusRequester(primaryFocus),
        )
        if (showReset) {
            TvButton(
                text = stringResource(R.string.lbl_reset),
                onClick = onReset,
                modifier = Modifier.width(320.dp),
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TvButton(
            text = stringResource(R.string.contact_support_title),
            onClick = onReport,
            modifier = Modifier.width(320.dp),
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CenteredMessage(text: String) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EmptyListBody(onOpenFilter: () -> Unit, onRefresh: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 48.dp),
    ) {
        Text(
            text = stringResource(R.string.server_selection_no_servers),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.server_selection_no_servers_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        TvButton(text = stringResource(R.string.server_selection_error_retry), onClick = onRefresh, modifier = Modifier.width(320.dp))
        TvButton(
            text = stringResource(R.string.server_selection_filter_locations),
            onClick = onOpenFilter,
            modifier = Modifier.width(320.dp),
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** A row in the selected section: opens the detail screen, swipe-free remove. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SelectedCityCard(
    row: CityRow,
    busy: Boolean,
    isAuto: Boolean,
    pending: Boolean = false,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            focusedContainerColor = MaterialTheme.colorScheme.primary,
            focusedContentColor = MaterialTheme.colorScheme.onPrimary,
            pressedContainerColor = MaterialTheme.colorScheme.primary,
            pressedContentColor = MaterialTheme.colorScheme.onPrimary,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(88.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = TvSpacing.ContentHorizontal),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = row.flagEmoji, style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.width(TvSpacing.IconTextGap))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isAuto) stringResource(R.string.bfdm_option_auto_label) else row.city,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!isAuto) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = row.countryName,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(TvSpacing.IconTextGap))
            Text(
                text = when {
                    busy -> "…"
                    pending -> stringResource(R.string.lbl_connecting)
                    isAuto -> stringResource(R.string.catch_all_wg_dialog_title)
                    else -> stringResource(R.string.rt_filter_parent_selected)
                },
                style = MaterialTheme.typography.labelLarge,
            )
            Spacer(Modifier.width(TvSpacing.CardGap))
            TvSelectableChip(
                label = stringResource(R.string.lbl_remove),
                selected = false,
                onClick = onRemove,
            )
        }
    }
}

/** Country header with a separate favourite focus stop; expands to cities. */
@Composable
private fun CountryCard(
    country: CountryRow,
    expanded: Boolean,
    busyKeys: Set<String>,
    onToggleExpand: () -> Unit,
    onFavourite: () -> Unit,
    onSelectCity: (CityRow) -> Unit,
    onOpenCity: (CityRow) -> Unit,
) {
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Surface(
                onClick = onToggleExpand,
                shape = TvSurfaceStyles.interactiveShape(),
                colors = TvSurfaceStyles.rowColors(),
                modifier = Modifier
                    .weight(1f)
                    .height(72.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = TvSpacing.ContentHorizontal),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = country.flagEmoji, style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.width(TvSpacing.IconTextGap))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = country.countryName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = country.cities.joinToString(" · ") { it.city },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = if (country.isEnabled) {
                            stringResource(R.string.rt_filter_parent_selected)
                        } else {
                            stringResource(
                                R.string.two_argument_space,
                                stringResource(R.string.server_selection_filter_by_load),
                                "${bestLoad(country)}%",
                            )
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Spacer(Modifier.width(TvSpacing.RowGap))
            Surface(
                onClick = onFavourite,
                shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Pill),
                colors = TvSurfaceStyles.rowColors(),
                modifier = Modifier.size(56.dp),
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                    androidx.tv.material3.Icon(
                        imageVector = if (country.isFavourite) Icons.Filled.Star else Icons.Filled.StarBorder,
                        contentDescription = null,
                        tint = if (country.isFavourite) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (expanded) {
            country.cities.forEach { city ->
                CityLine(
                    city = city,
                    busy = city.key in busyKeys,
                    onClick = { onSelectCity(city) },
                    onOpen = { onOpenCity(city) },
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CityLine(city: CityRow, busy: Boolean, onClick: () -> Unit, onOpen: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 32.dp),
    ) {
        Surface(
            onClick = onClick,
            shape = TvSurfaceStyles.interactiveShape(),
            colors = TvSurfaceStyles.rowColors(),
            modifier = Modifier
                .weight(1f)
                .height(64.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = TvSpacing.ContentHorizontal),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = city.city,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(
                            R.string.two_argument_space,
                            stringResource(R.string.server_selection_filter_by_load),
                            "${city.load}%",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = when {
                        busy -> "…"
                        city.isEnabled -> stringResource(R.string.rt_filter_parent_selected)
                        else -> stringResource(R.string.lbl_inactive)
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Spacer(Modifier.width(TvSpacing.RowGap))
        TvSelectableChip(
            label = stringResource(R.string.rt_edit_dialog_positive),
            selected = false,
            onClick = onOpen,
        )
    }
}

private fun bestLoad(country: CountryRow): Int =
    country.cities.minOfOrNull { it.load } ?: 0

private fun CityRow.matches(f: ServersFilter): Boolean {
    val q = f.query.trim().lowercase()
    if (q.isNotEmpty() && !(city.lowercase().contains(q) || countryName.lowercase().contains(q) || cc.lowercase().contains(q))) {
        return false
    }
    f.tier.range?.let { if (load !in it) return false }
    if (f.minSpeed > 0 && link < f.minSpeed) return false
    return true
}

private fun CountryRow.matches(f: ServersFilter): Boolean {
    val q = f.query.trim().lowercase()
    if (q.isNotEmpty() && !(countryName.lowercase().contains(q) || cc.lowercase().contains(q))) {
        return false
    }
    if (f.favouritesOnly && !isFavourite) return false
    return cities.any { it.matches(f.copy(favouritesOnly = false)) }
}

private fun filterCountries(countries: List<CountryRow>, f: ServersFilter): List<CountryRow> =
    countries
        .filter { !f.favouritesOnly || it.isFavourite }
        .map { c -> c.copy(cities = c.cities.filter { it.matches(f) }) }
        .filter { it.cities.isNotEmpty() }

private fun describeFilter(f: ServersFilter): String {
    val parts = buildList {
        if (f.query.isNotBlank()) add("\"${f.query.trim()}\"")
        if (f.tier != LoadTier.ANY) add(f.tier.label)
        if (f.minSpeed > 0) add("${f.minSpeed} Mbps+")
        if (f.favouritesOnly) add("favourites")
    }
    return parts.joinToString(", ").ifEmpty { "none" }
}

/**
 * Builds the full list model following the phone screen's
 * `initServers` order: registration (with poll), AUTO force-enable,
 * selected keys (capped), pending-tunnel detection, relay aggregates,
 * country and city grouping, favourites and frequent countries.
 *
 * [onPhase] receives intermediate states so the UI can render the
 * registration spinner while the poll runs.
 */
private suspend fun loadServersUi(
    retryFetch: Boolean,
    countryRepo: CountryConfigRepository,
    onPhase: (ServersState) -> Unit,
): ServersState = withContext(Dispatchers.IO) {
    val rpnActive = RpnProxyManager.isRpnActive()
    var hasTunnel = VpnController.hasTunnel()
    var registered = ensureWinRegisteredForUi()

    var servers = if (retryFetch) {
        runCatching { RpnProxyManager.updateWinProxy() }
            .getOrNull()
            ?: runCatching { RpnProxyManager.getWinServers() }.getOrDefault(emptyList())
    } else {
        runCatching { RpnProxyManager.getWinServers() }.getOrDefault(emptyList())
    }
    var realServers = servers.filter { !it.id.equals(AUTO_SERVER_ID, true) }

    if (!rpnActive) {
        return@withContext if (realServers.isNotEmpty()) {
            ServersState.Ready(buildReady(servers, registered, countryRepo))
        } else {
            ServersState.StoppedEmpty
        }
    }

    if (!registered || realServers.isEmpty()) {
        if (!hasTunnel) return@withContext ServersState.NoTunnel
        onPhase(ServersState.Registering)
        val deadline = System.currentTimeMillis() + REGISTRATION_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            delay(REGISTRATION_POLL_MS)
            hasTunnel = VpnController.hasTunnel()
            if (!hasTunnel) return@withContext ServersState.NoTunnel
            registered = runCatching { VpnController.isWinRegistered() }.getOrDefault(false)
            servers = runCatching { RpnProxyManager.getWinServers() }.getOrDefault(emptyList())
            realServers = servers.filter { !it.id.equals(AUTO_SERVER_ID, true) }
            if (registered && realServers.isNotEmpty()) break
        }
        if (!registered || realServers.isEmpty()) return@withContext ServersState.FetchError
    }

    if (realServers.isEmpty()) return@withContext ServersState.Empty

    ServersState.Ready(buildReady(servers, registered, countryRepo))
}

/** Shared tail of the model build once the catalog is known to be usable. */
private suspend fun buildReady(
    servers: List<CountryConfig>,
    registered: Boolean,
    countryRepo: CountryConfigRepository,
): ServersUi {
    // AUTO is always selected; the phone force-enables it after every load.
    if (registered) {
        var autoCfg = runCatching { RpnProxyManager.getAutoServer() }.getOrNull()
        if (autoCfg == null) {
            runCatching { RpnProxyManager.ensureAutoServerExists() }
            autoCfg = runCatching { RpnProxyManager.getAutoServer() }.getOrNull()
        }
        if (autoCfg != null && !autoCfg.isEnabled) {
            autoCfg.isEnabled = true
            runCatching { RpnProxyManager.updateAutoServerState(autoCfg) }
        }
    }

    val enabled = runCatching { RpnProxyManager.getEnabledConfigs() }.getOrDefault(emptySet())
    val enabledNonAuto = enabled.filter { !it.id.equals(AUTO_SERVER_ID, true) }
    val selectedKeys = enabledNonAuto.map { it.key }.distinct().take(MAX_SELECTIONS)

    val selected = selectedKeys.map { key ->
        val configs = servers.filter { it.key == key }.ifEmpty {
            enabledNonAuto.filter { it.key == key }
        }
        val best = configs.minByOrNull { it.load } ?: configs.first()
        val pending = runCatching { VpnController.getWinByKey(Backend.RpnWin + key) }.getOrNull() == null
        CityRow(
            cc = best.cc,
            countryName = best.countryName.ifBlank { best.cc },
            flagEmoji = best.flagEmoji,
            key = key,
            city = configs.firstOrNull { it.isEnabled }?.serverLocation
                ?: best.serverLocation,
            load = best.load,
            link = configs.maxOfOrNull { it.link } ?: 0,
            isEnabled = true,
            isPendingTunnel = pending,
        )
    }

    val autoCfg = servers.firstOrNull { it.id.equals(AUTO_SERVER_ID, true) }
    val autoRow = autoCfg?.let {
        CityRow(
            cc = it.cc,
            countryName = it.countryName,
            flagEmoji = it.flagEmoji,
            key = AUTO_SERVER_ID,
            city = "",
            load = it.load,
            link = it.link,
            isEnabled = true,
            isPendingTunnel = false,
        )
    }

    val countries = servers
        .filter { !it.id.equals(AUTO_SERVER_ID, true) }
        .groupBy { it.cc }
        .map { (cc, group) ->
            val cities = group
                .groupBy { it.key }
                .map { (_, cityGroup) ->
                    val rep = cityGroup.firstOrNull { it.isEnabled } ?: cityGroup.minByOrNull { it.load }
                    ?: cityGroup.first()
                    CityRow(
                        cc = cc,
                        countryName = rep.countryName.ifBlank { cc },
                        flagEmoji = rep.flagEmoji,
                        key = rep.key,
                        city = rep.serverLocation,
                        load = cityGroup.minOfOrNull { it.load } ?: 0,
                        link = cityGroup.maxOfOrNull { it.link } ?: 0,
                        isEnabled = cityGroup.any { it.isEnabled },
                        isPendingTunnel = false,
                    )
                }
                .sortedBy { it.city.lowercase() }
            val rep = group.first()
            CountryRow(
                cc = cc,
                countryName = rep.countryName.ifBlank { cc },
                flagEmoji = rep.flagEmoji,
                isFavourite = group.any { it.isFavourite },
                isEnabled = cities.any { it.isEnabled },
                cities = cities,
            )
        }
        .sortedBy { it.countryName.lowercase() }

    val frequent = runCatching {
        countryRepo.getTopFrequentCcs(RpnProxyManager.MAX_WIN_SERVERS)
    }.getOrDefault(emptyList())

    val result = ServersUi(
        proxyStopped = !RpnProxyManager.isRpnActive(),
        hasTunnel = VpnController.hasTunnel(),
        auto = autoRow,
        selected = selected,
        countries = countries,
        frequentCcs = frequent,
        relayOn = enabledNonAuto.count { it.hopEnabled },
        relayTotal = enabledNonAuto.size,
        autoAutomation = runCatching { RpnProxyManager.isAutoAutomationEnabled() }.getOrDefault(false),
        expiryMs = runCatching { VpnController.getWinExpiryTs() ?: 0L }.getOrDefault(0L),
    )
    return result
}

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx, msg, Toast.LENGTH_LONG)
}
