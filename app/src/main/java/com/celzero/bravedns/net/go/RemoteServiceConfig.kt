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

import com.celzero.firestack.backend.Backend
import com.google.gson.JsonObject
import com.google.gson.JsonParser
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

    data object ServerUnavailable : RemoteServiceStartResult

    data object Failed : RemoteServiceStartResult
}

data class RemoteServicePortPair(
    val socks5Port: Int = RemoteServiceConfig.AUTO_PORT,
    val httpPort: Int = RemoteServiceConfig.AUTO_PORT
) {
    val isAllAuto: Boolean
        get() = socks5Port == RemoteServiceConfig.AUTO_PORT &&
            httpPort == RemoteServiceConfig.AUTO_PORT

    fun portFor(type: GoVpnAdapter.RemoteServiceType): Int {
        return when (type) {
            GoVpnAdapter.RemoteServiceType.SOCKS5 -> socks5Port
            GoVpnAdapter.RemoteServiceType.HTTP -> httpPort
        }
    }
}

data class RemoteServicePortConflict(
    val serverKey: String,
    val type: GoVpnAdapter.RemoteServiceType,
    val port: Int
)

data class RemoteServiceConfig(
    val port: Int = AUTO_PORT,
    val userName: String = "",
    val password: String = ""
) {
    override fun toString(): String {
        val redactedUser = if (userName.isBlank()) "" else "***"
        val redactedPass = if (password.isBlank()) "" else "***"
        return "RemoteServiceConfig(port=$port, userName=$redactedUser, password=$redactedPass)"
    }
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

    // scheme://[user:pass@][host]:port, with user-info encoded for go's url parser
    fun url(scheme: String, bindHost: String = ""): String {
        return try {
            val url = StringBuilder(scheme).append("://")
            if (hasAuth) {
                url.append(encodeUserInfo(userName))
                    .append(':')
                    .append(encodeUserInfo(password))
                    .append('@')
            }
            val formattedHost = formatBindHostForUrl(bindHost)
            if (formattedHost.isNotEmpty()) {
                url.append(formattedHost)
            }
            url.append(':').append(port)
            URI.create(url.toString()).toASCIIString()
        } catch (e: Exception) {
            ""
        }
    }

    private fun formatBindHostForUrl(bindHost: String): String {
        val unbracketed = bindHost.trim().removeSurrounding("[", "]")
        val withoutZone = unbracketed.substringBefore('%').trim()
        if (withoutZone.isEmpty()) return ""
        return if (withoutZone.contains(':')) {
            "[$withoutZone]"
        } else {
            withoutZone
        }
    }

    companion object {
        const val AUTO_PORT = 0

        // apps cannot bind privileged ports
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535
        const val AUTO_KEY = "AUTO"

        private const val JSON_KEY_SOCKS5 = "socks5"
        private const val JSON_KEY_HTTP = "http"
        private const val LOOPBACK_IPV4 = "127.0.0.1"

        fun normalizeServerKey(serverKey: String?): String {
            val trimmed = serverKey?.trim().orEmpty()
            return if (
                trimmed.isEmpty() ||
                trimmed.equals(AUTO_KEY, ignoreCase = true) ||
                trimmed == Backend.RpnWin
            ) {
                AUTO_KEY
            } else {
                trimmed
            }
        }

        fun isAutoServerKey(serverKey: String?): Boolean = normalizeServerKey(serverKey) == AUTO_KEY

        fun hasPortConflict(firstPort: Int, secondPort: Int): Boolean =
            firstPort != AUTO_PORT && firstPort == secondPort

        /**
         * Returns the first conflict if fixed non-zero [port] for `(targetServerKey, targetType)`
         * matches another configured server/protocol entry or an active running listener.
         */
        fun findPortConflict(
            targetServerKey: String,
            targetType: GoVpnAdapter.RemoteServiceType,
            port: Int,
            configuredPorts: Map<String, RemoteServicePortPair>,
            runningPorts: Map<GoVpnAdapter.RemoteServiceKey, Int> = emptyMap()
        ): RemoteServicePortConflict? {
            if (port == AUTO_PORT) return null
            val normalizedTarget = normalizeServerKey(targetServerKey)

            for ((rawKey, pair) in configuredPorts) {
                val normalizedKey = normalizeServerKey(rawKey)
                for (type in GoVpnAdapter.RemoteServiceType.entries) {
                    if (normalizedKey.equals(normalizedTarget, ignoreCase = true) && type == targetType) continue
                    if (pair.portFor(type) == port) {
                        return RemoteServicePortConflict(normalizedKey, type, port)
                    }
                }
            }

            for ((activeKey, activePort) in runningPorts) {
                val normalizedKey = normalizeServerKey(activeKey.serverKey)
                if (normalizedKey.equals(normalizedTarget, ignoreCase = true) && activeKey.type == targetType) continue
                if (activePort == port) {
                    return RemoteServicePortConflict(normalizedKey, activeKey.type, port)
                }
            }
            return null
        }

        fun parseServerPortsJson(json: String?): Map<String, RemoteServicePortPair> {
            val raw = json?.trim().orEmpty()
            if (raw.isEmpty()) return emptyMap()
            return try {
                val root = JsonParser.parseString(raw)
                if (!root.isJsonObject) return emptyMap()
                val obj = root.asJsonObject
                val parsed = linkedMapOf<String, RemoteServicePortPair>()
                for ((rawKey, elem) in obj.entrySet()) {
                    val key = normalizeServerKey(rawKey)
                    if (key == AUTO_KEY || !elem.isJsonObject) continue
                    val entryObj = elem.asJsonObject
                    val s5 = parseStoredPort(entryObj, JSON_KEY_SOCKS5)
                    val http = parseStoredPort(entryObj, JSON_KEY_HTTP)
                    val pair = RemoteServicePortPair(s5, http)
                    if (!pair.isAllAuto) {
                        parsed[key] = pair
                    }
                }
                parsed
            } catch (_: Exception) {
                emptyMap()
            }
        }

        fun encodeServerPortsJson(ports: Map<String, RemoteServicePortPair>): String {
            val root = JsonObject()
            for ((rawKey, pair) in ports) {
                val key = normalizeServerKey(rawKey)
                if (key == AUTO_KEY) continue
                val s5 = sanitizePort(pair.socks5Port)
                val http = sanitizePort(pair.httpPort)
                if (s5 == AUTO_PORT && http == AUTO_PORT) continue
                val entryObj = JsonObject()
                entryObj.addProperty(JSON_KEY_SOCKS5, s5)
                entryObj.addProperty(JSON_KEY_HTTP, http)
                root.add(key, entryObj)
            }
            return if (root.size() == 0) "" else root.toString()
        }

        fun configuredPort(
            serverKey: String?,
            type: GoVpnAdapter.RemoteServiceType,
            autoSocks5Port: Int,
            autoHttpPort: Int,
            serverPortsJson: String?
        ): Int {
            val norm = normalizeServerKey(serverKey)
            if (norm == AUTO_KEY) {
                return when (type) {
                    GoVpnAdapter.RemoteServiceType.SOCKS5 -> autoSocks5Port
                    GoVpnAdapter.RemoteServiceType.HTTP -> autoHttpPort
                }
            }
            val ports = parseServerPortsJson(serverPortsJson)
            val entry = ports[norm] ?: ports.entries.firstOrNull { it.key.equals(norm, ignoreCase = true) }?.value
            return entry?.portFor(type) ?: AUTO_PORT
        }

        private fun parseStoredPort(obj: JsonObject, field: String): Int {
            val prop = obj.get(field) ?: return AUTO_PORT
            if (!prop.isJsonPrimitive) return AUTO_PORT
            val port = runCatching { prop.asInt }.getOrNull() ?: return AUTO_PORT
            return sanitizePort(port)
        }

        private fun sanitizePort(port: Int): Int =
            if (port in MIN_PORT..MAX_PORT) port else AUTO_PORT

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
        fun extractLocalBoundPort(addr: String, expectedBindHost: String = ""): String {
            if (addr.isBlank()) return ""
            val rawPort = addr.substringAfterLast(':', missingDelimiterValue = "")
            val port = rawPort.toIntOrNull() ?: return ""
            if (port !in 1..MAX_PORT) return ""

            val rawHost = addr.substringBeforeLast(':', missingDelimiterValue = "").trim()
            if (rawHost.isEmpty()) return port.toString()

            val ip = parseLiteralIp(rawHost) ?: return ""
            if (isLocalBindIp(ip)) return port.toString()
            val expected = parseStandaloneIp(expectedBindHost)
            return if (expected != null && ip == expected) port.toString() else ""
        }

        fun isLoopbackIp(ip: String?): Boolean {
            val trimmed = ip?.trim().orEmpty()
            if (trimmed.isEmpty()) return false
            if (trimmed.equals("localhost", ignoreCase = true)) return true
            val parsed = parseStandaloneIp(trimmed)
                ?: return trimmed.startsWith("127.") || trimmed == "::1"
            val inet = if (parsed.isIPv6 && parsed.toIPv6().isIPv4Mapped) {
                parsed.toIPv4().toInetAddress()
            } else {
                parsed.toInetAddress()
            }
            return inet.isLoopbackAddress
        }

        fun hasRealWifiIp(ip: String?): Boolean = !ip.isNullOrBlank() && !isLoopbackIp(ip)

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
            if (!(rawHost.startsWith("[") && rawHost.endsWith("]")) && rawHost.contains(':')) {
                return null
            }
            return parseStandaloneIp(rawHost)
        }

        private fun parseStandaloneIp(rawIp: String): IPAddress? {
            val trimmed = rawIp.trim()
            if (trimmed.isEmpty()) return null
            val unbracketed = trimmed.removeSurrounding("[", "]").substringBefore('%').trim()
            if (unbracketed.isEmpty() || unbracketed.contains('/')) return null
            val parsed = IPAddressString(unbracketed)
            return if (parsed.isIPAddress) parsed.address else null
        }

        private fun isLocalBindIp(ip: IPAddress): Boolean {
            val inet = ip.toInetAddress()
            val bytes = inet.address
            val isUlaV6 = ip.isIPv6 && bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc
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
