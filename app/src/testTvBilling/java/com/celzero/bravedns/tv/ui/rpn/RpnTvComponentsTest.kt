package com.celzero.bravedns.tv.ui.rpn

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.celzero.bravedns.tv.ui.createTvComposeRule
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
class RpnTvComponentsTest {

    @get:Rule
    val composeRule = createTvComposeRule()

    @Test
    fun rpnActionRowVerticallyCentersContentInsideFixed72DpSurface() {
        var clicked = 0
        composeRule.setContent {
            RethinkTvTheme {
                RpnActionRow(
                    label = "Manage subscription",
                    support = "Google Play Store",
                    trailing = "Active",
                    icon = Icons.AutoMirrored.Filled.ReceiptLong,
                    onClick = { clicked++ },
                )
            }
        }

        val surfaceBounds = composeRule.onNode(hasClickAction()).fetchSemanticsNode().boundsInRoot
        val labelBounds = composeRule.onNodeWithText("Manage subscription", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val supportBounds = composeRule.onNodeWithText("Google Play Store", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val trailingBounds = composeRule.onNodeWithText("Active", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot

        val rowCenterY = (surfaceBounds.top + surfaceBounds.bottom) / 2f
        val textColumnCenterY = (labelBounds.top + supportBounds.bottom) / 2f
        val trailingCenterY = (trailingBounds.top + trailingBounds.bottom) / 2f

        assertTrue(
            "Expected label+support column center ($textColumnCenterY) to match 72.dp row center ($rowCenterY)",
            abs(textColumnCenterY - rowCenterY) <= 3f,
        )
        assertTrue(
            "Expected trailing badge center ($trailingCenterY) to match 72.dp row center ($rowCenterY)",
            abs(trailingCenterY - rowCenterY) <= 3f,
        )

        composeRule.onNode(hasClickAction()).performClick()
        assertEquals(1, clicked)
    }
}
