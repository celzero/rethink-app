package com.celzero.bravedns.util

import android.util.Log
import inet.ipaddr.IPAddressString
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class IPUtilTest {

    @Before
    fun setUp() {
        // Logger's level is global mutable state; other test classes in the same
        // JVM may lower it, causing android.util.Log calls. Mock them so this
        // pure-JVM test stays deterministic regardless of execution order.
        mockkStatic(Log::class)
        every { Log.v(any<String>(), any<String>()) } returns 0
        every { Log.d(any<String>(), any<String>()) } returns 0
        every { Log.i(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>(), any()) } returns 0
        every { Log.w(any<String>(), any<Throwable>()) } returns 0
        every { Log.e(any<String>(), any<String>()) } returns 0
        every { Log.e(any<String>(), any<String>(), any()) } returns 0
        every { Log.getStackTraceString(any()) } returns ""
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    @Test
    fun testIpV4InV6Conversion() {
        // IPv4-mapped IPv6 address
        val ip4MappedV6 = IPAddressString("::ffff:192.168.1.1").address
        val converted = IPUtil.ip4in6(ip4MappedV6!!)
        assertEquals("192.168.1.1", converted?.toCanonicalString())

        // Not a convertible address
        val pureV6 = IPAddressString("2001:db8::1").address
        assertNull(IPUtil.ip4in6(pureV6!!))
    }

    @Test
    fun testToCIDR() {
        val start = InetAddress.getByName("192.168.1.0")
        val end = InetAddress.getByName("192.168.1.255")
        val cidrs = IPUtil.toCIDR(start, end)
        assertEquals(1, cidrs?.size)
        assertEquals("192.168.1.0/24", cidrs?.get(0)?.address?.hostAddress + "/" + cidrs?.get(0)?.prefix)
    }

    @Test
    fun testMinus1Plus1() {
        val addr = InetAddress.getByName("192.168.1.10")
        assertEquals("192.168.1.9", IPUtil.minus1(addr)?.hostAddress)
        assertEquals("192.168.1.11", IPUtil.plus1(addr)?.hostAddress)
    }

    @Test
    fun testCIDRStartEnd() {
        val cidr = IPUtil.CIDR("192.168.1.123", 24)
        assertEquals("192.168.1.0", cidr.start?.hostAddress)
        assertEquals("192.168.1.255", cidr.end?.hostAddress)
    }
}
