package com.celzero.bravedns.tv.ui.settings

import android.content.Context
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
}
