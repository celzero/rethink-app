/*
 * Copyright 2024 RethinkDNS and its authors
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
package com.celzero.bravedns.ui.fragment

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
import com.celzero.bravedns.database.CustomDomain
import com.celzero.bravedns.database.CustomDomainRepository
import com.celzero.bravedns.database.CustomIp
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.util.Constants.Companion.UID_EVERYBODY
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for [RulesImportHelper], plus regression coverage for the hardened
 * [DomainRulesManager] and [IpRulesManager] validation / update invariants.
 */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [ShadowBackend::class])
class RulesImportHelperTest {

    private val mockContext: Context = mockk(relaxed = true)
    private val mockContentResolver: ContentResolver = mockk(relaxed = true)
    private val testUri: Uri = Uri.parse("content://com.test.provider/documents/rules.txt")
    private val globalUid = UID_EVERYBODY

    @Before
    fun setup() {
        every { mockContext.contentResolver } returns mockContentResolver
        every { mockContentResolver.query(any(), any(), any(), any(), any()) } returns null

        // Wrap singletons so DB calls can be stubbed while real parsing/validation executes.
        mockkObject(IpRulesManager)
        mockkObject(DomainRulesManager)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun givenFileContent(content: String) {
        every { mockContentResolver.openInputStream(testUri) } returns
            content.byteInputStream(Charsets.UTF_8)
    }

    private fun givenFileBytes(bytes: ByteArray) {
        every { mockContentResolver.openInputStream(testUri) } returns bytes.inputStream()
    }

    // ═════════════════════════════════════════════════════════════════════════
    // 1. parseFile — stream failures, binary detection, and filename resolution
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun `parseFile returns null when ContentResolver openInputStream returns null`() = runTest {
        every { mockContentResolver.openInputStream(testUri) } returns null
        val result = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.IP)
        assertNull(result)
    }

    @Test
    fun `parseFile returns null on IOException and SecurityException`() = runTest {
        every { mockContentResolver.openInputStream(testUri) } throws java.io.IOException("disk error")
        assertNull(RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.IP))

        every { mockContentResolver.openInputStream(testUri) } throws SecurityException("denied")
        assertNull(RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.DOMAIN))
    }

    @Test
    fun `parseFile flags binary files containing NUL bytes immediately`() = runTest {
        givenFileBytes(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 0x00, 0x0A))
        val result = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.DOMAIN)!!
        assertTrue(result.isBinary)
        assertTrue(result.valid.isEmpty())
        assertEquals(0, result.totalUniqueValid)
    }

    @Test
    fun `parseFile resolves display name from cursor and falls back to URI segment`() = runTest {
        givenFileContent("")
        val fallback = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.IP)!!
        assertEquals("rules.txt", fallback.fileName)

        givenFileContent("")
        val mockCursor = mockk<Cursor>(relaxed = true)
        every { mockContentResolver.query(testUri, null, null, null, null) } returns mockCursor
        every { mockCursor.getColumnIndex(OpenableColumns.DISPLAY_NAME) } returns 0
        every { mockCursor.moveToFirst() } returns true
        every { mockCursor.getString(0) } returns "hosts-blocklist"

        val named = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.DOMAIN)!!
        assertEquals("hosts-blocklist", named.fileName)
    }

    @Test
    fun `parseFile strips UTF-8 BOM on first line`() = runTest {
        givenFileContent("\uFEFF1.1.1.1\n8.8.8.8")
        val result = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.IP)!!
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), result.valid)
        assertEquals(0, result.invalidCount)
    }

    // ═════════════════════════════════════════════════════════════════════════
    // 2. parseFile — IP validation, comments, ports, CIDR, and deduplication
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun `parseFile IP - skips blank lines and full or inline hash and semicolon comments`() = runTest {
        givenFileContent(
            """
            # Spamhaus DROP style list
            ; Semicolon header comment
            
            1.10.16.0/20 ; SBL123456
            8.8.8.8 # Google DNS
               
            [2001:db8::1]:443
            """.trimIndent()
        )
        val result = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.IP)!!
        assertEquals(3, result.valid.size)
        assertEquals("1.10.16.0/20", result.valid[0])
        assertEquals("8.8.8.8", result.valid[1])
        assertEquals("[2001:db8:0:0:0:0:0:1]:443", result.valid[2])
        assertEquals(0, result.invalidCount)
    }

    @Test
    fun `parseFile IP - deduplicates canonically equivalent CIDR and wildcard entries`() = runTest {
        givenFileContent(
            """
            192.168.1.*
            192.168.1.0/24
            1.2.3.4
            1.2.3.4:0
            """.trimIndent()
        )
        val result = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.IP)!!
        assertEquals(listOf("192.168.1.0/24", "1.2.3.4"), result.valid)
        assertEquals(2, result.totalUniqueValid)
        assertEquals(2, result.inFileDuplicates)
        assertEquals(0, result.invalidCount)
    }

    @Test
    fun `parseFile IP - rejects invalid ports and non-CIDR sequential ranges`() = runTest {
        givenFileContent(
            """
            1.2.3.4:8080
            1.2.3.4:abc
            1.2.3.4:99999
            1.1.1.1-55
            *.255.255.255
            """.trimIndent()
        )
        val result = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.IP)!!
        assertEquals(listOf("1.2.3.4:8080"), result.valid)
        assertEquals(4, result.invalidCount)
    }

    @Test
    fun `parseFile IP - counts overlong lines as invalid without crashing`() = runTest {
        val overlong = "1".repeat(5_000)
        givenFileContent("$overlong\n9.9.9.9\r\n")
        val result = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.IP)!!
        assertEquals(listOf("9.9.9.9"), result.valid)
        assertEquals(1, result.invalidCount)
    }

    // ═════════════════════════════════════════════════════════════════════════
    // 3. parseFile — DOMAIN validation, /etc/hosts, wildcards, and bare-IP rejection
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun `parseFile DOMAIN - parses standard hosts lines and skips loopback entries silently`() = runTest {
        givenFileContent(
            """
            # Standard /etc/hosts header
            ! Adblock style comment
            127.0.0.1 localhost localhost.localdomain local
            255.255.255.255 broadcasthost
            ::1 localhost ip6-localhost ip6-loopback
            fe80::1%lo0 localhost
            0.0.0.0 0.0.0.0
            0.0.0.0 ads.example.com
            127.0.0.1 tracker1.org tracker2.org # inline hosts comment
            ::1 ipv6-tracker.net
            """.trimIndent()
        )
        val result = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.DOMAIN)!!
        assertEquals(
            listOf("ads.example.com", "tracker1.org", "tracker2.org", "ipv6-tracker.net"),
            result.valid
        )
        assertEquals(0, result.invalidCount)
    }

    @Test
    fun `parseFile DOMAIN - supports plain domains, wildcards, URLs, and rejects bare IPs`() = runTest {
        givenFileContent(
            """
            Example.COM.
            example.com
            *.sub.example.org
            *.eu
            https://www.github.com/celzero/rethink-app
            test.com/test/path
            1.1.1.1
            0.0.0.0
            *.255.255.255
            https://*.badwildcard.com
            bad,comma.com
            """.trimIndent()
        )
        val result = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.DOMAIN)!!
        assertEquals(
            listOf("example.com", "*.sub.example.org", "*.eu", "github.com", "test.com"),
            result.valid
        )
        assertEquals(1, result.inFileDuplicates) // Example.COM. + example.com
        assertEquals(5, result.invalidCount)     // 1.1.1.1, 0.0.0.0, *.255.255.255, https://*.badwildcard.com, bad,comma.com
    }

    // ═════════════════════════════════════════════════════════════════════════
    // 4. Hardened manager validation & updateDomainRule regression tests
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun `DomainRulesManager validators enforce strict domain and wildcard invariants`() {
        assertFalse(DomainRulesManager.isValidDomain("1.1.1.1"))
        assertFalse(DomainRulesManager.isValidDomain("0.0.0.0"))
        assertFalse(DomainRulesManager.isValidDomain("fe80::1"))
        assertFalse(DomainRulesManager.isValidDomain("example.com:8080"))
        assertFalse(DomainRulesManager.isValidDomain("example.com/path"))
        assertTrue(DomainRulesManager.isValidDomain("sub.example.co.uk"))

        // Wildcard requires explicit "*." prefix and non-numeric TLD
        assertTrue(DomainRulesManager.isWildCardEntry("*.example.com"))
        assertTrue(DomainRulesManager.isWildCardEntry("*.eu"))
        assertFalse(DomainRulesManager.isWildCardEntry("example.com"))
        assertFalse(DomainRulesManager.isWildCardEntry(".example.com"))
        assertFalse(DomainRulesManager.isWildCardEntry("*.255.255.255"))

        // Unschemed URL host extraction
        assertEquals("test.com", DomainRulesManager.extractHost("test.com/test"))
        assertEquals("example.com", DomainRulesManager.extractHost("https://www.Example.com./a/b"))

        // Explicit port check
        assertTrue(IpRulesManager.isValidExplicitPort("1.2.3.4", 0))
        assertTrue(IpRulesManager.isValidExplicitPort("1.2.3.4:443", 443))
        assertFalse(IpRulesManager.isValidExplicitPort("1.2.3.4:abc", 0))
        assertFalse(IpRulesManager.isValidExplicitPort("1.2.3.4:99999", 99999))
    }

    @Test
    fun `DomainRulesManager updateDomainRule preserves metadata and applies TRUST status`() = runTest {
        stopKoin()
        val mockRepo = mockk<CustomDomainRepository>(relaxed = true)
        startKoin {
            modules(module { single { mockRepo } })
        }
        try {
            val prev = CustomDomain(
                "old.example.com",
                globalUid,
                "1.2.3.4",
                DomainRulesManager.DomainType.DOMAIN.id,
                DomainRulesManager.Status.BLOCK.id,
                "wg1",
                "US",
                100L,
                0L,
                1L
            )
            val updatedSlot = slot<CustomDomain>()
            coEvery { mockRepo.update(prev, capture(updatedSlot)) } just Runs

            DomainRulesManager.updateDomainRule(
                d = "New.Example.com.",
                status = DomainRulesManager.Status.TRUST,
                type = DomainRulesManager.DomainType.DOMAIN,
                prevDomain = prev
            )

            assertEquals("new.example.com", updatedSlot.captured.domain)
            assertEquals(DomainRulesManager.Status.TRUST.id, updatedSlot.captured.status)
            assertEquals("1.2.3.4", updatedSlot.captured.ips)
            assertEquals("wg1", updatedSlot.captured.proxyId)
            assertEquals("US", updatedSlot.captured.proxyCC)

            val trustedMapField = DomainRulesManager::class.java.getDeclaredField("trustedMap")
            trustedMapField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val trustedMap = trustedMapField.get(DomainRulesManager) as Map<String, Set<Int>>
            assertEquals(setOf(globalUid), trustedMap["new.example.com"])
        } finally {
            stopKoin()
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    // 5. prepareImportPlan — 40,000 universal threshold & Strict Reject
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun `prepareImportPlan allows upload when existing plus net-new is within 40K`() = runTest {
        val existingDomains = (1..30_000).map { i ->
            CustomDomain("existing-$i.com", globalUid, "", 0, 1, "", "", 0L, 0L, 1L)
        }
        coEvery { DomainRulesManager.getDomainsByUid(globalUid) } returns existingDomains

        // 8,000 overlap with existing + 7,000 net new = 37,000 total (<= 40,000)
        val fileEntries = (1..8_000).map { "existing-$it.com" } + (1..7_000).map { "new-$it.com" }
        val parsed = RulesImportHelper.ParsedFile(
            fileName = "mixed.txt",
            valid = fileEntries,
            invalidCount = 0,
            totalUniqueValid = fileEntries.size
        )

        val plan = RulesImportHelper.prepareImportPlan(parsed, RulesImportHelper.ImportType.DOMAIN, globalUid)
        assertEquals(30_000, plan.existingCount)
        assertEquals(8_000, plan.existingMatchCount)
        assertEquals(7_000, plan.newCount)
        assertEquals(37_000, plan.projectedTotal)
        assertFalse(plan.exceedsLimit)
        assertEquals(0, plan.overflowCount)
    }

    @Test
    fun `prepareImportPlan strictly rejects when existing plus net-new exceeds 40K`() = runTest {
        val existingDomains = (1..30_000).map { i ->
            CustomDomain("existing-$i.com", globalUid, "", 0, 1, "", "", 0L, 0L, 1L)
        }
        coEvery { DomainRulesManager.getDomainsByUid(globalUid) } returns existingDomains

        // 8,000 overlap + 12,000 net new => 42,000 (> 40,000 by 2,000)
        val fileEntries = (1..8_000).map { "existing-$it.com" } + (1..12_000).map { "new-$it.com" }
        val parsed = RulesImportHelper.ParsedFile(
            fileName = "too-many.txt",
            valid = fileEntries,
            invalidCount = 0,
            totalUniqueValid = fileEntries.size
        )

        val plan = RulesImportHelper.prepareImportPlan(parsed, RulesImportHelper.ImportType.DOMAIN, globalUid)
        assertEquals(42_000, plan.projectedTotal)
        assertTrue(plan.exceedsLimit)
        assertEquals(2_000, plan.overflowCount)
    }

    @Test
    fun `parseFile and prepareImportPlan bound retained memory at 40K while strictly rejecting 45K file`() = runTest {
        val content = buildString {
            for (i in 1..45_000) {
                append("host-$i.example.com\n")
            }
        }
        givenFileContent(content)
        coEvery { DomainRulesManager.getDomainsByUid(globalUid) } returns emptyList()

        val parsed = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.DOMAIN)!!
        assertEquals(RulesImportHelper.MAX_UNIVERSAL_RULES, parsed.valid.size)
        assertEquals(45_000, parsed.totalUniqueValid)

        val plan = RulesImportHelper.prepareImportPlan(parsed, RulesImportHelper.ImportType.DOMAIN, globalUid)
        assertEquals(45_000, plan.projectedTotal)
        assertTrue(plan.exceedsLimit)
        assertEquals(5_000, plan.overflowCount)
    }

    // ═════════════════════════════════════════════════════════════════════════
    // 6. importRules — bulk upsert, status overwrite, metadata preservation
    // ═════════════════════════════════════════════════════════════════════════

    @Test
    fun `importRules IP - inserts new, overwrites differing status preserving proxy metadata, skips unchanged`() = runTest {
        val existingBlockWithProxy = IpRulesManager.buildCustomIpRule(
            uid = globalUid,
            normalizedIp = "1.1.1.1",
            port = 0,
            status = IpRulesManager.IpRuleStatus.BLOCK,
            protocol = "TCP",
            proxyId = "wg_01",
            proxyCC = "CH"
        )
        val existingAlreadyBypass = IpRulesManager.buildCustomIpRule(
            uid = globalUid,
            normalizedIp = "8.8.8.8",
            port = 53,
            status = IpRulesManager.IpRuleStatus.BYPASS_UNIVERSAL
        )
        coEvery { IpRulesManager.getRulesByUid(globalUid) } returns
            listOf(existingBlockWithProxy, existingAlreadyBypass)

        val upsertSlot = slot<List<CustomIp>>()
        coEvery { IpRulesManager.bulkUpsertIpRules(capture(upsertSlot)) } just Runs

        val summary = RulesImportHelper.importRules(
            entries = listOf("1.1.1.1", "8.8.8.8:53", "9.9.9.9", "bad-ip"),
            importType = RulesImportHelper.ImportType.IP,
            uid = globalUid,
            ipStatus = IpRulesManager.IpRuleStatus.BYPASS_UNIVERSAL
        )

        assertEquals(1, summary.added)       // 9.9.9.9
        assertEquals(1, summary.updated)     // 1.1.1.1 (BLOCK -> BYPASS_UNIVERSAL)
        assertEquals(1, summary.unchanged)   // 8.8.8.8:53 (already BYPASS_UNIVERSAL)
        assertEquals(1, summary.invalid)     // bad-ip

        val upserted = upsertSlot.captured
        assertEquals(2, upserted.size)
        val updatedRule = upserted.first { it.ipAddress == "1.1.1.1" }
        assertEquals(IpRulesManager.IpRuleStatus.BYPASS_UNIVERSAL.id, updatedRule.status)
        assertEquals("TCP", updatedRule.protocol)
        assertEquals("wg_01", updatedRule.proxyId)
        assertEquals("CH", updatedRule.proxyCC)
    }

    @Test
    fun `importRules DOMAIN - inserts new, overwrites differing status, cleans legacy mixed-case row`() = runTest {
        val existingTrustMixedCase = CustomDomain(
            "LegacyCase.com",
            globalUid,
            "93.184.216.34",
            DomainRulesManager.DomainType.DOMAIN.id,
            DomainRulesManager.Status.TRUST.id,
            "wg_02",
            "DE",
            100L,
            0L,
            1L
        )
        val existingAlreadyBlocked = CustomDomain(
            "already-blocked.com",
            globalUid,
            "",
            DomainRulesManager.DomainType.DOMAIN.id,
            DomainRulesManager.Status.BLOCK.id,
            "",
            "",
            100L,
            0L,
            1L
        )
        coEvery { DomainRulesManager.getDomainsByUid(globalUid) } returns
            listOf(existingTrustMixedCase, existingAlreadyBlocked)

        val deletedSlot = slot<List<CustomDomain>>()
        val upsertSlot = slot<List<CustomDomain>>()
        coEvery { DomainRulesManager.deleteRules(capture(deletedSlot)) } just Runs
        coEvery { DomainRulesManager.bulkUpsertDomains(capture(upsertSlot)) } just Runs

        val summary = RulesImportHelper.importRules(
            entries = listOf("legacycase.com", "already-blocked.com", "*.new-wildcard.org"),
            importType = RulesImportHelper.ImportType.DOMAIN,
            uid = globalUid,
            domainStatus = DomainRulesManager.Status.BLOCK
        )

        assertEquals(1, summary.added)       // *.new-wildcard.org
        assertEquals(1, summary.updated)     // LegacyCase.com -> legacycase.com (TRUST -> BLOCK)
        assertEquals(1, summary.unchanged)   // already-blocked.com
        assertEquals(0, summary.invalid)

        assertEquals(listOf(existingTrustMixedCase), deletedSlot.captured)
        val upserted = upsertSlot.captured
        assertEquals(2, upserted.size)

        val updatedDomain = upserted.first { it.domain == "legacycase.com" }
        assertEquals(DomainRulesManager.Status.BLOCK.id, updatedDomain.status)
        assertEquals("93.184.216.34", updatedDomain.ips)
        assertEquals("wg_02", updatedDomain.proxyId)
        assertEquals("DE", updatedDomain.proxyCC)

        val addedWildcard = upserted.first { it.domain == "*.new-wildcard.org" }
        assertEquals(DomainRulesManager.DomainType.WILDCARD.id, addedWildcard.type)
        assertEquals(DomainRulesManager.Status.BLOCK.id, addedWildcard.status)
    }

    @Test(expected = IllegalStateException::class)
    fun `importRules throws IllegalStateException when universal limit exceeded at commit time`() = runTest {
        val existing = listOf(
            CustomDomain("a.com", globalUid, "", 0, 1, "", "", 0L, 0L, 1L),
            CustomDomain("b.com", globalUid, "", 0, 1, "", "", 0L, 0L, 1L)
        )
        coEvery { DomainRulesManager.getDomainsByUid(globalUid) } returns existing

        RulesImportHelper.importRules(
            entries = listOf("c.com", "d.com"),
            importType = RulesImportHelper.ImportType.DOMAIN,
            uid = globalUid,
            maxAllowed = 3
        )
    }
}
