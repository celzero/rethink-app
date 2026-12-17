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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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
import com.celzero.bravedns.tv.ui.common.PillSeverity
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSelectableChip
import com.celzero.bravedns.tv.ui.common.TvStatusPill
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.Client
import com.celzero.firestack.backend.IPMetadata
import com.celzero.firestack.backend.RouterStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private const val STATS_POLL_MS = 2_000L

/** Live location snapshot refreshed by the poll and after every toggle. */
internal data class DetailUi(
    val config: CountryConfig?,
    val proxyPresent: Boolean,
    val endpoint: String,
    val autoCity: String,
    val pubIp: String,
    val load: Int,
    val link: Int,
    val exitIp: String,
    val entryCity: String,
    val statusCode: Int?,
    val statusRes: Int?,
    val rx: Long,
    val tx: Long,
    val appsCount: Int,
    val tunnelActive: Boolean,
)

/**
 * Minimal, clean TV detail screen for an RPN location (mirrors
 * `RpnConfigDetailActivity` with ten-foot restraint):
 *
 *  * Header carries the flag + city title, a single calm subtitle line
 *    (country · exit IP · speed · live traffic), and the live status pill.
 *  * One slim chip row exposes secondary utilities (`Reconnect`,
 *    `Statistics`, `Logs`, `Copy key`).
 *  * Main list puts **Apps** first, followed immediately by `Always-on`,
 *    `Relay`, and `Lockdown` switches, then optional `Network conditions`.
 */
@Composable
fun RpnServerDetailScreen(configKey: String, navController: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val isAuto = configKey.isBlank() || configKey.equals(AUTO_SERVER_ID, ignoreCase = true)
    val effectiveConfigKey = if (isAuto) AUTO_SERVER_ID else configKey
    val lookupKey = if (isAuto) "" else configKey

    var reloadKey by remember { mutableIntStateOf(0) }
    var showAutomationConfirm by remember { mutableStateOf<(() -> Unit)?>(null) }
    var refreshInFlight by remember { mutableStateOf(false) }
    var selectionInFlight by remember { mutableStateOf(false) }
    var toggleInFlight by remember { mutableStateOf(false) }
    var showRecovery by remember { mutableStateOf(false) }
    val primaryFocus = remember { FocusRequester() }
    var didRequestInitialFocus by rememberSaveable { mutableStateOf(false) }

    var detail by remember { mutableStateOf<DetailUi?>(null) }

    // One-shot load + single self-heal attempt (mirrors phone init()).
    LaunchedEffect(configKey, reloadKey) {
        showRecovery = false
        val ui = withContext(Dispatchers.IO) {
            val config = runCatching {
                RpnProxyManager.getCountryConfigByKey(effectiveConfigKey)
            }.getOrNull()
            if ((config == null) && !isAuto) return@withContext null

            val tunnelRunning = VpnController.hasTunnel() && RpnProxyManager.isRpnActive()
            val proxyPresent = runCatching { VpnController.getWinByKey(lookupKey) }.getOrNull() != null
            var present = proxyPresent
            if (!present && tunnelRunning) {
                present = when {
                    isAuto -> runCatching { RpnProxyManager.startProxy() }.isSuccess
                    config?.isEnabled == true ->
                        runCatching { VpnController.addNewWinServer(configKey).first }.getOrDefault(false)
                    else -> false
                }
                if (present) {
                    present = runCatching { VpnController.getWinByKey(lookupKey) }.getOrNull() != null
                }
            }
            if (tunnelRunning && !present && (isAuto || config?.isEnabled == true)) return@withContext null
            buildDetailUi(effectiveConfigKey, isAuto, present)
        }
        if (ui == null) {
            detail = null
            showRecovery = true
        } else {
            detail = ui
        }
    }

    // Live stats + config poll every 2s while visible.
    LaunchedEffect(configKey, detail != null, showRecovery, reloadKey) {
        if (detail == null || showRecovery) return@LaunchedEffect
        while (isActive) {
            delay(STATS_POLL_MS)
            val next = withContext(Dispatchers.IO) {
                runCatching {
                    val proxyPresent = runCatching { VpnController.getWinByKey(lookupKey) }.getOrNull() != null
                    buildDetailUi(effectiveConfigKey, isAuto, proxyPresent)
                }.getOrNull()
            }
            if (next != null) {
                detail = next
            }
        }
    }

    LaunchedEffect(detail != null) {
        if (detail != null && !didRequestInitialFocus) {
            didRequestInitialFocus = true
            runCatching { primaryFocus.requestFocus() }
        }
    }

    fun addLocation() {
        val config = detail?.config ?: return
        if (selectionInFlight || config.isEnabled) return
        selectionInFlight = true
        scope.launch {
            try {
                val (ok, reason) = try {
                    withContext(Dispatchers.IO) {
                        RpnProxyManager.enableWinServer(effectiveConfigKey)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Pair(false, e.message ?: context.getString(R.string.something_went_wrong))
                }
                showSelectionToast(context, config.countryName, ok, reason)
                if (ok) reloadKey++
            } finally {
                selectionInFlight = false
            }
        }
    }

    fun applyToggle(message: String, call: suspend () -> Unit) {
        if (toggleInFlight) return
        toggleInFlight = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { runCatching { call() } }
                val err = result.exceptionOrNull()
                if (err is CancellationException) throw err
                showToggleToast(context, result.isSuccess, message)
                reloadKey++
            } finally {
                toggleInFlight = false
            }
        }
    }

    fun reconnectLocation() {
        if (refreshInFlight || detail?.proxyPresent != true) return
        refreshInFlight = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    VpnController.refreshRpnProxy(lookupKey, "ui:tvRpnDetail")
                }.getOrDefault(false)
            }
            refreshInFlight = false
            tvToastRes(context, if (ok) R.string.dc_refresh_toast else R.string.something_went_wrong)
            reloadKey++
        }
    }

    fun openLocationLogs() {
        scope.launch {
            val pid = withContext(Dispatchers.IO) {
                if (isAuto) {
                    runCatching { VpnController.getWinProxyId() }.getOrNull().orEmpty()
                } else {
                    Backend.RpnWin + effectiveConfigKey
                }
            }
            if (pid.isBlank()) {
                tvToastRes(context, R.string.bad_config_reason_invalid_key)
            } else {
                navController.navigate(
                    "logs?query=" + Uri.encode("RPN:$pid"),
                )
            }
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
        val (appsCount, catchAll) = withContext(Dispatchers.IO) {
            val mappingId = Backend.RpnWin + effectiveConfigKey
            runCatching { ProxyManager.ensureLoaded() }
            val count = runCatching { ProxyManager.getAppCountForProxy(mappingId) }.getOrDefault(0)
            val all = runCatching { RpnProxyManager.getCountryConfigByKey(effectiveConfigKey)?.catchAll == true }
                .getOrDefault(false)
            count to all
        }
        if (appsCount > 0 && catchAll) {
            applyToggle(context.getString(R.string.tv_rpn_detail_app_routing_updated)) {
                RpnProxyManager.setCatchAllForWinServer(effectiveConfigKey, false)
            }
        }
    }

    val ui = detail
    val headerTitle = when {
        ui == null -> stringResource(R.string.lbl_server_config)
        isAuto -> "🌐 ${heroCity(context, ui, isAuto = true)}"
        else -> "${ui.config?.flagEmoji.orEmpty()} ${heroCity(context, ui, isAuto = false)}".trim()
    }
    val headerSubtitle = ui?.let { buildSubtitleLine(context, it, isAuto) }

    TvScreenScaffold(
        title = headerTitle,
        subtitle = headerSubtitle,
        compactHeader = true,
        headerTrailing = if (ui != null && !showRecovery) {
            {
                val statusText = when {
                    ui.statusRes != null -> stringResource(ui.statusRes).replaceFirstChar(Char::titlecase)
                    !ui.tunnelActive -> stringResource(R.string.lbl_inactive)
                    else -> stringResource(R.string.status_waiting)
                }
                val (statusActive, severity) = resolveStatusPillStyle(ui.statusCode)
                TvStatusPill(
                    text = statusText,
                    active = statusActive,
                    severity = severity,
                )
            }
        } else {
            null
        },
    ) {
        when {
            showRecovery -> {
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
                val catchAllOn = ui.config?.catchAll ?: true
                val hopOn = ui.config?.hopEnabled == true
                val lockdownOn = ui.config?.lockdown ?: true

                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 760.dp)
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        // Single quiet utility chip row
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(bottom = TvSpacing.RowGap),
                            horizontalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TvSelectableChip(
                                label = if (refreshInFlight) {
                                    stringResource(R.string.tv_rpn_detail_reconnecting)
                                } else {
                                    stringResource(R.string.tv_rpn_detail_reconnect)
                                },
                                selected = false,
                                enabled = !refreshInFlight && ui.proxyPresent,
                                onClick = ::reconnectLocation,
                            )
                            TvSelectableChip(
                                label = stringResource(R.string.title_statistics),
                                selected = false,
                                onClick = {
                                    navController.navigate("rpn/stats?key=" + Uri.encode(effectiveConfigKey))
                                },
                            )
                            TvSelectableChip(
                                label = stringResource(R.string.lbl_logs),
                                selected = false,
                                onClick = ::openLocationLogs,
                            )
                            if (ui.pubIp.isNotBlank()) {
                                TvSelectableChip(
                                    label = stringResource(R.string.tv_wg_editor_copy_pubkey),
                                    selected = false,
                                    onClick = {
                                        val copied = UIUtils.clipboardCopy(context, ui.pubIp, "pubPub")
                                        tvToastRes(
                                            context,
                                            if (copied) R.string.copied_clipboard else R.string.copy_failed_toast,
                                        )
                                    },
                                )
                            }
                        }

                        if (!isAuto && ui.config?.isEnabled == false) {
                            MinimalLinkRow(
                                title = stringResource(R.string.server_selection_add_tile),
                                description = stringResource(R.string.server_selection_max_info),
                                trailing = stringResource(R.string.lbl_add),
                                enabled = !selectionInFlight,
                                onClick = ::addLocation,
                            )
                        }

                        RpnServerDetailOptionsList(
                            isAuto = isAuto,
                            appsCount = ui.appsCount,
                            catchAllOn = catchAllOn,
                            hopOn = hopOn,
                            lockdownOn = lockdownOn,
                            primaryFocus = primaryFocus,
                            onAppsClick = {
                                navController.navigate(
                                    "rpn/server/" + Uri.encode(effectiveConfigKey) + "/apps",
                                )
                            },
                            onToggleCatchAll = { next ->
                                applyToggle(context.getString(R.string.tv_rpn_detail_always_updated)) {
                                    RpnProxyManager.setCatchAllForWinServer(effectiveConfigKey, next)
                                }
                            },
                            onToggleHop = { next ->
                                if (!next) {
                                    applyToggle(context.getString(R.string.tv_rpn_detail_hop_disabled)) {
                                        RpnProxyManager.setHopForWinServer(effectiveConfigKey, false)
                                    }
                                } else {
                                    scope.launch {
                                        val automation = withContext(Dispatchers.IO) {
                                            runCatching { RpnProxyManager.isAutoAutomationEnabled() }
                                                .getOrDefault(false)
                                        }
                                        if (automation) {
                                            showAutomationConfirm = {
                                                applyToggle(context.getString(R.string.tv_rpn_detail_hop_enabled)) {
                                                    RpnProxyManager.setHopForWinServer(effectiveConfigKey, true)
                                                }
                                            }
                                        } else {
                                            applyToggle(context.getString(R.string.tv_rpn_detail_hop_enabled)) {
                                                RpnProxyManager.setHopForWinServer(effectiveConfigKey, true)
                                            }
                                        }
                                    }
                                }
                            },
                            onToggleLockdown = { next ->
                                applyToggle(context.getString(R.string.tv_rpn_detail_lockdown_updated)) {
                                    RpnProxyManager.setLockdownForWinServer(effectiveConfigKey, next)
                                }
                            },
                        )

                        Spacer(Modifier.height(TvSpacing.SectionGap))
                    }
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
}

@Composable
internal fun RpnServerDetailOptionsList(
    isAuto: Boolean,
    appsCount: Int,
    catchAllOn: Boolean,
    hopOn: Boolean,
    lockdownOn: Boolean,
    onAppsClick: () -> Unit,
    onToggleCatchAll: (Boolean) -> Unit,
    onToggleHop: (Boolean) -> Unit,
    onToggleLockdown: (Boolean) -> Unit,
    primaryFocus: FocusRequester = remember { FocusRequester() },
) {
    // Primary Option #1: Apps
    MinimalLinkRow(
        title = stringResource(R.string.apps_info_title),
        description = when {
            catchAllOn -> stringResource(R.string.tv_rpn_detail_apps_all_routed)
            appsCount > 0 -> stringResource(
                R.string.tv_rpn_detail_apps_count_routed,
                appsCount,
            )
            else -> stringResource(R.string.tv_rpn_detail_apps_none)
        },
        trailing = if (catchAllOn) {
            stringResource(R.string.lbl_all_apps)
        } else {
            stringResource(R.string.tv_rpn_detail_selected_fmt, appsCount)
        },
        onClick = onAppsClick,
        modifier = Modifier.focusRequester(primaryFocus),
    )

    SettingToggleRow(
        title = stringResource(R.string.catch_all_wg_dialog_title),
        description = stringResource(R.string.tv_rpn_detail_always_desc),
        checked = catchAllOn,
        onCheckedChange = onToggleCatchAll,
    )

    if (!isAuto) {
        SettingToggleRow(
            title = stringResource(R.string.cd_dns_crypt_relay_heading),
            description = stringResource(R.string.tv_rpn_detail_hop_desc),
            checked = hopOn,
            onCheckedChange = onToggleHop,
        )
    }

    SettingToggleRow(
        title = stringResource(R.string.firewall_rule_global_lockdown),
        description = stringResource(R.string.tv_rpn_detail_lockdown_desc),
        checked = lockdownOn,
        onCheckedChange = onToggleLockdown,
    )
}

/**
 * Clean navigation row matching [SettingToggleRow]'s exact geometry,
 * surface tone, and typography so `Apps` sits seamlessly at the top of
 * the toggle list.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun MinimalLinkRow(
    title: String,
    description: String,
    trailing: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.rowColors(),
        border = TvSurfaceStyles.interactiveBorder(),
        scale = TvSurfaceStyles.expressiveScale(),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = TvSpacing.RowGap),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = TvSpacing.ContentHorizontal,
                    vertical = TvSpacing.ContentVertical,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Spacer(Modifier.width(TvSpacing.ContentHorizontal))
            Text(
                text = trailing,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

private fun buildSubtitleLine(context: Context, ui: DetailUi, isAuto: Boolean): String? {
    val parts = buildList {
        if (isAuto) {
            add(context.getString(R.string.tv_rpn_detail_automatic_exit))
        } else {
            ui.config?.countryName?.takeIf { it.isNotBlank() }?.let(::add)
        }

        if (ui.config?.hopEnabled == true && ui.exitIp.isNotBlank()) {
            val entry = ui.entryCity.ifBlank { context.getString(R.string.settings_ip_text_ipv46) }
            add("$entry → ${ui.exitIp}")
        } else if (ui.exitIp.isNotBlank()) {
            add(ui.exitIp)
        } else if (ui.endpoint.isNotBlank()) {
            add(ui.endpoint)
        }

        val speed = formatRpnLinkSpeed(ui.link)
        if (speed.isNotEmpty()) add(speed)

        if (ui.rx > 0L || ui.tx > 0L) {
            val rx = Utilities.humanReadableByteCount(ui.rx, true)
            val tx = Utilities.humanReadableByteCount(ui.tx, true)
            add("↓ $rx · ↑ $tx")
        }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("  ·  ")
}

private fun resolveStatusPillStyle(statusCode: Int?): Pair<Boolean, PillSeverity> =
    when (statusCode) {
        Backend.TOK -> true to PillSeverity.SUCCESS
        Backend.TUP, Backend.TNT -> true to PillSeverity.WARNING
        Backend.TKO -> true to PillSeverity.ERROR
        else -> false to PillSeverity.NEUTRAL
    }

private fun heroCity(context: Context, ui: DetailUi, isAuto: Boolean): String {
    if (isAuto) {
        val city = ui.autoCity.ifBlank { ui.config?.city.orEmpty() }.trim()
        return if (city.isNotEmpty()) {
            city.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
        } else {
            context.getString(R.string.bfdm_option_auto_label)
        }
    }
    val cfg = ui.config ?: return ""
    return cfg.city.ifBlank { cfg.serverLocation }.ifBlank { cfg.countryName }
}

/** One poll pass: config, stats, status, client IP, endpoint metadata, apps count. */
private suspend fun buildDetailUi(
    effectiveConfigKey: String,
    isAuto: Boolean,
    proxyPresent: Boolean,
): DetailUi {
    val config = runCatching {
        RpnProxyManager.getCountryConfigByKey(effectiveConfigKey)
    }.getOrNull()

    val pid = if (isAuto) Backend.RpnWin else Backend.RpnWin + effectiveConfigKey
    val lookupKey = if (isAuto) "" else effectiveConfigKey
    val statusPair: Pair<Int?, String>? = runCatching { VpnController.getProxyStatusById(pid) }.getOrNull()
    val stats: RouterStats? = runCatching { VpnController.getProxyStats(pid) }.getOrNull()
    val addl = runCatching { VpnController.getRpnAddlInfo(lookupKey) }.getOrNull()
    val client: Client? = runCatching { VpnController.getRpnClientInfoById(lookupKey) }.getOrNull()
    val ip4: IPMetadata? = runCatching { client?.iP4() }.getOrNull()

    var entryCity = ""
    if (config?.hopEnabled == true) {
        val autoAddl = runCatching { VpnController.getRpnAddlInfo(AUTO_SERVER_ID) }.getOrNull()
        entryCity = autoAddl?.city.orEmpty()
    }

    val statusCode = statusPair?.first
    val statusText = if (statusCode == null) {
        null
    } else {
        UIUtils.getProxyStatusStringRes(statusCode)
    }

    val mappingId = Backend.RpnWin + effectiveConfigKey
    runCatching { ProxyManager.ensureLoaded() }
    val appsCount = runCatching { ProxyManager.getAppCountForProxy(mappingId) }.getOrDefault(0)

    return DetailUi(
        config = config,
        proxyPresent = proxyPresent,
        endpoint = addl?.addr?.split(",")?.firstOrNull()?.trim().orEmpty(),
        autoCity = addl?.city.orEmpty(),
        pubIp = addl?.pubPub.orEmpty(),
        load = addl?.load ?: config?.load ?: 0,
        link = addl?.link ?: config?.link ?: 0,
        exitIp = ip4?.ip.orEmpty(),
        entryCity = entryCity,
        statusCode = statusCode,
        statusRes = statusText,
        rx = stats?.rx ?: 0L,
        tx = stats?.tx ?: 0L,
        appsCount = appsCount,
        tunnelActive = VpnController.hasTunnel() && RpnProxyManager.isRpnActive(),
    )
}

private fun showSelectionToast(ctx: Context, countryName: String, ok: Boolean, reason: String) {
    val msg = if (ok) {
        ctx.getString(
            R.string.two_argument_colon,
            countryName,
            ctx.getString(R.string.rt_filter_parent_selected),
        )
    } else {
        ctx.getString(
            R.string.two_argument_colon,
            ctx.getString(R.string.ping_status_failed),
            reason,
        )
    }
    tvToast(ctx, msg)
}

private fun showToggleToast(ctx: Context, ok: Boolean, successMessage: String) {
    tvToast(ctx, if (ok) successMessage else ctx.getString(R.string.something_went_wrong))
}

private fun tvToastRes(ctx: Context, resId: Int) {
    tvToast(ctx, ctx.getString(resId))
}

private fun tvToast(ctx: Context, msg: String) {
    Utilities.showToastUiCentered(ctx, msg, Toast.LENGTH_LONG)
}
