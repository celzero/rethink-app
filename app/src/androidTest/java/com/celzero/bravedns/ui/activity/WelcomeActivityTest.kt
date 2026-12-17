/*
 * Copyright 2025 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.celzero.bravedns.ui.activity

import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.viewpager2.widget.ViewPager2
import com.celzero.bravedns.R
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.util.InstalledAppsPermission
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.Utilities
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.test.KoinTest
import org.koin.test.inject

@RunWith(AndroidJUnit4::class)
class WelcomeActivityTest : KoinTest {

    private val persistentState: PersistentState by inject()
    private var initialTheme: Int = 0
    private var initialFirstTimeLaunch: Boolean = true

    @Before
    fun setUp() {
        initialTheme = persistentState.theme
        initialFirstTimeLaunch = persistentState.firstTimeLaunch
        persistentState.firstTimeLaunch = true
    }

    @After
    fun tearDown() {
        persistentState.theme = initialTheme
        persistentState.firstTimeLaunch = initialFirstTimeLaunch
    }

    @Test
    fun testWelcomeOnboardingFlow_AllSlidesAndPrimarySetupHierarchy() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(WelcomeActivity::class.java).use { scenario ->
            // Slide 1: Welcome
            scenario.onActivity { activity ->
                val dots = activity.findViewById<LinearLayout>(R.id.layoutDots)
                assertEquals(5, dots.childCount)
            }
            onView(withId(R.id.btn_next)).check(matches(isDisplayed()))
            onView(withId(R.id.btn_next)).check(matches(withText(R.string.next)))
            onView(withId(R.id.btn_skip)).check(matches(isDisplayed()))
            onView(withId(R.id.illustration_s1)).check(matches(isDisplayed()))

            // Slide 2: Encrypted DNS
            onView(withId(R.id.btn_next)).perform(click())
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            onView(withId(R.id.illustration_s2)).check(matches(isDisplayed()))
            val expectedDohDot = context.getString(
                R.string.two_argument_dot,
                context.getString(R.string.other_dns_list_tab1),
                context.getString(R.string.lbl_dot)
            )
            onView(withId(R.id.tv_s2_pill_1)).check(matches(withText(expectedDohDot)))

            // Slide 3: Per-App Firewall
            onView(withId(R.id.btn_next)).perform(click())
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            onView(withId(R.id.illustration_s3)).check(matches(isDisplayed()))

            // Slide 4: Proxies & Rethink+ (RPN)
            onView(withId(R.id.btn_next)).perform(click())
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            onView(withId(R.id.card_welcome_rpn)).check(matches(isDisplayed()))
            onView(withId(R.id.illustration_s4)).check(matches(isDisplayed()))
            val expectedRpnBadge = if (Utilities.isFdroidFlavour() || Utilities.isAlphaBuild()) {
                context.getString(R.string.coming_soon_toast).uppercase()
            } else {
                context.getString(R.string.rpn_title)
            }
            onView(withId(R.id.tv_rpn_badge_text)).check(matches(withText(expectedRpnBadge)))

            // Slide 5: Quick Setup & Permissions
            onView(withId(R.id.btn_next)).perform(click())
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            onView(withId(R.id.illustration_s5)).check(matches(isDisplayed()))
            onView(withId(R.id.tv_section_required)).check(matches(isDisplayed()))
            onView(withId(R.id.card_perm_vpn)).check(matches(isDisplayed()))
            onView(withId(R.id.card_location_note)).check(
                matches(withEffectiveVisibility(Visibility.VISIBLE))
            )

            // Verify Notifications card sits inside the primary section BEFORE tv_section_optional
            scenario.onActivity { activity ->
                val vpnCard = activity.findViewById<View>(R.id.card_perm_vpn)
                val notifCard = activity.findViewById<View>(R.id.card_perm_notif)
                val optionalHeader = activity.findViewById<View>(R.id.tv_section_optional)
                assertNotNull(vpnCard)
                assertNotNull(notifCard)
                assertNotNull(optionalHeader)

                val parent = vpnCard.parent as ViewGroup
                val vpnIndex = parent.indexOfChild(vpnCard)
                val notifIndex = parent.indexOfChild(notifCard)
                val optionalIndex = parent.indexOfChild(optionalHeader)
                assertTrue(
                    "Notifications card must appear under primary section before Optional header",
                    notifIndex > vpnIndex && notifIndex < optionalIndex
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    assertEquals(View.VISIBLE, notifCard.visibility)
                } else {
                    assertEquals(View.GONE, notifCard.visibility)
                }

                val expectedOptionalVis =
                    if (InstalledAppsPermission.isOemPermissionSupported(activity)) View.VISIBLE
                    else View.GONE
                assertEquals(expectedOptionalVis, optionalHeader.visibility)
            }
        }
    }

    @Test
    fun testBackNavigation_StepsBackAcrossSlides() {
        ActivityScenario.launch(WelcomeActivity::class.java).use { scenario ->
            onView(withId(R.id.btn_next)).perform(click())
            onView(withId(R.id.btn_next)).perform(click())
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()

            scenario.onActivity { activity ->
                val pager = activity.findViewById<ViewPager2>(R.id.view_pager)
                assertEquals(2, pager.currentItem)
                activity.onBackPressedDispatcher.onBackPressed()
                assertEquals(1, pager.currentItem)
                activity.onBackPressedDispatcher.onBackPressed()
                assertEquals(0, pager.currentItem)
            }
        }
    }

    @Test
    fun testRecreation_PreservesFinalSlideAndControls() {
        ActivityScenario.launch(WelcomeActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<ViewPager2>(R.id.view_pager).setCurrentItem(4, false)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()

            scenario.recreate()
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()

            scenario.onActivity { activity ->
                val pager = activity.findViewById<ViewPager2>(R.id.view_pager)
                assertEquals(4, pager.currentItem)
            }
            onView(withId(R.id.card_perm_vpn)).check(matches(isDisplayed()))
        }
    }

    @Test
    fun testAllSupportedThemes_RenderSlide1AndSlide5Cleanly() {
        val themeIds = Themes.entries.map { it.id }

        ActivityScenario.launch(WelcomeActivity::class.java).use { scenario ->
            for (themeId in themeIds) {
                scenario.onActivity { activity ->
                    persistentState.theme = themeId
                    activity.recreate()
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()

                scenario.onActivity { activity ->
                    activity.findViewById<ViewPager2>(R.id.view_pager).setCurrentItem(0, false)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                onView(withId(R.id.illustration_s1)).check(matches(isDisplayed()))
                onView(withId(R.id.btn_next)).check(matches(isDisplayed()))

                scenario.onActivity { activity ->
                    activity.findViewById<ViewPager2>(R.id.view_pager).setCurrentItem(4, false)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                onView(withId(R.id.card_perm_vpn)).check(matches(isDisplayed()))
            }
        }
    }

    @Test
    fun testSkipButton_FromStartJumpsToPermissionSlideWithoutFinishing() {
        ActivityScenario.launch(WelcomeActivity::class.java).use { scenario ->
            onView(withId(R.id.btn_skip)).check(matches(isDisplayed()))
            onView(withId(R.id.btn_skip)).perform(click())
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()

            var skipVisibleOnFinalSlide = false
            scenario.onActivity { activity ->
                val pager = activity.findViewById<ViewPager2>(R.id.view_pager)
                assertFalse(activity.isFinishing)
                assertEquals(WelcomeActivity.SLIDE_LAYOUTS.lastIndex, pager.currentItem)
                skipVisibleOnFinalSlide =
                    activity.findViewById<View>(R.id.btn_skip).visibility == View.VISIBLE
            }
            assertTrue(persistentState.firstTimeLaunch)
            onView(withId(R.id.illustration_s5)).check(matches(isDisplayed()))
            onView(withId(R.id.tv_section_required)).check(matches(isDisplayed()))
            onView(withId(R.id.card_perm_vpn)).check(matches(isDisplayed()))

            if (skipVisibleOnFinalSlide) {
                onView(withId(R.id.btn_skip)).perform(click())
                assertFalse(persistentState.firstTimeLaunch)
            }
        }
    }
}
