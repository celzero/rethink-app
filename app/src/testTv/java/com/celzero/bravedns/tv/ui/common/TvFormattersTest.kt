package com.celzero.bravedns.tv.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test

class TvFormattersTest {
    @Test
    fun formatLinkSpeedConvertsMbpsToGbpsAtOneThousandAndAbove() {
        assertEquals("", formatLinkSpeedMbps(0))
        assertEquals("", formatLinkSpeedMbps(-100))
        assertEquals("500 Mbps", formatLinkSpeedMbps(500))
        assertEquals("999 Mbps", formatLinkSpeedMbps(999))
        assertEquals("1 Gbps", formatLinkSpeedMbps(1_000))
        assertEquals("2.5 Gbps", formatLinkSpeedMbps(2_500))
        assertEquals("10 Gbps", formatLinkSpeedMbps(10_000))
        assertEquals("40 Gbps", formatLinkSpeedMbps(40_000))
    }
}
