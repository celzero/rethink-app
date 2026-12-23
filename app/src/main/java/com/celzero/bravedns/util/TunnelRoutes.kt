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

import com.celzero.bravedns.util.IPUtil.CIDR
import java.net.Inet4Address

// ipv4 routes the tunnel claims, derived from the ranges it must not claim
object TunnelRoutes {

    // ranges kept out of the tunnel by "do not route private ips"
    val PRIVATE_V4: List<CIDR> = listOf(
        CIDR("127.0.0.0", 8), // loopback
        CIDR("10.0.0.0", 8), // rfc1918
        CIDR("172.16.0.0", 12),
        CIDR("192.168.0.0", 16),
        CIDR("169.254.0.0", 16), // link local
        CIDR("224.0.0.0", 3) // multicast, reserved, broadcast
    )

    private const val IPV4_LAST = 0xFFFFFFFFL

    // wi-fi calling (epdg) ranges; mcc/mnc of the sim operator
    private class Carrier(
        val name: String,
        val mcc: Int,
        val mncs: List<IntRange>,
        val cidrs: List<CIDR>
    )

    private fun mncs(vararg values: Int): List<IntRange> = values.map { it..it }

    private fun cidrs(vararg values: String): List<CIDR> =
        values.map {
            val parts = it.split("/")
            CIDR(parts[0], parts[1].toInt())
        }

    // ref: github.com/M66B/NetGuard ServiceSinkhole#addRoute
    private val verizon = cidrs(
        "66.174.0.0/16",
        "66.82.0.0/15",
        "69.96.0.0/13",
        "70.192.0.0/11",
        "97.128.0.0/9",
        "174.192.0.0/9",
        "72.96.0.0/9",
        "75.192.0.0/9",
        "97.0.0.0/10"
    )

    private val carriers = listOf(
        Carrier(
            "T-Mobile",
            310,
            mncs(160, 200, 210, 220, 230, 240, 250, 260, 270, 310, 490, 660, 800),
            cidrs("66.94.2.0/24", "66.94.6.0/23", "66.94.8.0/22", "208.54.0.0/16")
        ),
        Carrier("Verizon", 310, mncs(4, 5, 6, 10, 12, 13, 350, 590, 820, 890, 910), verizon),
        Carrier(
            "Verizon",
            311,
            mncs(12, 110, 390, 590) + listOf(270..289, 480..489),
            verizon
        ),
        Carrier("Verizon", 312, mncs(770), verizon),
        Carrier("Telefonica Germany", 262, mncs(3), cidrs("213.20.0.0/16", "62.52.0.0/14")),
        Carrier("Telekom Germany", 262, mncs(1), cidrs("109.237.187.0/24")),
        Carrier("Vodafone Germany", 262, mncs(2, 4, 9), cidrs("139.7.117.160/28")),
        Carrier("Free Mobile", 208, mncs(15), cidrs("212.27.34.0/24"))
    )

    // wi-fi calling ranges of the sim carrier; empty when no carrier matches
    fun carrier(mcc: Int, mnc: Int): List<CIDR> = find(mcc, mnc)?.cidrs.orEmpty()

    fun carrierName(mcc: Int, mnc: Int): String? = find(mcc, mnc)?.name

    private fun find(mcc: Int, mnc: Int): Carrier? =
        carriers.firstOrNull { it.mcc == mcc && it.mncs.any { mnc in it } }

    // routes covering everything but the excluded ranges; the default route when nothing is excluded
    fun excluding(exclude: List<CIDR>): List<CIDR> {
        val valid = exclude.filter {
            it.address is Inet4Address && it.prefix in 0..32 && it.start != null && it.end != null
        }
        if (valid.isEmpty()) {
            return listOf(CIDR(Constants.UNSPECIFIED_IP_IPV4, 0))
        }

        val routes = ArrayList<CIDR>()
        var cursor = 0L
        valid.sortedBy { IPUtil.toLong(it.start) }.forEach { range ->
            val to = IPUtil.toLong(range.start) - 1
            if (to >= cursor) {
                IPUtil.toCIDR(IPUtil.fromLong(cursor), IPUtil.fromLong(to))?.let { routes.addAll(it) }
            }
            // never move backwards: a nested or overlapping range is already excluded
            val next = IPUtil.toLong(range.end) + 1
            if (next > cursor) {
                cursor = next
            }
        }
        if (cursor <= IPV4_LAST) {
            IPUtil.toCIDR(IPUtil.fromLong(cursor), IPUtil.fromLong(IPV4_LAST))?.let { routes.addAll(it) }
        }
        return routes
    }
}
