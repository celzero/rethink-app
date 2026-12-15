/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.nav

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NamedNavArgument
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.tv.ui.apps.AppDetailScreen
import com.celzero.bravedns.tv.ui.apps.AppsScreen
import com.celzero.bravedns.tv.ui.apps.RpnBypassAppsScreen
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvStatusDot
import com.celzero.bravedns.tv.ui.common.rememberAsImmutableState
import com.celzero.bravedns.tv.ui.console.ConsoleLogScreen
import com.celzero.bravedns.tv.ui.dns.DnsScreen
import com.celzero.bravedns.tv.ui.dns.DnscryptAddScreen
import com.celzero.bravedns.tv.ui.dns.DnscryptRelaysScreen
import com.celzero.bravedns.tv.ui.dns.DohAddScreen
import com.celzero.bravedns.tv.ui.dns.DotAddScreen
import com.celzero.bravedns.tv.ui.dns.OdohAddScreen
import com.celzero.bravedns.tv.ui.dns.ProxyAddScreen
import com.celzero.bravedns.tv.ui.dns.RdnsAdvancedBlocklistScreen
import com.celzero.bravedns.tv.ui.dns.RdnsPlusBlocklistScreen
import com.celzero.bravedns.tv.ui.firewall.FirewallScreen
import com.celzero.bravedns.tv.ui.home.HomeScreen
import com.celzero.bravedns.tv.ui.logs.LogsScreen
import com.celzero.bravedns.tv.ui.proxy.ProxyEditorKind
import com.celzero.bravedns.tv.ui.proxy.ProxyEditorScreen
import com.celzero.bravedns.tv.ui.proxy.ProxyScreen
import com.celzero.bravedns.tv.ui.proxy.RpnRemoteServiceLogsScreen
import com.celzero.bravedns.tv.ui.proxy.RpnRemoteServiceScreen
import com.celzero.bravedns.tv.ui.proxy.WgDetailScreen
import com.celzero.bravedns.tv.ui.proxy.WgEditorScreen
import com.celzero.bravedns.tv.ui.proxy.WgImportScreen
import com.celzero.bravedns.tv.ui.proxy.WgIncludeAppsScreen
import com.celzero.bravedns.tv.ui.proxy.WgListScreen
import com.celzero.bravedns.tv.ui.rules.AddDomainRuleScreen
import com.celzero.bravedns.tv.ui.rules.AddIpRuleScreen
import com.celzero.bravedns.tv.ui.rules.RulesScreen
import com.celzero.bravedns.tv.ui.settings.AntiCensorshipScreen
import com.celzero.bravedns.tv.ui.settings.DnsBypassScreen
import com.celzero.bravedns.tv.ui.settings.DnsRecordTypesScreen
import com.celzero.bravedns.tv.ui.settings.PauseVpnScreen
import com.celzero.bravedns.tv.ui.settings.SettingsScreen
import com.celzero.bravedns.tv.ui.stats.StatsDetailKind
import com.celzero.bravedns.tv.ui.stats.StatsDetailScreen
import com.celzero.bravedns.tv.ui.stats.StatsScreen
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSizes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.tv.ui.theme.rememberReducedMotion
import com.celzero.bravedns.util.Constants
import kotlinx.coroutines.delay

internal class TvNavFocusState {
    var currentEntryId: String? by mutableStateOf(null)
    var previousEntryId: String? by mutableStateOf(null)
    var railHasFocus: Boolean by mutableStateOf(false)
    var contentHasFocus: Boolean by mutableStateOf(false)
    var focusedRailDest: TvDestination? by mutableStateOf(null)
    var userInRail: Boolean by mutableStateOf(false)
    var pendingContentFocusEntryId: String? by mutableStateOf(null)

    fun onRailItemSelected() {
        userInRail = true
        pendingContentFocusEntryId = null
    }

    fun onExternalNavigation() {
        userInRail = false
    }

    fun onRailFocusChanged(hasFocus: Boolean) {
        railHasFocus = hasFocus
        if (!hasFocus) {
            focusedRailDest = null
        } else if (
            pendingContentFocusEntryId == null &&
            currentEntryId != null &&
            currentEntryId == previousEntryId
        ) {
            // Focus entered the rail without a concurrent route transition (e.g. D-pad Left).
            userInRail = true
        }
    }

    fun onRailItemFocusChanged(
        dest: TvDestination,
        isFocused: Boolean,
        selectedDestination: TvDestination,
    ) {
        if (isFocused) {
            focusedRailDest = dest
            if (dest != selectedDestination) {
                // User actively moved within the rail; cancel any pending content focus handoff.
                pendingContentFocusEntryId = null
                userInRail = true
            }
        }
    }

    fun onContentFocusChanged(hasFocus: Boolean) {
        contentHasFocus = hasFocus
        if (hasFocus) {
            userInRail = false
        }
    }

    fun clearPendingContentFocus(entryId: String, focusedInContent: Boolean) {
        if (pendingContentFocusEntryId == entryId) {
            pendingContentFocusEntryId = null
            if (focusedInContent) {
                userInRail = false
            } else if (railHasFocus) {
                userInRail = true
            }
        }
    }
}

private val LocalTvNavFocusState = compositionLocalOf<TvNavFocusState?> { null }

/**
 * Wraps each [NavHost] destination in a per-entry focus group so content-to-content
 * navigation (forward, Back, or tab switch) transfers focus into the entering screen
 * before the exiting screen finishes animating out and drops focus to the rail root.
 */
@Composable
internal fun TvDestinationHost(
    entry: NavBackStackEntry,
    content: @Composable () -> Unit,
) {
    val focusState = LocalTvNavFocusState.current
    val focusRequester = remember { FocusRequester() }
    val isCurrent = focusState?.currentEntryId == entry.id
    var hasFocus by remember { mutableStateOf(false) }

    LaunchedEffect(isCurrent, focusState?.pendingContentFocusEntryId) {
        val state = focusState ?: return@LaunchedEffect
        if (!isCurrent || state.pendingContentFocusEntryId != entry.id) {
            return@LaunchedEffect
        }
        repeat(25) { attempt ->
            if (hasFocus) {
                state.clearPendingContentFocus(entry.id, focusedInContent = true)
                return@LaunchedEffect
            }
            if (state.pendingContentFocusEntryId != entry.id) {
                return@LaunchedEffect
            }
            val moved = runCatching { focusRequester.requestFocus() }.getOrDefault(false)
            if (moved) {
                state.clearPendingContentFocus(entry.id, focusedInContent = true)
                return@LaunchedEffect
            }
            delay(if (attempt == 0) 16L else 40L)
        }
        state.clearPendingContentFocus(entry.id, focusedInContent = hasFocus)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(focusRequester)
            .focusRestorer()
            .onFocusChanged { hasFocus = it.hasFocus }
            .focusGroup(),
    ) {
        content()
    }
}

/** Registers a destination wrapped in [TvDestinationHost]. */
internal fun NavGraphBuilder.tvComposable(
    route: String,
    arguments: List<NamedNavArgument> = emptyList(),
    content: @Composable (NavBackStackEntry) -> Unit,
) {
    composable(route = route, arguments = arguments) { entry ->
        TvDestinationHost(entry = entry) {
            content(entry)
        }
    }
}

internal fun navigateFromRail(
    navController: NavController,
    dest: TvDestination,
    currentRoute: String?,
) {
    if (dest == TvDestination.Rpn && currentRoute == TV_RPN_CHECKOUT_PATTERN) {
        navController.popBackStack(TV_RPN_SERVERS_ROUTE, inclusive = false)
        return
    }
    if (isDestinationRootRoute(dest, currentRoute)) return

    fun popToDestinationRoot(target: TvDestination): Boolean =
        when (target) {
            TvDestination.Rpn ->
                navController.popBackStack(TV_RPN_SERVERS_ROUTE, inclusive = false) ||
                    navController.popBackStack(TV_RPN_CHECKOUT_PATTERN, inclusive = false) ||
                    navController.popBackStack(target.route, inclusive = false)
            TvDestination.Logs ->
                navController.popBackStack(target.route, inclusive = false) ||
                    (
                        parentDestinationForRoute(currentRoute) != TvDestination.Logs &&
                            navController.popBackStack(TvDestination.Stats.route, inclusive = false)
                        )
            else -> navController.popBackStack(target.route, inclusive = false)
        }

    if (parentDestinationForRoute(currentRoute) == dest) {
        if (!popToDestinationRoot(dest)) {
            navController.navigate(dest.route) {
                popUpTo(TvDestination.Home.route) {
                    inclusive = false
                    saveState = true
                }
                launchSingleTop = true
                restoreState = false
            }
        }
    } else {
        if (dest != TvDestination.Home && popToDestinationRoot(dest)) {
            return
        }
        navController.navigate(dest.route) {
            popUpTo(TvDestination.Home.route) {
                inclusive = false
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }
}

/**
 * Root Compose entry-point for the TV launcher.
 *
 * Hosts the permanent Material You ten-foot navigation rail on the left
 * and a physics-animated Navigation-Compose [NavHost] on the right.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvNavScaffold(pendingRoute: String? = null, onRouteConsumed: () -> Unit = {}) {
    val connectionStatus by rememberAsImmutableState(
        liveData = VpnController.connectionStatus,
        initial = null,
    ) { it }
    val tunnelOn = remember(connectionStatus) { VpnController.hasTunnel() }
    val isPaused = remember(connectionStatus) { VpnController.isAppPaused() }
    val destinations = remember { visibleTvDestinations() }
    val navController = rememberNavController()
    val reducedMotion = rememberReducedMotion()

    TvNavShell(
        navController = navController,
        destinations = destinations,
        tunnelOn = tunnelOn,
        isPaused = isPaused,
        reducedMotion = reducedMotion,
        pendingRoute = pendingRoute,
        onRouteConsumed = onRouteConsumed,
    ) { hostNav ->
        tvComposable(TvDestination.Home.route) { HomeScreen(hostNav) }
        tvComposable(TvDestination.Dns.route) { DnsScreen(hostNav) }
        tvComposable(
            route = "dns/odoh/add?id={id}",
            arguments = listOf(
                androidx.navigation.navArgument("id") {
                    type = androidx.navigation.NavType.IntType
                    defaultValue = -1
                },
            ),
        ) { entry ->
            OdohAddScreen(hostNav, endpointId = entry.arguments?.getInt("id") ?: -1)
        }
        tvComposable(
            route = "dns/doh/add?id={id}",
            arguments = listOf(
                androidx.navigation.navArgument("id") {
                    type = androidx.navigation.NavType.IntType
                    defaultValue = -1
                },
            ),
        ) { entry ->
            DohAddScreen(hostNav, endpointId = entry.arguments?.getInt("id") ?: -1)
        }
        tvComposable(
            route = "dns/dot/add?id={id}",
            arguments = listOf(
                androidx.navigation.navArgument("id") {
                    type = androidx.navigation.NavType.IntType
                    defaultValue = -1
                },
            ),
        ) { entry ->
            DotAddScreen(hostNav, endpointId = entry.arguments?.getInt("id") ?: -1)
        }
        tvComposable(
            route = "dns/dnscrypt/add?id={id}&relay={relay}",
            arguments = listOf(
                androidx.navigation.navArgument("id") {
                    type = androidx.navigation.NavType.IntType
                    defaultValue = -1
                },
                androidx.navigation.navArgument("relay") {
                    type = androidx.navigation.NavType.BoolType
                    defaultValue = false
                },
            ),
        ) { entry ->
            DnscryptAddScreen(
                navController = hostNav,
                endpointId = entry.arguments?.getInt("id") ?: -1,
                initialRelay = entry.arguments?.getBoolean("relay") ?: false,
            )
        }
        tvComposable(
            route = "dns/proxy/add?id={id}",
            arguments = listOf(
                androidx.navigation.navArgument("id") {
                    type = androidx.navigation.NavType.IntType
                    defaultValue = -1
                },
            ),
        ) { entry ->
            ProxyAddScreen(hostNav, endpointId = entry.arguments?.getInt("id") ?: -1)
        }
        tvComposable("dns/dnscrypt/relays") { DnscryptRelaysScreen(hostNav) }
        tvComposable("dns/rdns-plus") { RdnsPlusBlocklistScreen(hostNav) }
        tvComposable("dns/rdns-plus/advanced") {
            RdnsAdvancedBlocklistScreen(hostNav)
        }
        tvComposable(TvDestination.Firewall.route) { FirewallScreen(hostNav) }
        tvComposable(TvDestination.Apps.route) { AppsScreen(hostNav) }
        tvComposable(TvDestination.Rules.route) { RulesScreen(hostNav) }
        tvComposable(
            route = "rules/add/domain?uid={uid}",
            arguments = listOf(
                androidx.navigation.navArgument("uid") {
                    type = androidx.navigation.NavType.IntType
                    defaultValue = Constants.UID_EVERYBODY
                },
            ),
        ) { backStackEntry ->
            val uid = backStackEntry.arguments?.getInt("uid")
                ?: Constants.UID_EVERYBODY
            AddDomainRuleScreen(navController = hostNav, uid = uid)
        }
        tvComposable(
            route = "rules/add/ip?uid={uid}",
            arguments = listOf(
                androidx.navigation.navArgument("uid") {
                    type = androidx.navigation.NavType.IntType
                    defaultValue = Constants.UID_EVERYBODY
                },
            ),
        ) { backStackEntry ->
            val uid = backStackEntry.arguments?.getInt("uid")
                ?: Constants.UID_EVERYBODY
            AddIpRuleScreen(navController = hostNav, uid = uid)
        }
        tvComposable(
            route = "apps/{uid}",
            arguments = listOf(
                androidx.navigation.navArgument("uid") {
                    type = androidx.navigation.NavType.IntType
                },
            ),
        ) { backStackEntry ->
            val uid = backStackEntry.arguments?.getInt("uid") ?: -1
            AppDetailScreen(uid = uid, navController = hostNav)
        }
        tvComposable(TvDestination.Proxy.route) { ProxyScreen(hostNav) }
        tvComposable(
            route = "wg/{id}",
            arguments = listOf(
                androidx.navigation.navArgument("id") {
                    type = androidx.navigation.NavType.IntType
                },
            ),
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getInt("id") ?: -1
            WgDetailScreen(configId = id, navController = hostNav)
        }
        tvComposable(
            route = "wg/{id}/apps",
            arguments = listOf(
                androidx.navigation.navArgument("id") {
                    type = androidx.navigation.NavType.IntType
                },
            ),
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getInt("id") ?: -1
            WgIncludeAppsScreen(configId = id, navController = hostNav)
        }
        tvComposable("proxy/socks5") { ProxyEditorScreen(kind = ProxyEditorKind.SOCKS5) }
        tvComposable("proxy/http") { ProxyEditorScreen(kind = ProxyEditorKind.HTTP) }
        if (TvPaidRoutes.isInstalled && !Utilities.isFdroidFlavour()) {
            tvComposable("proxy/rpn-bypass") { RpnBypassAppsScreen() }
            tvComposable("proxy/rpn-remote-service") { RpnRemoteServiceScreen(hostNav) }
            tvComposable("proxy/rpn-remote-service/logs") { RpnRemoteServiceLogsScreen() }
        }
        tvComposable(
            route = "wg/edit?id={id}",
            arguments = listOf(
                androidx.navigation.navArgument("id") {
                    type = androidx.navigation.NavType.IntType
                    defaultValue = -1
                },
            ),
        ) { entry ->
            WgEditorScreen(
                configId = entry.arguments?.getInt("id") ?: -1,
                navController = hostNav,
            )
        }
        tvComposable("wg/import") { WgImportScreen(hostNav) }
        tvComposable("wg/list") { WgListScreen(hostNav) }
        tvComposable(TvDestination.Logs.route) { LogsScreen(navController = hostNav) }
        tvComposable(
            route = "logs?query={query}",
            arguments = listOf(
                androidx.navigation.navArgument("query") {
                    type = androidx.navigation.NavType.StringType
                    defaultValue = ""
                },
            ),
        ) { backStackEntry ->
            LogsScreen(
                initialQuery = backStackEntry.arguments?.getString("query").orEmpty(),
                navController = hostNav,
            )
        }
        tvComposable(TvDestination.Stats.route) { StatsScreen(hostNav) }
        tvComposable(
            route = "stats/detail/{kind}/{value}",
            arguments = listOf(
                androidx.navigation.navArgument("kind") {
                    type = androidx.navigation.NavType.StringType
                },
                androidx.navigation.navArgument("value") {
                    type = androidx.navigation.NavType.StringType
                },
            ),
        ) { backStackEntry ->
            val kindArg = backStackEntry.arguments?.getString("kind") ?: "domain"
            val value = backStackEntry.arguments?.getString("value").orEmpty()
            val kind = if (kindArg == "ip") StatsDetailKind.IP else StatsDetailKind.DOMAIN
            StatsDetailScreen(value = value, kind = kind)
        }
        tvComposable(TvDestination.Settings.route) { SettingsScreen(hostNav) }
        tvComposable("settings/anti-censorship") { AntiCensorshipScreen() }
        tvComposable("settings/pause") { PauseVpnScreen() }
        tvComposable("settings/dns-bypass") { DnsBypassScreen() }
        tvComposable("settings/dns-record-types") { DnsRecordTypesScreen() }
        tvComposable("settings/console-log") { ConsoleLogScreen() }

        TvPaidRoutes.rpnGraphBuilder?.invoke(this, hostNav)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvNavShell(
    navController: NavHostController,
    destinations: List<TvDestination>,
    tunnelOn: Boolean,
    isPaused: Boolean,
    reducedMotion: Boolean = rememberReducedMotion(),
    pendingRoute: String? = null,
    onRouteConsumed: () -> Unit = {},
    builder: NavGraphBuilder.(NavHostController) -> Unit,
) {
    RethinkTvTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            val backStackEntry by navController.currentBackStackEntryAsState()
            val currentRoute = backStackEntry?.destination?.route
            val currentEntryId = backStackEntry?.id
            val selectedDestination = parentDestinationForRoute(currentRoute) ?: TvDestination.Home

            val railFocusRequesters = remember {
                TvDestination.entries.associateWith { FocusRequester() }
            }
            val focusState = remember { TvNavFocusState() }
            SideEffect {
                focusState.currentEntryId = currentEntryId
            }

            LaunchedEffect(pendingRoute) {
                val route = pendingRoute ?: return@LaunchedEffect
                focusState.onExternalNavigation()
                runCatching {
                    if (route == TvDestination.Home.route) {
                        navController.navigate(route) {
                            popUpTo(TvDestination.Home.route) { inclusive = false }
                            launchSingleTop = true
                        }
                    } else {
                        navController.navigate(route) { launchSingleTop = true }
                    }
                }
                if (route != TvDestination.Home.route) {
                    navController.currentBackStackEntry?.id?.let { entryId ->
                        focusState.pendingContentFocusEntryId = entryId
                    }
                }
                onRouteConsumed()
            }

            LaunchedEffect(currentEntryId) {
                val entryId = currentEntryId
                val prev = focusState.previousEntryId
                focusState.previousEntryId = entryId
                if (entryId == null || prev == null || entryId == prev) {
                    return@LaunchedEffect
                }
                if (focusState.userInRail) {
                    if (!focusState.railHasFocus || focusState.focusedRailDest != selectedDestination) {
                        runCatching { railFocusRequesters[selectedDestination]?.requestFocus() }
                    }
                } else {
                    focusState.pendingContentFocusEntryId = entryId
                }
            }

            NavRailContent(
                destinations = destinations,
                selectedDestination = selectedDestination,
                tunnelOn = tunnelOn,
                isPaused = isPaused,
                railFocusRequesters = railFocusRequesters,
                onRailFocusChanged = { has -> focusState.onRailFocusChanged(has) },
                onRailItemFocusChanged = { dest, focused ->
                    focusState.onRailItemFocusChanged(dest, focused, selectedDestination)
                },
                onSelect = { dest ->
                    focusState.onRailItemSelected()
                    runCatching { railFocusRequesters[dest]?.requestFocus() }
                    navigateFromRail(navController, dest, currentRoute)
                },
            ) {
                CompositionLocalProvider(LocalTvNavFocusState provides focusState) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .onFocusChanged { focusState.onContentFocusChanged(it.hasFocus) }
                            .padding(start = TvSpacing.RowGap),
                        contentAlignment = Alignment.TopStart,
                    ) {
                        NavHost(
                            navController = navController,
                            startDestination = TvDestination.Home.route,
                            enterTransition = { TvMotion.navEnter(reducedMotion) },
                            exitTransition = { TvMotion.navExit(reducedMotion) },
                            popEnterTransition = { TvMotion.navPopEnter(reducedMotion) },
                            popExitTransition = { TvMotion.navPopExit(reducedMotion) },
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            builder(navController)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Permanent Material You left navigation rail with live tunnel status header.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun NavRailContent(
    destinations: List<TvDestination>,
    selectedDestination: TvDestination,
    tunnelOn: Boolean,
    isPaused: Boolean,
    railFocusRequesters: Map<TvDestination, FocusRequester>,
    onRailFocusChanged: (Boolean) -> Unit,
    onRailItemFocusChanged: (TvDestination, Boolean) -> Unit,
    onSelect: (TvDestination) -> Unit,
    content: @Composable () -> Unit,
) {
    val latestSelected by rememberUpdatedState(selectedDestination)

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(TvColors.Background),
    ) {
        Column(
            modifier = Modifier
                .width(TvSizes.RailWidth)
                .fillMaxHeight()
                .background(TvColors.Surface)
                .focusProperties {
                    onEnter = {
                        val target = railFocusRequesters[latestSelected]
                        if (target != null) {
                            runCatching { target.requestFocus() }
                        }
                    }
                }
                .onFocusChanged { onRailFocusChanged(it.hasFocus) }
                .focusGroup()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, top = 24.dp, bottom = 24.dp, end = 12.dp),
        ) {
            NavRailBrandHeader(tunnelOn = tunnelOn, isPaused = isPaused)
            Spacer(Modifier.height(12.dp))
            destinations.forEach { dest ->
                val perItemFocus = railFocusRequesters[dest]
                val itemModifier = Modifier
                    .let { base ->
                        if (perItemFocus != null) base.focusRequester(perItemFocus) else base
                    }
                    .onFocusChanged { onRailItemFocusChanged(dest, it.isFocused) }
                NavRailItem(
                    selected = selectedDestination == dest,
                    iconRes = dest.iconRes,
                    labelRes = dest.labelRes,
                    onClick = { onSelect(dest) },
                    modifier = itemModifier,
                )
                Spacer(Modifier.height(4.dp))
            }
        }
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(TvColors.BorderVariant),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(TvColors.Background),
        ) {
            content()
        }
    }
}

/** Non-focusable brand and live tunnel-status header at the top of the rail. */
@Composable
private fun NavRailBrandHeader(tunnelOn: Boolean, isPaused: Boolean = false) {
    val activeRunning = tunnelOn && !isPaused
    val pausedActive = tunnelOn && isPaused
    val shieldTint = when {
        pausedActive -> TvColors.Warning
        activeRunning -> TvColors.Primary
        else -> TvColors.OnSurfaceVariant
    }
    val statusColor = when {
        pausedActive -> TvColors.Warning
        activeRunning -> TvColors.Success
        else -> TvColors.DisabledContent
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painter = painterResource(R.drawable.tv_rethink_logo),
                contentDescription = null,
                tint = shieldTint,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = TvColors.OnSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.width(2.dp))
            TvStatusDot(color = statusColor, size = 6.dp)
            Spacer(Modifier.width(8.dp))
            Text(
                text = when {
                    pausedActive -> stringResource(R.string.lbl_paused)
                    activeRunning -> stringResource(R.string.lbl_active)
                    else -> stringResource(R.string.tv_state_standby)
                },
                style = MaterialTheme.typography.labelMedium,
                color = when {
                    pausedActive -> TvColors.Warning
                    activeRunning -> TvColors.Success
                    else -> TvColors.OnSurfaceVariant
                },
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(14.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(TvColors.BorderVariant),
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun NavRailItem(
    selected: Boolean,
    @androidx.annotation.DrawableRes iconRes: Int,
    @androidx.annotation.StringRes labelRes: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Small),
        colors = TvSurfaceStyles.railItemColors(selected),
        border = TvSurfaceStyles.railItemBorder(selected),
        scale = TvSurfaceStyles.railItemScale(),
        glow = TvSurfaceStyles.expressiveGlow(),
        modifier = modifier
            .fillMaxWidth()
            .height(TvSizes.RailItem)
            .semantics { this.selected = selected },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxSize(),
        ) {
            Spacer(Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(20.dp)
                    .background(
                        color = if (selected) TvColors.Primary else Color.Transparent,
                        shape = RoundedCornerShape(2.dp),
                    ),
            )
            Spacer(Modifier.width(10.dp))
            Icon(
                painter = painterResource(iconRes),
                contentDescription = stringResource(labelRes),
                tint = if (selected) TvColors.Primary else LocalContentColor.current,
                modifier = Modifier.size(TvSizes.RailIcon),
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.titleMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
