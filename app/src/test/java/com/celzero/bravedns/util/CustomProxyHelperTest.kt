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

import com.celzero.bravedns.database.ProxyEndpoint
import com.celzero.bravedns.database.ProxyEndpoint.Companion.DEFAULT_PROXY_TYPE
import com.celzero.bravedns.service.ProxyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomProxyHelperTest {

    @Test
    fun `parseHttpEndpoint preserves legacy https scheme and defaults plain endpoints to http`() {
        val legacyHttps =
            ProxyEndpoint(
                1, "Legacy", ProxyManager.ProxyMode.HTTP.value, DEFAULT_PROXY_TYPE,
                "", "https://alice:pw%201@proxy.example.com:8443", 0, "", "",
                true, true, false, 0L, 0,
            )
        val parsedHttps = CustomProxyHelper.parseHttpEndpoint(legacyHttps)
        assertEquals("https", parsedHttps.scheme)
        assertTrue(parsedHttps.isHttps)
        assertEquals("proxy.example.com", parsedHttps.host)
        assertEquals("8443", parsedHttps.port)
        assertEquals("alice", parsedHttps.userName)
        assertEquals("pw 1", parsedHttps.password)

        val plainLegacy =
            ProxyEndpoint(
                2, "HTTP", ProxyManager.ProxyMode.HTTP.value, DEFAULT_PROXY_TYPE,
                "", "192.168.1.50", 3128, "bob", "sec",
                false, true, false, 0L, 0,
            )
        val parsedPlain = CustomProxyHelper.parseHttpEndpoint(plainLegacy)
        assertEquals("http", parsedPlain.scheme)
        assertFalse(parsedPlain.isHttps)
        assertEquals("192.168.1.50", parsedPlain.host)
        assertEquals("3128", parsedPlain.port)
        assertEquals("bob", parsedPlain.userName)
        assertEquals("sec", parsedPlain.password)
    }

    @Test
    fun `buildHttpEndpointUrl formats ipv4, ipv6, credentials, and scheme cleanly`() {
        assertEquals(
            "http://alice:p%40ss@127.0.0.1:8118",
            CustomProxyHelper.buildHttpEndpointUrl("http", "127.0.0.1", 8118, "alice", "p@ss"),
        )
        assertEquals(
            "http://[::1]:8118",
            CustomProxyHelper.buildHttpEndpointUrl("http", "::1", 8118, "", ""),
        )
        assertEquals(
            "https://proxy.example.com:8443",
            CustomProxyHelper.buildHttpEndpointUrl("https", "proxy.example.com", 8443, "", ""),
        )
    }

    @Test
    fun `displayTitle prefers custom profile name and falls back to endpoint for generic names`() {
        val named =
            ProxyEndpoint(
                1, "Office Proxy", ProxyManager.ProxyMode.SOCKS5.value, DEFAULT_PROXY_TYPE,
                "", "10.0.0.5", 1080, "", "", false, true, false, 0L, 0,
            )
        assertEquals("Office Proxy", CustomProxyHelper.displayTitle(named))

        val genericS5 =
            ProxyEndpoint(
                1, "SOCKS5", ProxyManager.ProxyMode.SOCKS5.value, DEFAULT_PROXY_TYPE,
                "", "127.0.0.1", 9050, "", "", false, false, false, 0L, 0,
            )
        assertEquals("127.0.0.1:9050", CustomProxyHelper.displayTitle(genericS5))

        val genericHttp =
            ProxyEndpoint(
                2, "HTTP", ProxyManager.ProxyMode.HTTP.value, DEFAULT_PROXY_TYPE,
                "", "http://u:p@127.0.0.1:8118", 0, "u", "p", false, true, false, 0L, 0,
            )
        assertEquals("http://127.0.0.1:8118", CustomProxyHelper.displayTitle(genericHttp))
    }

    @Test
    fun `isValidProxyPort rejects zero and out-of-range ports`() {
        assertFalse(CustomProxyHelper.isValidProxyPort(0))
        assertFalse(CustomProxyHelper.isValidProxyPort(-1))
        assertFalse(CustomProxyHelper.isValidProxyPort(65536))
        assertFalse(CustomProxyHelper.isValidProxyPort(null))
        assertTrue(CustomProxyHelper.isValidProxyPort(1080))
        assertTrue(CustomProxyHelper.isValidProxyPort(443))
    }

    @Test
    fun `parseHttpEndpoint handles underscore hosts, plus signs, and fallback credential redaction`() {
        val underscore =
            ProxyEndpoint(
                3, "HTTP", ProxyManager.ProxyMode.HTTP.value, DEFAULT_PROXY_TYPE,
                "", "https://bob:a+b@my_proxy.local:8443", 0, "", "",
                false, true, false, 0L, 0,
            )
        val parsed = CustomProxyHelper.parseHttpEndpoint(underscore)
        assertEquals("https", parsed.scheme)
        assertEquals("my_proxy.local", parsed.host)
        assertEquals("8443", parsed.port)
        assertEquals("bob", parsed.userName)
        assertEquals("a+b", parsed.password)

        val plainPwPlus =
            ProxyEndpoint(
                4, "HTTP", ProxyManager.ProxyMode.HTTP.value, DEFAULT_PROXY_TYPE,
                "", "10.0.0.2", 8080, "", "p+1",
                false, true, false, 0L, 0,
            )
        val parsedPlain = CustomProxyHelper.parseHttpEndpoint(plainPwPlus)
        assertEquals("", parsedPlain.userName)
        assertEquals("p+1", parsedPlain.password)

        val malformedWithCreds =
            ProxyEndpoint(
                5, "HTTP", ProxyManager.ProxyMode.HTTP.value, DEFAULT_PROXY_TYPE,
                "", "http://alice:supersecret@bad host:8118", 0, "alice", "supersecret",
                false, true, false, 0L, 0,
            )
        val redacted = CustomProxyHelper.redactHttpEndpointDisplay(malformedWithCreds)
        assertFalse(redacted.contains("supersecret"))
        assertFalse(redacted.contains("alice"))
    }
}
