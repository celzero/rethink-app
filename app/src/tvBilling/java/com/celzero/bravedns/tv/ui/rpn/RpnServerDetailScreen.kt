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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.database.CountryConfig
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.rpnproxy.RpnProxyManager.AUTO_SERVER_ID
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvStatTile
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.util.SsidPermissionManager
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.Client
import com.celzero.firestack.backend.IPMetadata
import com.celzero.firestack.backend.RouterStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val STATS_POLL_MS = 2_000L

/** Hero + stats snapshot; refreshed by the poll and after every toggle. */
private data class DetailUi(
    val config: CountryConfig?,
    val proxyPresent: Boolean,
    val endpoint: String,
    val pubIp: String,
    val load: Int,
    val link: Int,
    val exitIp: String,
    val exitAsn: String,
    val entryIp: String,
    val entryCity: String,
    val statusRes: Int?,
    val rx: Long,
    val tx: Long,
    val lastOk: Long,
    val lastOpen: Long,
    val since: Long,
    val appsCount: Int,
)

/** Screen-level outcome before the detail data is available. */
private sealed interface DetailState {
    data object Loading : DetailState
    data object InvalidConfig : DetailState
    data object Recovery : DetailState
    data class Ready(val ui: DetailUi) : DetailState
}

/**
 * TV port of `RpnConfigDetailActivity`: per-location catch-all,
 * lockdown, relay, mobile-only and Wi-Fi-only automation, plus the
 * live hero (endpoint, public IP, entry/exit when relaying), the
 * stats poll and the apps / logs / refresh actions. AUTO is addressed
 * with an empty key, exactly as the phone does.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun RpnServerDetailScreen(configKey: String, navController: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var reloadKey by remember { mutableIntStateOf(0) }
    var showSsidEditor by remember { mutableStateOf(false) }
    var ssidInput by remember { mutableStateOf("") }
    var showAutomationConfirm by remember { mutableStateOf<(() -> Unit)?>(null) }
    var refreshInFlight by remember { mutableStateOf(false) }
    var selectionInFlight by remember { mutableStateOf(false) }

    val isAuto = configKey.isBlank() || configKey.equals(AUTO_SERVER_ID, ignoreCase = true)
    val lookupKey = if (isAuto) "" else configKey

    var detail by remember { mutableStateOf<DetailUi?>(null) }

    // One-shot load: proxy presence, config, client IPs. Recovery
    // mirrors the phone's init() (one re-register attempt, then fail).
    var fatal by remember { mutableStateOf<DetailState?>(null) }
    LaunchedEffect(configKey, reloadKey) {
        detail = null
        fatal = null
        val ui = withContext(Dispatchers.IO) {
            val config = if (isAuto) {
                null
            } else {
                runCatching { RpnProxyManager.getCountryConfigByKey(configKey) }.getOrNull()
            }
            if (config == null && !isAuto) return@withContext null

            val proxyPresent = runCatching { VpnController.getWinByKey(lookupKey) }.getOrNull() != null
            var present = proxyPresent
            if (!present) {
                present = if (isAuto) {
                    runCatching { RpnProxyManager.startProxy() }.isSuccess
                } else if (config?.isEnabled == true) {
                    runCatching { VpnController.addNewWinServer(configKey).first }.getOrDefault(false)
                } else {
                    false
                }
                if (present) {
                    present = runCatching { VpnController.getWinByKey(lookupKey) }.getOrNull() != null
                }
            }
            if (!present && (isAuto || config?.isEnabled == true)) return@withContext null
            buildDetailUi(configKey, isAuto, config, present)
        }
        if (ui == null) {
            fatal = DetailState.Recovery
        } else {
            detail = ui
        }
    }

    // Stats + client IP poll, mirroring startStatsPolling().
    LaunchedEffect(configKey, detail != null, reloadKey) {
        if (detail == null || fatal != null) return@LaunchedEffect
        while (isActive) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val cfg = detail?.config
                    val proxyPresent = detail?.proxyPresent == true
                    detail = buildDetailUi(configKey, isAuto, cfg, proxyPresent)
                }
            }
            delay(STATS_POLL_MS)
        }
    }

    fun addLocation() {
        val config = detail?.config ?: return
        if (selectionInFlight || config.isEnabled) return
        selectionInFlight = true
        scope.launch {
            try {
                val result = try {
                    withContext(Dispatchers.IO) {
                        RpnProxyManager.enableWinServer(configKey)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Pair(false, e.message ?: "Unknown error")
                }
                if (result.first) {
                    tvToast(
                        context,
                        context.getString(
                            R.string.two_argument_colon,
                            config.countryName,
                            context.getString(R.string.rt_filter_parent_selected),
                        ),
                    )
                    reloadKey++
                } else {
                    tvToast(
                        context,
                        context.getString(
                            R.string.two_argument_colon,
                            context.getString(R.string.ping_status_failed),
                            result.second,
                        ),
                    )
                }
            } finally {
                selectionInFlight = false
            }
        }
    }

    fun applyToggle(message: String, call: suspend () -> Unit) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { call() } }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            tvToast(
                context,
                if (result.isSuccess) message else context.getString(R.string.something_went_wrong),
            )
            reloadKey++
        }
    }

    val currentEntry by navController.currentBackStackEntryAsState()
    val appsModifiedFlow = remember(currentEntry) {
        currentEntry?.savedStateHandle?.getStateFlow(RPN_APPS_MODIFIED_KEY, false) ?: flowOf(false)
    }
    val appsModified by appsModifiedFlow.collectAsState(initial = false)
    LaunchedEffect(currentEntry, appsModified) {
        if (!appsModified || currentEntry?.destination?.route != "rpn/server/{key}") {
            return@LaunchedEffect
        }
        currentEntry?.savedStateHandle?.set(RPN_APPS_MODIFIED_KEY, false)
        val catchAll = withContext(Dispatchers.IO) {
            runCatching { RpnProxyManager.getCountryConfigByKey(configKey)?.catchAll == true }
                .getOrDefault(false)
        }
        if (catchAll) {
            applyToggle("App routing updated") {
                RpnProxyManager.setCatchAllForWinServer(configKey, false)
            }
        }
    }

    val ui = detail
    TvScreenScaffold(
        title = ui?.let { "${it.config?.flagEmoji.orEmpty()} ${heroCity(it, isAuto)}" }
            ?: stringResource(R.string.lbl_server_config),
        subtitle = ui?.config?.countryName.orEmpty(),
    ) {
        when {
            fatal is DetailState.Recovery -> {
                TvMessageDialog(
                    title = stringResource(R.string.rpn_recovery_title),
                    message = stringResource(R.string.rpn_recovery_desc),
                    onDismiss = { navController.popBackStack() },
                    confirmLabel = stringResource(R.string.retry),
                    onConfirm = { reloadKey++ },
                    dismissLabel = stringResource(R.string.close),
                )
                Column(modifier = Modifier.fillMaxSize()) {}
            }

            ui == null -> Column(modifier = Modifier.fillMaxSize()) {}

            else -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DetailHero(ui = ui, isAuto = isAuto, onCopy = { text ->
                        val copied = UIUtils.clipboardCopy(context, text, "pubPub")
                        tvToast(
                            context,
                            context.getString(if (copied) R.string.copied_clipboard else R.string.copy_failed_toast),
                        )
                    })

                    if (!isAuto && ui.config?.isEnabled == false) {
                        RpnActionRow(
                            label = stringResource(R.string.server_selection_add_tile),
                            support = stringResource(R.string.server_selection_max_info),
                            enabled = !selectionInFlight,
                            onClick = { addLocation() },
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TvStatTile(
                            label = "Status",
                            value = ui.statusRes?.let {
                                stringResource(it).replaceFirstChar(Char::titlecase)
                            } ?: stringResource(R.string.status_waiting),
                            modifier = Modifier.weight(1f),
                        )
                        TvStatTile(
                            label = "Download",
                            value = Utilities.humanReadableByteCount(ui.rx, true),
                            modifier = Modifier.weight(1f),
                        )
                        TvStatTile(
                            label = "Upload",
                            value = Utilities.humanReadableByteCount(ui.tx, true),
                            modifier = Modifier.weight(1f),
                        )
                        TvStatTile(
                            label = "Active since",
                            value = formatTs(ui.since),
                            modifier = Modifier.weight(1f),
                        )
                    }

                    SettingSectionHeader("Automation")
                    if (!isAuto) {
                        SettingToggleRow(
                            title = stringResource(R.string.cd_dns_crypt_relay_heading),
                            description = "Route this location through Auto as its entry.",
                            checked = ui.config?.hopEnabled == true,
                            onCheckedChange = { next ->
                                if (!next) {
                                    applyToggle("Hop mode disabled") {
                                        RpnProxyManager.setHopForWinServer(configKey, false)
                                    }
                                } else {
                                    scope.launch {
                                        val automation = withContext(Dispatchers.IO) {
                                            runCatching { RpnProxyManager.isAutoAutomationEnabled() }
                                                .getOrDefault(false)
                                        }
                                        if (automation) {
                                            showAutomationConfirm = {
                                                applyToggle("Hop mode enabled") {
                                                    RpnProxyManager.setHopForWinServer(configKey, true)
                                                }
                                            }
                                        } else {
                                            applyToggle("Hop mode enabled") {
                                                RpnProxyManager.setHopForWinServer(configKey, true)
                                            }
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    SettingToggleRow(
                        title = stringResource(R.string.catch_all_wg_dialog_title),
                        description = "Route all traffic through this location.",
                        checked = ui.config?.catchAll == true,
                        onCheckedChange = { next ->
                            applyToggle("Always-on updated") {
                                RpnProxyManager.setCatchAllForWinServer(configKey, next)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SettingToggleRow(
                        title = stringResource(R.string.firewall_rule_global_lockdown),
                        description = "Fail close: block traffic when this location is unreachable.",
                        checked = ui.config?.lockdown == true,
                        onCheckedChange = { next ->
                            applyToggle("Lockdown updated") {
                                RpnProxyManager.setLockdownForWinServer(configKey, next)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val mobileTitle = stringResource(R.string.wg_setting_use_on_mobile) + " " +
                        stringResource(R.string.lbl_experimental)
                    SettingToggleRow(
                        title = mobileTitle,
                        description = "Use this location only while the device is on mobile data.",
                        checked = ui.config?.mobileOnly == true,
                        onCheckedChange = { next ->
                            if (!next || !isAuto) {
                                applyToggle(if (next) "Mobile only enabled" else "Mobile only disabled") {
                                    RpnProxyManager.setMobileOnlyForWinServer(configKey, next)
                                }
                            } else {
                                scope.launch {
                                    val relayOn = withContext(Dispatchers.IO) {
                                        runCatching { RpnProxyManager.isRelayEnabledForAnyLocation() }
                                            .getOrDefault(false)
                                    }
                                    if (relayOn) {
                                        showAutomationConfirm = {
                                            applyToggle("Mobile only enabled") {
                                                RpnProxyManager.setMobileOnlyForWinServer(configKey, true)
                                            }
                                        }
                                    } else {
                                        applyToggle("Mobile only enabled") {
                                            RpnProxyManager.setMobileOnlyForWinServer(configKey, true)
                                        }
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (SsidPermissionManager.isDeviceSupported(context)) {
                        val ssidDesc = stringResource(
                            R.string.wg_setting_ssid_desc,
                            ui.config?.ssids?.takeIf { it.isNotBlank() } ?: "[]",
                        )
                        SettingToggleRow(
                            title = stringResource(R.string.wg_setting_ssid_title),
                            description = ssidDesc,
                            checked = ui.config?.ssidBased == true,
                            onCheckedChange = { next ->
                                applyToggle(if (next) "Wi-Fi only enabled" else "Wi-Fi only disabled") {
                                    RpnProxyManager.updateSsidBased(configKey, next)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            com.celzero.bravedns.tv.ui.common.TvSelectableChip(
                                label = "Edit SSIDs",
                                selected = false,
                                onClick = {
                                    ssidInput = ui.config?.ssids.orEmpty()
                                    showSsidEditor = true
                                },
                            )
                        }
                    }

                    SettingSectionHeader("More")
                    RpnActionRow(
                        label = stringResource(R.string.title_statistics),
                        support = "Windowed traffic and top apps for this location.",
                        onClick = {
                            navController.navigate("rpn/stats?key=" + Uri.encode(configKey))
                        },
                    )
                    RpnActionRow(
                        label = stringResource(R.string.apps_info_title),
                        support = appsLabel(ui.appsCount, ui.config?.catchAll == true),
                        onClick = {
                            navController.navigate(
                                "rpn/server/" + Uri.encode(configKey) + "/apps",
                            )
                        },
                    )
                    RpnActionRow(
                        label = stringResource(R.string.lbl_logs),
                        support = "Connection logs routed through this location.",
                        onClick = {
                            scope.launch {
                                val pid = withContext(Dispatchers.IO) {
                                    if (isAuto) {
                                        runCatching { VpnController.getWinProxyId() }.getOrNull().orEmpty()
                                    } else {
                                        Backend.RpnWin + configKey
                                    }
                                }
                                if (pid.isBlank()) {
                                    tvToast(context, context.getString(R.string.bad_config_reason_invalid_key))
                                } else {
                                    navController.navigate(
                                        "logs?query=" + Uri.encode("RPN:" + pid),
                                    )
                                }
                            }
                        },
                    )
                    RpnActionRow(
                        label = "Refresh",
                        support = "Reconnect this location in the tunnel.",
                        enabled = !refreshInFlight && ui.proxyPresent,
                        onClick = {
                            refreshInFlight = true
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    runCatching {
                                        VpnController.refreshRpnProxy(if (isAuto) "" else configKey)
                                    }.getOrDefault(false)
                                }
                                refreshInFlight = false
                                if (ok) {
                                    tvToast(context, context.getString(R.string.dc_refresh_toast))
                                } else {
                                    tvToast(context, context.getString(R.string.something_went_wrong))
                                }
                                reloadKey++
                            }
                        },
                    )
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }

    showAutomationConfirm?.let { proceed ->
        TvMessageDialog(
            title = stringResource(R.string.qs_relay_automation_dialog_title),
            message = stringResource(R.string.qs_relay_automation_dialog_message),
            onDismiss = { showAutomationConfirm = null },
            confirmLabel = stringResource(R.string.lbl_proceed),
            onConfirm = {
                showAutomationConfirm = null
                proceed()
            },
            dismissLabel = stringResource(R.string.lbl_cancel),
        )
    }

    if (showSsidEditor) {
        TvSheetDialog(
            title = stringResource(R.string.wg_setting_ssid_title),
            onDismiss = { showSsidEditor = false },
            confirmLabel = stringResource(R.string.lbl_save),
            onConfirm = {
                showSsidEditor = false
                applyToggle("SSID settings saved") {
                    RpnProxyManager.updateSsids(configKey, ssidInput)
                }
            },
            dismissLabel = stringResource(R.string.lbl_cancel),
        ) {
            androidx.compose.material3.OutlinedTextField(
                value = ssidInput,
                onValueChange = { ssidInput = it },
                label = { Text("SSIDs (JSON list, e.g. [\"home\",\"office\"])") },
                singleLine = false,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = "Stored in the same format as the phone's SSID editor.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DetailHero(ui: DetailUi, isAuto: Boolean, onCopy: (String) -> Unit) {
    androidx.tv.material3.Surface(
        shape = androidx.tv.material3.ClickableSurfaceDefaults.shape(
            shape = androidx.compose.ui.graphics.RectangleShape,
        ),
        colors = androidx.tv.material3.ClickableSurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            focusedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            focusedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            pressedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            pressedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
        onClick = { if (ui.pubIp.isNotBlank()) onCopy(ui.pubIp) },
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = ui.endpoint.ifBlank { stringResource(R.string.lbl_not_available_short) },
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Public IP: ${ui.pubIp.ifBlank { stringResource(R.string.lbl_not_available_short) }}",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = "Load ${ui.load}% · ${ui.link} Mbps",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (ui.config?.hopEnabled == true && ui.entryIp.isNotBlank()) {
                Text(
                    text = "Entry ${ui.entryIp} (${ui.entryCity.ifBlank { AUTO_SERVER_ID }}) → Exit ${ui.exitIp}",
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else if (ui.exitIp.isNotBlank()) {
                Text(
                    text = "Exit IP: ${ui.exitIp}" +
                        if (ui.exitAsn.isNotBlank()) " · ${ui.exitAsn}" else "",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

private fun heroCity(ui: DetailUi, isAuto: Boolean): String {
    if (isAuto && ui.config == null) return AUTO_SERVER_ID
    return ui.config?.city?.ifBlank { ui.config?.serverLocation.orEmpty() }.orEmpty()
        .ifBlank { ui.config?.countryName.orEmpty() }
}

private fun appsLabel(count: Int, catchAll: Boolean): String =
    if (catchAll) {
        "All apps are routed through this location."
    } else {
        "$count app(s) mapped to this location."
    }

private fun formatTs(ts: Long): String =
    if (ts <= 0L) "" else SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(ts))

/** One poll pass: stats, status, client IP, endpoint metadata, apps count. */
private suspend fun buildDetailUi(
    configKey: String,
    isAuto: Boolean,
    config: CountryConfig?,
    proxyPresent: Boolean,
): DetailUi {
    val pid = if (isAuto) Backend.RpnWin else Backend.RpnWin + configKey
    val statusPair: Pair<Int?, String>? = runCatching { VpnController.getProxyStatusById(pid) }.getOrNull()
    val stats: RouterStats? = runCatching { VpnController.getProxyStats(pid) }.getOrNull()
    val addl = runCatching { VpnController.getRpnAddlInfo(if (isAuto) "" else configKey) }.getOrNull()
    val client: Client? = runCatching { VpnController.getRpnClientInfoById(if (isAuto) "" else configKey) }.getOrNull()
    val ip4: IPMetadata? = runCatching { client?.iP4() }.getOrNull()

    var entryIp = ""
    var entryCity = ""
    if (config?.hopEnabled == true) {
        val autoAddl = runCatching { VpnController.getRpnAddlInfo(AUTO_SERVER_ID) }.getOrNull()
        entryIp = autoAddl?.addr?.split(",")?.getOrNull(1)?.trim().orEmpty()
        entryCity = autoAddl?.city.orEmpty()
    }

    val statusText = when {
        statusPair == null -> null
        statusPair.first == null -> null
        else -> UIUtils.getProxyStatusStringRes(statusPair.first)
    }

    val mappingId = Backend.RpnWin + if (isAuto) AUTO_SERVER_ID else configKey
    val appsCount = runCatching { ProxyManager.getAppCountForProxy(mappingId) }.getOrDefault(0)

    return DetailUi(
        config = config,
        proxyPresent = proxyPresent,
        endpoint = addl?.addr?.split(",")?.firstOrNull()?.trim().orEmpty(),
        pubIp = addl?.pubPub.orEmpty(),
        load = addl?.load ?: config?.load ?: 0,
        link = addl?.link ?: config?.link ?: 0,
        exitIp = ip4?.ip.orEmpty(),
        exitAsn = buildString {
            val asn = runCatching { ip4?.asn }.getOrNull()
            val org = runCatching { ip4?.asnOrg }.getOrNull()
            if (!asn.isNullOrBlank()) append(asn)
            if (!org.isNullOrBlank()) {
                if (isNotEmpty()) append(" · ")
                append(org)
            }
        },
        entryIp = entryIp,
        entryCity = entryCity,
        statusRes = statusText,
        rx = stats?.rx ?: 0L,
        tx = stats?.tx ?: 0L,
        lastOk = stats?.lastOK ?: 0L,
        lastOpen = stats?.lastOpen ?: 0L,
        since = stats?.since ?: 0L,
        appsCount = appsCount,
    )
}

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx, msg, Toast.LENGTH_LONG)
}
