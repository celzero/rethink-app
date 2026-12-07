package com.celzero.bravedns.tv.ui.apps

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.tv.ui.createTvComposeRule
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppDetailUiTest {

    @get:Rule
    val composeRule = createTvComposeRule()

    @Test
    fun firewallRuleOptionsClarifiesBypassDnsAndFirewallLabel() {
        val labels = firewallRuleOptions().toMap()
        assertEquals("Allow / Block", labels[FirewallManager.FirewallStatus.NONE])
        assertEquals("Bypass universal", labels[FirewallManager.FirewallStatus.BYPASS_UNIVERSAL])
        assertEquals("Bypass DNS & Firewall", labels[FirewallManager.FirewallStatus.BYPASS_DNS_FIREWALL])
        assertEquals("Isolate", labels[FirewallManager.FirewallStatus.ISOLATE])
        assertEquals("Exclude from VPN", labels[FirewallManager.FirewallStatus.EXCLUDE])
    }

    @Test
    fun firewallRuleSummaryCoversEveryFirewallAndConnectionState() {
        val summaries = buildSet {
            FirewallManager.ConnectionStatus.entries.forEach { conn ->
                add(firewallRuleSummary(FirewallManager.FirewallStatus.NONE, conn))
            }
            add(firewallRuleSummary(FirewallManager.FirewallStatus.BYPASS_UNIVERSAL, FirewallManager.ConnectionStatus.ALLOW))
            add(firewallRuleSummary(FirewallManager.FirewallStatus.BYPASS_DNS_FIREWALL, FirewallManager.ConnectionStatus.ALLOW))
            add(firewallRuleSummary(FirewallManager.FirewallStatus.ISOLATE, FirewallManager.ConnectionStatus.ALLOW))
            add(firewallRuleSummary(FirewallManager.FirewallStatus.EXCLUDE, FirewallManager.ConnectionStatus.ALLOW))
        }
        assertEquals(8, summaries.size)
        assertTrue(summaries.all { it.isNotBlank() && it.endsWith(".") })
    }

    @Test
    fun appFirewallPolicySectionRendersSummaryAboveConnectionClassAndUpdatesOnSelection() {
        var currentRule by mutableStateOf(FirewallManager.FirewallStatus.NONE)
        var focusedRule by mutableStateOf<FirewallManager.FirewallStatus?>(null)

        composeRule.setContent {
            RethinkTvTheme {
                AppFirewallPolicySection(
                    firewallStatus = currentRule,
                    connectionStatus = FirewallManager.ConnectionStatus.ALLOW,
                    excludeEnabled = true,
                    previewedRule = focusedRule ?: currentRule,
                    onFocusRule = { focusedRule = it },
                    onSelectFirewallStatus = { currentRule = it },
                    onSelectConnectionStatus = {},
                )
            }
        }

        assertEquals(
            0,
            composeRule.onAllNodesWithText("Bypass DNS+FW").fetchSemanticsNodes().size,
        )
        composeRule.onNodeWithText("Bypass DNS & Firewall").assertIsDisplayed()

        val initialSummary = firewallRuleSummary(
            FirewallManager.FirewallStatus.NONE,
            FirewallManager.ConnectionStatus.ALLOW,
        )
        val summaryBounds = composeRule.onNodeWithText(initialSummary).fetchSemanticsNode().boundsInRoot
        val connectionClassBounds = composeRule.onNodeWithText("CONNECTION CLASS").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected firewall rule one-liner (${summaryBounds.bottom}) to appear above CONNECTION CLASS (${connectionClassBounds.top})",
            summaryBounds.bottom <= connectionClassBounds.top,
        )

        composeRule.onNodeWithText("Bypass DNS & Firewall").performClick()
        composeRule.onNodeWithText(
            firewallRuleSummary(
                FirewallManager.FirewallStatus.BYPASS_DNS_FIREWALL,
                FirewallManager.ConnectionStatus.ALLOW,
            ),
        ).assertIsDisplayed()

        composeRule.onNodeWithText("Exclude from VPN").performClick()
        composeRule.onNodeWithText(
            firewallRuleSummary(
                FirewallManager.FirewallStatus.EXCLUDE,
                FirewallManager.ConnectionStatus.ALLOW,
            ),
        ).assertIsDisplayed()
    }
}
