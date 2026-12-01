package com.celzero.bravedns.tv.ui.settings

import com.celzero.bravedns.data.BlockFreeDnsItem
import com.celzero.bravedns.data.BlockFreeDnsType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockFreeDnsCatalogTest {

    @Test
    fun odohIdentityIncludesProxyAndResolverWithoutAmbiguity() {
        assertNotEquals(odohCatalogKey("", "one"), odohCatalogKey("", "two"))
        assertNotEquals(odohCatalogKey("ab", "c"), odohCatalogKey("a", "bc"))
        assertEquals(odohCatalogKey("proxy", "resolver"), odohCatalogKey("proxy", "resolver"))
    }

    @Test
    fun legacyProxyOnlySelectionStillMatchesOdohItem() {
        val item = BlockFreeDnsItem(
            key = odohCatalogKey("proxy", "resolver"),
            type = BlockFreeDnsType.ODOH,
            name = "test",
            url = "resolver",
            legacyKeys = setOf(BlockFreeDnsType.legacyOdohKey("proxy")),
        )

        assertTrue(item.matchesSelection(BlockFreeDnsType.legacyOdohKey("proxy")))
        assertTrue(item.matchesSelection(item.key))
    }
}
