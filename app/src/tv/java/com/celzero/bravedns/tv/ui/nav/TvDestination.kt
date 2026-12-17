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

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.celzero.bravedns.R
import com.celzero.bravedns.util.Utilities

/**
 * Top-level destinations surfaced in the TV navigation drawer.
 *
 * Each entry maps to a Compose route in [TvNavScaffold]'s `NavHost`.
 * Adding a destination requires three coordinated edits:
 *
 *   1. add an entry here,
 *   2. add the matching `composable(route)` block in
 *      [TvNavScaffold], and
 *   3. add the destination's root screen Composable to
 *      `app/src/tv/java/com/celzero/bravedns/tv/ui/<feature>/`.
 *
 * Order in the rail is returned by [visibleTvDestinations]:
 * Home, RPN (paid-only), DNS, Firewall (housing Apps and Rules),
 * Proxy, Activity ([Logs], housing Logs and Stats), and Settings.
 *
 * The paid [Rpn] destination renders only on billing-capable
 * channels (see [visibleTvDestinations]); its sub-graph is contributed
 * by the billing-capable TV variants via [TvPaidRoutes].
 */
enum class TvDestination(
    val route: String,
    @StringRes val labelRes: Int,
    @DrawableRes val iconRes: Int,
) {
    Home("home", R.string.txt_home, R.drawable.tv_rail_home),
    Apps("apps", R.string.apps_info_title, R.drawable.tv_rail_apps),
    Rpn("rpn", R.string.rpn_title, R.drawable.tv_rail_rpn),
    Proxy("proxy", R.string.settings_proxy_header, R.drawable.tv_rail_proxy),
    Dns("dns", R.string.dns_mode_info_title, R.drawable.tv_rail_dns),
    Firewall("firewall", R.string.firewall_mode_info_title, R.drawable.tv_rail_firewall),
    Rules("rules", R.string.dc_block_heading, R.drawable.tv_rail_rules),
    Stats("stats", R.string.title_statistics, R.drawable.tv_rail_stats),
    Settings("settings", R.string.title_settings, R.drawable.tv_rail_settings),
    Logs("logs", R.string.bsct_meta_activity, R.drawable.tv_rail_logs),
}

/**
 * Drawer entries to render for this process: every destination except
 * the paid [TvDestination.Rpn] entry, which requires (a) the
 * billing-capable graph installed via [TvPaidRoutes] and (b) a channel
 * that ships billing — the fdroid channel keeps its no-billing guarantee
 * by never showing it.
 */
fun visibleTvDestinations(
    paidVisible: Boolean = TvPaidRoutes.isInstalled && !Utilities.isFdroidFlavour(),
): List<TvDestination> {
    val destinations = listOfNotNull(
        TvDestination.Home,
        TvDestination.Rpn.takeIf { paidVisible },
        TvDestination.Dns,
        TvDestination.Firewall,
        TvDestination.Proxy,
        TvDestination.Logs,
        TvDestination.Settings,
    )
    return destinations
}

internal const val TV_RPN_SERVERS_ROUTE = "rpn/servers"
internal const val TV_RPN_CHECKOUT_PATTERN = "rpn/checkout?extend={extend}&resubscribe={resubscribe}"

/**
 * Returns true when [route] is the root screen for [dest] (including RPN's
 * immediate hub targets).
 */
internal fun isDestinationRootRoute(dest: TvDestination, route: String?): Boolean {
    if (route == null) return false
    if (route == dest.route) return true
    if (dest == TvDestination.Rpn) {
        return route == TV_RPN_SERVERS_ROUTE || route == TV_RPN_CHECKOUT_PATTERN
    }
    return false
}

/**
 * Resolves a NavHost route to its parent rail destination: either an
 * exact top-level route or a prefixed sub-screen route. WireGuard
 * sub-screens (wg/…) hang off the Proxy rail entry even though their
 * routes are not "proxy/"-prefixed.
 */
fun parentDestinationForRoute(route: String?): TvDestination? {
    if (route == null) return null
    if (route.startsWith("proxy/rpn-")) return TvDestination.Rpn
    if (route == "apps" || route.startsWith("apps/") || route == "rules" || route.startsWith("rules/")) {
        return TvDestination.Firewall
    }
    if (route == "logs" || route.startsWith("logs?") || route.startsWith("logs/") ||
        route == "stats" || route.startsWith("stats/")
    ) {
        return TvDestination.Logs
    }
    if (route.startsWith("wg/")) return TvDestination.Proxy
    TvDestination.entries.firstOrNull {
        route == it.route || route.startsWith(it.route + "/") || route.startsWith(it.route + "?")
    }?.let { return it }
    return null
}
