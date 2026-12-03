/*
 * Copyright 2024 RethinkDNS and its authors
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
package com.celzero.bravedns.ui.fragment

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.celzero.bravedns.database.CustomDomain
import com.celzero.bravedns.database.CustomIp
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.util.Constants.Companion.UID_EVERYBODY
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Reader
import java.util.Locale

/**
 * Shared helper for the DEBUG-only Universal Rules Import feature used by
 * [CustomIpFragment], [CustomDomainFragment], and [com.celzero.bravedns.ui.bottomsheet.RulesImportBottomSheet].
 *
 * Responsibilities:
 *  1. Stream and validate a plain-text rule list or `/etc/hosts` file with bounded memory.
 *  2. Deduplicate entries within the file and compute exact universal quota projections against
 *     [MAX_UNIVERSAL_RULES] (40,000 rules separately for Universal Domains and Universal IPs).
 *  3. Perform atomic-style chunked bulk upserts that overwrite existing rule statuses while
 *     preserving existing proxy/IP metadata and keeping Firestack's in-memory tries synchronized.
 */
object RulesImportHelper {

    /** Maximum universal rules permitted separately in CustomDomain and CustomIp for UID_EVERYBODY. */
    const val MAX_UNIVERSAL_RULES = 40_000

    /**
     * Maximum length (in chars) of a single line read from the import file. Genuine IP /
     * domain / hosts lines are far shorter than this; longer lines are drained in O(1) memory
     * and counted as invalid.
     */
    private const val MAX_LINE_LENGTH = 4_096

    /** Upper bound on total lines scanned from a single file to prevent unbounded CPU spin. */
    private const val MAX_SCAN_LINES = 250_000

    /** Upper bound on unique keys tracked in memory for exact count reporting on oversized files. */
    private const val MAX_SEEN_ENTRIES = 100_000

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val INLINE_URL_COMMENT_REGEX = Regex("\\s+#.*$")

    /**
     * Standard loopback, broadcast, and sinkhole hostnames commonly present at the top of
     * `/etc/hosts` files (e.g. StevenBlack, AdAway, OS hosts). Ignored silently on multi-token
     * hosts lines so valid blocklists do not report false-positive invalid counts.
     */
    private val IGNORED_HOSTS_ENTRIES = setOf(
        "localhost",
        "localhost.localdomain",
        "local",
        "broadcasthost",
        "ip6-localhost",
        "ip6-loopback",
        "ip6-localnet",
        "ip6-mcastprefix",
        "ip6-allnodes",
        "ip6-allrouters",
        "ip6-allhosts",
        "0.0.0.0"
    )

    private val importMutex = Mutex()

    /** Determines which universal rule table is being imported. */
    enum class ImportType { IP, DOMAIN }

    /**
     * Result of streaming and validating a candidate file prior to user confirmation.
     *
     * @param fileName         Display name of the selected file.
     * @param valid            Deduplicated canonical rule strings retained (capped at [MAX_UNIVERSAL_RULES]).
     * @param invalidCount     Number of malformed/unsupported entries skipped during parsing.
     * @param totalUniqueValid Total unique valid rules encountered in the file (may exceed [MAX_UNIVERSAL_RULES],
     *                         triggering strict rejection in [prepareImportPlan]).
     * @param inFileDuplicates Number of duplicate valid rules collapsed within the file itself.
     * @param isBinary         True when a NUL byte (`\u0000`) was detected in the file stream.
     */
    data class ParsedFile(
        val fileName: String,
        val valid: List<String>,
        val invalidCount: Int,
        val totalUniqueValid: Int = valid.size,
        val inFileDuplicates: Int = 0,
        val isBinary: Boolean = false
    )

    /**
     * Pre-flight quota and overwrite projection against existing database rules for [UID_EVERYBODY].
     */
    data class ImportPlan(
        val parsed: ParsedFile,
        val existingCount: Int,
        val newCount: Int,
        val existingMatchCount: Int,
        val projectedTotal: Int,
        val maxAllowed: Int = MAX_UNIVERSAL_RULES
    ) {
        val exceedsLimit: Boolean
            get() = projectedTotal > maxAllowed

        val overflowCount: Int
            get() = (projectedTotal - maxAllowed).coerceAtLeast(0)
    }

    /**
     * Summary returned after bulk database and Firestack trie updates complete.
     *
     * @param added            New rules inserted into the database.
     * @param updated          Existing rules whose status was overwritten to match the selected action.
     * @param unchanged        Existing rules that already matched the selected action (skipped write).
     * @param invalid          Entries rejected defensively during insertion.
     * @param inFileDuplicates Duplicate rules collapsed within the uploaded file.
     */
    data class ImportSummary(
        val added: Int,
        val updated: Int,
        val unchanged: Int,
        val invalid: Int,
        val inFileDuplicates: Int = 0
    ) {
        val totalApplied: Int
            get() = added + updated
    }

    /** Returns true if an import operation is currently executing. */
    val isImportInProgress: Boolean
        get() = importMutex.isLocked

    /**
     * Streams the file at [uri] and parses it into a [ParsedFile].
     *
     * @return [ParsedFile] on readable stream (check [ParsedFile.isBinary] for binary files),
     *         or `null` if the stream could not be opened or threw an I/O exception.
     */
    suspend fun parseFile(
        context: Context,
        uri: Uri,
        importType: ImportType
    ): ParsedFile? = withContext(Dispatchers.IO) {
        val fileName = resolveFileName(context, uri)

        val stream = try {
            context.contentResolver.openInputStream(uri)
        } catch (_: Exception) {
            return@withContext null
        } ?: return@withContext null

        val valid = ArrayList<String>()
        val seen = HashSet<String>()
        var totalUniqueValid = 0
        var inFileDuplicates = 0
        var invalidCount = 0
        var isFirstLine = true

        fun recordValid(canonical: String) {
            if (seen.contains(canonical)) {
                inFileDuplicates++
                return
            }
            totalUniqueValid++
            if (seen.size < MAX_SEEN_ENTRIES) {
                seen.add(canonical)
            }
            if (valid.size < MAX_UNIVERSAL_RULES) {
                valid.add(canonical)
            }
        }

        try {
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                var linesScanned = 0
                while (linesScanned < MAX_SCAN_LINES) {
                    when (val lineResult = readBoundedLine(reader)) {
                        is BoundedLine.Eof -> break
                        is BoundedLine.Binary -> {
                            return@withContext ParsedFile(
                                fileName = fileName,
                                valid = emptyList(),
                                invalidCount = 0,
                                totalUniqueValid = 0,
                                inFileDuplicates = 0,
                                isBinary = true
                            )
                        }
                        is BoundedLine.Overlong -> {
                            linesScanned++
                            isFirstLine = false
                            invalidCount++
                        }
                        is BoundedLine.Text -> {
                            linesScanned++
                            val rawText = if (isFirstLine) {
                                isFirstLine = false
                                lineResult.value.removePrefix("\uFEFF")
                            } else {
                                lineResult.value
                            }

                            when (importType) {
                                ImportType.IP -> {
                                    val cleaned = stripIpComments(rawText)
                                    if (cleaned.isEmpty()) continue
                                    val canonical = validateAndNormalizeIp(cleaned)
                                    if (canonical != null) {
                                        recordValid(canonical)
                                    } else {
                                        invalidCount++
                                    }
                                }

                                ImportType.DOMAIN -> {
                                    val cleaned = stripDomainComments(rawText)
                                    if (cleaned.isEmpty()) continue

                                    val tokens = cleaned.split(WHITESPACE_REGEX)
                                    if (tokens.size >= 2 && DomainRulesManager.isIpLiteral(tokens[0])) {
                                        // Standard /etc/hosts line: <ip> <host1> [host2 ...]
                                        for (idx in 1 until tokens.size) {
                                            val candidate = tokens[idx]
                                            val lower = candidate.trim().trimEnd('.').lowercase(Locale.ROOT)
                                            if (lower.isEmpty() || lower in IGNORED_HOSTS_ENTRIES) {
                                                continue
                                            }
                                            val host = DomainRulesManager.extractHost(candidate)
                                            if (host != null && isAcceptableDomain(host)) {
                                                recordValid(host)
                                            } else {
                                                invalidCount++
                                            }
                                        }
                                    } else {
                                        val host = DomainRulesManager.extractHost(cleaned)
                                        if (host != null && isAcceptableDomain(host)) {
                                            recordValid(host)
                                        } else {
                                            invalidCount++
                                        }
                                    }
                                }
                            }

                            if (totalUniqueValid >= MAX_SEEN_ENTRIES) {
                                break
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            return@withContext null
        }

        ParsedFile(
            fileName = fileName,
            valid = valid,
            invalidCount = invalidCount,
            totalUniqueValid = totalUniqueValid,
            inFileDuplicates = inFileDuplicates,
            isBinary = false
        )
    }

    /**
     * Computes the exact quota projection of [parsed] against existing rules for [uid].
     *
     * Because existing rules matching entries in the file are updated in place rather than
     * duplicated, `projectedTotal` equals `existingCount + newCount` (and is guaranteed to exceed
     * [maxAllowed] whenever `parsed.totalUniqueValid > maxAllowed` since `|DB ∪ File| >= |File|`).
     */
    suspend fun prepareImportPlan(
        parsed: ParsedFile,
        importType: ImportType,
        uid: Int = UID_EVERYBODY,
        maxAllowed: Int = MAX_UNIVERSAL_RULES
    ): ImportPlan = withContext(Dispatchers.IO) {
        val existingKeys: Set<String> = when (importType) {
            ImportType.IP -> {
                IpRulesManager.getRulesByUid(uid)
                    .asSequence()
                    .filter { it.isActive }
                    .mapTo(HashSet()) { formatCanonicalIpKey(it.ipAddress, it.port) }
            }
            ImportType.DOMAIN -> {
                DomainRulesManager.getDomainsByUid(uid)
                    .mapTo(HashSet()) { it.domain.trim().trimEnd('.').lowercase(Locale.ROOT) }
            }
        }

        val existingCount = existingKeys.size
        var matchedInRetained = 0
        var newInRetained = 0

        for (entry in parsed.valid) {
            val canonical = when (importType) {
                ImportType.IP -> validateAndNormalizeIp(entry) ?: entry
                ImportType.DOMAIN -> entry.trim().trimEnd('.').lowercase(Locale.ROOT)
            }
            if (canonical in existingKeys) {
                matchedInRetained++
            } else {
                newInRetained++
            }
        }

        // If totalUniqueValid <= maxAllowed, parsed.valid holds 100% of unique entries in the file,
        // so newCount and projectedTotal are exact. If totalUniqueValid > maxAllowed, |DB ∪ File|
        // is mathematically >= totalUniqueValid > maxAllowed.
        val overflowUnretained = (parsed.totalUniqueValid - parsed.valid.size).coerceAtLeast(0)
        val newCount = newInRetained + overflowUnretained
        val projectedTotal = maxOf(existingCount + newCount, parsed.totalUniqueValid)

        ImportPlan(
            parsed = parsed,
            existingCount = existingCount,
            newCount = newCount,
            existingMatchCount = matchedInRetained,
            projectedTotal = projectedTotal,
            maxAllowed = maxAllowed
        )
    }

    /**
     * Bulk-inserts new rules and overwrites existing rules' statuses to match [ipStatus] /
     * [domainStatus], strictly rejecting the batch if the projected universal count exceeds
     * [maxAllowed].
     *
     * Runs inside `NonCancellable` under [importMutex] so dismissing the UI mid-import cannot
     * leave SQLite and Firestack's in-memory tries out of sync.
     */
    suspend fun importRules(
        entries: List<String>,
        importType: ImportType,
        uid: Int = UID_EVERYBODY,
        ipStatus: IpRulesManager.IpRuleStatus = IpRulesManager.IpRuleStatus.BLOCK,
        domainStatus: DomainRulesManager.Status = DomainRulesManager.Status.BLOCK,
        inFileDuplicates: Int = 0,
        maxAllowed: Int = MAX_UNIVERSAL_RULES
    ): ImportSummary = importMutex.withLock {
        withContext(Dispatchers.IO + NonCancellable) {
            if (entries.isEmpty()) {
                return@withContext ImportSummary(0, 0, 0, 0, inFileDuplicates)
            }

            when (importType) {
                ImportType.IP -> importIpEntries(
                    entries = entries,
                    uid = uid,
                    targetStatus = ipStatus,
                    inFileDuplicates = inFileDuplicates,
                    maxAllowed = maxAllowed
                )
                ImportType.DOMAIN -> importDomainEntries(
                    entries = entries,
                    uid = uid,
                    targetStatus = domainStatus,
                    inFileDuplicates = inFileDuplicates,
                    maxAllowed = maxAllowed
                )
            }
        }
    }

    private suspend fun importIpEntries(
        entries: List<String>,
        uid: Int,
        targetStatus: IpRulesManager.IpRuleStatus,
        inFileDuplicates: Int,
        maxAllowed: Int
    ): ImportSummary {
        val existingRows = IpRulesManager.getRulesByUid(uid)
        val activeByKey = HashMap<String, CustomIp>(existingRows.size)
        val inactiveByKey = HashMap<String, CustomIp>()
        for (row in existingRows) {
            val key = formatCanonicalIpKey(row.ipAddress, row.port)
            if (row.isActive) {
                activeByKey[key] = row
            } else {
                inactiveByKey[key] = row
            }
        }

        val seenInCall = HashSet<String>(entries.size)
        val toUpsert = ArrayList<CustomIp>()
        var added = 0
        var updated = 0
        var unchanged = 0
        var invalid = 0
        var extraDupes = inFileDuplicates

        for (rawEntry in entries) {
            val (ip, port) = IpRulesManager.getIpNetPort(rawEntry)
            if (ip == null ||
                !IpRulesManager.isValidExplicitPort(rawEntry, port) ||
                !IpRulesManager.isCidrEnforceable(ip)
            ) {
                invalid++
                continue
            }

            val normalizedIp = IpRulesManager.normalizeIp(ip).ifEmpty {
                IpRulesManager.splitHostPort(rawEntry).first.ifEmpty { rawEntry }
            }
            val key = formatCanonicalIpKey(normalizedIp, port)
            if (!seenInCall.add(key)) {
                extraDupes++
                continue
            }

            val existingActive = activeByKey[key]
            if (existingActive != null) {
                if (existingActive.status == targetStatus.id) {
                    unchanged++
                } else {
                    toUpsert.add(
                        IpRulesManager.buildCustomIpRule(
                            uid = uid,
                            normalizedIp = normalizedIp,
                            port = port,
                            status = targetStatus,
                            protocol = existingActive.protocol,
                            proxyId = existingActive.proxyId,
                            proxyCC = existingActive.proxyCC
                        )
                    )
                    updated++
                }
            } else {
                val existingInactive = inactiveByKey[key]
                toUpsert.add(
                    IpRulesManager.buildCustomIpRule(
                        uid = uid,
                        normalizedIp = normalizedIp,
                        port = port,
                        status = targetStatus,
                        protocol = existingInactive?.protocol.orEmpty(),
                        proxyId = existingInactive?.proxyId.orEmpty(),
                        proxyCC = existingInactive?.proxyCC.orEmpty()
                    )
                )
                added++
            }
        }

        if (uid == UID_EVERYBODY && activeByKey.size + added > maxAllowed) {
            throw IllegalStateException(
                "Universal IP rule limit exceeded (${activeByKey.size + added} > $maxAllowed)"
            )
        }

        if (toUpsert.isNotEmpty()) {
            IpRulesManager.bulkUpsertIpRules(toUpsert)
        }

        return ImportSummary(
            added = added,
            updated = updated,
            unchanged = unchanged,
            invalid = invalid,
            inFileDuplicates = extraDupes
        )
    }

    private suspend fun importDomainEntries(
        entries: List<String>,
        uid: Int,
        targetStatus: DomainRulesManager.Status,
        inFileDuplicates: Int,
        maxAllowed: Int
    ): ImportSummary {
        val existingRows = DomainRulesManager.getDomainsByUid(uid)
        val existingByLower = HashMap<String, CustomDomain>(existingRows.size)
        for (row in existingRows) {
            val key = row.domain.trim().trimEnd('.').lowercase(Locale.ROOT)
            existingByLower[key] = row
        }

        val seenInCall = HashSet<String>(entries.size)
        val legacyCaseRowsToDelete = ArrayList<CustomDomain>()
        val toUpsert = ArrayList<CustomDomain>()
        var added = 0
        var updated = 0
        var unchanged = 0
        var invalid = 0
        var extraDupes = inFileDuplicates

        for (rawEntry in entries) {
            val normalized = DomainRulesManager.extractHost(rawEntry)
            if (normalized == null || !isAcceptableDomain(normalized)) {
                invalid++
                continue
            }

            if (!seenInCall.add(normalized)) {
                extraDupes++
                continue
            }

            val type = if (normalized.startsWith("*.")) {
                DomainRulesManager.DomainType.WILDCARD
            } else {
                DomainRulesManager.DomainType.DOMAIN
            }

            val existing = existingByLower[normalized]
            if (existing != null) {
                val hasLegacyCase = existing.domain != normalized
                if (existing.status == targetStatus.id && existing.type == type.id && !hasLegacyCase) {
                    unchanged++
                } else {
                    if (hasLegacyCase) {
                        legacyCaseRowsToDelete.add(existing)
                    }
                    toUpsert.add(
                        DomainRulesManager.buildCustomDomain(
                            domain = normalized,
                            uid = uid,
                            ips = existing.ips,
                            type = type,
                            status = targetStatus,
                            proxyId = existing.proxyId,
                            proxyCC = existing.proxyCC
                        )
                    )
                    updated++
                }
            } else {
                toUpsert.add(
                    DomainRulesManager.buildCustomDomain(
                        domain = normalized,
                        uid = uid,
                        ips = "",
                        type = type,
                        status = targetStatus,
                        proxyId = "",
                        proxyCC = ""
                    )
                )
                added++
            }
        }

        if (uid == UID_EVERYBODY && existingByLower.size + added > maxAllowed) {
            throw IllegalStateException(
                "Universal domain rule limit exceeded (${existingByLower.size + added} > $maxAllowed)"
            )
        }

        if (legacyCaseRowsToDelete.isNotEmpty()) {
            DomainRulesManager.deleteRules(legacyCaseRowsToDelete)
        }
        if (toUpsert.isNotEmpty()) {
            DomainRulesManager.bulkUpsertDomains(toUpsert)
        }

        return ImportSummary(
            added = added,
            updated = updated,
            unchanged = unchanged,
            invalid = invalid,
            inFileDuplicates = extraDupes
        )
    }

    private sealed interface BoundedLine {
        data object Eof : BoundedLine
        data object Binary : BoundedLine
        data object Overlong : BoundedLine
        data class Text(val value: String) : BoundedLine
    }

    /**
     * Reads a single line with constant `O(MAX_LINE_LENGTH)` memory ceiling while rejecting
     * binary streams containing `\u0000` NUL bytes immediately.
     */
    private fun readBoundedLine(reader: Reader): BoundedLine {
        val sb = StringBuilder()
        var overlong = false
        while (true) {
            val ch = reader.read()
            if (ch == -1) {
                return when {
                    overlong -> BoundedLine.Overlong
                    sb.isEmpty() -> BoundedLine.Eof
                    else -> BoundedLine.Text(sb.toString())
                }
            }
            if (ch == 0) {
                return BoundedLine.Binary
            }
            if (ch == '\n'.code) {
                return if (overlong) BoundedLine.Overlong else BoundedLine.Text(sb.toString())
            }
            if (ch == '\r'.code) {
                reader.mark(1)
                val next = reader.read()
                if (next == 0) {
                    return BoundedLine.Binary
                }
                if (next != -1 && next != '\n'.code) {
                    reader.reset()
                }
                return if (overlong) BoundedLine.Overlong else BoundedLine.Text(sb.toString())
            }
            if (!overlong) {
                if (sb.length < MAX_LINE_LENGTH) {
                    sb.append(ch.toChar())
                } else {
                    overlong = true
                    sb.clear()
                }
            }
        }
    }

    private fun stripIpComments(rawLine: String): String {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) {
            return ""
        }
        return trimmed
            .substringBefore('#')
            .substringBefore(';')
            .trim()
    }

    private fun stripDomainComments(rawLine: String): String {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
            return ""
        }
        val withoutInlineComment = if (trimmed.contains("://")) {
            trimmed.replace(INLINE_URL_COMMENT_REGEX, "")
        } else {
            trimmed.substringBefore('#')
        }
        return withoutInlineComment.trim()
    }

    private fun validateAndNormalizeIp(cleanedLine: String): String? {
        val (ip, port) = IpRulesManager.getIpNetPort(cleanedLine)
        if (ip == null) return null
        if (!IpRulesManager.isValidExplicitPort(cleanedLine, port)) return null
        if (!IpRulesManager.isCidrEnforceable(ip)) return null

        val normalizedIp = IpRulesManager.normalizeIp(ip).ifEmpty {
            IpRulesManager.splitHostPort(cleanedLine).first.ifEmpty { cleanedLine }
        }
        if (normalizedIp.isEmpty()) return null
        return formatCanonicalIpKey(normalizedIp, port)
    }

    private fun formatCanonicalIpKey(normalizedIp: String, port: Int): String {
        return if (port == 0) {
            normalizedIp
        } else {
            IpRulesManager.joinIpNetPort(normalizedIp, port)
        }
    }

    private fun isAcceptableDomain(host: String): Boolean {
        return if (host.startsWith("*.")) {
            DomainRulesManager.isWildCardEntry(host)
        } else {
            DomainRulesManager.isValidDomain(host)
        }
    }

    private fun resolveFileName(context: Context, uri: Uri): String {
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIndex >= 0) cursor.getString(nameIndex) else null
            } ?: uri.lastPathSegment ?: "unknown"
        } catch (_: Exception) {
            uri.lastPathSegment ?: "unknown"
        }
    }
}
