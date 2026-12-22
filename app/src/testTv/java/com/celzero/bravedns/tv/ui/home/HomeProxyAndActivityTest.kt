package com.celzero.bravedns.tv.ui.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.data.DataUsageSummary
import com.celzero.bravedns.tv.ui.common.ActivitySlot
import com.celzero.bravedns.tv.ui.createTvComposeRule
import com.celzero.bravedns.tv.ui.nav.TvDestination
import com.celzero.bravedns.tv.ui.nav.parentDestinationForRoute
import com.celzero.bravedns.tv.ui.nav.visibleTvDestinations
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import com.celzero.bravedns.tv.ui.theme.TvColors
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HomeProxyAndActivityTest {

    @get:Rule
    val composeRule = createTvComposeRule()

    @Test
    fun rpnActiveReportsConnectedInsteadOfStandby() {
        val status = resolveHomeProxyStatus(
            isOn = true,
            isPaused = false,
            snapshot = ProxyRuntimeSnapshot(
                rpnActive = true,
                rpnSubscribed = true,
                rpnLocations = listOf("US", "DE", "JP"),
            ),
            legacyProxyName = "",
        )
        assertEquals("Connected", status.value)
        assertEquals("RPN (US, DE +1)", status.detail)
        assertEquals(TvColors.Success, status.dotColor)
    }

    @Test
    fun rpnActiveWithoutSelectedLocationsShowsRpnConnected() {
        val status = resolveHomeProxyStatus(
            isOn = true,
            isPaused = false,
            snapshot = ProxyRuntimeSnapshot(
                rpnActive = true,
                rpnSubscribed = true,
                rpnLocations = emptyList(),
            ),
        )
        assertEquals("Connected", status.value)
        assertEquals("RPN", status.detail)
        assertEquals(TvColors.Success, status.dotColor)
    }

    @Test
    fun combinedRpnWireGuardAndCustomProxiesFormatCleanly() {
        val status = resolveHomeProxyStatus(
            isOn = true,
            isPaused = false,
            snapshot = ProxyRuntimeSnapshot(
                rpnActive = true,
                rpnLocations = listOf("SG"),
                wgNames = listOf("mullvad-se"),
                socks5Active = true,
                httpActive = true,
                orbotActive = true,
            ),
        )
        assertEquals("Connected", status.value)
        assertEquals("RPN (SG) · mullvad-se · SOCKS5 · HTTP · Orbot", status.detail)
        assertEquals(TvColors.Success, status.dotColor)
    }

    @Test
    fun customProxyOnlyUsesInfoDotColor() {
        val status = resolveHomeProxyStatus(
            isOn = true,
            isPaused = false,
            snapshot = ProxyRuntimeSnapshot(socks5Active = true),
        )
        assertEquals("Connected", status.value)
        assertEquals("SOCKS5", status.detail)
        assertEquals(TvColors.Info, status.dotColor)
    }

    @Test
    fun subscribedButInactiveRpnReportsStopped() {
        val status = resolveHomeProxyStatus(
            isOn = true,
            isPaused = false,
            snapshot = ProxyRuntimeSnapshot(
                rpnActive = false,
                rpnSubscribed = true,
            ),
        )
        assertEquals("Stopped", status.value)
        assertEquals("RPN", status.detail)
        assertEquals(TvColors.DisabledContent, status.dotColor)
    }

    @Test
    fun expiredRpnReportsExpired() {
        val status = resolveHomeProxyStatus(
            isOn = true,
            isPaused = false,
            snapshot = ProxyRuntimeSnapshot(
                rpnActive = false,
                rpnSubscribed = false,
                rpnExpired = true,
            ),
        )
        assertEquals("Expired", status.value)
        assertEquals("RPN", status.detail)
        assertEquals(TvColors.Error, status.dotColor)
        assertEquals(R.string.lbl_expired, status.valueRes)
    }

    @Test
    fun pausedTunnelReportsPausedWhenProxyConfiguredAndStandbyOtherwise() {
        val pausedWithRpn = resolveHomeProxyStatus(
            isOn = true,
            isPaused = true,
            snapshot = ProxyRuntimeSnapshot(rpnActive = true, rpnLocations = listOf("NL")),
        )
        assertEquals("Paused", pausedWithRpn.value)
        assertEquals("RPN (NL)", pausedWithRpn.detail)
        assertEquals(TvColors.Warning, pausedWithRpn.dotColor)

        val pausedWithoutProxy = resolveHomeProxyStatus(
            isOn = true,
            isPaused = true,
            snapshot = ProxyRuntimeSnapshot(),
        )
        assertEquals("Standby", pausedWithoutProxy.value)
        assertNull(pausedWithoutProxy.detail)
        assertEquals(TvColors.DisabledContent, pausedWithoutProxy.dotColor)
    }

    @Test
    fun tunnelOffAlwaysReportsStandby() {
        val status = resolveHomeProxyStatus(
            isOn = false,
            isPaused = false,
            snapshot = ProxyRuntimeSnapshot(rpnActive = true, wgNames = listOf("wg0")),
        )
        assertEquals("Standby", status.value)
        assertNull(status.detail)
        assertEquals(TvColors.DisabledContent, status.dotColor)
    }

    @Test
    fun networkActivitySectionRemovesDropdownChevronAndOpensLogsOnClick() {
        var openedLogs = 0
        composeRule.setContent {
            RethinkTvTheme {
                NetworkActivitySection(
                    usage = DataUsageSummary(
                        totalDownload = 2048L,
                        totalUpload = 1024L,
                        connectionsCount = 15,
                        meteredDataUsage = 0L,
                    ),
                    blockedCount = 12L,
                    slots = List(10) { ActivitySlot(allowed = 4L, blocked = 1L) },
                    timeRange = TimeRange.M30,
                    onOpenLogs = { openedLogs++ },
                )
            }
        }

        composeRule.onNodeWithText("Network activity").assertIsDisplayed()
        composeRule.onNodeWithText("Last 30 minutes").assertIsDisplayed()
        assertEquals(
            0,
            composeRule.onAllNodesWithText("▾", substring = true).fetchSemanticsNodes().size,
        )

        composeRule.onNodeWithText("Network activity").performClick()
        assertEquals(1, openedLogs)
    }

    @Test
    fun shortcutsSectionRendersAllFourDestinationsAndDispatchesNavigation() {
        val visited = mutableListOf<TvDestination>()
        composeRule.setContent {
            RethinkTvTheme {
                ShortcutsSection(onNavigate = { visited.add(it) })
            }
        }

        composeRule.onNodeWithText("DNS").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Firewall").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Proxy").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Apps").assertIsDisplayed().performClick()

        assertEquals(
            listOf(
                TvDestination.Dns,
                TvDestination.Firewall,
                TvDestination.Proxy,
                TvDestination.Apps,
            ),
            visited,
        )
    }

    @Test
    fun pauseAdjustPillHonorsEnabledState() {
        var minusClicks = 0
        var plusClicks = 0
        composeRule.setContent {
            RethinkTvTheme {
                androidx.compose.foundation.layout.Row {
                    PauseAdjustPill(label = "−1m", enabled = false, onClick = { minusClicks++ })
                    PauseAdjustPill(label = "+1m", enabled = true, onClick = { plusClicks++ })
                }
            }
        }

        composeRule.onNodeWithText("−1m").performClick()
        composeRule.onNodeWithText("+1m").performClick()
        assertEquals(0, minusClicks)
        assertTrue(plusClicks == 1)
    }

    @Test
    fun pausedHeroKeepsStopResumeAndAdjustButtonsAlignedOnOneLine() {
        composeRule.setContent {
            RethinkTvTheme {
                Box(modifier = Modifier.width(635.dp)) {
                    ProtectionHero(
                        isOn = true,
                        isPaused = true,
                        pauseRemainingMs = 15L * 60_000L,
                        protectionState = ProtectionState.PAUSED,
                        mode = AppConfig.BraveMode.DNS_FIREWALL,
                        connectedDns = "RDNS Plus",
                        dnsActive = false,
                        dnsStatusId = null,
                        dnsP50 = null,
                        blocklistCount = 0,
                        firewallActive = false,
                        proxyStatus = HomeProxyStatus(
                            value = "Standby",
                            detail = null,
                            dotColor = TvColors.DisabledContent,
                        ),
                        onToggle = {},
                        onPauseDirect = {},
                        onAdjustPauseMs = {},
                        onResume = {},
                    )
                }
            }
        }

        val stopBounds = composeRule.onNodeWithText("Stop protection")
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val resumeBounds = composeRule.onNodeWithText("Resume")
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val minusBounds = composeRule.onNodeWithText("−1m")
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val plusBounds = composeRule.onNodeWithText("+1m")
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot

        val stopCenterY = (stopBounds.top + stopBounds.bottom) / 2f
        val resumeCenterY = (resumeBounds.top + resumeBounds.bottom) / 2f
        val minusCenterY = (minusBounds.top + minusBounds.bottom) / 2f
        val plusCenterY = (plusBounds.top + plusBounds.bottom) / 2f

        assertTrue("Expected Resume to stay on the same row as Stop protection", abs(stopCenterY - resumeCenterY) <= 2f)
        assertTrue("Expected -1m to stay on the same row as Resume", abs(resumeCenterY - minusCenterY) <= 2f)
        assertTrue("Expected +1m to align vertically with -1m", abs(minusCenterY - plusCenterY) <= 2f)

        assertTrue(
            "Expected strict left-to-right non-overlapping order: stop=${stopBounds.right}, resume=${resumeBounds.left}, minus=${minusBounds.left}, plus=${plusBounds.left}",
            stopBounds.right < resumeBounds.left &&
                resumeBounds.right < minusBounds.left &&
                minusBounds.right < plusBounds.left,
        )

        assertTrue(
            "Expected -1m and +1m to match in height (${minusBounds.height} vs ${plusBounds.height})",
            abs(minusBounds.height - plusBounds.height) <= 1f,
        )
        assertTrue(
            "Expected -1m and +1m to match in width (${minusBounds.width} vs ${plusBounds.width})",
            abs(minusBounds.width - plusBounds.width) <= 1f,
        )

        val stopTextBounds = composeRule.onNodeWithText("Stop protection", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val resumeTextBounds = composeRule.onNodeWithText("Resume", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val minusTextBounds = composeRule.onNodeWithText("−1m", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val plusTextBounds = composeRule.onNodeWithText("+1m", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot

        val stopTextCenterY = (stopTextBounds.top + stopTextBounds.bottom) / 2f
        val resumeTextCenterY = (resumeTextBounds.top + resumeTextBounds.bottom) / 2f
        val minusTextCenterY = (minusTextBounds.top + minusTextBounds.bottom) / 2f
        val plusTextCenterY = (plusTextBounds.top + plusTextBounds.bottom) / 2f

        assertTrue("Expected Stop protection label vertically centered ($stopTextCenterY vs $stopCenterY)", abs(stopCenterY - stopTextCenterY) <= 1.5f)
        assertTrue("Expected Resume label vertically centered ($resumeTextCenterY vs $resumeCenterY)", abs(resumeCenterY - resumeTextCenterY) <= 1.5f)
        assertTrue("Expected -1m label vertically centered ($minusTextCenterY vs $minusCenterY)", abs(minusCenterY - minusTextCenterY) <= 1.5f)
        assertTrue("Expected +1m label vertically centered ($plusTextCenterY vs $plusCenterY)", abs(plusCenterY - plusTextCenterY) <= 1.5f)

        val minusCenterX = (minusBounds.left + minusBounds.right) / 2f
        val minusTextCenterX = (minusTextBounds.left + minusTextBounds.right) / 2f
        val plusCenterX = (plusBounds.left + plusBounds.right) / 2f
        val plusTextCenterX = (plusTextBounds.left + plusTextBounds.right) / 2f
        assertTrue("Expected -1m label horizontally centered ($minusTextCenterX vs $minusCenterX)", abs(minusCenterX - minusTextCenterX) <= 1.5f)
        assertTrue("Expected +1m label horizontally centered ($plusTextCenterX vs $plusCenterX)", abs(plusCenterX - plusTextCenterX) <= 1.5f)

        assertTrue("Expected Resume and Stop protection labels on one centerline ($stopTextCenterY vs $resumeTextCenterY)", abs(stopTextCenterY - resumeTextCenterY) <= 2f)
        assertTrue("Expected -1m and Resume labels on one centerline ($resumeTextCenterY vs $minusTextCenterY)", abs(resumeTextCenterY - minusTextCenterY) <= 2f)
        assertTrue("Expected +1m and -1m labels on one centerline ($minusTextCenterY vs $plusTextCenterY)", abs(minusTextCenterY - plusTextCenterY) <= 2f)
    }

    @Test
    fun heroStartAndPauseButtonsCenterTheirLabelsVertically() {
        var isOn by mutableStateOf(false)
        composeRule.setContent {
            RethinkTvTheme {
                Box(modifier = Modifier.width(635.dp)) {
                    ProtectionHero(
                        isOn = isOn,
                        isPaused = false,
                        pauseRemainingMs = 0L,
                        protectionState = if (isOn) ProtectionState.PROTECTED else ProtectionState.OFF,
                        mode = AppConfig.BraveMode.DNS_FIREWALL,
                        connectedDns = "RDNS Plus",
                        dnsActive = isOn,
                        dnsStatusId = null,
                        dnsP50 = null,
                        blocklistCount = 0,
                        firewallActive = isOn,
                        proxyStatus = HomeProxyStatus(
                            value = "Standby",
                            detail = null,
                            dotColor = TvColors.DisabledContent,
                        ),
                        onToggle = { isOn = !isOn },
                        onPauseDirect = {},
                        onAdjustPauseMs = {},
                        onResume = {},
                    )
                }
            }
        }

        val startContainer = composeRule.onNodeWithText("Start protection")
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val startText = composeRule.onNodeWithText("Start protection", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "Expected Start protection text vertically centered (${(startText.top + startText.bottom) / 2f} vs ${(startContainer.top + startContainer.bottom) / 2f})",
            abs(((startContainer.top + startContainer.bottom) / 2f) - ((startText.top + startText.bottom) / 2f)) <= 1.5f,
        )

        composeRule.onNodeWithText("Start protection").performClick()
        composeRule.waitForIdle()

        val stopContainer = composeRule.onNodeWithText("Stop protection")
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val stopText = composeRule.onNodeWithText("Stop protection", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val pauseContainer = composeRule.onNodeWithText("Pause")
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val pauseText = composeRule.onNodeWithText("Pause", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot

        val stopContainerY = (stopContainer.top + stopContainer.bottom) / 2f
        val stopTextY = (stopText.top + stopText.bottom) / 2f
        val pauseContainerY = (pauseContainer.top + pauseContainer.bottom) / 2f
        val pauseTextY = (pauseText.top + pauseText.bottom) / 2f

        assertTrue(
            "Expected Stop protection text vertically centered ($stopTextY vs $stopContainerY)",
            abs(stopContainerY - stopTextY) <= 1.5f,
        )
        assertTrue(
            "Expected Pause text vertically centered ($pauseTextY vs $pauseContainerY)",
            abs(pauseContainerY - pauseTextY) <= 1.5f,
        )
        assertTrue(
            "Expected Stop protection and Pause containers vertically aligned ($stopContainerY vs $pauseContainerY)",
            abs(stopContainerY - pauseContainerY) <= 2f,
        )
        assertTrue(
            "Expected Stop protection and Pause labels on one centerline ($stopTextY vs $pauseTextY)",
            abs(stopTextY - pauseTextY) <= 2f,
        )
    }

    @Test
    fun visibleTvDestinationsUsesConsolidatedSevenAndSixItemRails() {
        assertEquals(
            listOf(
                TvDestination.Home,
                TvDestination.Rpn,
                TvDestination.Dns,
                TvDestination.Firewall,
                TvDestination.Proxy,
                TvDestination.Logs,
                TvDestination.Settings,
            ),
            visibleTvDestinations(paidVisible = true),
        )
        assertEquals(
            listOf(
                TvDestination.Home,
                TvDestination.Dns,
                TvDestination.Firewall,
                TvDestination.Proxy,
                TvDestination.Logs,
                TvDestination.Settings,
            ),
            visibleTvDestinations(paidVisible = false),
        )
    }

    @Test
    fun parentDestinationForRouteMapsSubRoutesToConsolidatedRailItems() {
        assertEquals(TvDestination.Firewall, parentDestinationForRoute("apps"))
        assertEquals(TvDestination.Firewall, parentDestinationForRoute("apps/42"))
        assertEquals(TvDestination.Firewall, parentDestinationForRoute("rules"))
        assertEquals(TvDestination.Firewall, parentDestinationForRoute("rules/add-domain"))

        assertEquals(TvDestination.Logs, parentDestinationForRoute("logs"))
        assertEquals(TvDestination.Logs, parentDestinationForRoute("logs?query=foo"))
        assertEquals(TvDestination.Logs, parentDestinationForRoute("stats"))
        assertEquals(TvDestination.Logs, parentDestinationForRoute("stats/detail/domain/x"))

        assertEquals(TvDestination.Rpn, parentDestinationForRoute("proxy/rpn-bypass"))
        assertEquals(TvDestination.Rpn, parentDestinationForRoute("proxy/rpn-remote-service"))
        assertEquals(TvDestination.Rpn, parentDestinationForRoute("rpn/servers"))

        assertEquals(TvDestination.Proxy, parentDestinationForRoute("wg/1"))
        assertEquals(TvDestination.Proxy, parentDestinationForRoute("proxy/socks5"))
    }
}
