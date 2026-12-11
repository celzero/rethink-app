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

import com.celzero.bravedns.database.ProxyEndpoint
import com.celzero.bravedns.service.ProxyManager
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Shared parsing, formatting, and validation helpers for custom SOCKS5 and HTTP proxy endpoints.
 */
object CustomProxyHelper {

    const val DEFAULT_HTTP_HOST = "127.0.0.1"
    const val DEFAULT_HTTP_PORT = 8118
    const val SCHEME_HTTP = "http"
    const val SCHEME_HTTPS = "https"

    data class ParsedHttpEndpoint(
        val scheme: String,
        val host: String,
        val port: String,
        val userName: String,
        val password: String,
    ) {
        val isHttps: Boolean get() = scheme.equals(SCHEME_HTTPS, ignoreCase = true)
    }

    fun isHttpMode(proxyMode: Int): Boolean = proxyMode == ProxyManager.ProxyMode.HTTP.value

    fun parseHttpEndpoint(ep: ProxyEndpoint?): ParsedHttpEndpoint {
        val raw = ep?.proxyIP?.trim().orEmpty()
        if (raw.isEmpty()) {
            return ParsedHttpEndpoint(
                scheme = SCHEME_HTTP,
                host = DEFAULT_HTTP_HOST,
                port = DEFAULT_HTTP_PORT.toString(),
                userName = ep?.userName.orEmpty(),
                password = ep?.password.orEmpty(),
            )
        }

        if (raw.contains("://")) {
            try {
                val uri = URI(raw)
                val scheme =
                    if (uri.scheme.equals(SCHEME_HTTPS, ignoreCase = true)) {
                        SCHEME_HTTPS
                    } else {
                        SCHEME_HTTP
                    }
                val host = uri.host?.removeSurrounding("[", "]") ?: DEFAULT_HTTP_HOST
                val defaultPort = if (scheme == SCHEME_HTTPS) 443 else DEFAULT_HTTP_PORT
                val port = (if (uri.port > 0) uri.port else defaultPort).toString()
                var user = ep?.userName.orEmpty()
                var pass = ep?.password.orEmpty()
                val rawUserInfo = uri.rawUserInfo
                if (!rawUserInfo.isNullOrEmpty() && user.isEmpty()) {
                    val parts = rawUserInfo.split(":", limit = 2)
                    user = URLDecoder.decode(parts[0], "UTF-8")
                    if (parts.size > 1 && pass.isEmpty()) {
                        pass = URLDecoder.decode(parts[1], "UTF-8")
                    }
                }
                return ParsedHttpEndpoint(scheme, host, port, user, pass)
            } catch (_: Exception) {
                // fall through to legacy plain host/port handling
            }
        }

        val port = if ((ep?.proxyPort ?: 0) > 0) ep!!.proxyPort else DEFAULT_HTTP_PORT
        return ParsedHttpEndpoint(
            scheme = SCHEME_HTTP,
            host = raw,
            port = port.toString(),
            userName = ep?.userName.orEmpty(),
            password = ep?.password.orEmpty(),
        )
    }

    fun buildHttpEndpointUrl(
        scheme: String,
        host: String,
        port: Int,
        userName: String,
        password: String,
    ): String {
        val cleanScheme =
            if (scheme.equals(SCHEME_HTTPS, ignoreCase = true)) SCHEME_HTTPS else SCHEME_HTTP
        val cleanHost = host.trim().removeSurrounding("[", "]")
        val hostPart = if (cleanHost.contains(":")) "[$cleanHost]" else cleanHost
        val authPart =
            if (userName.isNotEmpty()) {
                val encodedUser = URLEncoder.encode(userName, "UTF-8").replace("+", "%20")
                val encodedPass =
                    if (password.isNotEmpty()) {
                        ":" + URLEncoder.encode(password, "UTF-8").replace("+", "%20")
                    } else {
                        ""
                    }
                "$encodedUser$encodedPass@"
            } else {
                ""
            }
        return "$cleanScheme://$authPart$hostPart:$port"
    }

    fun redactHttpEndpointDisplay(ep: ProxyEndpoint): String {
        val raw = ep.proxyIP?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        return try {
            if (raw.contains("://")) {
                val uri = URI(raw)
                val scheme = uri.scheme?.lowercase() ?: SCHEME_HTTP
                val host = uri.host ?: raw
                val port = if (uri.port > 0) ":${uri.port}" else ""
                "$scheme://$host$port"
            } else if (ep.proxyPort > 0) {
                "$SCHEME_HTTP://$raw:${ep.proxyPort}"
            } else {
                raw
            }
        } catch (_: Exception) {
            raw.substringAfter("@", raw)
        }
    }

    fun displayEndpoint(ep: ProxyEndpoint): String {
        return if (isHttpMode(ep.proxyMode)) {
            redactHttpEndpointDisplay(ep).ifBlank { ep.proxyIP.orEmpty() }
        } else {
            val host = ep.proxyIP?.trim().orEmpty()
            if (host.isBlank()) "" else if (ep.proxyPort > 0) "$host:${ep.proxyPort}" else host
        }
    }

    fun displayTitle(ep: ProxyEndpoint): String {
        val name = ep.proxyName.trim()
        val isGeneric =
            name.isEmpty() ||
                name.equals(ProxyManager.ProxyMode.SOCKS5.name, ignoreCase = true) ||
                name.equals(ProxyManager.ProxyMode.HTTP.name, ignoreCase = true)
        return if (!isGeneric) {
            name
        } else {
            displayEndpoint(ep).ifBlank { name }
        }
    }

    fun extractHost(ep: ProxyEndpoint): String {
        return if (isHttpMode(ep.proxyMode)) {
            parseHttpEndpoint(ep).host
        } else {
            ep.proxyIP?.trim().orEmpty().removeSurrounding("[", "]")
        }
    }

    fun hasCredentials(ep: ProxyEndpoint): Boolean {
        if (!ep.userName.isNullOrBlank()) return true
        return isHttpMode(ep.proxyMode) && parseHttpEndpoint(ep).userName.isNotBlank()
    }

    fun isValidProxyPort(host: String, port: Int?): Boolean {
        if (port == null || port !in 1..65535) return false
        return if (Utilities.isLanIpv4(host)) {
            Utilities.isValidLocalPort(port)
        } else {
            Utilities.isValidPort(port)
        }
    }
}
