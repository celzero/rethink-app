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
package com.celzero.bravedns.util

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import com.celzero.bravedns.util.Logger.LOG_TAG_CONNECTION
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class ConnectivityManagerExtensionsTest {

    private lateinit var cm: ConnectivityManager
    private lateinit var network: Network

    @Before
    fun setUp() {
        resetConnectivityManagerLogThrottle()
        cm = mockk(relaxed = true)
        network = mockk(relaxed = true)
        mockkObject(Logger)
        every { Logger.w(any(), any(), any()) } just Runs
    }

    @After
    fun tearDown() {
        resetConnectivityManagerLogThrottle()
        unmockkAll()
    }

    @Test
    fun `safeGetNetworkCapabilities returns capabilities on success`() {
        val cap = mockk<NetworkCapabilities>()
        every { cm.getNetworkCapabilities(network) } returns cap

        assertSame(cap, cm.safeGetNetworkCapabilities(network))
    }

    @Test
    fun `safeGetNetworkCapabilities preserves legitimate null without using fallback`() {
        val fallback = mockk<NetworkCapabilities>()
        every { cm.getNetworkCapabilities(network) } returns null

        assertNull(cm.safeGetNetworkCapabilities(network, fallback))
    }

    @Test
    fun `safeGetNetworkCapabilities returns fallback on SecurityException`() {
        val fallback = mockk<NetworkCapabilities>()
        every { cm.getNetworkCapabilities(network) } throws
            SecurityException("Package android does not belong to 10311")

        assertSame(fallback, cm.safeGetNetworkCapabilities(network, fallback))
        assertNull(cm.safeGetNetworkCapabilities(network))
    }

    @Test
    fun `safeGetNetworkCapabilities returns null without querying cm when network is null`() {
        val fallback = mockk<NetworkCapabilities>()

        assertNull(cm.safeGetNetworkCapabilities(null, fallback))
        verify(exactly = 0) { cm.getNetworkCapabilities(any()) }
    }

    @Test
    fun `safeGetLinkProperties returns link properties on success`() {
        val lp = mockk<LinkProperties>()
        every { cm.getLinkProperties(network) } returns lp

        assertSame(lp, cm.safeGetLinkProperties(network))
    }

    @Test
    fun `safeGetLinkProperties preserves legitimate null without using fallback`() {
        val fallback = mockk<LinkProperties>()
        every { cm.getLinkProperties(network) } returns null

        assertNull(cm.safeGetLinkProperties(network, fallback))
    }

    @Test
    fun `safeGetLinkProperties returns fallback on SecurityException`() {
        val fallback = mockk<LinkProperties>()
        every { cm.getLinkProperties(network) } throws
            SecurityException("Package android does not belong to 10311")

        assertSame(fallback, cm.safeGetLinkProperties(network, fallback))
        assertNull(cm.safeGetLinkProperties(network))
    }

    @Test
    fun `safeGetLinkProperties returns null without querying cm when network is null`() {
        val fallback = mockk<LinkProperties>()

        assertNull(cm.safeGetLinkProperties(null, fallback))
        verify(exactly = 0) { cm.getLinkProperties(any()) }
    }

    @Test
    fun `safeActiveNetwork returns active network on success and null on SecurityException`() {
        every { cm.activeNetwork } returns network
        assertSame(network, cm.safeActiveNetwork())

        every { cm.activeNetwork } throws SecurityException("Package android does not belong to 10311")
        assertNull(cm.safeActiveNetwork())
    }

    @Test
    @Suppress("DEPRECATION")
    fun `safeAllNetworks returns networks on success and empty array on SecurityException`() {
        every { cm.allNetworks } returns arrayOf(network)
        assertArrayEquals(arrayOf(network), cm.safeAllNetworks())

        every { cm.allNetworks } throws SecurityException("Package android does not belong to 10311")
        assertArrayEquals(emptyArray<Network>(), cm.safeAllNetworks())
    }

    @Test
    fun `safeIsActiveNetworkMetered returns metered state on success and defaultValue on SecurityException`() {
        every { cm.isActiveNetworkMetered } returns true
        assertTrue(cm.safeIsActiveNetworkMetered(defaultValue = false))

        every { cm.isActiveNetworkMetered } throws
            SecurityException("Package android does not belong to 10311")
        assertFalse(cm.safeIsActiveNetworkMetered(defaultValue = false))
        assertTrue(cm.safeIsActiveNetworkMetered(defaultValue = true))
    }

    @Test
    fun `SecurityException logging is rate limited per operation`() {
        every { cm.getNetworkCapabilities(network) } throws
            SecurityException("Package android does not belong to 10311")

        cm.safeGetNetworkCapabilities(network)
        cm.safeGetNetworkCapabilities(network)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        cm.safeGetNetworkCapabilities(network)

        verify(exactly = 1) { Logger.w(LOG_TAG_CONNECTION, any(), any()) }

        ShadowSystemClock.advanceBy(Duration.ofSeconds(60))
        cm.safeGetNetworkCapabilities(network)

        verify(exactly = 2) { Logger.w(LOG_TAG_CONNECTION, any(), any()) }
    }

    @Test
    fun `safeActiveNetwork returns null on Samsung NullPointerException and generic RuntimeException`() {
        every { cm.activeNetwork } throws NullPointerException(
            "Attempt to invoke virtual method 'java.lang.String com.samsung.android.feature.SemCscFeature.getString(java.lang.String)' on a null object reference"
        )
        assertNull(cm.safeActiveNetwork())

        every { cm.activeNetwork } throws IllegalStateException("binder dead")
        assertNull(cm.safeActiveNetwork())
    }

    @Test
    fun `safeGetNetworkCapabilities returns fallback on NullPointerException and generic RuntimeException`() {
        val fallback = mockk<NetworkCapabilities>()
        every { cm.getNetworkCapabilities(network) } throws NullPointerException("SemCscFeature null")
        assertSame(fallback, cm.safeGetNetworkCapabilities(network, fallback))
        assertNull(cm.safeGetNetworkCapabilities(network))

        every { cm.getNetworkCapabilities(network) } throws RuntimeException("binder error")
        assertSame(fallback, cm.safeGetNetworkCapabilities(network, fallback))
    }

    @Test
    fun `safeGetLinkProperties returns fallback on NullPointerException and generic RuntimeException`() {
        val fallback = mockk<LinkProperties>()
        every { cm.getLinkProperties(network) } throws NullPointerException("SemCscFeature null")
        assertSame(fallback, cm.safeGetLinkProperties(network, fallback))
        assertNull(cm.safeGetLinkProperties(network))

        every { cm.getLinkProperties(network) } throws RuntimeException("binder error")
        assertSame(fallback, cm.safeGetLinkProperties(network, fallback))
    }

    @Test
    @Suppress("DEPRECATION")
    fun `safeAllNetworks returns empty array on NullPointerException and generic RuntimeException`() {
        every { cm.allNetworks } throws NullPointerException("SemCscFeature null")
        assertArrayEquals(emptyArray<Network>(), cm.safeAllNetworks())

        every { cm.allNetworks } throws RuntimeException("binder error")
        assertArrayEquals(emptyArray<Network>(), cm.safeAllNetworks())
    }

    @Test
    fun `safeIsActiveNetworkMetered returns defaultValue on NullPointerException and generic RuntimeException`() {
        every { cm.isActiveNetworkMetered } throws NullPointerException("SemCscFeature null")
        assertFalse(cm.safeIsActiveNetworkMetered(defaultValue = false))
        assertTrue(cm.safeIsActiveNetworkMetered(defaultValue = true))

        every { cm.isActiveNetworkMetered } throws RuntimeException("binder error")
        assertFalse(cm.safeIsActiveNetworkMetered(defaultValue = false))
        assertTrue(cm.safeIsActiveNetworkMetered(defaultValue = true))
    }

    @Test
    fun `logging includes exception class name and rate limits per operation`() {
        every { cm.activeNetwork } throws NullPointerException("SemCscFeature null")

        cm.safeActiveNetwork()
        cm.safeActiveNetwork()

        verify(exactly = 1) {
            Logger.w(
                LOG_TAG_CONNECTION,
                match { it.contains("cm.activeNetwork: NullPointerException") && it.contains("SemCscFeature null") },
                any()
            )
        }

        ShadowSystemClock.advanceBy(Duration.ofSeconds(60))
        every { cm.activeNetwork } throws IllegalStateException("remote dead")
        cm.safeActiveNetwork()

        verify(exactly = 1) {
            Logger.w(
                LOG_TAG_CONNECTION,
                match { it.contains("cm.activeNetwork: IllegalStateException") && it.contains("remote dead") },
                any()
            )
        }
    }

    @Test(expected = AssertionError::class)
    fun `safeActiveNetwork does not swallow Error`() {
        every { cm.activeNetwork } throws AssertionError("fatal error")
        cm.safeActiveNetwork()
    }

    @Test(expected = AssertionError::class)
    fun `safeGetNetworkCapabilities does not swallow Error`() {
        every { cm.getNetworkCapabilities(network) } throws AssertionError("fatal error")
        cm.safeGetNetworkCapabilities(network)
    }

    @Test(expected = AssertionError::class)
    fun `safeGetLinkProperties does not swallow Error`() {
        every { cm.getLinkProperties(network) } throws AssertionError("fatal error")
        cm.safeGetLinkProperties(network)
    }

    @Test(expected = AssertionError::class)
    @Suppress("DEPRECATION")
    fun `safeAllNetworks does not swallow Error`() {
        every { cm.allNetworks } throws AssertionError("fatal error")
        cm.safeAllNetworks()
    }

    @Test(expected = AssertionError::class)
    fun `safeIsActiveNetworkMetered does not swallow Error`() {
        every { cm.isActiveNetworkMetered } throws AssertionError("fatal error")
        cm.safeIsActiveNetworkMetered()
    }
}
