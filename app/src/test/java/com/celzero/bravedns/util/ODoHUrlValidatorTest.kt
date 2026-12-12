package com.celzero.bravedns.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ODoHUrlValidatorTest {
    @Test
    fun acceptsValidHttpsProxyUrls() {
        assertTrue(ODoHUrlValidator.isValidHttpsProxyUrl("https://proxy.example/proxy"))
        assertTrue(ODoHUrlValidator.isValidHttpsProxyUrl("https://proxy.example:8443/proxy"))
        assertTrue(
            ODoHUrlValidator.isValidHttpsProxyUrl(
                "https://proxy.example/proxy?upstream=https://resolver.example/dns-query"
            )
        )
    }

    @Test
    fun rejectsInvalidHttpsProxyUrls() {
        assertFalse(ODoHUrlValidator.isValidHttpsProxyUrl("http://proxy.example/proxy"))
        assertFalse(ODoHUrlValidator.isValidHttpsProxyUrl("https://bad host/proxy"))
        assertFalse(ODoHUrlValidator.isValidHttpsProxyUrl("https://proxy.example:abc/proxy"))
        assertFalse(ODoHUrlValidator.isValidHttpsProxyUrl("https://proxy.example:65536/proxy"))
    }
}
