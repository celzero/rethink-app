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
package com.celzero.bravedns.ui.activity

import com.celzero.bravedns.database.ConsoleLog
import com.celzero.bravedns.database.DnsLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ConnIdLogsActivityTest {

    @Test
    fun buildEmailSubject_formatsPrefixCidAndConnectivityTag() {
        assertEquals(
            "[Rethink]: cid-123 [Connectivity]",
            ConnIdLogsActivity.buildEmailSubject("[Rethink]:", "cid-123", "Connectivity"),
        )
        assertEquals(
            "[Rethink] : cid-456 [Connectivity]",
            ConnIdLogsActivity.buildEmailSubject(" [Rethink] : ", "cid-456", "Connectivity"),
        )
    }

    @Test
    fun buildExportFileName_sanitizesCapsAndUsesUtcTimestamp() {
        // 2026-12-24 13:30:05 UTC
        val ts = 1798119005000L
        assertEquals(
            "rethink_conn_a_b_c_20261224_133005.txt",
            ConnIdLogsActivity.buildExportFileName("../a/b:c", ts),
        )
        assertEquals(
            "rethink_conn_unknown_20261224_133005.txt",
            ConnIdLogsActivity.buildExportFileName("  ///...  ", ts),
        )
        val longName = ConnIdLogsActivity.buildExportFileName("a".repeat(80), ts)
        assertEquals("rethink_conn_${"a".repeat(40)}_20261224_133005.txt", longName)
    }

    @Test
    fun formatConnMetadata_outputsCompactFields() {
        val blocked = ConnIdLogsActivity.formatConnMetadata(
            source = "ConnTracker",
            cid = "cid-1",
            appName = "Browser",
            domain = "example.com",
            ip = "93.184.216.34",
            port = 443,
            protocol = 6,
            blocked = true,
            rule = "RULE2",
            proxy = "wg1",
        )
        assertTrue(blocked.contains("source: ConnTracker\n"))
        assertTrue(blocked.contains("cid: cid-1\n"))
        assertTrue(blocked.contains("app: Browser\n"))
        assertTrue(blocked.contains("domain: example.com\n"))
        assertTrue(blocked.contains("ip: 93.184.216.34:443 (TCP)\n"))
        assertTrue(blocked.contains("blocked: true (RULE2)\n"))
        assertTrue(blocked.contains("proxy: wg1\n"))

        val sparse = ConnIdLogsActivity.formatConnMetadata(
            source = "RethinkLog",
            cid = "cid-2",
            appName = "",
            domain = "",
            ip = "1.1.1.1",
            port = 0,
            protocol = 0,
            blocked = false,
            rule = "",
            proxy = "",
        )
        assertTrue(sparse.contains("ip: 1.1.1.1\n"))
        assertFalse(sparse.contains("app:"))
        assertFalse(sparse.contains("domain:"))
        assertFalse(sparse.contains("blocked:"))
        assertFalse(sparse.contains("proxy:"))
    }

    @Test
    fun formatDnsMetadata_prefersResponseIpsAndFallsBackToResponse() {
        val dns = DnsLog().apply {
            appName = "Mail"
            queryStr = "imap.example.com"
            response = "93.184.216.34"
            responseIps = "US:93.184.216.34,US:93.184.216.35"
            serverIP = "1.1.1.1"
            resolver = "dns.example.net"
            status = "COMPLETE"
            isBlocked = true
            blockedReason = "RULE7"
            proxyId = "wg2"
        }
        val text = ConnIdLogsActivity.formatDnsMetadata("cid-9", dns)
        assertTrue(text.contains("source: DnsLog\n"))
        assertTrue(text.contains("cid: cid-9\n"))
        assertTrue(text.contains("app: Mail\n"))
        assertTrue(text.contains("domain: imap.example.com\n"))
        assertTrue(text.contains("ip: US:93.184.216.34,US:93.184.216.35\n"))
        assertTrue(text.contains("resolver: 1.1.1.1\n"))
        assertTrue(text.contains("status: COMPLETE\n"))
        assertTrue(text.contains("blocked: true (RULE7)\n"))
        assertTrue(text.contains("proxy: wg2\n"))

        val fallback = DnsLog().apply {
            queryStr = "a.example"
            response = "203.0.113.1"
            resolver = "dns.example.net"
        }
        val fallbackText = ConnIdLogsActivity.formatDnsMetadata("cid-10", fallback)
        assertTrue(fallbackText.contains("ip: 203.0.113.1\n"))
        assertTrue(fallbackText.contains("resolver: dns.example.net\n"))
    }

    @Test
    fun buildExportContent_includesSectionsAndTruncatesAtMaxBytes() {
        val content = ConnIdLogsActivity.buildExportContent(
            metadataHeader = "cid: cid-7\n",
            goLines = listOf("go line 1\r\ngo line 2"),
            dbLogs = listOf(
                ConsoleLog(1, "I db line", 2L, 1798119005000L),
                ConsoleLog(2, "D undated", 1L, 0L),
            ),
            appVersion = "0.5.9",
        )
        assertTrue(content.startsWith("app_version: 0.5.9\ncid: cid-7\n"))
        assertTrue(content.contains("# live trace\ngo line 1\ngo line 2\n"))
        assertTrue(content.contains("# console logs\n[2026-12-24 13:30:05.000] I db line\nD undated\n"))
        assertFalse(content.contains("\r"))

        val truncated = ConnIdLogsActivity.buildExportContent(
            metadataHeader = "cid: cid-big\n",
            goLines = (1..200).map { "trace line $it " + "x".repeat(40) },
            dbLogs = listOf(ConsoleLog(3, "db line", 1L, 1798119005000L)),
            appVersion = "0.5.9",
            maxBytes = 512L,
        )
        assertTrue(truncated.contains("[truncated]"))
    }

    @Test
    fun writeExportFile_cleansStaleTxtFilesOnlyInsideConnLogsDir() {
        val cacheDir = Files.createTempDirectory("conn_logs_test").toFile()
        try {
            val outsideFile = File(cacheDir, "keep_me.txt").apply { writeText("outside") }
            val exportDir = File(cacheDir, "conn_logs").apply { mkdirs() }
            val staleTxt = File(exportDir, "old.txt").apply { writeText("stale") }
            val otherFile = File(exportDir, "keep.zip").apply { writeText("zip") }

            val written = ConnIdLogsActivity.writeExportFile(cacheDir, "new.txt", "fresh")
            assertTrue(written.exists())
            assertEquals("fresh", written.readText(Charsets.UTF_8))
            assertFalse(staleTxt.exists())
            assertTrue(otherFile.exists())
            assertTrue(outsideFile.exists())
        } finally {
            cacheDir.deleteRecursively()
        }
    }
}
