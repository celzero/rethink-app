/*
 * Copyright 2021 RethinkDNS and its authors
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
import com.celzero.bravedns.util.Logger.LOG_TAG_DNS
import com.celzero.bravedns.util.Logger.LOG_TAG_FIREWALL
import android.content.Context
import android.os.SystemClock.elapsedRealtime
import androidx.lifecycle.LiveData
import com.celzero.bravedns.R
import com.celzero.bravedns.RethinkDnsApplication.Companion.DEBUG
import com.celzero.bravedns.database.CustomDomain
import com.celzero.bravedns.database.CustomDomainRepository
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Utilities.isAtleastR
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.RadixTree
import inet.ipaddr.IPAddressString
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.net.IDN
import java.net.URI
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

object DomainRulesManager : KoinComponent {

    private val db by inject<CustomDomainRepository>()

    private val trie: RadixTree by lazy { Backend.newRadixTree() }
    // fixme: find a better way to handle trusted domains without using two data structures
    // map to store the trusted domains with set of uids
    private val trustedMap = ConcurrentHashMap<String, Set<Int>>()
    // even though we have trustedMap, we need to keep the trie for wildcard matching
    private val trustedTrie: RadixTree by lazy { Backend.newRadixTree() }

    // Regexes strictly enforce ASCII RFC 1035/1123 hostnames (max 63 chars/label, at least one ASCII
    // letter in the final TLD label of 2+ chars) so numeric IP wildcards, non-ASCII lookalikes,
    // and unencoded Unicode labels are never accepted into the RadixTree.
    private val domainRegex =
        Pattern.compile(
            "^(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\\.)+(?:(?=[a-zA-Z0-9-]*[a-zA-Z])[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9]))$"
        )

    private val wcRegex =
        Pattern.compile(
            "^\\*\\.(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\\.)*(?:(?=[a-zA-Z0-9-]*[a-zA-Z])[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9]))$"
        )

    private val selectedCCs: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private const val KV_SEP = ":"
    private const val BULK_CHUNK_SIZE = 2_500
    private const val TEMP_REMAP_UID_BASE = -100_000_000
    @Volatile private var loaded = false
    private val loadMutex = Mutex()

    enum class Status(val id: Int) {
        NONE(0),
        BLOCK(1),
        TRUST(2);

        companion object {

            fun getLabel(context: Context): Array<String> {
                return arrayOf(
                    context.getString(R.string.ci_no_rule),
                    context.getString(R.string.ci_block),
                    context.getString(R.string.ci_trust_rule)
                )
            }

            fun getStatus(statusId: Int?): Status {
                if (statusId == null) {
                    return NONE
                }

                return when (statusId) {
                    NONE.id -> NONE
                    TRUST.id -> TRUST
                    BLOCK.id -> BLOCK
                    else -> NONE
                }
            }
        }
    }

    sealed interface DomainValidationResult {
        data class Valid(val normalizedDomain: String, val wasIdnConverted: Boolean) :
            DomainValidationResult

        data object InvalidNonAscii : DomainValidationResult
        data object InvalidDomain : DomainValidationResult
        data object InvalidWildcard : DomainValidationResult
    }

    sealed interface DomainInputFeedback {
        data object None : DomainInputFeedback
        data class IdnConverted(val punycodeDomain: String) : DomainInputFeedback
        data object InvalidNonAscii : DomainInputFeedback
    }

    enum class DomainType(val id: Int) {
        DOMAIN(0),
        WILDCARD(1);

        companion object {
            fun getType(id: Int): DomainType {
                return when (id) {
                    DOMAIN.id -> DOMAIN
                    WILDCARD.id -> WILDCARD
                    else -> DOMAIN
                }
            }
        }
    }

    suspend fun getObj(uid: Int, domain: String): CustomDomain? {
        return db.getCustomDomain(uid, domain)
    }

    // update the cache with the domain and its status based on the domain type
    fun updateTrie(cd: CustomDomain) {
        val key = mkTrieKey(cd.domain, cd.uid)
        val value = mkTrieValue(cd.status.toString(), cd.proxyId, cd.proxyCC)
        trie.set(key, value)
    }

    private fun mkTrieKey(d: String, uid: Int): String? {
        // *.google.co.uk -> .google.co.uk,<uid>
        // not supported by IpTrie: google.* -> google.,<uid>
        val domain = d.removePrefix("*")
        return (domain.lowercase(Locale.ROOT) + Backend.Ksep + uid)
    }

    private fun mkTrieKeyForTrustedMap(d: String): String? {
        // *.google.co.uk -> .google.co.uk
        val domain = d.removePrefix("*")
        return domain.lowercase(Locale.ROOT)
    }

    private fun mkTrieValue(status: String, proxyId: String, proxyCC: String): String? {
        return ("${status}$KV_SEP${proxyId}$KV_SEP${proxyCC}")
    }

    suspend fun ensureLoaded() {
        if (!loaded) {
            loadMutex.withLock {
                if (!loaded) {
                    loadLocked()
                }
            }
        }
    }

    suspend fun load(): Long {
        return loadMutex.withLock {
            loadLocked()
        }
    }

    private suspend fun loadLocked(): Long {
        trie.clear()
        trustedTrie.clear()
        trustedMap.clear()
        selectedCCs.clear()
        db.getAllCustomDomains().forEach { cd ->
            // adding as part of defensive programming, even adding these rules to cache will
            // not cause any issues, but to avoid unnecessary entries in the trie, skipping these
            // entries
            if (cd.uid < 0 && cd.uid != Constants.UID_EVERYBODY) {
                Logger.i(LOG_TAG_DNS, "skipping domain rule for uid: ${cd.uid}")
                return@forEach
            }
            val key = mkTrieKey(cd.domain, cd.uid)
            val value = mkTrieValue(cd.status.toString(), cd.proxyId, cd.proxyCC)
            trie.set(key, value)
            maybeAddToTrustedMap(cd)
            if (cd.proxyCC.isNotEmpty()) selectedCCs.add(cd.proxyCC)
        }
        loaded = true
        val trieLen = trie.len()
        Logger.i(LOG_TAG_DNS, "DomainRulesManager: loaded $trieLen rules from db")
        return trieLen
    }

    fun getAllUniqueCCs(): List<String> {
        Logger.v(LOG_TAG_DNS, "getAllUniqueCCs: $selectedCCs")
        return selectedCCs.toList()
    }

    private fun maybeAddToTrustedMap(cd: CustomDomain) {
        if (cd.status != Status.TRUST.id) return

        val domain = cd.domain.lowercase(Locale.ROOT)
        val key = mkTrieKeyForTrustedMap(domain)

        trustedTrie.set(key, cd.status.toString())

        trustedMap.compute(domain) { _, old ->
            (old ?: emptySet()) + cd.uid
        }
    }

    fun status(d: String, uid: Int): Status {
        val st = elapsedRealtime()
        val domain = d.lowercase(Locale.ROOT)
        // check if the domain is added in custom domain list
        when (val rule = getDomainRule(domain, uid)) {
            Status.TRUST -> {
                Logger.d(LOG_TAG_DNS, "DomainRulesManager.getDomainRule($domain, uid=$uid) exact-trusted, time: ${elapsedRealtime() - st} ms")
                return Status.TRUST
            }
            Status.BLOCK -> {
                Logger.d(LOG_TAG_DNS, "DomainRulesManager.getDomainRule($domain, uid=$uid) exact-blocked, time: ${elapsedRealtime() - st} ms")
                return Status.BLOCK
            }
            Status.NONE -> {
                Logger.d(LOG_TAG_DNS, "DomainRulesManager.getDomainRule($domain, uid=$uid) exact-none, time: ${elapsedRealtime() - st} ms")
            }
        }

        // check if the received domain is matching with the custom wildcard
        val wc = matchesWildcard(domain, uid)
        Logger.d(LOG_TAG_DNS, "DomainRulesManager.matchesWildcard($domain, uid=$uid) status=$wc, time: ${elapsedRealtime() - st} ms")
        return wc
    }

    private fun matchesWildcard(domain: String, uid: Int): Status {
        val key = mkTrieKey(domain, uid)
        val match = trie.getAny(key) // matches the longest prefix
        if (match.isNullOrEmpty()) {
            // no match found, return NONE
            if (DEBUG) Logger.vv(LOG_TAG_DNS, "matchesWildcard: $domain($uid), no match found")
            return Status.NONE
        }
        val status = match.split(KV_SEP)[0]
        val res = Status.getStatus(status.toIntOrNull())
        if (DEBUG) Logger.vv(LOG_TAG_DNS, "matchesWildcard: $domain($uid), res: $res")
        return res
    }

    fun getDomainRule(domain: String, uid: Int): Status {
        val key = mkTrieKey(domain, uid)
        val match = trie.get(key)
        if (match.isNullOrEmpty()) {
            // no match found, return NONE
            if (DEBUG) Logger.vv(LOG_TAG_DNS, "domain rule for $key, no match found")
            return Status.NONE
        }
        val status = match.split(KV_SEP)[0]
        val res = Status.getStatus(status.toIntOrNull())
        if (DEBUG) Logger.vv(LOG_TAG_DNS, "domain rule for $key, res: $res")
        return res
    }

    // evaluates domain rules for the given domain(s) and uid.
    // on Android R and above, only the first domain is considered, as the Go backend supplies it
    // as the accurate domain. Returns the resolved Status along with the matched domain (trust
    // takes precedence over block); NONE otherwise. Used by the tunnel managers.
    fun getAggregatedDomainRule(domain: String?, uid: Int): Pair<Status, String?> {
        if (domain.isNullOrEmpty()) {
            return Pair(Status.NONE, "")
        }

        val domains = if (isAtleastR()) {
            // on Android R and above, go will give the first domain as the accurate domain so
            // no need to check further domains
            val d = domain.lowercase(Locale.ROOT).split(",").firstOrNull()
            if (d.isNullOrEmpty()) return Pair(Status.NONE, "")
            listOf(d)
        } else {
            domain.lowercase(Locale.ROOT).split(",")
        }

        if (domains.isEmpty()) {
            return Pair(Status.NONE, "")
        }

        var hasTrustedDomain = false
        var trustedDomain = ""
        var hasBlockedDomain = false
        var blockedDomain = ""
        for (d in domains) {
            when (status(d, uid)) {
                Status.TRUST -> {
                    hasTrustedDomain = true
                    trustedDomain = d
                }

                Status.BLOCK -> {
                    hasBlockedDomain = true
                    blockedDomain = d
                }

                else -> {
                    // no-op
                }
            }
        }

        return when {
            hasTrustedDomain -> Pair(Status.TRUST, trustedDomain)
            hasBlockedDomain -> Pair(Status.BLOCK, blockedDomain)
            else -> Pair(Status.NONE, "")
        }
    }

    fun getProxyForDomain(uid: Int, domain: String): Pair<String, String> {
        try {
            val key = mkTrieKey(domain, uid)
            var proxyId = ""
            var proxyCC = ""
            val match = trie.get(key)
            if (match.isNullOrEmpty()) {
                return Pair("", "")
            }
            val parts = match.split(KV_SEP)

            if (parts.size <= 2) return Pair("", "")

            // not expecting index out of bounds here, as the value is constructed while inserting
            // still adding try-catch to avoid any crashes
            // status:proxyId:proxyCC
            proxyId = parts[1]
            proxyCC = parts[2]

            // empty proxyId means no proxy rule for the domain, check for wildcard
            if (proxyId.isNotEmpty() || proxyCC.isNotEmpty()) {
                return Pair(proxyId, proxyCC)
            } else {
                val wild = trie.getAny(key)
                if (wild.isNullOrEmpty()) return Pair("", "")

                val wildParts = wild.split(KV_SEP)
                if (wildParts.size <= 2) return Pair("", "")

                proxyId = wildParts[1]
                proxyCC = wildParts[2]
                return Pair(proxyId, proxyCC)
            }
        } catch (_: Exception) {
            return Pair("", "")
        }
    }

    fun isDomainTrusted(d: String?): Boolean {
        val st = elapsedRealtime()
        if (d.isNullOrEmpty()) {
            Logger.d(LOG_TAG_DNS, "DomainRulesManager.isDomainTrusted(empty) for $d, time: ${elapsedRealtime() - st} ms")
            return false
        }
        val domain = d.lowercase(Locale.ROOT)
        val res = trustedTrie.hasAny(domain)
        Logger.d(LOG_TAG_DNS, "DomainRulesManager.isDomainTrusted($domain) result=$res, time: ${elapsedRealtime() - st} ms")
        return res
    }

    suspend fun trust(cd: CustomDomain) {
        cd.status = Status.TRUST.id
        cd.modifiedTs = Calendar.getInstance().timeInMillis
        dbInsertOrUpdate(cd)
        updateTrie(cd)
        maybeUpdateTrustedMap(cd.uid, cd.domain, Status.TRUST)
    }

    suspend fun changeStatus(
        domain: String,
        uid: Int,
        ips: String,
        type: DomainType,
        status: Status
    ) {
        val cd = mkCustomDomain(domain, uid, ips, type, status.id)
        dbInsertOrUpdate(cd)
        updateTrie(cd)
        maybeUpdateTrustedMap(uid, cd.domain, status)
    }

    suspend fun block(domain: String, uid: Int, ips: String = "", type: DomainType) {
        val cd = mkCustomDomain(domain, uid, ips, type, Status.BLOCK.id)
        dbInsertOrUpdate(cd)
        updateTrie(cd)
        maybeUpdateTrustedMap(uid, cd.domain, Status.BLOCK)
    }

    suspend fun block(cd: CustomDomain) {
        cd.status = Status.BLOCK.id
        cd.modifiedTs = Calendar.getInstance().timeInMillis
        dbInsertOrUpdate(cd)
        updateTrie(cd)
        maybeUpdateTrustedMap(cd.uid, cd.domain, Status.BLOCK)
    }

    suspend fun noRule(cd: CustomDomain) {
        cd.status = Status.NONE.id
        cd.modifiedTs = Calendar.getInstance().timeInMillis
        dbInsertOrUpdate(cd)
        updateTrie(cd)
        maybeUpdateTrustedMap(cd.uid, cd.domain, Status.NONE)
    }

    suspend fun addDomainRule(d: String, status: Status, type: DomainType, uid: Int) {
        val cd = mkCustomDomain(d, uid, "", type, status.id)
        dbInsertOrUpdate(cd)
        updateTrie(cd)
        maybeUpdateTrustedMap(uid, cd.domain, status)
    }

    private fun maybeUpdateTrustedMap(uid: Int, domain: String, status: Status) {
        val d = domain.lowercase(Locale.ROOT)

        val result = trustedMap.compute(d) { _, old ->
            val updated = if (status == Status.TRUST) {
                (old ?: emptySet()) + uid
            } else {
                (old ?: emptySet()) - uid
            }

            updated.ifEmpty { null }
        }

        val key = mkTrieKeyForTrustedMap(d)

        if (result == null) {
            trustedTrie.del(key)
        } else {
            trustedTrie.set(key, Status.TRUST.id.toString())
        }
    }

    suspend fun updateDomainRule(
        d: String,
        status: Status,
        type: DomainType,
        prevDomain: CustomDomain
    ) {
        val cd = mkCustomDomain(
            d,
            prevDomain.uid,
            prevDomain.ips,
            type,
            status.id,
            prevDomain.proxyId,
            prevDomain.proxyCC
        )
        dbUpdate(prevDomain, cd)
        if (!prevDomain.domain.equals(cd.domain, ignoreCase = true) || prevDomain.uid != cd.uid) {
            removeFromTrie(prevDomain)
        }
        removeIfInTrustedMap(prevDomain.uid, prevDomain.domain)
        updateTrie(cd)
        maybeUpdateTrustedMap(cd.uid, cd.domain, status)
    }

    private suspend fun dbInsertOrUpdate(cd: CustomDomain) {
        db.insert(cd)
    }

    private suspend fun dbUpdate(prevDomain: CustomDomain, cd: CustomDomain) {
        db.update(prevDomain, cd)
    }

    private suspend fun dbDelete(cd: CustomDomain) {
        db.delete(cd)
    }

    suspend fun deleteDomain(cd: CustomDomain) {
        dbDelete(cd)
        removeFromTrie(cd)
        removeIfInTrustedMap(cd.uid, cd.domain)
    }

    private fun removeIfInTrustedMap(uid: Int, domain: String) {
        val d = domain.lowercase(Locale.ROOT)
        val result = trustedMap.compute(d) { _, old ->
            val updated = (old ?: emptySet()) - uid
            updated.ifEmpty { null }
        }
        val key = mkTrieKeyForTrustedMap(d)

        if (result == null) {
            trustedTrie.del(key)
        }
    }

    private fun clearTrustedMap(uid: Int) {
        trustedMap.keys.forEach { domain ->
            val result = trustedMap.compute(domain) { _, old ->
                val updated = (old ?: emptySet()) - uid
                updated.ifEmpty { null }
            }

            val key = mkTrieKeyForTrustedMap(domain)

            if (result == null) {
                trustedTrie.del(key)
            }
        }
    }

    suspend fun deleteRulesByUid(uid: Int) {
        val existing = db.getDomainsByUID(uid)
        existing.forEach { cd ->
            removeFromTrie(cd)
        }
        db.deleteRulesByUid(uid)
        Logger.i(LOG_TAG_DNS, "rules deleted from trie for $uid: ${existing.size}")
        clearTrustedMap(uid)
    }

    suspend fun deleteRules(list: List<CustomDomain>) {
        list.forEach { cd ->
            removeFromTrie(cd)
            removeIfInTrustedMap(cd.uid, cd.domain)
        }
        db.deleteRules(list)
    }

    suspend fun deleteAllRules() {
        db.deleteAllRules()
        trie.clear()
        trustedMap.clear()
        trustedTrie.clear()
    }

    private fun removeFromTrie(cd: CustomDomain) {
        val key = mkTrieKey(cd.domain, cd.uid)
        trie.del(key)
    }

    // Room's DAO returns a new LiveData instance on every call; cache it so
    // observers and value-reads share the same instance.
    private val cachedDomainCountLiveData: LiveData<Int> by lazy { db.getUniversalCustomDomainCount() }

    fun getUniversalCustomDomainCount(): LiveData<Int> {
        return cachedDomainCountLiveData
    }

    suspend fun getRulesCountByCC(cc: String): Int {
        return db.getRulesCountByCC(cc)
    }

    suspend fun getDomainsByUid(uid: Int): List<CustomDomain> {
        return db.getDomainsByUID(uid)
    }

    suspend fun bulkUpsertDomains(
        domains: List<CustomDomain>,
        legacyRowsToDelete: List<CustomDomain> = emptyList()
    ) {
        if (domains.isEmpty() && legacyRowsToDelete.isEmpty()) return
        db.replaceRulesInChunks(legacyRowsToDelete, domains, BULK_CHUNK_SIZE)
        legacyRowsToDelete.forEach { cd ->
            removeFromTrie(cd)
            removeIfInTrustedMap(cd.uid, cd.domain)
        }
        // Process longer domains first to preserve radix-tree prefix ordering (see rehydrateFromDB)
        domains.sortedByDescending { it.domain.length }.forEach { cd ->
            updateTrie(cd)
            maybeUpdateTrustedMap(cd.uid, cd.domain, Status.getStatus(cd.status))
            if (cd.proxyCC.isNotEmpty()) selectedCCs.add(cd.proxyCC)
        }
    }

    /**
     * Returns true when [input] is a single IPv4 or IPv6 literal (including IPv6 zone suffixes
     * such as `fe80::1%lo0`). Bare IP literals must never be stored in the domain [RadixTree].
     */
    fun isIpLiteral(input: String): Boolean {
        val cleaned = input.trim().removeSurrounding("[", "]").substringBefore('%')
        if (cleaned.isEmpty() || cleaned.contains('/')) return false
        return try {
            val parsed = IPAddressString(cleaned)
            val addr = parsed.address
            parsed.isIPAddress && addr != null && !addr.isMultiple
        } catch (_: Exception) {
            false
        }
    }

    fun containsNonAscii(input: String): Boolean {
        return input.any { it.code > 0x7F }
    }

    private fun isAllowedIdnNonAsciiCodePoint(cp: Int): Boolean {
        // Reject fullwidth/halfwidth ASCII and CJK compatibility punctuation lookalikes (e.g. ＊, ．, ｡)
        if (cp in 0xFF01..0xFF64) return false
        // Allow IDNA2008 joiners used in scripts such as Arabic, Persian, and Indic languages
        if (cp == 0x200C || cp == 0x200D) return true
        return when (Character.getType(cp).toByte()) {
            Character.UPPERCASE_LETTER,
            Character.LOWERCASE_LETTER,
            Character.TITLECASE_LETTER,
            Character.MODIFIER_LETTER,
            Character.OTHER_LETTER,
            Character.NON_SPACING_MARK,
            Character.COMBINING_SPACING_MARK -> true
            else -> false
        }
    }

    private fun hasDisallowedNonAscii(input: String): Boolean {
        var i = 0
        while (i < input.length) {
            val cp = Character.codePointAt(input, i)
            if (cp > 0x7F && !isAllowedIdnNonAsciiCodePoint(cp)) {
                return true
            }
            i += Character.charCount(cp)
        }
        return false
    }

    fun isValidDomain(url: String): Boolean {
        val cleaned = url.trim().trimEnd('.')
        if (cleaned.isEmpty() ||
            cleaned.length > 253 ||
            cleaned.contains('/') ||
            cleaned.contains(':') ||
            cleaned.contains(',') ||
            cleaned.contains(' ') ||
            containsNonAscii(cleaned)
        ) {
            return false
        }
        if (isIpLiteral(cleaned)) return false
        return domainRegex.matcher(cleaned).matches()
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

        val dms = db.getAllCustomDomains()
        val activePairs = pairs.filter { (oldUid, _) -> dms.any { it.uid == oldUid } }
        if (activePairs.isEmpty()) return

        // Two-phase atomic remapping prevents rule clobbering or orphaned negative UIDs on crash
        // when two apps swap or chain UIDs (e.g. 10100 -> 10101 and 10101 -> 10100).
        db.remapUids(activePairs, TEMP_REMAP_UID_BASE)
        load()
        Logger.i(LOG_TAG_FIREWALL, "domain rules updated (${activePairs.size} uid mappings)")
    }

    suspend fun updateUid(uid: Int, newUid: Int) {
        clearTrie(uid)
        clearTrustedMap(uid)
        db.updateUid(uid, newUid)
        rehydrateFromDB(newUid)
    }

    private suspend fun rehydrateFromDB(uid: Int) {
        val doms = db.getDomainsByUID(uid)
        if (doms.isEmpty()) {
            Logger.w(LOG_TAG_DNS, "rehydrate: zero domains for uid: $uid in db")
            return
        }

        Logger.i(LOG_TAG_DNS, "rehydrate: rehydrating ${doms.size} domains for uid: $uid")
        // process longer domains first
        val selector: (String) -> Int = { str -> str.length }
        val desc = doms.sortedByDescending { selector(it.domain) }
        desc.forEach { cd ->
            val key = mkTrieKey(cd.domain, cd.uid)
            val value = mkTrieValue(cd.status.toString(), cd.proxyId, cd.proxyCC)
            trie.set(key, value)
            maybeAddToTrustedMap(cd)
        }
    }

    private suspend fun clearTrie(uid: Int) {
        db.getDomainsByUID(uid).forEach { cd ->
            removeFromTrie(cd)
        }
    }

    suspend fun setCC(cd: CustomDomain, cc: String) {
        cd.proxyCC = cc
        val newCd = CustomDomain(cd.domain, cd.uid, cd.ips, cd.type, cd.status, cd.proxyId, cc, cd.modifiedTs, 0L, cd.version)
        Logger.d(LOG_TAG_DNS, "setCC: updating domain: ${cd.domain} to cc: $cc")
        db.update(cd, newCd)
        Logger.i(LOG_TAG_DNS, "setCC: updated domain: ${cd.domain} to $cc")
        rehydrateFromDB(cd.uid)
    }

    suspend fun setProxyId(cd: CustomDomain, proxyId: String) {
        cd.proxyId = proxyId
        val newCd = CustomDomain(cd.domain, cd.uid, cd.ips, cd.type, cd.status, proxyId, cd.proxyCC, cd.modifiedTs, 0L, cd.version)
        db.update(cd, newCd)
        Logger.i(LOG_TAG_DNS, "setProxyId: updated domain: ${cd.domain} to $proxyId")
        rehydrateFromDB(cd.uid)
    }

    suspend fun tombstoneRulesByUid(oldUid: Int) {
        Logger.i(LOG_TAG_FIREWALL, "tombstone rules for uid: $oldUid")
        // here tombstone means negating the uid of the rule
        // this is used when the app is uninstalled, so that the rules are not deleted
        // but the uid is set to (-1 * uid), so that the rules are not applied
        val newUid = if (oldUid > 0) -1 * oldUid else oldUid
        if (oldUid == newUid) {
            Logger.w(LOG_TAG_FIREWALL, "tombstone: same uids, old: $oldUid, new: $newUid, no-op")
            return
        }
        db.tombstoneRulesByUid(oldUid, newUid)
        load()
    }


    fun isWildCardEntry(url: String): Boolean {
        val cleaned = url.trim().trimEnd('.')
        if (cleaned.isEmpty() || cleaned.length > 255 || containsNonAscii(cleaned)) {
            return false
        }
        return wcRegex.matcher(cleaned).matches()
    }

    private fun parseUriHost(uriString: String): String? {
        return try {
            val uri = URI(uriString)
            val host = uri.host ?: uri.rawAuthority?.let { auth ->
                val withoutUserInfo = auth.substringAfterLast('@')
                if (withoutUserInfo.startsWith("[")) {
                    withoutUserInfo
                } else {
                    val lastColon = withoutUserInfo.lastIndexOf(':')
                    val firstColon = withoutUserInfo.indexOf(':')
                    if (lastColon > 0 && lastColon == firstColon) {
                        val portPart = withoutUserInfo.substring(lastColon + 1)
                        if (portPart.isNotEmpty() && portPart.all { it.isDigit() }) {
                            withoutUserInfo.substring(0, lastColon)
                        } else {
                            withoutUserInfo
                        }
                    } else {
                        withoutUserInfo
                    }
                }
            }
            host?.let { if (it.startsWith("www.", ignoreCase = true)) it.drop(4) else it }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractRawHost(input: String): String? {
        val trimmedInput = input.trim()
        if (trimmedInput.isEmpty()) return null

        val rawHost = when {
            // Invalid: wildcards cannot carry URL schemes or paths
            trimmedInput.contains("*") && (trimmedInput.contains("://") || trimmedInput.contains("/")) -> {
                null
            }

            // Valid wildcard candidate without scheme/path, e.g., *.example.com, *.eu
            trimmedInput.startsWith("*.") -> {
                trimmedInput
            }

            // Standard URL input with scheme, e.g., https://www.example.com/path
            trimmedInput.contains("://") -> {
                parseUriHost(trimmedInput)
            }

            // Unschemed URL with path, e.g., test.com/test (advertised in cd_dialog_desc)
            trimmedInput.contains("/") -> {
                parseUriHost("https://$trimmedInput")
            }

            // Plain domain candidate
            else -> trimmedInput
        } ?: return null

        val normalized = rawHost.trimEnd('.')
        if (normalized.isEmpty() || normalized == "*") return null
        return normalized
    }

    private enum class AsciiConversionStatus {
        OK,
        INVALID_NON_ASCII,
        INVALID_SYNTAX
    }

    private fun toAsciiCandidate(rawHost: String): Pair<AsciiConversionStatus, String?> {
        if (!containsNonAscii(rawHost)) {
            return AsciiConversionStatus.OK to rawHost.trimEnd('.').lowercase(Locale.ROOT)
        }
        val hasWcPrefix = rawHost.startsWith("*.")
        val hostBody = if (hasWcPrefix) rawHost.removePrefix("*.") else rawHost
        // Check disallowed non-ASCII characters (including lookalike asterisks/dots) before IDN.toASCII,
        // because Java's IDNA2003 implementation silently punycode-encodes math symbols like '∗' (U+2217).
        if (hasDisallowedNonAscii(hostBody)) {
            return AsciiConversionStatus.INVALID_NON_ASCII to null
        }
        if (hostBody.isEmpty() ||
            hostBody.startsWith('.') ||
            hostBody.contains("..") ||
            hostBody.any { it == '/' || it == ':' || it == ',' || it == '*' || it.isWhitespace() }
        ) {
            return AsciiConversionStatus.INVALID_SYNTAX to null
        }
        val asciiBody = try {
            IDN.toASCII(hostBody, IDN.USE_STD3_ASCII_RULES)
        } catch (_: Exception) {
            null
        }
        if (asciiBody.isNullOrBlank() || containsNonAscii(asciiBody)) {
            return AsciiConversionStatus.INVALID_NON_ASCII to null
        }
        val asciiCandidate = (if (hasWcPrefix) "*." else "") + asciiBody.trimEnd('.').lowercase(Locale.ROOT)
        return AsciiConversionStatus.OK to asciiCandidate
    }

    fun validateDomainInput(input: String, selectedType: DomainType): DomainValidationResult {
        val trimmed = input.trim()
        val syntaxFailure = if (selectedType == DomainType.WILDCARD) {
            DomainValidationResult.InvalidWildcard
        } else {
            DomainValidationResult.InvalidDomain
        }
        if (trimmed.isEmpty()) return syntaxFailure

        val rawHost = extractRawHost(trimmed)
            ?: return if (hasDisallowedNonAscii(trimmed)) {
                DomainValidationResult.InvalidNonAscii
            } else {
                syntaxFailure
            }

        val hadNonAsciiHost = containsNonAscii(rawHost)
        val (status, asciiCandidate) = toAsciiCandidate(rawHost)
        if (status == AsciiConversionStatus.INVALID_NON_ASCII) {
            return DomainValidationResult.InvalidNonAscii
        }
        if (status == AsciiConversionStatus.INVALID_SYNTAX || asciiCandidate.isNullOrEmpty()) {
            return syntaxFailure
        }

        val isValid = when (selectedType) {
            DomainType.WILDCARD -> isWildCardEntry(asciiCandidate)
            DomainType.DOMAIN -> isValidDomain(asciiCandidate)
        }
        return if (isValid) {
            DomainValidationResult.Valid(asciiCandidate, wasIdnConverted = hadNonAsciiHost)
        } else {
            syntaxFailure
        }
    }

    fun validateDomainOrWildcard(input: String): DomainValidationResult {
        val selectedType = if (input.trim().startsWith("*.")) {
            DomainType.WILDCARD
        } else {
            DomainType.DOMAIN
        }
        return validateDomainInput(input, selectedType)
    }

    fun previewDomainInput(input: String, selectedType: DomainType): DomainInputFeedback {
        val trimmed = input.trim()
        if (trimmed.isEmpty() || !containsNonAscii(trimmed)) {
            return DomainInputFeedback.None
        }

        val rawHost = extractRawHost(trimmed)
            ?: return if (hasDisallowedNonAscii(trimmed)) {
                DomainInputFeedback.InvalidNonAscii
            } else {
                DomainInputFeedback.None
            }

        if (!containsNonAscii(rawHost)) {
            return DomainInputFeedback.None
        }

        val hostBody = if (rawHost.startsWith("*.")) rawHost.removePrefix("*.") else rawHost
        if (hasDisallowedNonAscii(hostBody)) {
            return DomainInputFeedback.InvalidNonAscii
        }

        return when (val validation = validateDomainInput(trimmed, selectedType)) {
            is DomainValidationResult.Valid -> {
                if (validation.wasIdnConverted) {
                    DomainInputFeedback.IdnConverted(validation.normalizedDomain)
                } else {
                    DomainInputFeedback.None
                }
            }
            DomainValidationResult.InvalidNonAscii -> DomainInputFeedback.InvalidNonAscii
            DomainValidationResult.InvalidDomain,
            DomainValidationResult.InvalidWildcard -> DomainInputFeedback.None
        }
    }

    /**
     * Extracts and normalizes the host from various input formats, converting valid IDNs to
     * lowercase ASCII Punycode (`xn--...`) while rejecting non-ASCII lookalike symbols.
     */
    fun extractHost(input: String): String? {
        val rawHost = extractRawHost(input) ?: return null
        val (status, asciiCandidate) = toAsciiCandidate(rawHost)
        if (status != AsciiConversionStatus.OK || asciiCandidate.isNullOrEmpty() || asciiCandidate == "*") {
            return null
        }
        return asciiCandidate
    }

    // this is to create a custom domain entry where user want to add proxy without any
    // rules set, this is created for the new ui, should be made generic
    fun makeCustomDomain(uid: Int, domain: String): CustomDomain {
        return mkCustomDomain(domain, uid, "", DomainType.DOMAIN, Status.NONE.id)
    }

    fun buildCustomDomain(
        domain: String,
        uid: Int,
        ips: String = "",
        type: DomainType,
        status: Status,
        proxyId: String = "",
        proxyCC: String = ""
    ): CustomDomain {
        return mkCustomDomain(domain, uid, ips, type, status.id, proxyId, proxyCC)
    }

    private fun mkCustomDomain(
        domain: String,
        uid: Int,
        ips: String = "",
        type: DomainType,
        status: Int,
        proxyId: String = "",
        proxyCC: String = ""
    ): CustomDomain {
        val normalizedDomain = domain.trim().trimEnd('.').lowercase(Locale.ROOT)
        return CustomDomain(
            normalizedDomain,
            uid,
            ips,
            type.id,
            status,
            proxyId,
            proxyCC,
            Calendar.getInstance().timeInMillis,
            Constants.INIT_TIME_MS,
            CustomDomain.getCurrentVersion()
        )
    }

    suspend fun stats(): String {
        val sb = StringBuilder()
        sb.append("   Trie: ${trie.len()}\n")
        sb.append("   Trusted: ${trustedTrie.len()}\n")
        sb.append("   db: ${db.getCustomDomainCount()}\n")

        return sb.toString()
    }
}
