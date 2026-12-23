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
package com.celzero.bravedns.tv.ui.rpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mail
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.database.SubscriptionStatusRepository
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.tv.ui.common.PillSeverity
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.tv.ui.common.TvStatusPill
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

/**
 * TV recovery dialog surfaced when local RPN entitlement is expired or out of sync with
 * Google Play. Mirrors the phone `RpnEntitlementRecoveryBottomSheet` in Obsidian Graphite.
 */
@Composable
internal fun RpnEntitlementRecoveryDialog(
    onRecovered: () -> Unit,
    onRestoreDefaults: () -> Unit,
    onResubscribe: () -> Unit,
    onSupport: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val currentOnRecovered by rememberUpdatedState(onRecovered)
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val scope = rememberCoroutineScope()
    val subRepo = koinInject<SubscriptionStatusRepository>()

    var playChecking by remember { mutableStateOf(true) }
    var playActive by remember { mutableStateOf(InAppBillingHandler.getLatestPlayActiveSubscription() != null) }
    var livePlayActive by remember { mutableStateOf<Boolean?>(null) }
    var accountId by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var feedbackMessage by remember { mutableStateOf<String?>(null) }
    var feedbackIsError by remember { mutableStateOf(false) }

    val subState by RpnProxyManager.collectSubscriptionState().collectAsStateWithLifecycle(
        initialValue = RpnProxyManager.getSubscriptionState(),
    )
    LaunchedEffect(subState, busy) {
        if (!busy && subState.hasValidSubscription) {
            currentOnRecovered()
        }
    }
    LaunchedEffect(livePlayActive, busy) {
        if (!busy) {
            livePlayActive?.let { playActive = it }
        }
    }

    LaunchedEffect(Unit) {
        val dbSub = withContext(Dispatchers.IO) {
            runCatching { subRepo.getCurrentSubscription() }.getOrNull()
        }
        val cachedCid = dbSub?.accountId.orEmpty()
        accountId = cachedCid
        val livePlaySub = withContext(Dispatchers.IO) {
            InAppBillingHandler.queryPlayActiveSubscription()
        }
        livePlayActive = livePlaySub != null
        accountId = livePlaySub?.accountId?.takeIf { it.isNotBlank() } ?: cachedCid
        playChecking = false
    }

    fun runResync() {
        if (busy) return
        if (!isOnline(appContext)) {
            feedbackIsError = true
            feedbackMessage = appContext.getString(R.string.no_internet_purchase_msg)
            return
        }
        busy = true
        feedbackIsError = false
        feedbackMessage = appContext.getString(R.string.rpn_recovery_resyncing)
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) { RpnProxyManager.resyncExpiredEntitlement() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RpnProxyManager.EntitlementRecoveryResult.Failed(e.message ?: "Unexpected error")
            }
            busy = false
            when (result) {
                is RpnProxyManager.EntitlementRecoveryResult.Recovered -> {
                    tvToast(appContext, appContext.getString(R.string.rpn_recovery_resync_success))
                    currentOnRecovered()
                }
                is RpnProxyManager.EntitlementRecoveryResult.StillExpired -> {
                    feedbackIsError = true
                    feedbackMessage = appContext.getString(R.string.rpn_recovery_resync_still_expired)
                }
                is RpnProxyManager.EntitlementRecoveryResult.Failed -> {
                    feedbackIsError = true
                    feedbackMessage = appContext.getString(R.string.rpn_recovery_resync_failed, result.reason)
                }
            }
        }
    }

    val chipText = stringResource(
        if (playActive) R.string.rpn_recovery_mismatch_chip else R.string.lbl_expired,
    )
    val title = stringResource(
        if (playActive) R.string.rpn_recovery_mismatch_title else R.string.rpn_recovery_expired_title,
    )
    val description = stringResource(
        if (playActive) R.string.rpn_recovery_mismatch_desc else R.string.rpn_recovery_expired_desc,
    )
    val maskedCid = if (accountId.length > 16) accountId.take(12) else accountId

    TvSheetDialog(
        title = title,
        onDismiss = { if (!busy) currentOnDismiss() },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.CardGap)) {
            TvStatusPill(
                text = chipText,
                active = true,
                severity = if (playActive) PillSeverity.WARNING else PillSeverity.ERROR,
            )

            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = TvColors.OnSurfaceVariant,
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(TvShapes.Medium)
                    .background(TvColors.SurfaceContainer, TvShapes.Medium)
                    .border(1.dp, TvColors.BorderVariant, TvShapes.Medium)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RecoveryComparisonRow(
                    label = stringResource(R.string.rpn_recovery_play_store_label),
                    value = when {
                        playChecking -> stringResource(R.string.rpn_status_syncing)
                        playActive -> stringResource(R.string.lbl_active)
                        else -> stringResource(R.string.lbl_expired)
                    },
                    valueColor = when {
                        playChecking -> TvColors.OnSurfaceVariant
                        playActive -> TvColors.Success
                        else -> TvColors.Error
                    },
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(TvColors.BorderVariant),
                )
                RecoveryComparisonRow(
                    label = stringResource(R.string.rpn_recovery_server_label),
                    value = stringResource(R.string.lbl_expired),
                    valueColor = TvColors.Error,
                )
                if (maskedCid.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(TvColors.BorderVariant),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.device_auth_error_account_id_label),
                            style = MaterialTheme.typography.bodySmall,
                            color = TvColors.OnSurfaceVariant,
                        )
                        Text(
                            text = maskedCid,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = TvColors.OnSurface,
                        )
                    }
                }
            }

            if (feedbackMessage != null || busy) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(TvShapes.Medium)
                        .background(TvColors.SurfaceContainer, TvShapes.Medium)
                        .border(1.dp, TvColors.BorderVariant, TvShapes.Medium)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (busy) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = TvColors.Primary,
                            trackColor = TvColors.SurfaceContainerHighest,
                        )
                    }
                    feedbackMessage?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (feedbackIsError) TvColors.Error else TvColors.OnSurface,
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (playActive) {
                    TvButton(
                        text = stringResource(R.string.rpn_recovery_btn_resync),
                        leadingIcon = Icons.Filled.Refresh,
                        onClick = ::runResync,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TvButton(
                        text = stringResource(R.string.rpn_restore_confirm_title),
                        onClick = onRestoreDefaults,
                        enabled = !busy,
                        containerColor = TvColors.SurfaceContainer,
                        contentColor = TvColors.OnSurface,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TvButton(
                        text = stringResource(R.string.resubscribe_title),
                        onClick = onResubscribe,
                        enabled = !busy,
                        containerColor = TvColors.SurfaceContainer,
                        contentColor = TvColors.OnSurfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    TvButton(
                        text = stringResource(R.string.resubscribe_title),
                        onClick = onResubscribe,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TvButton(
                        text = stringResource(R.string.rpn_recovery_btn_resync),
                        leadingIcon = Icons.Filled.Refresh,
                        onClick = ::runResync,
                        enabled = !busy,
                        containerColor = TvColors.SurfaceContainer,
                        contentColor = TvColors.OnSurface,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TvButton(
                        text = stringResource(R.string.rpn_restore_confirm_title),
                        onClick = onRestoreDefaults,
                        enabled = !busy,
                        containerColor = TvColors.SurfaceContainer,
                        contentColor = TvColors.OnSurfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                TvButton(
                    text = stringResource(R.string.contact_support_title),
                    leadingIcon = Icons.Filled.Mail,
                    onClick = onSupport,
                    enabled = !busy,
                    containerColor = TvColors.SurfaceContainer,
                    contentColor = TvColors.OnSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun RecoveryComparisonRow(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = TvColors.OnSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = valueColor,
        )
    }
}

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx.applicationContext, msg, Toast.LENGTH_LONG)
}

private fun isOnline(ctx: Context): Boolean = try {
    val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    val network = cm?.activeNetwork
    val caps = network?.let { cm.getNetworkCapabilities(it) }
    caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
} catch (_: Exception) {
    true
}
