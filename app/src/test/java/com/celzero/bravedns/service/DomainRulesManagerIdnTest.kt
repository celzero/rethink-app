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
package com.celzero.bravedns.service

import com.celzero.bravedns.service.DomainRulesManager.DomainInputFeedback
import com.celzero.bravedns.service.DomainRulesManager.DomainType
import com.celzero.bravedns.service.DomainRulesManager.DomainValidationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainRulesManagerIdnTest {

    @Test
    fun `ascii domains and wildcards validate without idn conversion`() {
        val plain = DomainRulesManager.validateDomainInput("Example.COM.", DomainType.DOMAIN)
        assertEquals(DomainValidationResult.Valid("example.com", wasIdnConverted = false), plain)
        assertEquals(DomainInputFeedback.None, DomainRulesManager.previewDomainInput("Example.COM.", DomainType.DOMAIN))

        val sub = DomainRulesManager.validateDomainInput("sub.example.co.uk", DomainType.DOMAIN)
        assertEquals(DomainValidationResult.Valid("sub.example.co.uk", wasIdnConverted = false), sub)

        val punycode = DomainRulesManager.validateDomainInput("xn--mnchen-3ya.de", DomainType.DOMAIN)
        assertEquals(DomainValidationResult.Valid("xn--mnchen-3ya.de", wasIdnConverted = false), punycode)

        val wildcard = DomainRulesManager.validateDomainInput("*.example.com", DomainType.WILDCARD)
        assertEquals(DomainValidationResult.Valid("*.example.com", wasIdnConverted = false), wildcard)

        val tldWildcard = DomainRulesManager.validateDomainInput("*.eu", DomainType.WILDCARD)
        assertEquals(DomainValidationResult.Valid("*.eu", wasIdnConverted = false), tldWildcard)

        val punyWildcard = DomainRulesManager.validateDomainInput("*.xn--p1ai", DomainType.WILDCARD)
        assertEquals(DomainValidationResult.Valid("*.xn--p1ai", wasIdnConverted = false), punyWildcard)
    }

    @Test
    fun `non-ascii asterisk lookalikes are rejected with InvalidNonAscii everywhere`() {
        val lookalikeEntries = listOf(
            "\u2217.example.com", // ∗ mathematical asterisk operator
            "\uFF0A.example.com", // ＊ fullwidth asterisk
            "\u204E.example.com", // ⁎ low asterisk
            "\u2731.example.com", // ✱ heavy asterisk
            "\uFE61.example.com", // ﹡ small asterisk
            "\u066D.example.com", // ٭ arabic five pointed star
            "*. \u2217.example.com",
            "https://\u2217.example.com/path"
        )

        for (entry in lookalikeEntries) {
            assertEquals(
                "DOMAIN validation must reject lookalike: $entry",
                DomainValidationResult.InvalidNonAscii,
                DomainRulesManager.validateDomainInput(entry, DomainType.DOMAIN)
            )
            assertEquals(
                "WILDCARD validation must reject lookalike: $entry",
                DomainValidationResult.InvalidNonAscii,
                DomainRulesManager.validateDomainInput(entry, DomainType.WILDCARD)
            )
            assertEquals(
                "Live preview must warn for lookalike: $entry",
                DomainInputFeedback.InvalidNonAscii,
                DomainRulesManager.previewDomainInput(entry, DomainType.DOMAIN)
            )
            assertEquals(
                "Live preview (wildcard) must warn for lookalike: $entry",
                DomainInputFeedback.InvalidNonAscii,
                DomainRulesManager.previewDomainInput(entry, DomainType.WILDCARD)
            )
            assertFalse("isValidDomain must stay strictly ASCII for $entry", DomainRulesManager.isValidDomain(entry))
            assertFalse("isWildCardEntry must stay strictly ASCII for $entry", DomainRulesManager.isWildCardEntry(entry))
            assertNull("extractHost must return null for $entry", DomainRulesManager.extractHost(entry))
        }
    }

    @Test
    fun `non-ascii dot dash and symbol lookalikes are rejected with InvalidNonAscii`() {
        val badNonAscii = listOf(
            "example\u3002com", // 。 ideographic full stop
            "example\uFF0Ecom", // ． fullwidth full stop
            "example\uFF61com", // ｡ halfwidth ideographic full stop
            "*.example\u3002com",
            "ex\u2013ample.com", // – en dash
            "\uD83D\uDE00.com", // 😀 supplementary emoji
            "\uFF45xample.com" // ｅ fullwidth letter
        )

        for (entry in badNonAscii) {
            assertEquals(
                "Expected InvalidNonAscii for $entry",
                DomainValidationResult.InvalidNonAscii,
                DomainRulesManager.validateDomainInput(entry, DomainType.DOMAIN)
            )
            assertEquals(
                "Expected live InvalidNonAscii for $entry",
                DomainInputFeedback.InvalidNonAscii,
                DomainRulesManager.previewDomainInput(entry, DomainType.DOMAIN)
            )
            assertNull(DomainRulesManager.extractHost(entry))
        }
    }

    @Test
    fun `valid IDNs convert to Punycode across plain domains wildcards and URLs`() {
        assertEquals(
            DomainValidationResult.Valid("xn--mnchen-3ya.de", wasIdnConverted = true),
            DomainRulesManager.validateDomainInput("münchen.de", DomainType.DOMAIN)
        )
        assertEquals(
            DomainInputFeedback.IdnConverted("xn--mnchen-3ya.de"),
            DomainRulesManager.previewDomainInput("münchen.de", DomainType.DOMAIN)
        )

        assertEquals(
            DomainValidationResult.Valid("*.xn--mnchen-3ya.de", wasIdnConverted = true),
            DomainRulesManager.validateDomainInput("*.münchen.de", DomainType.WILDCARD)
        )
        assertEquals(
            DomainInputFeedback.IdnConverted("*.xn--mnchen-3ya.de"),
            DomainRulesManager.previewDomainInput("*.münchen.de", DomainType.WILDCARD)
        )

        assertEquals(
            DomainValidationResult.Valid("*.xn--p1ai", wasIdnConverted = true),
            DomainRulesManager.validateDomainInput("*.рф", DomainType.WILDCARD)
        )
        assertEquals(
            DomainValidationResult.Valid("xn--e1afmkfd.xn--p1ai", wasIdnConverted = true),
            DomainRulesManager.validateDomainInput("пример.рф", DomainType.DOMAIN)
        )
        assertEquals(
            DomainValidationResult.Valid("xn--mnchen-3ya.de", wasIdnConverted = true),
            DomainRulesManager.validateDomainInput("https://www.münchen.de/path", DomainType.DOMAIN)
        )
        assertEquals(
            DomainValidationResult.Valid("xn--mnchen-3ya.de", wasIdnConverted = true),
            DomainRulesManager.validateDomainInput("münchen.de/sub/page", DomainType.DOMAIN)
        )

        // ASCII host with Unicode path must validate as plain ASCII without IDN warning
        assertEquals(
            DomainValidationResult.Valid("en.wikipedia.org", wasIdnConverted = false),
            DomainRulesManager.validateDomainInput("https://en.wikipedia.org/wiki/München", DomainType.DOMAIN)
        )
        assertEquals(
            DomainInputFeedback.None,
            DomainRulesManager.previewDomainInput("https://en.wikipedia.org/wiki/München", DomainType.DOMAIN)
        )

        // Direct validators remain strictly ASCII
        assertFalse(DomainRulesManager.isValidDomain("münchen.de"))
        assertFalse(DomainRulesManager.isWildCardEntry("*.münchen.de"))
    }

    @Test
    fun `mid-typing IDN prefix and mismatched wildcard types behave safely`() {
        // Mid-typing a plain IDN label before '.tld' does not show a premature warning
        assertEquals(
            DomainInputFeedback.None,
            DomainRulesManager.previewDomainInput("münchen", DomainType.DOMAIN)
        )
        assertEquals(
            DomainValidationResult.InvalidDomain,
            DomainRulesManager.validateDomainInput("münchen", DomainType.DOMAIN)
        )

        // Plain IDN submitted with WILDCARD selected fails with InvalidWildcard
        assertEquals(
            DomainValidationResult.InvalidWildcard,
            DomainRulesManager.validateDomainInput("münchen.de", DomainType.WILDCARD)
        )
        assertEquals(
            DomainInputFeedback.None,
            DomainRulesManager.previewDomainInput("münchen.de", DomainType.WILDCARD)
        )

        // Wildcard syntax invalidation
        assertFalse(DomainRulesManager.isWildCardEntry("*.-bad.com"))
        assertFalse(DomainRulesManager.isWildCardEntry("*.bad-.com"))
        assertFalse(DomainRulesManager.isWildCardEntry("*.255.255.255"))
    }
}
