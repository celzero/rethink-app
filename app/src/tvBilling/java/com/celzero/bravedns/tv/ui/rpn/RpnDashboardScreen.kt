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
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.AddCard
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.ManageAccounts
import androidx.compose.material.icons.filled.QueryStats
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SupportAgent
import androidx.compose.material.icons.filled.TravelExplore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.livedata.observeAsState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import com.celzero.bravedns.R
import com.celzero.bravedns.database.ConnectionTrackerDAO
import com.celzero.bravedns.database.SubscriptionStatus
import com.celzero.bravedns.database.SubscriptionStatusRepository
import com.celzero.bravedns.iab.DeviceNotRegisteredNotifier
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.iab.PurchaseConflictNotifier
import com.celzero.bravedns.iab.ServerApiError
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2
import com.celzero.bravedns.rpnproxy.SubscriptionUiStateResolver
import com.celzero.bravedns.rpnproxy.SubscriptionUiStateResolver.PurchaseUiModel
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvCompactShortcutCard
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.rememberTvVpnStarter
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import androidx.tv.material3.Text
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.viewmodel.ServerSelectionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

private const val RESET_STATUS_POLL_INTERVAL_MS = 1_500L

/** Everything the hero card renders, resolved off the main thread. */
internal data class DashboardUi(
    val statusText: String,
    val statusKind: RpnStatusKind,
    val planName: String,
    val purchasedDate: String,
    val identityLine: String,
    val who: String,
    val expiryDateText: String,
    val model: PurchaseUiModel,
    val isActiveEntitlement: Boolean,
    val hasValidSubscription: Boolean = false,
    val isOneTime: Boolean = false,
    val resubscribeReady: Boolean = false,
)

private data class ServerErrorUi(val title: String, val message: String)

/**
 * TV port of `RethinkPlusDashboardFragment`: entitlement hero, entries
 * into checkout / servers / manage / order-history, the RPN
 * restore-defaults flow (with progress dialog) driven by
 * [ServerSelectionViewModel], the ack-failure banner and the one-shot
 * server-error observers.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnDashboardScreen(navController: NavController) {
    val context = LocalContext.current
    val repo = koinInject<SubscriptionStatusRepository>()
    val vm: ServerSelectionViewModel = viewModel()
    val scope = rememberCoroutineScope()
    val vpnState by VpnController.connectionStatus.observeAsState()

    var reloadKey by remember { mutableIntStateOf(0) }
    var toggleInFlight by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var resetInProgress by remember { mutableStateOf(false) }
    var resetStatusIndex by remember { mutableIntStateOf(0) }
    var serverError by remember { mutableStateOf<ServerErrorUi?>(null) }
    var resubscribePromptShown by rememberSaveable { mutableStateOf(false) }
    var showResubscribe by remember { mutableStateOf(false) }
    val launchVpnStarter = rememberTvVpnStarter { reloadKey++ }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                reloadKey++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val banner by produceState<DashboardUi?>(initialValue = null, reloadKey) {
        RpnProxyManager.collectSubscriptionState().collect { st ->
            value = withContext(Dispatchers.IO) { buildDashboardUi(context, repo, st) }
        }
    }

    val ackInfo by InAppBillingHandler.ackFailureFlow.collectAsStateWithLifecycle()

    // One-shot server API errors; consumed by nulling the LiveData.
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
                    serverError = ServerErrorUi(title = errUi.title, message = errUi.message)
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

    // Cycle the reset progress message the way the phone dialog does.
    LaunchedEffect(resetInProgress) {
        while (resetInProgress) {
            resetStatusIndex++
            delay(RESET_STATUS_POLL_INTERVAL_MS)
        }
    }

    val ui = banner
    val proxyStopped by produceState(initialValue = !RpnProxyManager.isRpnActive(), reloadKey, ui, vpnState) {
        value = withContext(Dispatchers.IO) { !RpnProxyManager.isRpnActive() }
    }

    fun toggleProxy() {
        if (toggleInFlight) return
        if (proxyStopped && ui?.hasValidSubscription != true) {
            navController.navigate("rpn/checkout")
            return
        }
        val starting = proxyStopped
        toggleInFlight = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) { toggleRpn() }
            toggleInFlight = false
            if (ok) {
                if (starting && !VpnController.hasTunnel()) {
                    launchVpnStarter()
                }
                reloadKey++
            } else {
                tvToast(context, context.getString(R.string.something_went_wrong))
            }
        }
    }

    // Live 1h connection count for the stats row, same DAO call the
    // phone's pulse chip uses; refreshed when the dashboard reloads.
    val connDao: ConnectionTrackerDAO = koinInject()
    val liveCount by produceState("", ui?.who ?: "", reloadKey) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                formatCompact(
                    connDao.countConnectionsByProxyPrefix(
                        com.celzero.firestack.backend.Backend.RpnWin,
                        System.currentTimeMillis() - 3_600_000L,
                    ),
                )
            }.getOrDefault("")
        }
    }

    // One-time resubscribe prompt for a confirmed cancelled subscription.
    LaunchedEffect(ui?.resubscribeReady) {
        if (ui?.resubscribeReady == true && !resubscribePromptShown) {
            resubscribePromptShown = true
            showResubscribe = true
        }
    }
    TvScreenScaffold(
        title = stringResource(R.string.tv_rpn_dash_title),
        subtitle = when {
            ui == null -> stringResource(R.string.rpn_status_syncing)
            else -> ui.statusText
        },
        compactHeader = true,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 940.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
            ) {
                ackInfo?.let { info ->
                    AckFailureBanner(info = info, onSupport = { navController.navigate("rpn/support") })
                }

                HeroCard(
                    ui = ui,
                    proxyStopped = proxyStopped,
                    toggleInFlight = toggleInFlight,
                    onToggle = ::toggleProxy,
                )

                // Straight-line Home-style quick shortcuts for frequent tools.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 2.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                ) {
                    TvCompactShortcutCard(
                        icon = Icons.Filled.TravelExplore,
                        title = stringResource(R.string.tv_rpn_dash_locations),
                        accent = TvColors.OnSurfaceVariant,
                        accentContainer = Color.Transparent,
                        onClick = { navController.navigate(RPN_SERVERS_ROUTE) },
                    )
                    TvCompactShortcutCard(
                        icon = Icons.Filled.Apps,
                        title = stringResource(R.string.fapps_bypass_block_dialog_title),
                        accent = TvColors.OnSurfaceVariant,
                        accentContainer = Color.Transparent,
                        onClick = { navController.navigate("proxy/rpn-bypass") },
                    )
                    TvCompactShortcutCard(
                        icon = Icons.Filled.Hub,
                        title = stringResource(
                            R.string.two_argument_space,
                            stringResource(R.string.tv_rpn_dash_remote_service),
                            stringResource(R.string.lbl_experimental),
                        ),
                        accent = TvColors.OnSurfaceVariant,
                        accentContainer = Color.Transparent,
                        onClick = { navController.navigate("proxy/rpn-remote-service") },
                    )
                    TvCompactShortcutCard(
                        icon = Icons.Filled.QueryStats,
                        title = stringResource(R.string.title_statistics),
                        badge = liveCount.takeIf { it.isNotEmpty() && it != "0" },
                        accent = TvColors.OnSurfaceVariant,
                        accentContainer = Color.Transparent,
                        onClick = { navController.navigate("rpn/stats") },
                    )
                    if (ui?.hasValidSubscription == true) {
                        TvCompactShortcutCard(
                            icon = Icons.Filled.Speed,
                            title = stringResource(R.string.tv_rpn_dash_ping),
                            accent = TvColors.OnSurfaceVariant,
                            accentContainer = Color.Transparent,
                            onClick = { navController.navigate("rpn/ping") },
                        )
                    }
                    TvCompactShortcutCard(
                        icon = Icons.Filled.SupportAgent,
                        title = stringResource(R.string.contact_support_title),
                        accent = TvColors.OnSurfaceVariant,
                        accentContainer = Color.Transparent,
                        onClick = { navController.navigate("rpn/support") },
                    )
                }

                SettingSectionHeader(stringResource(R.string.tv_rpn_dash_subs_billing))

                when {
                    ui?.model is PurchaseUiModel.Valid && ui.isActiveEntitlement && ui.isOneTime -> {
                        RpnActionRow(
                            label = stringResource(R.string.tv_rpn_dash_extend_title),
                            support = stringResource(R.string.tv_rpn_dash_extend_desc),
                            icon = Icons.Filled.AddCard,
                            onClick = { navController.navigate("rpn/checkout?extend=true") },
                        )
                    }
                    ui?.model is PurchaseUiModel.Lapsed || ui?.resubscribeReady == true -> {
                        RpnActionRow(
                            label = stringResource(R.string.resubscribe_title),
                            support = stringResource(R.string.tv_rpn_dash_resubscribe_desc),
                            icon = Icons.Filled.AddCard,
                            onClick = {
                                val target = if (ui?.resubscribeReady == true) {
                                    "rpn/checkout?extend=false&resubscribe=true"
                                } else {
                                    "rpn/checkout"
                                }
                                navController.navigate(target)
                            },
                        )
                    }
                    ui != null && !ui.hasValidSubscription -> {
                        RpnActionRow(
                            label = stringResource(R.string.get_rpn),
                            support = stringResource(R.string.tv_rpn_dash_get_desc),
                            icon = Icons.Filled.AddCard,
                            onClick = { navController.navigate("rpn/checkout") },
                        )
                    }
                }

                RpnActionRow(
                    label = stringResource(R.string.manage_purchase_title),
                    support = stringResource(R.string.manage_subscription_desc),
                    icon = Icons.Filled.ManageAccounts,
                    onClick = { navController.navigate("rpn/manage") },
                )
                RpnActionRow(
                    label = stringResource(R.string.tv_rpn_dash_entitlement_title),
                    support = stringResource(R.string.tv_rpn_dash_entitlement_desc),
                    icon = Icons.Filled.ManageAccounts,
                    onClick = { navController.navigate("rpn/entitlement") },
                )
                RpnActionRow(
                    label = stringResource(R.string.payment_history_title),
                    icon = Icons.AutoMirrored.Filled.ReceiptLong,
                    onClick = { navController.navigate("rpn/history") },
                )
                RpnActionRow(
                    label = stringResource(R.string.server_order_title),
                    icon = Icons.AutoMirrored.Filled.ReceiptLong,
                    onClick = { navController.navigate("rpn/orders") },
                )
                RpnActionRow(
                    label = stringResource(R.string.rpn_restore_confirm_title),
                    support = stringResource(R.string.tv_rpn_dash_restore_desc),
                    icon = Icons.Filled.Autorenew,
                    onClick = {
                        if (!VpnController.hasTunnel()) {
                            tvToast(context, context.getString(R.string.ssv_toast_start_rethink))
                        } else {
                            confirmReset = true
                        }
                    },
                )
                Spacer(Modifier.height(TvSpacing.SectionGap))
            }
        }
    }

    if (showResubscribe) {
        TvMessageDialog(
            title = stringResource(R.string.lbl_cancelled),
            message = stringResource(R.string.rpn_overhauled_cancel_purchase_desc),
            onDismiss = { showResubscribe = false },
            confirmLabel = stringResource(R.string.resubscribe_title),
            onConfirm = {
                showResubscribe = false
                navController.navigate("rpn/checkout?extend=false&resubscribe=true")
            },
            dismissLabel = stringResource(R.string.lbl_cancel),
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
        val statuses = listOf(
            R.string.rpn_restore_dialog_status_unregistering,
            R.string.rpn_restore_dialog_status_fetching,
            R.string.rpn_restore_dialog_status_registering,
            R.string.rpn_restore_dialog_status_refreshing,
        )
        TvMessageDialog(
            title = stringResource(R.string.rpn_restore_confirm_title),
            message = stringResource(statuses[resetStatusIndex % statuses.size]) +
                "\n" + stringResource(R.string.progress_do_not_close),
            onDismiss = {},
            confirmLabel = "",
            onConfirm = null,
            spinner = true,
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
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HeroCard(
    ui: DashboardUi?,
    proxyStopped: Boolean,
    toggleInFlight: Boolean,
    onToggle: () -> Unit,
) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Panel,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Panel),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (ui != null) {
                    RpnStatusChip(text = ui.statusText, kind = ui.statusKind)
                    Spacer(Modifier.width(TvSpacing.CardGap))
                }
                if (ui?.who?.isNotEmpty() == true) {
                    Text(
                        text = ui.who,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.weight(1f))
                val hasValid = ui?.hasValidSubscription == true
                val ctaLabel = when {
                    !proxyStopped -> stringResource(R.string.server_settings_stop_proxies)
                    ui == null -> stringResource(R.string.rpn_status_syncing)
                    hasValid -> stringResource(R.string.server_settings_start_rpn)
                    ui.model is PurchaseUiModel.Lapsed -> stringResource(R.string.resubscribe_title)
                    else -> stringResource(R.string.get_rpn)
                }
                TvButton(
                    text = ctaLabel,
                    enabled = ui != null && !toggleInFlight,
                    destructive = !proxyStopped,
                    onClick = onToggle,
                )
            }
            Text(
                text = ui?.planName ?: stringResource(R.string.rpn_status_syncing),
                style = MaterialTheme.typography.headlineSmall,
            )
            if (ui != null) {
                Text(
                    text = stringResource(R.string.rpn_overhauled_purchased_date_label, ui.purchasedDate),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (ui.expiryDateText.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.tv_rpn_expires_fmt, ui.expiryDateText),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (ui.identityLine.isNotBlank()) {
                    Text(
                        text = ui.identityLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Mirrors `RethinkPlusDashboardFragment.loadSubscriptionBanner` + `populateBanner`. */
internal suspend fun buildDashboardUi(
    ctx: Context,
    repo: SubscriptionStatusRepository,
    state: SubscriptionStateMachineV2.SubscriptionState,
): DashboardUi {
    return withContext(Dispatchers.IO) {
        val sub = runCatching { repo.getCurrentSubscription() }.getOrNull()
        val deviceId = runCatching { InAppBillingHandler.getStoredDeviceIdForCid(sub?.accountId) }.getOrDefault("")
        val tunnelExpiry = runCatching<Long?> { VpnController.getWinExpiryTs() }.getOrNull() ?: 0L
        val expiry = when {
            tunnelExpiry > 0L -> tunnelExpiry
            sub?.accountExpiry?.let { it > 0L && it != Long.MAX_VALUE } == true -> sub.accountExpiry
            sub?.billingExpiry?.let { it > 0L && it != Long.MAX_VALUE } == true -> sub.billingExpiry
            else -> 0L
        }
        val expiryHex = expiry.takeIf { it > 0L }?.toString(16).orEmpty()
        val who = runCatching { VpnController.getWinIdentifier() }.getOrNull().orEmpty()

        val model = SubscriptionUiStateResolver.resolve(state, sub)
        val dbRowCancelled = sub?.status == SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id
        val playConfirmsRenewal =
            runCatching { RpnProxyManager.getSubscriptionData()?.purchaseDetail?.isAutoRenewing }
                .getOrNull() == true
        val effectivelyCancelled = dbRowCancelled && !playConfirmsRenewal

        // Resubscribe prompt gate, mirroring
        // ServerSelectionFragment.maybeShowResubscribePrompt(): DB row
        // cancelled, the machine or its data confirming it, Play not
        // auto-renewing, not a one-time product, and the DB row belonging
        // to the purchase the machine knows about.
        val machineStateCancelled = state.isCancelled
        val machineDataCancelled = runCatching {
            RpnProxyManager.getSubscriptionData()?.subscriptionStatus?.status ==
                SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id
        }.getOrDefault(false)
        val purchaseDetail = runCatching { RpnProxyManager.getSubscriptionData()?.purchaseDetail }.getOrNull()
        val productId = sub?.productId ?: purchaseDetail?.productId.orEmpty()
        val planId = sub?.planId ?: purchaseDetail?.planId.orEmpty()
        val isOneTime = isOneTimeProduct(productId, planId)
        val dbToken = sub?.purchaseToken.orEmpty()
        val machineToken = purchaseDetail?.purchaseToken.orEmpty()
        val tokensMatch = dbToken.isNotBlank() &&
            machineToken.isNotBlank() &&
            dbToken == machineToken
        val resubscribeReady = dbRowCancelled && !playConfirmsRenewal && !isOneTime &&
            purchaseDetail != null && (machineStateCancelled || machineDataCancelled) && tokensMatch

        val (statusText, kind) = resolveStatusChip(ctx, state, model, effectivelyCancelled)
        val fmt = heroDateFormat()

        val planName: String
        val purchasedDate: String
        val identityLine: String
        when (model) {
            is PurchaseUiModel.Loading -> {
                planName = ctx.getString(R.string.rpn_status_syncing)
                purchasedDate = ctx.getString(R.string.lbl_not_available_short)
                identityLine = ""
            }
            is PurchaseUiModel.NoPurchase -> {
                planName = ctx.getString(R.string.rpn_no_active_plan_title)
                purchasedDate = ctx.getString(R.string.lbl_not_available_short)
                identityLine = ""
            }
            is PurchaseUiModel.Lapsed -> {
                planName = resolvePlanFromData(ctx, model.sub?.productId, model.sub?.planId, model.sub?.productTitle)
                purchasedDate = formatHeroDate(fmt, model.sub?.purchaseTime ?: 0)
                    ?: ctx.getString(R.string.lbl_not_available_short)
                identityLine = heroIdentityLine(
                    model.sub?.purchaseToken.orEmpty(),
                    model.sub?.accountId.orEmpty(),
                    deviceId,
                    expiryHex,
                )
            }
            is PurchaseUiModel.Valid -> {
                planName = resolvePlanFromData(ctx, sub?.productId, sub?.planId, sub?.productTitle)
                purchasedDate = formatHeroDate(fmt, sub?.purchaseTime ?: 0)
                    ?: ctx.getString(R.string.placeholder_dash)
                identityLine = heroIdentityLine(
                    sub?.purchaseToken.orEmpty(),
                    sub?.accountId.orEmpty(),
                    deviceId,
                    expiryHex,
                )
            }
        }

        DashboardUi(
            statusText = statusText,
            statusKind = kind,
            planName = planName,
            purchasedDate = purchasedDate,
            identityLine = identityLine,
            who = who,
            expiryDateText = formatHeroDate(fmt, expiry).orEmpty(),
            model = model,
            isActiveEntitlement = state.isActive && !effectivelyCancelled,
            hasValidSubscription = state.hasValidSubscription,
            isOneTime = isOneTime,
            resubscribeReady = resubscribeReady,
        )
    }
}

/** Plan name preferring the live purchase detail, falling back to the DB row. */
private fun resolvePlanFromData(ctx: Context, productId: String?, planId: String?, title: String?): String {
    val fromData = RpnProxyManager.getSubscriptionData()?.let { data ->
        val pid = data.purchaseDetail?.productId.orEmpty()
        val plid = data.purchaseDetail?.planId.orEmpty()
        resolveTvPlanName(
            ctx,
            pid,
            plid,
            data.purchaseDetail?.productTitle.orEmpty(),
        )
    }.orEmpty()
    return fromData.ifBlank {
        resolveTvPlanName(ctx, productId.orEmpty(), planId.orEmpty(), title.orEmpty())
    }.ifBlank { ctx.getString(R.string.lbl_not_available_short) }
}

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx, msg, Toast.LENGTH_LONG)
}

/** Compact count rendering shared with the phone's pulse chip. */
private fun formatCompact(count: Int): String = when {
    count >= 1_000_000 -> String.format("%.1fM", count / 1_000_000.0)
    count >= 1_000 -> String.format("%.1fK", count / 1_000.0)
    else -> count.toString()
}
