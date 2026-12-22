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

import java.net.URI
import java.net.URISyntaxException

object ODoHUrlValidator {
    fun normalizeToHttps(url: String): String {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) return ""

        val schemeSeparator = trimmedUrl.indexOf("://")
        val hasLeadingScheme =
            schemeSeparator > 0 &&
                trimmedUrl.substring(0, schemeSeparator)
                    .matches(Regex("[A-Za-z][A-Za-z0-9+.-]*"))
        if (!hasLeadingScheme) return "https://$trimmedUrl"

        val scheme = trimmedUrl.substring(0, schemeSeparator)
        return if (scheme.equals("http", ignoreCase = true) ||
            scheme.equals("https", ignoreCase = true)
        ) {
            "https://${trimmedUrl.substring(schemeSeparator + 3)}"
        } else {
            trimmedUrl
        }
    }

    fun isValidHttpsProxyUrl(url: String): Boolean {
        return try {
            val uri = URI(url)
            uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrEmpty() &&
                !hasUnescapedIpv6ScopeSeparator(uri) &&
                (uri.port == -1 || uri.port in 1..65535)
        } catch (e: URISyntaxException) {
            false
        }
    }

    private fun hasUnescapedIpv6ScopeSeparator(uri: URI): Boolean {
        val authority = uri.rawAuthority ?: return false
        val hostAuthority = authority.substringAfterLast('@')
        val openBracket = hostAuthority.indexOf('[')
        val closeBracket = hostAuthority.indexOf(']', openBracket + 1)
        if (openBracket < 0 || closeBracket < 0) return false

        // Android URI accepts a raw '%' here, but Go's URL parser rejects it and Firestack
        // can then treat the configured proxy as absent. RFC 6874 encodes the separator as %25.
        val ipv6Literal = hostAuthority.substring(openBracket + 1, closeBracket)
        val scopeSeparator = ipv6Literal.indexOf('%')
        return scopeSeparator >= 0 && !ipv6Literal.startsWith("%25", scopeSeparator)
    }

    fun isValidHttpsResolverUrl(url: String): Boolean {
        return try {
            val uri = URI(url)
            // URI.getHost() is null for Unicode labels. Keep rejecting them until the ODoH
            // transport converts hostnames to IDNA ASCII before its DNS configuration lookup.
            uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrEmpty() &&
                !hasUnescapedIpv6ScopeSeparator(uri) &&
                uri.path.isNotEmpty() &&
                (uri.port == -1 || uri.port in 1..65535) &&
                uri.query == null &&
                uri.fragment == null
        } catch (e: URISyntaxException) {
            false
        }
    }
}
