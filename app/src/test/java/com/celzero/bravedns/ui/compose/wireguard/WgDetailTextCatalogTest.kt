/* Copyright 2026 RethinkDNS and its authors. Licensed under Apache-2.0. */
package com.celzero.bravedns.ui.compose.wireguard

import org.junit.Assert.assertTrue
import org.junit.Test

class WgDetailTextCatalogTest {

    @Test
    fun `wg detail export and qr text source key exists in catalog`() {
        // RA-20: backport of 3c244b0cf — both export and QR labels reuse this valid catalog key.
        assertTrue(wgTextSources.containsKey("activity_wg_detail:anonymous_49"))
    }
}
