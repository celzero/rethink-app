package com.celzero.bravedns.util

import com.celzero.bravedns.util.IPUtil.CIDR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class TunnelRoutesTest {

    private val last = 0xFFFFFFFFL

    private val carrierIds = listOf(310 to 270, 310 to 10, 262 to 3, 262 to 1, 262 to 2, 208 to 15)

    private fun cidr(value: String): CIDR {
        val parts = value.split("/")
        return CIDR(parts[0], parts[1].toInt())
    }

    private fun start(c: CIDR): Long = IPUtil.toLong(c.start)

    private fun end(c: CIDR): Long = IPUtil.toLong(c.end)

    private fun names(routes: List<CIDR>): List<String> =
        routes.map { "${it.address?.hostAddress}/${it.prefix}" }

    // routes must be sorted, aligned, disjoint and cover all but the excluded ranges
    private fun assertCoversAllBut(exclude: List<CIDR>, routes: List<CIDR>) {
        val holes = exclude.map { start(it)..end(it) }.sortedBy { it.first }
        var hole = 0
        var cursor = 0L

        fun skipHoles() {
            while (hole < holes.size && holes[hole].first == cursor) {
                cursor = holes[hole].last + 1
                hole++
            }
        }

        for (route in routes) {
            skipHoles()
            val size = 1L shl (32 - route.prefix)
            assertEquals("route starts where the previous route or hole ended", cursor, start(route))
            assertEquals("route is aligned to its prefix", 0L, start(route) % size)
            assertEquals("route size matches its prefix", cursor + size - 1, end(route))
            cursor = end(route) + 1
        }
        skipHoles()
        assertEquals("routes cover everything up to the last address", last + 1, cursor)
    }

    // the inline loop addRoute4 ran before this helper existed
    private fun legacy(exclude: List<CIDR>): List<String> {
        val out = mutableListOf<String>()
        var start: InetAddress? = InetAddress.getByName("0.0.0.0")
        exclude.sorted().forEach { x ->
            IPUtil.toCIDR(start, IPUtil.minus1(x.start))?.forEach {
                out.add("${it.address?.hostAddress}/${it.prefix}")
            }
            val next = IPUtil.plus1(x.end)
            if (IPUtil.toLong(next) > IPUtil.toLong(start)) start = next
        }
        return out
    }

    @Test
    fun nothingExcludedIsTheDefaultRoute() {
        assertEquals(listOf("0.0.0.0/0"), names(TunnelRoutes.excluding(emptyList())))
    }

    @Test
    fun privateOnlyMatchesTheInlineAlgorithmItReplaced() {
        val routes = names(TunnelRoutes.excluding(TunnelRoutes.PRIVATE_V4))
        assertEquals(legacy(TunnelRoutes.PRIVATE_V4), routes)
        assertEquals("0.0.0.0/5", routes.first())
        // multicast, reserved and broadcast ranges stay out of the tunnel
        assertEquals("208.0.0.0/4", routes.last())
        assertEquals(IPUtil.toLong(cidr("224.0.0.0/3").start) - 1, end(TunnelRoutes.excluding(TunnelRoutes.PRIVATE_V4).last()))
    }

    @Test
    fun routesCoverEverythingButTheExclusions() {
        val carrierRanges = carrierIds.map { TunnelRoutes.carrier(it.first, it.second) }
        val excludeSets =
            listOf<List<CIDR>>(TunnelRoutes.PRIVATE_V4) +
                carrierRanges +
                carrierRanges.map { TunnelRoutes.PRIVATE_V4 + it }
        excludeSets.forEach { exclude ->
            assertTrue(exclude.isNotEmpty())
            assertCoversAllBut(exclude, TunnelRoutes.excluding(exclude))
        }
    }

    @Test
    fun carrierOnlyKeepsTheTailAboveTheCarrierRange() {
        val routes = TunnelRoutes.excluding(TunnelRoutes.carrier(262, 1))
        assertEquals(0L, start(routes.first()))
        assertEquals(last, end(routes.last()))
    }

    @Test
    fun nestedAndOverlappingRangesAreIgnored() {
        val ten = cidr("10.0.0.0/8")
        assertEquals(
            names(TunnelRoutes.excluding(listOf(cidr("10.151.0.0/24"), ten))),
            names(TunnelRoutes.excluding(listOf(ten)))
        )
        val partial = listOf(cidr("10.128.0.0/7"), ten)
        assertCoversAllBut(listOf(cidr("10.0.0.0/7")), TunnelRoutes.excluding(partial))
    }

    @Test
    fun exclusionsAtTheTopOfTheAddressSpaceAreHandled() {
        val lastAddress = listOf(cidr("255.255.255.255/32"))
        assertCoversAllBut(lastAddress, TunnelRoutes.excluding(lastAddress))

        val lastPair = listOf(cidr("255.255.255.254/31"))
        assertCoversAllBut(lastPair, TunnelRoutes.excluding(lastPair))
    }

    @Test
    fun carrierRangesFollowTheSimOperator() {
        assertEquals(listOf("109.237.187.0/24"), names(TunnelRoutes.carrier(262, 1)))
        assertEquals(listOf("212.27.34.0/24"), names(TunnelRoutes.carrier(208, 15)))
        assertEquals(listOf("213.20.0.0/16", "62.52.0.0/14"), names(TunnelRoutes.carrier(262, 3)))
        assertEquals("Telekom Germany", TunnelRoutes.carrierName(262, 1))
        listOf(2, 4, 9).forEach { mnc ->
            assertEquals(listOf("139.7.117.160/28"), names(TunnelRoutes.carrier(262, mnc)))
            assertEquals("Vodafone Germany", TunnelRoutes.carrierName(262, mnc))
        }

        val tMobile = TunnelRoutes.carrier(310, 270)
        assertEquals(
            listOf("66.94.2.0/24", "66.94.6.0/23", "66.94.8.0/22", "208.54.0.0/16"),
            names(tMobile)
        )
        assertEquals(names(tMobile), names(TunnelRoutes.carrier(310, 800)))

        val verizon = TunnelRoutes.carrier(310, 10)
        assertEquals(9, verizon.size)
        assertEquals(names(verizon), names(TunnelRoutes.carrier(311, 12)))
        assertEquals(names(verizon), names(TunnelRoutes.carrier(311, 275)))
        assertEquals(names(verizon), names(TunnelRoutes.carrier(311, 485)))
        assertEquals(names(verizon), names(TunnelRoutes.carrier(312, 770)))
    }

    @Test
    fun unknownOperatorsMatchNothing() {
        listOf(208 to 10, 262 to 7, 311 to 269, 311 to 290, 0 to 0).forEach {
            val ranges = TunnelRoutes.carrier(it.first, it.second)
            assertTrue("mcc ${it.first} mnc ${it.second}", ranges.isEmpty())
        }
        assertNull(TunnelRoutes.carrierName(0, 0))
    }

    @Test
    fun excludingFiltersMalformedAndNonIpv4Cidrs() {
        val ipv6Cidr = CIDR(InetAddress.getByName("2001:db8::"), 32)
        val badPrefix = CIDR(InetAddress.getByName("10.0.0.0"), 33)
        val negativePrefix = CIDR(InetAddress.getByName("10.0.0.0"), -1)
        val unparsed = CIDR(null as InetAddress?, 24)

        assertEquals(
            listOf("0.0.0.0/0"),
            names(TunnelRoutes.excluding(listOf(ipv6Cidr, badPrefix, negativePrefix, unparsed)))
        )

        val mixed = TunnelRoutes.excluding(listOf(ipv6Cidr, badPrefix, cidr("10.0.0.0/8")))
        assertCoversAllBut(listOf(cidr("10.0.0.0/8")), mixed)
    }
}
