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
package com.celzero.bravedns.ui.fragment

import android.content.Context
import android.net.VpnService
import android.widget.Toast
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celzero.bravedns.R
import com.celzero.bravedns.util.Utilities
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [28])
class HomeScreenFragmentCrashRegressionTest {

    private lateinit var appContext: Context

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    // Issue #1 (Crashlytics 4fa87234): viewBinding / requireView() crash when view is destroyed
    @Test
    fun `syncDnsStatus returns safely when fragment view is null`() {
        val fragment = HomeScreenFragment()
        val method = HomeScreenFragment::class.java.getDeclaredMethod("syncDnsStatus")
        method.isAccessible = true

        // Must return cleanly without throwing IllegalStateException from requireView()/viewBinding
        method.invoke(fragment)
    }

    @Test
    fun `updateActiveSinceUi returns safely when fragment view is null`() {
        val fragment = HomeScreenFragment()
        val method = HomeScreenFragment::class.java.getDeclaredMethod("updateActiveSinceUi")
        method.isAccessible = true

        method.invoke(fragment)
    }

    @Test
    fun `isAnotherVpnActive returns false when fragment is detached`() {
        val fragment = HomeScreenFragment()
        val method = HomeScreenFragment::class.java.getDeclaredMethod("isAnotherVpnActive")
        method.isAccessible = true

        val result = method.invoke(fragment) as Boolean
        assertFalse(result)
    }

    // Issue #2 (Crashlytics 8719fb0d): VpnService.prepare() SecurityException on multi-user/cloned installs
    @Test
    fun `prepareVpnService catches SecurityException and shows failure toast`() {
        mockkStatic(VpnService::class)
        mockkObject(Utilities)
        every { VpnService.prepare(any()) } throws
            SecurityException("com.celzero.bravedns does not belong to uid 10265")
        every { Utilities.showToastUiCentered(any(), any(), any()) } just runs

        val fragment = spyk(HomeScreenFragment())
        every { fragment.context } returns appContext
        every { fragment.getString(R.string.hsf_vpn_prepare_failure) } returns "VPN prepare failed"

        val method = HomeScreenFragment::class.java.getDeclaredMethod("prepareVpnService")
        method.isAccessible = true

        val prepared = method.invoke(fragment) as Boolean
        assertFalse("prepareVpnService must return false on SecurityException", prepared)
        verify(exactly = 1) {
            Utilities.showToastUiCentered(appContext, "VPN prepare failed", Toast.LENGTH_LONG)
        }
    }

    @Test
    fun `prepareVpnService returns false safely when fragment is detached`() {
        val fragment = HomeScreenFragment()
        val method = HomeScreenFragment::class.java.getDeclaredMethod("prepareVpnService")
        method.isAccessible = true

        val prepared = method.invoke(fragment) as Boolean
        assertFalse(prepared)
    }
}
