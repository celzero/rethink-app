/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.theme

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme as M3MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.data.DataUsageSummary
import com.celzero.bravedns.tv.ui.common.ActivitySlot
import com.celzero.bravedns.tv.ui.createTvComposeRule
import com.celzero.bravedns.tv.ui.home.HomeProxyStatus
import com.celzero.bravedns.tv.ui.home.NetworkActivitySection
import com.celzero.bravedns.tv.ui.home.ProtectionHero
import com.celzero.bravedns.tv.ui.home.ProtectionState
import com.celzero.bravedns.tv.ui.home.ShortcutsSection
import com.celzero.bravedns.tv.ui.home.TimeRange
import com.celzero.bravedns.tv.ui.nav.TvDestination
import com.celzero.bravedns.tv.ui.nav.TvNavShell
import com.celzero.bravedns.tv.ui.nav.tvComposable
import com.celzero.bravedns.tv.ui.nav.visibleTvDestinations
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class TvDesignSystemContractTest {

    @get:Rule
    val composeRule = createTvComposeRule()

    private fun srgbToLinear(c: Float): Double =
        if (c <= 0.04045f) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun relativeLuminance(color: Color): Double =
        0.2126 * srgbToLinear(color.red) +
            0.7152 * srgbToLinear(color.green) +
            0.0722 * srgbToLinear(color.blue)

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    @Test
    fun obsidianGraphitePaletteMeetsWcagContrastAndNeutralityContracts() {
        val neutralSurfaces = listOf(
            "Background" to TvColors.Background,
            "Surface" to TvColors.Surface,
            "SurfaceContainerLowest" to TvColors.SurfaceContainerLowest,
            "SurfaceContainerLow" to TvColors.SurfaceContainerLow,
            "SurfaceContainer" to TvColors.SurfaceContainer,
            "SurfaceContainerHigh" to TvColors.SurfaceContainerHigh,
            "SurfaceContainerHighest" to TvColors.SurfaceContainerHighest,
            "SurfaceSelected" to TvColors.SurfaceSelected,
            "SurfaceFocused" to TvColors.SurfaceFocused,
            "SurfacePressed" to TvColors.SurfacePressed,
        )

        neutralSurfaces.forEach { (name, surface) ->
            val spread = maxOf(surface.red, surface.green, surface.blue) -
                minOf(surface.red, surface.green, surface.blue)
            assertTrue("$name RGB spread ($spread) should stay neutral <= 0.06", spread <= 0.06f)
            assertTrue(
                "$name luminance (${relativeLuminance(surface)}) should avoid pure black smearing",
                relativeLuminance(surface) > 0.002,
            )
        }

        // Avoid pure-white glare on TV ink.
        assertNotEquals(Color.White, TvColors.OnSurface)
        assertTrue(TvColors.OnSurface.red < 1f || TvColors.OnSurface.green < 1f || TvColors.OnSurface.blue < 1f)

        val readableSurfaces = listOf(
            "Background" to TvColors.Background,
            "Surface" to TvColors.Surface,
            "SurfaceContainer" to TvColors.SurfaceContainer,
            "SurfaceContainerHigh" to TvColors.SurfaceContainerHigh,
            "SurfaceSelected" to TvColors.SurfaceSelected,
            "SurfaceFocused" to TvColors.SurfaceFocused,
        )

        readableSurfaces.forEach { (name, bg) ->
            val primaryInk = contrastRatio(TvColors.OnSurface, bg)
            assertTrue("OnSurface on $name contrast ($primaryInk) must be >= 10.0", primaryInk >= 10.0)
            val secondaryInk = contrastRatio(TvColors.OnSurfaceVariant, bg)
            assertTrue("OnSurfaceVariant on $name contrast ($secondaryInk) must be >= 4.5", secondaryInk >= 4.5)
        }

        assertTrue(contrastRatio(TvColors.OnPrimary, TvColors.Primary) >= 7.0)
        assertTrue(contrastRatio(TvColors.OnPrimaryBright, TvColors.PrimaryBright) >= 7.0)
        assertTrue(contrastRatio(TvColors.OnPrimaryContainer, TvColors.PrimaryContainer) >= 7.0)
        assertTrue(contrastRatio(TvColors.OnSuccessContainer, TvColors.SuccessContainer) >= 7.0)
        assertTrue(contrastRatio(TvColors.OnWarningContainer, TvColors.WarningContainer) >= 7.0)
        assertTrue(contrastRatio(TvColors.OnErrorContainer, TvColors.ErrorContainer) >= 7.0)
        assertTrue(contrastRatio(TvColors.FocusRing, TvColors.SurfaceFocused) >= 7.0)

        // Distinct depth/state steps.
        val distinctStates = setOf(
            TvColors.Background,
            TvColors.Surface,
            TvColors.SurfaceContainer,
            TvColors.SurfaceContainerHigh,
            TvColors.SurfaceSelected,
            TvColors.SurfaceFocused,
            TvColors.SurfacePressed,
        )
        assertEquals(7, distinctStates.size)
    }

    @OptIn(ExperimentalTvMaterial3Api::class)
    @Test
    fun themeDisablesColoredSurfaceTintGlowAndAsymmetricShapes() {
        var m3SurfaceTint: Color? = null
        var tvSurfaceTint: Color? = null

        composeRule.setContent {
            RethinkTvTheme {
                m3SurfaceTint = M3MaterialTheme.colorScheme.surfaceTint
                tvSurfaceTint = TvMaterialTheme.colorScheme.surfaceTint
            }
        }

        assertEquals(Color.Transparent, m3SurfaceTint)
        assertEquals(Color.Transparent, tvSurfaceTint)
        assertEquals(0.dp, TvElevation.FocusGlow)
        assertEquals(Color.Transparent, TvColors.FocusGlowScrim)

        val heroBrush = TvGradients.hero()
        assertTrue(heroBrush is SolidColor && heroBrush.value == TvColors.SurfaceContainerHigh)
        val headerBrush = TvGradients.header()
        assertTrue(headerBrush is SolidColor && headerBrush.value == Color.Transparent)
        val accentBrush = TvGradients.heroAccent()
        assertTrue(accentBrush is SolidColor && accentBrush.value == Color.Transparent)

        val sampleSize = Size(400f, 200f)
        val density = Density(1f)
        listOf(TvShapes.Hero, TvShapes.Panel).forEach { shape ->
            val topStart = shape.topStart.toPx(sampleSize, density)
            val topEnd = shape.topEnd.toPx(sampleSize, density)
            val bottomEnd = shape.bottomEnd.toPx(sampleSize, density)
            val bottomStart = shape.bottomStart.toPx(sampleSize, density)
            assertEquals(topStart, topEnd, 0.01f)
            assertEquals(topEnd, bottomEnd, 0.01f)
            assertEquals(bottomEnd, bottomStart, 0.01f)
        }
        assertEquals(TvShapes.Medium, TvShapes.morphedFocusShape(TvShapes.Medium))
        assertEquals(TvShapes.Medium, TvShapes.morphedPressShape(TvShapes.Medium))
    }

    @Test
    fun navigationRailDistinguishesSelectedFocusedAndUnfocusedStatesAt720p() {
        assertNavigationRailStates("w960dp-h540dp-land-television-tvdpi")
    }

    @Test
    fun navigationRailDistinguishesSelectedFocusedAndUnfocusedStatesAt1080p() {
        assertNavigationRailStates("w960dp-h540dp-land-television-xhdpi")
    }

    private fun assertNavigationRailStates(qualifier: String) {
        RuntimeEnvironment.setQualifiers(qualifier)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val destinations = visibleTvDestinations(paidVisible = true)
        lateinit var focusManager: FocusManager

        composeRule.setContent {
            focusManager = LocalFocusManager.current
            val navController = rememberNavController()
            val homeFocus = remember { FocusRequester() }
            TvNavShell(
                navController = navController,
                destinations = destinations,
                tunnelOn = true,
                isPaused = false,
                reducedMotion = true,
            ) {
                tvComposable(TvDestination.Home.route) {
                    LaunchedEffect(Unit) { runCatching { homeFocus.requestFocus() } }
                    Button(onClick = {}, modifier = Modifier.focusRequester(homeFocus)) {
                        Text("Home CTA")
                    }
                }
                tvComposable(TvDestination.Dns.route) {
                    Button(onClick = {}) { Text("DNS CTA") }
                }
                tvComposable(TvDestination.Rpn.route) { Text("RPN") }
                tvComposable(TvDestination.Firewall.route) { Text("Firewall") }
                tvComposable(TvDestination.Proxy.route) { Text("Proxy") }
                tvComposable(TvDestination.Logs.route) { Text("Logs") }
                tvComposable(TvDestination.Settings.route) { Text("Settings") }
            }
        }
        composeRule.waitForIdle()

        val homeRail = composeRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected) and
                hasClickAction() and
                hasText(context.getString(TvDestination.Home.labelRes)),
        )
        val dnsRail = composeRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected) and
                hasClickAction() and
                hasText(context.getString(TvDestination.Dns.labelRes)),
        )

        // Home is selected while content CTA holds D-pad focus.
        homeRail.assertIsDisplayed().assertIsSelected().assertIsNotFocused()
        dnsRail.assertIsDisplayed().assertIsNotSelected().assertIsNotFocused()

        // Click DNS on the rail: DNS becomes both selected and focused.
        dnsRail.performClick()
        composeRule.waitForIdle()
        dnsRail.assertIsSelected().assertIsFocused()
        homeRail.assertIsNotSelected().assertIsNotFocused()

        // Move focus right to content: DNS remains selected while losing focus.
        composeRule.runOnIdle { focusManager.moveFocus(FocusDirection.Right) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("DNS CTA").assertIsFocused()
        dnsRail.assertIsSelected().assertIsNotFocused()
    }

    @Test
    fun homeSectionsRenderCleanlyWithoutOverlapAt720p() {
        assertHomeSectionsLayout("w960dp-h540dp-land-television-tvdpi")
    }

    @Test
    fun homeSectionsRenderCleanlyWithoutOverlapAt1080p() {
        assertHomeSectionsLayout("w960dp-h540dp-land-television-xhdpi")
    }

    private fun assertHomeSectionsLayout(qualifier: String) {
        RuntimeEnvironment.setQualifiers(qualifier)
        composeRule.setContent {
            RethinkTvTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = TvSpacing.ScreenHorizontal, vertical = TvSpacing.ScreenVertical),
                    verticalArrangement = Arrangement.spacedBy(TvSpacing.SectionGap),
                ) {
                    ProtectionHero(
                        isOn = true,
                        isPaused = false,
                        pauseRemainingMs = 0L,
                        protectionState = ProtectionState.PROTECTED,
                        mode = AppConfig.BraveMode.DNS_FIREWALL,
                        connectedDns = "RDNS Plus",
                        dnsActive = true,
                        dnsStatusId = null,
                        dnsP50 = 18L,
                        blocklistCount = 4,
                        firewallActive = true,
                        proxyStatus = HomeProxyStatus(
                            value = "Connected",
                            detail = "WireGuard",
                            dotColor = TvColors.Success,
                        ),
                        onToggle = {},
                        onPauseDirect = {},
                        onAdjustPauseMs = {},
                        onResume = {},
                    )
                    ShortcutsSection(onNavigate = {})
                    NetworkActivitySection(
                        usage = DataUsageSummary(
                            totalDownload = 4_096L,
                            totalUpload = 2_048L,
                            connectionsCount = 12,
                            meteredDataUsage = 0L,
                        ),
                        blockedCount = 3L,
                        slots = List(10) { ActivitySlot(allowed = 5L, blocked = 1L) },
                        timeRange = TimeRange.M30,
                        onOpenLogs = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val stopBounds = composeRule.onNode(hasText("Stop protection") and hasClickAction())
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val dnsBounds = composeRule.onNode(hasText("DNS") and hasClickAction())
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val firewallBounds = composeRule.onNode(hasText("Firewall") and hasClickAction())
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val proxyBounds = composeRule.onNode(hasText("Proxy") and hasClickAction())
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val appsBounds = composeRule.onNode(hasText("Apps") and hasClickAction())
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot

        assertTrue(stopBounds.height > 0f && stopBounds.width > 0f)
        assertTrue(stopBounds.bottom < dnsBounds.top)
        assertTrue(dnsBounds.right < firewallBounds.left)
        assertTrue(firewallBounds.right < proxyBounds.left)
        assertTrue(proxyBounds.right < appsBounds.left)
    }
}
