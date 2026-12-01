package com.celzero.bravedns.ui.activity

import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celzero.bravedns.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WelcomeActivityTest {

    @get:Rule
    var activityRule: ActivityScenarioRule<WelcomeActivity> =
        ActivityScenarioRule(WelcomeActivity::class.java)

    @Test
    fun testWelcomeOnboardingFlow() {
        // Slide 1: Welcome
        onView(withId(R.id.btn_next)).check(matches(isDisplayed()))
        onView(withId(R.id.btn_next)).check(matches(withText(R.string.next)))
        onView(withId(R.id.illustration_s1)).check(matches(isDisplayed()))

        // Slide 2: Encrypted DNS
        onView(withId(R.id.btn_next)).perform(click())
        onView(withId(R.id.illustration_s2)).check(matches(isDisplayed()))

        // Slide 3: Per-App Firewall
        onView(withId(R.id.btn_next)).perform(click())
        onView(withId(R.id.illustration_s3)).check(matches(isDisplayed()))

        // Slide 4: Proxies & Rethink+ (RPN)
        onView(withId(R.id.btn_next)).perform(click())
        onView(withId(R.id.card_welcome_rpn)).check(matches(isDisplayed()))
        onView(withId(R.id.illustration_s4)).check(matches(isDisplayed()))

        // Slide 5: Quick Setup & Permissions
        onView(withId(R.id.btn_next)).perform(click())
        onView(withId(R.id.illustration_s5)).check(matches(isDisplayed()))
        onView(withId(R.id.card_perm_vpn)).check(matches(isDisplayed()))
        onView(withId(R.id.card_location_note)).check(matches(isDisplayed()))
    }

    @Test
    fun testSkipButton() {
        onView(withId(R.id.btn_skip)).check(matches(isDisplayed()))
        onView(withId(R.id.btn_skip)).perform(click())
    }
}
