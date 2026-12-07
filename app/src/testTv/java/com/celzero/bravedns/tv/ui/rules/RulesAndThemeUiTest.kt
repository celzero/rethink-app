package com.celzero.bravedns.tv.ui.rules

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme as M3MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import com.celzero.bravedns.tv.ui.createTvComposeRule
import com.celzero.bravedns.tv.ui.dns.FormField
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import com.celzero.bravedns.tv.ui.theme.TvColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RulesAndThemeUiTest {

    @get:Rule
    val composeRule = createTvComposeRule()

    @OptIn(ExperimentalTvMaterial3Api::class)
    @Test
    fun rethinkTvThemeAlignsBothM3AndTvMaterialDarkColorSchemes() {
        var m3OnSurface: Color? = null
        var m3Background: Color? = null
        var tvOnSurface: Color? = null
        var tvBackground: Color? = null

        composeRule.setContent {
            RethinkTvTheme {
                m3OnSurface = M3MaterialTheme.colorScheme.onSurface
                m3Background = M3MaterialTheme.colorScheme.background
                tvOnSurface = TvMaterialTheme.colorScheme.onSurface
                tvBackground = TvMaterialTheme.colorScheme.background
            }
        }

        assertTrue(m3OnSurface == TvColors.OnSurface)
        assertTrue(m3Background == TvColors.Background)
        assertTrue(tvOnSurface == TvColors.OnSurface)
        assertTrue(tvBackground == TvColors.Background)
    }

    @Test
    fun ruleFormFieldRendersVisibleDomainTitleAndAcceptsInput() {
        var domain by mutableStateOf("")
        var ruleTypeIndex by mutableIntStateOf(0)

        composeRule.setContent {
            RethinkTvTheme {
                Column {
                    RuleFormField(
                        label = "Domain",
                        value = domain,
                        onValueChange = { domain = it },
                        hint = "example.com or *.ads.example.com",
                    )
                    RuleSegmentedChoice(
                        label = "Rule type",
                        options = listOf("Block", "Trust"),
                        selectedIndex = ruleTypeIndex,
                        onSelect = { ruleTypeIndex = it },
                    )
                }
            }
        }

        val domainLabelBounds = composeRule.onNodeWithText("Domain")
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(domainLabelBounds.width > 0f && domainLabelBounds.height > 0f)

        composeRule.onNodeWithText("Rule type").assertIsDisplayed()
        composeRule.onNodeWithText("example.com or *.ads.example.com").performTextInput("tracker.example.net")
        assertEquals("tracker.example.net", domain)

        composeRule.onNodeWithText("Trust").performClick()
        assertEquals(1, ruleTypeIndex)
    }

    @Test
    fun dnsFormFieldRendersVisibleLabelAndAcceptsInput() {
        var endpointUrl by mutableStateOf("")
        composeRule.setContent {
            RethinkTvTheme {
                FormField(
                    label = "DoH URL",
                    value = endpointUrl,
                    onValueChange = { endpointUrl = it },
                    hint = "https://dns.example.com/dns-query",
                )
            }
        }

        composeRule.onNodeWithText("DoH URL").assertIsDisplayed()
        composeRule.onNodeWithText("https://dns.example.com/dns-query")
            .performTextInput("https://cloudflare-dns.com/dns-query")
        assertEquals("https://cloudflare-dns.com/dns-query", endpointUrl)
    }
}
