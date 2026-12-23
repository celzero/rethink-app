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

/**
 * Best-effort parser for crash/tombstone text captured on-device.
 *
 * Supports three trace dialects:
 *  1. Go runtime panics (plain dump):
 * ```
 *     panic: runtime error: index out of range
 *
 *     goroutine 1 [running]:
 *     main.foo(...)
 *         /app/foo.go:42 +0x123
 * ```
 *  2. Firestack crash dumps (Console.log envelope or setCrashOutput file):
 * ```
 *     tun: debugging... not a crash [0] runtime error: ... [gobind@v...]
 *      (#0)goroutine 1360 [running]:
 *     ...
 *     created by github.com/celzero/firestack/intra.Crash in goroutine 328
 *     	github.com/celzero/firestack@v.../intra/tun2socks.go:412 +0x50
 * ```
 *  3. Java/Kotlin stack traces (kotlin_ files):
 * ```
 *     java.lang.NullPointerException: something went wrong
 *     	at com.example.Foo.bar(Foo.kt:123)
 * ```
 *
 * Go dumps are huge (every live goroutine). Only the panicking goroutine's frames are
 * extracted; later goroutine blocks and the firestack logging wrappers that prefix them
 * are dropped. Leading firestack level chars (`F `, `E `, ...) are stripped so
 * level-prefixed log lines (old golog_ files) parse too.
 *
 * Parsing is intentionally forgiving: a malformed frame never fails the whole parse.
 * Anything that cannot be represented as a [StackTraceElement] (Caused by / Suppressed /
 * `... N more` lines, goroutine headers, timestamps, token lines, blank lines, corrupt
 * frames) is simply left out of [ParsedException.frames] and remains available in
 * [ParsedException.raw] so callers can ship it via Crashlytics `log()`.
 *
 * This object must stay free of Android dependencies so it is unit-testable on the JVM.
 */
object ExceptionParser {

    enum class TraceType { GO, JAVA, UNKNOWN }

    /**
     * Separator used by the firestack crash envelope: `<title> <===> <goroutine dump>`.
     * Shared with CrashReporter, which splits the same content before parsing.
     */
    const val GO_CRASH_SPLITTER = "<===>"

    /** One stack frame; [function] is the fully-qualified `pkg.Class.method` / Go func name. */
    data class ParsedFrame(val function: String, val file: String?, val line: Int)

    data class ParsedException(
        /**
         * Crash headline: firestack envelope title line, the text after `panic:`, or the
         * fallback title (text before the first goroutine header).
         */
        val message: String,
        /** Real frames of the panicking goroutine (logging wrappers skipped). */
        val frames: List<ParsedFrame>,
        /** Complete, unmodified file content; never truncated. */
        val raw: String,
        val type: TraceType,
        /**
         * Source location of the goroutine creator (the line after `created by`), e.g.
         * `celzero/firestack@v.../intra/tun2socks.go:412`, or null.
         */
        val createdBy: String? = null,
    ) {
        /**
         * Builds a synthetic [Throwable] whose [Throwable.stackTrace] is the parsed frames
         * (not the reporting call-site). [context] (e.g. `[GoCrash] gocrash_123.txt`) is
         * prepended to the message so Crashlytics issue grouping can tell files apart.
         *
         * Crashlytics derives the issue title from the top frame and the subtitle from
         * "class: message". For Go traces with a [ParsedException.createdBy], a synthetic
         * top frame carries the crash headline (issue title) and the message becomes the
         * created-by location (subtitle).
         */
        fun toThrowable(context: String? = null): Throwable =
            if (type == TraceType.GO) {
                GoCrashException(this, context)
            } else {
                JvmCrashException(this, context)
            }
    }

    // Go: function line, e.g. `main.foo(0xc000123)`, `f()`, or `main.(*T).method(...)`;
    // must end in (...). Greedy match keeps receiver parens inside the function name.
    private val GO_FUNC_LINE = Regex("""^(\S.*)\(.*\)\s*$""")
    // Go: indented source line following the function line, e.g. `/app/foo.go:42 +0x123`.
    private val GO_FILE_LINE = Regex("""^\s+(\S+\.(?:go|s)):(\d+)(?:\s.*)?$""")
    // Go: goroutine header, e.g. `goroutine 520 [running]:` or the newer runtime format
    // `goroutine 298 gp=0x... m=27 mp=0x... [running]:`.
    private val GO_GOROUTINE_LINE = Regex("""^goroutine\s+\d+.*\[[^\]]*]:\s*$""")
    // Go: goroutine header anywhere in the text (the firestack dump may omit the newline
    // after the crash headline: `...(#0)goroutine 1360 [running]:`).
    private val GO_GOROUTINE_ANYWHERE = Regex("""goroutine\s+\d+.*?\[""")
    // Go: `runtime stack:` header printed before goroutine stacks on fatal/signal crashes.
    private val GO_RUNTIME_STACK_LINE = Regex("""^runtime stack:\s*$""")
    private val GO_RUNTIME_STACK_ANYWHERE =
        Regex("""(?m)^(?:[YVDIWEFU][ \t])?[ \t]*runtime stack:[ \t]*$""")
    // Go: `created by <pkg>.<func> in goroutine <n>`; only the following location is kept.
    private val GO_CREATED_BY_LINE = Regex("""^created by\s+(\S.*)$""")
    // Go: trailing ` (#0)` crash-index marker on a firestack headline line.
    private val GO_TRAILING_CRASH_INDEX = Regex("""\s*\(#\d+\)\s*$""")
    // Go: source location attached to a `created by` line, e.g. `tun2socks.go:412 +0x50`.
    private val GO_CREATED_BY_FILE_LINE = Regex("""^\s*(\S+\.(?:go|s)):(\d+)(?:\s.*)?$""")
    // Go: leading firestack log-level char written by the go logger (`F `, `F\t`, ...).
    private val GO_LEVEL_PREFIX = Regex("""^[YVVDIWEFU][ \t]""")
    // Go: bare signal line (`SIGSEGV: segmentation violation`) and bracketed signal line
    // (`[signal SIGSEGV: segmentation violation code=0x1 addr=0x0 pc=0x...]`).
    private val GO_SIGNAL_LINE = Regex("""^(SIG[A-Z0-9]+):\s*(.*)$""")
    private val GO_BRACKETED_SIGNAL_LINE = Regex("""^\[signal\s+(SIG[A-Z0-9]+(?::[^\]]*)?)]\s*$""")
    private val GO_SIGNAL_ATTRS = Regex("""\s+(?:code|addr|pc|m|sigcode)=[^\s\]]+""")
    // Non-headline metadata, register dump, and stray source-location lines in a Go crash head.
    private val GO_METADATA_LINE = Regex("""^(?:Token|Build):\s*.*$""")
    private val GO_PC_SUMMARY_LINE = Regex("""^PC=0x[0-9a-fA-F]+\b.*$""")
    private val GO_REGISTER_LINE =
        Regex("""^(?:r\d+|x\d+|lr|sp|pc|cpsr|fault|r[a-z]{2}|rip|rflags|cs|fs|gs)\s+0x[0-9a-fA-F]+$""")
    private val GO_STRAY_FILE_LINE =
        Regex("""^\S+\.(?:go|s):\d+(?:\s+\+0x[0-9a-fA-F]+)?(?:\s+fp=0x[0-9a-fA-F]+.*)?$""")
    // Leading timestamp prefixes (EnhancedBugReport TIME_FORMAT_3 `dd MMMM yyyy, HH:mm:ss`,
    // ISO-8601, or short slash dates); handles both standalone timestamp lines and inline prefixes.
    private val LEADING_TIMESTAMP = Regex(
        """^(?:""" +
            """\d{1,2}\s+\p{L}+\s+\d{4},\s+\d{1,2}:\d{2}:\d{2}(?:\.\d+)?""" +
            """|\d{4}-\d{2}-\d{2}[T\s]\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:?\d{2})?""" +
            """|\d{1,2}/\d{1,2}/\d{2,4}\s+\d{1,2}:\d{2}(?::\d{2})?(?:\s*[AP]M)?""" +
            """)(?:\s*:)?\s*""",
    )
    // Volatile tokens in Go crash headlines that would fragment identical Crashlytics issues.
    private val HEX_ADDRESS = Regex("""\b0x[0-9a-fA-F]+\b""")
    private val FIRESTACK_CONN_ID = Regex("""(?<![0-9a-fA-F])[0-9a-f]{16}(?![0-9a-fA-F])""")
    private val ALG_DOMAIN_TAG =
        Regex("""\b(alg\.(?:qs|querySecondary)\.)[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+\.?""")
    private val RUNTIME_GOROUTINE_ID = Regex("""\b(runtime:\s+g\s+)\d+\b""")
    // JVM: `at pkg.Class.method(location)`; inner classes / lambdas covered by [\w$]+.
    private val JAVA_AT_LINE =
        Regex("""^\s*at\s+([\w$]+(?:\.[\w$]+)*)\.([\w$<>]+)\((.*)\)\s*$""")
    // JVM header: dotted exception class with optional `: message`.
    private val JAVA_HEADER = Regex("""^((?:[\w$<>]+\.)+[\w$<>]+)(?::\s?(.*))?$""")

    // Crashlytics issue title comes from the top frame; keep the synthetic headline frame short.
    private const val MAX_SYNTHETIC_TITLE_LENGTH = 256

    // Stack blocks (`runtime stack:` / `goroutine`) included in the parsed stack.
    private const val MAX_GOROUTINE_BLOCKS = 2

    // JVM sentinel line numbers per java.lang.StackTraceElement semantics.
    private const val LINE_UNKNOWN = -1
    private const val LINE_NATIVE = -2

    /**
     * Parses [raw] into a [ParsedException]. Tries Go first (envelope / `panic:` detection),
     * then JVM `at` frames. Returns an UNKNOWN result with empty frames when neither
     * dialect matches; callers should fall back to their previous reporting behaviour.
     */
    fun parse(raw: String): ParsedException {
        if (raw.isBlank()) {
            return ParsedException("unknown", emptyList(), raw, TraceType.UNKNOWN)
        }
        parseGo(raw)?.let { return it }
        parseJava(raw)?.let { return it }
        return ParsedException(
            firstNonBlankLine(raw)?.take(256) ?: "unknown",
            emptyList(),
            raw,
            TraceType.UNKNOWN,
        )
    }

    /**
     * Go parser. Claims a trace when the firestack crash envelope (`<===>`), a `panic:`
     * line, a `runtime stack:` section, or a goroutine dump is present with at least one
     * valid function/source frame pair, so unrelated text is not misdetected.
     */
    private fun parseGo(raw: String): ParsedException? {
        val hasEnvelope = raw.contains(GO_CRASH_SPLITTER)
        val head: String
        val dump: String
        if (hasEnvelope) {
            head = raw.substringBefore(GO_CRASH_SPLITTER)
            dump = raw.substringAfter(GO_CRASH_SPLITTER)
        } else {
            // Go-direct crash files: `<headline> (#0)goroutine 1360 [running]:...` or
            // Go runtime dumps with `runtime stack:` before the first goroutine header.
            // Start the dump at whichever comes first so `runtime stack:` frames are
            // preserved and never mistaken for the crash headline.
            val goroutineMatch = GO_GOROUTINE_ANYWHERE.find(raw)
            val runtimeStackMatch = GO_RUNTIME_STACK_ANYWHERE.find(raw)
            val dumpStart = listOfNotNull(
                goroutineMatch?.range?.first,
                runtimeStackMatch?.range?.first,
            ).minOrNull()
            head = dumpStart?.let { raw.substring(0, it) } ?: raw
            dump = dumpStart?.let { raw.substring(it) } ?: ""
        }
        val parsedDump = parseGoDump(dump) ?: return null
        // headline precedence:
        //   envelope title > `panic:` > `fatal error:` / `SIG...:` > head fallback > top frame
        val message = (if (hasEnvelope) headlineFrom(head) else null)
            ?: panicMessageFrom(head)
            ?: (if (hasEnvelope) panicMessageFrom(dump) else null)
            ?: fatalOrSignalMessageFrom(head)
            ?: (if (!hasEnvelope) headlineFrom(head) else null)
            ?: fallbackHeadlineFrom(parsedDump.frames)
        return ParsedException(message, parsedDump.frames, raw, TraceType.GO, parsedDump.createdBy)
    }

    /** Text after the first `panic:` line, or null when the text has none. */
    private fun panicMessageFrom(text: String): String? =
        text.lineSequence()
            .map { stripLeadingTimestamp(stripGoLevelPrefix(it).trim()) }
            .firstOrNull { it.startsWith("panic:") }
            ?.removePrefix("panic:")
            ?.trim()
            ?.let(::normalizeGoHeadline)
            ?.take(MAX_SYNTHETIC_TITLE_LENGTH)
            ?.ifBlank { "panic" }

    /**
     * Extracts Go runtime `fatal error: ...` or signal (`SIGSEGV: ...`, `[signal SIGSEGV: ...]`)
     * headlines from [head], stripping volatile `code=`/`addr=`/`pc=` fields so identical crashes
     * group together in Crashlytics.
     */
    private fun fatalOrSignalMessageFrom(head: String): String? {
        val lines = head.lineSequence()
            .map { stripLeadingTimestamp(stripGoLevelPrefix(it).trim()) }
            .filter { it.isNotBlank() }
            .toList()
        if (lines.isEmpty()) return null

        lines.firstOrNull { it.startsWith("fatal error:") }?.let { line ->
            val reason = line.removePrefix("fatal error:").trim()
            val formatted = if (reason.isBlank()) "fatal error" else "fatal error: $reason"
            return normalizeGoHeadline(formatted).take(MAX_SYNTHETIC_TITLE_LENGTH)
        }

        for (line in lines) {
            val bare = GO_SIGNAL_LINE.matchEntire(line)
            if (bare != null) {
                val sig = bare.groupValues[1]
                val detail = bare.groupValues[2].replace(GO_SIGNAL_ATTRS, "").trim()
                val formatted = if (detail.isBlank()) sig else "$sig: $detail"
                return normalizeGoHeadline(formatted).take(MAX_SYNTHETIC_TITLE_LENGTH)
            }
        }

        for (line in lines) {
            val bracketed = GO_BRACKETED_SIGNAL_LINE.matchEntire(line)
            if (bracketed != null) {
                val inner = bracketed.groupValues[1].replace(GO_SIGNAL_ATTRS, "").trim()
                if (inner.isNotBlank()) {
                    return normalizeGoHeadline(inner).take(MAX_SYNTHETIC_TITLE_LENGTH)
                }
            }
        }

        return null
    }

    /**
     * Picks the headline out of a crash-head text block: the last usable line after stripping
     * firestack level prefixes, leading timestamps, trailing ` (#N)` markers, and skipping
     * metadata/register/source-location lines. Null when nothing usable remains.
     */
    private fun headlineFrom(head: String): String? {
        val candidate = head.lineSequence()
            .map { stripGoLevelPrefix(it).trim() }
            .map(::stripLeadingTimestamp)
            .map { it.replace(GO_TRAILING_CRASH_INDEX, "").trim() }
            .lastOrNull { it.isNotBlank() && !isGoMetadataOrNoiseLine(it) }
            ?: return null
        return normalizeGoHeadline(candidate)
            .take(MAX_SYNTHETIC_TITLE_LENGTH)
            .ifBlank { null }
    }

    /**
     * Synthesizes a stable grouping headline from parsed frames when a Go crash dump has no
     * headline (e.g. headless `goroutine ...`, bare `runtime stack:`, or timestamp-only head).
     */
    private fun fallbackHeadlineFrom(frames: List<ParsedFrame>): String {
        val top = frames.first().function
        val origin = frames.firstOrNull { !isGoWrapperFrame(it.function) }?.function
        val label = when {
            origin == null -> shortenPkg(top)
            top == "runtime.throw" || top == "runtime.fatal" -> "$top: ${shortenPkg(origin)}"
            else -> shortenPkg(origin)
        }
        return normalizeGoHeadline(label).take(MAX_SYNTHETIC_TITLE_LENGTH)
    }

    private fun isGoMetadataOrNoiseLine(line: String): Boolean =
        GO_METADATA_LINE.matchEntire(line) != null ||
            GO_PC_SUMMARY_LINE.matchEntire(line) != null ||
            GO_REGISTER_LINE.matchEntire(line) != null ||
            GO_STRAY_FILE_LINE.matchEntire(line) != null ||
            GO_RUNTIME_STACK_LINE.matchEntire(line) != null

    private fun isGoWrapperFrame(function: String): Boolean =
        function == "panic" ||
            function == "runtime.gopanic" ||
            function == "runtime.throw" ||
            function == "runtime.fatal" ||
            function == "runtime.sigpanic" ||
            function == "runtime.systemstack" ||
            function == "runtime.systemstack_switch" ||
            function == "runtime.goexit" ||
            function.startsWith("github.com/celzero/firestack/intra/log.") ||
            function == "github.com/celzero/firestack/intra/core.Recover" ||
            function == "github.com/celzero/firestack/intra/core.trace" ||
            function == "github.com/celzero/firestack/intra/core.applog"

    private fun stripLeadingTimestamp(line: String): String =
        LEADING_TIMESTAMP.replaceFirst(line, "").trim()

    /**
     * Replaces per-event volatile tokens (memory addresses, 16-hex firestack connection IDs,
     * per-query DNS domains in `alg.qs.`/`alg.querySecondary.`, goroutine IDs in `runtime: g N`)
     * with stable placeholders so Crashlytics groups identical Go panics into one issue.
     * Unmodified details remain available in [ParsedException.raw].
     */
    private fun normalizeGoHeadline(headline: String): String =
        headline
            .replace(HEX_ADDRESS, "<addr>")
            .replace(FIRESTACK_CONN_ID, "<id>")
            .replace(ALG_DOMAIN_TAG, "$1<domain>")
            .replace(RUNTIME_GOROUTINE_ID, "$1<n>")
            .trim()

    /**
     * Parses one Go dump. Frames are taken from the first two stack blocks (`runtime stack:`
     * and/or `goroutine` headers); the third block header stops collection. Nothing is
     * filtered. The source location following the first `created by` line becomes
     * [GoDump.createdBy]. Returns null when no frame pair is found.
     */
    private fun parseGoDump(dump: String): GoDump? {
        val lines = dump.lineSequence().map(::stripGoLevelPrefix).toList()
        val frames = ArrayList<ParsedFrame>()
        var createdBy: String? = null
        var inBlock = false
        var blockCount = 0
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (
                GO_GOROUTINE_LINE.matchEntire(trimmed) != null ||
                GO_RUNTIME_STACK_LINE.matchEntire(trimmed) != null
            ) {
                blockCount++
                if (blockCount > MAX_GOROUTINE_BLOCKS) break
                inBlock = true
                i++
                continue
            }
            if (inBlock) {
                if (createdBy == null && GO_CREATED_BY_LINE.matchEntire(trimmed) != null) {
                    createdBy = lines.getOrNull(i + 1)
                        ?.let { GO_CREATED_BY_FILE_LINE.matchEntire(it) }
                        ?.let { shortenPkg("${it.groupValues[1]}:${it.groupValues[2]}") }
                    if (createdBy != null) i++
                    i++
                    continue
                }
                val func = GO_FUNC_LINE.matchEntire(line)
                if (func != null && i + 1 < lines.size) {
                    val file = GO_FILE_LINE.matchEntire(lines[i + 1])
                    if (file != null) {
                        frames.add(
                            ParsedFrame(
                                function = func.groupValues[1].trim(),
                                file = file.groupValues[1],
                                line = file.groupValues[2].toIntOrNull() ?: LINE_UNKNOWN,
                            )
                        )
                        i += 2
                        continue
                    }
                }
            }
            i++
        }
        if (frames.isEmpty()) return null
        return GoDump(frames, createdBy)
    }

    /** Drops a leading firestack log-level prefix (`F `, `F\t`, ...) if present. */
    private fun stripGoLevelPrefix(line: String): String =
        if (line.length > 2) GO_LEVEL_PREFIX.replaceFirst(line, "") else line

    /** Shortens well-known package prefixes so subtitles stay readable. */
    private fun shortenPkg(origin: String): String =
        origin.replaceFirst("github.com/celzero", "celzero")

    private data class GoDump(
        val frames: List<ParsedFrame>,
        val createdBy: String?,
    )

    /**
     * JVM/Kotlin stack trace parser. Requires at least one valid `at` frame. The first
     * parseable exception header becomes the message; `Caused by:` / `Suppressed:` headers
     * are NOT parsed into frames — they stay in raw for Crashlytics `log()`.
     */
    private fun parseJava(raw: String): ParsedException? {
        var message: String? = null
        val frames = ArrayList<ParsedFrame>()

        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue

            val at = JAVA_AT_LINE.matchEntire(line)
            if (at != null) {
                val (qualifiedClass, method, location) = at.destructured
                val (file, lineNo) = parseLocation(location)
                frames.add(ParsedFrame("$qualifiedClass.$method", file, lineNo))
                continue
            }

            // Header detection: only the first plausible header is used as the message.
            // Non-frame, non-header lines (timestamps, `Token:`, `Caused by:`, `... N more`)
            // are ignored here and preserved in raw.
            if (message == null) {
                val header = JAVA_HEADER.matchEntire(line.trim())
                if (header != null) {
                    val cls = header.groupValues[1]
                    val msg = header.groupValues[2]
                    message = if (msg.isBlank()) cls else "$cls: $msg"
                }
            }
        }
        if (frames.isEmpty()) return null

        return ParsedException(message ?: "unknown", frames, raw, TraceType.JAVA)
    }

    /**
     * Parses the parenthesised JVM frame location into (file, line).
     * Handles `File.kt:123`, `File.kt`, `Native Method` and `Unknown Source`.
     */
    private fun parseLocation(location: String): Pair<String?, Int> {
        val loc = location.trim()
        if (loc.equals("Native Method", ignoreCase = true)) return null to LINE_NATIVE
        if (loc.equals("Unknown Source", ignoreCase = true)) return null to LINE_UNKNOWN

        val colon = loc.lastIndexOf(':')
        if (colon > 0) {
            val file = loc.substring(0, colon)
            val line = loc.substring(colon + 1).trim().toIntOrNull()
            if (line != null) return file to line
        }
        return loc.ifBlank { null } to LINE_UNKNOWN
    }

    private fun firstNonBlankLine(raw: String): String? =
        raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
}

/**
 * Base for synthetic exceptions carrying the *captured* crash's stack trace. The reporter
 * call-site (EnhancedBugReport.sendFileToFirebase) is intentionally not part of the trace.
 * Concrete subclasses are named for the trace dialect so Crashlytics renders a meaningful
 * class name in the issue subtitle.
 */
internal open class CapturedCrashException(parsed: ExceptionParser.ParsedException, context: String?) :
    Exception(
        buildString {
            if (parsed.type == ExceptionParser.TraceType.GO) {
                if (!parsed.createdBy.isNullOrBlank()) {
                    // subtitle: the location line after `created by`
                    append(parsed.createdBy)
                } else {
                    append(GO_PANIC_TITLE_PREFIX)
                    append(parsed.message)
                }
            } else {
                context?.takeIf { it.isNotBlank() }?.let { append("[$it] ") }
                append(parsed.message)
            }
        }
    ) {

    private companion object {
        // Prefix on the synthetic title frame / message so Go panics are identifiable in
        // the Crashlytics issue title.
        const val GO_PANIC_TITLE_PREFIX = "go-panic: "

        // Crashlytics issue title comes from the top frame; keep the headline frame short.
        const val MAX_SYNTHETIC_TITLE_LENGTH = 256

        // java.lang.StackTraceElement sentinel for unknown line numbers
        const val LINE_UNKNOWN = -1
    }

    init {
        val hasCreatedBy =
            parsed.type == ExceptionParser.TraceType.GO && !parsed.createdBy.isNullOrBlank()
        val realFrames = parsed.frames.map(::toStackTraceElement)
        stackTrace = if (hasCreatedBy) {
            // synthetic top frame: the go-panic headline becomes the Crashlytics issue
            // title; empty methodName avoids the className.methodName concatenation
            // doubling dot-less headlines (e.g. `runtime error: ...`)
            val title = StackTraceElement(
                (GO_PANIC_TITLE_PREFIX + parsed.message).take(MAX_SYNTHETIC_TITLE_LENGTH),
                /* methodName = */ "",
                /* fileName = */ null,
                LINE_UNKNOWN,
            )
            (listOf(title) + realFrames).toTypedArray()
        } else {
            realFrames.toTypedArray()
        }
    }

    private fun toStackTraceElement(frame: ExceptionParser.ParsedFrame): StackTraceElement =
        StackTraceElement(
            frame.function.substringBeforeLast(
                '.',
                missingDelimiterValue = frame.function,
            ),
            frame.function.substringAfterLast(
                '.',
                missingDelimiterValue = frame.function,
            ),
            frame.file,
            frame.line,
        )
}

/** Synthetic exception for parsed Go panic/crash dumps. */
internal class GoCrashException(parsed: ExceptionParser.ParsedException, context: String?) :
    CapturedCrashException(parsed, context)

/** Synthetic exception for parsed Java/Kotlin tombstone traces. */
internal class JvmCrashException(parsed: ExceptionParser.ParsedException, context: String?) :
    CapturedCrashException(parsed, context)
