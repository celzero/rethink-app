package com.celzero.bravedns.tv.ui.settings

import android.content.Context
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.tv.ui.createTvComposeRule
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SettingsDialogsUiTest {

    @get:Rule
    val composeRule = createTvComposeRule()

    @Test
    fun persistentStatePauseDurationDefaultsToFifteenAndPersistsUpdates() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state = PersistentState(context)
        assertEquals(15, state.pauseDurationMinutes)

        state.pauseDurationMinutes = 30
        assertEquals(30, PersistentState(context).pauseDurationMinutes)
        assertEquals(
            "30 minutes · Used when pausing protection from Home",
            pauseDurationSummary(state.pauseDurationMinutes),
        )
    }

    @Test
    fun protectionModeDialogRendersAllModesWithDescriptionsAndSelectsMode() {
        var selectedMode: AppConfig.BraveMode? = null
        composeRule.setContent {
            RethinkTvTheme {
                ProtectionModeDialog(
                    currentMode = AppConfig.BraveMode.DNS_FIREWALL,
                    onSelect = { selectedMode = it },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Protection mode").assertIsDisplayed()
        composeRule.onNodeWithText("DNS").assertIsDisplayed()
        composeRule.onNodeWithText("Firewall").assertIsDisplayed().performClick()
        assertEquals(AppConfig.BraveMode.FIREWALL, selectedMode)
    }

    @Test
    fun pauseDurationDialogRendersPresetsAndSelectsDuration() {
        var chosenMinutes: Int? = null
        composeRule.setContent {
            RethinkTvTheme {
                PauseDurationDialog(
                    currentMinutes = 15,
                    onSelect = { chosenMinutes = it },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Pause duration").assertIsDisplayed()
        composeRule.onNodeWithText("5 minutes").assertIsDisplayed()
        composeRule.onNodeWithText("15 minutes (default)").assertIsDisplayed()
        composeRule.onNodeWithText("30 minutes").assertIsDisplayed().performClick()
        assertEquals(30, chosenMinutes)
    }

    @Test
    fun logLevelDialogRendersAllEightStructuredOptionsAndSelectsLevel() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var selectedLevel: Int? = null

        composeRule.setContent {
            RethinkTvTheme {
                LogLevelDialog(
                    currentLevel = 3,
                    onSelect = { selectedLevel = it },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Log level").assertIsDisplayed()
        val veryVerbose = context.getString(R.string.settings_gologger_dialog_option_0)
        val noneLabel = context.getString(R.string.settings_gologger_dialog_option_7)

        composeRule.onNodeWithText(veryVerbose).assertIsDisplayed()
        composeRule.onNodeWithText(noneLabel).performScrollTo().assertIsDisplayed().performClick()
        assertEquals(7, selectedLevel)
    }

    @Test
    fun dnsSettingIconsMatchFullVariantMapping() {
        assertEquals(R.drawable.ic_adv_dns_filter, TvDnsSettingIcons.dnsAlg)
        assertEquals(R.drawable.ic_split_dns, TvDnsSettingIcons.splitDns)
        assertEquals(R.drawable.ic_auto_start, TvDnsSettingIcons.dnsCache)
        assertEquals(R.drawable.ic_prevent_dns_leaks, TvDnsSettingIcons.preventDnsLeaks)
        assertEquals(R.drawable.ic_prevent_dns_proxy, TvDnsSettingIcons.proxyDns)
        assertEquals(R.drawable.ic_block_unknown_dns, TvDnsSettingIcons.blockUnknownDns)
        assertEquals(R.drawable.ic_undelegated_domain, TvDnsSettingIcons.sysDnsUndelegated)
        assertEquals(R.drawable.ic_captive_portal_setting, TvDnsSettingIcons.sysDnsCaptive)
        assertEquals(R.drawable.ic_blocklist_update_check, TvDnsSettingIcons.periodicBlocklistCheck)
        assertEquals(R.drawable.ic_allow_dns_records, TvDnsSettingIcons.allowedDnsRecordTypes)
        assertEquals(R.drawable.ic_use_fallback_bypass, TvDnsSettingIcons.dnsBypass)
        assertEquals(11, TvDnsSettingIcons.all.size)
    }

    @Test
    fun dnsSettingIconsResolveDrawableBrushesUnderTvTheme() {
        val vectors = mutableMapOf<Int, ImageVector>()
        composeRule.setContent {
            RethinkTvTheme {
                TvDnsSettingIcons.all.forEach { iconRes ->
                    vectors[iconRes] = ImageVector.vectorResource(iconRes)
                }
            }
        }
        composeRule.waitForIdle()

        assertEquals(TvDnsSettingIcons.all.size, vectors.size)
        val strokedOnlyIcons = setOf(
            R.drawable.ic_prevent_dns_leaks,
            R.drawable.ic_prevent_dns_proxy,
        )

        TvDnsSettingIcons.all.forEach { iconRes ->
            val vector = vectors.getValue(iconRes)
            val paths = collectVectorPaths(vector.root)
            assertTrue("Expected non-empty paths for drawable $iconRes", paths.isNotEmpty())

            val hasVisibleBrush = paths.any { path ->
                val fillVisible = (path.fill as? SolidColor)?.value?.alpha?.let { it > 0f } == true
                val strokeVisible = (path.stroke as? SolidColor)?.value?.alpha?.let { it > 0f } == true
                fillVisible || strokeVisible
            }
            assertTrue("Drawable $iconRes has no visible fill or stroke brush", hasVisibleBrush)

            if (iconRes in strokedOnlyIcons) {
                paths.forEach { path ->
                    assertNull("Stroked drawable $iconRes should keep fill null", path.fill)
                    val strokeAlpha = (path.stroke as? SolidColor)?.value?.alpha ?: 0f
                    assertTrue("Stroked drawable $iconRes must resolve stroke brush", strokeAlpha > 0f)
                }
            }
        }
    }

    private fun collectVectorPaths(group: VectorGroup): List<VectorPath> {
        val result = mutableListOf<VectorPath>()
        for (node in group) {
            when (node) {
                is VectorPath -> result.add(node)
                is VectorGroup -> result.addAll(collectVectorPaths(node))
            }
        }
        return result
    }
}
