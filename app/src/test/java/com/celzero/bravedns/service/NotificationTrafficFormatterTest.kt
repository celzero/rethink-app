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

import android.content.Context
import android.graphics.Typeface
import android.text.Spanned
import android.text.style.StyleSpan
import androidx.test.core.app.ApplicationProvider
import com.celzero.bravedns.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationTrafficFormatterTest {

    private val templates = NotificationTrafficFormatter.Templates(
        lastWindow = "Last %1\$s: %2\$s",
        trendQuiet = "Quiet",
        trendNormal = "Normal",
        avgLabel = "avg",
        blockedLabel = "Blocked",
        blockedLower = "blocked",
        dnsLabel = "DNS",
        firewallLabel = "Firewall",
        blocked10mDelta = "%1\$s in last 10m"
    )

    private fun boldSubstrings(cs: CharSequence): List<String> {
        val spanned = cs as? Spanned ?: return emptyList()
        return spanned.getSpans(0, spanned.length, StyleSpan::class.java)
            .filter { it.style == Typeface.BOLD }
            .sortedBy { spanned.getSpanStart(it) }
            .map { spanned.subSequence(spanned.getSpanStart(it), spanned.getSpanEnd(it)).toString() }
    }

    @Test
    fun `formatBytes uses spaced IEC units and clean rounding boundaries`() {
        assertEquals("0 B", NotificationTrafficFormatter.formatBytes(-5L, Locale.US))
        assertEquals("0 B", NotificationTrafficFormatter.formatBytes(0L, Locale.US))
        assertEquals("512 B", NotificationTrafficFormatter.formatBytes(512L, Locale.US))
        assertEquals("12 KB", NotificationTrafficFormatter.formatBytes(12L * 1024L, Locale.US))
        assertEquals(
            "1.0 MB",
            NotificationTrafficFormatter.formatBytes((1023.5 * 1024.0).toLong(), Locale.US)
        )
        assertEquals(
            "1.5 MB",
            NotificationTrafficFormatter.formatBytes((1.5 * 1024.0 * 1024.0).toLong(), Locale.US)
        )
        assertEquals(
            "128 MB",
            NotificationTrafficFormatter.formatBytes(128L * 1024L * 1024L, Locale.US)
        )
        assertEquals(
            "1.0 GB",
            NotificationTrafficFormatter.formatBytes((1023.5 * 1024.0 * 1024.0).toLong(), Locale.US)
        )
        assertEquals(
            "1.5 GB",
            NotificationTrafficFormatter.formatBytes((1.5 * 1024.0 * 1024.0 * 1024.0).toLong(), Locale.US)
        )
        assertEquals(
            "2.0 TB",
            NotificationTrafficFormatter.formatBytes(2L * 1024L * 1024L * 1024L * 1024L, Locale.US)
        )
    }

    @Test
    fun `formatCount formats compact K, M, and B counts cleanly`() {
        assertEquals("0", NotificationTrafficFormatter.formatCount(-5L, Locale.US))
        assertEquals("0", NotificationTrafficFormatter.formatCount(0L, Locale.US))
        assertEquals("50", NotificationTrafficFormatter.formatCount(50L, Locale.US))
        assertEquals("999", NotificationTrafficFormatter.formatCount(999L, Locale.US))
        assertEquals("1K", NotificationTrafficFormatter.formatCount(1_000L, Locale.US))
        assertEquals("1.8K", NotificationTrafficFormatter.formatCount(1_804L, Locale.US))
        assertEquals("1.9K", NotificationTrafficFormatter.formatCount(1_901L, Locale.US))
        assertEquals("10K", NotificationTrafficFormatter.formatCount(9_950L, Locale.US))
        assertEquals("12K", NotificationTrafficFormatter.formatCount(12_400L, Locale.US))
        assertEquals("1M", NotificationTrafficFormatter.formatCount(999_500L, Locale.US))
        assertEquals("1.3M", NotificationTrafficFormatter.formatCount(1_250_000L, Locale.US))
        assertEquals("1B", NotificationTrafficFormatter.formatCount(1_000_000_000L, Locale.US))
    }

    @Test
    fun `formatPercent and formatMultiplier clamp edge ratios cleanly`() {
        assertNull(NotificationTrafficFormatter.formatPercent(0L, 100L, Locale.US))
        assertNull(NotificationTrafficFormatter.formatPercent(10L, 0L, Locale.US))
        assertEquals("18%", NotificationTrafficFormatter.formatPercent(42L, 192L, Locale.US))
        assertEquals("1%", NotificationTrafficFormatter.formatPercent(1L, 10_000L, Locale.US))
        assertEquals("99%", NotificationTrafficFormatter.formatPercent(10_000L, 1L, Locale.US))

        assertEquals("2.3×", NotificationTrafficFormatter.formatMultiplier(2.34, Locale.US))
        assertEquals("10×", NotificationTrafficFormatter.formatMultiplier(9.96, Locale.US))
        assertEquals("99+×", NotificationTrafficFormatter.formatMultiplier(120.0, Locale.US))
    }

    @Test
    fun `formatTemplates renders Option 1 + Option 3 busy trend, compact counts, layer split, and 10m delta`() {
        val mb = 1024L * 1024L
        val summary = NotificationTrafficSummary(
            rxP50 = 0L,
            txP50 = 0L,
            rxP99 = 0L,
            txP99 = 0L,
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
        val result = NotificationTrafficFormatter.formatTemplates(
            templates = templates,
            summary = summary,
            blockedSummary = blocked,
            locale = Locale.US
        )!!

        assertEquals("9% blocked | ↑ 14 MB, ↓ 128 MB", result.collapsed.toString())
        assertEquals(listOf("9%", "14 MB", "128 MB"), boldSubstrings(result.collapsed))

        assertEquals(
            "Last 10m: ↑ 1.2 MB, ↓ 8.4 MB | ▲ 2.3× avg\n" +
                "Last 24h: ↑ 14 MB, ↓ 128 MB\n" +
                "Blocked (24h): 1.9K (9%) | 1.8K DNS, 50 Firewall | 1 in last 10m",
            result.expanded.toString()
        )
        assertEquals(
            listOf(
                "1.2 MB", "8.4 MB", "2.3×",
                "14 MB", "128 MB",
                "1.9K", "9%", "1.8K", "50", "1"
            ),
            boldSubstrings(result.expanded)
        )
        assertFalse(result.dedupKey.contains('·'))
        assertFalse(result.dedupKey.contains('—'))
        assertEquals("${result.collapsed}\n${result.expanded}", result.dedupKey)
    }

    @Test
    fun `formatTemplates handles quiet, low-activity quiet, normal, warmup, and sub-100KB guard`() {
        val mb = 1024L * 1024L
        val kb = 1024L

        // Zero 10m bytes -> "Last 10m: Quiet"
        val zero10m = NotificationTrafficFormatter.formatTemplates(
            templates,
            NotificationTrafficSummary(
                0, 0, 0, 0,
                rxBytes24h = 50L * mb,
                txBytes24h = 10L * mb,
                rxBytes10m = 0L,
                txBytes10m = 0L,
                avgBytes10m24h = 5L * mb,
                activeBuckets24h = 6
            ),
            blockedSummary = null,
            locale = Locale.US
        )!!
        assertEquals("Last 24h: ↑ 10 MB, ↓ 50 MB", zero10m.collapsed.toString())
        assertEquals(
            "Last 10m: Quiet\nLast 24h: ↑ 10 MB, ↓ 50 MB",
            zero10m.expanded.toString()
        )
        assertEquals(listOf("Quiet", "10 MB", "50 MB"), boldSubstrings(zero10m.expanded))

        // ratio <= 0.4 -> "| Quiet" (unbolded cue)
        val quietRatio = NotificationTrafficFormatter.formatTemplates(
            templates,
            NotificationTrafficSummary(
                0, 0, 0, 0,
                rxBytes24h = 50L * mb,
                txBytes24h = 10L * mb,
                rxBytes10m = 120L * kb,
                txBytes10m = 18L * kb,
                avgBytes10m24h = 1L * mb,
                activeBuckets24h = 6
            ),
            blockedSummary = null,
            locale = Locale.US
        )!!
        assertEquals(
            "Last 10m: ↑ 18 KB, ↓ 120 KB | Quiet\nLast 24h: ↑ 10 MB, ↓ 50 MB",
            quietRatio.expanded.toString()
        )
        assertEquals(listOf("18 KB", "120 KB", "10 MB", "50 MB"), boldSubstrings(quietRatio.expanded))

        // 0.4 < ratio < 1.5 -> "| Normal"
        val normalRatio = NotificationTrafficFormatter.formatTemplates(
            templates,
            NotificationTrafficSummary(
                0, 0, 0, 0,
                rxBytes24h = 50L * mb,
                txBytes24h = 10L * mb,
                rxBytes10m = (2.4 * mb).toLong(),
                txBytes10m = 380L * kb,
                avgBytes10m24h = (2.5 * mb).toLong(),
                activeBuckets24h = 6
            ),
            blockedSummary = null,
            locale = Locale.US
        )!!
        assertEquals(
            "Last 10m: ↑ 380 KB, ↓ 2.4 MB | Normal\nLast 24h: ↑ 10 MB, ↓ 50 MB",
            normalRatio.expanded.toString()
        )

        // < 3 active buckets -> omits trend cue during warmup
        val warmup = NotificationTrafficFormatter.formatTemplates(
            templates,
            NotificationTrafficSummary(
                0, 0, 0, 0,
                rxBytes24h = 8L * mb,
                txBytes24h = 2L * mb,
                rxBytes10m = 5L * mb,
                txBytes10m = 1L * mb,
                avgBytes10m24h = 3L * mb,
                activeBuckets24h = 2
            ),
            blockedSummary = null,
            locale = Locale.US
        )!!
        assertEquals(
            "Last 10m: ↑ 1.0 MB, ↓ 5.0 MB\nLast 24h: ↑ 2.0 MB, ↓ 8.0 MB",
            warmup.expanded.toString()
        )

        // total10m < 100 KB even when ratio >= 1.5 -> suppresses "▲ ... avg" noise
        val tinySpike = NotificationTrafficFormatter.formatTemplates(
            templates,
            NotificationTrafficSummary(
                0, 0, 0, 0,
                rxBytes24h = 200L * kb,
                txBytes24h = 40L * kb,
                rxBytes10m = 80L * kb,
                txBytes10m = 10L * kb,
                avgBytes10m24h = 20L * kb,
                activeBuckets24h = 5
            ),
            blockedSummary = null,
            locale = Locale.US
        )!!
        assertEquals(
            "Last 10m: ↑ 10 KB, ↓ 80 KB | Normal\nLast 24h: ↑ 40 KB, ↓ 200 KB",
            tinySpike.expanded.toString()
        )
    }

    @Test
    fun `formatTemplates handles single-layer blocks, zero allowed, zero blocked, blocked-only, and empty`() {
        val mb = 1024L * 1024L
        val summary = NotificationTrafficSummary(
            0, 0, 0, 0,
            rxBytes24h = 10L * mb,
            txBytes24h = 2L * mb,
            rxBytes10m = 1L * mb,
            txBytes10m = 256L * 1024L,
            avgBytes10m24h = 1L * mb,
            activeBuckets24h = 4
        )

        // DNS-only, allowed24h == 0, blocked10m == 0 -> omits %, Firewall, and 10m delta; collapsed uses count
        val dnsOnlyNoAllowed = NotificationTrafficFormatter.formatTemplates(
            templates,
            summary,
            NotificationBlockedSummary(
                blocked24h = 1_500L,
                allowed24h = 0L,
                dnsBlocked24h = 1_500L,
                firewallBlocked24h = 0L,
                blocked10m = 0L
            ),
            locale = Locale.US
        )!!
        assertEquals("1.5K blocked | ↑ 2.0 MB, ↓ 10 MB", dnsOnlyNoAllowed.collapsed.toString())
        assertTrue(dnsOnlyNoAllowed.expanded.toString().endsWith("\nBlocked (24h): 1.5K | 1.5K DNS"))

        // Firewall-only with allowed > 0
        val fwOnly = NotificationTrafficFormatter.formatTemplates(
            templates,
            summary,
            NotificationBlockedSummary(
                blocked24h = 5L,
                allowed24h = 45L,
                dnsBlocked24h = 0L,
                firewallBlocked24h = 5L,
                blocked10m = 2L
            ),
            locale = Locale.US
        )!!
        assertEquals("10% blocked | ↑ 2.0 MB, ↓ 10 MB", fwOnly.collapsed.toString())
        assertTrue(fwOnly.expanded.toString().endsWith("\nBlocked (24h): 5 (10%) | 5 Firewall | 2 in last 10m"))

        // blocked24h == 0 -> collapsed keeps Last 24h, expanded shows Blocked (24h): 0
        val zeroBlocked = NotificationTrafficFormatter.formatTemplates(
            templates,
            summary,
            NotificationBlockedSummary(0L, 100L, 0L, 0L, 0L),
            locale = Locale.US
        )!!
        assertEquals("Last 24h: ↑ 2.0 MB, ↓ 10 MB", zeroBlocked.collapsed.toString())
        assertTrue(zeroBlocked.expanded.toString().endsWith("\nBlocked (24h): 0"))

        // no traffic yet, blocked > 0 -> falls back to Blocked (24h) line
        val blockedOnly = NotificationTrafficFormatter.formatTemplates(
            templates,
            summary = null,
            blockedSummary = NotificationBlockedSummary(7L, 21L, 7L, 0L, 3L),
            locale = Locale.US
        )!!
        assertEquals("Blocked (24h): 7 (25%) | 7 DNS | 3 in last 10m", blockedOnly.collapsed.toString())
        assertEquals(blockedOnly.collapsed.toString(), blockedOnly.expanded.toString())
        assertEquals(listOf("7", "25%", "7", "3"), boldSubstrings(blockedOnly.collapsed))

        // no traffic and blocked null or zero -> returns null
        assertNull(NotificationTrafficFormatter.formatTemplates(templates, null, null, Locale.US))
        assertNull(
            NotificationTrafficFormatter.formatTemplates(
                templates,
                null,
                NotificationBlockedSummary(0L, 50L, 0L, 0L, 0L),
                Locale.US
            )
        )
    }

    @Test
    fun `formatTemplates bolds reordered placeholders and identical values accurately`() {
        val mb = 1024L * 1024L
        val reordered = templates.copy(
            lastWindow = "%2\$s :%1\$s"
        )
        val result = NotificationTrafficFormatter.formatTemplates(
            templates = reordered,
            summary = NotificationTrafficSummary(
                0, 0, 0, 0,
                rxBytes24h = 12L * mb,
                txBytes24h = 12L * mb,
                rxBytes10m = 12L * mb,
                txBytes10m = 12L * mb,
                avgBytes10m24h = 12L * mb,
                activeBuckets24h = 1
            ),
            blockedSummary = null,
            locale = Locale.US
        )!!
        assertEquals("↑ 12 MB, ↓ 12 MB :24h", result.collapsed.toString())
        assertEquals(listOf("12 MB", "12 MB"), boldSubstrings(result.collapsed))
        assertEquals(listOf("12 MB", "12 MB", "12 MB", "12 MB"), boldSubstrings(result.expanded))
    }

    @Test
    fun `format loads real Android string resources without middle dots or em-dashes`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val mb = 1024L * 1024L
        val summary = NotificationTrafficSummary(
            0, 0, 0, 0,
            rxBytes24h = 128L * mb,
            txBytes24h = 14L * mb,
            rxBytes10m = (8.4 * mb).toLong(),
            txBytes10m = (1.2 * mb).toLong(),
            avgBytes10m24h = (4.17 * mb).toLong(),
            activeBuckets24h = 12
        )
        val blocked = NotificationBlockedSummary(1_901L, 19_221L, 1_804L, 50L, 1L)
        val formatted = NotificationTrafficFormatter.format(context, summary, blocked, Locale.US)
        assertNotNull(formatted)
        formatted!!
        assertEquals(
            "9% blocked | ↑ 14 MB, ↓ 128 MB",
            formatted.collapsed.toString()
        )
        assertEquals(
            "Last 10m: ↑ 1.2 MB, ↓ 8.4 MB | ▲ 2.3× avg\n" +
                "Last 24h: ↑ 14 MB, ↓ 128 MB\n" +
                "Blocked (24h): 1.9K (9%) | 1.8K DNS, 50 Firewall | 1 in last 10m",
            formatted.expanded.toString()
        )
        assertFalse(formatted.collapsed.toString().contains('·'))
        assertFalse(formatted.collapsed.toString().contains('—'))
        assertFalse(formatted.expanded.toString().contains('·'))
        assertFalse(formatted.expanded.toString().contains('—'))
    }
}
