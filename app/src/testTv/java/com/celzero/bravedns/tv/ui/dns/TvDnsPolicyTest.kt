package com.celzero.bravedns.tv.ui.dns

import com.celzero.bravedns.tv.ui.dns.RdnsPlusBlocklistStore.resolveRdnsInitialTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvDnsPolicyTest {
    @Test
    fun endpointSelectionWinsOverStaleDatabaseUnlessEditsArePending() {
        val stored = emptySet<Int>()
        val endpoint = setOf(3, 5)
        assertEquals(endpoint, resolveRdnsInitialTags(stored, endpoint, false, endpoint))
        assertEquals(stored, resolveRdnsInitialTags(stored, endpoint, true, endpoint))
        assertEquals(emptySet<Int>(), resolveRdnsInitialTags(endpoint, emptySet(), false, endpoint))
    }

    @Test
    fun unreadableOrUnrepresentableStampsDoNotClearSelection() {
        assertNull(resolveRdnsInitialTags(setOf(3), null, false, setOf(3)))
        assertNull(resolveRdnsInitialTags(setOf(3), setOf(3, 5), false, setOf(3)))
        assertEquals(setOf(3), resolveRdnsInitialTags(setOf(3), null, true, emptySet()))
    }

    @Test
    fun lockdownMatchesRequestedProxyAndPhoneSentinel() {
        assertFalse(isDnsProxyLockdownConflict(false, "app.package", "External"))
        assertFalse(isDnsProxyLockdownConflict(true, null, "External"))
        assertFalse(isDnsProxyLockdownConflict(true, "", "External"))
        assertFalse(isDnsProxyLockdownConflict(true, "External", "External"))
        assertTrue(isDnsProxyLockdownConflict(true, "app.package", "External"))
    }
}
