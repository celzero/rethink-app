/* Copyright 2026 RethinkDNS and its authors. Licensed under Apache-2.0. */
package com.celzero.bravedns.ui.fragment

import android.app.Application
import androidx.compose.ui.test.*
import com.celzero.bravedns.R
import com.celzero.bravedns.ui.fixture.SafeDnsHostTest
import com.celzero.bravedns.database.DnsProxyEndpoint
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "en-rUS-w360dp-h800dp")
class DnsSettingsFragmentTest : SafeDnsHostTest() {
    @Test fun dnsControlsRecoverWhenProxyNoLongerUsesAnApp() {
        val proxy = mockk<DnsProxyEndpoint>()
        every { config.isDnsProxyActive() } returns true
        coEvery { config.getSelectedDnsProxyDetails() } returns proxy
        every { preferences.excludeAppsInProxy } returns false

        fun resumeWith(app: String, enabled: Boolean) {
            host.pause()
            every { proxy.proxyAppName } returns app
            host.resume()
            val expected = if (enabled) isEnabled() else isNotEnabled()
            compose.waitUntil(5_000) {
                listOf("dcProxyDnsRl", "dcPreventDnsLeaksRl").all { key ->
                    compose.onAllNodes(hasTestTag("dns-switch-$key") and expected)
                        .fetchSemanticsNodes().isNotEmpty()
                }
            }
        }
        resumeWith("org.example.proxy", false)
        resumeWith("Nobody", true)
        resumeWith("org.example.proxy", false)
        resumeWith(activity.getString(R.string.cd_custom_dns_proxy_default_app), true)
    }

    @Test fun automationChangeUpdatesWarningWhileVisible() {
        compose.onNodeWithTag("dns-automation").assertDoesNotExist()
        every { preferences.dnsTaskerAutomationEnabled } returns true
        every { preferences.appTriggerPackages } returns ""
        compose.runOnIdle {
            preferences.sharedPreferences.edit()
                .putBoolean(com.celzero.bravedns.service.PersistentState.DNS_TASKER_AUTOMATION_ENABLED, true)
                .apply()
        }
        compose.onNodeWithTag("dns-automation").performScrollTo().assertIsDisplayed()
    }

    @Test fun captivePortalPreferenceRemainsAvailableAfterMigration() {
        compose.onNodeWithTag("dns-switch-dcCaptivePortalRl").performScrollTo().assertIsOff()
    }
    @Test fun testDnsSettingsDisplay() {
        compose.onNodeWithTag("dns-choice-network").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("dns-choice-custom").performScrollTo().assertIsDisplayed()
        assertTrue(activity.supportFragmentManager.fragments.any { it is DnsSettingsFragment })
    }
    @Test fun restoreDialogCancelDoesNotWriteSettingsOrInitializeAnyManager() {
        compose.onNodeWithTag("dns-restore").performClick()
        compose.onNodeWithTag("dns-dialog-positive").assertIsDisplayed()
        compose.onNodeWithTag("dns-dialog-secondary").performClick()
        compose.onNodeWithTag("dns-dialog-positive").assertDoesNotExist()
        // Strict preference/config mocks reject every write; no blanket relaxed managers.
    }
    @Test fun selectedNetworkDnsOpensSyntheticServerInfoAndDismisses() {
        compose.onNodeWithTag("dns-choice-network").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("192.0.2.53").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("192.0.2.53").assertIsDisplayed()
        compose.onNodeWithTag("dns-dialog-positive").performClick()
        compose.onNodeWithText("192.0.2.53").assertDoesNotExist()
    }
}
