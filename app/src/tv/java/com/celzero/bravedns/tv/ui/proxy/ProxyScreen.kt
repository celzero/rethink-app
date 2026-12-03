/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.proxy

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.nav.TvPaidRoutes
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import com.celzero.bravedns.util.SnackbarHelper.capitalizeWords
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

/**
 * Proxy destination — RPN status, WireGuard tunnel summary, and
 * SOCKS5/HTTP/Orbot status.
 *
 * RPN-specific tools (Bypass apps and debug Remote service) live inside
 * the RPN command deck rather than cluttering the top-level Proxy list.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun ProxyScreen(navController: NavController) {
    val appConfig = koinInject<AppConfig>()
    val rpnVisible = remember { TvPaidRoutes.isInstalled && !Utilities.isFdroidFlavour() }
    val backStackEntry = navController.currentBackStackEntryAsState().value

    val proxyDetails by produceState(initialValue = ProxyDetails(), backStackEntry) {
        value = withContext(Dispatchers.IO) {
            val tunnels = loadTunnels()
            val s5 = if (appConfig.isCustomSocks5Enabled()) {
                appConfig.getSocks5ProxyDetails()?.let { "Active · ${it.proxyIP}:${it.proxyPort}" }
            } else {
                appConfig.getSocks5ProxyDetails()
                    ?.takeIf { !it.proxyIP.isNullOrBlank() && it.proxyPort > 0 }
                    ?.let { "Inactive · ${it.proxyIP}:${it.proxyPort}" }
            }
            val httpSummary = formatHttpProxySummary(appConfig.getHttpProxyDetails())
            val http = if (appConfig.isCustomHttpProxyEnabled()) {
                httpSummary?.let { "Active · $it" }
            } else {
                httpSummary?.let { "Inactive · $it" }
            }
            ProxyDetails(
                socks5 = s5,
                http = http,
                orbot = appConfig.isOrbotProxyEnabled(),
                wgSummary = summarizeActiveWgs(
                    tunnels.filter { it.isActive }
                        .map { it.name.ifBlank { "tunnel #${it.id}" } },
                    tunnels.size,
                ),
            )
        }
    }

    val rpnStatus by produceState(initialValue = "Subscribe", backStackEntry) {
        if (!rpnVisible) return@produceState
        value = withContext(Dispatchers.IO) { rpnStatusValue() }
    }

    TvScreenScaffold(
        title = "Proxy",
        subtitle = "RPN, WireGuard, plus SOCKS5 / HTTP / Orbot status.",
        compactHeader = true,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 960.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
            ) {
                if (rpnVisible) {
                    SettingSectionHeader("RPN")
                    ProxyStatusCard(
                        label = "RPN",
                        value = rpnStatus,
                        onClick = { navController.navigate("rpn") },
                    )
                }

                SettingSectionHeader("WireGuard")
                ProxyStatusCard(
                    label = "WireGuard",
                    value = proxyDetails.wgSummary,
                    onClick = { navController.navigate("wg/list") },
                )

                SettingSectionHeader("Other proxies")
                ProxyStatusCard(
                    label = "SOCKS5",
                    value = proxyDetails.socks5,
                    onClick = { navController.navigate("proxy/socks5") },
                )
                ProxyStatusCard(
                    label = "HTTP",
                    value = proxyDetails.http,
                    onClick = { navController.navigate("proxy/http") },
                )
                ProxyStatusCard(
                    label = "Orbot",
                    value = if (proxyDetails.orbot) "Active" else null,
                    onClick = null,
                )

                Spacer(Modifier.height(TvSpacing.SectionGap))
                Text(
                    text = "Select RPN to manage your locations, bypass apps, and subscription. Select WireGuard to add or manage tunnels. Select SOCKS5 or HTTP to edit proxy credentials.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 24.dp),
                )
            }
        }
    }
}

private data class ProxyDetails(
    val socks5: String? = null,
    val http: String? = null,
    val orbot: Boolean = false,
    val wgSummary: String? = null,
)

// "2 active · Home, Work" / "+3 more" once names exceed the cap;
// "Inactive" when tunnels exist but none are active; null (renders
// "Not configured") when no tunnels are set up.
private const val WG_SUMMARY_NAME_CAP = 3

private fun summarizeActiveWgs(active: List<String>, tunnelCount: Int): String? {
    if (tunnelCount == 0) return null
    if (active.isEmpty()) return "Inactive"
    val shown = active.take(WG_SUMMARY_NAME_CAP).joinToString(", ")
    val more = if (active.size > WG_SUMMARY_NAME_CAP) {
        " +${active.size - WG_SUMMARY_NAME_CAP} more"
    } else {
        ""
    }
    return "${active.size} active · $shown$more"
}

// Same three-state resolution as the phone's displayRpnUi(), without
// the string resources (TV convention is hardcoded English).
private suspend fun rpnStatusValue(): String {
    val isEnabled = RpnProxyManager.isRpnEnabled()
    val hasValidSub = RpnProxyManager.hasValidSubscription()
    val isActive = RpnProxyManager.isRpnActive()
    return when {
        isEnabled && isActive -> {
            val ccs = RpnProxyManager.getSelectedCCs()
                .map { it.city.capitalizeWords() }
                .filter { it.isNotBlank() }
            if (ccs.isNotEmpty()) {
                "Active · ${ccs.take(6).joinToString(", ")}"
            } else {
                "Active · RPN"
            }
        }
        isEnabled || hasValidSub -> "RPN"
        else -> "Subscribe"
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ProxyStatusCard(label: String, value: String?, onClick: (() -> Unit)?) {
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier.padding(horizontal = TvSpacing.ContentHorizontal, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.width(110.dp),
            )
            Text(
                text = value ?: "Not configured",
                color = if (value != null) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = TvSurfaceStyles.interactiveShape(),
            colors = TvSurfaceStyles.rowColors(),
            border = TvSurfaceStyles.interactiveBorder(),
            modifier = Modifier.fillMaxWidth(),
        ) { content() }
    } else {
        Surface(
            shape = TvShapes.Small,
            colors = androidx.tv.material3.SurfaceDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
            border = TvSurfaceStyles.cardBorder(TvShapes.Small),
            modifier = Modifier.fillMaxWidth(),
        ) { content() }
    }
}
