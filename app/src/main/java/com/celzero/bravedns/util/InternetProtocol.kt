/*
 * Copyright 2022 RethinkDNS and its authors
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

enum class InternetProtocol(val id: Int) {
    IPv4(0),
    IPv6(1),
    IPv46(2),
    ALWAYSv46(3);

    /** Returns true if this protocol is IPv4-only. */
    fun isIPv4(): Boolean = this == IPv4

    /** Returns true if this protocol is IPv6-only. */
    fun isIPv6(): Boolean = this == IPv6

    /** Returns true for Auto mode (dynamic routes & optional reachability checks). */
    fun isAuto(): Boolean = this == IPv46

    /** Returns true for forced dual-stack (static IPv4 & IPv6 routes, no reachability checks). */
    fun isAlwaysV46(): Boolean = this == ALWAYSv46

    /** Returns true for any dual-stack mode (Auto or forced ALWAYSv46). */
    fun isDualStack(): Boolean = this == IPv46 || this == ALWAYSv46

    companion object {
        fun getInternetProtocol(id: Int): InternetProtocol {
            return when (id) {
                0 -> IPv4
                1 -> IPv6
                2 -> IPv46
                3 -> ALWAYSv46
                else -> IPv4
            }
        }

        fun byProtos(has4: Boolean, has6: Boolean): InternetProtocol {
            return when {
                has4 && has6 -> IPv46 // ALWAYSv46
                //has4 && has6 -> IPv4_IPv6
                has4 -> IPv4
                has6 -> IPv6
                else -> IPv4
            }
        }

        fun isAuto(id: Int): Boolean {
            return id == IPv46.id
        }

        fun isAlwaysV46(id: Int): Boolean {
            return id == ALWAYSv46.id
        }

        fun isDualStack(id: Int): Boolean = id == IPv46.id || id == ALWAYSv46.id
    }

    // preferred network engine id (go-module)
    fun value(): Long {
        return when (this) {
            IPv4 -> Settings.Ns4
            IPv6 -> Settings.Ns6
            IPv46 -> Settings.Ns46
            ALWAYSv46 -> Settings.Ns46
        }
    }
}
