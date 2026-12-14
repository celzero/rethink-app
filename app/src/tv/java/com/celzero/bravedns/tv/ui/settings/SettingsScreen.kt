/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.AltRoute
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Loop
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.Policy
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.PublicOff
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.tv.material3.Border
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.work.WorkManager
import com.celzero.bravedns.BuildConfig
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.scheduler.WorkScheduler
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.SettingToggleRow
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvQrDialog
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.tv.ui.common.canResolveNonStubActivity
import com.celzero.bravedns.tv.ui.rules.RulesConfirmDialog
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSizes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.ui.activity.AntiCensorshipActivity
import com.celzero.bravedns.ui.activity.AutomationActivity
import com.celzero.bravedns.ui.bottomsheet.BlockFreeDnsModeBottomSheet
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.FirebaseErrorReporting
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.LogLifespan
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastR
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.util.concurrent.TimeUnit

private const val POLICY_AUTO = 0
private const val POLICY_SENSITIVE = 1
private const val POLICY_RELAXED = 2
private const val POLICY_FIXED = 3

/**
 * Settings destination for Android TV.
 *
 * Surfaces the approved union of Protection, Tunnel/Network, DNS, WireGuard,
 * Reliability, Logs & Diagnostics, Boot, and Advanced settings with full
 * reactive state, lifecycle-bound coroutines, and phone-parity safety guards.
 *
 * Deliberately excluded on TV:
 *  - On-Device (Local) Blocklists
 *  - App Lock / Biometrics
 *  - Themes (TV uses the dark "Cryptographic Iris & Pearl" scheme)
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun SettingsScreen(navController: NavController? = null) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val persistentState = koinInject<PersistentState>()
    val appConfig = koinInject<AppConfig>()
    val eventLogger = koinInject<EventLogger>()
    val workScheduler = koinInject<WorkScheduler>()
    val scope = rememberCoroutineScope()

    var reloadVersion by remember { mutableIntStateOf(0) }
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val backStackEntry = navController?.currentBackStackEntryAsState()?.value

    // Tunnel / Network state
    var currentMode by remember {
        mutableStateOf(AppConfig.BraveMode.getMode(persistentState.braveMode))
    }
    var allowBypass by remember { mutableStateOf(persistentState.allowBypass) }
    var privateIps by remember { mutableStateOf(persistentState.privateIps) }
    var useMultipleNetworks by remember { mutableStateOf(persistentState.useMultipleNetworks) }
    var protocolTranslation by remember { mutableStateOf(persistentState.protocolTranslationType) }
    var internetProtocolId by remember { mutableIntStateOf(persistentState.internetProtocolType) }
    var vpnBuilderPolicy by remember { mutableIntStateOf(persistentState.vpnBuilderPolicy) }
    var routeRethinkInRethink by remember { mutableStateOf(persistentState.routeRethinkInRethink) }

    // WireGuard global state
    var wgGlobalLockdown by remember { mutableStateOf(persistentState.wgGlobalLockdown) }
    var smartKeepalive by remember { mutableStateOf(persistentState.smartPersistentKeepalive) }

    // Reliability & Boot state
    var endpointIndependence by remember { mutableStateOf(persistentState.endpointIndependence) }
    var tcpKeepAlive by remember { mutableStateOf(persistentState.tcpKeepAlive) }
    var useMaxMtu by remember { mutableStateOf(persistentState.useMaxMtu) }
    var stallOnNoNetwork by remember { mutableStateOf(persistentState.stallOnNoNetwork) }
    var autoStartBoot by remember { mutableStateOf(persistentState.prefAutoStartBootUp) }

    // Logs, Updates & Diagnostics (Misc) state
    var logsEnabled by remember { mutableStateOf(persistentState.logsEnabled) }
    var logLifespan by remember { mutableLongStateOf(persistentState.logLifespan) }
    var logLevel by remember { mutableIntStateOf(persistentState.goLoggerLevel.toInt()) }
    var pauseDurationMinutes by remember { mutableIntStateOf(persistentState.pauseDurationMinutes) }
    var downloadIpInfo by remember { mutableStateOf(persistentState.downloadIpInfo) }
    var firebaseReporting by remember { mutableStateOf(persistentState.firebaseErrorReportingEnabled) }
    val logSerial = remember { Dispatchers.IO.limitedParallelism(1) }

    // Dialog states
    var showProtectionModeDialog by remember { mutableStateOf(false) }
    var showPauseDurationDialog by remember { mutableStateOf(false) }
    var showIpDialog by remember { mutableStateOf(false) }
    var showVpnPolicyDialog by remember { mutableStateOf(false) }
    var showRinrWarningDialog by remember { mutableStateOf(false) }
    var showRestoreTunnelDialog by remember { mutableStateOf(false) }
    var showLogLifespanDialog by remember { mutableStateOf(false) }
    var showLogLevelDialog by remember { mutableStateOf(false) }
    var showPrivacyQr by remember { mutableStateOf(false) }
    var pendingLockdownChecks by remember { mutableStateOf<List<LockdownCheckItem>?>(null) }

    fun syncFromPersistentState() {
        currentMode = AppConfig.BraveMode.getMode(persistentState.braveMode)
        allowBypass = persistentState.allowBypass
        privateIps = persistentState.privateIps
        useMultipleNetworks = persistentState.useMultipleNetworks
        protocolTranslation = persistentState.protocolTranslationType
        internetProtocolId = persistentState.internetProtocolType
        vpnBuilderPolicy = persistentState.vpnBuilderPolicy
        routeRethinkInRethink = persistentState.routeRethinkInRethink
        wgGlobalLockdown = persistentState.wgGlobalLockdown
        smartKeepalive = persistentState.smartPersistentKeepalive
        endpointIndependence = persistentState.endpointIndependence
        tcpKeepAlive = persistentState.tcpKeepAlive
        useMaxMtu = persistentState.useMaxMtu
        stallOnNoNetwork = persistentState.stallOnNoNetwork
        autoStartBoot = persistentState.prefAutoStartBootUp
        logsEnabled = persistentState.logsEnabled
        logLifespan = persistentState.logLifespan
        logLevel = persistentState.goLoggerLevel.toInt()
        pauseDurationMinutes = persistentState.pauseDurationMinutes
        downloadIpInfo = persistentState.downloadIpInfo
        firebaseReporting = persistentState.firebaseErrorReportingEnabled
        reloadVersion++
    }

    LaunchedEffect(backStackEntry, resumeTick) {
        if (backStackEntry != null || resumeTick > 0) {
            currentMode = AppConfig.BraveMode.getMode(persistentState.braveMode)
            pauseDurationMinutes = persistentState.pauseDurationMinutes
            logLevel = persistentState.goLoggerLevel.toInt()
            reloadVersion++
        }
    }

    fun logEvent(msg: String, details: String = msg) {
        eventLogger.log(EventType.UI_SETTING_CHANGED, Severity.LOW, msg, EventSource.UI, true, details)
    }

    val isSystemLockdown = remember(reloadVersion) { VpnController.isVpnLockdown() }
    val maxMtuEnabled = !routeRethinkInRethink && vpnBuilderPolicy != POLICY_FIXED

    TvScreenScaffold(
        title = stringResource(R.string.title_settings),
        subtitle = stringResource(R.string.tv_settings_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            SettingSectionHeader(stringResource(R.string.settings_general_header))
            SettingNavRow(
                title = stringResource(R.string.tv_settings_protection_mode),
                description = protectionModeSummary(context, currentMode),
                leadingIcon = Icons.Filled.Shield,
                onClick = { showProtectionModeDialog = true },
            )
            SettingNavRow(
                title = stringResource(R.string.tv_settings_pause_duration),
                description = pauseDurationSummary(context, pauseDurationMinutes),
                leadingIcon = Icons.Filled.Pause,
                onClick = { showPauseDurationDialog = true },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader(stringResource(R.string.tv_settings_section_tunnel))
            SettingNavRow(
                title = stringResource(R.string.settings_ip_dialog_title),
                description = internetProtocolSummary(context, internetProtocolId),
                leadingIcon = Icons.Filled.Public,
                enabled = vpnBuilderPolicy != POLICY_FIXED,
                onClick = { showIpDialog = true },
            )
            SettingNavRow(
                title = stringResource(R.string.vpn_policy_title),
                description = vpnPolicySummary(context, vpnBuilderPolicy),
                leadingIcon = Icons.Filled.Policy,
                onClick = { showVpnPolicyDialog = true },
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_rinr_heading),
                description = stringResource(
                    if (routeRethinkInRethink) R.string.settings_rinr_desc_enabled
                    else R.string.settings_rinr_desc_disabled,
                ),
                leadingIcon = Icons.Filled.Loop,
                checked = routeRethinkInRethink,
                onCheckedChange = { next ->
                    if (next) {
                        showRinrWarningDialog = true
                    } else {
                        routeRethinkInRethink = false
                        scope.launch(Dispatchers.IO) {
                            persistentState.routeRethinkInRethink = false
                            logEvent("rinr toggled", "Rethink in Rethink set to: false")
                        }
                    }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_allow_bypass_heading),
                description = stringResource(R.string.settings_allow_bypass_desc),
                leadingIcon = Icons.AutoMirrored.Filled.AltRoute,
                checked = allowBypass,
                enabled = !isSystemLockdown,
                onCheckedChange = { next ->
                    allowBypass = next
                    scope.launch(Dispatchers.IO) {
                        persistentState.allowBypass = next
                        logEvent("allow bypass", "Allow bypass VPN: $next")
                    }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_allow_lan_heading),
                description = stringResource(R.string.settings_allow_lan_desc),
                leadingIcon = Icons.Filled.Lan,
                checked = privateIps,
                onCheckedChange = { next ->
                    privateIps = next
                    scope.launch(Dispatchers.IO) {
                        persistentState.privateIps = next
                        logEvent("route lan traffic", "Route LAN traffic: $next")
                    }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_network_all_networks),
                description = stringResource(R.string.settings_network_all_networks_desc),
                leadingIcon = Icons.Filled.WifiTethering,
                checked = useMultipleNetworks,
                onCheckedChange = { next ->
                    useMultipleNetworks = next
                    scope.launch(Dispatchers.IO) {
                        persistentState.useMultipleNetworks = next
                        logEvent("use all networks", "Use all networks for VPN: $next")
                    }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_ptrans_new_heading),
                description = stringResource(R.string.settings_ptrans_new_desc),
                leadingIcon = Icons.Filled.Translate,
                checked = protocolTranslation,
                onCheckedChange = { next ->
                    if (appConfig.getBraveMode().isDnsActive()) {
                        protocolTranslation = next
                        scope.launch(Dispatchers.IO) {
                            persistentState.protocolTranslationType = next
                            logEvent("protocol translation", "Protocol translation set to: $next")
                        }
                    } else {
                        protocolTranslation = false
                        Utilities.showToastUiCentered(
                            context,
                            context.getString(R.string.settings_protocol_translation_dns_inactive),
                            Toast.LENGTH_SHORT,
                        )
                    }
                },
            )
            SettingNavRow(
                title = stringResource(R.string.restore_defaults_dialog_title),
                description = stringResource(R.string.tv_settings_restore_tunnel_desc),
                leadingIcon = Icons.Filled.Restore,
                onClick = { showRestoreTunnelDialog = true },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            DnsSection(
                navController = navController,
                context = context,
                appConfig = appConfig,
                persistentState = persistentState,
                scope = scope,
                eventLogger = eventLogger,
                reloadVersion = reloadVersion,
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader(stringResource(R.string.lbl_wireguard))
            SettingToggleRow(
                title = stringResource(R.string.settings_wireguard_lockdown_mode),
                description = stringResource(R.string.settings_wireguard_lockdown_mode_desc),
                leadingIcon = Icons.Filled.PublicOff,
                checked = wgGlobalLockdown,
                onCheckedChange = { next ->
                    if (next) {
                        scope.launch {
                            val checks = withContext(Dispatchers.IO) {
                                collectLockdownChecks(context, appConfig, persistentState)
                            }
                            pendingLockdownChecks = checks
                        }
                    } else {
                        wgGlobalLockdown = false
                        scope.launch(Dispatchers.IO) {
                            persistentState.wgGlobalLockdown = false
                            logEvent("proxy global lockdown", "proxy global lockdown mode set to: false")
                        }
                    }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_smart_persistent_keepalive),
                description = stringResource(R.string.settings_smart_persistent_keepalive_desc),
                leadingIcon = Icons.Filled.Repeat,
                checked = smartKeepalive,
                onCheckedChange = { next ->
                    smartKeepalive = next
                    scope.launch(Dispatchers.IO) {
                        persistentState.smartPersistentKeepalive = next
                        logEvent("wg smart persistent keepalive", "WireGuard smart persistent keep alive set to: $next")
                    }
                },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader(stringResource(R.string.tv_settings_section_reliability))
            SettingToggleRow(
                title = stringResource(R.string.endpoint_independent_mapping_title),
                description = stringResource(R.string.endpoint_independent_mapping_desc),
                leadingIcon = Icons.Filled.SettingsEthernet,
                checked = endpointIndependence,
                onCheckedChange = { next ->
                    endpointIndependence = next
                    scope.launch(Dispatchers.IO) {
                        persistentState.endpointIndependence = next
                        if (!next) persistentState.nwEngExperimentalFeatures = false
                        logEvent("endpoint independence", "Endpoint independence (EIM/EIF) set to: $next")
                    }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.tcp_keep_alive_title),
                description = stringResource(R.string.tcp_keep_alive_desc),
                leadingIcon = Icons.Filled.Tune,
                checked = tcpKeepAlive,
                onCheckedChange = { next ->
                    tcpKeepAlive = next
                    scope.launch(Dispatchers.IO) {
                        persistentState.tcpKeepAlive = next
                        logEvent("tcp keep alive", "TCP keep alive set to: $next")
                    }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_jumbo_packets),
                description = stringResource(R.string.settings_jumbo_packets_desc),
                leadingIcon = Icons.Filled.SettingsEthernet,
                checked = useMaxMtu,
                enabled = maxMtuEnabled,
                onCheckedChange = { next ->
                    useMaxMtu = next
                    scope.launch(Dispatchers.IO) {
                        persistentState.useMaxMtu = next
                        logEvent("use jumbo packets", "Use jumbo packets set to: $next")
                    }
                },
            )
            SettingToggleRow(
                title = stringResource(R.string.fail_open_network_title),
                description = stringResource(R.string.fail_open_network_desc),
                leadingIcon = Icons.Filled.PowerSettingsNew,
                checked = stallOnNoNetwork,
                onCheckedChange = { next ->
                    stallOnNoNetwork = next
                    scope.launch(Dispatchers.IO) {
                        persistentState.stallOnNoNetwork = next
                        logEvent("stall on no network", "Stall on no network: $next")
                    }
                },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader(stringResource(R.string.tv_settings_section_logs))
            SettingToggleRow(
                title = stringResource(R.string.settings_enable_logs),
                description = stringResource(R.string.settings_enable_logs_desc),
                leadingIcon = Icons.Filled.History,
                checked = logsEnabled,
                onCheckedChange = { next ->
                    logsEnabled = next
                    scope.launch(Dispatchers.IO) {
                        persistentState.logsEnabled = next
                        logEvent("Logs enabled set to $next")
                    }
                },
            )
            SettingNavRow(
                title = stringResource(R.string.settings_log_lifespan_heading),
                description = remember(logLifespan) {
                    LogLifespan.getLifespanString(logLifespan, context)
                },
                leadingIcon = Icons.Filled.History,
                onClick = { showLogLifespanDialog = true },
            )
            SettingNavRow(
                title = stringResource(R.string.settings_go_log_heading),
                description = logLevelSummary(context, logLevel),
                leadingIcon = Icons.Filled.Tune,
                onClick = { showLogLevelDialog = true },
            )
            SettingToggleRow(
                title = stringResource(R.string.download_ip_info_title),
                description = stringResource(
                    R.string.download_ip_info_desc,
                    stringResource(R.string.lbl_ipinfo_inc),
                ),
                leadingIcon = Icons.Filled.CloudDownload,
                checked = downloadIpInfo,
                onCheckedChange = { next ->
                    downloadIpInfo = next
                    scope.launch(Dispatchers.IO) {
                        persistentState.downloadIpInfo = next
                        logEvent("Download ipinfo inc set to $next")
                    }
                },
            )
            if (Utilities.isPlayStoreFlavour()) {
                SettingToggleRow(
                    title = stringResource(R.string.settings_firebase_error_reporting_heading),
                    description = stringResource(R.string.settings_firebase_error_reporting_desc),
                    leadingIcon = Icons.Filled.BugReport,
                    checked = firebaseReporting,
                    onCheckedChange = { next ->
                        firebaseReporting = next
                        scope.launch(Dispatchers.IO) {
                            FirebaseErrorReporting.setEnabled(next)
                            persistentState.firebaseErrorReportingEnabled = next
                            if (next) {
                                val now = System.currentTimeMillis()
                                val fortyFiveDaysMs = TimeUnit.DAYS.toMillis(
                                    FirebaseErrorReporting.TOKEN_REGENERATION_PERIOD_DAYS,
                                )
                                var token = persistentState.firebaseUserToken
                                val ts = persistentState.firebaseUserTokenTimestamp
                                if (token.isBlank() || now - ts > fortyFiveDaysMs) {
                                    token = Utilities.getRandomString(FirebaseErrorReporting.TOKEN_LENGTH)
                                    persistentState.firebaseUserToken = token
                                    persistentState.firebaseUserTokenTimestamp = now
                                }
                                runCatching { FirebaseErrorReporting.setUserId(token) }
                            }
                            logEvent("Firebase error reporting enabled set to $next")
                        }
                    },
                )
            }

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader(stringResource(R.string.tv_settings_section_boot))
            SettingToggleRow(
                title = stringResource(R.string.settings_autostart_bootup_heading),
                description = stringResource(R.string.settings_autostart_bootup_desc),
                leadingIcon = Icons.Filled.PlayCircleOutline,
                checked = autoStartBoot,
                onCheckedChange = { next ->
                    autoStartBoot = next
                    scope.launch(Dispatchers.IO) {
                        persistentState.prefAutoStartBootUp = next
                    }
                },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader(stringResource(R.string.lbl_advanced))
            SettingNavRow(
                title = stringResource(R.string.anti_censorship_title),
                description = stringResource(R.string.ac_desc),
                leadingIcon = Icons.Filled.Shield,
                onClick = { navController?.navigate("settings/anti-censorship") },
            )
            SettingNavRow(
                title = stringResource(R.string.console_log_title),
                description = stringResource(R.string.tv_settings_console_log_desc),
                leadingIcon = Icons.Filled.BugReport,
                onClick = { navController?.navigate("settings/console-log") },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader(stringResource(R.string.title_about))
            val versionLabel = remember(context) {
                val pInfo = Utilities.getPackageMetadata(context.packageManager, context.packageName)
                val vName = pInfo?.versionName?.takeIf { it.isNotBlank() } ?: BuildConfig.VERSION_NAME
                "$vName (${BuildConfig.FLAVOR})"
            }
            SettingNavRow(
                title = stringResource(
                    R.string.about_version_install_source,
                    versionLabel,
                    stringResource(R.string.tv_settings_install_source_tv),
                ),
                description = stringResource(R.string.tv_settings_version_copy_fmt, BuildConfig.BASE_VERSION_CODE),
                leadingIcon = Icons.Filled.Info,
                onClick = {
                    val copied = UIUtils.clipboardCopy(context, versionLabel, "version")
                    Toast.makeText(
                        context,
                        context.getString(if (copied) R.string.copied_clipboard else R.string.copy_failed_toast),
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            )
            SettingNavRow(
                title = stringResource(R.string.about_privacy_policy),
                description = stringResource(R.string.about_privacy_policy_link),
                leadingIcon = Icons.Filled.Policy,
                onClick = { showPrivacyQr = true },
            )

            Spacer(Modifier.height(32.dp))
        }
    }

    if (showPrivacyQr) {
        val privacyUrl = stringResource(R.string.about_privacy_policy_link)
        val canOpenTv = remember(privacyUrl, context) {
            canResolveNonStubActivity(context, Intent(Intent.ACTION_VIEW, Uri.parse(privacyUrl)))
        }
        TvQrDialog(
            title = stringResource(R.string.about_privacy_policy),
            subtitle = stringResource(R.string.tv_qr_privacy_subtitle),
            qrPayload = privacyUrl,
            displayValue = privacyUrl,
            onDismiss = { showPrivacyQr = false },
            secondaryLabel = if (canOpenTv) stringResource(R.string.tv_open_on_tv) else null,
            onSecondaryAction = if (canOpenTv) {
                {
                    showPrivacyQr = false
                    UIUtils.openUrl(context, privacyUrl)
                }
            } else {
                null
            },
        )
    }

    if (showProtectionModeDialog) {
        ProtectionModeDialog(
            currentMode = currentMode,
            onSelect = { selected ->
                showProtectionModeDialog = false
                if (currentMode == selected) return@ProtectionModeDialog
                currentMode = selected
                scope.launch(Dispatchers.IO) {
                    appConfig.changeBraveMode(selected.mode)
                    logEvent("protection mode changed", "Protection mode changed to: ${selected.name}")
                }
            },
            onDismiss = { showProtectionModeDialog = false },
        )
    }

    if (showPauseDurationDialog) {
        PauseDurationDialog(
            currentMinutes = pauseDurationMinutes,
            onSelect = { minutes ->
                showPauseDurationDialog = false
                if (pauseDurationMinutes == minutes) return@PauseDurationDialog
                pauseDurationMinutes = minutes
                scope.launch(Dispatchers.IO) {
                    persistentState.pauseDurationMinutes = minutes
                    logEvent("pause duration changed", "Default pause duration set to $minutes min")
                }
            },
            onDismiss = { showPauseDurationDialog = false },
        )
    }

    if (showIpDialog) {
        InternetProtocolDialog(
            currentProtocolId = internetProtocolId,
            onSelect = { selected ->
                showIpDialog = false
                if (internetProtocolId == selected.id) return@InternetProtocolDialog
                internetProtocolId = selected.id
                scope.launch(Dispatchers.IO) {
                    persistentState.internetProtocolType = selected.id
                    if (selected == InternetProtocol.ALWAYSv46) {
                        persistentState.enableStabilityDependentSettings()
                    }
                    logEvent("internet protocol changed", "Internet protocol changed to: ${selected.name}")
                }
            },
            onDismiss = { showIpDialog = false },
        )
    }

    if (showVpnPolicyDialog) {
        VpnPolicyDialog(
            currentPolicy = vpnBuilderPolicy,
            onSelect = { policy ->
                showVpnPolicyDialog = false
                vpnBuilderPolicy = policy
                if (policy == POLICY_FIXED) {
                    useMaxMtu = true
                    internetProtocolId = InternetProtocol.ALWAYSv46.id
                }
                scope.launch(Dispatchers.IO) {
                    persistentState.vpnBuilderPolicy = policy
                    if (policy == POLICY_FIXED) {
                        persistentState.enableStabilityDependentSettings()
                        persistentState.useMaxMtu = true
                        persistentState.internetProtocolType = InternetProtocol.ALWAYSv46.id
                    }
                    logEvent("vpn builder network policy changed", "VPN builder network policy changed to index: $policy")
                }
            },
            onDismiss = { showVpnPolicyDialog = false },
        )
    }

    if (showRinrWarningDialog) {
        RethinkInRethinkDialog(
            onExemptAndEnable = {
                showRinrWarningDialog = false
                routeRethinkInRethink = true
                val rethinkUid = android.os.Process.myUid()
                scope.launch(Dispatchers.IO) {
                    FirewallManager.exemptRethinkApp(rethinkUid)
                    persistentState.routeRethinkInRethink = true
                    logEvent("rinr enabled", "Rethink in Rethink enabled")
                }
            },
            onEnableAnyway = {
                showRinrWarningDialog = false
                routeRethinkInRethink = true
                scope.launch(Dispatchers.IO) {
                    persistentState.routeRethinkInRethink = true
                    logEvent("rinr enabled", "Rethink in Rethink enabled (no exemptions)")
                }
            },
            onCancel = { showRinrWarningDialog = false },
        )
    }

    if (showRestoreTunnelDialog) {
        RulesConfirmDialog(
            title = stringResource(R.string.restore_defaults_dialog_title),
            message = stringResource(R.string.restore_defaults_dialog_message),
            confirmLabel = stringResource(R.string.lbl_proceed),
            onConfirm = {
                showRestoreTunnelDialog = false
                scope.launch {
                    withContext(Dispatchers.IO) {
                        persistentState.restoreTunnelSettingsDefaults()
                        logEvent("restore defaults", "User restored tunnel settings to default values")
                    }
                    syncFromPersistentState()
                    Utilities.showToastUiCentered(
                        context,
                        context.getString(R.string.restore_defaults_success_toast),
                        Toast.LENGTH_SHORT,
                    )
                }
            },
            onDismiss = { showRestoreTunnelDialog = false },
        )
    }

    if (showLogLifespanDialog) {
        LogLifespanDialog(
            context = context,
            currentLifespan = logLifespan,
            onSelect = { idx, label ->
                showLogLifespanDialog = false
                val nextId = idx.toLong()
                if (logLifespan == nextId) return@LogLifespanDialog
                logLifespan = nextId
                scope.launch(Dispatchers.IO) {
                    persistentState.logLifespan = nextId
                    workScheduler.schedulePurgeConnectionsLog()
                    logEvent("Log lifespan set to $label")
                }
            },
            onDismiss = { showLogLifespanDialog = false },
        )
    }

    if (showLogLevelDialog) {
        LogLevelDialog(
            currentLevel = logLevel,
            onSelect = { level ->
                showLogLevelDialog = false
                if (level == logLevel) return@LogLevelDialog
                logLevel = level
                scope.launch(logSerial) {
                    persistentState.goLoggerLevel = level.toLong()
                    Logger.uiLogLevel = level.toLong()
                    Logger.updateConfigLevel(level.toLong())
                    GoVpnAdapter.setLogLevel(
                        level,
                        Logger.uiLogLevel.toInt(),
                        persistentState.includeFileTrace,
                    )
                    logEvent("app log level set to $level", "User changed app log level to $level")
                }
            },
            onDismiss = { showLogLevelDialog = false },
        )
    }

    pendingLockdownChecks?.let { checks ->
        LockdownCompatibilityDialog(
            checks = checks,
            onApply = { resolveConflicts ->
                pendingLockdownChecks = null
                scope.launch {
                    withContext(Dispatchers.IO) {
                        if (resolveConflicts) {
                            disableConflictingOptions(checks, appConfig, persistentState)
                        }
                        persistentState.wgGlobalLockdown = true
                        logEvent(
                            "proxy global lockdown",
                            "proxy global lockdown mode set to: true (resolve=$resolveConflicts)",
                        )
                    }
                    syncFromPersistentState()
                }
            },
            onCancel = {
                pendingLockdownChecks = null
                wgGlobalLockdown = false
            },
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SettingNavRow(
    title: String,
    description: String,
    leadingIcon: ImageVector? = null,
    leadingIconRes: Int? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val chevronOffset by animateDpAsState(
        targetValue = if (focused) 3.dp else 0.dp,
        animationSpec = com.celzero.bravedns.tv.ui.theme.TvMotion.quick(),
        label = "settingNavChevron",
    )
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.rowColors(),
        scale = TvSurfaceStyles.expressiveScale(),
        border = TvSurfaceStyles.interactiveBorder(),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .onFocusChanged { focused = it.isFocused },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TvSpacing.ContentHorizontal, vertical = TvSpacing.ContentVertical),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingIcon != null || leadingIconRes != null) {
                Box(
                    modifier = Modifier
                        .size(TvSizes.LeadingIconBadge)
                        .background(
                            if (enabled) TvColors.SurfaceContainerHighest else TvColors.DisabledContainer,
                            TvShapes.Medium,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (leadingIcon != null) {
                        Icon(
                            imageVector = leadingIcon,
                            contentDescription = null,
                            tint = if (enabled) MaterialTheme.colorScheme.primary else TvColors.DisabledContent,
                            modifier = Modifier.size(TvSizes.LeadingIcon),
                        )
                    } else if (leadingIconRes != null) {
                        Icon(
                            painter = painterResource(leadingIconRes),
                            contentDescription = null,
                            tint = if (enabled) MaterialTheme.colorScheme.primary else TvColors.DisabledContent,
                            modifier = Modifier.size(TvSizes.LeadingIcon),
                        )
                    }
                }
                Spacer(Modifier.width(TvSpacing.IconTextGap))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(TvSpacing.RowGap))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(20.dp)
                    .offset { IntOffset(chevronOffset.roundToPx(), 0) },
            )
        }
    }
}

/**
 * Maps each DNS setting row on TV to the same vector drawable resource used in
 * the full variant (`fragment_dns_configure.xml`).
 */
internal object TvDnsSettingIcons {
    val dnsAlg = R.drawable.ic_adv_dns_filter
    val splitDns = R.drawable.ic_split_dns
    val dnsCache = R.drawable.ic_auto_start
    val preventDnsLeaks = R.drawable.ic_prevent_dns_leaks
    val proxyDns = R.drawable.ic_prevent_dns_proxy
    val blockUnknownDns = R.drawable.ic_block_unknown_dns
    val sysDnsUndelegated = R.drawable.ic_undelegated_domain
    val sysDnsCaptive = R.drawable.ic_captive_portal_setting
    val periodicBlocklistCheck = R.drawable.ic_blocklist_update_check
    val allowedDnsRecordTypes = R.drawable.ic_allow_dns_records
    val dnsBypass = R.drawable.ic_use_fallback_bypass

    val all: List<Int> = listOf(
        dnsAlg,
        splitDns,
        dnsCache,
        preventDnsLeaks,
        proxyDns,
        blockUnknownDns,
        sysDnsUndelegated,
        sysDnsCaptive,
        periodicBlocklistCheck,
        allowedDnsRecordTypes,
        dnsBypass,
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun DnsSection(
    navController: NavController?,
    context: Context,
    appConfig: AppConfig,
    persistentState: PersistentState,
    scope: CoroutineScope,
    eventLogger: EventLogger,
    reloadVersion: Int,
) {
    val workScheduler = koinInject<WorkScheduler>()
    var dnsAlg by remember(reloadVersion) { mutableStateOf(persistentState.enableDnsAlg) }
    var splitDns by remember(reloadVersion) { mutableStateOf(persistentState.splitDns) }
    var dnsCache by remember(reloadVersion) { mutableStateOf(persistentState.enableDnsCache) }
    var preventDnsLeaks by remember(reloadVersion) { mutableStateOf(persistentState.preventDnsLeaks) }
    var preventDnsLeaksLocked by remember { mutableStateOf(false) }
    var proxyDns by remember(reloadVersion) { mutableStateOf(!persistentState.proxyDns) }
    var proxyDnsLocked by remember { mutableStateOf(false) }
    var blockUnknownDns by remember(reloadVersion) { mutableStateOf(persistentState.blockDnsForUnknownApp) }
    var sysDnsUndelegated by remember(reloadVersion) {
        mutableStateOf(persistentState.useSystemDnsForUndelegatedDomains)
    }
    var sysDnsCaptive by remember(reloadVersion) {
        mutableStateOf(persistentState.useSystemDnsOnCaptivePortal)
    }
    var periodicCheck by remember(reloadVersion) {
        mutableStateOf(persistentState.periodicallyCheckBlocklistUpdate)
    }

    LaunchedEffect(reloadVersion) {
        val (proxyLocked, leaksLocked) = withContext(Dispatchers.IO) {
            runCatching {
                val proxyApp = appConfig.getSelectedDnsProxyDetails()?.proxyAppName
                val defaultApp = context.getString(R.string.cd_custom_dns_proxy_default_app)
                val isAppDnsProxy = appConfig.isDnsProxyActive() &&
                    !proxyApp.isNullOrBlank() &&
                    proxyApp != defaultApp &&
                    !proxyApp.equals("None", ignoreCase = true) &&
                    !proxyApp.equals("Nobody", ignoreCase = true)
                val leaksLock = isAppDnsProxy && !persistentState.excludeAppsInProxy
                isAppDnsProxy to leaksLock
            }.getOrDefault(false to false)
        }
        proxyDnsLocked = proxyLocked
        preventDnsLeaksLocked = leaksLocked
    }

    fun logEvent(msg: String, details: String) {
        eventLogger.log(EventType.UI_SETTING_CHANGED, Severity.LOW, msg, EventSource.UI, true, details)
    }

    @StringRes
    fun blockFreeDnsLabelRes(mode: BlockFreeDnsModeBottomSheet.BlockFreeDnsMode): Int = when (mode) {
        BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.FALLBACK -> R.string.bfdm_option_bootstrap_label
        BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.GLOBAL -> R.string.bfdm_option_global_label
        BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.AUTO -> R.string.bfdm_option_auto_label
    }

    SettingSectionHeader(stringResource(R.string.dns_mode_info_title))
    if (persistentState.dnsTaskerAutomationEnabled) {
        val hasAllowedApps = AutomationActivity.parsePackages(persistentState.appTriggerPackages).isNotEmpty()
        val title = stringResource(
            R.string.two_argument_dot,
            stringResource(R.string.tasker_dns_automation_title),
            stringResource(if (hasAllowedApps) R.string.lbl_active else R.string.lbl_inactive)
        )
        val descRes = if (hasAllowedApps) {
            R.string.dns_automation_warning_desc_active
        } else {
            R.string.dns_automation_warning_desc_no_apps
        }
        androidx.tv.material3.Surface(
            shape = TvShapes.Medium,
            colors = androidx.tv.material3.SurfaceDefaults.colors(
                containerColor = TvColors.SurfaceContainer,
                contentColor = TvColors.OnSurface,
            ),
            border = Border(
                border = BorderStroke(1.dp, TvColors.Warning.copy(alpha = 0.65f)),
                shape = TvShapes.Medium,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Filled.Info,
                    contentDescription = null,
                    tint = TvColors.Warning,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        color = TvColors.Warning,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = stringResource(descRes),
                        color = TvColors.OnSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
    SettingToggleRow(
        title = stringResource(R.string.cd_dns_alg_heading),
        description = stringResource(R.string.cd_dns_alg_desc),
        leadingIconRes = TvDnsSettingIcons.dnsAlg,
        checked = dnsAlg,
        onCheckedChange = { next ->
            dnsAlg = next
            if (!next && !isAtleastR() && splitDns) {
                splitDns = false
                scope.launch(Dispatchers.IO) {
                    persistentState.enableDnsAlg = false
                    persistentState.splitDns = false
                }
            } else {
                scope.launch(Dispatchers.IO) { persistentState.enableDnsAlg = next }
            }
            logEvent("dns alg setting? $next", "User changed dns alg setting to $next")
        },
    )
    SettingToggleRow(
        title = stringResource(R.string.cd_split_dns_heading),
        description = stringResource(R.string.cd_split_dns_desc),
        leadingIconRes = TvDnsSettingIcons.splitDns,
        checked = splitDns,
        onCheckedChange = { next ->
            splitDns = next
            if (next && !isAtleastR() && !dnsAlg) {
                dnsAlg = true
                scope.launch(Dispatchers.IO) {
                    persistentState.splitDns = true
                    persistentState.enableDnsAlg = true
                }
            } else {
                scope.launch(Dispatchers.IO) { persistentState.splitDns = next }
            }
            logEvent("split dns? $next", "User changed split dns setting to $next")
        },
    )
    SettingToggleRow(
        title = stringResource(R.string.dc_setting_dns_cache_heading),
        description = stringResource(R.string.dc_setting_dns_cache_desc),
        leadingIconRes = TvDnsSettingIcons.dnsCache,
        checked = dnsCache,
        onCheckedChange = { next ->
            dnsCache = next
            scope.launch(Dispatchers.IO) { persistentState.enableDnsCache = next }
            logEvent("dns cache? $next", "User changed dns cache in tunnel setting to $next")
        },
    )
    SettingToggleRow(
        title = stringResource(R.string.dc_dns_leaks_heading),
        description = stringResource(
            if (preventDnsLeaksLocked) R.string.tv_settings_prevent_leaks_locked_desc
            else R.string.tv_settings_prevent_leaks_desc,
        ),
        leadingIconRes = TvDnsSettingIcons.preventDnsLeaks,
        checked = preventDnsLeaks,
        enabled = !preventDnsLeaksLocked,
        onCheckedChange = { next ->
            preventDnsLeaks = next
            scope.launch(Dispatchers.IO) { persistentState.preventDnsLeaks = next }
            logEvent("prevent dns leaks? $next", "User changed prevent dns leaks setting to $next")
        },
    )
    val bypassDesc = remember(reloadVersion, splitDns, context) {
        if (splitDns) {
            context.getString(
                blockFreeDnsLabelRes(BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.fromMode(persistentState.blockFreeDnsMode)),
            )
        } else {
            val defaultMode = if (isAtleastR()) {
                BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.AUTO
            } else {
                BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.FALLBACK
            }
            context.getString(R.string.tv_settings_split_disabled_fmt, context.getString(blockFreeDnsLabelRes(defaultMode)))
        }
    }
    SettingToggleRow(
        title = stringResource(R.string.dc_proxy_dns_heading),
        description = stringResource(
            if (proxyDnsLocked) R.string.tv_settings_never_proxy_dns_locked_desc
            else R.string.dc_proxy_dns_desc,
        ),
        leadingIconRes = TvDnsSettingIcons.proxyDns,
        checked = proxyDns,
        enabled = !proxyDnsLocked,
        onCheckedChange = { next ->
            proxyDns = next
            scope.launch(Dispatchers.IO) { persistentState.proxyDns = !next }
            logEvent("proxy dns? $next", "User changed never proxy dns setting to $next")
        },
    )
    SettingToggleRow(
        title = stringResource(R.string.dc_block_unknown_heading),
        description = stringResource(R.string.dc_block_unknown_desc),
        leadingIconRes = TvDnsSettingIcons.blockUnknownDns,
        checked = blockUnknownDns,
        onCheckedChange = { next ->
            blockUnknownDns = next
            scope.launch(Dispatchers.IO) { persistentState.blockDnsForUnknownApp = next }
            logEvent("block unknown dns? $next", "User changed block unknown dns setting to $next")
        },
    )
    SettingToggleRow(
        title = stringResource(R.string.dc_use_sys_dns_undelegated_heading),
        description = stringResource(R.string.dc_use_sys_dns_undelegated_desc),
        leadingIconRes = TvDnsSettingIcons.sysDnsUndelegated,
        checked = sysDnsUndelegated,
        onCheckedChange = { next ->
            sysDnsUndelegated = next
            scope.launch(Dispatchers.IO) { persistentState.useSystemDnsForUndelegatedDomains = next }
        },
    )
    SettingToggleRow(
        title = stringResource(R.string.dc_use_sys_dns_captive_heading),
        description = stringResource(R.string.dc_use_sys_dns_captive_desc),
        leadingIconRes = TvDnsSettingIcons.sysDnsCaptive,
        checked = sysDnsCaptive,
        onCheckedChange = { next ->
            sysDnsCaptive = next
            scope.launch(Dispatchers.IO) { persistentState.useSystemDnsOnCaptivePortal = next }
        },
    )
    SettingToggleRow(
        title = stringResource(R.string.dc_check_update_heading),
        description = stringResource(R.string.dc_check_update_desc),
        leadingIconRes = TvDnsSettingIcons.periodicBlocklistCheck,
        checked = periodicCheck,
        onCheckedChange = { next ->
            periodicCheck = next
            scope.launch(Dispatchers.IO) {
                persistentState.periodicallyCheckBlocklistUpdate = next
                if (next) {
                    workScheduler.scheduleBlocklistUpdateCheckJob()
                } else {
                    WorkManager.getInstance(context)
                        .cancelAllWorkByTag(WorkScheduler.BLOCKLIST_UPDATE_CHECK_JOB_TAG)
                }
            }
            logEvent("periodic blocklist check? $next", "User changed periodic blocklist check to $next")
        },
    )
    val recordSummary = remember(reloadVersion, context) {
        if (persistentState.dnsRecordTypesAutoMode) {
            context.getString(R.string.dns_record_types_auto_mode_status)
        } else {
            context.getString(
                R.string.tv_rpn_detail_selected_fmt,
                persistentState.getAllowedDnsRecordTypes().size,
            )
        }
    }
    SettingNavRow(
        title = stringResource(R.string.cd_allowed_dns_record_types_heading),
        description = recordSummary,
        leadingIconRes = TvDnsSettingIcons.allowedDnsRecordTypes,
        onClick = { navController?.navigate("settings/dns-record-types") },
    )
    SettingNavRow(
        title = stringResource(R.string.bfdm_heading),
        description = bypassDesc,
        leadingIconRes = TvDnsSettingIcons.dnsBypass,
        onClick = { navController?.navigate("settings/dns-bypass") },
    )
}

// ---- Dialogs & Helpers ----

@Composable
internal fun ProtectionModeDialog(
    currentMode: AppConfig.BraveMode,
    onSelect: (AppConfig.BraveMode) -> Unit,
    onDismiss: () -> Unit,
) {
    val options = listOf(
        Triple(
            AppConfig.BraveMode.DNS,
            R.string.dns_mode_info_title,
            R.string.tv_settings_mode_dns_desc,
        ),
        Triple(
            AppConfig.BraveMode.FIREWALL,
            R.string.firewall_mode_info_title,
            R.string.tv_settings_mode_firewall_desc,
        ),
        Triple(
            AppConfig.BraveMode.DNS_FIREWALL,
            R.string.hybrid_mode_info_title,
            R.string.tv_settings_mode_dns_fw_desc,
        ),
    )
    TvSheetDialog(
        title = stringResource(R.string.tv_settings_protection_mode),
        onDismiss = onDismiss,
        dismissLabel = stringResource(R.string.lbl_cancel),
    ) {
        options.forEach { (mode, titleRes, descRes) ->
            OptionPickerRow(
                title = stringResource(titleRes),
                description = stringResource(descRes),
                selected = currentMode == mode,
                onClick = { onSelect(mode) },
            )
        }
    }
}

@Composable
internal fun PauseDurationDialog(
    currentMinutes: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val options = listOf(
        Triple(5, R.string.tv_settings_pause_5_title, R.string.tv_settings_pause_5_desc),
        Triple(15, R.string.tv_settings_pause_15_title, R.string.tv_settings_pause_15_desc),
        Triple(30, R.string.tv_home_range_30m, R.string.tv_settings_pause_30_desc),
        Triple(60, R.string.tv_settings_pause_60_title, R.string.tv_settings_pause_60_desc),
    )
    TvSheetDialog(
        title = stringResource(R.string.tv_settings_pause_duration),
        onDismiss = onDismiss,
        dismissLabel = stringResource(R.string.lbl_cancel),
    ) {
        options.forEach { (minutes, titleRes, descRes) ->
            OptionPickerRow(
                title = stringResource(titleRes),
                description = stringResource(descRes),
                selected = currentMinutes == minutes,
                onClick = { onSelect(minutes) },
            )
        }
    }
}

@Composable
internal fun LogLevelDialog(
    currentLevel: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val levelLabelRes = listOf(
        R.string.settings_gologger_dialog_option_0,
        R.string.settings_gologger_dialog_option_1,
        R.string.settings_gologger_dialog_option_2,
        R.string.settings_gologger_dialog_option_3,
        R.string.settings_gologger_dialog_option_4,
        R.string.settings_gologger_dialog_option_5,
        R.string.settings_gologger_dialog_option_6,
        R.string.settings_gologger_dialog_option_7,
    )
    TvSheetDialog(
        title = stringResource(R.string.settings_go_log_heading),
        onDismiss = onDismiss,
        dismissLabel = stringResource(R.string.lbl_cancel),
    ) {
        levelLabelRes.forEachIndexed { level, labelRes ->
            OptionPickerRow(
                title = stringResource(labelRes),
                description = stringResource(logLevelDescriptionRes(level)),
                selected = currentLevel == level,
                onClick = { onSelect(level) },
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun OptionPickerRow(
    title: String,
    description: String? = null,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(),
        colors = TvSurfaceStyles.selectableRowColors(selected = selected),
        border = TvSurfaceStyles.interactiveBorder(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TvSpacing.ContentHorizontal, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.titleMedium)
                if (!description.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (selected) LocalContentColor.current.copy(alpha = 0.8f)
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (selected) {
                Spacer(Modifier.width(TvSpacing.IconTextGap))
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun InternetProtocolDialog(
    currentProtocolId: Int,
    onSelect: (InternetProtocol) -> Unit,
    onDismiss: () -> Unit,
) {
    val alwaysV46Label = stringResource(R.string.settings_ip_text_ipv4) + " & " +
        stringResource(R.string.settings_ip_text_ipv6) + " " +
        stringResource(R.string.lbl_experimental)
    val options = listOf(
        InternetProtocol.IPv4 to stringResource(R.string.settings_ip_dialog_ipv4),
        InternetProtocol.IPv6 to stringResource(R.string.settings_ip_dialog_ipv6),
        InternetProtocol.ALWAYSv46 to alwaysV46Label,
        InternetProtocol.IPv46 to stringResource(R.string.settings_ip_dialog_ipv46),
    )
    TvSheetDialog(
        title = stringResource(R.string.settings_ip_dialog_title),
        onDismiss = onDismiss,
        dismissLabel = stringResource(R.string.lbl_cancel),
    ) {
        options.forEach { (proto, label) ->
            OptionPickerRow(
                title = label,
                selected = currentProtocolId == proto.id,
                onClick = { onSelect(proto) },
            )
        }
    }
}

@Composable
private fun VpnPolicyDialog(
    currentPolicy: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val fixedTitle = stringResource(
        R.string.two_argument_space,
        stringResource(R.string.vpn_policy_fixed),
        stringResource(R.string.lbl_experimental),
    )
    val options = listOf(
        Triple(POLICY_AUTO, stringResource(R.string.settings_ip_text_ipv46), stringResource(R.string.vpn_policy_auto_desc)),
        Triple(POLICY_SENSITIVE, stringResource(R.string.vpn_policy_sensitive), stringResource(R.string.vpn_policy_sensitive_desc)),
        Triple(POLICY_RELAXED, stringResource(R.string.vpn_policy_relaxed), stringResource(R.string.vpn_policy_relaxed_desc)),
        Triple(POLICY_FIXED, fixedTitle, stringResource(R.string.vpn_policy_fixed_desc)),
    )
    TvSheetDialog(
        title = stringResource(R.string.vpn_policy_title),
        onDismiss = onDismiss,
        dismissLabel = stringResource(R.string.lbl_cancel),
    ) {
        options.forEach { (policyId, title, desc) ->
            OptionPickerRow(
                title = title,
                description = desc,
                selected = currentPolicy == policyId,
                onClick = { onSelect(policyId) },
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun RethinkInRethinkDialog(
    onExemptAndEnable: () -> Unit,
    onEnableAnyway: () -> Unit,
    onCancel: () -> Unit,
) {
    TvSheetDialog(
        title = stringResource(R.string.settings_rinr_btmsht_title),
        onDismiss = onCancel,
    ) {
        Text(
            text = stringResource(R.string.settings_rinr_btmsht_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
            TvButton(
                text = stringResource(R.string.settings_rinr_exempt_btn),
                onClick = onExemptAndEnable,
            )
            TvButton(
                text = stringResource(R.string.app_info_rethink_warning_proceed),
                onClick = onEnableAnyway,
                containerColor = TvColors.SurfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurface,
            )
            TvButton(
                text = stringResource(R.string.lbl_cancel),
                onClick = onCancel,
                containerColor = TvColors.SurfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun LogLifespanDialog(
    context: Context,
    currentLifespan: Long,
    onSelect: (Int, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val items = remember { LogLifespan.getLifespanStrings(context) }
    TvSheetDialog(
        title = stringResource(R.string.settings_log_lifespan_heading),
        onDismiss = onDismiss,
        dismissLabel = stringResource(R.string.lbl_cancel),
    ) {
        items.forEachIndexed { idx, label ->
            OptionPickerRow(
                title = label,
                selected = currentLifespan.toInt() == idx,
                onClick = { onSelect(idx, label) },
            )
        }
    }
}

private enum class LockdownCheckType {
    SYSTEM_DNS,
    BOOTSTRAP_DNS,
    DNS_PROXY,
    ORBOT,
    HTTP_PROXY,
    SOCKS5,
    ANTI_CENSORSHIP,
    NO_PROXY,
    RETHINK_BYPASS,
}

private data class LockdownCheckItem(
    val label: String,
    val description: String,
    val hasConflict: Boolean,
    val type: LockdownCheckType,
)

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun LockdownCompatibilityDialog(
    checks: List<LockdownCheckItem>,
    onApply: (resolveConflicts: Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    val hasConflicts = checks.any { it.hasConflict }
    var autoResolve by remember { mutableStateOf(true) }

    TvSheetDialog(
        title = stringResource(R.string.lockdown_check_dialog_title),
        onDismiss = onCancel,
    ) {
        Text(
            text = stringResource(R.string.lockdown_check_dialog_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        checks.forEach { check ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant, TvShapes.Small)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (check.hasConflict) Icons.Filled.ErrorOutline else Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = if (check.hasConflict) TvColors.Error else TvColors.Success,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = check.label, style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = check.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Box(
                    modifier = Modifier
                        .background(
                            if (check.hasConflict) TvColors.ErrorContainer else TvColors.SuccessContainer,
                            TvShapes.Pill,
                        )
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (check.hasConflict) R.string.lockdown_check_conflict
                            else R.string.lockdown_check_ok,
                        ),
                        color = if (check.hasConflict) TvColors.Error else TvColors.Success,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }

        if (!hasConflicts) {
            Text(
                text = stringResource(R.string.lockdown_check_all_ok),
                style = MaterialTheme.typography.bodyMedium,
                color = TvColors.Success,
            )
        } else {
            SettingToggleRow(
                title = stringResource(R.string.lockdown_check_disable_switch),
                description = stringResource(R.string.lockdown_check_disable_switch_desc),
                checked = autoResolve,
                onCheckedChange = { autoResolve = it },
            )
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
            TvButton(
                text = stringResource(R.string.lockdown_check_apply),
                enabled = !hasConflicts || autoResolve,
                onClick = { onApply(hasConflicts && autoResolve) },
            )
            if (hasConflicts) {
                TvButton(
                    text = stringResource(R.string.lbl_proceed),
                    onClick = { onApply(false) },
                    containerColor = TvColors.SurfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
            }
            TvButton(
                text = stringResource(R.string.lockdown_check_cancel),
                onClick = onCancel,
                containerColor = TvColors.SurfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

private suspend fun collectLockdownChecks(
    context: Context,
    appConfig: AppConfig,
    persistentState: PersistentState,
): List<LockdownCheckItem> {
    val checks = mutableListOf<LockdownCheckItem>()
    val defaultAppLabel = context.getString(R.string.cd_custom_dns_proxy_default_app)

    checks.add(
        LockdownCheckItem(
            label = context.getString(R.string.lockdown_check_dns_system),
            description = context.getString(R.string.lockdown_check_dns_system_desc),
            hasConflict = appConfig.isSystemDns(),
            type = LockdownCheckType.SYSTEM_DNS,
        ),
    )

    checks.add(
        LockdownCheckItem(
            label = context.getString(R.string.lockdown_check_dns_bootstrap),
            description = context.getString(R.string.lockdown_check_dns_bootstrap_desc),
            hasConflict = persistentState.defaultDnsUrl.isEmpty(),
            type = LockdownCheckType.BOOTSTRAP_DNS,
        ),
    )

    if (appConfig.isDnsProxyActive()) {
        val appName = appConfig.getSelectedDnsProxyDetails()?.proxyAppName
        val conflict = !appName.isNullOrBlank() && appName != defaultAppLabel
        checks.add(
            LockdownCheckItem(
                label = context.getString(R.string.lockdown_check_dns_proxy),
                description = if (conflict) {
                    context.getString(R.string.lockdown_check_dns_proxy_desc, appName)
                } else {
                    context.getString(R.string.lockdown_check_dns_proxy)
                },
                hasConflict = conflict,
                type = LockdownCheckType.DNS_PROXY,
            ),
        )
    }

    if (appConfig.isOrbotProxyEnabled()) {
        checks.add(
            LockdownCheckItem(
                label = context.getString(R.string.lockdown_check_orbot),
                description = context.getString(R.string.lockdown_check_orbot_desc),
                hasConflict = true,
                type = LockdownCheckType.ORBOT,
            ),
        )
    }

    if (appConfig.isCustomHttpProxyEnabled()) {
        val appName = appConfig.getConnectedHttpProxy()?.proxyAppName
        val conflict = !appName.isNullOrBlank() && appName != defaultAppLabel
        checks.add(
            LockdownCheckItem(
                label = context.getString(R.string.lockdown_check_http_proxy),
                description = context.getString(R.string.lockdown_check_http_proxy_desc, appName.orEmpty()),
                hasConflict = conflict,
                type = LockdownCheckType.HTTP_PROXY,
            ),
        )
    }

    if (appConfig.isCustomSocks5Enabled()) {
        val appName = appConfig.getConnectedSocks5Proxy()?.proxyAppName
        val conflict = !appName.isNullOrBlank() && appName != defaultAppLabel
        checks.add(
            LockdownCheckItem(
                label = context.getString(R.string.lockdown_check_socks5),
                description = context.getString(R.string.lockdown_check_socks5_desc, appName.orEmpty()),
                hasConflict = conflict,
                type = LockdownCheckType.SOCKS5,
            ),
        )
    }

    val dialStrategy = persistentState.dialStrategy
    val retryStrategy = persistentState.retryStrategy
    val isAcDisabled = dialStrategy == AntiCensorshipActivity.DialStrategies.NEVER_SPLIT.mode
    val isHybridDial =
        dialStrategy == AntiCensorshipActivity.DialStrategies.TCP_PROXY.mode && persistentState.autoProxyEnabled
    val isNeverRetry = retryStrategy == AntiCensorshipActivity.RetryStrategies.RETRY_NEVER.mode
    checks.add(
        LockdownCheckItem(
            label = context.getString(R.string.lockdown_check_ac),
            description = context.getString(R.string.lockdown_check_ac_desc),
            hasConflict = !isAcDisabled && !(isHybridDial && isNeverRetry),
            type = LockdownCheckType.ANTI_CENSORSHIP,
        ),
    )

    val anyProxyEnabled = appConfig.isProxyEnabled() || RpnProxyManager.isRpnEnabled()
    if (!anyProxyEnabled) {
        checks.add(
            LockdownCheckItem(
                label = context.getString(R.string.lockdown_check_no_proxy),
                description = context.getString(R.string.lockdown_check_no_proxy_desc),
                hasConflict = true,
                type = LockdownCheckType.NO_PROXY,
            ),
        )
    }

    if (persistentState.routeRethinkInRethink &&
        FirewallManager.getAppInfoByPackage(context.packageName)?.isProxyExcluded == true
    ) {
        checks.add(
            LockdownCheckItem(
                label = context.getString(R.string.lockdown_check_rethink_bypass),
                description = context.getString(R.string.lockdown_check_rethink_bypass_desc),
                hasConflict = true,
                type = LockdownCheckType.RETHINK_BYPASS,
            ),
        )
    }

    return checks
}

private suspend fun disableConflictingOptions(
    checks: List<LockdownCheckItem>,
    appConfig: AppConfig,
    persistentState: PersistentState,
) {
    var proxiesRemoved = false
    for (check in checks) {
        if (!check.hasConflict) continue
        when (check.type) {
            LockdownCheckType.SYSTEM_DNS,
            LockdownCheckType.DNS_PROXY,
            -> appConfig.enableRethinkDnsPlus()
            LockdownCheckType.BOOTSTRAP_DNS ->
                persistentState.defaultDnsUrl = Constants.DEFAULT_DNS_LIST[1].url
            LockdownCheckType.ORBOT -> {
                val orbotType = AppConfig.ProxyType.of(appConfig.getOrbotProxyType())
                appConfig.removeProxy(orbotType, AppConfig.ProxyProvider.ORBOT)
            }
            LockdownCheckType.HTTP_PROXY -> {
                appConfig.removeProxy(AppConfig.ProxyType.HTTP, AppConfig.ProxyProvider.CUSTOM)
                if (!proxiesRemoved) {
                    val pt = AppConfig.ProxyType.of(appConfig.getProxyType())
                    val pp = AppConfig.ProxyProvider.getProxyProvider(appConfig.getProxyProvider())
                    if (pt != AppConfig.ProxyType.HTTP || pp != AppConfig.ProxyProvider.CUSTOM) {
                        appConfig.removeProxy(pt, pp)
                    }
                    proxiesRemoved = true
                }
            }
            LockdownCheckType.SOCKS5 ->
                appConfig.removeProxy(AppConfig.ProxyType.SOCKS5, AppConfig.ProxyProvider.CUSTOM)
            LockdownCheckType.ANTI_CENSORSHIP -> {
                persistentState.dialStrategy = AntiCensorshipActivity.DialStrategies.TCP_PROXY.mode
                persistentState.retryStrategy = AntiCensorshipActivity.RetryStrategies.RETRY_NEVER.mode
                persistentState.autoProxyEnabled = true
            }
            LockdownCheckType.NO_PROXY -> Unit
            LockdownCheckType.RETHINK_BYPASS ->
                persistentState.routeRethinkInRethink = false
        }
    }
}

private fun internetProtocolSummary(context: Context, protocolId: Int): String {
    val label = when (protocolId) {
        InternetProtocol.IPv4.id -> context.getString(R.string.settings_ip_text_ipv4)
        InternetProtocol.IPv6.id -> context.getString(R.string.settings_ip_text_ipv6)
        InternetProtocol.IPv46.id -> context.getString(R.string.settings_ip_text_ipv46)
        InternetProtocol.ALWAYSv46.id ->
            context.getString(R.string.settings_ip_text_ipv4) + " & " +
                context.getString(R.string.settings_ip_text_ipv6)
        else -> context.getString(R.string.settings_ip_text_ipv4)
    }
    return context.getString(R.string.settings_selected_ip_desc, label)
}

private fun vpnPolicySummary(context: Context, policy: Int): String = when (policy) {
    POLICY_AUTO -> context.getString(R.string.settings_ip_text_ipv46)
    POLICY_SENSITIVE -> context.getString(R.string.vpn_policy_sensitive)
    POLICY_RELAXED -> context.getString(R.string.vpn_policy_relaxed)
    POLICY_FIXED -> context.getString(R.string.vpn_policy_fixed)
    else -> context.getString(R.string.settings_ip_text_ipv46)
}

private fun protectionModeSummary(context: Context, mode: AppConfig.BraveMode): String = when (mode) {
    AppConfig.BraveMode.DNS -> context.getString(R.string.tv_settings_mode_dns_summary)
    AppConfig.BraveMode.FIREWALL -> context.getString(R.string.tv_settings_mode_firewall_summary)
    AppConfig.BraveMode.DNS_FIREWALL -> context.getString(R.string.tv_settings_mode_dns_fw_summary)
}

internal fun pauseDurationSummary(minutes: Int): String =
    "$minutes minutes · Used when pausing protection from Home"

private fun pauseDurationSummary(context: Context, minutes: Int): String =
    context.getString(R.string.tv_settings_pause_summary_fmt, minutes)

@StringRes
private fun logLevelDescriptionRes(level: Int): Int = when (level) {
    0 -> R.string.tv_settings_log_desc_0
    1 -> R.string.tv_settings_log_desc_1
    2 -> R.string.tv_settings_log_desc_2
    3 -> R.string.tv_settings_log_desc_3
    4 -> R.string.tv_settings_log_desc_4
    5 -> R.string.tv_settings_log_desc_5
    6 -> R.string.tv_settings_log_desc_6
    7 -> R.string.tv_settings_log_desc_7
    else -> R.string.tv_settings_log_desc_default
}

private fun logLevelSummary(context: Context, level: Int): String {
    val labelRes = when (level) {
        0 -> R.string.settings_gologger_dialog_option_0
        1 -> R.string.settings_gologger_dialog_option_1
        2 -> R.string.settings_gologger_dialog_option_2
        3 -> R.string.settings_gologger_dialog_option_3
        4 -> R.string.settings_gologger_dialog_option_4
        5 -> R.string.settings_gologger_dialog_option_5
        6 -> R.string.settings_gologger_dialog_option_6
        7 -> R.string.settings_gologger_dialog_option_7
        else -> R.string.settings_gologger_dialog_option_3
    }
    return context.getString(
        R.string.two_argument_dot,
        context.getString(labelRes),
        context.getString(logLevelDescriptionRes(level)),
    )
}
