package com.celzero.bravedns.tv.ui.home

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.celzero.bravedns.data.DataUsageSummary
import com.celzero.bravedns.tv.ui.common.ActivitySlot
import com.celzero.bravedns.tv.ui.createTvComposeRule
import com.celzero.bravedns.tv.ui.nav.TvDestination
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import com.celzero.bravedns.tv.ui.theme.TvColors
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
}
