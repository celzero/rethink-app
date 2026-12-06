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

import com.celzero.firestack.settings.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InternetProtocolTest {

    @Test
    fun `instance helpers match each enum entry`() {
        assertTrue(InternetProtocol.IPv4.isIPv4())
        assertFalse(InternetProtocol.IPv4.isIPv6())
        assertFalse(InternetProtocol.IPv4.isAuto())
        assertFalse(InternetProtocol.IPv4.isAlwaysV46())
        assertFalse(InternetProtocol.IPv4.isDualStack())

        assertFalse(InternetProtocol.IPv6.isIPv4())
        assertTrue(InternetProtocol.IPv6.isIPv6())
        assertFalse(InternetProtocol.IPv6.isAuto())
        assertFalse(InternetProtocol.IPv6.isAlwaysV46())
        assertFalse(InternetProtocol.IPv6.isDualStack())

        assertFalse(InternetProtocol.IPv46.isIPv4())
        assertFalse(InternetProtocol.IPv46.isIPv6())
        assertTrue(InternetProtocol.IPv46.isAuto())
        assertFalse(InternetProtocol.IPv46.isAlwaysV46())
        assertTrue(InternetProtocol.IPv46.isDualStack())

        assertFalse(InternetProtocol.ALWAYSv46.isIPv4())
        assertFalse(InternetProtocol.ALWAYSv46.isIPv6())
        assertFalse(InternetProtocol.ALWAYSv46.isAuto())
        assertTrue(InternetProtocol.ALWAYSv46.isAlwaysV46())
        assertTrue(InternetProtocol.ALWAYSv46.isDualStack())
    }

    @Test
    fun `getInternetProtocol maps ids and falls back to IPv4`() {
        assertEquals(InternetProtocol.IPv4, InternetProtocol.getInternetProtocol(0))
        assertEquals(InternetProtocol.IPv6, InternetProtocol.getInternetProtocol(1))
        assertEquals(InternetProtocol.IPv46, InternetProtocol.getInternetProtocol(2))
        assertEquals(InternetProtocol.ALWAYSv46, InternetProtocol.getInternetProtocol(3))
        assertEquals(InternetProtocol.IPv4, InternetProtocol.getInternetProtocol(-1))
        assertEquals(InternetProtocol.IPv4, InternetProtocol.getInternetProtocol(99))
    }

    @Test
    fun `byProtos maps availability pairs`() {
        assertEquals(InternetProtocol.IPv46, InternetProtocol.byProtos(has4 = true, has6 = true))
        assertEquals(InternetProtocol.IPv4, InternetProtocol.byProtos(has4 = true, has6 = false))
        assertEquals(InternetProtocol.IPv6, InternetProtocol.byProtos(has4 = false, has6 = true))
        assertEquals(InternetProtocol.IPv4, InternetProtocol.byProtos(has4 = false, has6 = false))
    }

    @Test
    fun `companion helpers match protocol ids`() {
        assertFalse(InternetProtocol.isAuto(InternetProtocol.IPv4.id))
        assertFalse(InternetProtocol.isAuto(InternetProtocol.IPv6.id))
        assertTrue(InternetProtocol.isAuto(InternetProtocol.IPv46.id))
        assertFalse(InternetProtocol.isAuto(InternetProtocol.ALWAYSv46.id))

        assertFalse(InternetProtocol.isAlwaysV46(InternetProtocol.IPv4.id))
        assertFalse(InternetProtocol.isAlwaysV46(InternetProtocol.IPv6.id))
        assertFalse(InternetProtocol.isAlwaysV46(InternetProtocol.IPv46.id))
        assertTrue(InternetProtocol.isAlwaysV46(InternetProtocol.ALWAYSv46.id))

        assertFalse(InternetProtocol.isDualStack(InternetProtocol.IPv4.id))
        assertFalse(InternetProtocol.isDualStack(InternetProtocol.IPv6.id))
        assertTrue(InternetProtocol.isDualStack(InternetProtocol.IPv46.id))
        assertTrue(InternetProtocol.isDualStack(InternetProtocol.ALWAYSv46.id))
    }

    @Test
    fun `value returns expected Settings network stack constants`() {
        assertEquals(Settings.Ns4, InternetProtocol.IPv4.value())
        assertEquals(Settings.Ns6, InternetProtocol.IPv6.value())
        assertEquals(Settings.Ns46, InternetProtocol.IPv46.value())
        assertEquals(Settings.Ns46, InternetProtocol.ALWAYSv46.value())
    }
}
