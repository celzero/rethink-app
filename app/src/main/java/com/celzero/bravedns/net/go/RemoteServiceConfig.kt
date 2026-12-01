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

import java.net.URI
import java.net.URLEncoder

/** Listener settings for one debug remote service; port 0 lets go pick a free port. */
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

        // blank means auto; anything else must be a bindable port
        fun parsePort(text: String): Int? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return AUTO_PORT
            val port = trimmed.toIntOrNull() ?: return null
            return if (port in MIN_PORT..MAX_PORT) port else null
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
