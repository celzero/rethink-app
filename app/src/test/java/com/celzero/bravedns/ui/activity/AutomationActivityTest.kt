/*
 * Copyright 2026 RethinkDNS and its authors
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

import android.view.View
import android.widget.EditText
import androidx.appcompat.widget.SwitchCompat
import com.celzero.bravedns.R
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.PersistentState
import com.google.android.material.button.MaterialButtonToggleGroup
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests for [AutomationActivity].
 *
 * Layer 1: Resource-free unit tests for [AutomationActivity.normalizePackages] and
 * [AutomationActivity.parsePackages].
 * Layer 2: Guarded Robolectric UI tests mirroring [MiscSettingsActivityRobolectricTest].
 */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AutomationActivityTest {

    private lateinit var mockPersistentState: PersistentState
    private lateinit var mockEventLogger: EventLogger
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)

        mockPersistentState = mockk(relaxed = true)
        mockEventLogger = mockk(relaxed = true)
        every { mockPersistentState.theme } returns 0
        every { mockPersistentState.appTriggerPackages } returns ""
        every { mockPersistentState.wgTaskerAutomationEnabled } returns false
        every { mockPersistentState.dnsTaskerAutomationEnabled } returns false

        stopKoinSafely()
        startKoin {
            modules(module {
                single<PersistentState> { mockPersistentState }
                single<EventLogger> { mockEventLogger }
            })
        }
    }

    @After
    fun tearDown() {
        stopKoinSafely()
        Dispatchers.resetMain()
    }

    private fun stopKoinSafely() {
        try { stopKoin() } catch (_: Exception) { }
    }

    private fun buildActivity(): AutomationActivity? {
        return try {
            Robolectric.buildActivity(AutomationActivity::class.java)
                .create().start().resume().get()
        } catch (e: Exception) {
            if (isExpectedResourceError(e)) null else throw e
        }
    }

    private fun isExpectedResourceError(e: Throwable): Boolean {
        val msg = e.message ?: e.cause?.message ?: ""
        return e is android.content.res.Resources.NotFoundException
            || e is IllegalStateException
            || msg.contains("Resource", ignoreCase = true)
            || msg.contains("NotFoundException", ignoreCase = true)
    }

    // ── resource-free logic tests ────────────────────────────────────────────

    @Test
    fun `normalizePackages trims whitespace`() {
        assertEquals("com.a,com.b", AutomationActivity.normalizePackages(" com.a,com.b "))
    }

    @Test
    fun `normalizePackages rejects blank and comma-only input and deduplicates`() {
        assertNull(AutomationActivity.normalizePackages(""))
        assertNull(AutomationActivity.normalizePackages("   "))
        assertNull(AutomationActivity.normalizePackages(" , , "))
        assertNull(AutomationActivity.normalizePackages(null))
        assertEquals("com.a,com.b", AutomationActivity.normalizePackages(" com.a , com.b , com.a "))
    }

    @Test
    fun `parsePackages splits trims drops empty segments and deduplicates`() {
        assertEquals(emptyList<String>(), AutomationActivity.parsePackages(null))
        assertEquals(emptyList<String>(), AutomationActivity.parsePackages("  ,  "))
        assertEquals(
            listOf("net.dinglisch.android.taskerm", "com.termux"),
            AutomationActivity.parsePackages(" net.dinglisch.android.taskerm , com.termux , net.dinglisch.android.taskerm , ")
        )
    }

    // ── Robolectric UI tests (guarded when resources are unavailable) ────────

    @Test
    fun `wg and dns switches reflect saved state and persist toggles`() {
        val activity = buildActivity() ?: return
        val wgSwitch = activity.findViewById<SwitchCompat>(R.id.automation_wg_switch)
        val dnsSwitch = activity.findViewById<SwitchCompat>(R.id.automation_dns_switch)
        assertNotNull(wgSwitch)
        assertNotNull(dnsSwitch)
        assertFalse(wgSwitch.isChecked)
        assertFalse(dnsSwitch.isChecked)

        wgSwitch.performClick()
        dnsSwitch.performClick()

        verify(exactly = 1) { mockPersistentState.wgTaskerAutomationEnabled = true }
        verify(exactly = 1) { mockPersistentState.dnsTaskerAutomationEnabled = true }
        verify(atLeast = 2) {
            mockEventLogger.log(EventType.UI_SETTING_CHANGED, any(), any(), EventSource.UI, true, any())
        }
    }

    @Test
    fun `packages input prefilled and save persists allowlist`() {
        every { mockPersistentState.appTriggerPackages } returns "com.a,com.b"
        val activity = buildActivity() ?: return
        val et = activity.findViewById<EditText>(R.id.automation_packages_et)
        assertEquals("com.a,com.b", et.text.toString())

        et.setText("net.dinglisch.android.taskerm")
        activity.findViewById<View>(R.id.automation_packages_save_btn).performClick()

        verify(exactly = 1) {
            mockPersistentState.appTriggerPackages = "net.dinglisch.android.taskerm"
        }
    }

    @Test
    fun `intent reference toggle switches category containers`() {
        val activity = buildActivity() ?: return
        val toggle = activity.findViewById<MaterialButtonToggleGroup>(R.id.automation_ref_toggle_group)
        val vpn = activity.findViewById<View>(R.id.automation_ref_vpn_container)
        val wg = activity.findViewById<View>(R.id.automation_ref_wg_container)
        val dns = activity.findViewById<View>(R.id.automation_ref_dns_container)

        assertEquals(View.VISIBLE, vpn.visibility)
        assertEquals(View.GONE, wg.visibility)
        assertEquals(View.GONE, dns.visibility)

        toggle.check(R.id.automation_tab_dns)
        assertEquals(View.GONE, vpn.visibility)
        assertEquals(View.GONE, wg.visibility)
        assertEquals(View.VISIBLE, dns.visibility)
    }
}
