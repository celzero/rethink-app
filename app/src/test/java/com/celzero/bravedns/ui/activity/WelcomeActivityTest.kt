/* Copyright 2025 RethinkDNS and its authors. Licensed under Apache-2.0. */
package com.celzero.bravedns.ui.activity

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.view.View
import org.robolectric.shadows.ShadowVpnService
import android.content.res.Configuration
import android.os.Bundle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import com.celzero.bravedns.R
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.ui.HomeScreenActivity
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.Logger
import io.mockk.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Onboarding navigation and permission decisions on the Compose host.
 * A plain Application and strict, memory-only PersistentState replace production startup.
 * Robolectric records the Home Intent; HomeScreenActivity is never created. No permissions,
 * services, manager, database, account, worker, tunnel or network boundary is installed.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "en-rUS-w360dp-h800dp")
class WelcomeActivityTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var persistent: PersistentState
    private var controller: ActivityController<WelcomeActivity>? = null
    private var firstLaunch = true
    private var themeId = Themes.LIGHT.id
    private val writes = mutableListOf<Boolean>()

    @Before fun setUp() {
        stopKoin()
        ShadowVpnService.setPrepareResult(Intent("vpn.consent"))
        persistent = mockk()
        every { persistent.shouldRequestNotificationPermission } returns false
        every { persistent.theme } answers { themeId }
        every { persistent.firstTimeLaunch } answers { firstLaunch }
        every { persistent.firstTimeLaunch = any() } answers {
            firstLaunch = firstArg(); writes += firstArg<Boolean>()
        }
        startKoin { modules(module { single { persistent } }) }
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.v(any(), any()) } just Runs
    }

    @After fun tearDown() { closeHost(); unmockkObject(Logger); stopKoin() }

    private fun launch(saved: Bundle? = null): WelcomeActivity {
        check(controller == null)
        val next = Robolectric.buildActivity(WelcomeActivity::class.java)
        controller = next
        next.create(saved).start().resume().visible()
        compose.waitForIdle()
        return next.get()
    }
    private fun closeHost() {
        controller?.let { it.pause().stop().destroy() }
        controller = null
    }
    private fun next(times: Int = 1) {
        repeat(times) { compose.onNodeWithTag("welcome.next").performClick(); compose.waitForIdle() }
    }
    private fun assertPage(index: Int) {
        compose.onNodeWithContentDescription("${index + 1} / 5").assertIsSelected()
        (0..4).filter { it != index }.forEach {
            compose.onNodeWithContentDescription("${it + 1} / 5").assertIsNotSelected()
        }
    }
    private fun assertCompletion(activity: WelcomeActivity) {
        assertEquals(listOf(false), writes)
        assertFalse(firstLaunch)
        assertTrue(activity.isFinishing)
        val intent = shadowOf(activity).nextStartedActivity
        assertNotNull("Completion must dispatch Home", intent)
        assertEquals(HomeScreenActivity::class.java.name, intent.component?.className)
        assertEquals(activity.packageName, intent.`package`)
        assertNull("Completion must not dispatch a second destination", shadowOf(activity).nextStartedActivity)
    }

    @Test fun testPersistentState_MockBehavior() {
        launch()
        assertTrue(persistent.firstTimeLaunch)
        assertTrue("Opening onboarding must not mark completion", writes.isEmpty())
    }
    @Test fun testWelcomeActivity_CanBeCreated() {
        val activity = launch()
        assertEquals(WelcomeActivity::class.java, activity.javaClass)
        assertFalse(activity.isFinishing)
        compose.onNodeWithTag("welcome.pager").assertIsDisplayed()
    }
    @Test fun testWelcomeActivity_KoinIntegration() {
        launch()
        assertSame(persistent, GlobalContext.get().get<PersistentState>())
        verify(atLeast = 1) { persistent.theme }
    }
    @Test fun testLaunchHomeScreen() {
        val activity = launch()
        activity.launchHomeScreen()
        assertCompletion(activity)
    }
    @Test fun testIsDarkThemeOn() {
        val activity = launch()
        val actual = WelcomeActivity::class.java.getDeclaredMethod("isDarkThemeOn")
            .apply { isAccessible = true }.invoke(activity)
        val expected = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        assertEquals(expected, actual)
    }
    @Test fun testWelcomeActivity_MockInteractions() {
        launch(); next(3)
        assertTrue(firstLaunch)
        assertTrue("Page changes are not completion", writes.isEmpty())
        verify(exactly = 0) { persistent.firstTimeLaunch = any() }
    }
    @Test fun testLayoutsArray() {
        launch()
        (1..5).forEach { compose.onNodeWithContentDescription("$it / 5").assertExists() }
        compose.onNodeWithContentDescription("6 / 5").assertDoesNotExist()
    }
    @Test fun testPersistentStateInjection() {
        themeId = Themes.DARK.id
        launch()
        assertSame(persistent, GlobalContext.get().get<PersistentState>())
        verify(atLeast = 1) { persistent.theme }
        assertEquals(Themes.DARK.id, persistent.theme)
    }
    @Test fun testBackPressHandling() {
        val activity = launch()
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        assertCompletion(activity)
    }
    @Test fun testPageChangeListener_LastPageBehavior() {
        launch(); next(4); assertPage(4)
        compose.onNodeWithTag("welcome.next").assertTextEquals(controller!!.get().getString(R.string.welcome_grant_and_start))
        compose.onNodeWithTag("welcome.skip").assertIsDisplayed()
    }
    @Test fun testViewPager2_ButtonVisibilityOnLastPage() {
        launch(); next(4)
        compose.onNodeWithTag("welcome.next").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithTag("welcome.skip").assertIsDisplayed()
        assertTrue(writes.isEmpty())
    }
    @Test fun testViewPager2_ButtonVisibilityOnFirstPage() {
        val activity = launch(); assertPage(0)
        compose.onNodeWithTag("welcome.next").assertIsDisplayed().assertTextEquals(activity.getString(R.string.next))
        compose.onNodeWithTag("welcome.skip").assertIsDisplayed().assertTextEquals(activity.getString(R.string.skip))
    }
    @Test fun testSkipButton_LaunchesHomeScreen() {
        val activity = launch()
        compose.onNodeWithTag("welcome.skip").performClick()
        assertPage(4)
        compose.onNodeWithTag("welcome.skip").performClick()
        assertCompletion(activity)
    }
    @Test fun testNextButton_AdvancesPage() {
        launch(); assertPage(0)
        for (page in 1..4) { next(); assertPage(page) }
        assertTrue(writes.isEmpty())
    }
    @Test fun testNextButton_OnLastPage_LaunchesHomeScreen() {
        ShadowVpnService.setPrepareResult(null)
        val activity = launch(); next(4)
        compose.onNodeWithTag("welcome.skip").assertDoesNotExist()
        assertTrue(writes.isEmpty()); next()
        assertCompletion(activity)
    }
    @Test fun testWelcomePagerAdapter_ItemCount() {
        launch()
        compose.onAllNodes(hasContentDescription("1 / 5") or hasContentDescription("2 / 5") or
            hasContentDescription("3 / 5") or hasContentDescription("4 / 5") or hasContentDescription("5 / 5")).assertCountEquals(5)
        assertPage(0)
    }
    @Test fun actualActivitySaveRestoreRetainsPageWithoutCompleting() {
        launch(); next(2)
        val saved = Bundle()
        controller!!.pause().saveInstanceState(saved).stop().destroy(); controller = null
        assertEquals(2, saved.getInt("welcome.page"))
        launch(saved); assertPage(2)
        assertTrue(writes.isEmpty())
        next(); assertPage(3)
    }
    @Test fun allStoredThemesRecreateTheActualHostAndRetainOnboardingPage() {
        launch(); next()
        for (theme in Themes.entries) {
            val saved = Bundle()
            controller!!.pause().saveInstanceState(saved).stop().destroy(); controller = null
            themeId = theme.id
            launch(saved); assertPage(1)
            compose.onNodeWithTag("welcome.next").assertHasClickAction()
            assertTrue(writes.isEmpty())
        }
    }
    // Original device suite contracts merged here to capture, rather than launch, Home.
    @Test fun testWelcomeOnboardingFlow() {
        val activity = launch()
        compose.onNodeWithTag("welcome.next").assertTextEquals(activity.getString(R.string.next))
        for (page in 1..4) { next(); assertPage(page) }
        compose.onNodeWithTag("welcome.next").assertTextEquals(activity.getString(R.string.welcome_grant_and_start))
        assertTrue(writes.isEmpty())
    }
    @Test fun backFromSetupReturnsToPreviousPage() {
        val activity = launch()
        compose.onNodeWithTag("welcome.skip").performClick()
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        assertPage(3)
        assertTrue(writes.isEmpty())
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

}
