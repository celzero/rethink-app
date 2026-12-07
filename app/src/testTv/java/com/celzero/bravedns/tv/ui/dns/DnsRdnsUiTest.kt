package com.celzero.bravedns.tv.ui.dns

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.celzero.bravedns.tv.ui.createTvComposeRule
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DnsRdnsUiTest {

    @get:Rule
    val composeRule = createTvComposeRule()

    @Test
    fun rdnsTabDisallowsManualAddingMatchingFullVariantBehavior() {
        assertNull(DnsTab.RDNS.addRoute)
        assertEquals("dns/rdns-plus", DnsTab.RDNS.configRoute)
    }

    @Test
    fun rdnsProfileCardsExposeConfigureBlocklistsOnPlusOnlyWithoutEditOrDelete() {
        var selectedKey: String? = null
        var configureClicks = 0

        val plusRow = DnsRow(
            key = "rdns/Rethink Plus/https://max.rethinkdns.com/1:IAAgAA==",
            id = 0,
            name = "Rethink Plus",
            url = "https://max.rethinkdns.com/1:IAAgAA==",
            isSelected = true,
            isCustom = false,
        )
        val defaultRow = DnsRow(
            key = "rdns/RDNS Default/https://max.rethinkdns.com/",
            id = 0,
            name = "RDNS Default",
            url = "https://max.rethinkdns.com/",
            isSelected = false,
            isCustom = false,
        )

        composeRule.setContent {
            RethinkTvTheme {
                Column {
                    RdnsProfileCard(
                        row = plusRow,
                        isPlus = true,
                        blocklistCount = 42,
                        onSelect = { selectedKey = plusRow.key },
                        onConfigureBlocklists = { configureClicks++ },
                    )
                    RdnsProfileCard(
                        row = defaultRow,
                        isPlus = false,
                        blocklistCount = 0,
                        onSelect = { selectedKey = defaultRow.key },
                        onConfigureBlocklists = null,
                    )
                }
            }
        }

        composeRule.onNodeWithText("Rethink Plus").assertIsDisplayed()
        composeRule.onNodeWithText("RDNS Default").assertIsDisplayed()
        composeRule.onNodeWithText("42 lists").assertIsDisplayed()
        composeRule.onNodeWithText("Configure blocklists").assertIsDisplayed()

        assertEquals(0, composeRule.onAllNodesWithText("Edit").fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("Delete").fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("Add custom", substring = true).fetchSemanticsNodes().size)

        composeRule.onNodeWithText("Configure blocklists").performClick()
        assertEquals(1, configureClicks)
        assertNull(selectedKey)

        composeRule.onNodeWithText("RDNS Default").performClick()
        assertEquals(defaultRow.key, selectedKey)
    }

    @Test
    fun rdnsUpstreamStripSwitchesBetweenSkyAndMax() {
        val switchedToMax = mutableListOf<Boolean>()
        composeRule.setContent {
            RethinkTvTheme {
                RdnsUpstreamStripContent(
                    isMax = false,
                    onSwitchEngine = { switchedToMax.add(it) },
                )
            }
        }

        composeRule.onNodeWithText("Upstream network").assertIsDisplayed()
        composeRule.onNodeWithText("Sky").assertIsDisplayed().performClick()
        assertEquals(emptyList<Boolean>(), switchedToMax)

        composeRule.onNodeWithText("Max").assertIsDisplayed().performClick()
        assertEquals(listOf(true), switchedToMax)
    }
}
