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
package com.celzero.bravedns.database

import android.content.Context
import androidx.room.Entity
import com.celzero.bravedns.R

@Entity(primaryKeys = ["name", "url", "uid"], tableName = "RethinkDnsEndpoint")
class RethinkDnsEndpoint(
    var name: String,
    var url: String,
    var uid: Int,
    var desc: String,
    var isActive: Boolean,
    var isCustom: Boolean,
    var latency: Int,
    var blocklistCount: Int,
    var modifiedDataTime: Long
) {

    override fun equals(other: Any?): Boolean {
        if (other !is RethinkDnsEndpoint) return false
        if (name != other.name) return false
        if (url != other.url) return false
        return uid == other.uid
    }

    override fun hashCode(): Int {
        var result = this.name.hashCode()
        result += result * 31 + this.url.hashCode()
        result += result * 31 + this.uid.hashCode()
        return result
    }

    companion object {
        const val RETHINK_DEFAULT: String = "RDNS Default"
        const val RETHINK_PLUS: String = "RDNS Plus"

        val CANONICAL_ORDER: List<String> = listOf(
            RETHINK_DEFAULT,
            RETHINK_PLUS,
            "RDNS Adult",
            "RDNS Piracy",
            "RDNS Social Media",
            "RDNS Security",
            "RDNS Privacy"
        )

        /**
         * Orders global RethinkDNS endpoints deterministically: built-in entries keep their fixed
         * 1..7 canonical slots, followed by any legacy custom entries sorted by name then URL.
         */
        fun sortForAutomation(endpoints: List<RethinkDnsEndpoint>): List<RethinkDnsEndpoint> {
            val rankByName = CANONICAL_ORDER.withIndex().associate { it.value to it.index }
            return endpoints.sortedWith(
                compareBy<RethinkDnsEndpoint>(
                    { rankByName[it.name] ?: Int.MAX_VALUE },
                    { it.name.lowercase() },
                    { it.url }
                )
            )
        }

        /**
         * Returns the 1-based ordinal automation ID for [endpoint], independent of `isActive`
         * sorting or SQLite `VACUUM`. Returns -1 if a non-built-in endpoint is absent from [allGlobal].
         */
        fun automationId(
            endpoint: RethinkDnsEndpoint,
            allGlobal: List<RethinkDnsEndpoint> = emptyList()
        ): Int {
            val canonicalIdx = CANONICAL_ORDER.indexOf(endpoint.name)
            if (canonicalIdx >= 0) return canonicalIdx + 1
            val customSorted = allGlobal
                .filter { it.name !in CANONICAL_ORDER }
                .sortedWith(compareBy({ it.name.lowercase() }, { it.url }))
            val customIdx = customSorted.indexOfFirst {
                it.name == endpoint.name && it.url == endpoint.url && it.uid == endpoint.uid
            }
            return if (customIdx >= 0) CANONICAL_ORDER.size + 1 + customIdx else -1
        }

        /** Resolves a 1-based automation ID back to its global [RethinkDnsEndpoint], or null. */
        fun findByAutomationId(
            id: Int,
            allGlobal: List<RethinkDnsEndpoint>
        ): RethinkDnsEndpoint? {
            if (id <= 0) return null
            if (id <= CANONICAL_ORDER.size) {
                val targetName = CANONICAL_ORDER[id - 1]
                return allGlobal.firstOrNull { it.name == targetName }
            }
            val customSorted = allGlobal
                .filter { it.name !in CANONICAL_ORDER }
                .sortedWith(compareBy({ it.name.lowercase() }, { it.url }))
            return customSorted.getOrNull(id - CANONICAL_ORDER.size - 1)
        }
    }

    init {
        this.modifiedDataTime = System.currentTimeMillis()
    }

    fun isEditable(context: Context): Boolean {
        return this.name == context.getString(R.string.rdns_plus)
    }
}
