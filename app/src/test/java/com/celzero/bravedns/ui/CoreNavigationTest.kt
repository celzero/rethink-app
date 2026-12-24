/* Copyright 2026 RethinkDNS and its authors. Licensed under Apache-2.0. */
package com.celzero.bravedns.ui

import android.app.Application
import androidx.compose.ui.test.*
import com.celzero.bravedns.R
import com.celzero.bravedns.ui.compose.home.HomePages
import com.celzero.bravedns.ui.fixture.SafeRootHostTest
import com.celzero.bravedns.ui.fixture.SyntheticHomeFragment
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "en-rUS-w360dp-h800dp")
class CoreNavigationTest : SafeRootHostTest() {
    @Test fun phoneShowsAssistBesideDns() = checkAssistPlacement()

    @Test
    @Config(qualifiers = "en-rUS-w800dp-h1000dp")
    fun tabletShowsAssistBesideDns() = checkAssistPlacement()

    private fun checkAssistPlacement() {
        launch()
        val dns = compose.onNodeWithTag("fhs_card_dns_ll").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val assist = compose.onNodeWithTag("fhs_card_assist_ll").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(assist.left >= dns.right)
        assertTrue(assist.center.y in dns.top..dns.bottom)
        compose.onNodeWithTag("fhs_throughput_ll").assertDoesNotExist()
    }

    @Test fun trafficChartReattachesWhenTheLogsPagerIsRecreated() {
        launch()
        val state = compose.runOnIdle {
            (navHost.childFragmentManager.primaryNavigationFragment as SyntheticHomeFragment).state
        }
        val chart = compose.runOnIdle {
            val root = com.celzero.bravedns.databinding.ViewHomeLogsTrafficBinding.inflate(activity.layoutInflater).root
            android.widget.FrameLayout(activity).addView(root)
            state.trafficRoot = root
            state.fhsLogsPager.adapter = object : HomePages { override val itemCount = 2 }
            state.fhsLogsPager.setCurrentItem(1, false)
            root
        }
        compose.runOnIdle {
            assertTrue(chart.isAttachedToWindow)
            state.fhsLogsPager.isVisible = false
        }
        compose.runOnIdle {
            assertFalse(chart.isAttachedToWindow)
            state.fhsLogsPager.isVisible = true
        }
        compose.runOnIdle { assertTrue(chart.isAttachedToWindow) }
    }

    @Test fun testBottomNavigation() {
        launch()
        for (id in listOf(R.id.summaryStatisticsFragment, R.id.configureFragment, R.id.aboutFragment, R.id.homeScreenFragment)) {
            compose.onNodeWithTag("root_nav_$id").performClick()
            awaitRootDestination(id)
            compose.onNodeWithTag("root_nav_$id").assertIsSelected()
            compose.runOnIdle { assertEquals(id, destination) }
        }
        compose.onNodeWithTag("fhs_dns_on_off_btn").assertIsDisplayed()
    }
    @Test fun reselectionDoesNotReplaceCurrentFragmentAndBackReturnsHomeThenFinishes() {
        launch()
        compose.onNodeWithTag("root_nav_${R.id.summaryStatisticsFragment}").performClick()
        awaitRootDestination(R.id.summaryStatisticsFragment)
        val current = navHost.childFragmentManager.primaryNavigationFragment
        compose.onNodeWithTag("root_nav_${R.id.summaryStatisticsFragment}").performClick()
        awaitRootDestination(R.id.summaryStatisticsFragment)
        compose.runOnIdle { assertSame(current, navHost.childFragmentManager.primaryNavigationFragment) }
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        awaitRootDestination(R.id.homeScreenFragment)
        compose.runOnIdle { assertEquals(R.id.homeScreenFragment, destination); assertFalse(activity.isFinishing) }
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        assertTrue(activity.isFinishing)
    }
}
