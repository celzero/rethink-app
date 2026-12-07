/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.common

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Shield
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.tv.ui.theme.TvMotion
import com.celzero.bravedns.tv.ui.theme.TvShapes
import com.celzero.bravedns.tv.ui.theme.TvSpacing

private const val PREFS = "rethink_tv_ux"
private const val KEY_ONBOARDING_SEEN = "onboarding_seen"

/**
 * Returns `true` once on the very first launch of the TV UI and
 * `false` on every launch thereafter. Backed by a TV-only
 * [android.content.SharedPreferences] file so it doesn't pollute
 * upstream's [com.celzero.bravedns.service.PersistentState].
 */
@Composable
fun rememberOnboardingState(): OnboardingState {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    var seen by remember { mutableStateOf(prefs.getBoolean(KEY_ONBOARDING_SEEN, false)) }
    return remember(seen) {
        OnboardingState(
            shouldShow = !seen,
            markSeen = {
                seen = true
                prefs.edit().putBoolean(KEY_ONBOARDING_SEEN, true).apply()
            },
        )
    }
}

data class OnboardingState(
    val shouldShow: Boolean,
    val markSeen: () -> Unit,
)

/**
 * First-run Material You welcome banner with smooth vertical collapse animation.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun WelcomeBanner(state: OnboardingState) {
    AnimatedVisibility(
        visible = state.shouldShow,
        enter = expandVertically(animationSpec = TvMotion.spatial()) + fadeIn(animationSpec = TvMotion.quick()),
        exit = shrinkVertically(animationSpec = TvMotion.spatial()) + fadeOut(animationSpec = TvMotion.quick()),
    ) {
        Surface(
            shape = TvShapes.Large,
            colors = SurfaceDefaults.colors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
            border = Border(
                border = BorderStroke(1.dp, TvColors.Primary.copy(alpha = 0.42f)),
                shape = TvShapes.Large,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(
                    horizontal = TvSpacing.SectionGap,
                    vertical = TvSpacing.ContentVertical + 4.dp,
                ),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .background(TvColors.Primary.copy(alpha = 0.18f), TvShapes.Medium),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Shield,
                        contentDescription = null,
                        tint = TvColors.PrimaryBright,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Spacer(Modifier.width(TvSpacing.IconTextGap))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Welcome to Rethink TV",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Spacer(Modifier.height(TvSpacing.HeaderGap / 2))
                    Text(
                        text = "Start protection from the toggle below, then explore DNS, " +
                            "Firewall, Apps, and Proxy from the left rail. Logs and Stats " +
                            "populate once traffic flows through the tunnel.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.88f),
                    )
                }
                Spacer(Modifier.padding(start = TvSpacing.IconTextGap))
                TvButton(text = "Got it", onClick = state.markSeen)
            }
        }
    }
}
