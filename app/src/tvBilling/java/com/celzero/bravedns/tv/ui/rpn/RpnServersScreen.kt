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
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.ManageAccounts
import androidx.compose.material.icons.filled.QueryStats
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.RethinkDnsApplication
import com.celzero.bravedns.database.ConnectionTrackerDAO
import com.celzero.bravedns.database.CountryConfig
import com.celzero.bravedns.database.CountryConfigRepository
import com.celzero.bravedns.database.SubscriptionStatusRepository
import com.celzero.bravedns.iab.DeviceNotRegisteredNotifier
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.iab.PurchaseConflictNotifier
import com.celzero.bravedns.iab.ServerApiError
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.rpnproxy.RpnProxyManager.AUTO_SERVER_ID
import com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2
import com.celzero.bravedns.service.BraveVPNService
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.PillSeverity
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.tv.ui.common.TvStatusDot
import com.celzero.bravedns.tv.ui.common.TvStatusPill
import com.celzero.bravedns.tv.ui.common.rememberTvVpnStarter
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.viewmodel.ServerSelectionViewModel
import com.celzero.firestack.backend.Backend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.util.Locale

/** Same cap and identity rules as the phone ServerSelectionFragment. */
private const val MAX_SELECTIONS = RpnProxyManager.MAX_WIN_SERVERS
private const val REGISTRATION_TIMEOUT_MS = 20_000L
private const val REGISTRATION_POLL_MS = 1_500L
private const val PENDING_TUNNEL_TIMEOUT_MS = 10_000L
private const val PENDING_TUNNEL_POLL_MS = 1_500L
private const val START_TUNNEL_TIMEOUT_MS = 20_000L
private const val START_TUNNEL_POLL_MS = 500L

private enum class RpnConsoleTab {
    MESH,
    LOCATIONS,
    TOOLS,
}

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
    val hopEnabled: Boolean = false,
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

private data class ServersApiErrorUi(val title: String, val message: String)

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

private enum class LoadTier(@androidx.annotation.StringRes val labelRes: Int, val range: IntRange?) {
    ANY(R.string.server_selection_filter_load_any, null),
    LOW(R.string.tv_rpn_load_low, 1..40),
    MEDIUM(R.string.tv_rpn_load_medium, 41..80),
    HIGH(R.string.tv_rpn_load_high, 81..Int.MAX_VALUE),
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

private sealed interface MeshSlot {
    data class Auto(val row: CityRow?) : MeshSlot
    data class Active(val row: CityRow) : MeshSlot
    data class Empty(val slotNumber: Int) : MeshSlot
}

private data class ToolTileSpec(
    val icon: ImageVector,
    @androidx.annotation.StringRes val titleRes: Int,
    @androidx.annotation.StringRes val subtitleRes: Int,
    val badge: String? = null,
    val experimental: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * Primary RPN surface for TV — **Floating Glass Console Card (`760.dp` Centered Pod)**:
 *
 *  * Anchored header with live status pill, overlapping active country flag
 *    medallions, route summary, and plan expiry.
 *  * Segmented in-pod console switcher:
 *      1. **Active mesh** (`Automatic` + up to 5 simultaneous country slots +
 *         inline `Multi-hop relay` toggle — zero page scrolling).
 *      2. **Locations** (2-column compact country catalog + inline expandable
 *         city shelf; unselected locations add in 1 click without trailing
 *         settings buttons).
 *      3. **Tools** (2-column compact utility tiles for `Bypass apps`,
 *         `RPN settings`, `Stats`, `Connection test`, `Plan`, `Refresh`, and
 *         debug `Remote service`).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnServersScreen(navController: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val vm: ServerSelectionViewModel = viewModel()
    val countryRepo = koinInject<CountryConfigRepository>()
    val subRepo = koinInject<SubscriptionStatusRepository>()
    val connDao = koinInject<ConnectionTrackerDAO>()
    val listState = rememberLazyListState()

    var consoleTab by rememberSaveable { mutableStateOf(RpnConsoleTab.MESH) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var retrying by remember { mutableStateOf(false) }
    var busyKeys by remember { mutableStateOf(setOf<String>()) }
    var toggleInFlight by remember { mutableStateOf(false) }
    var relayInFlight by remember { mutableStateOf(false) }
    var pendingRelayTarget by remember { mutableStateOf<Boolean?>(null) }
    var expandedCc by remember { mutableStateOf<String?>(null) }
    var filter by remember { mutableStateOf(ServersFilter()) }
    var showFilter by remember { mutableStateOf(false) }
    var pendingRemove by remember { mutableStateOf<CityRow?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    var resetInProgress by remember { mutableStateOf(false) }
    var showRecoveryDialog by remember { mutableStateOf(false) }
    var autoCheckedMismatch by remember { mutableStateOf(false) }
    var removedNotice by remember { mutableStateOf<List<CountryConfig>?>(null) }
    var serverError by remember { mutableStateOf<ServersApiErrorUi?>(null) }
    var waitingTunnel by remember { mutableStateOf(false) }
    var timedOutPendingKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    val startFocus = remember { FocusRequester() }
    val launchTunnelConsent = rememberTvVpnStarter { waitingTunnel = true }

    BackHandler(enabled = consoleTab != RpnConsoleTab.MESH) {
        consoleTab = RpnConsoleTab.MESH
    }

    val vpnState by VpnController.connectionStatus.observeAsState()
    val ackInfo by InAppBillingHandler.ackFailureFlow.collectAsStateWithLifecycle()
    val subscriptionState by InAppBillingHandler.getSubscriptionStateFlow().collectAsStateWithLifecycle()
    val isSubExpired = remember(subscriptionState) {
        RpnProxyManager.hasExpiredSubscription()
    }

    LaunchedEffect(subscriptionState) {
        val hasExpiredRow = RpnProxyManager.hasExpiredSubscription()
        if (!subscriptionState.hasValidSubscription &&
            subscriptionState !is SubscriptionStateMachineV2.SubscriptionState.Uninitialized &&
            !hasExpiredRow &&
            subscriptionState !is SubscriptionStateMachineV2.SubscriptionState.PurchaseInitiated &&
            subscriptionState !is SubscriptionStateMachineV2.SubscriptionState.PurchasePending &&
            subscriptionState !is SubscriptionStateMachineV2.SubscriptionState.ServerAckPending
        ) {
            navController.navigate("rpn/checkout") {
                popUpTo(RPN_SERVERS_ROUTE) { inclusive = true }
                launchSingleTop = true
            }
        }
        if (hasExpiredRow && !autoCheckedMismatch) {
            autoCheckedMismatch = true
            val activePlaySub = withContext(Dispatchers.IO) {
                InAppBillingHandler.queryPlayActiveSubscription()
            }
            if (activePlaySub != null && RpnProxyManager.hasExpiredSubscription()) {
                showRecoveryDialog = true
            }
        }
        if (!hasExpiredRow) {
            autoCheckedMismatch = false
        }
    }

    val serverApiError by InAppBillingHandler.serverApiErrorLiveData.observeAsState()
    LaunchedEffect(serverApiError) {
        val error = serverApiError ?: return@LaunchedEffect
        InAppBillingHandler.serverApiErrorLiveData.value = null
        when (error) {
            is ServerApiError.Conflict409,
            is ServerApiError.Unauthorized401,
            is ServerApiError.DeviceNotRegistered -> {
                if (error is ServerApiError.Conflict409) {
                    PurchaseConflictNotifier.cancel(context)
                } else if (error is ServerApiError.DeviceNotRegistered) {
                    DeviceNotRegisteredNotifier.cancel(context)
                }
                mapRpnServerApiError(context, error)?.let { errUi ->
                    serverError = ServersApiErrorUi(title = errUi.title, message = errUi.message)
                }
            }
            is ServerApiError.GenericError -> tvToast(context, error.message)
            is ServerApiError.NetworkError -> tvToast(
                context,
                error.message ?: context.getString(R.string.subscription_action_failed),
            )
            is ServerApiError.None -> {}
        }
    }

    val state by produceState<ServersState>(ServersState.Loading, reloadKey, vpnState) {
        timedOutPendingKeys = emptySet()
        if (value !is ServersState.Ready) {
            value = ServersState.Loading
        }
        value = loadServersUi(retryFetch = false, countryRepo, subRepo) { value = it }
    }

    val liveCount by produceState("", reloadKey) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val count = connDao.countConnectionsByProxyPrefix(
                    Backend.RpnWin,
                    System.currentTimeMillis() - 3_600_000L,
                )
                if (count > 0) formatCompactRpnCount(count) else ""
            }.getOrDefault("")
        }
    }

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
                    tvToast(context, context.getString(R.string.dc_refresh_toast))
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

    val resetAvailable by produceState(false, state) {
        value = if (state is ServersState.FetchError) {
            withContext(Dispatchers.IO) {
                runCatching {
                    VpnController.hasTunnel() && RpnProxyManager.hasValidSubscription()
                }.getOrDefault(false)
            }
        } else {
            false
        }
    }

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

    val pendingKeys = (state as? ServersState.Ready)?.ui?.selected
        ?.filter { it.isPendingTunnel && it.key !in timedOutPendingKeys }?.map { it.key }.orEmpty()
    LaunchedEffect(pendingKeys) {
        if (pendingKeys.isEmpty()) return@LaunchedEffect
        val deadline = System.currentTimeMillis() + PENDING_TUNNEL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            delay(PENDING_TUNNEL_POLL_MS)
            val stillPending = withContext(Dispatchers.IO) {
                pendingKeys.filter {
                    runCatching { VpnController.getWinByKey(it) }.getOrNull() == null
                }
            }
            if (stillPending.isEmpty()) {
                reloadKey++
                return@LaunchedEffect
            }
        }
        timedOutPendingKeys = timedOutPendingKeys + pendingKeys
    }

    val rawUi = (state as? ServersState.Ready)?.ui
    val ui = remember(rawUi, timedOutPendingKeys) {
        rawUi?.let { current ->
            if (timedOutPendingKeys.isEmpty()) current
            else current.copy(
                selected = current.selected.map { row ->
                    if (row.key in timedOutPendingKeys) row.copy(isPendingTunnel = false) else row
                },
            )
        }
    }
    val speedOptions = remember(ui) {
        ui?.countries?.flatMap { c -> c.cities.map { it.link } }?.filter { it > 0 }?.distinct()?.sorted()
            .orEmpty()
    }

    fun performRpnToggle() {
        if (isSubExpired) {
            if (toggleInFlight) return
            toggleInFlight = true
            scope.launch {
                val activePlaySub = try {
                    withContext(Dispatchers.IO) {
                        InAppBillingHandler.queryPlayActiveSubscription()
                    }
                } finally {
                    toggleInFlight = false
                }
                if (!RpnProxyManager.hasExpiredSubscription()) {
                    reloadKey++
                    return@launch
                }
                if (activePlaySub != null) {
                    showRecoveryDialog = true
                } else {
                    navController.navigate("rpn/checkout?resubscribe=true")
                }
            }
            return
        }
        if (!RpnProxyManager.hasValidSubscription()) {
            navController.navigate("rpn/checkout")
            return
        }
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

    fun startRethinkTunnel() {
        if (!waitingTunnel) {
            launchTunnelConsent()
        }
    }

    fun retryLoading() {
        if (retrying) return
        retrying = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runCatching { RpnProxyManager.updateWinProxy() }
                }
                reloadKey++
            } finally {
                retrying = false
            }
        }
    }

    fun selectCity(row: CityRow) {
        val current = ui ?: return
        if (isSubExpired) {
            showRecoveryDialog = true
            return
        }
        if (!current.hasTunnel) {
            tvToast(context, context.getString(R.string.ssv_toast_start_rethink))
            return
        }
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
        if (isSubExpired) {
            showRecoveryDialog = true
            return
        }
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
        if (isSubExpired) {
            showRecoveryDialog = true
            return
        }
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

    LaunchedEffect(isSubExpired, state) {
        if (isSubExpired && (state is ServersState.Ready || state is ServersState.StoppedEmpty)) {
            runCatching { startFocus.requestFocus() }
        }
    }

    when (val s = state) {
        is ServersState.Loading -> {
            TvScreenScaffold(title = stringResource(R.string.rpn_title), subtitle = null, compactHeader = true) {
                CenteredMessage(stringResource(R.string.rpn_restore_dialog_status_registering))
            }
        }

        is ServersState.NoTunnel, is ServersState.FetchError, is ServersState.Empty, is ServersState.StoppedEmpty -> {
            TvScreenScaffold(title = stringResource(R.string.rpn_title), subtitle = null, compactHeader = true) {
                val fetch = s is ServersState.FetchError
                val stoppedEmpty = s is ServersState.StoppedEmpty
                RecoveryCard(
                    title = when {
                        stoppedEmpty && isSubExpired -> stringResource(R.string.lbl_expired)
                        stoppedEmpty -> stringResource(R.string.server_settings_proxy_stopped)
                        fetch -> stringResource(R.string.server_selection_error_title)
                        s is ServersState.NoTunnel -> stringResource(R.string.server_selection_vpn_stopped_title)
                        else -> stringResource(R.string.server_selection_no_servers)
                    },
                    hint = when {
                        stoppedEmpty && isSubExpired -> stringResource(R.string.rpn_recovery_expired_desc)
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
                            s is ServersState.NoTunnel -> startRethinkTunnel()
                            else -> retryLoading()
                        }
                    },
                    showReset = fetch && resetAvailable,
                    onReset = { confirmReset = true },
                    onPlan = { navController.navigate(RPN_DASHBOARD_ROUTE) },
                    onReport = { navController.navigate("rpn/support") },
                    primaryFocus = startFocus,
                )
            }
        }

        is ServersState.Registering -> {
            TvScreenScaffold(title = stringResource(R.string.rpn_title), subtitle = null, compactHeader = true) {
                CenteredMessage(stringResource(R.string.rpn_restore_dialog_status_registering))
            }
        }

        is ServersState.Ready -> {
            val u = s.ui
            val statusText = when {
                isSubExpired -> stringResource(R.string.lbl_expired)
                !u.hasTunnel -> stringResource(R.string.tv_rpn_tunnel_off)
                u.proxyStopped -> stringResource(R.string.server_settings_proxy_stopped)
                vpnState == BraveVPNService.State.NEW -> stringResource(R.string.lbl_connecting)
                else -> stringResource(R.string.lbl_active)
            }
            val pillSeverity = when {
                isSubExpired -> PillSeverity.ERROR
                !u.hasTunnel -> PillSeverity.WARNING
                u.proxyStopped -> PillSeverity.NEUTRAL
                vpnState == BraveVPNService.State.NEW -> PillSeverity.WARNING
                else -> PillSeverity.SUCCESS
            }
            val expiryText = remember(u.expiryMs) {
                formatHeroDate(heroDateFormat(), u.expiryMs).orEmpty()
            }

            val visibleCountries = remember(u.countries, filter) { filterCountries(u.countries, filter) }
            val frequent = remember(u.frequentCcs, u.selected) {
                u.frequentCcs.filter { fcc -> u.selected.none { it.cc == fcc } }
            }

            val meshSlots = remember(u.auto, u.selected) {
                buildList {
                    add(MeshSlot.Auto(u.auto))
                    u.selected.take(MAX_SELECTIONS).forEach { add(MeshSlot.Active(it)) }
                    for (slotIdx in (u.selected.size + 1)..MAX_SELECTIONS) {
                        add(MeshSlot.Empty(slotIdx))
                    }
                }
            }

            val toolSpecs = remember(liveCount, isSubExpired) {
                buildList {
                    add(
                        ToolTileSpec(
                            icon = Icons.Filled.Apps,
                            titleRes = R.string.fapps_bypass_block_dialog_title,
                            subtitleRes = R.string.tv_rpn_tool_bypass_desc,
                            onClick = {
                                if (isSubExpired) return@ToolTileSpec
                                navController.navigate("proxy/rpn-bypass")
                            },
                        ),
                    )
                    add(
                        ToolTileSpec(
                            icon = Icons.Filled.Tune,
                            titleRes = R.string.tv_rpn_tool_settings_title,
                            subtitleRes = R.string.tv_rpn_tool_settings_desc,
                            onClick = {
                                if (isSubExpired) return@ToolTileSpec
                                navController.navigate("rpn/settings")
                            },
                        ),
                    )
                    add(
                        ToolTileSpec(
                            icon = Icons.Filled.QueryStats,
                            titleRes = R.string.tv_rpn_tool_stats_title,
                            subtitleRes = R.string.tv_rpn_tool_stats_desc,
                            badge = liveCount.takeIf { it.isNotEmpty() },
                            onClick = {
                                if (isSubExpired) return@ToolTileSpec
                                navController.navigate("rpn/stats")
                            },
                        ),
                    )
                    add(
                        ToolTileSpec(
                            icon = Icons.Filled.Speed,
                            titleRes = R.string.connection_check_title,
                            subtitleRes = R.string.tv_rpn_tool_ping_desc,
                            onClick = {
                                if (isSubExpired) return@ToolTileSpec
                                navController.navigate("rpn/ping")
                            },
                        ),
                    )
                    add(
                        ToolTileSpec(
                            icon = Icons.Filled.ManageAccounts,
                            titleRes = R.string.tv_rpn_tool_plan_title,
                            subtitleRes = R.string.tv_rpn_tool_plan_desc,
                            onClick = {
                                if (isSubExpired) return@ToolTileSpec
                                navController.navigate(RPN_DASHBOARD_ROUTE)
                            },
                        ),
                    )
                    add(
                        ToolTileSpec(
                            icon = Icons.Filled.Autorenew,
                            titleRes = R.string.server_settings_refresh_servers,
                            subtitleRes = R.string.tv_rpn_tool_refresh_desc,
                            onClick = {
                                if (isSubExpired) return@ToolTileSpec
                                tvToast(context, context.getString(R.string.rpn_restore_dialog_status_refreshing))
                                vm.refresh()
                            },
                        ),
                    )
                    add(
                        ToolTileSpec(
                            icon = Icons.Filled.Hub,
                            titleRes = R.string.tv_rpn_dash_remote_service,
                            subtitleRes = R.string.tv_rpn_tool_remote_desc,
                            experimental = true,
                            onClick = {
                                if (isSubExpired) return@ToolTileSpec
                                navController.navigate("proxy/rpn-remote-service")
                            },
                        ),
                    )
                }
            }

            TvScreenScaffold(
                title = stringResource(R.string.rpn_title),
                subtitle = null,
                compactHeader = true,
                headerTrailing = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                    ) {
                        RpnToolPill(
                            icon = Icons.Filled.ManageAccounts,
                            label = stringResource(R.string.lbl_plan),
                            onClick = { navController.navigate(RPN_DASHBOARD_ROUTE) },
                        )
                        if (isSubExpired) {
                            TvButton(
                                text = stringResource(R.string.server_settings_start_rpn),
                                onClick = ::performRpnToggle,
                                enabled = !toggleInFlight,
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
                                modifier = Modifier.focusRequester(startFocus),
                            )
                        } else if (!u.hasTunnel) {
                            TvButton(
                                text = stringResource(R.string.ssv_toast_start_rethink) +
                                    if (waitingTunnel) "…" else "",
                                onClick = ::startRethinkTunnel,
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
                                modifier = Modifier.focusRequester(startFocus),
                            )
                        } else {
                            TvButton(
                                text = if (u.proxyStopped) {
                                    stringResource(R.string.server_settings_start_rpn)
                                } else {
                                    stringResource(R.string.server_settings_stop_proxies)
                                },
                                onClick = ::performRpnToggle,
                                enabled = !toggleInFlight,
                                destructive = !u.proxyStopped,
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
                                modifier = Modifier.focusRequester(startFocus),
                            )
                        }
                    }
                },
            ) {
                if (u.countries.isEmpty()) {
                    EmptyListBody(
                        onOpenFilter = {
                            if (!isSubExpired) showFilter = true
                        },
                        onRefresh = {
                            if (!isSubExpired) vm.refresh()
                        },
                    )
                } else {
                    val podVerticalAlignment = if (consoleTab == RpnConsoleTab.LOCATIONS) {
                        Alignment.TopCenter
                    } else {
                        Alignment.Center
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(bottom = 12.dp),
                        contentAlignment = podVerticalAlignment,
                    ) {
                        // Console Pod (760.dp Centered Pod)
                        Column(
                            modifier = Modifier
                                .widthIn(max = 760.dp)
                                .fillMaxWidth()
                                .then(
                                    if (consoleTab == RpnConsoleTab.LOCATIONS) {
                                        Modifier.fillMaxHeight()
                                    } else {
                                        Modifier
                                    },
                                )
                                .clip(TvShapes.ExtraLarge)
                                .background(TvColors.SurfaceContainer, TvShapes.ExtraLarge)
                                .border(1.dp, TvColors.Border, TvShapes.ExtraLarge),
                        ) {
                            // Top neutral header inside pod
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(TvColors.SurfaceContainerHigh)
                                    .padding(horizontal = 22.dp, vertical = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                if (ackInfo != null) {
                                    AckFailureBanner(
                                        info = ackInfo!!,
                                        onSupport = { navController.navigate("rpn/support") },
                                    )
                                }
                                RpnPodHeaderRow(
                                    selected = u.selected,
                                    statusText = statusText,
                                    statusActive = isSubExpired || (u.hasTunnel && !u.proxyStopped),
                                    severity = pillSeverity,
                                    expiryText = expiryText,
                                    liveCount = liveCount,
                                )
                                RpnPodTabStrip(
                                    activeTab = consoleTab,
                                    selectedCount = u.selectedCount,
                                    countriesCount = u.countries.size,
                                    enabled = !isSubExpired,
                                    onSelectTab = {
                                        if (!isSubExpired) consoleTab = it
                                    },
                                    modifier = Modifier.alpha(if (isSubExpired) 0.45f else 1f),
                                )
                            }

                            // Thin hairline divider separating pod header from pod body
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(TvColors.BorderVariant),
                            )

                            // Pod Body
                            val podBodyModifier = Modifier
                                .alpha(if (isSubExpired) 0.45f else 1f)
                            when (consoleTab) {
                                RpnConsoleTab.MESH -> {
                                    Column(
                                        modifier = podBodyModifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 22.dp, vertical = 16.dp),
                                        verticalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                text = stringResource(
                                                    R.string.tv_rpn_active_slots_fmt,
                                                    u.selectedCount,
                                                    MAX_SELECTIONS,
                                                ),
                                                style = MaterialTheme.typography.titleSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            RpnToolPill(
                                                icon = Icons.Filled.SwapHoriz,
                                                label = "${stringResource(R.string.cd_dns_crypt_relay_heading)} · ${u.relayOn}/${u.relayTotal}",
                                                highlighted = u.relayAll,
                                                enabled = !isSubExpired && u.relayTotal > 0 && !u.proxyStopped && u.hasTunnel && !relayInFlight,
                                                onClick = {
                                                    if (isSubExpired) return@RpnToolPill
                                                    val next = !u.relayAll
                                                    if (next && u.autoAutomation) {
                                                        pendingRelayTarget = true
                                                    } else {
                                                        runBulkRelay(next)
                                                    }
                                                },
                                            )
                                        }

                                        meshSlots.chunked(3).forEach { rowSlots ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                rowSlots.forEach { slot ->
                                                    Box(modifier = Modifier.weight(1f)) {
                                                        when (slot) {
                                                            is MeshSlot.Auto -> MeshAutoTile(
                                                                row = slot.row,
                                                                active = !isSubExpired && u.hasTunnel && !u.proxyStopped,
                                                                enabled = !isSubExpired,
                                                                onClick = {
                                                                    if (isSubExpired) return@MeshAutoTile
                                                                    navController.navigate(
                                                                        "rpn/server/" + Uri.encode(AUTO_SERVER_ID),
                                                                    )
                                                                },
                                                            )
                                                            is MeshSlot.Active -> MeshActiveExitTile(
                                                                row = slot.row,
                                                                busy = slot.row.key in busyKeys,
                                                                offline = isSubExpired || !u.hasTunnel || u.proxyStopped,
                                                                enabled = !isSubExpired,
                                                                onClick = {
                                                                    if (isSubExpired) return@MeshActiveExitTile
                                                                    navController.navigate(
                                                                        "rpn/server/" + Uri.encode(slot.row.key),
                                                                    )
                                                                },
                                                                onRemove = {
                                                                    if (isSubExpired) return@MeshActiveExitTile
                                                                    pendingRemove = slot.row
                                                                },
                                                            )
                                                            is MeshSlot.Empty -> MeshGhostSlotTile(
                                                                slotNumber = slot.slotNumber,
                                                                enabled = !isSubExpired,
                                                                onClick = {
                                                                    if (isSubExpired) return@MeshGhostSlotTile
                                                                    consoleTab = RpnConsoleTab.LOCATIONS
                                                                },
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                RpnConsoleTab.LOCATIONS -> {
                                    Column(
                                        modifier = podBodyModifier
                                            .fillMaxSize()
                                            .padding(horizontal = 20.dp, vertical = 12.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        // Anchored filter + quick-pick strip inside pod
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            TvSelectableChip(
                                                label = stringResource(R.string.tv_rpn_favourites_chip),
                                                selected = filter.favouritesOnly,
                                                enabled = !isSubExpired,
                                                onClick = {
                                                    if (isSubExpired) return@TvSelectableChip
                                                    filter = filter.copy(favouritesOnly = !filter.favouritesOnly)
                                                },
                                            )
                                            TvSelectableChip(
                                                label = stringResource(R.string.server_selection_filter_locations),
                                                selected = !filter.isEmpty() && !filter.favouritesOnly,
                                                enabled = !isSubExpired,
                                                onClick = {
                                                    if (isSubExpired) return@TvSelectableChip
                                                    showFilter = true
                                                },
                                            )
                                            if (!filter.isEmpty()) {
                                                TvSelectableChip(
                                                    label = stringResource(
                                                        R.string.tv_rpn_clear_filter_fmt,
                                                        describeFilter(context, filter),
                                                    ),
                                                    selected = true,
                                                    enabled = !isSubExpired,
                                                    onClick = {
                                                        if (isSubExpired) return@TvSelectableChip
                                                        filter = ServersFilter()
                                                    },
                                                )
                                            }
                                            frequent.take(3).forEach { fcc ->
                                                val cr = u.countries.firstOrNull { it.cc == fcc }
                                                if (cr != null) {
                                                    TvSelectableChip(
                                                        label = "${cr.flagEmoji} ${cr.countryName}",
                                                        selected = false,
                                                        enabled = !isSubExpired,
                                                        onClick = {
                                                            if (isSubExpired) return@TvSelectableChip
                                                            cr.cities.minByOrNull { effectiveLoad(it.load) }?.let { selectCity(it) }
                                                        },
                                                    )
                                                }
                                            }
                                        }

                                        if (visibleCountries.isEmpty()) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
                                                modifier = Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.tv_rpn_no_countries_match),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                )
                                                TvSelectableChip(
                                                    label = stringResource(R.string.lbl_reset),
                                                    selected = false,
                                                    enabled = !isSubExpired,
                                                    onClick = {
                                                        if (isSubExpired) return@TvSelectableChip
                                                        filter = ServersFilter()
                                                    },
                                                )
                                            }
                                        } else {
                                            LazyColumn(
                                                state = listState,
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                                contentPadding = PaddingValues(bottom = 14.dp),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .weight(1f),
                                            ) {
                                                val countryChunks = visibleCountries.chunked(2)
                                                countryChunks.forEachIndexed { chunkIdx, chunk ->
                                                    item(
                                                        key = "country-row-$chunkIdx-${chunk.first().cc}",
                                                        contentType = "country_row",
                                                    ) {
                                                        Row(
                                                            modifier = Modifier.fillMaxWidth(),
                                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                        ) {
                                                            chunk.forEach { country ->
                                                                val isMultiCity = country.cities.size > 1
                                                                val isExpanded = expandedCc == country.cc
                                                                Box(modifier = Modifier.weight(1f)) {
                                                                    CompactCountryCard(
                                                                        country = country,
                                                                        expanded = isExpanded,
                                                                        busy = country.cities.any { it.key in busyKeys },
                                                                        enabled = !isSubExpired,
                                                                        onClick = {
                                                                            if (isSubExpired) {
                                                                                return@CompactCountryCard
                                                                            } else if (isMultiCity) {
                                                                                expandedCc = if (isExpanded) null else country.cc
                                                                            } else {
                                                                                val single = country.cities.first()
                                                                                if (single.isEnabled) {
                                                                                    pendingRemove = single
                                                                                } else {
                                                                                    selectCity(single)
                                                                                }
                                                                            }
                                                                        },
                                                                        onFavourite = {
                                                                            if (!isSubExpired) toggleFavourite(country)
                                                                        },
                                                                    )
                                                                }
                                                            }
                                                            if (chunk.size == 1) {
                                                                Spacer(modifier = Modifier.weight(1f))
                                                            }
                                                        }
                                                    }

                                                    val expandedCountry = chunk.firstOrNull {
                                                        it.cc == expandedCc && it.cities.size > 1
                                                    }
                                                    if (expandedCountry != null) {
                                                        item(
                                                            key = "city-shelf-${expandedCountry.cc}",
                                                            contentType = "city_shelf",
                                                        ) {
                                                            InlineCityShelf(
                                                                country = expandedCountry,
                                                                busyKeys = busyKeys,
                                                                enabled = !isSubExpired,
                                                                onClose = {
                                                                    if (!isSubExpired) expandedCc = null
                                                                },
                                                                onToggleCity = { city ->
                                                                    if (isSubExpired) {
                                                                        return@InlineCityShelf
                                                                    } else if (city.isEnabled) {
                                                                        pendingRemove = city
                                                                    } else {
                                                                        selectCity(city)
                                                                    }
                                                                },
                                                                onOpenSelectedSlotSettings = { city ->
                                                                    if (!isSubExpired) {
                                                                        navController.navigate(
                                                                            "rpn/server/" + Uri.encode(city.key),
                                                                        )
                                                                    }
                                                                },
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                RpnConsoleTab.TOOLS -> {
                                    Column(
                                        modifier = podBodyModifier
                                            .fillMaxSize()
                                            .verticalScroll(rememberScrollState())
                                            .padding(horizontal = 22.dp, vertical = 16.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        toolSpecs.chunked(2).forEach { rowTools ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                rowTools.forEach { spec ->
                                                    PodToolTile(
                                                        spec = spec,
                                                        enabled = !isSubExpired,
                                                        modifier = Modifier.weight(1f),
                                                    )
                                                }
                                                if (rowTools.size == 1) {
                                                    Spacer(modifier = Modifier.weight(1f))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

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
            }
        }
    }

    // region dialogs

    if (showFilter) {
        var draft by remember(showFilter) { mutableStateOf(filter) }
        TvSheetDialog(
            title = stringResource(R.string.server_selection_filter_locations),
            onDismiss = { showFilter = false },
            confirmLabel = stringResource(R.string.lbl_apply),
            onConfirm = {
                filter = draft
                showFilter = false
            },
            dismissLabel = stringResource(R.string.lbl_cancel),
        ) {
            androidx.compose.material3.OutlinedTextField(
                value = draft.query,
                onValueChange = { draft = draft.copy(query = it) },
                label = { Text(stringResource(R.string.lbl_search)) },
                singleLine = true,
                colors = TvSurfaceStyles.outlinedTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(TvSpacing.CardGap))
            SettingSectionHeader(stringResource(R.string.server_selection_filter_by_load))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(2.dp),
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
            ) {
                LoadTier.entries.forEach { tier ->
                    TvSelectableChip(
                        label = stringResource(tier.labelRes),
                        selected = draft.tier == tier,
                        onClick = { draft = draft.copy(tier = tier) },
                    )
                }
            }
            Spacer(Modifier.height(TvSpacing.CardGap))
            SettingSectionHeader(stringResource(R.string.server_selection_filter_by_speed))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(2.dp),
                horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
            ) {
                TvSelectableChip(
                    label = stringResource(R.string.server_selection_filter_load_any),
                    selected = draft.minSpeed == 0,
                    onClick = { draft = draft.copy(minSpeed = 0) },
                )
                speedOptions.forEach { speed ->
                    TvSelectableChip(
                        label = "${formatRpnLinkSpeed(speed)}+",
                        selected = draft.minSpeed == speed,
                        onClick = { draft = draft.copy(minSpeed = speed) },
                    )
                }
            }
            Spacer(Modifier.height(TvSpacing.CardGap))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                TvSelectableChip(
                    label = stringResource(R.string.server_selection_filter_favourites_only),
                    selected = draft.favouritesOnly,
                    onClick = { draft = draft.copy(favouritesOnly = !draft.favouritesOnly) },
                )
                TvSelectableChip(
                    label = stringResource(R.string.lbl_reset),
                    selected = false,
                    onClick = { draft = ServersFilter() },
                )
            }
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

    if (showRecoveryDialog) {
        RpnEntitlementRecoveryDialog(
            onRecovered = {
                showRecoveryDialog = false
                autoCheckedMismatch = false
                reloadKey++
            },
            onRestoreDefaults = {
                showRecoveryDialog = false
                if (!VpnController.hasTunnel()) {
                    tvToast(context, context.getString(R.string.ssv_toast_start_rethink))
                } else {
                    confirmReset = true
                }
            },
            onResubscribe = {
                showRecoveryDialog = false
                navController.navigate("rpn/checkout?resubscribe=true")
            },
            onSupport = {
                showRecoveryDialog = false
                navController.navigate("rpn/support")
            },
            onDismiss = { showRecoveryDialog = false },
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
            stringResource(R.string.tv_rpn_removed_locations_title_fmt, removed.size)
        }
        val message = if (removed.size == 1) {
            stringResource(R.string.server_removal_subtitle)
        } else {
            stringResource(R.string.tv_rpn_removed_locations_msg_fmt, removed.size)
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

    serverError?.let { err ->
        TvMessageDialog(
            title = err.title,
            message = err.message,
            onDismiss = { serverError = null },
            confirmLabel = stringResource(R.string.contact_support_title),
            onConfirm = {
                serverError = null
                navController.navigate("rpn/support")
            },
            dismissLabel = stringResource(R.string.lbl_dismiss),
        )
    }

    // endregion
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RpnPodHeaderRow(
    selected: List<CityRow>,
    statusText: String,
    statusActive: Boolean,
    severity: PillSeverity,
    expiryText: String,
    liveCount: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TvStatusPill(
            text = statusText,
            active = statusActive,
            severity = severity,
        )

        // Overlapping active country flag medallions
        val flags = listOf("🌐") + selected.map { it.flagEmoji.ifBlank { "🏳️" } }
        Box(
            modifier = Modifier.width((26 + (flags.size - 1) * 18).dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            flags.forEachIndexed { idx, flag ->
                Box(
                    modifier = Modifier
                        .offset(x = (idx * 18).dp)
                        .size(28.dp)
                        .background(TvColors.SurfaceContainerHighest, CircleShape)
                        .border(1.dp, TvColors.Border, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = flag, style = MaterialTheme.typography.labelLarge)
                }
            }
        }

        Text(
            text = if (selected.isEmpty()) {
                stringResource(R.string.tv_rpn_automatic_routing)
            } else {
                selected.joinToString(" · ") { it.city.ifBlank { it.countryName } }
            },
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )

        if (liveCount.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .background(TvColors.SurfaceContainerHighest, TvShapes.ExtraSmall)
                    .padding(horizontal = 9.dp, vertical = 3.dp),
            ) {
                Text(
                    text = stringResource(R.string.rpn_stats_conn_count, liveCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = TvColors.Primary,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        if (expiryText.isNotEmpty()) {
            Text(
                text = stringResource(R.string.server_order_expires_fmt, expiryText),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RpnPodTabStrip(
    activeTab: RpnConsoleTab,
    selectedCount: Int,
    countriesCount: Int,
    enabled: Boolean = true,
    onSelectTab: (RpnConsoleTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(TvColors.SurfaceContainerLowest, TvShapes.Medium)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PodSegmentButton(
            label = stringResource(R.string.tv_rpn_tab_active_mesh_fmt, selectedCount, MAX_SELECTIONS),
            selected = activeTab == RpnConsoleTab.MESH,
            enabled = enabled,
            onClick = { onSelectTab(RpnConsoleTab.MESH) },
            modifier = Modifier.weight(1f),
        )
        PodSegmentButton(
            label = stringResource(R.string.tv_rpn_tab_browse_fmt, countriesCount),
            selected = activeTab == RpnConsoleTab.LOCATIONS,
            enabled = enabled,
            onClick = { onSelectTab(RpnConsoleTab.LOCATIONS) },
            modifier = Modifier.weight(1f),
        )
        PodSegmentButton(
            label = stringResource(R.string.tv_rpn_tab_tools),
            selected = activeTab == RpnConsoleTab.TOOLS,
            enabled = enabled,
            onClick = { onSelectTab(RpnConsoleTab.TOOLS) },
            modifier = Modifier.weight(1f),
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PodSegmentButton(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = TvSurfaceStyles.chipColors(selected = selected),
        border = TvSurfaceStyles.chipBorder(selected = selected, shape = TvShapes.Small),
        modifier = modifier.height(38.dp),
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PodToolTile(
    spec: ToolTileSpec,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = spec.onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
        colors = TvSurfaceStyles.rowColors(
            container = TvColors.SurfaceContainerHigh,
            content = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Medium),
        modifier = modifier
            .fillMaxWidth()
            .height(68.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = spec.icon,
                contentDescription = null,
                tint = TvColors.OnSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            val titleText = if (spec.experimental) {
                stringResource(
                    R.string.two_argument_space,
                    stringResource(spec.titleRes),
                    stringResource(R.string.lbl_experimental),
                )
            } else {
                stringResource(spec.titleRes)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(spec.subtitleRes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!spec.badge.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .background(TvColors.PrimaryContainer, TvShapes.ExtraSmall)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = spec.badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = TvColors.OnPrimaryContainer,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun MeshAutoTile(
    row: CityRow?,
    active: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val speed = row?.link?.let(::formatRpnLinkSpeed).orEmpty()
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
        colors = TvSurfaceStyles.rowColors(
            container = TvColors.SurfaceContainerHigh,
            content = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.interactiveBorder(
            shape = TvShapes.Medium,
            restingColor = TvColors.Border,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(86.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TvStatusDot(color = if (active) TvColors.Primary else TvColors.DisabledContent)
                    Text(
                        text = stringResource(R.string.tv_rpn_automatic_with_globe),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
            }
            val alwaysFallbackLabel = stringResource(R.string.tv_rpn_always_fallback)
            Text(
                text = buildString {
                    append(alwaysFallbackLabel)
                    if (speed.isNotEmpty()) append(" · $speed")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun MeshActiveExitTile(
    row: CityRow,
    busy: Boolean,
    offline: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    val dotColor = when {
        offline -> TvColors.DisabledContent
        row.isPendingTunnel -> TvColors.Warning
        else -> TvColors.Success
    }
    val speed = formatRpnLinkSpeed(row.link)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(86.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            onClick = onClick,
            enabled = enabled,
            shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
            colors = TvSurfaceStyles.selectableRowColors(selected = true),
            border = TvSurfaceStyles.interactiveBorder(
                shape = TvShapes.Medium,
                restingColor = TvColors.Primary.copy(alpha = 0.50f),
            ),
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 11.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TvStatusDot(color = dotColor)
                    Text(text = row.flagEmoji, style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = row.city.ifBlank { row.countryName },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (row.load > 0) "${row.load}%" else row.cc.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = TvColors.OnSurfaceVariant,
                        maxLines = 1,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (row.hopEnabled) {
                            Box(
                                modifier = Modifier
                                    .background(TvColors.SuccessContainer, TvShapes.ExtraSmall)
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.cd_dns_crypt_relay_heading),
                                    color = TvColors.Success,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                        if (speed.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .background(
                                        TvColors.SurfaceContainerHighest,
                                        TvShapes.ExtraSmall,
                                    )
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = speed,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }
        }
        Surface(
            onClick = onRemove,
            enabled = enabled && !busy,
            shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
            colors = TvSurfaceStyles.destructiveButtonColors(),
            border = TvSurfaceStyles.primaryButtonBorder(shape = TvShapes.Medium),
            modifier = Modifier
                .width(32.dp)
                .fillMaxHeight(),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.lbl_remove),
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun MeshGhostSlotTile(
    slotNumber: Int,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
        colors = TvSurfaceStyles.rowColors(
            container = TvColors.SurfaceContainerLowest,
            content = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        border = TvSurfaceStyles.interactiveBorder(
            shape = TvShapes.Medium,
            restingColor = TvColors.BorderVariant.copy(alpha = 0.6f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(86.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = null,
                    tint = TvColors.Primary,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = stringResource(R.string.tv_rpn_slot_fmt, slotNumber),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Text(
                text = stringResource(R.string.server_selection_add_tile),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RpnToolPill(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = TvSurfaceStyles.chipColors(selected = highlighted),
        border = TvSurfaceStyles.chipBorder(selected = highlighted, shape = TvShapes.Small),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CompactCountryCard(
    country: CountryRow,
    expanded: Boolean,
    busy: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    onFavourite: () -> Unit,
) {
    val activeCitiesCount = country.cities.count { it.isEnabled }
    val isMultiCity = country.cities.size > 1
    val peakSpeed = formatRpnLinkSpeed(country.cities.maxOfOrNull { it.link } ?: 0)
    val loadPct = bestLoad(country)
    val citiesCountText = if (isMultiCity) stringResource(R.string.tv_rpn_cities_count_fmt, country.cities.size) else null
    val subtitle = buildString {
        if (citiesCountText != null) {
            append(citiesCountText)
        } else {
            append(country.cities.first().city)
        }
        if (peakSpeed.isNotEmpty()) append(" · $peakSpeed")
        if (loadPct > 0) append(" · $loadPct%")
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            onClick = onClick,
            enabled = enabled && !busy,
            shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
            colors = TvSurfaceStyles.selectableRowColors(selected = country.isEnabled),
            border = TvSurfaceStyles.interactiveBorder(
                shape = TvShapes.Medium,
                restingColor = when {
                    expanded -> TvColors.Primary
                    country.isEnabled -> TvColors.Border
                    else -> TvColors.BorderVariant
                },
            ),
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(text = country.flagEmoji, style = MaterialTheme.typography.titleLarge)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = country.countryName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = if (country.isEnabled) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (activeCitiesCount > 0) {
                    Box(
                        modifier = Modifier
                            .background(TvColors.SuccessContainer, TvShapes.ExtraSmall)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = if (activeCitiesCount == 1) "✓" else "$activeCitiesCount✓",
                            color = TvColors.Success,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                if (isMultiCity) {
                    Icon(
                        imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        Surface(
            onClick = onFavourite,
            enabled = enabled,
            shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Medium),
            colors = TvSurfaceStyles.rowColors(
                container = if (country.isFavourite) TvColors.PrimaryContainer else TvColors.SurfaceContainerHigh,
                content = if (country.isFavourite) TvColors.Warning else MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Medium),
            modifier = Modifier
                .width(34.dp)
                .fillMaxHeight(),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                Icon(
                    imageVector = if (country.isFavourite) Icons.Filled.Star else Icons.Filled.StarBorder,
                    contentDescription = null,
                    tint = if (country.isFavourite) TvColors.Warning else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/**
 * Recessed inline city shelf spanning beneath a 2-country row when a
 * multi-city country is expanded. Only cities that are already in the
 * selected slots (`city.isEnabled`) expose a trailing settings button;
 * unselected cities show no trailing settings button.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun InlineCityShelf(
    country: CountryRow,
    busyKeys: Set<String>,
    enabled: Boolean = true,
    onClose: () -> Unit,
    onToggleCity: (CityRow) -> Unit,
    onOpenSelectedSlotSettings: (CityRow) -> Unit,
) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Medium,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerLowest,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Medium),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(
                        R.string.tv_rpn_select_city_fmt,
                        country.flagEmoji,
                        country.countryName,
                        country.cities.size,
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                TvSelectableChip(
                    label = stringResource(R.string.close),
                    selected = false,
                    enabled = enabled,
                    onClick = onClose,
                )
            }

            country.cities.chunked(2).forEach { rowCities ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    rowCities.forEach { city ->
                        Box(modifier = Modifier.weight(1f)) {
                            CompactCityShelfCard(
                                city = city,
                                busy = city.key in busyKeys,
                                enabled = enabled,
                                onToggle = { onToggleCity(city) },
                                onOpenDetail = if (city.isEnabled) {
                                    { onOpenSelectedSlotSettings(city) }
                                } else {
                                    null
                                },
                            )
                        }
                    }
                    if (rowCities.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CompactCityShelfCard(
    city: CityRow,
    busy: Boolean,
    enabled: Boolean = true,
    onToggle: () -> Unit,
    onOpenDetail: (() -> Unit)?,
) {
    val speed = formatRpnLinkSpeed(city.link)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(58.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            onClick = onToggle,
            enabled = enabled && !busy,
            shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
            colors = TvSurfaceStyles.selectableRowColors(selected = city.isEnabled),
            border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Small),
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = city.city,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (city.isEnabled) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val cityLoadText = if (city.load > 0) {
                        stringResource(R.string.tv_rpn_city_load_fmt, city.load)
                    } else {
                        null
                    }
                    Text(
                        text = buildString {
                            if (speed.isNotEmpty()) append(speed)
                            if (cityLoadText != null) {
                                if (isNotEmpty()) append(" · ")
                                append(cityLoadText)
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    modifier = Modifier
                        .background(
                            if (city.isEnabled) TvColors.SuccessContainer else TvColors.PrimaryContainer,
                            TvShapes.ExtraSmall,
                        )
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = when {
                            busy -> "…"
                            city.isEnabled -> "✓"
                            else -> "+"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (city.isEnabled) TvColors.Success else TvColors.Primary,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
        // Only show trailing settings button when this city is part of the selected slots
        if (onOpenDetail != null) {
            Surface(
                onClick = onOpenDetail,
                enabled = enabled,
                shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
                colors = TvSurfaceStyles.rowColors(
                    container = TvColors.SurfaceContainerHigh,
                    content = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
                border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Small),
                modifier = Modifier
                    .width(34.dp)
                    .fillMaxHeight(),
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                    Icon(
                        imageVector = Icons.Filled.Tune,
                        contentDescription = stringResource(R.string.lbl_configure),
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }
    }
}

/** The recovery card shown only when no cached server catalog exists yet. */
@Composable
private fun RecoveryCard(
    title: String,
    hint: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    showReset: Boolean,
    showSecondaryActions: Boolean = true,
    onReset: () -> Unit,
    onPlan: () -> Unit,
    onReport: () -> Unit,
    primaryFocus: FocusRequester,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 36.dp),
    ) {
        Text(text = title, style = MaterialTheme.typography.headlineSmall)
        Text(
            text = hint,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(6.dp))
        TvButton(
            text = primaryLabel,
            onClick = onPrimary,
            modifier = Modifier
                .width(280.dp)
                .focusRequester(primaryFocus),
        )
        if (showReset) {
            TvButton(
                text = stringResource(R.string.lbl_reset),
                onClick = onReset,
                modifier = Modifier.width(280.dp),
                containerColor = TvColors.SurfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
            )
        }
        if (showSecondaryActions) {
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap)) {
                TvButton(
                    text = stringResource(R.string.tv_rpn_plan_and_account),
                    onClick = onPlan,
                    containerColor = TvColors.SurfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
                TvButton(
                    text = stringResource(R.string.contact_support_title),
                    onClick = onReport,
                    containerColor = TvColors.SurfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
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
        TvButton(
            text = stringResource(R.string.server_selection_error_retry),
            onClick = onRefresh,
            modifier = Modifier.width(280.dp),
        )
        TvButton(
            text = stringResource(R.string.server_selection_filter_locations),
            onClick = onOpenFilter,
            modifier = Modifier.width(280.dp),
            containerColor = TvColors.SurfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        )
    }
}

private fun effectiveLoad(load: Int): Int = if (load > 0) load else Int.MAX_VALUE

private fun bestLoad(country: CountryRow): Int =
    country.cities.minByOrNull { effectiveLoad(it.load) }?.load ?: 0

private fun CityRow.matches(f: ServersFilter): Boolean {
    val q = f.query.trim().lowercase()
    if (q.isNotEmpty() && !(city.lowercase().contains(q) || countryName.lowercase().contains(q) || cc.lowercase().contains(q))) {
        return false
    }
    f.tier.range?.let { if (load !in it) return false }
    if (f.minSpeed > 0 && link < f.minSpeed) return false
    return true
}

private fun filterCountries(countries: List<CountryRow>, f: ServersFilter): List<CountryRow> =
    countries
        .filter { !f.favouritesOnly || it.isFavourite }
        .map { c -> c.copy(cities = c.cities.filter { it.matches(f) }) }
        .filter { it.cities.isNotEmpty() }

private fun describeFilter(context: Context, f: ServersFilter): String {
    val parts = buildList {
        if (f.query.isNotBlank()) add("\"${f.query.trim()}\"")
        if (f.tier != LoadTier.ANY) add(context.getString(f.tier.labelRes))
        if (f.minSpeed > 0) add("${formatRpnLinkSpeed(f.minSpeed)}+")
        if (f.favouritesOnly) add(context.getString(R.string.server_selection_filter_favourites).lowercase())
    }
    return parts.joinToString(", ").ifEmpty { context.getString(R.string.settings_notification_desc3).lowercase() }
}

private fun formatCompactRpnCount(count: Int): String = when {
    count >= 1_000_000 -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
    count >= 1_000 -> String.format(Locale.US, "%.1fK", count / 1_000.0)
    else -> count.toString()
}

/**
 * Builds the full list model. Whenever Room/cache holds real server rows
 * (`realServers.isNotEmpty()`), returns [ServersState.Ready] even if the
 * VPN tunnel or RPN proxy is currently stopped so the user can always
 * inspect active & available locations.
 */
private suspend fun loadCachedOrStoppedEmpty(
    countryRepo: CountryConfigRepository,
    subRepo: SubscriptionStatusRepository,
): ServersState {
    val cachedServers = runCatching { RpnProxyManager.getCachedWinServers() }.getOrDefault(emptyList())
    val cachedReal = cachedServers.filter { !it.id.equals(AUTO_SERVER_ID, true) }
    return if (cachedReal.isNotEmpty()) {
        ServersState.Ready(buildReady(cachedServers, registered = false, countryRepo, subRepo))
    } else {
        ServersState.StoppedEmpty
    }
}

private suspend fun loadServersUi(
    retryFetch: Boolean,
    countryRepo: CountryConfigRepository,
    subRepo: SubscriptionStatusRepository,
    onPhase: (ServersState) -> Unit,
): ServersState = withContext(Dispatchers.IO) {
    if (!RpnProxyManager.hasValidSubscription()) {
        return@withContext loadCachedOrStoppedEmpty(countryRepo, subRepo)
    }
    var hasTunnel = VpnController.hasTunnel()
    var registered = ensureWinRegisteredForUi()
    if (!RpnProxyManager.hasValidSubscription()) {
        return@withContext loadCachedOrStoppedEmpty(countryRepo, subRepo)
    }
    val rpnActive = RpnProxyManager.isRpnActive()

    var servers = if (retryFetch) {
        runCatching { RpnProxyManager.updateWinProxy() }
            .getOrNull()
            ?: runCatching { RpnProxyManager.getWinServers() }.getOrDefault(emptyList())
    } else {
        runCatching { RpnProxyManager.getWinServers() }.getOrDefault(emptyList())
    }
    var realServers = servers.filter { !it.id.equals(AUTO_SERVER_ID, true) }

    if (realServers.isNotEmpty()) {
        return@withContext ServersState.Ready(buildReady(servers, registered, countryRepo, subRepo))
    }

    if (!hasTunnel) {
        return@withContext ServersState.NoTunnel
    }

    if (!rpnActive) {
        return@withContext ServersState.StoppedEmpty
    }

    if (!registered) {
        return@withContext ServersState.FetchError
    }

    onPhase(ServersState.Registering)
    val deadline = System.currentTimeMillis() + REGISTRATION_TIMEOUT_MS
    while (System.currentTimeMillis() < deadline) {
        delay(REGISTRATION_POLL_MS)
        if (!RpnProxyManager.hasValidSubscription()) {
            return@withContext ServersState.StoppedEmpty
        }
        hasTunnel = VpnController.hasTunnel()
        if (!hasTunnel) return@withContext ServersState.NoTunnel
        registered = runCatching { VpnController.isWinRegistered() }.getOrDefault(false)
        servers = runCatching { RpnProxyManager.getWinServers() }.getOrDefault(emptyList())
        realServers = servers.filter { !it.id.equals(AUTO_SERVER_ID, true) }
        if (registered && realServers.isNotEmpty()) break
    }
    if (!registered || realServers.isEmpty()) return@withContext ServersState.FetchError

    ServersState.Ready(buildReady(servers, registered, countryRepo, subRepo))
}

/** Shared tail of the model build once the catalog is known to be usable. */
private suspend fun buildReady(
    servers: List<CountryConfig>,
    registered: Boolean,
    countryRepo: CountryConfigRepository,
    subRepo: SubscriptionStatusRepository,
): ServersUi {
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
        val best = configs.minByOrNull { effectiveLoad(it.load) } ?: configs.first()
        val pending = VpnController.hasTunnel() &&
            runCatching { VpnController.getWinByKey(key) }.getOrNull() == null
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
            hopEnabled = configs.any { it.hopEnabled } || enabledNonAuto.any { it.key == key && it.hopEnabled },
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
                    val rep = cityGroup.firstOrNull { it.isEnabled }
                        ?: cityGroup.minByOrNull { effectiveLoad(it.load) }
                        ?: cityGroup.first()
                    CityRow(
                        cc = cc,
                        countryName = rep.countryName.ifBlank { cc },
                        flagEmoji = rep.flagEmoji,
                        key = rep.key,
                        city = rep.serverLocation,
                        load = cityGroup.minByOrNull { effectiveLoad(it.load) }?.load ?: 0,
                        link = cityGroup.maxOfOrNull { it.link } ?: 0,
                        isEnabled = cityGroup.any { it.isEnabled },
                        isPendingTunnel = false,
                        hopEnabled = cityGroup.any { it.hopEnabled },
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

    val tunnelExpiry = runCatching { VpnController.getWinExpiryTs() ?: 0L }.getOrDefault(0L)
    val sub = if (tunnelExpiry > 0L) null else runCatching { subRepo.getCurrentSubscription() }.getOrNull()
    val expiryMs = when {
        tunnelExpiry > 0L -> tunnelExpiry
        sub?.accountExpiry?.let { it > 0L && it != Long.MAX_VALUE } == true -> sub.accountExpiry
        sub?.billingExpiry?.let { it > 0L && it != Long.MAX_VALUE } == true -> sub.billingExpiry
        else -> 0L
    }

    return ServersUi(
        proxyStopped = !RpnProxyManager.isRpnActive(),
        hasTunnel = VpnController.hasTunnel(),
        auto = autoRow,
        selected = selected,
        countries = countries,
        frequentCcs = frequent,
        relayOn = enabledNonAuto.count { it.hopEnabled },
        relayTotal = enabledNonAuto.size,
        autoAutomation = runCatching { RpnProxyManager.isAutoAutomationEnabled() }.getOrDefault(false),
        expiryMs = expiryMs,
    )
}

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx.applicationContext, msg, Toast.LENGTH_LONG)
}
