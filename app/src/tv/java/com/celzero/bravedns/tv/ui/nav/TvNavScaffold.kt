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

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Shield
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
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
import com.celzero.bravedns.tv.ui.rules.AppPickerScreen
import com.celzero.bravedns.tv.ui.rules.RulesScreen
import com.celzero.bravedns.tv.ui.settings.AntiCensorshipScreen
import com.celzero.bravedns.tv.ui.settings.BlockFreeDnsScreen
import com.celzero.bravedns.tv.ui.settings.DnsBypassScreen
import com.celzero.bravedns.tv.ui.settings.DnsRecordTypesScreen
import com.celzero.bravedns.tv.ui.settings.PauseVpnScreen
import com.celzero.bravedns.tv.ui.settings.SettingsScreen
import com.celzero.bravedns.tv.ui.stats.StatsDetailKind
import com.celzero.bravedns.tv.ui.stats.StatsDetailScreen
import com.celzero.bravedns.tv.ui.stats.StatsScreen
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvGradients
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSizes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.tv.ui.theme.rememberReducedMotion
import com.celzero.bravedns.util.Constants
import kotlinx.coroutines.delay

/**
 * Root Compose entry-point for the TV launcher.
 *
 * Hosts the permanent Material You ten-foot navigation rail on the left
 * and a physics-animated Navigation-Compose [NavHost] on the right.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvNavScaffold(pendingRoute: String? = null, onRouteConsumed: () -> Unit = {}) {
    RethinkTvTheme {
        val reducedMotion = rememberReducedMotion()
        Surface(modifier = Modifier.fillMaxSize()) {
            val navController = rememberNavController()
            val backStackEntry by navController.currentBackStackEntryAsState()
            val currentRoute = backStackEntry?.destination?.route

            LaunchedEffect(pendingRoute) {
                val route = pendingRoute ?: return@LaunchedEffect
                runCatching { navController.navigate(route) { launchSingleTop = true } }
                onRouteConsumed()
            }

            val destinations = remember { visibleTvDestinations() }

            val railFocusRequesters = remember {
                TvDestination.entries.associateWith { FocusRequester() }
            }
            val topLevelRoutes = remember {
                TvDestination.entries.mapTo(HashSet()) { it.route }
            }

            var previousRoute by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(currentRoute) {
                val prev = previousRoute
                previousRoute = currentRoute
                if (currentRoute == null || prev == null || currentRoute == prev) {
                    return@LaunchedEffect
                }
                if (currentRoute !in topLevelRoutes) {
                    return@LaunchedEffect
                }
                val parent = parentDestinationForRoute(currentRoute)
                    ?: return@LaunchedEffect
                if (parent == TvDestination.Home) return@LaunchedEffect
                if (prev !in topLevelRoutes) {
                    delay(40)
                    runCatching { railFocusRequesters[parent]?.requestFocus() }
                }
            }

            NavRailContent(
                destinations = destinations,
                currentRoute = currentRoute,
                railFocusRequesters = railFocusRequesters,
                onSelect = { dest ->
                    if (currentRoute != dest.route) {
                        navController.navigate(dest.route) {
                            popUpTo(TvDestination.Home.route) {
                                inclusive = false
                                saveState = true
                            }
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                },
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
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
                        composable(TvDestination.Home.route) { HomeScreen(navController) }
                        composable(TvDestination.Dns.route) { DnsScreen(navController) }
                        composable(
                            route = "dns/odoh/add?id={id}",
                            arguments = listOf(
                                androidx.navigation.navArgument("id") {
                                    type = androidx.navigation.NavType.IntType
                                    defaultValue = -1
                                },
                            ),
                        ) { entry ->
                            OdohAddScreen(navController, endpointId = entry.arguments?.getInt("id") ?: -1)
                        }
                        composable(
                            route = "dns/doh/add?id={id}",
                            arguments = listOf(
                                androidx.navigation.navArgument("id") {
                                    type = androidx.navigation.NavType.IntType
                                    defaultValue = -1
                                },
                            ),
                        ) { entry ->
                            DohAddScreen(navController, endpointId = entry.arguments?.getInt("id") ?: -1)
                        }
                        composable(
                            route = "dns/dot/add?id={id}",
                            arguments = listOf(
                                androidx.navigation.navArgument("id") {
                                    type = androidx.navigation.NavType.IntType
                                    defaultValue = -1
                                },
                            ),
                        ) { entry ->
                            DotAddScreen(navController, endpointId = entry.arguments?.getInt("id") ?: -1)
                        }
                        composable(
                            route = "dns/dnscrypt/add?id={id}",
                            arguments = listOf(
                                androidx.navigation.navArgument("id") {
                                    type = androidx.navigation.NavType.IntType
                                    defaultValue = -1
                                },
                            ),
                        ) { entry ->
                            DnscryptAddScreen(navController, endpointId = entry.arguments?.getInt("id") ?: -1)
                        }
                        composable(
                            route = "dns/proxy/add?id={id}",
                            arguments = listOf(
                                androidx.navigation.navArgument("id") {
                                    type = androidx.navigation.NavType.IntType
                                    defaultValue = -1
                                },
                            ),
                        ) { entry ->
                            ProxyAddScreen(navController, endpointId = entry.arguments?.getInt("id") ?: -1)
                        }
                        composable("dns/dnscrypt/relays") { DnscryptRelaysScreen(navController) }
                        composable("dns/rdns-plus") { RdnsPlusBlocklistScreen(navController) }
                        composable("dns/rdns-plus/advanced") {
                            RdnsAdvancedBlocklistScreen(navController)
                        }
                        composable(TvDestination.Firewall.route) { FirewallScreen() }
                        composable(TvDestination.Apps.route) { AppsScreen(navController) }
                        composable(TvDestination.Rules.route) { RulesScreen(navController) }
                        composable(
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
                            AddDomainRuleScreen(navController = navController, uid = uid)
                        }
                        composable(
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
                            AddIpRuleScreen(navController = navController, uid = uid)
                        }
                        composable("rules/app-picker") { AppPickerScreen(navController) }
                        composable(
                            route = "apps/{uid}",
                            arguments = listOf(
                                androidx.navigation.navArgument("uid") {
                                    type = androidx.navigation.NavType.IntType
                                },
                            ),
                        ) { backStackEntry ->
                            val uid = backStackEntry.arguments?.getInt("uid") ?: -1
                            AppDetailScreen(uid = uid, navController = navController)
                        }
                        composable(TvDestination.Proxy.route) { ProxyScreen(navController) }
                        composable(
                            route = "wg/{id}",
                            arguments = listOf(
                                androidx.navigation.navArgument("id") {
                                    type = androidx.navigation.NavType.IntType
                                },
                            ),
                        ) { backStackEntry ->
                            val id = backStackEntry.arguments?.getInt("id") ?: -1
                            WgDetailScreen(configId = id, navController = navController)
                        }
                        composable(
                            route = "wg/{id}/apps",
                            arguments = listOf(
                                androidx.navigation.navArgument("id") {
                                    type = androidx.navigation.NavType.IntType
                                },
                            ),
                        ) { backStackEntry ->
                            val id = backStackEntry.arguments?.getInt("id") ?: -1
                            WgIncludeAppsScreen(configId = id, navController = navController)
                        }
                        composable("proxy/socks5") { ProxyEditorScreen(kind = ProxyEditorKind.SOCKS5) }
                        composable("proxy/http") { ProxyEditorScreen(kind = ProxyEditorKind.HTTP) }
                        composable("proxy/rpn-bypass") { RpnBypassAppsScreen() }
                        composable("proxy/rpn-remote-service") { RpnRemoteServiceScreen(navController) }
                        composable("proxy/rpn-remote-service/logs") { RpnRemoteServiceLogsScreen() }
                        composable(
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
                                navController = navController,
                            )
                        }
                        composable("wg/import") { WgImportScreen(navController) }
                        composable("wg/list") { WgListScreen(navController) }
                        composable(TvDestination.Logs.route) { LogsScreen() }
                        composable(
                            route = "logs?query={query}",
                            arguments = listOf(
                                androidx.navigation.navArgument("query") {
                                    type = androidx.navigation.NavType.StringType
                                    defaultValue = ""
                                },
                            ),
                        ) { backStackEntry ->
                            LogsScreen(initialQuery = backStackEntry.arguments?.getString("query").orEmpty())
                        }
                        composable(TvDestination.Stats.route) { StatsScreen(navController) }
                        composable(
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
                        composable(TvDestination.Settings.route) { SettingsScreen(navController) }
                        composable("settings/anti-censorship") { AntiCensorshipScreen() }
                        composable("settings/pause") { PauseVpnScreen() }
                        composable("settings/dns-bypass") { DnsBypassScreen() }
                        composable("settings/dns-record-types") { DnsRecordTypesScreen() }
                        composable("settings/block-free-dns") { BlockFreeDnsScreen() }
                        composable("settings/console-log") { ConsoleLogScreen() }

                        TvPaidRoutes.rpnGraphBuilder?.invoke(this, navController)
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
private fun NavRailContent(
    destinations: List<TvDestination>,
    currentRoute: String?,
    railFocusRequesters: Map<TvDestination, FocusRequester>,
    onSelect: (TvDestination) -> Unit,
    content: @Composable () -> Unit,
) {
    val connectionStatus by rememberAsImmutableState(
        liveData = VpnController.connectionStatus,
        initial = null,
    ) { it }
    val tunnelOn = remember(connectionStatus) { VpnController.hasTunnel() }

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
                .verticalScroll(rememberScrollState())
                .padding(vertical = 14.dp, horizontal = 10.dp),
        ) {
            NavRailBrandHeader(tunnelOn = tunnelOn)
            Spacer(Modifier.height(10.dp))
            destinations.forEach { dest ->
                val perItemFocus = railFocusRequesters[dest]
                val itemModifier = when {
                    perItemFocus != null -> Modifier.focusRequester(perItemFocus)
                    else -> Modifier
                }
                NavRailItem(
                    selected = parentDestinationForRoute(currentRoute) == dest,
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
                .background(brush = TvGradients.header()),
        ) {
            content()
        }
    }
}

/** Non-focusable brand and live tunnel-status header at the top of the rail. */
@Composable
private fun NavRailBrandHeader(tunnelOn: Boolean) {
    val pillBg by animateColorAsState(
        targetValue = if (tunnelOn) TvColors.SuccessContainer.copy(alpha = 0.55f) else TvColors.SurfaceContainer,
        animationSpec = TvMotion.quick(),
        label = "railBrandBg",
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .background(pillBg, TvShapes.Large)
            .border(
                width = 1.dp,
                color = if (tunnelOn) TvColors.Success.copy(alpha = 0.36f) else TvColors.BorderVariant,
                shape = TvShapes.Large,
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .background(TvColors.PrimaryContainer, TvShapes.Small),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Shield,
                contentDescription = null,
                tint = TvColors.PrimaryBright,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Rethink",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = TvColors.OnSurface,
                maxLines = 1,
            )
            Text(
                text = if (tunnelOn) "Active" else "Standby",
                style = MaterialTheme.typography.labelSmall,
                color = if (tunnelOn) TvColors.Success else TvColors.OnSurfaceVariant,
                maxLines = 1,
            )
        }
        TvStatusDot(color = if (tunnelOn) TvColors.Success else TvColors.DisabledContent)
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
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Pill),
        colors = TvSurfaceStyles.railItemColors(selected),
        border = TvSurfaceStyles.railItemBorder(selected),
        scale = TvSurfaceStyles.expressiveScale(),
        modifier = modifier
            .fillMaxWidth()
            .height(TvSizes.RailItem),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxSize(),
        ) {
            Spacer(Modifier.width(18.dp))
            Icon(
                painter = painterResource(iconRes),
                contentDescription = stringResource(labelRes),
                modifier = Modifier.size(TvSizes.RailIcon),
            )
            Spacer(Modifier.width(14.dp))
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.titleMedium.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
