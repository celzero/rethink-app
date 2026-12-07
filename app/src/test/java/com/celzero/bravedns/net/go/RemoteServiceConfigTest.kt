/*
 * Copyright 2026 Rethink DNS and its authors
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
package com.celzero.bravedns.net.go

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

class RemoteServiceConfigTest {

    // user-info portion of scheme://user:pass@:port
    private fun userInfo(url: String): String {
        return url.substringAfter("://").substringBefore('@')
    }

    // go's url parser only percent-decodes, never turns + into a space
    private fun decodedUserInfo(url: String): List<String> {
        return userInfo(url).split(':').map { URLDecoder.decode(it, Charsets.UTF_8) }
    }

    @Test
    fun blankPortIsAuto() {
        assertEquals(RemoteServiceConfig.AUTO_PORT, RemoteServiceConfig.parsePort(""))
        assertEquals(RemoteServiceConfig.AUTO_PORT, RemoteServiceConfig.parsePort("   "))
        assertEquals(1024, RemoteServiceConfig.parsePort("1024"))
        assertEquals(1080, RemoteServiceConfig.parsePort(" 1080 "))
        assertEquals(65535, RemoteServiceConfig.parsePort("65535"))
    }

    @Test
    fun unbindableOrMalformedPortIsRejected() {
        assertNull(RemoteServiceConfig.parsePort("80"))
        assertNull(RemoteServiceConfig.parsePort("1023"))
        assertNull(RemoteServiceConfig.parsePort("65536"))
        assertNull(RemoteServiceConfig.parsePort("-1"))
        assertNull(RemoteServiceConfig.parsePort("abc"))
        assertNull(RemoteServiceConfig.parsePort("1080.0"))
    }

    @Test
    fun authNeedsBothFields() {
        val none = RemoteServiceConfig(port = 1080)
        assertFalse(none.hasAuth)
        assertTrue(none.isAuthComplete)
        assertTrue(none.isValid)

        val both = RemoteServiceConfig(port = 1080, userName = "user", password = "secret")
        assertTrue(both.hasAuth)
        assertTrue(both.isAuthComplete)
        assertTrue(both.isValid)

        val userOnly = RemoteServiceConfig(port = 1080, userName = "user")
        assertFalse(userOnly.hasAuth)
        assertFalse(userOnly.isAuthComplete)
        assertFalse(userOnly.isValid)

        val passwordOnly = RemoteServiceConfig(port = 1080, password = "secret")
        assertFalse(passwordOnly.hasAuth)
        assertFalse(passwordOnly.isAuthComplete)
        assertFalse(passwordOnly.isValid)
    }

    @Test
    fun requiredAuthRejectsBlankOrPartialCredentials() {
        assertTrue(RemoteServiceConfig().isAuthValid(false))
        assertFalse(RemoteServiceConfig().isAuthValid(true))
        assertFalse(RemoteServiceConfig(userName = "user").isAuthValid(true))
        assertFalse(RemoteServiceConfig(password = "secret").isAuthValid(true))
        assertFalse(RemoteServiceConfig(userName = "user", password = " ").isAuthValid(true))
        assertTrue(RemoteServiceConfig(userName = "user", password = "secret").isAuthValid(true))
    }

    @Test
    fun outOfRangeOrPrivilegedPortFailsValidation() {
        assertFalse(RemoteServiceConfig(port = -1).isValid)
        assertFalse(RemoteServiceConfig(port = 80).isValid)
        assertFalse(RemoteServiceConfig(port = 1023).isValid)
        assertFalse(RemoteServiceConfig(port = 65536).isValid)
        assertTrue(RemoteServiceConfig().isValid)
        assertTrue(RemoteServiceConfig(port = 1024).isValid)
        assertTrue(RemoteServiceConfig(port = 65535).isValid)
    }

    @Test
    fun whitespaceOnlyCredentialsFailValidation() {
        assertFalse(RemoteServiceConfig(userName = "user", password = "   ").isValid)
        assertFalse(RemoteServiceConfig(userName = "   ", password = "secret").isValid)
        assertFalse(RemoteServiceConfig(userName = "   ", password = "   ").hasAuth)
    }

    @Test
    fun urlWithoutAuthCarriesNoUserInfo() {
        assertEquals("socks5://:1080", RemoteServiceConfig(port = 1080).url("socks5"))
        assertEquals("http://:0", RemoteServiceConfig().url("http"))
    }

    @Test
    fun halfSetCredentialsCarryNoUserInfo() {
        assertEquals("socks5://:1080", RemoteServiceConfig(port = 1080, userName = "user").url("socks5"))
    }

    @Test
    fun userInfoSurvivesPercentDecoding() {
        val user = "us er@:/*+#~%'\"!?&=,\$;é"
        val password = "p@ss w:rd/#@+*~%"
        val url = RemoteServiceConfig(port = 1080, userName = user, password = password).url("socks5")
        val info = userInfo(url)

        assertFalse(info, info.contains("+"))
        assertFalse(info, info.contains(" "))
        assertEquals(":1080", url.substringAfter('@'))
        assertEquals(listOf(user, password), decodedUserInfo(url))
    }

    @Test
    fun userInfoIsSingleFieldWide() {
        val url = RemoteServiceConfig(port = 1080, userName = "a:b", password = "c@d").url("http")
        assertEquals("a%3Ab:c%40d", userInfo(url))
        assertEquals(":1080", url.substringAfter('@'))
    }

    @Test
    fun extractLocalBoundPortAcceptsWildcardAndLocalAddressesOnly() {
        assertEquals("1080", RemoteServiceConfig.extractLocalBoundPort(":1080"))
        assertEquals("49152", RemoteServiceConfig.extractLocalBoundPort("0.0.0.0:49152"))
        assertEquals("49152", RemoteServiceConfig.extractLocalBoundPort("[::]:49152"))
        assertEquals("49152", RemoteServiceConfig.extractLocalBoundPort("127.0.0.1:49152"))
        assertEquals("49152", RemoteServiceConfig.extractLocalBoundPort("[::1]:49152"))
        assertEquals("49152", RemoteServiceConfig.extractLocalBoundPort("192.168.1.25:49152"))
        assertEquals("49152", RemoteServiceConfig.extractLocalBoundPort("[fd00::1]:49152"))

        // Unbound / malformed / leaked upstream proxy addresses must be rejected
        assertEquals("", RemoteServiceConfig.extractLocalBoundPort(""))
        assertEquals("", RemoteServiceConfig.extractLocalBoundPort(":0"))
        assertEquals("", RemoteServiceConfig.extractLocalBoundPort("0.0.0.0:0"))
        assertEquals("", RemoteServiceConfig.extractLocalBoundPort("[::]:0"))
        assertEquals("", RemoteServiceConfig.extractLocalBoundPort("[::]"))
        assertEquals("", RemoteServiceConfig.extractLocalBoundPort("146.70.244.4:65142"))
        assertEquals("", RemoteServiceConfig.extractLocalBoundPort("100.97.143.121:39806"))
    }

    @Test
    fun displayUrlPrefersLanIpAndFallsBackToLoopbackInsteadOfWildcardOrRemote() {
        assertEquals(
            "socks5://192.168.1.42:1080",
            RemoteServiceConfig.displayUrl("socks5", ":1080", "1080", "192.168.1.42")
        )
        assertEquals(
            "socks5://127.0.0.1:1080",
            RemoteServiceConfig.displayUrl("socks5", ":1080", "1080", "")
        )
        assertEquals(
            "http://127.0.0.1:8080",
            RemoteServiceConfig.displayUrl("http", "[::]:8080", "8080", "")
        )
        assertEquals(
            "socks5://127.0.0.1:1080",
            RemoteServiceConfig.displayUrl("socks5", "146.70.244.4:65142", "1080", "")
        )
        assertEquals(
            "socks5://192.168.0.10:1080",
            RemoteServiceConfig.displayUrl("socks5", "192.168.0.10:1080", "1080", "")
        )
        assertEquals(
            "socks5://[::1]:1080",
            RemoteServiceConfig.displayUrl("socks5", "[::1]:1080", "1080", "")
        )
        assertEquals("", RemoteServiceConfig.displayUrl("socks5", ":0", "0", "192.168.1.42"))
        assertEquals("", RemoteServiceConfig.displayUrl("socks5", ":1080", "", "192.168.1.42"))
    }

    @Test
    fun hasPortConflictRejectsMatchingFixedPortsAndAllowsAuto() {
        assertFalse(RemoteServiceConfig.hasPortConflict(RemoteServiceConfig.AUTO_PORT, RemoteServiceConfig.AUTO_PORT))
        assertFalse(RemoteServiceConfig.hasPortConflict(1080, RemoteServiceConfig.AUTO_PORT))
        assertFalse(RemoteServiceConfig.hasPortConflict(1080, 8080))
        assertTrue(RemoteServiceConfig.hasPortConflict(1080, 1080))
    }
}
