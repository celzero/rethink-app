package com.celzero.bravedns.service

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.celzero.bravedns.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationFormatInstrumentedTest {

    @Test
    fun testNotificationTrafficStrings() {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext

        val avgStr = appContext.getString(R.string.logs_card_traffic_stat_avg)
        val maxStr = appContext.getString(R.string.logs_card_traffic_stat_max)

        assertEquals("avg", avgStr)
        assertEquals("max", maxStr)

        val avgTitle = avgStr.replaceFirstChar(Char::titlecase)
        val maxTitle = maxStr.replaceFirstChar(Char::titlecase)

        assertEquals("Avg", avgTitle)
        assertEquals("Max", maxTitle)

        val summary = NotificationTrafficSummary(
            rxP50 = 1000L,
            txP50 = 500L,
            rxP99 = 4000L,
            txP99 = 2000L,
            rxBytes24h = 1000000L,
            txBytes24h = 500000L
        )

        assertEquals(1000L, summary.rxP50)
        assertEquals(4000L, summary.rxP99)
        assertEquals(1000000L, summary.rxBytes24h)
    }
}