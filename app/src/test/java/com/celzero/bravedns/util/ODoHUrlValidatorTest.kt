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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ODoHUrlValidatorTest {

    @Test
    fun `proxy and resolver validators reject unescaped IPv6 scope separator and accept percent-25`() {
        assertFalse(ODoHUrlValidator.isValidHttpsProxyUrl("https://[fe80::1%wlan0]:443"))
        assertFalse(ODoHUrlValidator.isValidHttpsResolverUrl("https://[fe80::1%wlan0]:443/dns-query"))

        assertTrue(ODoHUrlValidator.isValidHttpsProxyUrl("https://[fe80::1%25wlan0]:443"))
        assertTrue(ODoHUrlValidator.isValidHttpsResolverUrl("https://[fe80::1%25wlan0]:443/dns-query"))
        assertTrue(ODoHUrlValidator.isValidHttpsResolverUrl("https://odoh.example.com/dns-query"))
    }
}
