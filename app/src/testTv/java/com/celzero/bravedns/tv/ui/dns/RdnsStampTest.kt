package com.celzero.bravedns.tv.ui.dns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RdnsStampTest {
    @Test
    fun extractsBase64StampFromRethinkDnsUrl() {
        assertEquals(
            "1:IAAgAA==",
            extractRdnsStamp("https://max.rethinkdns.com/1:IAAgAA=="),
        )
    }

    @Test
    fun extractsBase32StampFromRethinkDnsHost() {
        assertEquals(
            "1-acaabaa",
            extractRdnsStamp("https://1-acaabaa.max.rethinkdns.com/"),
        )
    }

    @Test
    fun acceptsRawStamps() {
        assertEquals("1:IAAgAA==", extractRdnsStamp(" 1:IAAgAA== "))
        assertEquals("1-acaabaa", extractRdnsStamp("1-acaabaa"))
    }

    @Test
    fun rejectsNonRethinkDnsLinksAndInvalidText() {
        assertNull(extractRdnsStamp("https://example.com/1:IAAgAA=="))
        assertNull(extractRdnsStamp("not a stamp"))
    }
}
