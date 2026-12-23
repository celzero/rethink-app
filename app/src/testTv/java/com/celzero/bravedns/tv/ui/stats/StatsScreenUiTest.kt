package com.celzero.bravedns.tv.ui.stats

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.celzero.bravedns.data.AppConnection
import com.celzero.bravedns.tv.ui.createTvComposeRule
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StatsScreenUiTest {

    @get:Rule
    val composeRule = createTvComposeRule()

    @Test
    fun statsWindowAndCategoryTracksRenderRedesignedTitlesAndSwitchSelection() {
        var activeWindow by mutableStateOf(StatsWindow.ONE_HOUR)
        var activeTab by mutableStateOf(StatsTab.TOP_APPS)

        composeRule.setContent {
            RethinkTvTheme {
                Column {
                    StatsWindowTrack(
                        current = activeWindow,
                        onSelect = { activeWindow = it },
                    )
                    StatsCategoryTrack(
                        active = activeTab,
                        onSelect = { activeTab = it },
                        selectedFocusRequester = null,
                    )
                }
            }
        }

        composeRule.onNodeWithText("1 hour").assertIsDisplayed()
        composeRule.onNodeWithText("24 hours").assertIsDisplayed().performClick()
        assertEquals(StatsWindow.TWENTY_FOUR_HOUR, activeWindow)
        composeRule.onNodeWithText("7 days").assertIsDisplayed().performClick()
        assertEquals(StatsWindow.SEVEN_DAYS, activeWindow)

        composeRule.onNodeWithText("Most Active Apps").assertIsDisplayed()
        composeRule.onNodeWithText("Top Domains").assertIsDisplayed().performClick()
        assertEquals(StatsTab.TOP_DOMAINS, activeTab)
        composeRule.onNodeWithText("Top IPs").assertIsDisplayed().performClick()
        assertEquals(StatsTab.TOP_IPS, activeTab)
        composeRule.onNodeWithText("Blocked Apps").assertIsDisplayed().performClick()
        assertEquals(StatsTab.BLOCKED_APPS, activeTab)
        composeRule.onNodeWithText("Blocked Domains").assertIsDisplayed().performClick()
        assertEquals(StatsTab.BLOCKED_DOMAINS, activeTab)
    }

    @Test
    fun statsRowExposesSingleClickableNodeAndTriggersAction() {
        var clicks = 0
        val sample = AppConnection(
            uid = 10042,
            ipAddress = "93.184.216.34",
            port = 443,
            count = 128,
            flag = "US",
            blocked = false,
            appOrDnsName = "api.example.org",
        )

        composeRule.setContent {
            RethinkTvTheme {
                StatsRow(
                    tab = StatsTab.TOP_DOMAINS,
                    row = sample,
                    rank = 1,
                    onClick = { clicks++ },
                )
            }
        }

        composeRule.onNodeWithText("#1").assertIsDisplayed()
        composeRule.onNodeWithText("api.example.org").assertIsDisplayed()
        assertEquals(1, composeRule.onAllNodes(hasClickAction()).fetchSemanticsNodes().size)

        composeRule.onNodeWithText("api.example.org").performClick()
        assertEquals(1, clicks)
    }
}
