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
package com.celzero.bravedns.pac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class PacScriptTest {

    private fun environment(
        resolver: (String) -> String? = { null },
        time: Long = FIXED_TIME
    ) = PacEnvironment(
        clockMillis = { time },
        zone = TimeZone.getTimeZone("GMT"),
        myIp = { "10.0.0.5" },
        resolver = resolver,
        alert = {}
    )

    private fun evaluate(source: String, url: String, host: String = PacScript.hostOf(url)): PacResult =
        PacScript.compile(source, environment()).findProxyForURL(url, host)

    @Test
    fun `returns direct for a trivial script`() {
        val result = evaluate(
            """
            function FindProxyForURL(url, host) {
                return "DIRECT";
            }
            """.trimIndent(),
            "https://example.com/"
        )
        assertEquals("DIRECT", result.raw)
        assertTrue(result.isDirect)
        assertEquals(PacDirective.Type.DIRECT, result.primary?.type)
    }

    @Test
    fun `returns a fallback chain of proxies`() {
        val result = evaluate(
            """
            function FindProxyForURL(url, host) {
                return "SOCKS5 127.0.0.1:9050; PROXY proxy.example:3128; DIRECT";
            }
            """.trimIndent(),
            "https://example.com/",
            "example.com"
        )
        assertEquals(3, result.directives.size)
        assertEquals(PacDirective(PacDirective.Type.SOCKS5, "127.0.0.1", 9050), result.directives[0])
        assertEquals(PacDirective(PacDirective.Type.PROXY, "proxy.example", 3128), result.directives[1])
        assertTrue(result.directives[2].isDirect)
    }

    @Test
    fun `shExpMatch routes blocked domains through the proxy`() {
        val script = """
            var blocked = ["*.example.com", "blocked.test"];

            function FindProxyForURL(url, host) {
                for (var i = 0; i < blocked.length; i++) {
                    if (shExpMatch(host, blocked[i])) {
                        return "PROXY 10.0.0.1:8080";
                    }
                }
                return "DIRECT";
            }
        """.trimIndent()

        assertEquals(
            PacDirective.Type.PROXY,
            evaluate(script, "https://news.example.com/x").primary?.type
        )
        assertEquals(PacDirective.Type.PROXY, evaluate(script, "https://blocked.test/").primary?.type)
        assertTrue(evaluate(script, "https://example.org/").isDirect)
    }

    @Test
    fun `domain helpers behave per the PAC specification`() {
        val script = """
            function FindProxyForURL(url, host) {
                if (isPlainHostName(host)) return "DIRECT";
                if (dnsDomainIs(host, ".internal")) return "DIRECT";
                if (localHostOrDomainIs(host, "intranet.example.com")) return "DIRECT";
                if (dnsDomainLevels(host) > 3) return "SOCKS5 127.0.0.1:1080";
                return "PROXY fallback:3128";
            }
        """.trimIndent()

        assertTrue(evaluate(script, "http://intranet/").isDirect)
        assertTrue(evaluate(script, "http://db.internal/").isDirect)
        assertTrue(evaluate(script, "http://intranet.example.com/").isDirect)
        assertEquals(
            PacDirective.Type.SOCKS5,
            evaluate(script, "http://a.b.c.example.com/").primary?.type
        )
        assertEquals(PacDirective.Type.PROXY, evaluate(script, "http://example.org/").primary?.type)
    }

    @Test
    fun `isInNet and dnsResolve use the injected resolver`() {
        val script = """
            function FindProxyForURL(url, host) {
                var ip = dnsResolve(host);
                if (ip == null) return "DIRECT";
                if (isInNet(ip, "192.168.0.0", "255.255.0.0")) return "DIRECT";
                if (isResolvable(host)) return "SOCKS5 10.0.0.2:1080";
                return "DIRECT";
            }
        """.trimIndent()
        val scriptWithResolver = PacScript.compile(
            script,
            environment(resolver = { host ->
                when (host) {
                    "lan.example" -> "192.168.4.5"
                    "web.example" -> "203.0.113.7"
                    else -> null
                }
            })
        )

        assertTrue(scriptWithResolver.findProxyForURL("http://lan.example/", "lan.example").isDirect)
        assertEquals(
            PacDirective.Type.SOCKS5,
            scriptWithResolver.findProxyForURL("http://web.example/", "web.example").primary?.type
        )
        assertTrue(scriptWithResolver.findProxyForURL("http://unknown/", "unknown").isDirect)
    }

    @Test
    fun `url based decisions use string helpers`() {
        val script = """
            function FindProxyForURL(url, host) {
                var lower = url.toLowerCase();
                if (lower.indexOf("https://") == 0) return "PROXY secure:8443";
                if (url.substring(0, 4) == "ftp:") return "DIRECT";
                return "PROXY plain:8080";
            }
        """.trimIndent()

        assertEquals("secure", evaluate(script, "https://example.com/").primary?.host)
        assertTrue(evaluate(script, "ftp://example.com/").isDirect)
        assertEquals("plain", evaluate(script, "http://example.com/").primary?.host)
    }

    @Test
    fun `boolean logic, ternaries and arithmetic are supported`() {
        val script = """
            var port = 9000;
            function FindProxyForURL(url, host) {
                var isLocal = isPlainHostName(host) || dnsDomainIs(host, ".lan");
                var useProxy = !isLocal && (port + 80 > 9000);
                return useProxy ? "SOCKS5 127.0.0.1:" + port : "DIRECT";
            }
        """.trimIndent()

        assertEquals(
            PacDirective(PacDirective.Type.SOCKS5, "127.0.0.1", 9080),
            evaluate(script, "https://example.com/").primary
        )
        assertTrue(evaluate(script, "http://router.lan/").isDirect)
    }

    @Test
    fun `regex literals can be tested`() {
        val script = """
            var tracking = /(^|\.)(doubleclick|adservice)\./i;
            function FindProxyForURL(url, host) {
                return tracking.test(host) ? "PROXY blackhole:9" : "DIRECT";
            }
        """.trimIndent()

        assertEquals("blackhole", evaluate(script, "http://ads.doubleclick.net/").primary?.host)
        assertTrue(evaluate(script, "https://example.com/").isDirect)
    }

    @Test
    fun `user functions and object literals are supported`() {
        val script = """
            var config = { proxyHost: "127.0.0.1", proxyPort: 9050 };

            function address() {
                return config.proxyHost + ":" + config.proxyPort;
            }

            function FindProxyForURL(url, host) {
                return "SOCKS5 " + address();
            }
        """.trimIndent()

        assertEquals(
            PacDirective(PacDirective.Type.SOCKS5, "127.0.0.1", 9050),
            evaluate(script, "https://example.com/").primary
        )
    }

    @Test
    fun `weekday range uses the supplied clock`() {
        val script = """
            function FindProxyForURL(url, host) {
                if (weekdayRange("MON", "FRI", "GMT")) return "PROXY work:8080";
                return "DIRECT";
            }
        """.trimIndent()
        // 2026-12-07 is a Monday
        assertEquals("work", evaluate(script, "https://example.com/").primary?.host)
    }

    @Test
    fun `date range and time range use the supplied clock`() {
        val script = """
            function FindProxyForURL(url, host) {
                if (dateRange("JAN", "MAR", "GMT")) return "PROXY winter:8080";
                if (timeRange(0, 23, "GMT")) return "PROXY office:8080";
                return "DIRECT";
            }
        """.trimIndent()
        assertEquals("office", evaluate(script, "https://example.com/").primary?.host)
    }

    @Test
    fun `myIpAddress returns the configured local address`() {
        val script = """
            function FindProxyForURL(url, host) {
                return myIpAddress() == "10.0.0.5" ? "DIRECT" : "PROXY unknown:1";
            }
        """.trimIndent()
        assertTrue(evaluate(script, "https://example.com/").isDirect)
    }

    @Test
    fun `unknown globals resolve to undefined instead of failing`() {
        val script = """
            function FindProxyForURL(url, host) {
                if (typeof someBrowserOnlyApi === "undefined") return "DIRECT";
                return "PROXY unused:1";
            }
        """.trimIndent()
        assertTrue(evaluate(script, "https://example.com/").isDirect)
    }

    @Test
    fun `missing FindProxyForURL is rejected at compile time`() {
        try {
            PacScript.compile("var x = 1;", environment())
            fail("expected a runtime error")
        } catch (e: PacRuntimeException) {
            assertTrue(e.message!!.contains("FindProxyForURL"))
        }
    }

    @Test
    fun `syntax errors are reported with a line number`() {
        try {
            PacScript.compile(
                """
                function FindProxyForURL(url, host) {
                    return "DIRECT"
                """.trimIndent(),
                environment()
            )
            fail("expected a syntax error")
        } catch (e: PacSyntaxException) {
            assertTrue(e.message!!.contains("line", ignoreCase = true))
        }
    }

    @Test
    fun `empty scripts are rejected`() {
        try {
            PacScript.compile("   \n ", environment())
            fail("expected a syntax error")
        } catch (_: PacSyntaxException) {
            assertTrue(true)
        }
    }

    @Test
    fun `directive parsing handles defaults, ipv6 and junk`() {
        val directives = PacDirective.parseAll(
            "PROXY proxy:8080; DIRECT; SOCKS5 [::1]:9050; HTTPS secure.example; SOCKS socks:1080; " +
                "SOCKS4 old:1081; BOGUS thing; PROXY nonsense"
        )
        assertEquals(7, directives.size)
        assertEquals(PacDirective(PacDirective.Type.PROXY, "proxy", 8080), directives[0])
        assertTrue(directives[1].isDirect)
        assertEquals(PacDirective(PacDirective.Type.SOCKS5, "::1", 9050), directives[2])
        assertEquals(PacDirective(PacDirective.Type.HTTPS, "secure.example", 443), directives[3])
        assertEquals(PacDirective(PacDirective.Type.SOCKS5, "socks", 1080), directives[4])
        assertEquals(PacDirective(PacDirective.Type.SOCKS4, "old", 1081), directives[5])
        assertEquals(PacDirective(PacDirective.Type.PROXY, "nonsense", 80), directives[6])
    }

    @Test
    fun `proxy urls are engine ready`() {
        assertEquals("socks5://127.0.0.1:9050", PacDirective.parse("SOCKS5 127.0.0.1:9050")?.toProxyUrl())
        assertEquals("http://proxy:3128", PacDirective.parse("PROXY proxy:3128")?.toProxyUrl())
        assertNull(PacDirective.parse("DIRECT")?.toProxyUrl())
        assertNull(PacDirective.parse("BOGUS")?.toProxyUrl())
        assertFalse(PacDirective.parse("DIRECT")!!.isDirect.not())
    }

    @Test
    fun `host is extracted from urls`() {
        assertEquals("example.com", PacScript.hostOf("https://example.com/path?q=1"))
        assertEquals("127.0.0.1", PacScript.hostOf("http://127.0.0.1:8080/"))
    }

    @Test
    fun `runaway loops are stopped`() {
        val script = """
            function FindProxyForURL(url, host) {
                while (true) { }
                return "DIRECT";
            }
        """.trimIndent()
        try {
            evaluate(script, "https://example.com/")
            fail("expected the step limit to trip")
        } catch (e: PacRuntimeException) {
            assertTrue(e.message!!.contains("step limit"))
        }
    }

    companion object {
        private val FIXED_TIME: Long = Calendar.getInstance(TimeZone.getTimeZone("GMT")).apply {
            clear()
            set(2026, Calendar.DECEMBER, 7, 12, 0, 0)
        }.timeInMillis
    }
}
