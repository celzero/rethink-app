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
import android.widget.Toast
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.History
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
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.runtime.Composable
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
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.work.WorkManager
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
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvSheetDialog
import com.celzero.bravedns.tv.ui.rules.RulesConfirmDialog
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSizes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.ui.activity.AntiCensorshipActivity
import com.celzero.bravedns.ui.bottomsheet.BlockFreeDnsModeBottomSheet
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.FirebaseErrorReporting
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.LogLifespan
import com.celzero.bravedns.util.Logger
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
    val persistentState = koinInject<PersistentState>()
    val appConfig = koinInject<AppConfig>()
    val eventLogger = koinInject<EventLogger>()
    val scope = rememberCoroutineScope()

    var reloadVersion by remember { mutableIntStateOf(0) }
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
    var checkForAppUpdate by remember { mutableStateOf(persistentState.checkForAppUpdate) }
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
        checkForAppUpdate = persistentState.checkForAppUpdate
        firebaseReporting = persistentState.firebaseErrorReportingEnabled
        reloadVersion++
    }

    LaunchedEffect(backStackEntry) {
        if (backStackEntry != null) {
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
        title = "Settings",
        subtitle = "Protection, tunnel, network, DNS, and diagnostics options.",
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            SettingSectionHeader("General")
            SettingNavRow(
                title = "Protection mode",
                description = protectionModeSummary(currentMode),
                leadingIcon = Icons.Filled.Shield,
                onClick = { showProtectionModeDialog = true },
            )
            SettingNavRow(
                title = "Pause duration",
                description = pauseDurationSummary(pauseDurationMinutes),
                leadingIcon = Icons.Filled.Pause,
                onClick = { showPauseDurationDialog = true },
            )

            Spacer(Modifier.height(TvSpacing.GroupGap))
            SettingSectionHeader("Tunnel & Network")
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
                title = "Allow apps to bypass the VPN",
                description = "Lets apps that explicitly opt out (e.g. some VPN clients) skip Rethink.",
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
                title = "Allow LAN traffic",
                description = "Permits direct connections to RFC1918 addresses (printer / NAS / Chromecast on the same network).",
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
                title = "Use all available networks",
                description = "Carries traffic across every active network simultaneously, not just the default. Useful when Wi-Fi and Ethernet are both connected.",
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
                title = "Protocol translation (NAT64 / 6to4)",
                description = "Translates between IPv4 and IPv6 when the network only carries one of them.",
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
                description = "Reset tunnel, network policy, WireGuard global, and reliability options to defaults.",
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
            SettingSectionHeader("WireGuard")
            SettingToggleRow(
                title = "Global lockdown",
                description = "Drop traffic when no WireGuard tunnel is active. Use with caution — there is no fall-back path.",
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
                title = "Smart persistent keep-alive",
                description = "Adjusts WG keep-alive based on tunnel idle time. Lowers power / CPU when the TV is idle.",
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
            SettingSectionHeader("Reliability")
            SettingToggleRow(
                title = "Endpoint-independent mapping",
                description = "Improves NAT traversal for peer-to-peer protocols (game-streaming, VoIP, …).",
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
                title = "TCP keep-alive",
                description = "Sends periodic probes on idle TCP connections so flaky NAT routers don't time them out.",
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
                title = "Use maximum MTU",
                description = "Maximises tunnel MTU. Faster on stable networks, can break on flaky ones.",
                leadingIcon = Icons.Filled.AccessibilityNew,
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
                title = "Stall on no network",
                description = "Pause traffic until a network is back online, instead of failing connections.",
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
            SettingSectionHeader("Logs, Updates & Diagnostics")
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
                title = "Log level",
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
            if (!Utilities.isFdroidFlavour()) {
                SettingToggleRow(
                    title = stringResource(R.string.settings_check_update_heading),
                    description = stringResource(R.string.settings_check_update_desc),
                    leadingIcon = Icons.Filled.SystemUpdateAlt,
                    checked = checkForAppUpdate,
                    onCheckedChange = { next ->
                        checkForAppUpdate = next
                        scope.launch(Dispatchers.IO) {
                            persistentState.checkForAppUpdate = next
                            logEvent("Check for app update set to $next")
                        }
                    },
                )
            }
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
            SettingSectionHeader("Boot")
            SettingToggleRow(
                title = "Auto-start on boot",
                description = "Re-enable protection automatically when the TV powers on.",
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
            SettingSectionHeader("Advanced")
            SettingNavRow(
                title = "Anti-censorship",
                description = "Pick the dial-strategy + retry behaviour used to bypass DPI on hostile networks.",
                leadingIcon = Icons.Filled.Shield,
                onClick = { navController?.navigate("settings/anti-censorship") },
            )
            SettingNavRow(
                title = "Console log",
                description = "Rolling app diagnostics. Helpful when something looks broken — useful for bug reports.",
                leadingIcon = Icons.Filled.BugReport,
                onClick = { navController?.navigate("settings/console-log") },
            )

            Spacer(Modifier.height(32.dp))
        }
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
                    WorkScheduler(context, persistentState).schedulePurgeConnectionsLog()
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
                val isAppDnsProxy = appConfig.isDnsProxyActive() &&
                    !appConfig.getSelectedDnsProxyDetails()?.proxyAppName.isNullOrBlank()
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

    fun blockFreeDnsLabel(mode: BlockFreeDnsModeBottomSheet.BlockFreeDnsMode): String = when (mode) {
        BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.FALLBACK -> "Use Bootstrap DNS"
        BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.GLOBAL -> "Use Global DNS"
        BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.AUTO -> "Automatic"
    }

    SettingSectionHeader("DNS")
    SettingToggleRow(
        title = "Advanced DNS filtering (experimental)",
        description = "Assign unique IP per DNS request.",
        leadingIconRes = R.drawable.ic_adv_dns_filter,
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
        title = "Split DNS (experimental)",
        description = "Forward DNS queries from proxied apps to the proxy's DNS servers.",
        leadingIconRes = R.drawable.ic_split_dns,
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
        title = "DNS booster",
        description = "Coalesce requests, cache responses, resilient error handling.",
        leadingIconRes = R.drawable.ic_auto_start,
        checked = dnsCache,
        onCheckedChange = { next ->
            dnsCache = next
            scope.launch(Dispatchers.IO) { persistentState.enableDnsCache = next }
            logEvent("dns cache? $next", "User changed dns cache in tunnel setting to $next")
        },
    )
    SettingToggleRow(
        title = "Prevent DNS leaks",
        description = if (preventDnsLeaksLocked) {
            "Unavailable while an app is set as the DNS proxy without proxy exclusion."
        } else {
            "When enabled, Rethink captures all packets on port 53 and forwards it to a user-set DNS endpoint."
        },
        leadingIconRes = R.drawable.ic_prevent_dns_leaks,
        checked = preventDnsLeaks,
        enabled = !preventDnsLeaksLocked,
        onCheckedChange = { next ->
            preventDnsLeaks = next
            scope.launch(Dispatchers.IO) { persistentState.preventDnsLeaks = next }
            logEvent("prevent dns leaks? $next", "User changed prevent dns leaks setting to $next")
        },
    )
    val bypassDesc = remember(reloadVersion, splitDns) {
        if (splitDns) {
            blockFreeDnsLabel(BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.fromMode(persistentState.blockFreeDnsMode))
        } else {
            val defaultMode = if (isAtleastR()) {
                BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.AUTO
            } else {
                BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.FALLBACK
            }
            "Split DNS is disabled. ${blockFreeDnsLabel(defaultMode)}"
        }
    }
    SettingToggleRow(
        title = "Never proxy DNS",
        description = if (proxyDnsLocked) {
            "Unavailable while an app is set as the DNS proxy."
        } else {
            "Do not proxy DNS over Always-on WireGuard, SOCKS5, HTTP proxies."
        },
        leadingIconRes = R.drawable.ic_prevent_dns_proxy,
        checked = proxyDns,
        enabled = !proxyDnsLocked,
        onCheckedChange = { next ->
            proxyDns = next
            scope.launch(Dispatchers.IO) { persistentState.proxyDns = !next }
            logEvent("proxy dns? $next", "User changed never proxy dns setting to $next")
        },
    )
    SettingToggleRow(
        title = "Block DNS from Unknown source",
        description = "Block all DNS requests originating from unknown applications.",
        leadingIconRes = R.drawable.ic_unknown_app,
        checked = blockUnknownDns,
        onCheckedChange = { next ->
            blockUnknownDns = next
            scope.launch(Dispatchers.IO) { persistentState.blockDnsForUnknownApp = next }
            logEvent("block unknown dns? $next", "User changed block unknown dns setting to $next")
        },
    )
    SettingToggleRow(
        title = "Use System DNS for undelegated domains",
        description = "Use System DNS for undelegated domains like .lan, .internal, etc.",
        leadingIconRes = R.drawable.ic_undelegated_domain,
        checked = sysDnsUndelegated,
        onCheckedChange = { next ->
            sysDnsUndelegated = next
            scope.launch(Dispatchers.IO) { persistentState.useSystemDnsForUndelegatedDomains = next }
        },
    )
    SettingToggleRow(
        title = "Use System DNS on captive portals",
        description = "Use System DNS to resolve domains until captive portal sign-in is complete.",
        leadingIconRes = R.drawable.ic_captive_portal_setting,
        checked = sysDnsCaptive,
        onCheckedChange = { next ->
            sysDnsCaptive = next
            scope.launch(Dispatchers.IO) { persistentState.useSystemDnsOnCaptivePortal = next }
        },
    )
    SettingToggleRow(
        title = "Prompt on blocklist updates",
        description = "Check for blocklist updates once every three days.",
        leadingIconRes = R.drawable.ic_blocklist_update_check,
        checked = periodicCheck,
        onCheckedChange = { next ->
            periodicCheck = next
            scope.launch(Dispatchers.IO) {
                persistentState.periodicallyCheckBlocklistUpdate = next
                if (next) {
                    WorkScheduler(context, persistentState).scheduleBlocklistUpdateCheckJob()
                } else {
                    WorkManager.getInstance(context)
                        .cancelAllWorkByTag(WorkScheduler.BLOCKLIST_UPDATE_CHECK_JOB_TAG)
                }
            }
            logEvent("periodic blocklist check? $next", "User changed periodic blocklist check to $next")
        },
    )
    val recordSummary = remember(reloadVersion) {
        if (persistentState.dnsRecordTypesAutoMode) {
            "Auto (All types)"
        } else {
            "${persistentState.getAllowedDnsRecordTypes().size} selected"
        }
    }
    SettingNavRow(
        title = "Allowed DNS record types",
        description = recordSummary,
        leadingIconRes = R.drawable.ic_allow_dns_records,
        onClick = { navController?.navigate("settings/dns-record-types") },
    )
    SettingNavRow(
        title = "DNS for bypass",
        description = bypassDesc,
        leadingIconRes = R.drawable.ic_use_fallback_bypass,
        onClick = { navController?.navigate("settings/dns-bypass") },
    )
    SettingNavRow(
        title = "Block-free DNS",
        description = "Choose the DNS endpoint used for bypassed queries.",
        leadingIconRes = R.drawable.ic_use_fallback_bypass,
        onClick = { navController?.navigate("settings/block-free-dns") },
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
            "DNS",
            "Filters ad, tracker, and malware hostnames at the DNS layer while allowing direct app connections.",
        ),
        Triple(
            AppConfig.BraveMode.FIREWALL,
            "Firewall",
            "Enforces per-app, IP, and domain firewall rules without overriding system DNS resolution.",
        ),
        Triple(
            AppConfig.BraveMode.DNS_FIREWALL,
            "DNS + Firewall",
            "Full protection — filters DNS queries and enforces per-app and custom firewall rules.",
        ),
    )
    TvSheetDialog(
        title = "Protection mode",
        onDismiss = onDismiss,
        dismissLabel = stringResource(R.string.lbl_cancel),
    ) {
        options.forEach { (mode, title, desc) ->
            OptionPickerRow(
                title = title,
                description = desc,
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
        Triple(5, "5 minutes", "Quick snooze for testing a single app or sign-in flow."),
        Triple(15, "15 minutes (default)", "Standard temporary pause before protection automatically resumes."),
        Triple(30, "30 minutes", "Extended pause for troubleshooting local network or streaming issues."),
        Triple(60, "60 minutes", "One-hour snooze; protection resumes automatically when the timer ends."),
    )
    TvSheetDialog(
        title = "Pause duration",
        onDismiss = onDismiss,
        dismissLabel = stringResource(R.string.lbl_cancel),
    ) {
        options.forEach { (minutes, title, desc) ->
            OptionPickerRow(
                title = title,
                description = desc,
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
        title = "Log level",
        onDismiss = onDismiss,
        dismissLabel = stringResource(R.string.lbl_cancel),
    ) {
        levelLabelRes.forEachIndexed { level, labelRes ->
            OptionPickerRow(
                title = stringResource(labelRes),
                description = logLevelDescription(level),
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
                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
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

@OptIn(ExperimentalTvMaterial3Api::class)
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
        Row(
            horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TvButton(
                text = stringResource(R.string.settings_rinr_exempt_btn),
                onClick = onExemptAndEnable,
            )
            TvButton(
                text = stringResource(R.string.app_info_rethink_warning_proceed),
                onClick = onEnableAnyway,
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurface,
            )
            TvButton(
                text = stringResource(R.string.lbl_cancel),
                onClick = onCancel,
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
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

@OptIn(ExperimentalTvMaterial3Api::class)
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

        Row(
            horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
            verticalAlignment = Alignment.CenterVertically,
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
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                )
            }
            TvButton(
                text = stringResource(R.string.lockdown_check_cancel),
                onClick = onCancel,
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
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
    val isHybridDial = dialStrategy == AntiCensorshipActivity.DialStrategies.TCP_PROXY.mode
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
                if (!proxiesRemoved) {
                    appConfig.removeAllProxies()
                    proxiesRemoved = true
                }
            }
            LockdownCheckType.HTTP_PROXY -> {
                if (!proxiesRemoved) {
                    val pt = AppConfig.ProxyType.valueOf(appConfig.getProxyType())
                    val pp = AppConfig.ProxyProvider.valueOf(appConfig.getProxyProvider())
                    appConfig.removeProxy(pt, pp)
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

internal fun protectionModeSummary(mode: AppConfig.BraveMode): String = when (mode) {
    AppConfig.BraveMode.DNS -> "DNS — Filters hostnames without blocking per-app connections"
    AppConfig.BraveMode.FIREWALL -> "Firewall — Enforces per-app and custom connection rules"
    AppConfig.BraveMode.DNS_FIREWALL -> "DNS + Firewall — Full DNS and per-app connection filtering"
}

internal fun pauseDurationSummary(minutes: Int): String =
    "$minutes minutes · Used when pausing protection from Home"

internal fun logLevelDescription(level: Int): String = when (level) {
    0 -> "Captures packet-level trace output; high volume, use only during active debugging."
    1 -> "Detailed engine and UI lifecycle events for diagnosing subtle connection issues."
    2 -> "Recommended when reproducing an issue or preparing a bug report."
    3 -> "Standard operational milestones without noisy per-request traces."
    4 -> "Logs recoverable anomalies, timeouts, and degraded network states."
    5 -> "Logs only tunnel, DNS, proxy, and database errors."
    6 -> "Logs fatal failures and full stacktraces only."
    7 -> "Disables diagnostic logging completely."
    else -> "Standard operational diagnostics."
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
    return "${context.getString(labelRes)} · ${logLevelDescription(level)}"
}
