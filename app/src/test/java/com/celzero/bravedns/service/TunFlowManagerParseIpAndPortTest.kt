package com.celzero.bravedns.service

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TunFlowManagerParseIpAndPortTest {

    @Test
    fun `null, empty, blank, and whitespace-trimmed inputs`() {
        assertEquals("" to 0, TunFlowManager.parseIpAndPort(null))
        assertEquals("" to 0, TunFlowManager.parseIpAndPort(""))
        assertEquals("" to 0, TunFlowManager.parseIpAndPort("   \t\n  "))
        assertEquals("10.0.0.1" to 53, TunFlowManager.parseIpAndPort("  10.0.0.1:53  "))
        assertEquals("2001:db8::1" to 443, TunFlowManager.parseIpAndPort("  [2001:db8::1]:443  "))
        assertEquals("2001:db8::1" to 0, TunFlowManager.parseIpAndPort("  2001:db8::1  "))
    }

    @Test
    fun `bracketed IPv6 with and without port`() {
        assertEquals("2001:db8::1" to 443, TunFlowManager.parseIpAndPort("[2001:db8::1]:443"))
        assertEquals("::1" to 53, TunFlowManager.parseIpAndPort("[::1]:53"))
        assertEquals("fe80::1%wlan0" to 53, TunFlowManager.parseIpAndPort("[fe80::1%wlan0]:53"))
        assertEquals("::ffff:192.0.2.1" to 443, TunFlowManager.parseIpAndPort("[::ffff:192.0.2.1]:443"))
        assertEquals("2001:db8::1" to 0, TunFlowManager.parseIpAndPort("[2001:db8::1]"))
        assertEquals("2001:db8::1" to 0, TunFlowManager.parseIpAndPort("[2001:db8::1]:0"))
        assertEquals("2001:db8::1" to 65535, TunFlowManager.parseIpAndPort("[2001:db8::1]:65535"))
    }

    @Test
    fun `bracketed IPv6 with invalid or out-of-range ports`() {
        assertEquals("2001:db8::1" to 0, TunFlowManager.parseIpAndPort("[2001:db8::1]:abc"))
        assertEquals("2001:db8::1" to 0, TunFlowManager.parseIpAndPort("[2001:db8::1]:-1"))
        assertEquals("2001:db8::1" to 0, TunFlowManager.parseIpAndPort("[2001:db8::1]:65536"))
        assertEquals("2001:db8::1" to 0, TunFlowManager.parseIpAndPort("[2001:db8::1]:99999"))
    }

    @Test
    fun `unbracketed IPv6 without port is never split`() {
        assertEquals("2001:db8::1" to 0, TunFlowManager.parseIpAndPort("2001:db8::1"))
        assertEquals("fd66:f83a:c650::3" to 0, TunFlowManager.parseIpAndPort("fd66:f83a:c650::3"))
        assertEquals("2001:4860:4860::8888" to 0, TunFlowManager.parseIpAndPort("2001:4860:4860::8888"))
        assertEquals("::1" to 0, TunFlowManager.parseIpAndPort("::1"))
        assertEquals("::" to 0, TunFlowManager.parseIpAndPort("::"))
        assertEquals("fe80::1" to 0, TunFlowManager.parseIpAndPort("fe80::1"))
        assertEquals("fe80::1%wlan0" to 0, TunFlowManager.parseIpAndPort("fe80::1%wlan0"))
        assertEquals("2001:db8:1:2:3:4:5:6" to 0, TunFlowManager.parseIpAndPort("2001:db8:1:2:3:4:5:6"))
        assertEquals("::ffff:192.0.2.1" to 0, TunFlowManager.parseIpAndPort("::ffff:192.0.2.1"))
        // Valid RFC 5952 IPv6 whose final hextet is numeric must NOT be split
        assertEquals("2001:db8::1:443" to 0, TunFlowManager.parseIpAndPort("2001:db8::1:443"))
    }

    @Test
    fun `unambiguous unbracketed IPv6 with port`() {
        assertEquals(
            "2001:db8:1:2:3:4:5:6" to 443,
            TunFlowManager.parseIpAndPort("2001:db8:1:2:3:4:5:6:443")
        )
        assertEquals(
            "2001:db8::1" to 54321,
            TunFlowManager.parseIpAndPort("2001:db8::1:54321")
        )
    }

    @Test
    fun `IPv4 and hostnames with and without port`() {
        assertEquals("10.0.0.1" to 53, TunFlowManager.parseIpAndPort("10.0.0.1:53"))
        assertEquals("10.0.0.1" to 0, TunFlowManager.parseIpAndPort("10.0.0.1"))
        assertEquals("10.0.0.1" to 0, TunFlowManager.parseIpAndPort("10.0.0.1:0"))
        assertEquals("10.0.0.1" to 65535, TunFlowManager.parseIpAndPort("10.0.0.1:65535"))
        assertEquals("10.0.0.1:65536" to 0, TunFlowManager.parseIpAndPort("10.0.0.1:65536"))
        assertEquals("10.0.0.1:-1" to 0, TunFlowManager.parseIpAndPort("10.0.0.1:-1"))
        assertEquals("10.0.0.1:abc" to 0, TunFlowManager.parseIpAndPort("10.0.0.1:abc"))
        assertEquals("example.com" to 443, TunFlowManager.parseIpAndPort("example.com:443"))
        assertEquals("example.com" to 0, TunFlowManager.parseIpAndPort("example.com"))
    }
}
