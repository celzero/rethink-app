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

import android.content.Context
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Http
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.VpnLock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.tv.ui.common.SettingSectionHeader
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.TvStatusDot
import com.celzero.bravedns.tv.ui.nav.TvPaidRoutes
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSizes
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
    val context = LocalContext.current
    val appConfig = koinInject<AppConfig>()
    val rpnVisible = remember { TvPaidRoutes.isInstalled && !Utilities.isFdroidFlavour() }
    val backStackEntry = navController.currentBackStackEntryAsState().value

    val proxyDetails by produceState(initialValue = ProxyDetails(), backStackEntry) {
        value = withContext(Dispatchers.IO) {
            val tunnels = loadTunnels()
            val s5Enabled = appConfig.isCustomSocks5Enabled()
            val s5 = if (s5Enabled) {
                appConfig.getSocks5ProxyDetails()?.let {
                    context.getString(R.string.tv_proxy_active_ip_port_fmt, it.proxyIP, it.proxyPort)
                }
            } else {
                appConfig.getSocks5ProxyDetails()
                    ?.takeIf { !it.proxyIP.isNullOrBlank() && it.proxyPort > 0 }
                    ?.let {
                        context.getString(
                            R.string.tv_proxy_inactive_ip_port_fmt,
                            it.proxyIP,
                            it.proxyPort,
                        )
                    }
            }
            val httpSummary = formatHttpProxySummary(appConfig.getHttpProxyDetails())
            val httpEnabled = appConfig.isCustomHttpProxyEnabled()
            val http = if (httpEnabled) {
                httpSummary?.let { context.getString(R.string.tv_proxy_active_endpoint_fmt, it) }
            } else {
                httpSummary?.let { context.getString(R.string.tv_proxy_inactive_endpoint_fmt, it) }
            }
            val activeWgs = tunnels.filter { it.isActive }
                .map { it.name.ifBlank { context.getString(R.string.tv_wg_tunnel_fallback_fmt, it.id) } }
            ProxyDetails(
                socks5 = s5,
                socks5Active = s5 != null && s5Enabled,
                http = http,
                httpActive = http != null && httpEnabled,
                orbot = appConfig.isOrbotProxyEnabled(),
                wgSummary = summarizeActiveWgs(
                    context = context,
                    active = activeWgs,
                    tunnelCount = tunnels.size,
                ),
                wgActive = activeWgs.isNotEmpty(),
            )
        }
    }

    val rpnSubState by RpnProxyManager.collectSubscriptionState()
        .collectAsState(initial = RpnProxyManager.getSubscriptionState())
    val initialRpnStatus = RpnStatusUi(
        label = stringResource(R.string.subscribe_title),
        isActive = false,
    )
    val rpnStatus by produceState(initialValue = initialRpnStatus, backStackEntry, rpnVisible, rpnSubState) {
        if (!rpnVisible) return@produceState
        value = withContext(Dispatchers.IO) { rpnStatusValue(context) }
    }

    TvScreenScaffold(
        title = stringResource(R.string.settings_proxy_header),
        subtitle = stringResource(
            if (rpnVisible) R.string.tv_proxy_subtitle_rpn else R.string.tv_proxy_subtitle_no_rpn,
        ),
        compactHeader = true,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 960.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(TvSpacing.RowGap),
            ) {
                if (rpnVisible) {
                    SettingSectionHeader(stringResource(R.string.rpn_title))
                    ProxyStatusCard(
                        icon = painterResource(R.drawable.tv_rail_rpn),
                        accent = TvColors.OnPrimaryContainer,
                        accentContainer = TvColors.PrimaryContainer,
                        label = stringResource(R.string.rpn_title),
                        value = rpnStatus.label,
                        isActive = rpnStatus.isActive,
                        onClick = { navController.navigate("rpn") },
                    )
                }

                SettingSectionHeader(stringResource(R.string.lbl_wireguard))
                ProxyStatusCard(
                    icon = Icons.Filled.VpnKey,
                    accent = TvColors.OnSecondaryContainer,
                    accentContainer = TvColors.SecondaryContainer,
                    label = stringResource(R.string.lbl_wireguard),
                    value = proxyDetails.wgSummary,
                    isActive = proxyDetails.wgActive,
                    onClick = { navController.navigate("wg/list") },
                )

                SettingSectionHeader(stringResource(R.string.tv_proxy_section_other))
                ProxyStatusCard(
                    icon = Icons.Filled.Lan,
                    accent = TvColors.OnTertiaryContainer,
                    accentContainer = TvColors.TertiaryContainer,
                    label = stringResource(R.string.lbl_socks5),
                    value = proxyDetails.socks5,
                    isActive = proxyDetails.socks5Active,
                    onClick = { navController.navigate("proxy/socks5") },
                )
                ProxyStatusCard(
                    icon = Icons.Filled.Http,
                    accent = TvColors.OnTertiaryContainer,
                    accentContainer = TvColors.TertiaryContainer,
                    label = stringResource(R.string.lbl_http),
                    value = proxyDetails.http,
                    isActive = proxyDetails.httpActive,
                    onClick = { navController.navigate("proxy/http") },
                )
                ProxyStatusCard(
                    icon = Icons.Filled.VpnLock,
                    accent = MaterialTheme.colorScheme.onSurfaceVariant,
                    accentContainer = TvColors.SurfaceContainerHighest,
                    label = stringResource(R.string.orbot),
                    value = if (proxyDetails.orbot) stringResource(R.string.lbl_active) else null,
                    isActive = proxyDetails.orbot,
                    onClick = null,
                )

                Spacer(Modifier.height(TvSpacing.SectionGap))
                val hintText = stringResource(R.string.tv_proxy_hint_rpn)
                Text(
                    text = hintText,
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
    val socks5Active: Boolean = false,
    val http: String? = null,
    val httpActive: Boolean = false,
    val orbot: Boolean = false,
    val wgSummary: String? = null,
    val wgActive: Boolean = false,
)

private data class RpnStatusUi(
    val label: String,
    val isActive: Boolean,
)

// "2 active · Home, Work" / "+3 more" once names exceed the cap;
// "Inactive" when tunnels exist but none are active; null (renders
// "Not configured") when no tunnels are set up.
private const val WG_SUMMARY_NAME_CAP = 3

private fun summarizeActiveWgs(
    context: Context,
    active: List<String>,
    tunnelCount: Int,
): String? {
    if (tunnelCount == 0) return null
    if (active.isEmpty()) return context.getString(R.string.lbl_inactive)
    val shown = active.take(WG_SUMMARY_NAME_CAP).joinToString(", ")
    val more = if (active.size > WG_SUMMARY_NAME_CAP) {
        context.getString(R.string.tv_proxy_wg_more_fmt, active.size - WG_SUMMARY_NAME_CAP)
    } else {
        ""
    }
    return context.getString(R.string.tv_proxy_wg_active_fmt, active.size, shown, more)
}

// Same three-state resolution as the phone's displayRpnUi().
private suspend fun rpnStatusValue(context: Context): RpnStatusUi {
    val isEnabled = RpnProxyManager.isRpnEnabled()
    val hasValidSub = RpnProxyManager.hasValidSubscription()
    val isActive = RpnProxyManager.isRpnActive()
    return when {
        isEnabled && isActive -> {
            val ccs = RpnProxyManager.getSelectedCCs()
                .map { it.city.capitalizeWords() }
                .filter { it.isNotBlank() }
            val label = if (ccs.isNotEmpty()) {
                context.getString(
                    R.string.tv_proxy_active_endpoint_fmt,
                    ccs.take(6).joinToString(", "),
                )
            } else {
                context.getString(R.string.tv_proxy_rpn_active_fallback)
            }
            RpnStatusUi(label = label, isActive = true)
        }
        isEnabled || hasValidSub -> RpnStatusUi(
            label = context.getString(R.string.rpn_title),
            isActive = false,
        )
        else -> RpnStatusUi(
            label = context.getString(R.string.subscribe_title),
            isActive = false,
        )
    }
}

@Composable
internal fun ProxyStatusCard(
    icon: ImageVector,
    accent: Color,
    accentContainer: Color,
    label: String,
    value: String?,
    isActive: Boolean,
    onClick: (() -> Unit)?,
) {
    ProxyStatusCardBody(
        accentContainer = accentContainer,
        label = label,
        value = value,
        isActive = isActive,
        onClick = onClick,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(TvSizes.LeadingIcon),
        )
    }
}

@Composable
private fun ProxyStatusCard(
    icon: Painter,
    accent: Color,
    accentContainer: Color,
    label: String,
    value: String?,
    isActive: Boolean,
    onClick: (() -> Unit)?,
) {
    ProxyStatusCardBody(
        accentContainer = accentContainer,
        label = label,
        value = value,
        isActive = isActive,
        onClick = onClick,
    ) {
        Icon(
            painter = icon,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(TvSizes.LeadingIcon),
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ProxyStatusCardBody(
    accentContainer: Color,
    label: String,
    value: String?,
    isActive: Boolean,
    onClick: (() -> Unit)?,
    iconContent: @Composable () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val chevronOffset by animateDpAsState(
        targetValue = if (focused) 3.dp else 0.dp,
        animationSpec = TvMotion.quick(),
        label = "proxyCardChevron",
    )
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TvSpacing.ContentHorizontal, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(TvSizes.LeadingIconBadge)
                    .background(accentContainer, TvShapes.Medium),
                contentAlignment = Alignment.Center,
            ) {
                iconContent()
            }
            Spacer(Modifier.width(TvSpacing.IconTextGap))
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.width(120.dp),
            )
            TvStatusDot(
                color = if (isActive) TvColors.Success else TvColors.DisabledContent,
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = value ?: stringResource(R.string.tv_proxy_not_configured),
                color = when {
                    isActive -> MaterialTheme.colorScheme.onSurface
                    value != null -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (onClick != null) {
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
    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = TvSurfaceStyles.interactiveShape(),
            colors = TvSurfaceStyles.rowColors(),
            scale = TvSurfaceStyles.expressiveScale(),
            border = TvSurfaceStyles.interactiveBorder(),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused },
        ) { content() }
    } else {
        androidx.tv.material3.Surface(
            shape = TvShapes.Medium,
            colors = androidx.tv.material3.SurfaceDefaults.colors(
                containerColor = TvColors.SurfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
            border = TvSurfaceStyles.cardBorder(TvShapes.Medium),
            modifier = Modifier.fillMaxWidth(),
        ) { content() }
    }
}
