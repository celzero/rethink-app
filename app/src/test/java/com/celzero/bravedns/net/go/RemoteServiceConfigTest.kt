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

    @Test
    fun normalizeServerKeyMapsAutoAliasesAndPreservesChildKeys() {
        assertEquals(RemoteServiceConfig.AUTO_KEY, RemoteServiceConfig.normalizeServerKey(null))
        assertEquals(RemoteServiceConfig.AUTO_KEY, RemoteServiceConfig.normalizeServerKey(""))
        assertEquals(RemoteServiceConfig.AUTO_KEY, RemoteServiceConfig.normalizeServerKey("   "))
        assertEquals(RemoteServiceConfig.AUTO_KEY, RemoteServiceConfig.normalizeServerKey("auto"))
        assertEquals(RemoteServiceConfig.AUTO_KEY, RemoteServiceConfig.normalizeServerKey("AUTO"))
        assertEquals(RemoteServiceConfig.AUTO_KEY, RemoteServiceConfig.normalizeServerKey("wgyrpn"))
        assertTrue(RemoteServiceConfig.isAutoServerKey("auto"))

        assertEquals("us-nyc-01", RemoteServiceConfig.normalizeServerKey(" us-nyc-01 "))
        assertFalse(RemoteServiceConfig.isAutoServerKey("us-nyc-01"))
    }

    @Test
    fun serverPortsJsonRoundTripsValidNonAutoPortsAndIgnoresMalformedInput() {
        val original = linkedMapOf(
            "AUTO" to RemoteServicePortPair(1080, 8080),
            "us-nyc" to RemoteServicePortPair(1081, 8081),
            "de-fra" to RemoteServicePortPair(0, 8082),
            "jp-tyo" to RemoteServicePortPair(0, 0),
            "bad-port" to RemoteServicePortPair(80, 70000)
        )
        val json = RemoteServiceConfig.encodeServerPortsJson(original)
        val decoded = RemoteServiceConfig.parseServerPortsJson(json)

        assertFalse(decoded.containsKey("AUTO"))
        assertFalse(decoded.containsKey("jp-tyo"))
        assertFalse(decoded.containsKey("bad-port"))
        assertEquals(RemoteServicePortPair(1081, 8081), decoded["us-nyc"])
        assertEquals(RemoteServicePortPair(0, 8082), decoded["de-fra"])

        assertTrue(RemoteServiceConfig.parseServerPortsJson("").isEmpty())
        assertTrue(RemoteServiceConfig.parseServerPortsJson("{not-json").isEmpty())
        assertEquals(
            8082,
            RemoteServiceConfig.configuredPort(
                serverKey = "de-fra",
                type = GoVpnAdapter.RemoteServiceType.HTTP,
                autoSocks5Port = 1080,
                autoHttpPort = 8080,
                serverPortsJson = json
            )
        )
        assertEquals(
            1080,
            RemoteServiceConfig.configuredPort(
                serverKey = "AUTO",
                type = GoVpnAdapter.RemoteServiceType.SOCKS5,
                autoSocks5Port = 1080,
                autoHttpPort = 8080,
                serverPortsJson = json
            )
        )
    }

    @Test
    fun findPortConflictDetectsConfiguredAndRunningCrossServerCollisions() {
        val configured = mapOf(
            RemoteServiceConfig.AUTO_KEY to RemoteServicePortPair(1080, 8080),
            "us-nyc" to RemoteServicePortPair(1081, 0),
            "de-fra" to RemoteServicePortPair(0, 8082)
        )
        val running = mapOf(
            GoVpnAdapter.RemoteServiceKey.of("jp-tyo", GoVpnAdapter.RemoteServiceType.SOCKS5) to 46100
        )

        // Auto port never conflicts
        assertNull(
            RemoteServiceConfig.findPortConflict(
                "nl-ams",
                GoVpnAdapter.RemoteServiceType.SOCKS5,
                RemoteServiceConfig.AUTO_PORT,
                configured,
                running
            )
        )

        // Same server and same type does not conflict with itself
        assertNull(
            RemoteServiceConfig.findPortConflict(
                "us-nyc",
                GoVpnAdapter.RemoteServiceType.SOCKS5,
                1081,
                configured,
                running
            )
        )

        // Collides with another stopped/configured server
        val otherConfigured = RemoteServiceConfig.findPortConflict(
            "nl-ams",
            GoVpnAdapter.RemoteServiceType.HTTP,
            1081,
            configured,
            running
        )
        assertEquals(
            RemoteServicePortConflict("us-nyc", GoVpnAdapter.RemoteServiceType.SOCKS5, 1081),
            otherConfigured
        )

        // Collides with AUTO configured port
        val autoConfigured = RemoteServiceConfig.findPortConflict(
            "nl-ams",
            GoVpnAdapter.RemoteServiceType.SOCKS5,
            8080,
            configured,
            running
        )
        assertEquals(
            RemoteServicePortConflict(RemoteServiceConfig.AUTO_KEY, GoVpnAdapter.RemoteServiceType.HTTP, 8080),
            autoConfigured
        )

        // Collides with an active ephemeral running port on another server
        val runningCollision = RemoteServiceConfig.findPortConflict(
            "nl-ams",
            GoVpnAdapter.RemoteServiceType.SOCKS5,
            46100,
            configured,
            running
        )
        assertEquals(
            RemoteServicePortConflict("jp-tyo", GoVpnAdapter.RemoteServiceType.SOCKS5, 46100),
            runningCollision
        )
    }

    @Test
    fun loopbackDetectionExcludesLoopbackFromRealWifiIp() {
        assertFalse(RemoteServiceConfig.isLoopbackIp(null))
        assertFalse(RemoteServiceConfig.isLoopbackIp(""))
        assertFalse(RemoteServiceConfig.isLoopbackIp("   "))
        assertTrue(RemoteServiceConfig.isLoopbackIp("127.0.0.1"))
        assertTrue(RemoteServiceConfig.isLoopbackIp(" 127.0.1.1 "))
        assertTrue(RemoteServiceConfig.isLoopbackIp("::1"))
        assertTrue(RemoteServiceConfig.isLoopbackIp("[::1]"))
        assertTrue(RemoteServiceConfig.isLoopbackIp("localhost"))
        assertFalse(RemoteServiceConfig.isLoopbackIp("192.168.1.23"))
        assertFalse(RemoteServiceConfig.isLoopbackIp("fd00::1"))

        assertFalse(RemoteServiceConfig.hasRealWifiIp(null))
        assertFalse(RemoteServiceConfig.hasRealWifiIp(""))
        assertFalse(RemoteServiceConfig.hasRealWifiIp("127.0.0.1"))
        assertFalse(RemoteServiceConfig.hasRealWifiIp("::1"))
        assertTrue(RemoteServiceConfig.hasRealWifiIp("192.168.1.23"))
        assertTrue(RemoteServiceConfig.hasRealWifiIp("fd00::1"))
    }

    @Test
    fun urlBindsSpecificIpv4AndIpv6Hosts() {
        val noAuthSocks = RemoteServiceConfig(port = 1080)
        assertEquals("socks5://:1080", noAuthSocks.url("socks5"))
        assertEquals("socks5://:1080", noAuthSocks.url("socks5", "   "))
        assertEquals("socks5://192.168.1.23:1080", noAuthSocks.url("socks5", "192.168.1.23"))
        assertEquals("socks5://[fd00::1]:1080", noAuthSocks.url("socks5", "fd00::1"))
        assertEquals("socks5://[fd00::1]:1080", noAuthSocks.url("socks5", "[fd00::1]"))

        val noAuthHttp = RemoteServiceConfig(port = 8080)
        assertEquals("http://[fe80::1]:8080", noAuthHttp.url("http", "fe80::1%wlan0"))
        assertEquals("http://[fe80::1]:8080", noAuthHttp.url("http", "[fe80::1%eth0]"))

        val authSocks = RemoteServiceConfig(port = 1080, userName = "user name", password = "p@ss:1")
        val authIpv6Url = authSocks.url("socks5", "fe80::2%wlan0")
        assertTrue(authIpv6Url.endsWith("@[fe80::2]:1080"))
        assertEquals(listOf("user name", "p@ss:1"), decodedUserInfo(authIpv6Url))
    }

    @Test
    fun extractLocalBoundPortSupportsGuaIpv6ExpectedBindAndRedactsToString() {
        assertEquals(
            "1080",
            RemoteServiceConfig.extractLocalBoundPort("[2001:db8::1]:1080", "2001:db8::1")
        )
        assertEquals(
            "1080",
            RemoteServiceConfig.extractLocalBoundPort("[2001:db8::1]:1080", "[2001:db8::1%eth0]")
        )
        assertEquals(
            "",
            RemoteServiceConfig.extractLocalBoundPort("[2001:db8::2]:1080", "2001:db8::1")
        )
        assertTrue(RemoteServiceConfig.isLoopbackIp("::ffff:127.0.0.1"))

        val secretCfg = RemoteServiceConfig(port = 1080, userName = "alice", password = "s3cr3t-password")
        val rendered = secretCfg.toString()
        assertFalse(rendered.contains("alice"))
        assertFalse(rendered.contains("s3cr3t-password"))
        assertTrue(rendered.contains("port=1080"))
    }
}
