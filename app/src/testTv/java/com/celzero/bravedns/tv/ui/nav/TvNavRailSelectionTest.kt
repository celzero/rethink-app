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

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import com.celzero.bravedns.tv.ui.createTvComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TvNavRailSelectionTest {

    @get:Rule
    val composeRule = createTvComposeRule()

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private fun railNode(dest: TvDestination) = composeRule.onNode(
        SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected) and
            hasClickAction() and
            hasText(context.getString(dest.labelRes)),
    )

    @Test
    fun parentDestinationForRouteResolvesAllParentsSubRoutesAndQueries() {
        assertEquals(TvDestination.Home, parentDestinationForRoute("home"))
        assertEquals(TvDestination.Home, parentDestinationForRoute("home?tab=1"))
        assertEquals(TvDestination.Rpn, parentDestinationForRoute("rpn"))
        assertEquals(TvDestination.Rpn, parentDestinationForRoute(TV_RPN_SERVERS_ROUTE))
        assertEquals(TvDestination.Rpn, parentDestinationForRoute(TV_RPN_CHECKOUT_PATTERN))
        assertEquals(TvDestination.Rpn, parentDestinationForRoute("proxy/rpn-bypass"))
        assertEquals(TvDestination.Rpn, parentDestinationForRoute("proxy/rpn-remote-service"))
        assertEquals(TvDestination.Dns, parentDestinationForRoute("dns"))
        assertEquals(TvDestination.Dns, parentDestinationForRoute("dns/doh/add?id=1"))
        assertEquals(TvDestination.Firewall, parentDestinationForRoute("firewall"))
        assertEquals(TvDestination.Firewall, parentDestinationForRoute("apps"))
        assertEquals(TvDestination.Firewall, parentDestinationForRoute("apps/101"))
        assertEquals(TvDestination.Firewall, parentDestinationForRoute("rules"))
        assertEquals(TvDestination.Firewall, parentDestinationForRoute("rules/add/domain?uid=0"))
        assertEquals(TvDestination.Proxy, parentDestinationForRoute("proxy"))
        assertEquals(TvDestination.Proxy, parentDestinationForRoute("wg/1"))
        assertEquals(TvDestination.Proxy, parentDestinationForRoute("proxy/socks5"))
        assertEquals(TvDestination.Logs, parentDestinationForRoute("logs"))
        assertEquals(TvDestination.Logs, parentDestinationForRoute("logs?query=foo"))
        assertEquals(TvDestination.Logs, parentDestinationForRoute("stats"))
        assertEquals(TvDestination.Logs, parentDestinationForRoute("stats/detail/ip/1.1.1.1"))
        assertEquals(TvDestination.Settings, parentDestinationForRoute("settings"))
        assertEquals(TvDestination.Settings, parentDestinationForRoute("settings/pause"))
        assertNull(parentDestinationForRoute(null))
        assertNull(parentDestinationForRoute("unknown/route"))
    }

    @Test
    fun isDestinationRootRouteRecognizesRpnRootsAndDirectRoots() {
        assertTrue(isDestinationRootRoute(TvDestination.Home, "home"))
        assertTrue(isDestinationRootRoute(TvDestination.Firewall, "firewall"))
        assertFalse(isDestinationRootRoute(TvDestination.Firewall, "apps"))
        assertTrue(isDestinationRootRoute(TvDestination.Rpn, "rpn"))
        assertTrue(isDestinationRootRoute(TvDestination.Rpn, TV_RPN_SERVERS_ROUTE))
        assertTrue(isDestinationRootRoute(TvDestination.Rpn, TV_RPN_CHECKOUT_PATTERN))
        assertFalse(isDestinationRootRoute(TvDestination.Rpn, "rpn/dashboard"))
        assertFalse(isDestinationRootRoute(TvDestination.Rpn, null))
    }

    @Test
    fun movingLeftIntoRailFromAnyDestinationFocusesSelectedItemNeverHome() {
        val destinations = visibleTvDestinations(paidVisible = true)
        lateinit var focusManager: FocusManager
        lateinit var navController: NavHostController

        composeRule.setContent {
            focusManager = LocalFocusManager.current
            navController = rememberNavController()
            val homeInitialFocus = remember { FocusRequester() }

            TvNavShell(
                navController = navController,
                destinations = destinations,
                tunnelOn = true,
                isPaused = false,
                reducedMotion = false,
            ) { hostNav ->
                tvComposable(TvDestination.Home.route) {
                    LaunchedEffect(Unit) { runCatching { homeInitialFocus.requestFocus() } }
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = {}, modifier = Modifier.focusRequester(homeInitialFocus)) {
                            Text("Home Primary")
                        }
                    }
                }
                tvComposable(TvDestination.Rpn.route) {
                    LaunchedEffect(Unit) {
                        hostNav.navigate(TV_RPN_SERVERS_ROUTE) {
                            popUpTo(TvDestination.Rpn.route) { inclusive = true }
                        }
                    }
                    Text("RPN Loading")
                }
                tvComposable(TV_RPN_SERVERS_ROUTE) {
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = {}) { Text("RPN Top Action") }
                    }
                }
                tvComposable(TvDestination.Dns.route) {
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = {}) { Text("DNS Top Action") }
                    }
                }
                tvComposable(TvDestination.Firewall.route) {
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = {}) { Text("Firewall Top Action") }
                    }
                }
                tvComposable(TvDestination.Proxy.route) {
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = {}) { Text("Proxy Top Action") }
                    }
                }
                tvComposable(TvDestination.Logs.route) {
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = {}) { Text("Logs Top Action") }
                    }
                }
                tvComposable(TvDestination.Settings.route) {
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = {}) { Text("Settings Top Action") }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val targets = listOf(
            TvDestination.Rpn to "RPN Top Action",
            TvDestination.Dns to "DNS Top Action",
            TvDestination.Firewall to "Firewall Top Action",
            TvDestination.Proxy to "Proxy Top Action",
            TvDestination.Logs to "Logs Top Action",
            TvDestination.Settings to "Settings Top Action",
        )

        targets.forEach { (dest, topButtonText) ->
            railNode(dest).performClick()
            composeRule.waitForIdle()
            railNode(dest).assertIsSelected().assertIsFocused()

            composeRule.runOnIdle { focusManager.moveFocus(FocusDirection.Right) }
            composeRule.waitForIdle()
            composeRule.onNodeWithTextCompat(topButtonText).assertIsFocused()

            composeRule.runOnIdle { focusManager.moveFocus(FocusDirection.Left) }
            composeRule.waitForIdle()
            railNode(dest).assertIsSelected().assertIsFocused()
            railNode(TvDestination.Home).assertIsNotSelected().assertIsNotFocused()
        }
    }

    @Test
    fun contentSubscreenForwardAndBackKeepFocusInContentAcrossExitAnimations() {
        val destinations = visibleTvDestinations(paidVisible = true)
        lateinit var focusManager: FocusManager
        lateinit var navController: NavHostController
        var backDispatcher: OnBackPressedDispatcher? = null

        composeRule.setContent {
            focusManager = LocalFocusManager.current
            navController = rememberNavController()
            backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            val homeInitialFocus = remember { FocusRequester() }

            TvNavShell(
                navController = navController,
                destinations = destinations,
                tunnelOn = true,
                isPaused = false,
                reducedMotion = false,
            ) { hostNav ->
                tvComposable(TvDestination.Home.route) {
                    LaunchedEffect(Unit) { runCatching { homeInitialFocus.requestFocus() } }
                    Button(onClick = {}, modifier = Modifier.focusRequester(homeInitialFocus)) {
                        Text("Home Primary")
                    }
                }
                tvComposable(TvDestination.Firewall.route) {
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = { hostNav.navigate(TvDestination.Apps.route) }) {
                            Text("Open Apps")
                        }
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = {}) { Text("Block UDP") }
                    }
                }
                tvComposable(TvDestination.Apps.route) {
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = {}) { Text("First App Row") }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        railNode(TvDestination.Firewall).performClick()
        composeRule.waitForIdle()
        railNode(TvDestination.Firewall).assertIsSelected().assertIsFocused()

        composeRule.runOnIdle {
            focusManager.moveFocus(FocusDirection.Right)
            focusManager.moveFocus(FocusDirection.Up)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTextCompat("Open Apps").assertIsFocused().performClick()
        composeRule.mainClock.advanceTimeBy(1200L)
        composeRule.waitForIdle()

        assertEquals(TvDestination.Apps.route, navController.currentBackStackEntry?.destination?.route)
        railNode(TvDestination.Firewall).assertIsSelected().assertIsNotFocused()
        railNode(TvDestination.Home).assertIsNotSelected().assertIsNotFocused()
        composeRule.onNodeWithTextCompat("First App Row").assertIsFocused()

        composeRule.runOnIdle { backDispatcher?.onBackPressed() }
        composeRule.mainClock.advanceTimeBy(1200L)
        composeRule.waitForIdle()

        assertEquals(TvDestination.Firewall.route, navController.currentBackStackEntry?.destination?.route)
        railNode(TvDestination.Firewall).assertIsSelected().assertIsNotFocused()
        railNode(TvDestination.Home).assertIsNotSelected().assertIsNotFocused()
        composeRule.onNodeWithTextCompat("Open Apps").assertIsFocused()
    }

    @Test
    fun rpnHubRedirectKeepsFocusOnRpnRailAndReselectIsNoop() {
        val destinations = visibleTvDestinations(paidVisible = true)
        lateinit var navController: NavHostController
        var hubLoadCount by mutableStateOf(0)

        composeRule.setContent {
            navController = rememberNavController()
            val homeInitialFocus = remember { FocusRequester() }

            TvNavShell(
                navController = navController,
                destinations = destinations,
                tunnelOn = false,
                isPaused = false,
                reducedMotion = false,
            ) { hostNav ->
                tvComposable(TvDestination.Home.route) {
                    LaunchedEffect(Unit) { runCatching { homeInitialFocus.requestFocus() } }
                    Button(onClick = {}, modifier = Modifier.focusRequester(homeInitialFocus)) {
                        Text("Home Primary")
                    }
                }
                tvComposable(TvDestination.Rpn.route) {
                    LaunchedEffect(Unit) {
                        hubLoadCount++
                        hostNav.navigate(TV_RPN_SERVERS_ROUTE) {
                            popUpTo(TvDestination.Rpn.route) { inclusive = true }
                        }
                    }
                    Text("RPN Loading")
                }
                tvComposable(TV_RPN_SERVERS_ROUTE) {
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = {}) { Text("RPN Locations") }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        railNode(TvDestination.Rpn).performClick()
        composeRule.mainClock.advanceTimeBy(1200L)
        composeRule.waitForIdle()

        assertEquals(1, hubLoadCount)
        assertEquals(TV_RPN_SERVERS_ROUTE, navController.currentBackStackEntry?.destination?.route)
        railNode(TvDestination.Rpn).assertIsSelected().assertIsFocused()
        railNode(TvDestination.Home).assertIsNotSelected().assertIsNotFocused()

        // Re-selecting RPN while already at rpn/servers must not reload RpnHubScreen.
        railNode(TvDestination.Rpn).performClick()
        composeRule.waitForIdle()
        assertEquals(1, hubLoadCount)
        assertEquals(TV_RPN_SERVERS_ROUTE, navController.currentBackStackEntry?.destination?.route)
        railNode(TvDestination.Rpn).assertIsSelected().assertIsFocused()
    }

    @Test
    fun crossTabProxyToRpnSupportsBackToProxyAndRailReturnToProxy() {
        val destinations = visibleTvDestinations(paidVisible = true)
        lateinit var focusManager: FocusManager
        lateinit var navController: NavHostController
        var backDispatcher: OnBackPressedDispatcher? = null

        composeRule.setContent {
            focusManager = LocalFocusManager.current
            navController = rememberNavController()
            backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            val homeInitialFocus = remember { FocusRequester() }

            TvNavShell(
                navController = navController,
                destinations = destinations,
                tunnelOn = true,
                isPaused = false,
                reducedMotion = false,
            ) { hostNav ->
                tvComposable(TvDestination.Home.route) {
                    LaunchedEffect(Unit) { runCatching { homeInitialFocus.requestFocus() } }
                    Button(onClick = {}, modifier = Modifier.focusRequester(homeInitialFocus)) {
                        Text("Home Primary")
                    }
                }
                tvComposable(TvDestination.Proxy.route) {
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = { hostNav.navigate(TvDestination.Rpn.route) }) {
                            Text("Open RPN From Proxy")
                        }
                    }
                }
                tvComposable(TvDestination.Rpn.route) {
                    LaunchedEffect(Unit) {
                        hostNav.navigate(TV_RPN_SERVERS_ROUTE) {
                            popUpTo(TvDestination.Rpn.route) { inclusive = true }
                        }
                    }
                    Text("RPN Loading")
                }
                tvComposable(TV_RPN_SERVERS_ROUTE) {
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = {}) { Text("RPN Server List") }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // 1. Go to Proxy via rail, enter Proxy content, and push RPN from Proxy card.
        railNode(TvDestination.Proxy).performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle { focusManager.moveFocus(FocusDirection.Right) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTextCompat("Open RPN From Proxy").performClick()
        composeRule.mainClock.advanceTimeBy(1200L)
        composeRule.waitForIdle()

        assertEquals(TV_RPN_SERVERS_ROUTE, navController.currentBackStackEntry?.destination?.route)
        railNode(TvDestination.Rpn).assertIsSelected()
        composeRule.onNodeWithTextCompat("RPN Server List").assertIsFocused()

        // 2. Clicking Proxy on the left rail must pop cleanly back to Proxy (not bounce back to RPN).
        railNode(TvDestination.Proxy).performClick()
        composeRule.mainClock.advanceTimeBy(1200L)
        composeRule.waitForIdle()

        assertEquals(TvDestination.Proxy.route, navController.currentBackStackEntry?.destination?.route)
        railNode(TvDestination.Proxy).assertIsSelected().assertIsFocused()

        // 3. Push RPN from Proxy again and verify Back also returns to Proxy with content focused.
        composeRule.runOnIdle { focusManager.moveFocus(FocusDirection.Right) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTextCompat("Open RPN From Proxy").performClick()
        composeRule.mainClock.advanceTimeBy(1200L)
        composeRule.waitForIdle()
        assertEquals(TV_RPN_SERVERS_ROUTE, navController.currentBackStackEntry?.destination?.route)

        composeRule.runOnIdle { backDispatcher?.onBackPressed() }
        composeRule.mainClock.advanceTimeBy(1200L)
        composeRule.waitForIdle()

        assertEquals(TvDestination.Proxy.route, navController.currentBackStackEntry?.destination?.route)
        railNode(TvDestination.Proxy).assertIsSelected().assertIsNotFocused()
        composeRule.onNodeWithTextCompat("Open RPN From Proxy").assertIsFocused()
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onNodeWithTextCompat(text: String) =
        onNode(hasText(text))
}
