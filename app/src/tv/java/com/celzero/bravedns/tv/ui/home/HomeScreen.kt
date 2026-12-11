/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Shield
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.net.doh.Transaction
import com.celzero.bravedns.data.DataUsageSummary
import com.celzero.bravedns.database.ActivityBucketRow
import com.celzero.bravedns.database.ConnectionTracker
import com.celzero.bravedns.database.ConnectionTrackerDAO
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.DnsLog
import com.celzero.bravedns.database.DnsLogDAO
import com.celzero.bravedns.database.DnsLogRepository
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.BraveVPNService
import com.celzero.bravedns.service.PauseTimer
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.tv.ui.common.AnimatedProtectionState
import com.celzero.bravedns.tv.ui.common.ActivitySlot
import com.celzero.bravedns.tv.ui.common.PillSeverity
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvButton
import com.celzero.bravedns.tv.ui.common.TvEventRow
import com.celzero.bravedns.tv.ui.common.TvQuickActionCard
import com.celzero.bravedns.tv.ui.common.TvSectionHeader
import com.celzero.bravedns.tv.ui.common.TvStatusModule
import com.celzero.bravedns.tv.ui.common.rememberTvVpnStarter
import com.celzero.bravedns.tv.ui.common.TvStatusPill
import com.celzero.bravedns.tv.ui.common.TvWaveLegend
import com.celzero.bravedns.tv.ui.common.TvActivityWave
import com.celzero.bravedns.tv.ui.common.WelcomeBanner
import com.celzero.bravedns.tv.ui.common.rememberAsImmutableState
import com.celzero.bravedns.tv.ui.common.rememberOnboardingState
import com.celzero.bravedns.tv.ui.nav.TvDestination
import com.celzero.bravedns.tv.ui.nav.TvPaidRoutes
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvGradients
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSizes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.tv.ui.theme.tvStaggeredEntrance
import com.celzero.bravedns.util.SnackbarHelper.capitalizeWords
import com.celzero.bravedns.util.Utilities
import org.koin.compose.koinInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.concurrent.TimeUnit

private const val HOUR_MILLIS = 60L * 60L * 1000L
private const val DAY_MILLIS = 24L * HOUR_MILLIS
private const val REFRESH_INTERVAL_MILLIS = 60_000L
private const val FOCUS_REQUEST_ATTEMPTS = 20
private const val FOCUS_REQUEST_RETRY_MS = 50L

/**
 * Fixed 30-minute look-back window for the network-activity panel.
 * [segments] is the number of wave buckets the window is sliced
 * into; the bucket size is [windowMs] / [segments].
 */
internal enum class TimeRange(
    val label: String,
    @androidx.annotation.StringRes val labelRes: Int,
    val windowMs: Long,
    val segments: Int,
) {
    M30("30 minutes", R.string.tv_home_range_30m, 30L * 60L * 1000L, 10),
}

/**
 * Protection status of the tunnel, computed from real engine state —
 * never hard-coded. Drives the hero pill and the headline tint.
 */
internal enum class ProtectionState(
    @androidx.annotation.StringRes val labelRes: Int,
    val severity: PillSeverity,
) {
    OFF(R.string.tv_home_state_off, PillSeverity.NEUTRAL),
    PAUSED(R.string.lbl_paused, PillSeverity.WARNING),
    PARTIAL(R.string.tv_home_state_partial, PillSeverity.WARNING),
    ATTENTION(R.string.tv_home_state_attention, PillSeverity.WARNING),
    PROTECTED(R.string.tv_home_state_protected, PillSeverity.SUCCESS),
}

/**
 * One merged recent event (connection log row or DNS log row)
 * rendered by [TvEventRow] in the Recent Activity section.
 */
private data class HomeEvent(
    val timestamp: Long,
    val kind: String,
    val primary: String,
    val secondary: String?,
    val kindColor: Color,
    val kindIcon: ImageVector,
)

/**
 * Home destination — the expressive dashboard.
 *
 * Layout, top to bottom:
 *
 *  * **Header** — time-aware greeting plus the large headline
 *    ("Your device is protected") whose key word carries the
 *    success/neutral tint.
 *  * **Protection hero** — the layered asymmetric panel: tonal base,
 *    indigo bloom, teal counterweight, then the animated status pill,
 *    the state line, the state-colored start/stop CTA, and three
 *    status modules (DNS / Firewall / Proxy, with WireGuard names
 *    folded into the Proxy detail) fed by the same upstream
 *    observables the rest of the app uses.
 *  * **Quick actions** — action cards that mutate protection state
 *    (Pause/Resume, extensible to further actions).
 *  * **Shortcuts** — four navigation cards into the control
 *    surfaces (DNS, Firewall, Proxy, Apps).
 *  * **Network activity** — the visual centerpiece: a focusable
 *    panel with the selected-window stat line over a three-wave
 *    flowing composition (Total / Allowed / Blocked) merged from the
 *    connection and DNS log tables, refreshed once a minute; a
 *    compact pill cycles the look-back window and OK opens Logs.
 *  * **Recent activity** — the latest merged events; deliberately
 *    secondary (non-focusable rows).
 *
 * Wiring notes:
 *
 *  * `VpnController.connectionStatus` carries an enum, not a mutable
 *    upstream model — `observeAsState` semantics are safe. We use the
 *    project-local [rememberAsImmutableState] for the model-bearing
 *    LiveData (upstream mutates those objects in place).
 *  * The toggle reuses [VpnController.start] / [VpnController.stop]
 *    verbatim so the engine sees identical lifecycle signals
 *    regardless of whether the phone or TV UI initiated the change.
 *  * All DAO/repository reads happen inside the refresh coroutine
 *    (`LaunchedEffect` + `runCatching`), never on the composition
 *    thread; a failure leaves the previous data on screen.
 *  * `VpnController.hasTunnel()` replaces the deprecated `isOn()`.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun HomeScreen(navController: NavController? = null) {
    val context = LocalContext.current
    val persistentState: PersistentState = koinInject()
    val appConfig: AppConfig = koinInject()
    val connTrackRepo: ConnectionTrackerRepository = koinInject()
    val connTrackDao: ConnectionTrackerDAO = koinInject()
    val dnsLogRepo: DnsLogRepository = koinInject()
    val dnsLogDao: DnsLogDAO = koinInject()

    val connectionStatus by rememberAsImmutableState(
        liveData = VpnController.connectionStatus,
        initial = null,
    ) { it }
    val isOn = remember(connectionStatus) { VpnController.hasTunnel() }
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val pauseObserver = remember {
        VpnController.getPauseCountDownObserver() ?: PauseTimer.getPauseCountDownObserver()
    }
    val pauseRemainingMs by rememberAsImmutableState(
        liveData = pauseObserver,
        initial = 0L,
    ) { it ?: 0L }
    val isPaused = remember(connectionStatus, isOn, pauseRemainingMs, resumeTick) {
        isOn && (
            connectionStatus == BraveVPNService.State.PAUSED ||
                (VpnController.isAppPaused() && pauseRemainingMs > 0L)
            )
    }

    val modeOrdinal by rememberAsImmutableState(
        liveData = appConfig.getBraveModeObservable(),
        initial = persistentState.braveMode,
    ) { it ?: persistentState.braveMode }
    val mode = remember(modeOrdinal) { AppConfig.BraveMode.getMode(modeOrdinal) }

    val connectedDns by rememberAsImmutableState(
        liveData = appConfig.getConnectedDnsObservable(),
        initial = persistentState.connectedDnsName.substringBefore(","),
    ) { (it ?: persistentState.connectedDnsName).substringBefore(",") }

    // DNS status poll: same transport-id rule as the phone hero
    // (System / Plus / Preferred), plus the RDNS blocklist count.
    var dnsStatusId by remember { mutableStateOf<Int?>(null) }
    var dnsP50 by remember { mutableStateOf<Long?>(null) }
    var dnsBlocklistCount by remember { mutableStateOf(0) }
    LaunchedEffect(lifecycleOwner, isOn, connectedDns, modeOrdinal) {
        if (!isOn) {
            dnsStatusId = null
            dnsP50 = null
            return@LaunchedEffect
        }
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val id = when {
                    appConfig.isSystemDns() -> com.celzero.firestack.backend.Backend.System
                    appConfig.isSmartDnsEnabled() -> com.celzero.firestack.backend.Backend.Plus
                    else -> com.celzero.firestack.backend.Backend.Preferred
                }
                val status = withContext(Dispatchers.IO) {
                    runCatching { VpnController.getDnsStatus(id) }.getOrNull()
                }
                val p50 = withContext(Dispatchers.IO) {
                    runCatching { VpnController.p50(id) }.getOrDefault(-1L)
                }
                if (p50 >= 0) dnsP50 = p50
                dnsStatusId = status
                delay(5_000)
            }
        }
    }
    LaunchedEffect(connectedDns) {
        if (appConfig.isRethinkDnsConnected()) {
            dnsBlocklistCount = withContext(Dispatchers.IO) {
                runCatching { appConfig.getRemoteRethinkEndpoint()?.blocklistCount ?: 0 }.getOrDefault(0)
            }
        } else {
            dnsBlocklistCount = 0
        }
    }

    // Project the proxy LiveData to just the endpoint name so a
    // mutate-in-place upstream emission still recomposes when the
    // name the user sees actually changes.
    val connectedProxyName by rememberAsImmutableState(
        liveData = appConfig.connectedProxy,
        initial = null as String?,
    ) { endpoint -> endpoint?.proxyName }

    val backStackEntry = navController?.currentBackStackEntryAsState()?.value
    val rpnSupported = remember { TvPaidRoutes.isInstalled && !Utilities.isFdroidFlavour() }
    var proxySnapshot by remember { mutableStateOf(ProxyRuntimeSnapshot()) }

    LaunchedEffect(lifecycleOwner, isOn, isPaused, backStackEntry, connectedProxyName, resumeTick) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                proxySnapshot = withContext(Dispatchers.IO) {
                    runCatching {
                        val wgActive = if (appConfig.isWireGuardEnabled()) {
                            WireguardManager.getActiveConfigs().map { cfg ->
                                cfg.getName().ifBlank {
                                    context.getString(R.string.tv_wg_fallback_name_fmt, cfg.getId())
                                }
                            }
                        } else {
                            emptyList()
                        }
                        val rpnActive = rpnSupported && RpnProxyManager.isRpnActive()
                        val rpnSub = rpnSupported && RpnProxyManager.hasValidSubscription()
                        val rpnLocations = if (rpnActive) {
                            runCatching {
                                RpnProxyManager.getSelectedCCs()
                                    .map { it.city.capitalizeWords().ifBlank { it.cc.uppercase() } }
                                    .filter { it.isNotBlank() }
                            }.getOrDefault(emptyList())
                        } else {
                            emptyList()
                        }
                        ProxyRuntimeSnapshot(
                            rpnActive = rpnActive,
                            rpnSubscribed = rpnSub,
                            rpnLocations = rpnLocations,
                            wgNames = wgActive,
                            socks5Active = appConfig.isCustomSocks5Enabled(),
                            httpActive = appConfig.isCustomHttpProxyEnabled(),
                            orbotActive = appConfig.isOrbotProxyEnabled(),
                        )
                    }.getOrDefault(ProxyRuntimeSnapshot())
                }
                if (isOn) delay(5_000)
            } while (isOn)
        }
    }

    // Live dashboard data; null means "first load still running".
    var usage by remember { mutableStateOf<DataUsageSummary?>(null) }
    var blockedCount by remember { mutableStateOf<Long?>(null) }
    var slots by remember { mutableStateOf<List<ActivitySlot>?>(null) }
    var events by remember { mutableStateOf<List<HomeEvent>?>(null) }
    val timeRange = TimeRange.M30

    val startVpn = rememberTvVpnStarter()

    val onboarding = rememberOnboardingState()
    // Mark the welcome banner seen as soon as the user actually
    // starts protection — they've clearly figured out how the app
    // works. Leaving the banner up after that just clutters Home
    // and pushes the hero further off-screen.
    LaunchedEffect(isOn) {
        if (isOn && onboarding.shouldShow) onboarding.markSeen()
    }

    // Execute all Room DAO/Repository dashboard queries off the main thread
    // in a single IO snapshot so frames never drop during periodic refreshes.
    LaunchedEffect(lifecycleOwner, timeRange) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val now = System.currentTimeMillis()
                val (loadedUsage, loadedSlots, loadedEvents) = withContext(Dispatchers.IO) {
                    val u = runCatching {
                        connTrackDao.getTotalUsages(
                            now - timeRange.windowMs,
                            ConnectionTracker.ConnType.METERED.value,
                        )
                    }.getOrNull()
                    val s = runCatching {
                        loadActivitySlots(
                            connTrackRepo,
                            dnsLogRepo,
                            now,
                            timeRange.windowMs,
                            timeRange.segments,
                        )
                    }.getOrNull()
                    val ev = runCatching {
                        loadRecentEvents(context, connTrackDao, dnsLogDao, now)
                    }.getOrNull()
                    Triple(u, s, ev)
                }
                usage = loadedUsage
                slots = loadedSlots
                blockedCount = loadedSlots?.sumOf { it.blocked }
                events = loadedEvents
                delay(REFRESH_INTERVAL_MILLIS)
            }
        }
    }

    val dnsActive = isOn && !isPaused && mode.isDnsActive()
    val firewallActive = isOn && !isPaused && mode.isFirewallActive()
    val proxyStatus = remember(isOn, isPaused, proxySnapshot, connectedProxyName) {
        resolveHomeProxyStatus(
            isOn = isOn,
            isPaused = isPaused,
            snapshot = proxySnapshot,
            legacyProxyName = connectedProxyName,
        )
    }
    val protectionState = when {
        !isOn -> ProtectionState.OFF
        isPaused -> ProtectionState.PAUSED
        connectedDns.isBlank() -> ProtectionState.ATTENTION
        dnsActive && firewallActive -> ProtectionState.PROTECTED
        else -> ProtectionState.PARTIAL
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = TvSpacing.ScreenHorizontal, vertical = TvSpacing.ScreenVertical)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(TvSpacing.SectionGap),
    ) {
        // Custom expressive header (Home opts out of the shared
        // scaffold title — the headline IS the page title).
        Text(
            text = greeting(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.titleMedium,
        )
        AnimatedContent(
            targetState = protectionState,
            transitionSpec = { fadeIn(TvMotion.quick()) togetherWith fadeOut(TvMotion.quick()) },
            label = "homeHeadline",
        ) { state ->
            Text(text = headline(state), style = MaterialTheme.typography.displaySmall)
        }

        WelcomeBanner(onboarding)
        Box(modifier = Modifier.tvStaggeredEntrance(0)) {
            ProtectionHero(
                isOn = isOn,
                isPaused = isPaused,
                pauseRemainingMs = pauseRemainingMs,
                protectionState = protectionState,
                mode = mode,
                connectedDns = connectedDns,
                dnsActive = dnsActive,
                dnsStatusId = dnsStatusId,
                dnsP50 = dnsP50,
                blocklistCount = dnsBlocklistCount,
                firewallActive = firewallActive,
                proxyStatus = proxyStatus,
                onToggle = {
                    if (isOn) {
                        VpnController.stop(reason = "tv-home", context = context, userInitiated = true)
                    } else {
                        startVpn()
                    }
                },
                onPauseDirect = {
                    val minutes = persistentState.pauseDurationMinutes.coerceIn(1, 240)
                    VpnController.pauseApp()
                    PauseTimer.start(TimeUnit.MINUTES.toMillis(minutes.toLong()))
                },
                onAdjustPauseMs = { deltaMs ->
                    if (deltaMs > 0L) {
                        PauseTimer.addDuration(deltaMs)
                    } else if (pauseRemainingMs > PauseTimer.PAUSE_VPN_EXTRA_MILLIS) {
                        PauseTimer.subtractDuration(-deltaMs)
                    }
                },
                onResume = {
                    PauseTimer.stop()
                    VpnController.resumeApp()
                },
            )
        }

        Box(modifier = Modifier.tvStaggeredEntrance(1)) {
            ShortcutsSection(
                onNavigate = { dest ->
                    navController?.navigate(dest.route) {
                        popUpTo(TvDestination.Home.route) {
                            inclusive = false
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
            )
        }

        Box(modifier = Modifier.tvStaggeredEntrance(2)) {
            NetworkActivitySection(
                usage = usage,
                blockedCount = blockedCount,
                slots = slots,
                timeRange = timeRange,
                onOpenLogs = { navController?.navigate(TvDestination.Logs.route) },
            )
        }

        Column(
            modifier = Modifier.tvStaggeredEntrance(3),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.SectionGap),
        ) {
            RecentActivitySection(
                events = events,
                onViewAll = { navController?.navigate(TvDestination.Logs.route) },
            )
        }
    }
}

internal data class ProxyRuntimeSnapshot(
    val rpnActive: Boolean = false,
    val rpnSubscribed: Boolean = false,
    val rpnLocations: List<String> = emptyList(),
    val wgNames: List<String> = emptyList(),
    val socks5Active: Boolean = false,
    val httpActive: Boolean = false,
    val orbotActive: Boolean = false,
)

internal data class HomeProxyStatus(
    val value: String,
    val detail: String?,
    val dotColor: Color,
    @androidx.annotation.StringRes val valueRes: Int = R.string.tv_state_standby,
)

internal fun resolveHomeProxyStatus(
    isOn: Boolean,
    isPaused: Boolean,
    snapshot: ProxyRuntimeSnapshot,
    legacyProxyName: String? = null,
): HomeProxyStatus {
    val activeLabels = buildList {
        if (snapshot.rpnActive) {
            if (snapshot.rpnLocations.isNotEmpty()) {
                val shown = snapshot.rpnLocations.take(2).joinToString(", ")
                val extra = if (snapshot.rpnLocations.size > 2) {
                    " +${snapshot.rpnLocations.size - 2}"
                } else {
                    ""
                }
                add("RPN ($shown$extra)")
            } else {
                add("RPN")
            }
        }
        if (snapshot.wgNames.isNotEmpty()) {
            add(snapshot.wgNames.joinToString(", "))
        }
        if (snapshot.socks5Active) add("SOCKS5")
        if (snapshot.httpActive) add("HTTP")
        if (snapshot.orbotActive) add("Orbot")
        if (isEmpty() && !legacyProxyName.isNullOrBlank()) {
            add(legacyProxyName)
        }
    }

    if (!isOn) {
        return HomeProxyStatus(
            value = "Standby",
            detail = null,
            dotColor = TvColors.DisabledContent,
            valueRes = R.string.tv_state_standby,
        )
    }
    if (isPaused) {
        val hasLabels = activeLabels.isNotEmpty()
        return HomeProxyStatus(
            value = if (hasLabels) "Paused" else "Standby",
            detail = activeLabels.joinToString(" · ").ifBlank { null },
            dotColor = if (hasLabels) TvColors.Warning else TvColors.DisabledContent,
            valueRes = if (hasLabels) R.string.lbl_paused else R.string.tv_state_standby,
        )
    }
    if (activeLabels.isNotEmpty()) {
        val primaryTunnel = snapshot.rpnActive || snapshot.wgNames.isNotEmpty()
        return HomeProxyStatus(
            value = "Connected",
            detail = activeLabels.joinToString(" · "),
            dotColor = if (primaryTunnel) TvColors.Success else TvColors.Info,
            valueRes = R.string.dns_connected_no_count,
        )
    }
    if (snapshot.rpnSubscribed) {
        return HomeProxyStatus(
            value = "Stopped",
            detail = "RPN",
            dotColor = TvColors.DisabledContent,
            valueRes = R.string.lbl_stopped,
        )
    }
    return HomeProxyStatus(
        value = "Standby",
        detail = null,
        dotColor = TvColors.DisabledContent,
        valueRes = R.string.tv_state_standby,
    )
}

/**
 * The dashboard's expressive hero: the asymmetric [TvShapes.Hero]
 * panel layered with the indigo/teal gradient washes, carrying the
 * animated status pill, the state line, mode/DNS context, the
 * state-colored start/stop CTA, and the three status modules.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun ProtectionHero(
    isOn: Boolean,
    isPaused: Boolean,
    pauseRemainingMs: Long,
    protectionState: ProtectionState,
    mode: AppConfig.BraveMode,
    connectedDns: String,
    dnsActive: Boolean,
    dnsStatusId: Int?,
    dnsP50: Long?,
    blocklistCount: Int,
    firewallActive: Boolean,
    proxyStatus: HomeProxyStatus,
    onToggle: () -> Unit,
    onPauseDirect: () -> Unit,
    onAdjustPauseMs: (Long) -> Unit,
    onResume: () -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    var initialFocusDone by rememberSaveable { mutableStateOf(false) }
    // First request throws mid-transition; retry until it lands.
    LaunchedEffect(Unit) {
        if (initialFocusDone) return@LaunchedEffect
        repeat(FOCUS_REQUEST_ATTEMPTS) {
            if (runCatching { focusRequester.requestFocus() }.isSuccess) {
                initialFocusDone = true
                return@LaunchedEffect
            }
            delay(FOCUS_REQUEST_RETRY_MS)
        }
        initialFocusDone = true
    }
    Surface(
        shape = TvShapes.Hero,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Hero),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            // Layered gradient washes, clipped to the hero shape:
            // the indigo bloom from the top-right, the teal
            // counterweight from the bottom-left.
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(brush = TvGradients.hero(), shape = TvShapes.Hero),
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(brush = TvGradients.heroAccent(), shape = TvShapes.Hero),
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(brush = TvGradients.tealAccent(), shape = TvShapes.Hero),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = TvSpacing.SectionGap, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(TvSpacing.SectionGap),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        AnimatedProtectionState(targetState = protectionState.name) { stateName ->
                            val state = ProtectionState.valueOf(stateName)
                            TvStatusPill(
                                text = stringResource(state.labelRes).uppercase(),
                                active = state != ProtectionState.OFF,
                                severity = state.severity,
                            )
                        }
                        Spacer(Modifier.height(TvSpacing.GroupGap))
                        Text(
                            text = when {
                                isPaused -> stringResource(
                                    R.string.tv_home_protection_paused_fmt,
                                    formatPauseCountdown(pauseRemainingMs),
                                )
                                isOn -> stringResource(R.string.tv_home_protection_on)
                                else -> stringResource(R.string.tv_home_protection_off)
                            },
                            style = MaterialTheme.typography.displaySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(TvSpacing.HeaderGap))
                        val modeText = stringResource(R.string.tv_home_mode_suffix_fmt, mode.label())
                        val dnsSuffix = if (connectedDns.isNotEmpty()) {
                            stringResource(R.string.tv_home_dns_suffix_fmt, connectedDns)
                        } else {
                            null
                        }
                        Text(
                            text = buildString {
                                append(modeText)
                                if (dnsSuffix != null) append(" · ").append(dnsSuffix)
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // Right rail of semantic status modules.
                    Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.width(244.dp),
                    ) {
                        // DNS status word mirrors the phone hero:
                        // starting / connected / no internet / dns error / failing.
                        TvStatusModule(
                            label = stringResource(R.string.dns_mode_info_title),
                            value = if (dnsActive) {
                                stringResource(UIUtils.getDnsStatusStringRes(dnsStatusId))
                                    .replaceFirstChar(Char::titlecaseChar)
                            } else {
                                stringResource(R.string.lbl_off)
                            },
                            dotColor = when {
                                !dnsActive -> TvColors.DisabledContent
                                dnsStatusId == null -> TvColors.Error
                                Transaction.Status.fromId(dnsStatusId) in setOf(
                                    Transaction.Status.COMPLETE,
                                    Transaction.Status.START,
                                ) -> TvColors.Success
                                else -> TvColors.Error
                            },
                            detail = buildString {
                                append(connectedDns)
                                if (blocklistCount > 0) {
                                    append(" · ")
                                    append(stringResource(R.string.blocklist_count_home_screen, blocklistCount.toString()))
                                }
                                if (dnsP50 != null && dnsP50 > 0) {
                                    append(" · ")
                                    append(UIUtils.formatLatency(dnsP50))
                                }
                            },
                        )
                        TvStatusModule(
                            label = stringResource(R.string.firewall_mode_info_title),
                            value = stringResource(
                                if (firewallActive) R.string.lbl_active else R.string.lbl_off,
                            ),
                            dotColor = if (firewallActive) TvColors.Success else TvColors.DisabledContent,
                        )
                        TvStatusModule(
                            label = stringResource(R.string.settings_proxy_header),
                            value = stringResource(proxyStatus.valueRes),
                            dotColor = proxyStatus.dotColor,
                            detail = proxyStatus.detail,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TvButton(
                        text = stringResource(
                            if (isOn) R.string.tv_home_stop_protection else R.string.tv_home_start_protection,
                        ),
                        leadingIcon = if (isOn) Icons.Filled.PowerSettingsNew else Icons.Filled.Shield,
                        onClick = onToggle,
                        containerColor = if (isOn) TvColors.SurfaceContainerHighest else TvColors.Primary,
                        contentColor = if (isOn) TvColors.OnSurface else TvColors.OnPrimary,
                        focusedContainerColor = if (isOn) TvColors.Error else TvColors.PrimaryBright,
                        focusedContentColor = if (isOn) TvColors.OnError else TvColors.OnPrimaryBright,
                        textStyle = MaterialTheme.typography.titleMedium
                            .copy(fontWeight = FontWeight.Bold),
                        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 0.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .focusRequester(focusRequester),
                    )
                    if (isOn) {
                        TvButton(
                            text = if (isPaused) {
                                stringResource(R.string.notif_dialog_pause_dialog_positive)
                            } else {
                                stringResource(R.string.notification_action_pause_vpn)
                                    .lowercase()
                                    .replaceFirstChar(Char::titlecaseChar)
                            },
                            leadingIcon = if (isPaused) {
                                Icons.Filled.PlayCircleOutline
                            } else {
                                Icons.Filled.Pause
                            },
                            onClick = if (isPaused) onResume else onPauseDirect,
                            containerColor = if (isPaused) {
                                TvColors.WarningContainer
                            } else {
                                TvColors.SurfaceContainer
                            },
                            contentColor = if (isPaused) {
                                TvColors.OnWarningContainer
                            } else {
                                TvColors.OnSurfaceVariant
                            },
                            focusedContainerColor = if (isPaused) {
                                TvColors.Warning
                            } else {
                                TvColors.SurfaceFocused
                            },
                            focusedContentColor = if (isPaused) {
                                TvColors.OnWarning
                            } else {
                                TvColors.OnSurface
                            },
                            textStyle = MaterialTheme.typography.labelLarge
                                .copy(fontWeight = FontWeight.SemiBold),
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 0.dp),
                            modifier = Modifier.height(48.dp),
                        )
                        if (isPaused) {
                            Row(
                                modifier = Modifier
                                    .height(48.dp)
                                    .background(TvColors.SurfaceContainerLow, TvShapes.Medium)
                                    .border(1.dp, TvColors.BorderVariant, TvShapes.Medium)
                                    .padding(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                PauseAdjustPill(
                                    label = stringResource(R.string.tv_home_pause_minus_1m),
                                    enabled = pauseRemainingMs > PauseTimer.PAUSE_VPN_EXTRA_MILLIS,
                                    onClick = { onAdjustPauseMs(-PauseTimer.PAUSE_VPN_EXTRA_MILLIS) },
                                )
                                PauseAdjustPill(
                                    label = stringResource(R.string.tv_home_pause_plus_1m),
                                    enabled = true,
                                    onClick = { onAdjustPauseMs(PauseTimer.PAUSE_VPN_EXTRA_MILLIS) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun PauseAdjustPill(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = TvSurfaceStyles.rowColors(
            container = TvColors.SurfaceContainer,
            content = TvColors.OnSurface,
        ),
        border = TvSurfaceStyles.interactiveBorder(
            shape = TvShapes.Small,
            restingColor = TvColors.BorderVariant,
        ),
        modifier = modifier
            .height(40.dp)
            .widthIn(min = 56.dp),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxHeight()
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/**
 * The visual centerpiece: a single-focusable [TvShapes.Panel] carrying the
 * 30-minute stat line, the three-wave flowing activity composition, its
 * legend, and window-relative time labels. OK on the panel opens Logs.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun NetworkActivitySection(
    usage: DataUsageSummary?,
    blockedCount: Long?,
    slots: List<ActivitySlot>?,
    timeRange: TimeRange,
    onOpenLogs: () -> Unit,
) {
    Surface(
        onClick = onOpenLogs,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Panel),
        colors = TvSurfaceStyles.interactiveColors(
            container = TvColors.SurfaceContainer,
            content = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Panel),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(TvSpacing.SectionGap),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.GroupGap),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.tv_home_network_activity),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .background(TvColors.SurfaceContainerHigh, TvShapes.Pill)
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = stringResource(
                            R.string.tv_home_last_range_fmt,
                            stringResource(timeRange.labelRes),
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            Text(
                text = activityStatLine(usage, blockedCount),
                style = MaterialTheme.typography.bodyLarge,
            )
            when {
                slots == null -> {
                    // First load: a quiet placeholder keeps the layout
                    // stable instead of popping the waves in.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(TvSizes.ActivityWaveCompositionHeight)
                            .clip(TvShapes.Panel)
                            .background(TvColors.SurfaceContainerHighest),
                    )
                }
                else -> {
                    // Low-amplitude baseline waves render even when
                    // every bucket is empty — the timeline stays calm,
                    // never a blank panel.
                    TvActivityWave(slots = slots, modifier = Modifier.fillMaxWidth())
                }
            }
            TvWaveLegend()
            Text(
                text = timeLabels(timeRange).joinToString(" · "),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/**
 * The panel's compact headline numbers for the selected window:
 * colored received/sent/blocked values in a single line. Bytes come
 * from the connection-log since-timestamp sums; the blocked count is
 * the merged DNS + connection slot totals (the wave's own data), so
 * headline and waves can never disagree. Null blocked (still loading)
 * renders as "—".
 */
@Composable
private fun activityStatLine(usage: DataUsageSummary?, blocked: Long?): androidx.compose.ui.text.AnnotatedString {
    val context = LocalContext.current
    val receivedSep = stringResource(R.string.tv_home_stat_received_sep)
    val sentSep = stringResource(R.string.tv_home_stat_sent_sep)
    val blockedSuffix = stringResource(R.string.tv_home_stat_blocked_suffix)
    return buildAnnotatedString {
        withStyle(SpanStyle(color = TvColors.TrafficReceived)) {
            append(formatBytes(context, usage?.totalDownload))
        }
        append(receivedSep)
        withStyle(SpanStyle(color = TvColors.TrafficSent)) {
            append(formatBytes(context, usage?.totalUpload))
        }
        append(sentSep)
        withStyle(SpanStyle(color = TvColors.TrafficBlocked)) {
            append(blocked?.let(::formatCount) ?: "—")
        }
        append(blockedSuffix)
    }
}

/**
 * Window-relative time labels, evenly spread across the selected
 * range ("30 min ago · 20 min · 10 min · Now"). Purely decorative —
 * no axis, no ticks.
 */
@Composable
private fun timeLabels(range: TimeRange): List<String> {
    val context = LocalContext.current
    val totalMinutes = range.windowMs / 60_000L
    val step = totalMinutes / 3
    fun fmt(minutes: Long): String = when {
        minutes >= 60L && minutes % 60L == 0L -> context.getString(R.string.tv_time_hours_short_fmt, minutes / 60L)
        minutes >= 60L -> context.getString(R.string.tv_time_hours_mins_short_fmt, minutes / 60L, minutes % 60L)
        else -> context.getString(R.string.tv_time_mins_short_fmt, minutes)
    }
    return listOf(
        context.getString(R.string.tv_time_ago_fmt, fmt(totalMinutes)),
        fmt(totalMinutes - step),
        fmt(totalMinutes - 2 * step),
        stringResource(R.string.tv_time_now),
    )
}

/** mm:ss countdown for the Resume pill in ProtectionHero, matching PauseVpnScreen. */
private fun formatPauseCountdown(remainingMs: Long): String {
    val minutes = TimeUnit.MILLISECONDS.toMinutes(remainingMs)
    val seconds = TimeUnit.MILLISECONDS.toSeconds(remainingMs) % 60
    return String.format("%02d:%02d", minutes, seconds)
}

/**
 * Four shortcut cards into the control surfaces. Unified icon container
 * across all four modules so visual weight stays balanced.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun ShortcutsSection(onNavigate: (TvDestination) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(TvSpacing.HeaderGap)) {
        TvSectionHeader(text = stringResource(R.string.tv_home_shortcuts))
        Row(
            horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
            modifier = Modifier.fillMaxWidth(),
        ) {
            TvQuickActionCard(
                icon = painterResource(R.drawable.tv_rail_dns),
                title = stringResource(R.string.dns_mode_info_title),
                accent = TvColors.OnSecondaryContainer,
                accentContainer = TvColors.SecondaryContainer,
                onClick = { onNavigate(TvDestination.Dns) },
                modifier = Modifier.weight(1f),
            )
            TvQuickActionCard(
                icon = painterResource(R.drawable.tv_rail_firewall),
                title = stringResource(R.string.firewall_mode_info_title),
                accent = TvColors.OnTertiaryContainer,
                accentContainer = TvColors.TertiaryContainer,
                onClick = { onNavigate(TvDestination.Firewall) },
                modifier = Modifier.weight(1f),
            )
            TvQuickActionCard(
                icon = painterResource(R.drawable.tv_rail_proxy),
                title = stringResource(R.string.settings_proxy_header),
                accent = TvColors.OnPrimaryContainer,
                accentContainer = TvColors.PrimaryContainer,
                onClick = { onNavigate(TvDestination.Proxy) },
                modifier = Modifier.weight(1f),
            )
            TvQuickActionCard(
                icon = Icons.Filled.Apps,
                title = stringResource(R.string.apps_info_title),
                accent = TvColors.OnSuccessContainer,
                accentContainer = TvColors.SuccessContainer,
                onClick = { onNavigate(TvDestination.Apps) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * The latest merged events; intentionally display-only so the section
 * stays secondary — Logs is where rows become interactive.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RecentActivitySection(
    events: List<HomeEvent>?,
    onViewAll: () -> Unit,
) {
    TvSectionHeader(text = stringResource(R.string.tv_home_recent_activity)) {
        Surface(
            onClick = onViewAll,
            shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Pill),
            colors = TvSurfaceStyles.rowColors(
                container = TvColors.SurfaceContainer,
                content = MaterialTheme.colorScheme.primary,
            ),
            border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Pill),
        ) {
            Text(
                text = stringResource(R.string.recent_routed_view_logs),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
    Surface(
        shape = TvShapes.Panel,
        colors = SurfaceDefaults.colors(
            containerColor = TvColors.SurfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = TvSurfaceStyles.cardBorder(TvShapes.Panel),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(
                horizontal = TvSpacing.ContentHorizontal,
                vertical = TvSpacing.ContentVertical,
            ),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
        ) {
            val context = LocalContext.current
            when {
                events == null -> Text(
                    text = stringResource(R.string.tv_home_loading_activity),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                events.isEmpty() -> Text(
                    text = stringResource(R.string.tv_home_nothing_recorded),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                else -> events.forEach { event ->
                    TvEventRow(
                        kind = event.kind,
                        primary = event.primary,
                        secondary = event.secondary,
                        time = relativeTime(context, event.timestamp),
                        kindColor = event.kindColor,
                        kindIcon = event.kindIcon,
                    )
                }
            }
        }
    }
}

/**
 * Merge the selected window's connection + DNS log rows into
 * [segments] per-window [ActivitySlot]s by (bucketIndex, blocked) —
 * the same aggregation the phone's log activity aggregator performs,
 * minus the UI.
 */
private suspend fun loadActivitySlots(
    connRepo: ConnectionTrackerRepository,
    dnsRepo: DnsLogRepository,
    now: Long,
    windowMs: Long,
    segments: Int,
): List<ActivitySlot> {
    val rangeStart = now - windowMs
    val bucketMs = windowMs / segments
    val merged = HashMap<Long, ActivitySlot>()
    fun absorb(rows: List<ActivityBucketRow>) {
        rows.forEach { row ->
            val idx = row.bucketIndex.coerceIn(0L, (segments - 1).toLong())
            val current = merged[idx] ?: ActivitySlot(0L, 0L)
            merged[idx] = if (row.blocked == 1) {
                current.copy(blocked = current.blocked + row.total)
            } else {
                current.copy(allowed = current.allowed + row.total)
            }
        }
    }
    absorb(connRepo.getActivityBuckets(rangeStart, now, bucketMs))
    absorb(dnsRepo.getActivityBuckets(rangeStart, now, bucketMs))
    return (0 until segments).map { merged[it.toLong()] ?: ActivitySlot(0L, 0L) }
}

/**
 * Merge the latest connection and DNS log rows into display events,
 * newest first, capped at four. DNS rows render as "DNS query";
 * connection rows as blocked/allowed with hostname (when resolved),
 * app, and IP context.
 */
private suspend fun loadRecentEvents(
    context: android.content.Context,
    connDao: ConnectionTrackerDAO,
    dnsDao: DnsLogDAO,
    now: Long,
): List<HomeEvent> {
    val windowStart = now - DAY_MILLIS
    val blockedLabel = context.getString(R.string.lbl_blocked)
    val allowedLabel = context.getString(R.string.lbl_allowed)
    val dnsQueryLabel = context.getString(R.string.tv_home_event_dns_query)
    val connections = connDao.getConnectionsInWindow(windowStart, now, 6).map { conn ->
        HomeEvent(
            timestamp = conn.timeStamp,
            kind = if (conn.isBlocked) blockedLabel else allowedLabel,
            primary = conn.dnsQuery?.takeIf { it.isNotBlank() } ?: conn.ipAddress,
            secondary = listOfNotNull(
                conn.appName.takeIf { it.isNotBlank() },
                conn.ipAddress.takeIf { conn.dnsQuery?.isNotBlank() == true },
            ).joinToString(" · "),
            kindColor = if (conn.isBlocked) TvColors.TrafficBlockedConn else TvColors.TrafficAllowed,
            kindIcon = if (conn.isBlocked) Icons.Filled.Block else Icons.Filled.CheckCircle,
        )
    }
    val queries = dnsDao.getDnsLogsInWindow(windowStart, now, 6).map { log ->
        HomeEvent(
            timestamp = log.time,
            kind = if (log.isBlocked) blockedLabel else dnsQueryLabel,
            primary = log.queryStr,
            secondary = log.appName.takeIf { it.isNotBlank() },
            kindColor = if (log.isBlocked) TvColors.TrafficBlocked else TvColors.Info,
            kindIcon = Icons.Filled.Dns,
        )
    }
    return (connections + queries)
        .sortedByDescending { it.timestamp }
        .take(4)
}

/**
 * Time-aware greeting — small personal touch that costs nothing and
 * makes the dashboard feel alive even before any traffic flows.
 */
@Composable
private fun greeting(): String {
    val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    return when (hour) {
        in 5..11 -> stringResource(R.string.tv_home_greeting_morning)
        in 12..16 -> stringResource(R.string.tv_home_greeting_afternoon)
        else -> stringResource(R.string.tv_home_greeting_evening)
    }
}

/**
 * The large headline with the semantic key word tinted via
 * [buildAnnotatedString]: success-tinted while protected, neutral
 * (variant tone) whenever the device is not fully protected.
 */
@Composable
private fun headline(state: ProtectionState): androidx.compose.ui.text.AnnotatedString {
    val yourDevicePrefix = stringResource(R.string.tv_home_headline_your_device_prefix)
    val protectionIsPrefix = stringResource(R.string.tv_home_headline_protection_is_prefix)
    val protectionNeedsPrefix = stringResource(R.string.tv_home_headline_protection_needs_prefix)
    val word = stringResource(
        when (state) {
            ProtectionState.PROTECTED -> R.string.tv_home_headline_protected_word
            ProtectionState.PAUSED -> R.string.tv_home_headline_paused_word
            ProtectionState.PARTIAL -> R.string.tv_home_headline_partial_word
            ProtectionState.ATTENTION -> R.string.tv_home_headline_attention_word
            ProtectionState.OFF -> R.string.tv_home_headline_unprotected_word
        },
    )
    return buildAnnotatedString {
        when (state) {
            ProtectionState.PROTECTED -> {
                append(yourDevicePrefix)
                withStyle(SpanStyle(color = TvColors.Success)) { append(word) }
            }
            ProtectionState.PAUSED -> {
                append(protectionIsPrefix)
                withStyle(SpanStyle(color = TvColors.Warning)) { append(word) }
            }
            ProtectionState.PARTIAL -> {
                append(yourDevicePrefix)
                withStyle(SpanStyle(color = TvColors.Warning)) { append(word) }
            }
            ProtectionState.ATTENTION -> {
                append(protectionNeedsPrefix)
                withStyle(SpanStyle(color = TvColors.Warning)) { append(word) }
            }
            ProtectionState.OFF -> {
                append(yourDevicePrefix)
                withStyle(SpanStyle(color = TvColors.OnSurfaceVariant)) { append(word) }
            }
        }
    }
}

/**
 * Pretty-print a byte count for the dashboard tiles ('1.2 GB' rather
 * than '1288490188').
 */
private fun formatBytes(context: android.content.Context, bytes: Long?): String = when {
    bytes == null || bytes < 0L -> "—"
    bytes < 1024L -> context.getString(R.string.tv_bytes_fmt, bytes)
    bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    else -> String.format("%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
}

/**
 * Pretty-print a non-negative count for the dashboard tiles. Keeps
 * the rendered string short enough to fit at ten-foot reading
 * distance ('1.2M' rather than '1,234,567').
 */
private fun formatCount(n: Long): String = when {
    n < 0L -> "—"
    n < 1_000L -> n.toString()
    n < 1_000_000L -> String.format("%.1fK", n / 1_000.0)
    n < 1_000_000_000L -> String.format("%.1fM", n / 1_000_000.0)
    else -> String.format("%.1fB", n / 1_000_000_000.0)
}

/** Coarse relative time for event rows (now / 5 m / 2 h / 3 d). */
private fun relativeTime(context: android.content.Context, then: Long): String {
    val diffMinutes = ((System.currentTimeMillis() - then) / 60_000L).coerceAtLeast(0L)
    return when {
        diffMinutes < 1L -> context.getString(R.string.bubble_time_just_now)
        diffMinutes < 60L -> context.getString(R.string.bubble_time_minutes_ago, diffMinutes)
        diffMinutes < 24L * 60L -> context.getString(R.string.bubble_time_hours_ago, diffMinutes / 60L)
        else -> context.getString(R.string.tv_time_rel_days_ago_fmt, diffMinutes / (24L * 60L))
    }
}

@Composable
private fun AppConfig.BraveMode.label(): String = when (this) {
    AppConfig.BraveMode.DNS -> stringResource(R.string.dns_mode_info_title)
    AppConfig.BraveMode.FIREWALL -> stringResource(R.string.firewall_mode_info_title)
    AppConfig.BraveMode.DNS_FIREWALL -> stringResource(R.string.hybrid_mode_info_title)
}
