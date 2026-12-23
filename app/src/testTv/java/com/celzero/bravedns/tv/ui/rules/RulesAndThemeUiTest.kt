package com.celzero.bravedns.tv.ui.rules

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme as M3MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import com.celzero.bravedns.R
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.tv.ui.createTvComposeRule
import com.celzero.bravedns.tv.ui.dns.FormField
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.util.Constants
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

    @Test
    fun partitionAndGroupRulesPlacesUniversalFirstAndGroupsPerAppByName() {
        val sampleRows = listOf(
            DomainRuleRow(
                domain = "metrics.youtube.com",
                uid = 101,
                ips = "",
                status = DomainRulesManager.Status.BLOCK,
                type = DomainRulesManager.DomainType.DOMAIN,
                proxyId = "",
                proxyCC = "",
                modifiedTs = 3L,
                deletedTs = 0L,
                version = 1L,
            ),
            DomainRuleRow(
                domain = "ads.example.com",
                uid = Constants.UID_EVERYBODY,
                ips = "",
                status = DomainRulesManager.Status.BLOCK,
                type = DomainRulesManager.DomainType.DOMAIN,
                proxyId = "",
                proxyCC = "",
                modifiedTs = 2L,
                deletedTs = 0L,
                version = 1L,
            ),
            DomainRuleRow(
                domain = "cdn.browser.org",
                uid = 102,
                ips = "",
                status = DomainRulesManager.Status.TRUST,
                type = DomainRulesManager.DomainType.DOMAIN,
                proxyId = "",
                proxyCC = "",
                modifiedTs = 1L,
                deletedTs = 0L,
                version = 1L,
            ),
        )
        val apps = mapOf(
            101 to AppRuleIdentity(uid = 101, appName = "YouTube", packageName = "com.google.android.youtube"),
            102 to AppRuleIdentity(uid = 102, appName = "Browser", packageName = "org.mozilla.tv"),
        )

        val all = partitionAndGroupRules(
            rows = sampleRows,
            scope = RulesScope.ALL,
            query = "",
            appsByUid = apps,
            fallbackUnknownApp = "Unknown app",
            uidOf = { it.uid },
            matchesText = { row, q -> row.domain.contains(q, ignoreCase = true) },
        )
        assertEquals(listOf("ads.example.com"), all.universal.map { it.domain })
        assertEquals(listOf("Browser", "YouTube"), all.perAppGroups.map { it.appName })
        assertEquals(2, all.perAppTotalCount)

        val universalOnly = partitionAndGroupRules(
            rows = sampleRows,
            scope = RulesScope.UNIVERSAL,
            query = "",
            appsByUid = apps,
            fallbackUnknownApp = "Unknown app",
            uidOf = { it.uid },
            matchesText = { row, q -> row.domain.contains(q, ignoreCase = true) },
        )
        assertEquals(1, universalOnly.universal.size)
        assertTrue(universalOnly.perAppGroups.isEmpty())

        val appSearch = partitionAndGroupRules(
            rows = sampleRows,
            scope = RulesScope.PER_APP,
            query = "youtube",
            appsByUid = apps,
            fallbackUnknownApp = "Unknown app",
            uidOf = { it.uid },
            matchesText = { row, q -> row.domain.contains(q, ignoreCase = true) },
        )
        assertTrue(appSearch.universal.isEmpty())
        assertEquals(1, appSearch.perAppGroups.size)
        assertEquals(101, appSearch.perAppGroups.first().uid)
    }

    @Test
    fun appRulesGroupHeaderRendersCountAndTriggersAddAndOpenAppCallbacks() {
        var addClicks = 0
        var openClicks = 0

        composeRule.setContent {
            RethinkTvTheme {
                AppRulesGroupHeader(
                    uid = 101,
                    appName = "YouTube",
                    packageName = "com.google.android.youtube",
                    ruleCount = 2,
                    onAddRule = { addClicks++ },
                    onOpenApp = { openClicks++ },
                )
            }
        }

        composeRule.onNodeWithText("YouTube").assertIsDisplayed()
        composeRule.onNodeWithText("2 rules").assertIsDisplayed()
        composeRule.onNodeWithText("+ Add").performClick()
        assertEquals(1, addClicks)
        composeRule.onNodeWithText("Open app").performClick()
        assertEquals(1, openClicks)
    }

    @Test
    fun addDomainRuleScreenShowsLiveNonAsciiWarningAndIdnPunycodeHint() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        composeRule.setContent {
            RethinkTvTheme {
                AddDomainRuleScreen(navController = rememberNavController())
            }
        }

        val inputNode = composeRule.onNode(hasSetTextAction())
        inputNode.performTextInput("\u2217.example.com")
        composeRule.onNodeWithText(context.getString(R.string.cd_dialog_error_non_ascii))
            .assertIsDisplayed()

        inputNode.performTextReplacement("münchen.de")
        composeRule.onNodeWithText(
            context.getString(R.string.cd_dialog_idn_converted_hint, "xn--mnchen-3ya.de"),
        ).assertIsDisplayed()
    }
}
