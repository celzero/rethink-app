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
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Reader
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared helper for the Universal Rules Import feature used by [CustomIpFragment],
 * [CustomDomainFragment], and [com.celzero.bravedns.ui.bottomsheet.RulesImportBottomSheet].
 *
 * Responsibilities:
 *  1. Stream and validate a plain-text rule list or `/etc/hosts` file with bounded memory.
 *  2. Deduplicate entries within the file and compute exact universal quota projections against
 *     [MAX_UNIVERSAL_RULES] (40,000 rules separately for Universal Domains and Universal IPs).
 *  3. Perform atomic chunked bulk upserts that overwrite existing rule statuses while preserving
 *     existing proxy/IP metadata and keeping Firestack's in-memory tries synchronized.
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

    /**
     * Upper bound on total physical lines scanned from a single file to prevent unbounded CPU spin
     * while comfortably accommodating comment-heavy `/etc/hosts` lists. Files exceeding this
     * ceiling are explicitly rejected rather than silently truncated.
     */
    const val MAX_SCAN_LINES = 1_000_000

    /** Hard character budget across all lines/chars read from a candidate import stream. */
    const val MAX_SCAN_CHARS = 64 * 1024 * 1024

    /** Upper bound on unique keys tracked in memory for exact count reporting on oversized files. */
    private const val MAX_SEEN_ENTRIES = 100_000

    private val uiImportLaunchGuard = AtomicBoolean(false)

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
    private val backgroundImportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _uiImportState = MutableStateFlow<UiImportState>(UiImportState.Idle)
    val uiImportState: StateFlow<UiImportState> = _uiImportState.asStateFlow()

    /** Thrown when importing the remaining rules would exceed the universal quota limit. */
    internal class QuotaExceededException(message: String) : IllegalStateException(message)

    /** Determines which universal rule table is being imported. */
    enum class ImportType { IP, DOMAIN }

    /** Observable state of a bottom-sheet-initiated import across configuration changes. */
    sealed interface UiImportState {
        data object Idle : UiImportState
        data class Running(val importType: ImportType) : UiImportState
        data class Succeeded(
            val importType: ImportType,
            val summary: ImportSummary,
            val parseInvalidCount: Int,
            val idnConvertedCount: Int = 0,
            val nonAsciiInvalidCount: Int = 0
        ) : UiImportState

        data class Failed(
            val importType: ImportType,
            val parsed: ParsedFile,
            val isQuotaExceeded: Boolean
        ) : UiImportState
    }

    /**
     * Result of streaming and validating a candidate file prior to user confirmation.
     *
     * @param fileName            Display name of the selected file.
     * @param valid               Deduplicated canonical rule strings retained (capped at [MAX_UNIVERSAL_RULES]).
     * @param invalidCount        Number of malformed/unsupported entries skipped during parsing.
     * @param totalUniqueValid    Total unique valid rules encountered in the file (may exceed
     *                            [MAX_UNIVERSAL_RULES], triggering strict rejection in [prepareImportPlan]).
     * @param inFileDuplicates    Number of duplicate valid rules collapsed within the file itself.
     * @param isBinary            True when a NUL byte (`\u0000`) was detected in the file stream.
     * @param isScanLimitExceeded True when the file exceeded the maximum supported line scan ceiling
     *                            before reaching EOF (explicitly rejected, never truncated).
     */
    data class ParsedFile(
        val fileName: String,
        val valid: List<String>,
        val invalidCount: Int,
        val totalUniqueValid: Int = valid.size,
        val inFileDuplicates: Int = 0,
        val isBinary: Boolean = false,
        val isScanLimitExceeded: Boolean = false,
        val idnConvertedCount: Int = 0,
        val nonAsciiInvalidCount: Int = 0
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
            get() = parsed.isScanLimitExceeded ||
                (projectedTotal > maxAllowed && (newCount > 0 || parsed.totalUniqueValid > maxAllowed))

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
    )

    /** Returns true if an import operation is currently executing. */
    val isImportInProgress: Boolean
        get() = uiImportLaunchGuard.get() || importMutex.isLocked

    /** Launches an import tied to [uiImportState] so UI recreation during import stays synchronized. */
    fun launchTrackedUiImport(
        plan: ImportPlan,
        importType: ImportType,
        ipStatus: IpRulesManager.IpRuleStatus,
        domainStatus: DomainRulesManager.Status,
        onCommitted: (ImportSummary) -> Unit
    ): Boolean {
        if (!uiImportLaunchGuard.compareAndSet(false, true)) return false
        _uiImportState.value = UiImportState.Running(importType)
        backgroundImportScope.launch {
            try {
                val summary = importRules(
                    entries = plan.parsed.valid,
                    importType = importType,
                    uid = UID_EVERYBODY,
                    ipStatus = ipStatus,
                    domainStatus = domainStatus,
                    inFileDuplicates = plan.parsed.inFileDuplicates,
                    maxAllowed = plan.maxAllowed
                )
                runCatching { onCommitted(summary) }
                _uiImportState.value = UiImportState.Succeeded(
                    importType = importType,
                    summary = summary,
                    parseInvalidCount = plan.parsed.invalidCount,
                    idnConvertedCount = plan.parsed.idnConvertedCount,
                    nonAsciiInvalidCount = plan.parsed.nonAsciiInvalidCount
                )
            } catch (e: QuotaExceededException) {
                Logger.w(LOG_TAG_UI, "RulesImportHelper: import rejected due to quota: ${e.message}")
                _uiImportState.value = UiImportState.Failed(
                    importType = importType,
                    parsed = plan.parsed,
                    isQuotaExceeded = true
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(LOG_TAG_UI, "RulesImportHelper: err importing universal rules", e)
                _uiImportState.value = UiImportState.Failed(
                    importType = importType,
                    parsed = plan.parsed,
                    isQuotaExceeded = false
                )
            } finally {
                uiImportLaunchGuard.set(false)
            }
        }
        return true
    }

    /** Clears terminal [UiImportState.Succeeded] / [UiImportState.Failed] state once handled by UI. */
    fun consumeTerminalUiImportState(importType: ImportType) {
        val state = _uiImportState.value
        val matches = when (state) {
            is UiImportState.Succeeded -> state.importType == importType
            is UiImportState.Failed -> state.importType == importType
            else -> false
        }
        if (matches) {
            _uiImportState.value = UiImportState.Idle
        }
    }

    /**
     * Streams the file at [uri] and parses it into a [ParsedFile].
     *
     * @return [ParsedFile] on readable stream (check [ParsedFile.isBinary] and
     *         [ParsedFile.isScanLimitExceeded]), or `null` if the stream could not be opened or
     *         threw an I/O exception.
     */
    suspend fun parseFile(
        context: Context,
        uri: Uri,
        importType: ImportType,
        maxScanLines: Int = MAX_SCAN_LINES,
        maxScanChars: Int = MAX_SCAN_CHARS
    ): ParsedFile? = withContext(Dispatchers.IO) {
        val fileName = resolveFileName(context, uri)

        val stream = try {
            context.contentResolver.openInputStream(uri)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withContext null
        } ?: return@withContext null

        val valid = ArrayList<String>()
        val seen = HashSet<String>()
        var totalUniqueValid = 0
        var inFileDuplicates = 0
        var invalidCount = 0
        var idnConvertedCount = 0
        var nonAsciiInvalidCount = 0
        var isFirstLine = true
        var isScanLimitExceeded = false

        fun recordValid(canonical: String): Boolean {
            if (seen.contains(canonical)) {
                inFileDuplicates++
                return false
            }
            totalUniqueValid++
            if (seen.size < MAX_SEEN_ENTRIES) {
                seen.add(canonical)
            }
            if (valid.size < MAX_UNIVERSAL_RULES) {
                valid.add(canonical)
            }
            return true
        }

        fun handleDomainCandidate(candidate: String) {
            when (val validation = DomainRulesManager.validateDomainOrWildcard(candidate)) {
                is DomainRulesManager.DomainValidationResult.Valid -> {
                    if (recordValid(validation.normalizedDomain) && validation.wasIdnConverted) {
                        idnConvertedCount++
                    }
                }
                DomainRulesManager.DomainValidationResult.InvalidNonAscii -> {
                    invalidCount++
                    nonAsciiInvalidCount++
                }
                DomainRulesManager.DomainValidationResult.InvalidDomain,
                DomainRulesManager.DomainValidationResult.InvalidWildcard -> {
                    invalidCount++
                }
            }
        }

        val parseCoroutineContext = currentCoroutineContext()
        try {
            val remainingChars = IntArray(1) { maxScanChars }
            val checkActive = { parseCoroutineContext.ensureActive() }
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                var linesScanned = 0
                while (true) {
                    parseCoroutineContext.ensureActive()
                    if (linesScanned >= maxScanLines) {
                        when (readBoundedLine(reader, remainingChars, checkActive)) {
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
                            is BoundedLine.ScanLimitExceeded,
                            is BoundedLine.Overlong,
                            is BoundedLine.Text -> {
                                isScanLimitExceeded = true
                                break
                            }
                        }
                    }

                    when (val lineResult = readBoundedLine(reader, remainingChars, checkActive)) {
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
                        is BoundedLine.ScanLimitExceeded -> {
                            isScanLimitExceeded = true
                            break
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
                                            val hostLower = candidate.trim().trimEnd('.').lowercase(Locale.ROOT)
                                            if (hostLower.isEmpty() || hostLower in IGNORED_HOSTS_ENTRIES) {
                                                continue
                                            }
                                            handleDomainCandidate(candidate)
                                        }
                                    } else {
                                        handleDomainCandidate(cleaned)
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
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withContext null
        }

        ParsedFile(
            fileName = fileName,
            valid = valid,
            invalidCount = invalidCount,
            totalUniqueValid = totalUniqueValid,
            inFileDuplicates = inFileDuplicates,
            isBinary = false,
            isScanLimitExceeded = isScanLimitExceeded,
            idnConvertedCount = idnConvertedCount,
            nonAsciiInvalidCount = nonAsciiInvalidCount
        )
    }

    /**
     * Computes the exact quota projection of [parsed] against existing rules for [uid].
     *
     * Because existing rules matching entries in the file are updated in place (and any legacy
     * duplicate case/prefix rows for that canonical key are collapsed), `projectedTotal` reflects
     * the exact post-import universal rule count.
     */
    suspend fun prepareImportPlan(
        parsed: ParsedFile,
        importType: ImportType,
        uid: Int = UID_EVERYBODY,
        maxAllowed: Int = MAX_UNIVERSAL_RULES
    ): ImportPlan = withContext(Dispatchers.IO) {
        val existingCount: Int
        var matchedInRetained = 0
        var newInRetained = 0
        var collapsedDuplicates = 0

        when (importType) {
            ImportType.IP -> {
                val activeRows = IpRulesManager.getRulesByUid(uid).filter { it.isActive }
                existingCount = activeRows.size
                val existingGroups = HashMap<String, MutableList<CustomIp>>(activeRows.size)
                for (row in activeRows) {
                    val key = formatCanonicalIpKey(canonicalizeStoredIp(row.ipAddress), row.port)
                    existingGroups.getOrPut(key) { ArrayList(1) }.add(row)
                }
                for (entry in parsed.valid) {
                    val canonical = validateAndNormalizeIp(entry) ?: entry
                    val group = existingGroups[canonical]
                    if (group != null) {
                        matchedInRetained++
                        collapsedDuplicates += (group.size - 1)
                    } else {
                        newInRetained++
                    }
                }
            }

            ImportType.DOMAIN -> {
                val domainRows = DomainRulesManager.getDomainsByUid(uid)
                existingCount = domainRows.size
                val existingGroups = HashMap<String, MutableList<CustomDomain>>(domainRows.size)
                for (row in domainRows) {
                    val key = row.domain.trim().trimEnd('.').lowercase(Locale.ROOT)
                    existingGroups.getOrPut(key) { ArrayList(1) }.add(row)
                }
                for (entry in parsed.valid) {
                    val canonical = entry.trim().trimEnd('.').lowercase(Locale.ROOT)
                    val group = existingGroups[canonical]
                    if (group != null) {
                        matchedInRetained++
                        collapsedDuplicates += (group.size - 1)
                    } else {
                        newInRetained++
                    }
                }
            }
        }

        // If totalUniqueValid <= maxAllowed, parsed.valid holds 100% of unique entries in the file,
        // so newCount and projectedTotal are exact. If totalUniqueValid > maxAllowed, |DB ∪ File|
        // is mathematically >= totalUniqueValid > maxAllowed.
        val overflowUnretained = (parsed.totalUniqueValid - parsed.valid.size).coerceAtLeast(0)
        val newCount = newInRetained + overflowUnretained
        val projectedTotal = maxOf(
            existingCount - collapsedDuplicates + newCount,
            parsed.totalUniqueValid
        )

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
     * [domainStatus], strictly rejecting the batch if adding rules would cause the universal count
     * to exceed [maxAllowed].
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
        var totalExistingActiveRows = 0
        val activeGroupsByKey = HashMap<String, MutableList<CustomIp>>(existingRows.size)
        val inactiveGroupsByKey = HashMap<String, MutableList<CustomIp>>()
        for (row in existingRows) {
            val key = formatCanonicalIpKey(canonicalizeStoredIp(row.ipAddress), row.port)
            if (row.isActive) {
                totalExistingActiveRows++
                activeGroupsByKey.getOrPut(key) { ArrayList(1) }.add(row)
            } else {
                inactiveGroupsByKey.getOrPut(key) { ArrayList(1) }.add(row)
            }
        }

        val seenInCall = HashSet<String>(entries.size)
        val legacyRowsToDelete = ArrayList<CustomIp>()
        val toUpsert = ArrayList<CustomIp>()
        var collapsedActiveDuplicates = 0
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

            val canonicalAddr = IpRulesManager.canonicalizeIpAddress(ip)
            val normalizedIp = IpRulesManager.normalizeIp(canonicalAddr).ifEmpty {
                IpRulesManager.splitHostPort(rawEntry).first.ifEmpty { rawEntry }
            }
            val key = formatCanonicalIpKey(normalizedIp, port)
            if (!seenInCall.add(key)) {
                extraDupes++
                continue
            }

            val activeGroup = activeGroupsByKey[key]
            if (activeGroup != null) {
                val primary = activeGroup.find { it.ipAddress == normalizedIp } ?: activeGroup.first()
                val mergedProtocol = primary.protocol.ifEmpty {
                    activeGroup.firstOrNull { it.protocol.isNotEmpty() }?.protocol.orEmpty()
                }
                val mergedProxyId = primary.proxyId.ifEmpty {
                    activeGroup.firstOrNull { it.proxyId.isNotEmpty() }?.proxyId.orEmpty()
                }
                val mergedProxyCC = primary.proxyCC.ifEmpty {
                    activeGroup.firstOrNull { it.proxyCC.isNotEmpty() }?.proxyCC.orEmpty()
                }
                collapsedActiveDuplicates += (activeGroup.size - 1)
                val supersededActive = activeGroup.filter {
                    it.ipAddress != normalizedIp || it.protocol != mergedProtocol
                }
                if (primary.status == targetStatus.id &&
                    supersededActive.isEmpty() &&
                    primary.protocol == mergedProtocol &&
                    primary.proxyId == mergedProxyId &&
                    primary.proxyCC == mergedProxyCC
                ) {
                    unchanged++
                } else {
                    legacyRowsToDelete.addAll(supersededActive)
                    toUpsert.add(
                        IpRulesManager.buildCustomIpRule(
                            uid = uid,
                            normalizedIp = normalizedIp,
                            port = port,
                            status = targetStatus,
                            protocol = mergedProtocol,
                            proxyId = mergedProxyId,
                            proxyCC = mergedProxyCC
                        )
                    )
                    updated++
                }
            } else {
                val inactiveGroup = inactiveGroupsByKey[key]
                val primaryInactive =
                    inactiveGroup?.find { it.ipAddress == normalizedIp } ?: inactiveGroup?.firstOrNull()
                val mergedProtocol = primaryInactive?.protocol.orEmpty().ifEmpty {
                    inactiveGroup?.firstOrNull { it.protocol.isNotEmpty() }?.protocol.orEmpty()
                }
                val mergedProxyId = primaryInactive?.proxyId.orEmpty().ifEmpty {
                    inactiveGroup?.firstOrNull { it.proxyId.isNotEmpty() }?.proxyId.orEmpty()
                }
                val mergedProxyCC = primaryInactive?.proxyCC.orEmpty().ifEmpty {
                    inactiveGroup?.firstOrNull { it.proxyCC.isNotEmpty() }?.proxyCC.orEmpty()
                }
                if (inactiveGroup != null) {
                    legacyRowsToDelete.addAll(
                        inactiveGroup.filter {
                            it.ipAddress != normalizedIp || it.protocol != mergedProtocol
                        }
                    )
                }
                toUpsert.add(
                    IpRulesManager.buildCustomIpRule(
                        uid = uid,
                        normalizedIp = normalizedIp,
                        port = port,
                        status = targetStatus,
                        protocol = mergedProtocol,
                        proxyId = mergedProxyId,
                        proxyCC = mergedProxyCC
                    )
                )
                added++
            }
        }

        val finalActiveCount = totalExistingActiveRows - collapsedActiveDuplicates + added
        if (uid == UID_EVERYBODY &&
            (added > 0 || seenInCall.size > maxAllowed) &&
            finalActiveCount > maxAllowed
        ) {
            throw QuotaExceededException(
                "Universal IP rule limit exceeded ($finalActiveCount > $maxAllowed)"
            )
        }

        if (toUpsert.isNotEmpty() || legacyRowsToDelete.isNotEmpty()) {
            IpRulesManager.bulkUpsertIpRules(toUpsert, legacyRowsToDelete)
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
        val totalExistingRows = existingRows.size
        val existingGroupsByLower = HashMap<String, MutableList<CustomDomain>>(existingRows.size)
        for (row in existingRows) {
            val key = row.domain.trim().trimEnd('.').lowercase(Locale.ROOT)
            existingGroupsByLower.getOrPut(key) { ArrayList(1) }.add(row)
        }

        val seenInCall = HashSet<String>(entries.size)
        val legacyCaseRowsToDelete = ArrayList<CustomDomain>()
        val toUpsert = ArrayList<CustomDomain>()
        var collapsedDuplicates = 0
        var added = 0
        var updated = 0
        var unchanged = 0
        var invalid = 0
        var extraDupes = inFileDuplicates

        for (rawEntry in entries) {
            val validation = DomainRulesManager.validateDomainOrWildcard(rawEntry)
            if (validation !is DomainRulesManager.DomainValidationResult.Valid) {
                invalid++
                continue
            }
            val normalized = validation.normalizedDomain

            if (!seenInCall.add(normalized)) {
                extraDupes++
                continue
            }

            val type = if (normalized.startsWith("*.")) {
                DomainRulesManager.DomainType.WILDCARD
            } else {
                DomainRulesManager.DomainType.DOMAIN
            }

            val group = existingGroupsByLower[normalized]
            if (group != null) {
                val primary = group.find { it.domain == normalized } ?: group.first()
                val mergedIps = primary.ips.ifEmpty {
                    group.firstOrNull { it.ips.isNotEmpty() }?.ips.orEmpty()
                }
                val mergedProxyId = primary.proxyId.ifEmpty {
                    group.firstOrNull { it.proxyId.isNotEmpty() }?.proxyId.orEmpty()
                }
                val mergedProxyCC = primary.proxyCC.ifEmpty {
                    group.firstOrNull { it.proxyCC.isNotEmpty() }?.proxyCC.orEmpty()
                }
                collapsedDuplicates += (group.size - 1)
                val legacyRows = group.filter { it.domain != normalized }
                if (primary.status == targetStatus.id &&
                    primary.type == type.id &&
                    legacyRows.isEmpty()
                ) {
                    unchanged++
                } else {
                    legacyCaseRowsToDelete.addAll(legacyRows)
                    toUpsert.add(
                        DomainRulesManager.buildCustomDomain(
                            domain = normalized,
                            uid = uid,
                            ips = mergedIps,
                            type = type,
                            status = targetStatus,
                            proxyId = mergedProxyId,
                            proxyCC = mergedProxyCC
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

        val finalCount = totalExistingRows - collapsedDuplicates + added
        if (uid == UID_EVERYBODY &&
            (added > 0 || seenInCall.size > maxAllowed) &&
            finalCount > maxAllowed
        ) {
            throw QuotaExceededException(
                "Universal domain rule limit exceeded ($finalCount > $maxAllowed)"
            )
        }

        if (toUpsert.isNotEmpty() || legacyCaseRowsToDelete.isNotEmpty()) {
            DomainRulesManager.bulkUpsertDomains(toUpsert, legacyCaseRowsToDelete)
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
        data object ScanLimitExceeded : BoundedLine
        data class Text(val value: String) : BoundedLine
    }

    /**
     * Reads a single line with constant `O(MAX_LINE_LENGTH)` memory ceiling while rejecting
     * binary streams containing `\u0000` NUL bytes and enforcing total char scan budget.
     */
    private fun readBoundedLine(
        reader: Reader,
        remainingChars: IntArray,
        checkActive: () -> Unit
    ): BoundedLine {
        val sb = StringBuilder()
        var overlong = false
        var charsInLine = 0
        while (true) {
            if ((charsInLine and 0xFFF) == 0) {
                checkActive()
            }
            val ch = reader.read()
            if (ch == -1) {
                return when {
                    overlong -> BoundedLine.Overlong
                    sb.isEmpty() -> BoundedLine.Eof
                    else -> BoundedLine.Text(sb.toString())
                }
            }
            charsInLine++
            if (--remainingChars[0] < 0) {
                return BoundedLine.ScanLimitExceeded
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
                if (next == '\n'.code) {
                    if (--remainingChars[0] < 0) {
                        return BoundedLine.ScanLimitExceeded
                    }
                } else if (next != -1) {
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

        val canonicalIp = IpRulesManager.canonicalizeIpAddress(ip)
        val normalizedIp = IpRulesManager.normalizeIp(canonicalIp).ifEmpty {
            IpRulesManager.splitHostPort(cleanedLine).first.ifEmpty { cleanedLine }
        }
        if (normalizedIp.isEmpty()) return null
        return formatCanonicalIpKey(normalizedIp, port)
    }

    private fun canonicalizeStoredIp(rawIp: String): String {
        if (rawIp.isEmpty()) return ""
        val (ip, _) = IpRulesManager.getIpNetPort(rawIp)
        if (ip == null || !IpRulesManager.isCidrEnforceable(ip)) return rawIp
        val canonicalIp = IpRulesManager.canonicalizeIpAddress(ip)
        return IpRulesManager.normalizeIp(canonicalIp).ifEmpty { rawIp }
    }

    private fun formatCanonicalIpKey(normalizedIp: String, port: Int): String {
        return if (port == 0) {
            normalizedIp
        } else {
            IpRulesManager.joinIpNetPort(normalizedIp, port)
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
