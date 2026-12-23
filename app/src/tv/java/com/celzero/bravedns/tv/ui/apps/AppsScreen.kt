/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.apps

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.celzero.bravedns.R
import com.celzero.bravedns.database.AppInfo
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.tv.ui.common.Surface
import com.celzero.bravedns.tv.ui.common.TvScreenScaffold
import com.celzero.bravedns.tv.ui.common.rememberAsImmutableState
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing
import com.celzero.bravedns.tv.ui.theme.TvSurfaceStyles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * In-memory cache of rasterized [ImageBitmap] app icons keyed by `packageName@size`.
 * Eliminates repeated `PackageManager` IPC and main-thread adaptive icon rasterization
 * during D-pad scrolling across the Apps grid.
 */
private val appIconCache = LruCache<String, ImageBitmap>(192)

/**
 * Immutable snapshot of an [AppInfo] row, projected out of the upstream
 * mutate-in-place LiveData collection.
 */
internal data class AppRow(
    val uid: Int,
    val packageName: String,
    val appName: String,
    val isSystemApp: Boolean,
    val firewallStatus: FirewallManager.FirewallStatus,
    val connectionStatus: FirewallManager.ConnectionStatus,
    val appCategory: String,
    val isUnknownPackage: Boolean,
)

internal fun AppInfo.toRow() = AppRow(
    uid = uid,
    packageName = packageName,
    appName = appName,
    isSystemApp = isSystemApp,
    firewallStatus = FirewallManager.FirewallStatus.getStatus(firewallStatus),
    connectionStatus = FirewallManager.ConnectionStatus.getStatus(connectionStatus),
    appCategory = appCategory,
    isUnknownPackage = FirewallManager.isUnknownPackage(uid),
)

/**
 * Apps destination — per-app firewall rules at-a-glance.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun AppsScreen(navController: NavController? = null) {
    val rows by rememberAsImmutableState(
        liveData = FirewallManager.getApplistObserver(),
        initial = emptyList<AppRow>(),
    ) { apps ->
        apps.orEmpty()
            .map { it.toRow() }
            .sortedWith(
                compareBy({ it.isSystemApp }, { it.appName.lowercase() }),
            )
    }

    TvScreenScaffold(
        title = stringResource(R.string.apps_info_title),
        subtitle = if (rows.isEmpty()) {
            stringResource(R.string.tv_apps_discovering)
        } else {
            stringResource(
                R.string.tv_apps_subtitle_fmt,
                rows.count { !it.isSystemApp },
                rows.count { it.isSystemApp },
            )
        },
    ) {
        if (rows.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 40.dp),
                contentAlignment = Alignment.TopCenter,
            ) {
                Text(
                    text = stringResource(R.string.tv_apps_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@TvScreenScaffold
        }

        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 260.dp),
            verticalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
            horizontalArrangement = Arrangement.spacedBy(TvSpacing.CardGap),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 32.dp, end = 24.dp),
        ) {
            items(
                items = rows,
                key = { it.uid.toString() + "/" + it.packageName },
                contentType = { "app_card" },
            ) { row ->
                AppCard(
                    row = row,
                    onClick = {
                        navController?.navigate("apps/${row.uid}")
                    },
                )
            }
        }
    }
}

/**
 * One focusable card in the apps grid.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AppCard(row: AppRow, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = TvSurfaceStyles.interactiveShape(shape = TvShapes.Large),
        colors = TvSurfaceStyles.rowColors(),
        scale = TvSurfaceStyles.expressiveScale(),
        border = TvSurfaceStyles.interactiveBorder(shape = TvShapes.Large),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 114.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(packageName = row.packageName, size = 56)
            Spacer(Modifier.width(TvSpacing.GroupGap))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = row.appName.ifBlank { row.packageName },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = row.packageName,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                StatusPill(row.firewallStatus, row.connectionStatus)
            }
        }
    }
}

/**
 * One-word status pill summarising the (FirewallStatus, ConnectionStatus) pair.
 */
@Composable
internal fun StatusPill(
    firewallStatus: FirewallManager.FirewallStatus,
    connectionStatus: FirewallManager.ConnectionStatus,
) {
    val context = LocalContext.current
    val (label, container, content) = pillFor(firewallStatus, connectionStatus, context)
    Box(
        modifier = Modifier
            .background(container, TvShapes.ExtraSmall)
            .border(1.dp, content.copy(alpha = 0.24f), TvShapes.ExtraSmall)
            .padding(horizontal = 10.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            color = content,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/** Container/content color pair for one status pill, from the TV palette. */
internal data class StatusPillStyle(
    val label: String,
    val container: Color,
    val content: Color,
)

internal fun pillFor(
    firewallStatus: FirewallManager.FirewallStatus,
    connectionStatus: FirewallManager.ConnectionStatus,
    context: android.content.Context? = null,
): StatusPillStyle {
    fun txt(resId: Int, fallback: String): String = context?.getString(resId) ?: fallback
    return when (firewallStatus) {
        FirewallManager.FirewallStatus.BYPASS_UNIVERSAL -> StatusPillStyle(
            txt(R.string.bypass_universal, "Bypass Universal"),
            TvColors.WarningContainer,
            TvColors.OnWarningContainer,
        )
        FirewallManager.FirewallStatus.BYPASS_DNS_FIREWALL -> StatusPillStyle(
            txt(R.string.tv_app_rule_bypass_dns_fw_short, "Bypass DNS & FW"),
            TvColors.SecondaryContainer,
            TvColors.OnSecondaryContainer,
        )
        FirewallManager.FirewallStatus.EXCLUDE -> StatusPillStyle(
            txt(R.string.fapps_firewall_filter_excluded, "Excluded"),
            TvColors.SurfaceContainerHighest,
            TvColors.OnSurfaceVariant,
        )
        FirewallManager.FirewallStatus.ISOLATE -> StatusPillStyle(
            txt(R.string.fapps_firewall_filter_isolate, "Isolated"),
            TvColors.TertiaryContainer,
            TvColors.OnTertiaryContainer,
        )
        FirewallManager.FirewallStatus.NONE -> when (connectionStatus) {
            FirewallManager.ConnectionStatus.ALLOW -> StatusPillStyle(
                txt(R.string.allow, "Allow"),
                TvColors.SuccessContainer,
                TvColors.OnSuccessContainer,
            )
            FirewallManager.ConnectionStatus.BOTH -> StatusPillStyle(
                txt(R.string.block, "Block"),
                TvColors.ErrorContainer,
                TvColors.OnErrorContainer,
            )
            FirewallManager.ConnectionStatus.METERED -> StatusPillStyle(
                txt(R.string.fapps_metered_block_dialog_title, "Block metered"),
                TvColors.ErrorContainer,
                TvColors.OnErrorContainer,
            )
            FirewallManager.ConnectionStatus.UNMETERED -> StatusPillStyle(
                txt(R.string.tv_app_conn_block_wifi, "Block Wi-Fi"),
                TvColors.ErrorContainer,
                TvColors.OnErrorContainer,
            )
        }
    }
}

/**
 * Loads & rasterizes the app icon completely off the main thread and
 * memoizes the [ImageBitmap] in [appIconCache].
 */
@Composable
internal fun AppIcon(packageName: String, size: Int) {
    val context = LocalContext.current
    val cacheKey = remember(packageName, size) { "$packageName@$size" }
    val cachedSync = remember(cacheKey) { appIconCache.get(cacheKey) }
    val imageBitmap by produceState<ImageBitmap?>(initialValue = cachedSync, cacheKey) {
        if (value != null) return@produceState
        value = withContext(Dispatchers.IO) {
            appIconCache.get(cacheKey)?.let { return@withContext it }
            val loaded = runCatching {
                context.packageManager
                    .getApplicationIcon(packageName)
                    .toSafeBitmap(size)
                    ?.asImageBitmap()
            }.getOrNull()
            if (loaded != null) {
                appIconCache.put(cacheKey, loaded)
            }
            loaded
        }
    }

    val sizeDp = size.dp
    Box(
        modifier = Modifier
            .size(sizeDp)
            .clip(TvShapes.Medium)
            .background(TvColors.SurfaceContainerHighest, TvShapes.Medium)
            .border(1.dp, TvColors.BorderVariant, TvShapes.Medium),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = imageBitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = packageName,
                modifier = Modifier.size(sizeDp),
            )
        } else {
            Icon(
                imageVector = Icons.Filled.Android,
                contentDescription = packageName,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size((size * 0.6f).dp),
            )
        }
    }
}

/**
 * Drawable -> Bitmap helper bounded to target pixel dimensions so large
 * vector/adaptive icons do not allocate oversized bitmaps.
 */
private fun Drawable.toSafeBitmap(sizeDp: Int): Bitmap? = try {
    val targetPx = (sizeDp * 2).coerceAtLeast(64)
    when (this) {
        is BitmapDrawable -> bitmap
        else -> {
            val w = intrinsicWidth.takeIf { it in 1..256 } ?: targetPx
            val h = intrinsicHeight.takeIf { it in 1..256 } ?: targetPx
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            setBounds(0, 0, canvas.width, canvas.height)
            draw(canvas)
            bmp
        }
    }
} catch (_: Throwable) {
    null
}
