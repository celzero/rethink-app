/*
 * Copyright 2026 ezelab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.tv.ui.logs

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.celzero.bravedns.tv.ui.createTvComposeRule
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import com.celzero.bravedns.tv.ui.theme.TvColors
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LogsRuleSheetUiTest {

    @get:Rule
    val composeRule = createTvComposeRule()

    private fun radioWithText(text: String) =
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton) and hasText(text)

    @Test
    fun trustRuleHighlightsTrustChipAndEnablesClear() {
        var blockClicks = 0
        var clearClicks = 0

        composeRule.setContent {
            RethinkTvTheme {
                RuleActionRow(
                    scopeLabel = "This app",
                    identifier = "api.example.com",
                    activeChoice = RuleChoice.TRUST,
                    stateText = "Trusted",
                    stateColor = TvColors.Success,
                    buttonsEnabled = true,
                    onBlock = { blockClicks++ },
                    onTrust = {},
                    onClear = { clearClicks++ },
                )
            }
        }

        composeRule.onNodeWithText("Trusted").assertIsDisplayed()
        composeRule.onNode(radioWithText("Trust")).assertIsDisplayed().assertIsSelected()
        composeRule.onNode(radioWithText("Block")).assertIsDisplayed().assertIsNotSelected()
        composeRule.onNodeWithText("Clear").assertIsDisplayed().assertIsEnabled()

        composeRule.onNode(radioWithText("Block")).performClick()
        assertEquals(1, blockClicks)

        composeRule.onNodeWithText("Clear").performClick()
        assertEquals(1, clearClicks)
    }

    @Test
    fun blockRuleHighlightsBlockChipAndEnablesClear() {
        var trustClicks = 0

        composeRule.setContent {
            RethinkTvTheme {
                RuleActionRow(
                    scopeLabel = "All apps",
                    identifier = "tracker.example.org",
                    activeChoice = RuleChoice.BLOCK,
                    stateText = "Blocked",
                    stateColor = TvColors.Error,
                    buttonsEnabled = true,
                    onBlock = {},
                    onTrust = { trustClicks++ },
                    onClear = {},
                )
            }
        }

        composeRule.onNodeWithText("Blocked").assertIsDisplayed()
        composeRule.onNode(radioWithText("Block")).assertIsDisplayed().assertIsSelected()
        composeRule.onNode(radioWithText("Trust")).assertIsDisplayed().assertIsNotSelected()
        composeRule.onNodeWithText("Clear").assertIsDisplayed().assertIsEnabled()

        composeRule.onNode(radioWithText("Trust")).performClick()
        assertEquals(1, trustClicks)
    }

    @Test
    fun noneRuleLeavesBothChoicesUnselectedAndDisablesClear() {
        var clearClicks = 0

        composeRule.setContent {
            RethinkTvTheme {
                RuleActionRow(
                    scopeLabel = "This app",
                    identifier = "198.51.100.20",
                    activeChoice = RuleChoice.NONE,
                    stateText = "No rule",
                    stateColor = TvColors.OnSurfaceVariant,
                    buttonsEnabled = true,
                    onBlock = {},
                    onTrust = {},
                    onClear = { clearClicks++ },
                )
            }
        }

        composeRule.onNode(radioWithText("Block")).assertIsDisplayed().assertIsNotSelected()
        composeRule.onNode(radioWithText("Trust")).assertIsDisplayed().assertIsNotSelected()
        composeRule.onNodeWithText("Clear").assertIsDisplayed().assertIsNotEnabled()
        assertEquals(0, clearClicks)
    }
}
