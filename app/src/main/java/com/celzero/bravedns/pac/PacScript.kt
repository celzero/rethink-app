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
package com.celzero.bravedns.pac

import java.net.URI

/**
 * A single entry of the string returned by `FindProxyForURL`, for example `SOCKS5 127.0.0.1:9050`
 * or `DIRECT`.
 */
data class PacDirective(val type: Type, val host: String = "", val port: Int = 0) {

    enum class Type {
        DIRECT,
        PROXY,
        HTTPS,
        SOCKS5,
        SOCKS4,
        /** An entry the app does not understand; kept for diagnostics only. */
        UNKNOWN
    }

    val isDirect: Boolean get() = type == Type.DIRECT

    /** Proxy schemes that the engine understands, or null for DIRECT and unknown entries. */
    val scheme: String?
        get() = when (type) {
            Type.PROXY -> "http"
            Type.HTTPS -> "https"
            Type.SOCKS5 -> "socks5"
            Type.SOCKS4 -> "socks4"
            else -> null
        }

    fun toProxyUrl(): String? = scheme?.let { "$it://$host:$port" }

    override fun toString(): String = when (type) {
        Type.DIRECT -> "DIRECT"
        Type.PROXY -> "PROXY $host:$port"
        Type.HTTPS -> "HTTPS $host:$port"
        Type.SOCKS5 -> "SOCKS5 $host:$port"
        Type.SOCKS4 -> "SOCKS4 $host:$port"
        Type.UNKNOWN -> "UNKNOWN"
    }

    companion object {
        private const val DEFAULT_HTTP_PORT = 80
        private const val DEFAULT_HTTPS_PORT = 443
        private const val DEFAULT_SOCKS_PORT = 1080

        /** Parses the raw return value of `FindProxyForURL` into ordered directives. */
        fun parseAll(raw: String): List<PacDirective> {
            return raw.split(';')
                .mapNotNull { parse(it.trim()) }
                .filter { it.type != Type.UNKNOWN }
        }

        fun parse(entry: String): PacDirective? {
            if (entry.isEmpty()) return null
            val parts = entry.split(Regex("\\s+"), limit = 2)
            val keyword = parts[0].uppercase()
            if (keyword == "DIRECT") {
                return PacDirective(Type.DIRECT)
            }
            val type = when (keyword) {
                "PROXY", "HTTP" -> Type.PROXY
                "HTTPS" -> Type.HTTPS
                "SOCKS", "SOCKS5" -> Type.SOCKS5
                "SOCKS4" -> Type.SOCKS4
                else -> return PacDirective(Type.UNKNOWN)
            }
            val address = parts.getOrNull(1)?.trim().orEmpty()
            if (address.isEmpty()) return PacDirective(Type.UNKNOWN)
            val (host, port) = parseAddress(address, type)
            if (host.isEmpty() || port !in 1..65535) return PacDirective(Type.UNKNOWN)
            return PacDirective(type, host, port)
        }

        private fun parseAddress(address: String, type: Type): Pair<String, Int> {
            val defaultPort = when (type) {
                Type.SOCKS5, Type.SOCKS4 -> DEFAULT_SOCKS_PORT
                Type.HTTPS -> DEFAULT_HTTPS_PORT
                else -> DEFAULT_HTTP_PORT
            }
            var host = address.removePrefix("http://").removePrefix("socks5://")
            var port = defaultPort
            val separator = host.lastIndexOf(':')
            if (separator > 0) {
                val candidate = address.substring(separator + 1)
                candidate.toIntOrNull()?.let {
                    port = it
                    host = host.substring(0, separator)
                }
            }
            host = host.trim().removeSurrounding("[", "]")
            return host to port
        }
    }
}

/** The ordered directives a PAC script returned for a URL. */
data class PacResult(val url: String, val host: String, val raw: String) {

    val directives: List<PacDirective> = PacDirective.parseAll(raw)

    /**
     * True only when the script explicitly said DIRECT. An empty or unparseable result is not
     * treated as direct: silently routing around a proxy the user asked for would be worse than
     * reporting that the script returned nothing usable.
     */
    val isDirect: Boolean get() = directives.firstOrNull()?.isDirect == true

    val primary: PacDirective? get() = directives.firstOrNull()

    /** True when the script returned text but no entry could be understood. */
    val isUnusable: Boolean get() = directives.isEmpty() && raw.isNotEmpty()

    override fun toString(): String = if (directives.isEmpty()) raw else directives.joinToString("; ")
}

/**
 * A compiled PAC file. Compilation parses and executes the script once, exactly like a browser
 * would, and then exposes `FindProxyForURL`.
 *
 * Usage:
 * ```
 * val script = PacScript.compile(source)
 * val result = script.findProxyForURL("https://example.com/", "example.com")
 * result.primary // SOCKS5 127.0.0.1:9050, or DIRECT
 * ```
 *
 * Instances are not thread-safe: the interpreter keeps evaluation state (step and call-depth
 * counters). Compile one script per caller, or serialize access. Compilation and evaluation also
 * happen on the calling thread, and [PacEnvironment.system] resolves DNS over the network, so call
 * from a background thread.
 */
class PacScript private constructor(
    val source: String,
    private val findProxyForURL: PacValue.Func,
    private val interpreter: PacInterpreter
) {

    /** Evaluates `FindProxyForURL(url, host)`; [host] defaults to the url's host. */
    @Throws(PacRuntimeException::class)
    fun findProxyForURL(url: String, host: String = hostOf(url)): PacResult {
        val raw = interpreter
            .callFunction(findProxyForURL, listOf(PacValue.Str(url), PacValue.Str(host)))
            .toDisplayString()
        return PacResult(url, host, raw.trim())
    }

    companion object {

        private const val FIND_PROXY_FOR_URL = "FindProxyForURL"

        /**
         * Parses and runs [source], returning a compiled script.
         *
         * @throws PacSyntaxException when the script does not parse
         * @throws PacRuntimeException when top level statements fail or `FindProxyForURL` is
         * missing
         */
        @Throws(PacSyntaxException::class, PacRuntimeException::class)
        fun compile(source: String, environment: PacEnvironment = PacEnvironment.system()): PacScript {
            if (source.isBlank()) throw PacSyntaxException("empty PAC script")
            val program = PacParser.parse(source)
            val interpreter = PacInterpreter(environment)
            interpreter.execute(program)
            val function = interpreter.findFunction(FIND_PROXY_FOR_URL)
                ?: throw PacRuntimeException("PAC script does not define $FIND_PROXY_FOR_URL")
            return PacScript(source, function, interpreter)
        }

        /** Best-effort host extraction for callers that only have a URL. */
        fun hostOf(url: String): String {
            return try {
                val uri = URI(url)
                uri.host ?: url
            } catch (_: Exception) {
                url.substringAfter("://").substringBefore('/').substringBefore(':')
            }
        }
    }
}
