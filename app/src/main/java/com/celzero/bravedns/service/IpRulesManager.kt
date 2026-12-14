/*
 * Copyright 2020 RethinkDNS and its authors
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
package com.celzero.bravedns.service

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_FIREWALL
import android.content.Context
import androidx.lifecycle.LiveData
import com.celzero.bravedns.R
import com.celzero.bravedns.RethinkDnsApplication.Companion.DEBUG
import com.celzero.bravedns.database.CustomIp
import com.celzero.bravedns.database.CustomIpRepository
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Constants.Companion.UNSPECIFIED_PORT
import com.celzero.firestack.backend.Backend
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import inet.ipaddr.IPAddress
import inet.ipaddr.IPAddressString
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

object IpRulesManager : KoinComponent {

    private val db by inject<CustomIpRepository>()

    // max size of ip request look-up cache
    private const val CACHE_MAX_SIZE = 10000L

    // separate tries are used internally for ip4 and ip6, if the implementation changes in the
    // future, ensure both cases continue to be handled correctly.
    private val iptree by lazy { Backend.newIpTree() }

    // key-value object for ip look-up
    data class CacheKey(val ipNetPort: String, val uid: Int)

    // stores the response for the look-up request from the BraveVpnService
    // especially useful for storing results of subnetMatch() function as it is expensive
    private val resultsCache: Cache<CacheKey, IpRuleStatus> =
        CacheBuilder.newBuilder().maximumSize(CACHE_MAX_SIZE).build()

    private val selectedCCs = mutableSetOf<String>()

    enum class IPRuleType(val id: Int) {
        IPV4(0),
        IPV6(2)
    }

    private const val KV_SEP = ":"
    private const val BULK_CHUNK_SIZE = 2_500
    private const val TEMP_REMAP_UID_BASE = -100_000_000

    enum class IpRuleStatus(val id: Int) {
        NONE(0),
        BLOCK(1),
        TRUST(2),
        BYPASS_UNIVERSAL(3);

        fun isBlocked(): Boolean {
            return this.id == BLOCK.id
        }

        companion object {

            // labels for spinner / toggle ui
            fun getLabel(context: Context): Array<String> {
                return arrayOf(
                    context.getString(R.string.ci_no_rule),
                    context.getString(R.string.ci_block),
                    context.getString(R.string.ci_trust_rule)
                )
            }

            fun getStatus(id: Int?): IpRuleStatus {
                if (id == null) {
                    return NONE
                }

                return when (id) {
                    NONE.id -> NONE
                    BLOCK.id -> BLOCK
                    TRUST.id -> TRUST
                    BYPASS_UNIVERSAL.id -> BYPASS_UNIVERSAL
                    else -> NONE
                }
            }
        }
    }

    private fun logv(msg: String) {
        Logger.v(LOG_TAG_FIREWALL, msg)
    }

    suspend fun load(): Long {
        try {
            iptree.clear()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_FIREWALL, "err iptree.clear()", e)
        }
        selectedCCs.clear()
        resultsCache.invalidateAll()
        db.getIpRules().forEach {
            // adding as part of defensive programming, even adding these rules to cache will
            // not cause any issues, but to avoid unnecessary entries in the trie, skipping these
            // entries
            if (it.uid < 0 && it.uid != Constants.UID_EVERYBODY) {
                Logger.i(LOG_TAG_FIREWALL, "skipping ip rule for uid: ${it.uid}")
                return@forEach
            }
            val pair = it.getCustomIpAddress()
            if (pair == null) {
                Logger.w(LOG_TAG_FIREWALL, "invalid ip address for rule: ${it.ipAddress}")
                return@forEach
            }
            val ipaddr = pair.first
            val port = pair.second
            val k = normalize(ipaddr)
            val v = treeVal(it.uid, port, it.status, it.proxyId, it.proxyCC)
            if (k != null) {
                try {
                    Logger.vv(LOG_TAG_FIREWALL, "iptree.add($k, $v)")
                    iptree.add(k, v)
                    if (it.proxyCC.isNotEmpty()) selectedCCs.add(it.proxyCC)
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_FIREWALL, "err iptree.add($k, $v)", e)
                }
            }
        }
        val count = try {
            iptree.len()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_FIREWALL, "err iptree.len()", e)
            -1L
        }
        Logger.i(LOG_TAG_FIREWALL, "ip rules loaded, count: $count")
        return count.coerceAtLeast(0)
    }

    fun getAllUniqueCCs(): Set<String> {
        logv( "ip selectedCCs: $selectedCCs")
        return selectedCCs
    }

    suspend fun getRulesCountByCC(cc: String): Int {
        return db.getRulesCountByCC(cc)
    }

    // Room's DAO returns a new LiveData instance on every call; cache it so
    // observers and value-reads share the same instance.
    private val cachedIpsCountLiveData: LiveData<Int> by lazy { db.getCustomIpsLiveData() }

    fun getCustomIpsLiveData(): LiveData<Int> {
        return cachedIpsCountLiveData
    }

    private fun normalize(ipaddr: IPAddress?): String? {
        if (ipaddr == null) return null
        return treeKey(ipaddr.toNormalizedString())
    }

    /**
     * Never throws: returns the CIDR key for the trie, or null when the input
     * cannot be enforced by the CIDR-only ip trie. treeKey is invoked from the
     * per-connection firewall path (hasRule / getMostSpecificRuleMatch) as well
     * as from rule insertion; the IPAddress library can throw
     * IncompatibleAddressException on malformed or hostile input, which must
     * never propagate into the tunnel's decision loop.
     */
    private fun treeKey(ipstr: String?): String? {
        if (ipstr == null) return null
        return try {
            treeKey0(ipstr)
        } catch (e: Exception) { // IncompatibleAddressException and friends
            Logger.w(LOG_TAG_FIREWALL, "err treeKey('$ipstr'); rule stored but not enforced, ${e.message}", e)
            null
        }
    }

    private fun treeKey0(ipstr: String): String? {
        // "192/8" -> 0.0.0.192/32
        // "192.0.0.0" -> 192.0.0.0/32
        // "*.*" -> 0.0.0.0/0
        // "*.*.*.*" -> 0.0.0.0/0
        // "0/24" -> 0.0.0.0/24
        // "::" -> ::/128
        // "::/1" -> ::/1
        // assignPrefixForSingleBlock: equivalent CIDR address with a prefix length for which the
        // address subnet block matches the range of values in this address.
        // If no such prefix length exists, returns null.
        // Examples:
        // 1.2.3.4 returns 1.2.3.4/32
        // 1.2.*.* returns 1.2.0.0/16
        // 1.2.*.0/24 returns 1.2.0.0/16
        // 1.2.*.4 returns null
        // 1.2.252-255.* returns 1.2.252.0/22
        // 1.2.3.4/x returns the same address
        val pair = hostAddr(ipstr)
        val ipAddr = pair.first
        return if (ipstr.contains("*")) {
            val singleBlock = ipAddr.assignPrefixForSingleBlock()
            if (singleBlock == null) {
                // The wildcard range cannot be expressed as a single CIDR block
                // (e.g. *.255.255.255 varies high-order bits while fixing low-order
                // bits, the opposite of CIDR structure). The rule is preserved in
                // the database (see padAndNormalize) but cannot be matched by the
                // CIDR-only ip trie, so it will not be enforced until edited to a
                // CIDR-able form.
                Logger.w(LOG_TAG_FIREWALL, "wildcard '$ipstr' has no single CIDR block; rule stored but not enforced")
            }
            singleBlock?.toCanonicalString()
        } else {
            // The IPAddress library accepts sequential ranges such as
            // "0.0.6.178-228"; toNormalizedString() would return the range
            // verbatim, which the Go ip trie rejects (it only accepts CIDR
            // notation) and panics across JNI (go.Universe$proxyerror). Convert
            // to a single CIDR block when possible (e.g. "1.2.252-255" =>
            // 1.2.252.0/22); otherwise return null so the rule is stored but not
            // enforced (same as non-CIDR-able wildcards above).
            if (!ipAddr.isMultiple) {
                ipAddr.toNormalizedString()
            } else {
                val singleBlock = try {
                    ipAddr.assignPrefixForSingleBlock()
                } catch (e: Exception) { // IncompatibleAddressException for non-prefix-block ranges
                    Logger.w(LOG_TAG_FIREWALL, "err converting range '$ipstr' to CIDR block", e)
                    null
                }
                if (singleBlock == null) {
                    Logger.w(LOG_TAG_FIREWALL, "ip range '$ipstr' has no single CIDR block; rule stored but not enforced")
                }
                singleBlock?.toCanonicalString()
            }
        }
    }

    private fun treeValLike(uid: Int, port: Int): String {
        return ("$uid$KV_SEP$port")
    }

    private fun treeValLike(uid: Int): String {
        return ("$uid$KV_SEP")
    }

    private fun treeVal(uid: Int, port: Int, rule: Int, proxyId: String, proxyCC: String): String? {
        return ("$uid$KV_SEP$port$KV_SEP$rule$KV_SEP$proxyId$KV_SEP$proxyCC")
    }

    suspend fun removeIpRule(uid: Int, ipstr: String, port: Int) {
        Logger.i(LOG_TAG_FIREWALL, "ip rule, rmv: $ipstr for uid: $uid")
        if (ipstr.isEmpty()) {
            return
        }

        db.deleteRule(uid, ipstr, port)

        val k = treeKey(ipstr)
        if (!k.isNullOrEmpty()) {
            try {
                iptree.escLike(k, treeValLike(uid, port))
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "err iptree.escLike($k) for uid: $uid", e)
            }
        }

        resultsCache.invalidateAll()
    }

    private suspend fun updateRule(ci: CustomIp) {
        // ensure modified time is updated for ordering
        ci.modifiedDateTime = System.currentTimeMillis()
        db.update(ci)
        val ipaddr = normalize(ci.getCustomIpAddress()?.first)
        val k = treeKey(ipaddr)
        Logger.i(LOG_TAG_FIREWALL, "ip rule, update: $ipaddr for uid: ${ci.uid}; status: ${ci.status}")

        if (!k.isNullOrEmpty()) {
            try {
                // escape old entries and add updated rule using ci.port (not android attr)
                iptree.escLike(k, treeValLike(ci.uid, ci.port))
                iptree.add(k, treeVal(ci.uid, ci.port, ci.status, ci.proxyId, ci.proxyCC))
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "err iptree.add($k) for uid: ${ci.uid}", e)
            }
        }
        resultsCache.invalidateAll()
    }

    suspend fun updateBypass(c: CustomIp) {
        c.status = IpRuleStatus.BYPASS_UNIVERSAL.id
        return updateRule(c)
    }

    suspend fun updateTrust(c: CustomIp) {
        c.status = IpRuleStatus.TRUST.id
        return updateRule(c)
    }

    suspend fun updateNoRule(c: CustomIp) {
        c.status = IpRuleStatus.NONE.id
        return updateRule(c)
    }

    suspend fun updateBlock(c: CustomIp) {
        c.status = IpRuleStatus.BLOCK.id
        return updateRule(c)
    }

    suspend fun updateProxyId(c: CustomIp, proxyId: String) {
        c.proxyId = proxyId
        return updateRule(c)
    }

    suspend fun updateProxyCC(c: CustomIp, proxyCC: String) {
        c.proxyCC = proxyCC
        return updateRule(c)
    }

    fun hasRule(uid: Int, ipstr: String, port: Int): IpRuleStatus {
        val ck = CacheKey(joinIpNetPort(ipstr, port), uid)

        resultsCache.getIfPresent(ck)?.let {
            // return only if both ip and app(uid) matches
            logv("match in cache $uid $ipstr: $it")
            return it
        }

        getMostSpecificRuleMatch(uid, ipstr, port).let {
            logv("ip rule for $uid $ipstr $port => ${it.name}")
            if (it != IpRuleStatus.NONE) {
                resultsCache.put(ck, it)
                return it
            }
        }
        getMostSpecificRuleMatch(uid, ipstr).let {
            logv("ip rule for $uid $ipstr => ${it.name}")
            if (it != IpRuleStatus.NONE) {
                resultsCache.put(ck, it)
                return it
            }
        }
        getMostSpecificRouteMatch(uid, ipstr, port).let {
            logv("route rule for $uid $ipstr $port => ${it.name} ??")
            if (it != IpRuleStatus.NONE) {
                resultsCache.put(ck, it)
                return it
            }
        }
        getMostSpecificRouteMatch(uid, ipstr).let {
            logv("route rule for $uid $ipstr => ${it.name} ??")
            if (it != IpRuleStatus.NONE) {
                resultsCache.put(ck, it)
                return it
            }
        }

        Logger.i(LOG_TAG_FIREWALL, "hasRule? NO $uid, $ipstr, $port")
        resultsCache.put(ck, IpRuleStatus.NONE)
        return IpRuleStatus.NONE
    }


    fun hasProxy(uid: Int, ipstr: String, port: Int): Pair<String, String> {
        getMostSpecificMatchProxies(uid, ipstr, port).let {
            logv("proxy for $uid $ipstr $port => ${it.first}, ${it.second}")
            if (it.first.isNotEmpty() && it.second.isNotEmpty()) {
                return it
            }
        }
        getMostSpecificMatchProxies(uid, ipstr).let {
            logv("proxy for $uid $ipstr => ${it.first}, ${it.second}")
            if (it.first.isNotEmpty() && it.second.isNotEmpty()) {
                return it
            }
        }
        getMostSpecificRouteProxies(uid, ipstr, port).let {
            logv("route rule for $uid $ipstr $port => ${it.first}, ${it.second}")
            if (it.first.isNotEmpty() && it.second.isNotEmpty()) {
                return it
            }
        }
        getMostSpecificRouteProxies(uid, ipstr).let {
            logv("route rule for $uid $ipstr => ${it.first}, ${it.second}")
            if (it.first.isNotEmpty() && it.second.isNotEmpty()) {
                return it
            }
        }

        Logger.i(LOG_TAG_FIREWALL, "hasProxy? NO $uid, $ipstr, $port")
        return Pair("","")
    }

    private fun hostAddr(ipstr: String, p: Int? = null): Pair<IPAddress, Int> {
        try {
            val ip: IPAddress? = IPAddressString(ipstr).address
            val port: Int = p ?: 0
            if (ip == null) {
                Logger.w(LOG_TAG_FIREWALL, "Invalid IP address; ip:port $ipstr:$port")
                return Pair(IPAddressString("0.0.0.0").address, 0)
            }
            return Pair(ip, port)
        } catch (e: Exception) { // AddressStringException, IncompatibleAddressException
            Logger.w(LOG_TAG_FIREWALL, "Invalid IP address; ip:port $ipstr:$p", e)
            return Pair(IPAddressString("0.0.0.0").address, 0)
        }
    }

    data class TreeVal(
        val uid: Int,
        val port: Int,
        val status: IpRuleStatus,
        val proxyId: String,
        val proxyCC: String
    )

    fun getMostSpecificRuleMatch(uid: Int, ipstr: String, port: Int = 0): IpRuleStatus {
        val k = treeKey(ipstr)
        if (!k.isNullOrEmpty()) {
            val vlike = treeValLike(uid, port)
            // rules at the end of the list have higher precedence as they're more specific
            // (think: 0.0.0.0/0 vs 1.1.1.1/32)
            val x = try {
                iptree.getLike(k, vlike)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "err iptree.getLike($k, $vlike) for uid: $uid", e)
                return IpRuleStatus.NONE
            }
            logv("getMostSpecificRuleMatch: $uid, $k, $vlike => $x")
            val treeValues = x?.split(Backend.Vsep) ?: return IpRuleStatus.NONE
            treeValues.reversed().forEach {
                val treeVal = convertStringToTreeVal(it)
                if (treeVal == null) {
                    logv("getMostSpecificRuleMatch: $uid, $k, $vlike => no match for $it")
                    return@forEach
                }
                if (treeVal.uid == uid && treeVal.port == port && treeVal.status != IpRuleStatus.NONE) {
                    logv("getMostSpecificRuleMatch: $uid, $k, $vlike($it) => status ${treeVal.status}")
                    return treeVal.status
                }
            }
        }
        return IpRuleStatus.NONE
    }

    private fun convertStringToTreeVal(s: String): TreeVal? {
        try {
            val items = s.split(KV_SEP)
            if (items.size == 3) {
                // backward compatibility, return a default TreeVal
                val uid = items[0].toIntOrNull() ?: 0
                val port = items[1].toIntOrNull() ?: 0
                val status = IpRuleStatus.getStatus(items[2].toIntOrNull())
                return TreeVal(uid, port, status, "", "")
            }
            if (items.size != 5) {
                // backward compatibility, return a default TreeVal
                return null
            }
            val uid = items[0].toIntOrNull() ?: 0
            val port = items[1].toIntOrNull() ?: 0
            val status = IpRuleStatus.getStatus(items[2].toIntOrNull())
            val proxyId = items[3]
            val proxyCC = items[4]
            return TreeVal(uid, port, status, proxyId, proxyCC)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_FIREWALL, "err converting string to TreeVal: $s, ${e.message}")
            return null
        }
    }

    fun getMostSpecificMatchProxies(uid: Int, ipstr: String, port: Int = 0): Pair<String, String> {
        val k = treeKey(ipstr)
        if (!k.isNullOrEmpty()) {
            val vlike = treeValLike(uid, port)
            // rules at the end of the list have higher precedence as they're more specific
            // (think: 0.0.0.0/0 vs 1.1.1.1/32)
            val x = try {
                iptree.getLike(k, vlike)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "err iptree.getLike($k, $vlike) for uid: $uid", e)
                return Pair("", "")
            }
            if (DEBUG) logv("getMostSpecificRuleMatch: $uid, $k, $vlike => $x")
            val treeVals = x?.split(Backend.Vsep) ?: return Pair("","")

            treeVals.reversed().forEach {
                val treeVal = convertStringToTreeVal(it)
                if (treeVal == null) {
                    logv("getMostSpecificMatchProxies: $uid, $k, $vlike => no match for $it")
                    return Pair("", "")
                }
                if (treeVal.uid == uid && treeVal.port == port) {
                    logv("getMostSpecificMatchProxies: $uid, $k, $vlike => found match for $it")
                    return Pair(treeVal.proxyId, treeVal.proxyCC)
                }
            }
        }
        return Pair("","")
    }

    private fun getMostSpecificRouteMatch(uid: Int, ipstr: String, port: Int = 0): IpRuleStatus {
        val k = treeKey(ipstr)
        if (!k.isNullOrEmpty()) {
            val vlike = treeValLike(uid, port)
            // rules at the end of the list have higher precedence as they're more specific
            // (think: 0.0.0.0/0 vs 1.1.1.1/32)
            val x = try {
                iptree.valuesLike(k, vlike)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "err iptree.valuesLike($k, $vlike) for uid: $uid", e)
                return IpRuleStatus.NONE
            }
            // ex: uid: 10169, k: 142.250.67.78, vlike: 10169:443 => x: 10169:443:0
            // (10169:443:0) => (uid : port : rule[0->none, 1-> block, 2 -> trust, 3 -> bypass])
            logv("getMostSpecificRouteMatch: $uid, $k, $vlike => $x")
            val treeVals = x?.split(Backend.Vsep) ?: return IpRuleStatus.NONE
            treeVals.reversed().forEach {
                val treeVal = convertStringToTreeVal(it)
                if (treeVal == null) {
                    logv("getMostSpecificRouteMatch: $uid, $k, $vlike => no match for $it")
                    return@forEach
                }
                if (treeVal.uid == uid && treeVal.port == port && treeVal.status != IpRuleStatus.NONE) {
                    logv("getMostSpecificRouteMatch: $uid, $k, $vlike => found match for $it")
                    return treeVal.status
                }
            }
        }
        return IpRuleStatus.NONE
    }

    private fun getMostSpecificRouteProxies(uid: Int, ipstr: String, port: Int = 0): Pair<String, String> {
        val k = treeKey(ipstr)
        if (!k.isNullOrEmpty()) {
            val vlike = treeValLike(uid, port)
            // rules at the end of the list have higher precedence as they're more specific
            // (think: 0.0.0.0/0 vs 1.1.1.1/32)
            val x = try {
                iptree.valuesLike(k, vlike)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "err iptree.valuesLike($k, $vlike) for uid: $uid", e)
                return Pair("", "")
            }
            // ex: uid: 10169, k: 142.250.67.78, vlike: 10169:443 => x: 10169:443:0
            // (10169:443:0) => (uid : port : rule[0->none, 1-> block, 2 -> trust, 3 -> bypass])
            logv("getMostSpecificRouteMatch: $uid, $k, $vlike => $x")
            val treeVals = x?.split(Backend.Vsep) ?: return Pair("","")
            treeVals.reversed().forEach {
                val treeVal = convertStringToTreeVal(it)
                if (treeVal == null) {
                    logv("getMostSpecificRouteProxies: $uid, $k, $vlike => no match for $it")
                    return Pair("", "")
                }
                if (treeVal.uid == uid && treeVal.port == port) {
                    logv("getMostSpecificRouteProxies: $uid, $k, $vlike => $it")
                    return Pair(treeVal.proxyId, treeVal.proxyCC)
                }
            }
        }
        return Pair("","")
    }

    suspend fun deleteRulesByUid(uid: Int) {
        db.getRulesByUid(uid).forEach {
            val pair = it.getCustomIpAddress() ?: return@forEach
            val ipaddr = pair.first
            val port = pair.second
            val k = normalize(ipaddr)
            if (!k.isNullOrEmpty()) {
                try {
                    iptree.esc(k, treeVal(it.uid, port, it.status, it.proxyId, it.proxyCC))
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_FIREWALL, "err iptree.esc($k) for uid: ${it.uid}", e)
                }
            }
        }
        db.deleteRulesByUid(uid)
        resultsCache.invalidateAll()
        Logger.i(LOG_TAG_FIREWALL, "deleted all ip rules for uid: $uid")
    }

    suspend fun deleteRules(list: List<CustomIp>) {
        list.forEach {
            val pair = it.getCustomIpAddress() ?: return@forEach
            val ipaddr = pair.first
            val port = pair.second
            val k = normalize(ipaddr)
            if (!k.isNullOrEmpty()) {
                try {
                    iptree.esc(k, treeVal(it.uid, port, it.status, it.proxyId, it.proxyCC))
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_FIREWALL, "err iptree.esc($k) for uid: ${it.uid}", e)
                }
            }
        }
        db.deleteRules(list)
        resultsCache.invalidateAll()
    }

    suspend fun deleteAllAppsRules() {
        db.deleteAllAppsRules()
        try {
            iptree.clear()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_FIREWALL, "err iptree.clear()", e)
        }
        resultsCache.invalidateAll()
    }

    suspend fun getObj(uid: Int, ipAddress: String, port: Int = 0): CustomIp? {
        return db.getCustomIpDetail(uid, ipAddress, port)
    }

    suspend fun mkCustomIp(uid: Int, ipAddress: String, port: Int = UNSPECIFIED_PORT): CustomIp {
        return makeCustomIp(
            uid = uid,
            ipAddress = ipAddress,
            port = port,
            status = IpRuleStatus.NONE,
            wildcard = false,
            proxyId = "",
            proxyCC = ""
        )
    }

    private fun makeCustomIp(
        uid: Int,
        ipAddress: String,
        port: Int?,
        status: IpRuleStatus,
        wildcard: Boolean = false,
        proxyId: String,
        proxyCC: String
    ): CustomIp {
        val customIp = CustomIp()
        customIp.ipAddress = ipAddress // empty for port-only rules, always normalized
        customIp.port = port ?: UNSPECIFIED_PORT
        customIp.protocol = ""
        customIp.isActive = true
        customIp.status = status.id
        customIp.wildcard = wildcard
        customIp.proxyId = proxyId
        customIp.proxyCC = proxyCC
        customIp.modifiedDateTime = System.currentTimeMillis()

        val ipaddr = customIp.getCustomIpAddress()?.first
        if (ipaddr == null) {
            Logger.w(LOG_TAG_FIREWALL, "Invalid IP address added")
            customIp.uid = uid
            customIp.ruleType = IPRuleType.IPV4.id
            return customIp
        }

        // TODO: is this needed in database?
        customIp.ruleType =
            if (ipaddr.isIPv6) {
                IPRuleType.IPV6.id
            } else {
                IPRuleType.IPV4.id
            }
        customIp.uid = uid
        return customIp
    }

    // chances of null pointer exception while converting the string object to
    // IPAddress().address ref: https://seancfoley.github.io/IPAddress/
    private fun padAndNormalize(ipaddr: IPAddress): String {
        var ipStr: String = ipaddr.toNormalizedString()
        try {
            if (ipaddr.isIPv4) {
                ipStr = padIpv4Cidr(ipaddr.toNormalizedString())
            }
            val pair = hostAddr(ipStr)
            // normalize() (which delegates to treeKey) returns null for wildcard
            // patterns whose range cannot be expressed as a single CIDR block —
            // e.g. *.255.255.255 because assignPrefixForSingleBlock()
            // returns null for such addresses. Collapsing to "" here would
            // silently corrupt the stored rule (empty ipAddress, displayed as
            // ":0", and an empty edit field). Fall back to the padded string so
            // the user-supplied wildcard is preserved in the database.  The rule
            // will simply be skipped by the CIDR-only ip trie (treeKey returns
            // null) rather than being silently destroyed.
            return normalize(pair.first) ?: ipStr
        } catch (e: NullPointerException) {
            Logger.e(Logger.LOG_TAG_VPN, "Invalid IP address added", e)
        }
        return "" // empty ips mean its a port-only rule
    }

    private fun padIpv4Cidr(cidr: String): String {
        // remove port number from the IP address
        // [192.x.y/24]:80
        // ip => [192.x.y/24]
        val ip = cidr.split(":")[0]
        // plaincidr => 192.x.y/24
        val hasbraces = ip.contains("[") and ip.contains("]")
        val plaincidr = ip.replace("[", "").replace("]", "")
        // parts => [192.x.y, 24]
        val parts = plaincidr.split("/")
        // ipparts => [192, x, y]
        val ipParts = parts[0].split(".").toMutableList()
        if (ipParts.size == 4) {
            return cidr
        }
        // Pad the IP address with zeros if not fully specified
        while (ipParts.size < 4) {
            // ipparts => [192, x, y, *]
            ipParts.add("*")
        }
        // Remove the last part of the IP address if it is 0
        // 192.x.y.0 => 192.x.y.*; 192.x.0.* => 192.x.*.*
        for (i in (ipParts.size - 1) downTo 0) {
            if (ipParts[i] == "*") {
                continue
            } else if (ipParts[i] == "0") {
                ipParts[i] = "*"
            } else {
                break
            }
        }
        // Reassemble the IP address; paddedIp => 192.x.y.*
        val paddedIp = ipParts.joinToString(".")
        // Reassemble the CIDR string
        if (parts.size == 1) return paddedIp
        return if (hasbraces) {
            "[$paddedIp/${parts[1]}]"
        } else {
            "$paddedIp/${parts[1]}"
        }
    }

    suspend fun getRulesByUid(uid: Int): List<CustomIp> {
        return db.getRulesByUid(uid)
    }

    /**
     * Canonicalizes prefixed [IPAddress] instances so equivalent representations map to a single
     * canonical rule:
     *  - Single-host prefixes (`1.2.3.4/32`, `2001:db8::1/128`) strip the redundant host prefix
     *    length so they match bare host rules (`1.2.3.4`, `2001:db8:0:0:0:0:0:1`).
     *  - Subnet prefixes with non-zero host bits (`192.168.1.5/24`, `2001:db8::5/32`) mask host
     *    bits via [IPAddress.toPrefixBlock] (`192.168.1.0/24`, `2001:db8::/32`) so they match
     *    canonical CIDR subnets and are enforceable by Firestack's CIDR-only ip trie.
     */
    fun canonicalizeIpAddress(ipaddr: IPAddress): IPAddress {
        if (!ipaddr.isPrefixed) return ipaddr
        val prefixLen = ipaddr.networkPrefixLength ?: return ipaddr
        return if (prefixLen >= ipaddr.bitCount) {
            ipaddr.withoutPrefixLength()
        } else {
            ipaddr.toPrefixBlock()
        }
    }

    fun normalizeIp(ipaddr: IPAddress): String {
        return padAndNormalize(ipaddr)
    }

    fun buildCustomIpRule(
        uid: Int,
        normalizedIp: String,
        port: Int,
        status: IpRuleStatus,
        protocol: String = "",
        proxyId: String = "",
        proxyCC: String = ""
    ): CustomIp {
        val c = makeCustomIp(uid, normalizedIp, port, status, wildcard = false, proxyId, proxyCC)
        c.protocol = protocol
        return c
    }

    suspend fun bulkUpsertIpRules(
        rules: List<CustomIp>,
        legacyRowsToDelete: List<CustomIp> = emptyList()
    ) {
        if (rules.isEmpty() && legacyRowsToDelete.isEmpty()) return
        db.replaceRulesInChunks(legacyRowsToDelete, rules, BULK_CHUNK_SIZE)
        legacyRowsToDelete.forEach { old ->
            val pair = old.getCustomIpAddress() ?: return@forEach
            val k = normalize(pair.first) ?: treeKey(old.ipAddress)
            if (!k.isNullOrEmpty()) {
                try {
                    iptree.esc(k, treeVal(old.uid, pair.second, old.status, old.proxyId, old.proxyCC))
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_FIREWALL, "err iptree.esc($k) for uid: ${old.uid}", e)
                }
            }
        }
        rules.forEach { c ->
            val k = treeKey(c.ipAddress)
            if (!k.isNullOrEmpty()) {
                try {
                    iptree.escLike(k, treeValLike(c.uid, c.port))
                    iptree.add(k, treeVal(c.uid, c.port, c.status, c.proxyId, c.proxyCC))
                    if (c.proxyCC.isNotEmpty()) selectedCCs.add(c.proxyCC)
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_FIREWALL, "err iptree.add($k) for uid: ${c.uid}", e)
                }
            }
        }
        resultsCache.invalidateAll()
    }

    suspend fun addIpRule(uid: Int, ipstr: IPAddress, port: Int?, status: IpRuleStatus, proxyId: String, proxyCC: String): CustomIp {
        Logger.i(
            LOG_TAG_FIREWALL,
            "ip rule, add rule for ($uid) ip: $ipstr, $port with status: ${status.name}"
        )
        val normalizedIp = padAndNormalize(ipstr)
        val c = makeCustomIp(uid, normalizedIp, port, status, wildcard = false, proxyId, proxyCC)
        db.insert(c)
        val k = treeKey(normalizedIp)
        if (!k.isNullOrEmpty()) {
            try {
                iptree.escLike(k, treeValLike(uid, port ?: 0))
                iptree.add(k, treeVal(uid, port ?: 0, status.id, proxyId, proxyCC))
                Logger.d(LOG_TAG_FIREWALL, "iptree.add($k, ${treeVal(uid, port ?: 0, status.id, proxyId, proxyCC)})")
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "err iptree.add($k) for uid: $uid", e)
            }
        }
        resultsCache.invalidateAll()
        return c
    }

    suspend fun updateUids(uids: List<Int>, newUids: List<Int>) {
        val pairs =
            uids.zip(newUids)
                .filter { (oldUid, newUid) ->
                    oldUid != newUid &&
                        oldUid != Constants.UID_EVERYBODY &&
                        newUid != Constants.UID_EVERYBODY
                }
                .distinct()
        if (pairs.isEmpty()) return

        val ips = db.getIpRules()
        val activePairs = pairs.filter { (oldUid, _) -> ips.any { it.uid == oldUid } }
        if (activePairs.isEmpty()) return

        // Two-phase remapping prevents rule clobbering when two apps swap or chain UIDs
        // (e.g. 10100 -> 10101 and 10101 -> 10100) across backup/restore.
        activePairs.forEachIndexed { index, (oldUid, _) ->
            val tempUid = TEMP_REMAP_UID_BASE - index
            db.updateUid(oldUid, tempUid)
        }
        activePairs.forEachIndexed { index, (_, newUid) ->
            val tempUid = TEMP_REMAP_UID_BASE - index
            db.updateUid(tempUid, newUid)
        }
        resultsCache.invalidateAll()
        load()
        Logger.i(LOG_TAG_FIREWALL, "ip rules updated (${activePairs.size} uid mappings)")
    }

    suspend fun updateUid(oldUid: Int, newUid: Int) {
        db.updateUid(oldUid, newUid)
        resultsCache.invalidateAll()
        load()
        Logger.i(LOG_TAG_FIREWALL, "ip rules updated for $oldUid to $newUid")
    }

    suspend fun replaceIpRule(
        prevRule: CustomIp,
        ipaddr: IPAddress,
        port: Int?,
        newStatus: IpRuleStatus,
        proxyId: String,
        proxyCC: String
    ) {
        val pair = prevRule.getCustomIpAddress()
        if (pair == null) {
            Logger.e(LOG_TAG_FIREWALL, "invalid IP address on replaceIpRule ${prevRule.ipAddress}, ${prevRule.port}")
            return
        }

        val prevIpaddr = pair.first
        val prevPort = pair.second
        // normalize() returns null for non-CIDR-able wildcards (e.g. *.255.255.255).
        // Fall back to the raw stored string so the old DB row can still be located
        // and deleted during an edit, otherwise the replacement silently leaks the
        // stale rule.
        val prevIpAddrStr = normalize(prevIpaddr) ?: prevRule.ipAddress
        val newIpAddrStr = padAndNormalize(ipaddr)
        Logger.i(
            LOG_TAG_FIREWALL,
            "ip rule, replace (${prevRule.uid}); ${prevIpAddrStr}:${prevPort}; new: $ipaddr:$port, ${newStatus.name}"
        )
        val isDeleted = db.deleteRule(prevRule.uid, prevIpAddrStr, prevRule.port)
        if (isDeleted == 0) {
            // delete didn't occur with normalized addr, use ip from prevRule obj
            db.deleteRule(prevRule.uid, prevRule.ipAddress, prevRule.port)
        }
        val newRule = makeCustomIp(prevRule.uid, newIpAddrStr, port, newStatus, wildcard = false, proxyId, proxyCC)
        db.insert(newRule)
        val pk = treeKey(prevIpAddrStr)
        if (!pk.isNullOrEmpty()) {
            try {
                iptree.escLike(pk, treeValLike(prevRule.uid, prevRule.port))
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "err iptree.escLike($pk) for uid: ${prevRule.uid}", e)
            }
        }
        val nk = treeKey(newIpAddrStr)
        if (!nk.isNullOrEmpty()) {
            try {
                iptree.escLike(nk, treeValLike(newRule.uid, port ?: 0))
                iptree.add(nk, treeVal(newRule.uid, port ?: 0, newStatus.id, proxyId, proxyCC))
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "err iptree.add($nk) for uid: ${newRule.uid}", e)
            }
        }
        resultsCache.invalidateAll()
    }

    // translated from go, net.SplitHostPort()
    class AddrError(val err: String, val addr: String) : Exception()

    fun addrErr(addr: String, why: String): Triple<String, String, Exception?> {
        return Triple("", "", AddrError(why, addr))
    }

    fun splitHostPort(hostport: String): Triple<String, String, Exception?> {
        val missingPort = "missing port in address"
        val tooManyColons = "too many colons in address"

        var host = ""
        var port = ""
        val err: Exception? = null
        var j = 0
        var k = 0

        // The port starts after the last colon.
        val i = hostport.lastIndexOf(':')
        if (i < 0) {
            return addrErr(hostport, missingPort)
        }

        if (hostport[0] == '[') {
            // Expect the first ']' just before the last ':'.
            val end = hostport.indexOf(']')
            if (end < 0) {
                return addrErr(hostport, "missing ']' in address")
            }
            when (end + 1) {
                hostport.length -> {
                    // There can't be a ':' behind the ']' now.
                    return addrErr(hostport, missingPort)
                }
                i -> {
                    // The expected result.
                }
                else -> {
                    // Either ']' isn't followed by a colon, or it is
                    // followed by a colon that is not the last one.
                    if (hostport[end + 1] == ':') {
                        return addrErr(hostport, tooManyColons)
                    }
                    return addrErr(hostport, missingPort)
                }
            }
            host = hostport.substring(1, end)
            j = 1
            k = end + 1 // there can't be a '[' resp. ']' before these positions
        } else {
            host = hostport.substring(0, i)
            if (host.contains(':')) {
                return addrErr(hostport, tooManyColons)
            }
        }
        if (hostport.substring(j).contains('[')) {
            return addrErr(hostport, "unexpected '[' in address")
        }
        if (hostport.substring(k).contains(']')) {
            return addrErr(hostport, "unexpected ']' in address")
        }

        port = hostport.substring(i + 1)
        return Triple(host, port, err)
    }

    /**
     * Returns true if the parsed address can be enforced by the CIDR-only ip
     * trie. Single addresses, CIDR notation, and wildcards that align to a
     * single CIDR block are always enforceable. Sequential ranges such as
     * "0.0.6.178-228" are enforceable only when their span aligns to a single
     * CIDR block (e.g. "1.2.252-255.*" => 1.2.252.0/22); anything else would
     * be rejected by the Go trie (see the crash in
     * Backend$proxyIpTree.add) and should be refused by the UI.
     */
    fun isCidrEnforceable(ipaddr: IPAddress?): Boolean {
        if (ipaddr == null) return false
        return try {
            if (!ipaddr.isMultiple) return true
            ipaddr.assignPrefixForSingleBlock() != null
        } catch (e: Exception) { // IncompatibleAddressException for non-prefix-block inputs
            Logger.w(LOG_TAG_FIREWALL, "err isCidrEnforceable, ${e.message}", e)
            false
        }
    }

    /**
     * Validates an explicit port segment when a `host:port` or `[ipv6]:port` separator was
     * supplied. Returns true when no explicit port is present, or when the explicit port is
     * numeric and within `0..65535`.
     */
    fun isValidExplicitPort(input: String, parsedPort: Int): Boolean {
        val hp = splitHostPort(input)
        return hp.first.isEmpty() || (hp.second.toIntOrNull() != null && parsedPort in 0..65535)
    }

    fun getIpNetPort(inp: String): Pair<IPAddress?, Int> {
        val h = splitHostPort(inp)
        var ipNet: IPAddress? = null
        var port = 0
        if (h.first.isEmpty()) {
            try {
                val ips = IPAddressString(inp)
                ips.validate()
                ipNet = ips.address
            } catch (e: Exception) {
                Logger.w(LOG_TAG_FIREWALL, "err: getIpNetPort, ${e.message}", e)
            }
        } else {
            try {
                ipNet = IPAddressString(h.first).address
                port = h.second.toIntOrNull() ?: 0
            } catch (e: Exception) {
                Logger.w(LOG_TAG_FIREWALL, "err: getIpNetPort, ${e.message}", e)
            }
        }
        return Pair(ipNet, port)
    }

    suspend fun tombstoneRulesByUid(oldUid: Int) {
        Logger.i(LOG_TAG_FIREWALL, "tombstone rules for uid: $oldUid")
        // here tombstone means negating the uid of the rule
        // this is used when the app is uninstalled, so that the rules are not deleted
        // but the uid is set to (-1 * uid), so that the rules are not applied
        val newUid = if (oldUid > 0) -1 * oldUid else oldUid
        if (newUid == oldUid) {
            Logger.w(LOG_TAG_FIREWALL, "tombstone: same uids, old: $oldUid, new: $newUid, no-op")
            return
        }
        db.tombstoneRulesByUid(oldUid, newUid)
        resultsCache.invalidateAll()
        load()
    }

    fun joinIpNetPort(ipNet: String, port: Int = 0): String {
        return if (ipNet.contains(":") || ipNet.contains("/")) {
            "[$ipNet]:$port"
        } else {
            "$ipNet:$port"
        }
    }

    suspend fun stats(): String {
        val sb = StringBuilder()
        val treeLen = try {
            iptree.len()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_FIREWALL, "err iptree.len()", e)
            -1L
        }
        sb.append("   iptree len: $treeLen\n")
        sb.append("   db len: ${db.getRulesCount()}\n")

        return sb.toString()
    }

    suspend fun isPortRuleSetForIp(ipcsv: String, uid: Int): Boolean {
        // see if there is any port based rules available for the given ip, use RoutesLike and
        // parse the returned list and see if there is any port based rule
        return ipcsv.split(",").any { ip ->
            val ipaddr = getIpNetPort(ip).first ?: return@any false // ignore the port
            val normalized = normalize(ipaddr).orEmpty()
            if (normalized.isEmpty()) return@any false

            val res = try {
                iptree.valuesLike(normalized, treeValLike(uid))
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "err iptree.valuesLike($normalized) for uid: $uid", e)
                return@any false
            } ?: return@any false
            val reversed = res.split(Backend.Vsep).reversed()
            if (reversed.isEmpty()) return@any false

            var isAnyTrusted = false
            reversed.forEach {
                val a = convertStringToTreeVal(it)
                if (a?.port != 0 && (a?.status == IpRuleStatus.TRUST || a?.status == IpRuleStatus.BYPASS_UNIVERSAL)) {
                    isAnyTrusted = true
                }
            }
            if (!isAnyTrusted) Logger.vv(LOG_TAG_FIREWALL, "isPortRuleSetForIp: $ip, $uid => false")
            else Logger.i(LOG_TAG_FIREWALL, "isPortRuleSetForIp: $ip, $uid => true")

            return isAnyTrusted
        }
    }
}
