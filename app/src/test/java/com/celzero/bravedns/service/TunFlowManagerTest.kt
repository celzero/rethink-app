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
package com.celzero.bravedns.service

import com.celzero.bravedns.util.InternetProtocol
import com.celzero.firestack.intra.Mark
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TunFlowManagerTest : KoinTest {

    companion object {
        // TunFlowManager is a Kotlin object whose `by inject<>()` delegates are
        // resolved once and cached, so this mock must be shared across test instances.
        private val persistentState = mockk<PersistentState>(relaxed = true)
    }

    @Before
    fun setUp() {
        stopKoin()
        startKoin {
            modules(module {
                single { persistentState }
            })
        }
        clearMocks(persistentState)
        every { persistentState.customLanIpMode } returns false
        every { persistentState.customLanDnsIpv4 } returns ""
        every { persistentState.customLanDnsIpv6 } returns ""
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv4.id
    }

    @After
    fun tearDown() {
        stopKoin()
        unmockkAll()
    }

    @Test
    fun `default LAN IP mode matches expected DNS IPs per protocol`() {
        every { persistentState.customLanIpMode } returns false

        every { persistentState.internetProtocolType } returns InternetProtocol.IPv4.id
        assertTrue(TunFlowManager.isVpnDns("10.111.222.3"))
        assertFalse(TunFlowManager.isVpnDns("fd66:f83a:c650::3"))
        assertFalse(TunFlowManager.isVpnDns("1.1.1.1"))

        every { persistentState.internetProtocolType } returns InternetProtocol.IPv6.id
        assertFalse(TunFlowManager.isVpnDns("10.111.222.3"))
        assertTrue(TunFlowManager.isVpnDns("fd66:f83a:c650::3"))
        assertFalse(TunFlowManager.isVpnDns("2606:4700:4700::1111"))

        every { persistentState.internetProtocolType } returns InternetProtocol.IPv46.id
        assertTrue(TunFlowManager.isVpnDns("10.111.222.3"))
        assertTrue(TunFlowManager.isVpnDns("fd66:f83a:c650::3"))
        assertFalse(TunFlowManager.isVpnDns("8.8.8.8"))

        every { persistentState.internetProtocolType } returns InternetProtocol.ALWAYSv46.id
        assertTrue(TunFlowManager.isVpnDns("10.111.222.3"))
        assertTrue(TunFlowManager.isVpnDns("fd66:f83a:c650::3"))
        assertFalse(TunFlowManager.isVpnDns("2001:4860:4860::8888"))
    }

    @Test
    fun `custom LAN IPv6 mode returns true for custom IPv6 DNS and false for IPv4`() {
        every { persistentState.customLanIpMode } returns true
        every { persistentState.customLanDnsIpv4 } returns "10.99.99.3/24"
        every { persistentState.customLanDnsIpv6 } returns "fd00:1234::3/120"
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv6.id

        assertTrue(TunFlowManager.isVpnDns("fd00:1234::3"))
        assertFalse(TunFlowManager.isVpnDns("10.99.99.3"))
        assertFalse(TunFlowManager.isVpnDns("fd66:f83a:c650::3"))
    }

    @Test
    fun `custom LAN IPv6 mode canonicalizes uppercase and uncompressed IPv6`() {
        every { persistentState.customLanIpMode } returns true
        every { persistentState.customLanDnsIpv6 } returns "FD00:1234:0000::3/120"
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv6.id

        assertTrue(TunFlowManager.isVpnDns("fd00:1234::3"))

        every { persistentState.customLanDnsIpv6 } returns "fd00:1234::3/120"
        assertTrue(TunFlowManager.isVpnDns("FD00:1234:0000:0000:0000:0000:0000:0003"))
    }

    @Test
    fun `custom LAN IP mode matches expected DNS IPs for IPv4 IPv46 and ALWAYSv46`() {
        every { persistentState.customLanIpMode } returns true
        every { persistentState.customLanDnsIpv4 } returns "10.99.99.3/24"
        every { persistentState.customLanDnsIpv6 } returns "fd00:1234::3/120"

        every { persistentState.internetProtocolType } returns InternetProtocol.IPv4.id
        assertTrue(TunFlowManager.isVpnDns("10.99.99.3"))
        assertFalse(TunFlowManager.isVpnDns("fd00:1234::3"))

        every { persistentState.internetProtocolType } returns InternetProtocol.IPv46.id
        assertTrue(TunFlowManager.isVpnDns("10.99.99.3"))
        assertTrue(TunFlowManager.isVpnDns("fd00:1234::3"))
        assertFalse(TunFlowManager.isVpnDns("10.111.222.3"))

        every { persistentState.internetProtocolType } returns InternetProtocol.ALWAYSv46.id
        assertTrue(TunFlowManager.isVpnDns("10.99.99.3"))
        assertTrue(TunFlowManager.isVpnDns("fd00:1234::3"))
        assertFalse(TunFlowManager.isVpnDns("fd66:f83a:c650::3"))
    }

    @Test
    fun `blank ip with blank custom LAN DNS returns false`() {
        every { persistentState.customLanIpMode } returns true
        every { persistentState.customLanDnsIpv4 } returns ""
        every { persistentState.customLanDnsIpv6 } returns ""

        for (proto in listOf(
            InternetProtocol.IPv4.id,
            InternetProtocol.IPv6.id,
            InternetProtocol.IPv46.id,
            InternetProtocol.ALWAYSv46.id
        )) {
            every { persistentState.internetProtocolType } returns proto
            assertFalse(TunFlowManager.isVpnDns(""))
            assertFalse(TunFlowManager.isVpnDns("   "))
        }
    }

    @Test
    fun `parseDomainsCsv returns empty list for null empty and blank comma inputs`() {
        assertEquals(emptyList<String>(), TunFlowManager.parseDomainsCsv(null))
        assertEquals(emptyList<String>(), TunFlowManager.parseDomainsCsv(""))
        assertEquals(emptyList<String>(), TunFlowManager.parseDomainsCsv("   "))
        assertEquals(emptyList<String>(), TunFlowManager.parseDomainsCsv(" , "))
        assertEquals(emptyList<String>(), TunFlowManager.parseDomainsCsv(",,,"))
    }

    @Test
    fun `parseDomainsCsv trims and filters blank entries while preserving valid domains`() {
        assertEquals(
            listOf("a.com", "b.com"),
            TunFlowManager.parseDomainsCsv("a.com, b.com")
        )
        assertEquals(
            listOf("a.com", "b.com"),
            TunFlowManager.parseDomainsCsv(" , a.com , , b.com , ")
        )
        assertEquals(
            "a.com",
            TunFlowManager.parseDomainsCsv(" , a.com , b.com").firstOrNull() ?: ""
        )
        assertEquals(
            "",
            TunFlowManager.parseDomainsCsv(" , ").firstOrNull() ?: ""
        )
    }

    @Test
    fun `handleFlowing handles null mark and uncached cid cleanly without exception`() {
        // Null mark must return cleanly without throwing (and without triggering gojni in JVM tests).
        TunFlowManager.handleFlowing(null)

        // Single-proxy flows are not cached in trackedConnMetaData; lookup must return null.
        assertEquals(
            null,
            TunFlowManager.getConnTrackerMetaData("uncached-single-proxy-cid")
        )
    }
}
