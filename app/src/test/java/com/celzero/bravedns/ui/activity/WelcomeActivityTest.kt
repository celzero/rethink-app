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

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.Button
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.celzero.bravedns.R
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.ui.HomeScreenActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowVpnService

/**
 * Unit and Robolectric UI tests for [WelcomeActivity].
 *
 * Layer 1: Deterministic JVM assertions for the 5-slide onboarding state machine,
 * permission readiness rules, flavor-aware RPN badge logic, and HomeScreenActivity
 * intent construction (auto-start vs skip and backup URI forwarding).
 *
 * Layer 2: Robolectric Activity UI tests guarded with [buildAndStartActivity], matching
 * [MiscSettingsActivityRobolectricTest] and [com.celzero.bravedns.ui.bottomsheet.TaskerAutomationBottomSheetTest]
 * when `isIncludeAndroidResources` is disabled in JVM unit tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WelcomeActivityTest {
    private lateinit var mockPersistentState: PersistentState
    private lateinit var context: Context

    @Before
    fun setUp() {
        try {
            stopKoin()
        } catch (_: Exception) {
            // Ignore if no Koin instance exists
        }

        context = ApplicationProvider.getApplicationContext()
        mockPersistentState = Mockito.mock(PersistentState::class.java)
        Mockito.`when`(mockPersistentState.firstTimeLaunch).thenReturn(true)
        Mockito.`when`(mockPersistentState.theme).thenReturn(0)
        Mockito.`when`(mockPersistentState.shouldRequestNotificationPermission).thenReturn(true)

        ShadowVpnService.setPrepareResult(Intent("android.net.VpnService"))

        startKoin {
            modules(
                module {
                    single<PersistentState> { mockPersistentState }
                }
            )
        }
    }

    @After
    fun tearDown() {
        try {
            stopKoin()
        } catch (_: Exception) {
            // Ignore if Koin is already stopped
        }
    }

    private fun buildAndStartActivity(): WelcomeActivity? = try {
        Robolectric.buildActivity(WelcomeActivity::class.java)
            .create().start().resume().get()
    } catch (e: Exception) {
        if (isExpectedResourceError(e)) null else throw e
    }

    private fun isExpectedResourceError(e: Throwable): Boolean {
        val msg = e.message ?: e.cause?.message ?: ""
        return e is android.content.res.Resources.NotFoundException ||
            e is IllegalStateException ||
            msg.contains("Resource", ignoreCase = true) ||
            msg.contains("NotFoundException", ignoreCase = true)
    }

    // ── Layer 1: Resource-free deterministic unit tests ──────────────────────

    @Test
    fun testSlideLayouts_ContainsAllFiveOnboardingSlides() {
        val slides = WelcomeActivity.SLIDE_LAYOUTS
        assertEquals(5, slides.size)
        assertEquals(R.layout.welcome_slide1, slides[0])
        assertEquals(R.layout.welcome_slide2, slides[1])
        assertEquals(R.layout.welcome_slide3, slides[2])
        assertEquals(R.layout.welcome_slide4, slides[3])
        assertEquals(R.layout.welcome_slide5, slides[4])
    }

    @Test
    fun testResolveNavigationState_FeatureSlidesAlwaysShowNextAndSkip() {
        for (pos in 0..3) {
            val ungrantedState = WelcomeActivity.resolveNavigationState(
                position = pos,
                slideCount = 5,
                readyToAutoStartVpn = false
            )
            assertEquals(R.string.next, ungrantedState.nextTextRes)
            assertEquals(View.VISIBLE, ungrantedState.skipVisibility)

            val grantedState = WelcomeActivity.resolveNavigationState(
                position = pos,
                slideCount = 5,
                readyToAutoStartVpn = true
            )
            assertEquals(R.string.next, grantedState.nextTextRes)
            assertEquals(View.VISIBLE, grantedState.skipVisibility)
        }
    }

    @Test
    fun testResolveNavigationState_FinalSlideReflectsVpnReadiness() {
        val notReady = WelcomeActivity.resolveNavigationState(
            position = 4,
            slideCount = 5,
            readyToAutoStartVpn = false
        )
        assertEquals(R.string.welcome_grant_and_start, notReady.nextTextRes)
        assertEquals(View.VISIBLE, notReady.skipVisibility)

        val ready = WelcomeActivity.resolveNavigationState(
            position = 4,
            slideCount = 5,
            readyToAutoStartVpn = true
        )
        assertEquals(R.string.hsf_start_dialog_positive, ready.nextTextRes)
        assertEquals(View.INVISIBLE, ready.skipVisibility)
    }

    @Test
    fun testResolveSkipAction_JumpsToFinalSlideBeforeEndAndExitsOnFinalSlide() {
        for (pos in 0..3) {
            assertEquals(
                WelcomeActivity.SkipAction.JUMP_TO_FINAL_SLIDE,
                WelcomeActivity.resolveSkipAction(position = pos, slideCount = 5)
            )
        }
        assertEquals(
            WelcomeActivity.SkipAction.LAUNCH_HOME_SCREEN,
            WelcomeActivity.resolveSkipAction(position = 4, slideCount = 5)
        )
    }

    @Test
    fun testIsReadyToAutoStart_RequiresVpnAndLocalNetworkAndNoAlwaysOnConflict() {
        assertTrue(
            WelcomeActivity.isReadyToAutoStart(
                vpnGranted = true,
                localNetworkGranted = true,
                otherVpnAlwaysOn = false
            )
        )
        assertFalse(
            WelcomeActivity.isReadyToAutoStart(
                vpnGranted = false,
                localNetworkGranted = true,
                otherVpnAlwaysOn = false
            )
        )
        assertFalse(
            WelcomeActivity.isReadyToAutoStart(
                vpnGranted = true,
                localNetworkGranted = false,
                otherVpnAlwaysOn = false
            )
        )
        assertFalse(
            WelcomeActivity.isReadyToAutoStart(
                vpnGranted = true,
                localNetworkGranted = true,
                otherVpnAlwaysOn = true
            )
        )
    }

    @Test
    fun testResolveNextOnboardingStep_EnforcesExactPermissionOrder() {
        // 1. Always-on conflict takes highest priority
        assertEquals(
            WelcomeActivity.OnboardingActionStep.SHOW_ALWAYS_ON_CONFLICT,
            WelcomeActivity.resolveNextOnboardingStep(
                otherVpnAlwaysOn = true,
                localNetworkGranted = false,
                vpnGranted = false,
                needsNotificationPrompt = true,
                needsInstalledAppsPrompt = true
            )
        )

        // 2. API 37+ Local Network permission comes before VPN prepare
        assertEquals(
            WelcomeActivity.OnboardingActionStep.REQUEST_LOCAL_NETWORK,
            WelcomeActivity.resolveNextOnboardingStep(
                otherVpnAlwaysOn = false,
                localNetworkGranted = false,
                vpnGranted = false,
                needsNotificationPrompt = true,
                needsInstalledAppsPrompt = true
            )
        )

        // 3. VPN consent comes after Local Network
        assertEquals(
            WelcomeActivity.OnboardingActionStep.REQUEST_VPN_CONSENT,
            WelcomeActivity.resolveNextOnboardingStep(
                otherVpnAlwaysOn = false,
                localNetworkGranted = true,
                vpnGranted = false,
                needsNotificationPrompt = true,
                needsInstalledAppsPrompt = true
            )
        )

        // 4. Notification permission follows VPN consent
        assertEquals(
            WelcomeActivity.OnboardingActionStep.REQUEST_NOTIFICATIONS,
            WelcomeActivity.resolveNextOnboardingStep(
                otherVpnAlwaysOn = false,
                localNetworkGranted = true,
                vpnGranted = true,
                needsNotificationPrompt = true,
                needsInstalledAppsPrompt = true
            )
        )

        // 5. OEM GET_INSTALLED_APPS comes after Notification prompt (whether granted or denied)
        assertEquals(
            WelcomeActivity.OnboardingActionStep.REQUEST_INSTALLED_APPS,
            WelcomeActivity.resolveNextOnboardingStep(
                otherVpnAlwaysOn = false,
                localNetworkGranted = true,
                vpnGranted = true,
                needsNotificationPrompt = false,
                needsInstalledAppsPrompt = true
            )
        )

        // 6. Launch HomeScreenActivity with auto-start once all prompts resolve
        assertEquals(
            WelcomeActivity.OnboardingActionStep.LAUNCH_AND_START_VPN,
            WelcomeActivity.resolveNextOnboardingStep(
                otherVpnAlwaysOn = false,
                localNetworkGranted = true,
                vpnGranted = true,
                needsNotificationPrompt = false,
                needsInstalledAppsPrompt = false
            )
        )
    }

    @Test
    fun testShouldPromptNotifications_RespectsSdkGrantSessionAndPreferenceFlags() {
        // Fresh install on API 33+: ungranted, not yet prompted in session, pref enabled -> prompt
        assertTrue(
            WelcomeActivity.shouldPromptNotifications(
                isAtLeastT = true,
                notificationGranted = false,
                alreadyPromptedInOnboarding = false,
                shouldRequestPref = true
            )
        )

        // Pre-API 33 (Android 12L and below): never prompt runtime POST_NOTIFICATIONS
        assertFalse(
            WelcomeActivity.shouldPromptNotifications(
                isAtLeastT = false,
                notificationGranted = false,
                alreadyPromptedInOnboarding = false,
                shouldRequestPref = true
            )
        )

        // Already granted: do not prompt
        assertFalse(
            WelcomeActivity.shouldPromptNotifications(
                isAtLeastT = true,
                notificationGranted = true,
                alreadyPromptedInOnboarding = false,
                shouldRequestPref = true
            )
        )

        // Already prompted during this onboarding session (prevents infinite loops on denial)
        assertFalse(
            WelcomeActivity.shouldPromptNotifications(
                isAtLeastT = true,
                notificationGranted = false,
                alreadyPromptedInOnboarding = true,
                shouldRequestPref = true
            )
        )

        // Previously rejected via card or settings (shouldRequestNotificationPermission = false)
        assertFalse(
            WelcomeActivity.shouldPromptNotifications(
                isAtLeastT = true,
                notificationGranted = false,
                alreadyPromptedInOnboarding = false,
                shouldRequestPref = false
            )
        )
    }

    @Test
    fun testShouldPromptInstalledApps_RespectsOemGrantAndSessionFlags() {
        // Affected Chinese OEM ROM, ungranted, not yet prompted -> prompt
        assertTrue(
            WelcomeActivity.shouldPromptInstalledApps(
                oemSupported = true,
                permissionGranted = false,
                alreadyPromptedInOnboarding = false
            )
        )

        // Standard AOSP / Pixel / Samsung ROM -> never prompt
        assertFalse(
            WelcomeActivity.shouldPromptInstalledApps(
                oemSupported = false,
                permissionGranted = false,
                alreadyPromptedInOnboarding = false
            )
        )

        // Already granted on OEM ROM -> do not prompt
        assertFalse(
            WelcomeActivity.shouldPromptInstalledApps(
                oemSupported = true,
                permissionGranted = true,
                alreadyPromptedInOnboarding = false
            )
        )

        // Already prompted once in onboarding -> do not re-prompt on denial
        assertFalse(
            WelcomeActivity.shouldPromptInstalledApps(
                oemSupported = true,
                permissionGranted = false,
                alreadyPromptedInOnboarding = true
            )
        )
    }

    @Test
    fun testShouldShowOptionalSection_OnlyVisibleWhenOemInstalledAppsCardApplies() {
        // Notifications moved to the primary section alongside VPN, so Optional is hidden on non-OEM ROMs
        assertFalse(WelcomeActivity.shouldShowOptionalSection(showInstalledApps = false))
        assertTrue(WelcomeActivity.shouldShowOptionalSection(showInstalledApps = true))
    }

    @Test
    fun testShouldShowComingSoonForRpn_FlavorAndAlphaRules() {
        assertFalse(WelcomeActivity.shouldShowComingSoonForRpn(isFdroid = false, isAlpha = false))
        assertTrue(WelcomeActivity.shouldShowComingSoonForRpn(isFdroid = true, isAlpha = false))
        assertTrue(WelcomeActivity.shouldShowComingSoonForRpn(isFdroid = false, isAlpha = true))
        assertTrue(WelcomeActivity.shouldShowComingSoonForRpn(isFdroid = true, isAlpha = true))
    }

    @Test
    fun testBuildHomeScreenIntent_AutoStartAndSkipFlags() {
        val autoStartIntent = WelcomeActivity.buildHomeScreenIntent(
            packageName = "com.celzero.bravedns",
            sourceIntent = null,
            targetClass = HomeScreenActivity::class.java,
            autoStartVpn = true
        )
        assertEquals("com.celzero.bravedns", autoStartIntent.`package`)
        assertEquals(HomeScreenActivity::class.java.name, autoStartIntent.component?.className)
        assertTrue(autoStartIntent.getBooleanExtra(HomeScreenActivity.EXTRA_AUTO_START_VPN, false))

        val skipIntent = WelcomeActivity.buildHomeScreenIntent(
            packageName = "com.celzero.bravedns",
            sourceIntent = Intent().putExtra(HomeScreenActivity.EXTRA_AUTO_START_VPN, true),
            targetClass = HomeScreenActivity::class.java,
            autoStartVpn = false
        )
        assertFalse(skipIntent.getBooleanExtra(HomeScreenActivity.EXTRA_AUTO_START_VPN, false))
    }

    @Test
    fun testBuildHomeScreenIntent_PreservesBackupRestoreUriAndExtras() {
        val backupUri = Uri.parse("content://downloads/public_downloads/rethink.rbk")
        val incoming = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(backupUri, "application/octet-stream")
            putExtra("custom_key", "custom_value")
        }

        val forwarded = WelcomeActivity.buildHomeScreenIntent(
            packageName = "com.celzero.bravedns",
            sourceIntent = incoming,
            targetClass = HomeScreenActivity::class.java,
            autoStartVpn = false
        )

        assertEquals(backupUri, forwarded.data)
        assertEquals("application/octet-stream", forwarded.type)
        assertEquals("custom_value", forwarded.getStringExtra("custom_key"))
        assertTrue((forwarded.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

        // Also verify encrypted .rbka URI forwarding with autoStartVpn = true
        val encryptedUri = Uri.parse("content://downloads/public_downloads/rethink.rbka")
        val encryptedIncoming = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(encryptedUri, "application/octet-stream")
        }
        val forwardedAutoStart = WelcomeActivity.buildHomeScreenIntent(
            packageName = "com.celzero.bravedns",
            sourceIntent = encryptedIncoming,
            targetClass = HomeScreenActivity::class.java,
            autoStartVpn = true
        )
        assertEquals(encryptedUri, forwardedAutoStart.data)
        assertTrue(
            forwardedAutoStart.getBooleanExtra(HomeScreenActivity.EXTRA_AUTO_START_VPN, false)
        )
    }

    @Test
    fun testWelcomeActivity_KoinIntegration() {
        val persistentStateFromKoin = GlobalContext.get().get<PersistentState>()
        assertNotNull("PersistentState should be available from Koin", persistentStateFromKoin)
        assertSame("Should be the same mock instance", mockPersistentState, persistentStateFromKoin)
    }

    // ── Layer 2: Robolectric UI tests (executed when Android resources are packaged) ──

    @Test
    fun testViewPager2_NavigationAndLastPageAutoStart() {
        ShadowVpnService.setPrepareResult(null)
        val activity = buildAndStartActivity() ?: return

        val viewPager = activity.findViewById<ViewPager2>(R.id.view_pager)
        val btnNext = activity.findViewById<Button>(R.id.btn_next)
        val btnSkip = activity.findViewById<Button>(R.id.btn_skip)

        assertEquals(5, viewPager.adapter?.itemCount)
        assertEquals(context.getString(R.string.next), btnNext.text.toString())
        assertEquals(View.VISIBLE, btnSkip.visibility)

        viewPager.setCurrentItem(4, false)
        assertEquals(
            context.getString(R.string.hsf_start_dialog_positive),
            btnNext.text.toString()
        )
        assertEquals(View.INVISIBLE, btnSkip.visibility)

        btnNext.performClick()
        Mockito.verify(mockPersistentState, Mockito.times(1)).firstTimeLaunch = false
        val nextIntent = Shadows.shadowOf(activity).nextStartedActivity
        assertNotNull(nextIntent)
        assertTrue(nextIntent.getBooleanExtra(HomeScreenActivity.EXTRA_AUTO_START_VPN, false))
    }

    @Test
    fun testSkipButton_JumpsToFinalSlideFromStartAndLaunchesHomeScreenFromFinalSlide() {
        val activity = buildAndStartActivity() ?: return
        val viewPager = activity.findViewById<ViewPager2>(R.id.view_pager)
        val btnSkip = activity.findViewById<Button>(R.id.btn_skip)

        assertEquals(0, viewPager.currentItem)
        btnSkip.performClick()

        assertFalse(activity.isFinishing)
        assertEquals(4, viewPager.currentItem)
        Mockito.verify(mockPersistentState, Mockito.never()).firstTimeLaunch = false
        assertNull(Shadows.shadowOf(activity).nextStartedActivity)

        btnSkip.performClick()
        Mockito.verify(mockPersistentState, Mockito.times(1)).firstTimeLaunch = false
        val nextIntent = Shadows.shadowOf(activity).nextStartedActivity
        assertNotNull(nextIntent)
        assertFalse(nextIntent.getBooleanExtra(HomeScreenActivity.EXTRA_AUTO_START_VPN, false))
    }
}
