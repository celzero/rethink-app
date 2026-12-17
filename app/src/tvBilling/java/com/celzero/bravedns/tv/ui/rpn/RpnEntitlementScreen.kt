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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.util.SnackbarHelper.capitalizeWords
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.celzero.bravedns.viewmodel.EntitlementDetailViewModel

/**
 * TV port of `EntitlementDetailBottomSheet`: compares the stored
 * entitlement with the one the tunnel reports and offers a restore
 * (unregister, re-fetch, re-register) when identity or expiry differ,
 * through the same [EntitlementDetailViewModel] the phone sheet uses.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnEntitlementScreen() {
    val context = LocalContext.current
    val vm: EntitlementDetailViewModel = viewModel()

    var confirmReset by remember { mutableStateOf(false) }
    var resetInProgress by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.resetEntitlement()
        vm.onResetConsumed()
        vm.loadEntitlement()
    }

    val entitlementState by vm.entitlementState.collectAsStateWithLifecycle()
    val resetState by vm.resetState.collectAsStateWithLifecycle()

    LaunchedEffect(resetState) {
        when (val st = resetState) {
            is EntitlementDetailViewModel.ResetState.InProgress -> resetInProgress = true
            is EntitlementDetailViewModel.ResetState.Done -> {
                vm.onResetConsumed()
                resetInProgress = false
                when (val result = st.result) {
                    is RpnProxyManager.ResetResult.Success -> {
                        tvToast(context, context.getString(R.string.rpn_restore_success))
                        vm.loadEntitlement()
                    }
                    is RpnProxyManager.ResetResult.Failure ->
                        tvToast(context, context.getString(R.string.rpn_restore_failure, result.reason))
                }
            }
            is EntitlementDetailViewModel.ResetState.NoTunnel -> {
                vm.onResetConsumed()
                resetInProgress = false
                tvToast(context, context.getString(R.string.ssv_toast_start_rethink))
            }
            EntitlementDetailViewModel.ResetState.Idle -> {}
        }
    }

    TvScreenScaffold(
        title = stringResource(R.string.tv_rpn_dash_entitlement_title),
        subtitle = stringResource(R.string.tv_rpn_entitlement_subtitle),
    ) {
        when (val st = entitlementState) {
            is EntitlementDetailViewModel.EntitlementState.Loading,
            is EntitlementDetailViewModel.EntitlementState.Idle,
            -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    androidx.compose.material3.CircularProgressIndicator()
                }
            }

            is EntitlementDetailViewModel.EntitlementState.Done -> {
                val entitlement = st.entitlement
                if (entitlement == null) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
                        ) {
                            Text(
                                text = stringResource(R.string.blocklist_update_check_failure),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TvButton(
                                text = stringResource(R.string.retry),
                                onClick = { vm.loadEntitlement() },
                            )
                        }
                    }
                    return@TvScreenScaffold
                }

                // Mirror of the phone sheet's displayEntitlement(), built off main thread.
                val rows by produceState<List<EntitlementRowData>?>(
                    initialValue = null,
                    entitlement,
                    st.activeEntitlement,
                    st.who,
                ) {
                    value = withContext(Dispatchers.IO) {
                        buildEntitlementRows(context, entitlement, st.activeEntitlement, st.who)
                    }
                }
                val loadedRows = rows
                if (loadedRows == null) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        androidx.compose.material3.CircularProgressIndicator()
                    }
                    return@TvScreenScaffold
                }
                val canRestore = st.activeEntitlement != null && loadedRows.any { it.triggerRestore && !it.same }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    loadedRows.forEach { row ->
                        EntitlementRow(row)
                    }
                    Spacer(Modifier.height(TvSpacing.SectionGap))
                    if (canRestore) {
                        TvButton(
                            text = stringResource(R.string.rpn_restore_confirm_title),
                            onClick = { confirmReset = true },
                            enabled = !resetInProgress,
                        )
                    }
                }
            }
        }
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
}

private data class EntitlementRowData(
    val label: String,
    val localValue: String,
    val serverValue: String?,
    val same: Boolean,
    val triggerRestore: Boolean = false,
)

@Composable
private fun EntitlementRow(row: EntitlementRowData) {
    var focused by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .background(
                if (focused) TvColors.SurfaceFocused else TvColors.SurfaceContainerLow,
                TvShapes.Small,
            )
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) TvColors.FocusRing else TvColors.BorderVariant.copy(alpha = 0.45f),
                shape = TvShapes.Small,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = row.label,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            if (!row.same) {
                RpnStatusChip(
                    text = stringResource(R.string.tv_rpn_entitlement_differs),
                    kind = RpnStatusKind.BAD,
                )
            }
        }
        Text(
            text = row.localValue,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (row.serverValue != null) {
            Text(
                text = stringResource(
                    R.string.two_argument_colon,
                    stringResource(R.string.socks5_server_title),
                    row.serverValue,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Phone sheet parity: two blanks compare equal, a blank versus a value does not. */
private fun valuesEqual(v1: String?, v2: String?): Boolean {
    val a = v1.isNullOrBlank()
    val b = v2.isNullOrBlank()
    if (a && b) return true
    if (a != b) return false
    return v1 == v2
}

private fun buildEntitlementRows(
    context: Context,
    entitlement: com.celzero.firestack.backend.RpnEntitlement,
    activeEntitlement: com.celzero.firestack.backend.RpnEntitlement?,
    who: String?,
): List<EntitlementRowData> {
    fun safe(block: () -> String?): String = runCatching { block() }.getOrNull() ?: ""

    fun compare(
        label: String,
        v1: String?,
        v2: String?,
        triggerRestore: Boolean = false,
        displayV1: String? = v1,
        displayV2: String? = v2,
    ): EntitlementRowData = EntitlementRowData(
        label = label,
        localValue = displayV1?.ifBlank { null } ?: "N/A",
        serverValue = if (activeEntitlement != null && !valuesEqual(v1, v2)) {
            displayV2?.ifBlank { null } ?: "N/A"
        } else {
            null
        },
        same = if (activeEntitlement == null) true else valuesEqual(v1, v2),
        triggerRestore = triggerRestore,
    )

    val rows = mutableListOf<EntitlementRowData>()
    rows.add(
        EntitlementRowData(
            label = context.getString(R.string.tv_rpn_ent_active_status),
            localValue = safe { RpnProxyManager.isRpnActive().toString() }.capitalizeWords(),
            serverValue = null,
            same = true,
        ),
    )

    val status1 = safe { entitlement.status() }
    val status2 = safe { activeEntitlement?.status() ?: "" }
    rows.add(
        compare(
            context.getString(R.string.lbl_status),
            status1?.capitalizeWords(),
            status2?.capitalizeWords(),
        ),
    )

    val cid1 = safe { entitlement.cid() }
    val cid2 = safe { activeEntitlement?.cid() ?: "" }
    rows.add(
        compare(
            context.getString(R.string.tv_rpn_ent_client_id),
            cid1,
            cid2,
            triggerRestore = true,
            displayV1 = cid1.take(12),
            displayV2 = cid2.take(12),
        ),
    )

    val did1 = safe { entitlement.did() }
    val did2 = safe { activeEntitlement?.did() ?: "" }
    rows.add(
        compare(
            context.getString(R.string.device_auth_error_device_id_label),
            did1,
            did2,
            triggerRestore = true,
            displayV1 = did1.take(4),
            displayV2 = did2.take(4),
        ),
    )

    rows.add(
        EntitlementRowData(
            label = context.getString(R.string.tv_rpn_ent_identifier),
            localValue = who?.ifBlank { null } ?: context.getString(R.string.lbl_not_available_short),
            serverValue = null,
            same = true,
        ),
    )

    val expiry1 = runCatching { entitlement.expiry() }.getOrNull() ?: 0L
    val expiry2 = runCatching { activeEntitlement?.expiry() }.getOrNull() ?: 0L
    val expSame = if (activeEntitlement == null) true else expiry1 == expiry2
    rows.add(
        EntitlementRowData(
            label = context.getString(R.string.lbl_expires_on),
            localValue = UIUtils.formatEntitlementExpiry(context, expiry1),
            serverValue = if (activeEntitlement != null && !expSame) {
                UIUtils.formatEntitlementExpiry(context, expiry2)
            } else {
                null
            },
            same = expSame,
            triggerRestore = true,
        ),
    )

    val provider1 = runCatching { entitlement.providerID() }.getOrDefault("")
    val provider2 = runCatching { activeEntitlement?.providerID() }.getOrDefault("")
    rows.add(compare(context.getString(R.string.tv_rpn_ent_provider_id), provider1, provider2))

    val token = runCatching { entitlement.token() }.getOrDefault("")
    rows.add(
        EntitlementRowData(
            label = context.getString(R.string.tv_rpn_ent_token),
            localValue = if (token.length > 8) token.take(4) + "..." + token.takeLast(4) else token,
            serverValue = null,
            same = true,
        ),
    )

    val allow1 = safe { entitlement.allowRestore().toString() }
    val allow2 = safe { activeEntitlement?.allowRestore()?.toString() }
    rows.add(
        compare(
            context.getString(R.string.tv_rpn_ent_allow_restore),
            allow1.capitalizeWords(),
            allow2.capitalizeWords(),
        ),
    )

    val test1 = safe { entitlement.test().toString() }
    val test2 = safe { activeEntitlement?.test()?.toString() }
    rows.add(
        compare(
            context.getString(R.string.tv_rpn_ent_is_test),
            test1.capitalizeWords(),
            test2.capitalizeWords(),
        ),
    )

    return rows
}

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx, msg, Toast.LENGTH_LONG)
}
