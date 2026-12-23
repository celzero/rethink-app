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
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.AddCard
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CurrencyExchange
import androidx.compose.material.icons.filled.Shop
import androidx.compose.material.icons.filled.SupportAgent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.celzero.bravedns.tv.ui.common.TvQrDialog
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.canResolveNonStubActivity
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import androidx.tv.material3.Text
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.viewmodel.ManagePurchaseViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

private const val TAG = "RpnTvManage"

/** Render model for the manage hero + gated action rows. */
internal data class ManageUi(
    val statusText: String,
    val statusKind: RpnStatusKind,
    val planName: String,
    val purchasedDate: String,
    val identityLine: String,
    val who: String,
    val model: PurchaseUiModel,
    val state: SubscriptionStateMachineV2.SubscriptionState,
    val isOneTime: Boolean,
    val showRefund: Boolean,
    val showCancel: Boolean,
    val isActive: Boolean,
    val hasPurchaseRow: Boolean,
)

/**
 * TV port of `RethinkPlusManagePurchaseFragment`: plan status hero plus
 * order history / manage-on-Play / refund / cancel actions, with the
 * same row gating (disabled at alpha 0.38, manage-on-Play hidden for
 * one-time products, cancel/refund offered per revoke window).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnManageScreen(navController: NavController) {
    val context = LocalContext.current
    val repo = koinInject<SubscriptionStatusRepository>()
    val vm: ManagePurchaseViewModel = viewModel()

    var reloadKey by remember { mutableIntStateOf(0) }
    var confirmCancel by remember { mutableStateOf(false) }
    var confirmRevoke by remember { mutableStateOf(false) }
    var opMessage by remember { mutableStateOf<String?>(null) }
    var opIsCancel by remember { mutableStateOf(false) }
    var alreadyEnded by remember { mutableStateOf(false) }
    var playSubsQrUrl by remember { mutableStateOf<String?>(null) }

    val serverApiError by InAppBillingHandler.serverApiErrorLiveData.observeAsState()
    var shownServerError by remember { mutableStateOf<ManageServerErrorUi?>(null) }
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
                    shownServerError = ManageServerErrorUi(title = errUi.title, message = errUi.message)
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

    val ui by produceState<ManageUi?>(initialValue = null, reloadKey) {
        RpnProxyManager.collectSubscriptionState().collect { st ->
            value = withContext(Dispatchers.IO) { buildManageUi(context, repo, st) }
        }
    }

    val ackInfo by InAppBillingHandler.ackFailureFlow.collectAsStateWithLifecycle()

    // Re-sync purchases when returning from the Play subscriptions page.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                reloadKey++
                InAppBillingHandler.fetchPurchases(
                    listOf(
                        InAppBillingHandler.PRODUCT_TYPE_SUBS,
                        InAppBillingHandler.PRODUCT_TYPE_INAPP,
                    ),
                )
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Cancel / revoke operation lifecycle → progress dialog / toasts.
    LaunchedEffect(Unit) {
        vm.operationState.collect { state ->
            when (state) {
                is ManagePurchaseViewModel.OperationState.Idle -> opMessage = null
                is ManagePurchaseViewModel.OperationState.InProgress -> {
                    opIsCancel = state.isCancel
                    opMessage = buildString {
                        append(
                            if (state.isCancel) context.getString(R.string.manage_sub_cancelling)
                            else context.getString(R.string.manage_sub_revoking),
                        )
                        append("\n")
                        append(stepLabel(context, state.step))
                        append("\n")
                        append(context.getString(R.string.progress_do_not_close))
                    }
                }
                is ManagePurchaseViewModel.OperationState.Success -> {
                    opMessage = null
                    tvToast(context, context.getString(state.messageRes))
                    reloadKey++
                    vm.resetOperationState()
                }
                is ManagePurchaseViewModel.OperationState.Failure -> {
                    opMessage = null
                    tvToast(
                        context,
                        state.serverMessage ?: context.getString(state.messageRes),
                    )
                    reloadKey++
                    vm.resetOperationState()
                }
                is ManagePurchaseViewModel.OperationState.AlreadyEnded -> {
                    opMessage = null
                    alreadyEnded = true
                    reloadKey++
                    vm.resetOperationState()
                }
            }
        }
    }

    val m = ui
    TvScreenScaffold(
        title = stringResource(R.string.manage_purchase_title),
        subtitle = when {
            m == null -> stringResource(R.string.rpn_status_syncing)
            else -> m.statusText
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
        ) {
            ackInfo?.let { info ->
                AckFailureBanner(info = info, onSupport = { navController.navigate("rpn/support") })
            }

            ManageHeroCard(m)

            SettingSectionHeader(stringResource(R.string.tv_rpn_manage_section_purchase))

            RpnActionRow(
                label = stringResource(R.string.server_order_title),
                icon = Icons.AutoMirrored.Filled.ReceiptLong,
                enabled = m?.hasPurchaseRow == true,
                onClick = { navController.navigate("rpn/orders") },
            )

            if (m?.isOneTime == false) {
                RpnActionRow(
                    label = stringResource(R.string.manage_on_google_play),
                    support = stringResource(R.string.rpn_overhauled_manage_google_play_desc),
                    icon = Icons.Filled.Shop,
                    enabled = m.model !is PurchaseUiModel.NoPurchase,
                    onClick = {
                        val link = buildPlayManageUrl(context)
                        if (link == null) {
                            tvToast(context, context.getString(R.string.error_loading_manage_subscription))
                        } else {
                            playSubsQrUrl = link
                        }
                    },
                )
            }

            RpnActionRow(
                label = stringResource(R.string.tv_rpn_manage_report_issue),
                icon = Icons.Filled.SupportAgent,
                onClick = { navController.navigate("rpn/support") },
            )

            if (m != null && (m.showRefund || m.showCancel)) {
                SettingSectionHeader(stringResource(R.string.rpn_overhauled_ending_plan_header))
                if (m.showRefund) {
                    RpnActionRow(
                        label = stringResource(R.string.revoke_subscription),
                        support = stringResource(R.string.confirm_revoke_message),
                        icon = Icons.Filled.CurrencyExchange,
                        destructive = true,
                        onClick = { confirmRevoke = true },
                    )
                }
                if (m.showCancel) {
                    RpnActionRow(
                        label = stringResource(R.string.cancel_subscription),
                        support = stringResource(R.string.confirm_cancel_message),
                        icon = Icons.Filled.Cancel,
                        destructive = true,
                        onClick = { confirmCancel = true },
                    )
                }
            }

            if (m?.isActive == true && m.isOneTime) {
                SettingSectionHeader(stringResource(R.string.tv_rpn_manage_section_extend))
                RpnActionRow(
                    label = stringResource(R.string.tv_rpn_dash_extend_title),
                    support = stringResource(R.string.tv_rpn_dash_extend_desc),
                    icon = Icons.Filled.AddCard,
                    onClick = { navController.navigate("rpn/checkout?extend=true") },
                )
            }
            Spacer(Modifier.height(TvSpacing.SectionGap))
        }
    }

    if (confirmCancel || confirmRevoke) {
        val isCancel = confirmCancel
        TvMessageDialog(
            title = stringResource(if (isCancel) R.string.confirm_cancel_title else R.string.confirm_revoke_title),
            message = stringResource(if (isCancel) R.string.confirm_cancel_message else R.string.confirm_revoke_message),
            onDismiss = {
                confirmCancel = false
                confirmRevoke = false
            },
            confirmLabel = stringResource(
                if (isCancel) R.string.cancel_subscription else R.string.revoke_subscription,
            ),
            onConfirm = {
                if (isCancel) vm.cancelSubscription() else vm.revokeSubscription()
                confirmCancel = false
                confirmRevoke = false
            },
            dismissLabel = stringResource(R.string.lbl_cancel),
            destructive = true,
        )
    }

    opMessage?.let { msg ->
        TvMessageDialog(
            title = stringResource(
                if (opIsCancel) R.string.manage_sub_cancelling else R.string.manage_sub_revoking,
            ),
            message = msg,
            onDismiss = {},
            confirmLabel = "",
            onConfirm = null,
            spinner = true,
        )
    }

    if (alreadyEnded) {
        TvMessageDialog(
            title = stringResource(R.string.rpn_purchase_already_ended_title),
            message = stringResource(R.string.rpn_purchase_already_ended_message),
            onDismiss = { alreadyEnded = false },
            confirmLabel = stringResource(android.R.string.ok),
            onConfirm = { alreadyEnded = false },
        )
    }

    shownServerError?.let { err ->
        TvMessageDialog(
            title = err.title,
            message = err.message,
            onDismiss = { shownServerError = null },
            confirmLabel = stringResource(R.string.contact_support_title),
            onConfirm = {
                shownServerError = null
                navController.navigate("rpn/support")
            },
            dismissLabel = stringResource(R.string.lbl_dismiss),
        )
    }

    playSubsQrUrl?.let { link ->
        val canOpenTv = remember(link) {
            canResolveNonStubActivity(context, Intent(Intent.ACTION_VIEW, Uri.parse(link)))
        }
        TvQrDialog(
            title = stringResource(R.string.manage_on_google_play),
            subtitle = stringResource(R.string.tv_qr_play_subs_subtitle),
            qrPayload = link,
            displayValue = link,
            onDismiss = { playSubsQrUrl = null },
            secondaryLabel = if (canOpenTv) stringResource(R.string.tv_open_on_tv) else null,
            onSecondaryAction = if (canOpenTv) {
                {
                    playSubsQrUrl = null
                    openPlayManageOnTv(context, link)
                }
            } else {
                null
            },
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ManageHeroCard(ui: ManageUi?) {
    androidx.tv.material3.Surface(
        shape = TvShapes.Medium,
        colors = SurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 180.dp)
                .padding(horizontal = 24.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.Start,
        ) {
            if (ui != null) {
                RpnStatusChip(text = ui.statusText, kind = ui.statusKind)
                Spacer(Modifier.height(10.dp))
                Text(
                    text = ui.planName,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.rpn_overhauled_purchased_date_label, ui.purchasedDate),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (ui.who.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = ui.who,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (ui.identityLine.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = ui.identityLine,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            } else {
                Text(
                    text = stringResource(R.string.rpn_status_syncing),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        }
    }
}

/**
 * Mirrors `RethinkPlusManagePurchaseFragment.populateView` incl. the
 * row-gating rules (effectively-cancelled guard, revoke window, one-time
 * product checks).
 */
internal suspend fun buildManageUi(
    ctx: Context,
    repo: SubscriptionStatusRepository,
    state: SubscriptionStateMachineV2.SubscriptionState,
): ManageUi {
    return withContext(Dispatchers.IO) {
        val sub = runCatching { repo.getCurrentSubscription() }.getOrNull()
        val data = RpnProxyManager.getSubscriptionData()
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
        val playConfirmsRenewal = data?.purchaseDetail?.isAutoRenewing == true
        val effectivelyCancelled = dbRowCancelled && !playConfirmsRenewal

        val (statusText, kind) = resolveStatusChip(ctx, state, model, effectivelyCancelled)
        val fmt = heroDateFormat()

        val productId = sub?.productId ?: data?.purchaseDetail?.productId.orEmpty()
        val planId = sub?.planId ?: data?.purchaseDetail?.planId.orEmpty()
        val isOneTime = isOneTimeProduct(productId, planId)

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
                planName = resolveTvPlanName(ctx, productId, planId, model.sub?.productTitle.orEmpty())
                    .ifBlank { ctx.getString(R.string.lbl_not_available_short) }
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
                planName = resolveTvPlanName(ctx, productId, planId, sub?.productTitle.orEmpty())
                purchasedDate = formatHeroDate(fmt, sub?.purchaseTime ?: 0)
                    ?: ctx.getString(R.string.lbl_not_available_short)
                identityLine = heroIdentityLine(
                    sub?.purchaseToken.orEmpty(),
                    sub?.accountId.orEmpty(),
                    deviceId,
                    expiryHex,
                )
            }
        }

        val activeOrGrace =
            state is SubscriptionStateMachineV2.SubscriptionState.Active ||
                state is SubscriptionStateMachineV2.SubscriptionState.Grace
        val activeAndNotEnding = activeOrGrace && !effectivelyCancelled
        val canRevoke = canRevokePurchase(data)

        ManageUi(
            statusText = statusText,
            statusKind = kind,
            planName = planName,
            purchasedDate = purchasedDate,
            identityLine = identityLine,
            who = who,
            model = model,
            state = state,
            isOneTime = isOneTime,
            showRefund = state.isActive && !effectivelyCancelled && canRevoke,
            showCancel = activeAndNotEnding && !canRevoke && !isOneTime,
            isActive = state.isActive && !effectivelyCancelled,
            hasPurchaseRow = sub != null,
        )
    }
}

private fun buildPlayManageUrl(context: Context): String? {
    val productId = RpnProxyManager.getRpnProductId()
    if (productId.isEmpty()) return null
    return InAppBillingHandler.PLAY_SUBS_LINK
        .replace("$1", productId)
        .replace("$2", context.packageName)
}

/** Opens the Play subscriptions page on TV if a non-stub handler exists; purchases re-sync on ON_RESUME. */
private fun openPlayManageOnTv(context: Context, link: String) {
    try {
        UIUtils.openUrl(context, link)
    } catch (e: Exception) {
        Logger.e(LOG_TAG_UI, "$TAG err managing play store subs: ${e.message}", e)
        tvToast(context, context.getString(R.string.error_loading_manage_subscription))
    }
}

private data class ManageServerErrorUi(val title: String, val message: String)

private fun stepLabel(ctx: Context, step: ManagePurchaseViewModel.Step): String = when (step) {
    ManagePurchaseViewModel.Step.VALIDATING -> ctx.getString(R.string.progress_step_validating)
    ManagePurchaseViewModel.Step.CONTACTING_SERVER -> ctx.getString(R.string.progress_step_contacting_server)
    ManagePurchaseViewModel.Step.UPDATING_LOCAL -> ctx.getString(R.string.progress_step_updating)
    ManagePurchaseViewModel.Step.REFRESHING -> ctx.getString(R.string.progress_step_refreshing)
    ManagePurchaseViewModel.Step.DONE -> ctx.getString(R.string.finish)
}

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx, msg, Toast.LENGTH_LONG)
}
