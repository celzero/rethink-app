package com.celzero.bravedns.service

import android.graphics.Typeface
import android.text.Spanned
import android.text.style.StyleSpan
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.celzero.bravedns.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class NotificationFormatInstrumentedTest {

    @Test
    fun testNotificationTrafficStrings() {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext

        val lastWindowTpl = appContext.getString(R.string.notif_traffic_last_window)
        val quietTrend = appContext.getString(R.string.notif_traffic_trend_quiet)
        val normalTrend = appContext.getString(R.string.notif_traffic_trend_normal)
        val blockedDeltaTpl = appContext.getString(R.string.notif_traffic_blocked_10m_delta)

        assertTrue(lastWindowTpl.contains("%1\$s") && lastWindowTpl.contains("%2\$s"))
        assertTrue(quietTrend.isNotEmpty())
        assertTrue(normalTrend.isNotEmpty())
        assertTrue(blockedDeltaTpl.contains("%1\$s"))

        val mb = 1024L * 1024L
        val summary = NotificationTrafficSummary(
            rxP50 = 1000L,
            txP50 = 500L,
            rxP99 = 4000L,
            txP99 = 2000L,
            rxBytes24h = 128L * mb,
            txBytes24h = 14L * mb,
            rxBytes10m = (8.4 * mb).toLong(),
            txBytes10m = (1.2 * mb).toLong(),
            avgBytes10m24h = (4.17 * mb).toLong(),
            activeBuckets24h = 12
        )
        val blocked = NotificationBlockedSummary(
            blocked24h = 1_901L,
            allowed24h = 19_221L,
            dnsBlocked24h = 1_804L,
            firewallBlocked24h = 50L,
            blocked10m = 1L
        )

        val formatted = NotificationTrafficFormatter.format(appContext, summary, blocked, Locale.US)
        assertNotNull(formatted)
        formatted!!

        val expectedCollapsed =
            "9% ${appContext.getString(R.string.firewall_status_blocked)} | ↓ 128 MB, ↑ 14 MB"
        val expectedTrend = "▲ 2.3× ${appContext.getString(R.string.logs_card_traffic_stat_avg)}"
        val expected10m =
            "${appContext.getString(R.string.notif_traffic_last_window, "10m", "↓ 8.4 MB, ↑ 1.2 MB")} | $expectedTrend"
        val expected24h =
            appContext.getString(R.string.notif_traffic_last_window, "24h", "↓ 128 MB, ↑ 14 MB")
        val expectedBlockedBase = "${appContext.getString(R.string.lbl_blocked)} (24h): 1.9K (9%)"
        val expectedDns = "1.8K ${appContext.getString(R.string.app_mode_dns)}"
        val expectedFw = "50 ${appContext.getString(R.string.app_mode_firewall)}"
        val expectedDelta = appContext.getString(R.string.notif_traffic_blocked_10m_delta, "1")
        val expectedBlockedLine = "$expectedBlockedBase | $expectedDns, $expectedFw | $expectedDelta"

        assertEquals(expectedCollapsed, formatted.collapsed.toString())
        assertEquals("$expected10m\n$expected24h\n$expectedBlockedLine", formatted.expanded.toString())
        assertEquals("${formatted.collapsed}\n${formatted.expanded}", formatted.dedupKey)
        assertFalse(formatted.collapsed.toString().contains('·'))
        assertFalse(formatted.collapsed.toString().contains('—'))
        assertFalse(formatted.expanded.toString().contains('·'))
        assertFalse(formatted.expanded.toString().contains('—'))

        val spanned = formatted.expanded as Spanned
        val boldSpans = spanned.getSpans(0, spanned.length, StyleSpan::class.java)
            .filter { it.style == Typeface.BOLD }
        assertEquals(10, boldSpans.size)

        val emptyFormatted = NotificationTrafficFormatter.format(
            appContext,
            null,
            NotificationBlockedSummary(0L, 100L, 0L, 0L, 0L),
            Locale.US
        )
        assertNull(emptyFormatted)
    }
}
