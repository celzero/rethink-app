/*
 * Copyright 2026 Rethink DNS and its authors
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
package com.celzero.bravedns.net.go

import inet.ipaddr.IPAddress
import inet.ipaddr.IPAddressString
import java.net.URI
import java.net.URLEncoder

/** Listener settings for a remote service; port 0 lets go pick a free port. */
sealed interface RemoteServiceStartResult {
    data class Started(
        val info: GoVpnAdapter.RemoteServiceInfo,
        val lanIp: String
    ) : RemoteServiceStartResult

    data object NoTunnel : RemoteServiceStartResult

    data object RpnInactive : RemoteServiceStartResult

    data object NoWifi : RemoteServiceStartResult

    data object Failed : RemoteServiceStartResult
}

data class RemoteServiceConfig(
    val port: Int = AUTO_PORT,
    val userName: String = "",
    val password: String = ""
) {
    // socks5 turns auth on only when both are set
    val hasAuth: Boolean
        get() = userName.isNotBlank() && password.isNotBlank()

    val isAuthComplete: Boolean
        get() = userName.isBlank() == password.isBlank()

    fun isAuthValid(required: Boolean): Boolean =
        isAuthComplete && (!required || hasAuth)

    // a half-set pair would silently run an open socks5 proxy
    val isValid: Boolean
        get() = (port == AUTO_PORT || port in MIN_PORT..MAX_PORT) && isAuthComplete

    // scheme://[user:pass@]:port, with the user-info encoded for go's url parser
    fun url(scheme: String): String {
        return try {
            val url = StringBuilder(scheme).append("://")
            if (hasAuth) {
                url.append(encodeUserInfo(userName))
                    .append(':')
                    .append(encodeUserInfo(password))
                    .append('@')
            }
            url.append(':').append(port)
            URI.create(url.toString()).toASCIIString()
        } catch (e: Exception) {
            ""
        }
    }

    companion object {
        const val AUTO_PORT = 0

        // apps cannot bind privileged ports
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535

        private const val LOOPBACK_IPV4 = "127.0.0.1"

        fun hasPortConflict(firstPort: Int, secondPort: Int): Boolean =
            firstPort != AUTO_PORT && firstPort == secondPort

        // blank means auto; anything else must be a bindable port
        fun parsePort(text: String): Int? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return AUTO_PORT
            val port = trimmed.toIntOrNull() ?: return null
            return if (port in MIN_PORT..MAX_PORT) port else null
        }

        /**
         * Extracts the bound port (`1..65535`) from a local listener `host:port` string
         * (such as `:49152`, `0.0.0.0:49152`, `[::]:49152`, or `127.0.0.1:49152`).
         * Rejects port `0` and rejects public/CGNAT addresses so an upstream proxy's
         * remote endpoint can never be mistaken for the local listener port.
         */
        fun extractLocalBoundPort(addr: String): String {
            if (addr.isBlank()) return ""
            val rawPort = addr.substringAfterLast(':', missingDelimiterValue = "")
            val port = rawPort.toIntOrNull() ?: return ""
            if (port !in 1..MAX_PORT) return ""

            val rawHost = addr.substringBeforeLast(':', missingDelimiterValue = "").trim()
            if (rawHost.isEmpty()) return port.toString()

            val ip = parseLiteralIp(rawHost) ?: return ""
            return if (isLocalBindIp(ip)) port.toString() else ""
        }

        /**
         * Builds the user-facing `scheme://host:port` URL for a running listener.
         * Prefers [lanIp] when available; otherwise uses a concrete local bind address
         * from [addr], falling back to `127.0.0.1` for wildcard binds (`:port`, `0.0.0.0`, `[::]`).
         */
        fun displayUrl(scheme: String, addr: String, port: String, lanIp: String): String {
            val validPort = port.toIntOrNull()?.takeIf { it in 1..MAX_PORT } ?: return ""
            val preferredLan = lanIp.trim()
            val host = if (preferredLan.isNotEmpty()) {
                preferredLan
            } else {
                val rawHost = addr.substringBeforeLast(':', missingDelimiterValue = "").trim()
                val ip = parseLiteralIp(rawHost)
                if (ip != null && isLocalBindIp(ip) && !ip.toInetAddress().isAnyLocalAddress) {
                    ip.toCanonicalString()
                } else {
                    LOOPBACK_IPV4
                }
            }
            val formattedHost = if (host.contains(':') && !host.startsWith("[")) {
                "[$host]"
            } else {
                host
            }
            return "$scheme://$formattedHost:$validPort"
        }

        private fun parseLiteralIp(rawHost: String): IPAddress? {
            if (rawHost.isEmpty()) return null
            val unwrapped = if (rawHost.startsWith("[") && rawHost.endsWith("]")) {
                rawHost.substring(1, rawHost.length - 1)
            } else {
                if (rawHost.contains(':')) return null
                rawHost
            }
            if (unwrapped.isEmpty() || unwrapped.contains('/')) return null
            val parsed = IPAddressString(unwrapped)
            return if (parsed.isIPAddress) parsed.address else null
        }

        private fun isLocalBindIp(ip: IPAddress): Boolean {
            val inet = ip.toInetAddress()
            val isUlaV6 = ip.isIPv6 && (inet.address[0].toInt() and 0xfe) == 0xfc
            return inet.isAnyLocalAddress ||
                inet.isLoopbackAddress ||
                inet.isSiteLocalAddress ||
                inet.isLinkLocalAddress ||
                isUlaV6
        }

        // URLEncoder is form encoding; swap in the RFC 3986 differences
        private fun encodeUserInfo(value: String): String {
            return URLEncoder.encode(value, Charsets.UTF_8.name())
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~")
        }
    }
}
