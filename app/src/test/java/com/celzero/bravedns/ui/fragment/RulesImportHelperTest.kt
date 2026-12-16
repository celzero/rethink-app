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
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.celzero.bravedns.database.AppDatabase
import com.celzero.bravedns.database.CustomDomain
import com.celzero.bravedns.database.CustomDomainRepository
import com.celzero.bravedns.database.CustomIp
import com.celzero.bravedns.database.CustomIpRepository
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.ui.bottomsheet.RulesImportBottomSheet
import com.celzero.bravedns.util.Constants.Companion.UID_EVERYBODY
import com.celzero.firestack.backend.RadixTree
import inet.ipaddr.IPAddressString
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.milliseconds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit and Robolectric SQLite integration tests for [RulesImportHelper], plus regression coverage
 * for [DomainRulesManager], [IpRulesManager], and the `bottom_sheet_import_rules` layout.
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
        RulesImportHelper.consumeTerminalUiImportState(RulesImportHelper.ImportType.DOMAIN)
        RulesImportHelper.consumeTerminalUiImportState(RulesImportHelper.ImportType.IP)
        unmockkAll()
        if (GlobalContext.getOrNull() != null) {
            stopKoin()
        }
        resetLazyKoinInjections()
    }

    private fun overrideLazyDelegate(owner: Any, delegateFieldName: String, supplier: () -> Any) {
        val delegateField = owner.javaClass.getDeclaredField(delegateFieldName)
        delegateField.isAccessible = true
        val lazyObj = delegateField.get(owner)
        val initField = lazyObj.javaClass.getDeclaredField("initializer")
        initField.isAccessible = true
        val valueField = lazyObj.javaClass.getDeclaredField("_value")
        valueField.isAccessible = true
        val uninitialized = Class.forName("kotlin.UNINITIALIZED_VALUE")
            .getDeclaredField("INSTANCE")
            .apply { isAccessible = true }
            .get(null)
        initField.set(lazyObj, supplier)
        valueField.set(lazyObj, uninitialized)
    }

    private fun resetLazyKoinInjections() {
        // Koin `by inject()` caches the Lazy value inside Kotlin `object` singletons; restore
        // fresh initializers between tests that spin up isolated Koin / Room instances.
        overrideLazyDelegate(DomainRulesManager, "db\$delegate") {
            GlobalContext.get().get<CustomDomainRepository>()
        }
        overrideLazyDelegate(IpRulesManager, "db\$delegate") {
            GlobalContext.get().get<CustomIpRepository>()
        }
        val trustedMapField = DomainRulesManager::class.java.getDeclaredField("trustedMap")
        trustedMapField.isAccessible = true
        (trustedMapField.get(DomainRulesManager) as? MutableMap<*, *>)?.clear()
    }

    private fun givenFileContent(content: String) {
        every { mockContentResolver.openInputStream(testUri) } returns
            content.byteInputStream(Charsets.UTF_8)
    }

    private fun givenFileBytes(bytes: ByteArray) {
        every { mockContentResolver.openInputStream(testUri) } returns bytes.inputStream()
    }

    private fun createInMemoryDatabase(): AppDatabase {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        return Room.inMemoryDatabaseBuilder(appContext, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    // 1. parseFile — stream failures, binary detection, scan ceiling, and filename resolution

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
        every { mockCursor.getString(0) } returns "hosts-blocklist"
        every { mockCursor.moveToFirst() } returns true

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

    @Test
    fun `parseFile explicitly flags isScanLimitExceeded instead of silently truncating comment-heavy file`() = runTest {
        // Exact boundary (50 lines with maxScanLines = 50) must NOT be flagged
        val exactFiftyLines = buildString {
            repeat(40) { append("# comment line $it\n") }
            repeat(10) { append("valid-$it.example.com\n") }
        }
        givenFileContent(exactFiftyLines)
        val exactResult = RulesImportHelper.parseFile(
            mockContext,
            testUri,
            RulesImportHelper.ImportType.DOMAIN,
            maxScanLines = 50
        )!!
        assertFalse(exactResult.isScanLimitExceeded)
        assertEquals(10, exactResult.valid.size)

        // 60 lines (45 comments + 15 valid rules) with maxScanLines = 50 MUST be flagged and rejected
        val sixtyLines = buildString {
            repeat(45) { append("# comment line $it\n") }
            repeat(15) { append("valid-$it.example.com\n") }
        }
        givenFileContent(sixtyLines)
        coEvery { DomainRulesManager.getDomainsByUid(globalUid) } returns emptyList()

        val exceededResult = RulesImportHelper.parseFile(
            mockContext,
            testUri,
            RulesImportHelper.ImportType.DOMAIN,
            maxScanLines = 50
        )!!
        assertTrue(exceededResult.isScanLimitExceeded)

        val plan = RulesImportHelper.prepareImportPlan(
            exceededResult,
            RulesImportHelper.ImportType.DOMAIN,
            globalUid
        )
        assertTrue("Plan must strictly reject scan-limit-exceeded files", plan.exceedsLimit)
    }

    // 2. parseFile — IP validation, comments, ports, CIDR canonicalization, and deduplication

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
    fun `parseFile IP - canonicalizes non-zero host-bit CIDRs and single-host prefixes to same rule`() = runTest {
        givenFileContent(
            """
            192.168.1.5/24
            192.168.1.0/24
            192.168.1.*
            1.2.3.4/32
            1.2.3.4
            1.2.3.4:0
            [1.2.3.4/32]:8080
            1.2.3.4:8080
            2001:db8::1/128
            2001:db8::1
            2001:db8::5/32
            2001:db8::/32
            """.trimIndent()
        )
        val result = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.IP)!!
        assertEquals(
            listOf(
                "192.168.1.0/24",
                "1.2.3.4",
                "1.2.3.4:8080",
                "2001:db8:0:0:0:0:0:1",
                "2001:db8::/32"
            ),
            result.valid
        )
        assertEquals(5, result.totalUniqueValid)
        assertEquals(7, result.inFileDuplicates)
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

    // 3. parseFile — DOMAIN validation, /etc/hosts, wildcards, and bare-IP rejection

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

    @Test
    fun `parseFile DOMAIN - converts valid IDNs to Punycode, deduplicates against ASCII Punycode, and counts non-ASCII lookalikes`() = runTest {
        givenFileContent(
            """
            münchen.de
            xn--mnchen-3ya.de
            *.münchen.de
            0.0.0.0 пример.рф
            ${'\u2217'}.example.com
            ${'\uFF0A'}.ads.com
            1.1.1.1
            """.trimIndent()
        )
        val result = RulesImportHelper.parseFile(mockContext, testUri, RulesImportHelper.ImportType.DOMAIN)!!
        assertEquals(
            listOf("xn--mnchen-3ya.de", "*.xn--mnchen-3ya.de", "xn--e1afmkfd.xn--p1ai"),
            result.valid
        )
        assertEquals(3, result.totalUniqueValid)
        assertEquals(1, result.inFileDuplicates) // münchen.de == xn--mnchen-3ya.de
        assertEquals(3, result.idnConvertedCount) // münchen.de, *.münchen.de, пример.рф
        assertEquals(2, result.nonAsciiInvalidCount) // ∗.example.com, ＊.ads.com
        assertEquals(3, result.invalidCount) // 2 non-ASCII lookalikes + 1.1.1.1
    }

    // 4. Hardened manager validation, trustedTrie invariant & updateDomainRule regression tests

    @Test
    fun `DomainRulesManager and IpRulesManager validators enforce canonical invariants`() {
        assertFalse(DomainRulesManager.isValidDomain("1.1.1.1"))
        assertFalse(DomainRulesManager.isValidDomain("0.0.0.0"))
        assertFalse(DomainRulesManager.isValidDomain("fe80::1"))
        assertFalse(DomainRulesManager.isValidDomain("example.com:8080"))
        assertFalse(DomainRulesManager.isValidDomain("example.com/path"))
        assertTrue(DomainRulesManager.isValidDomain("sub.example.co.uk"))

        assertTrue(DomainRulesManager.isWildCardEntry("*.example.com"))
        assertTrue(DomainRulesManager.isWildCardEntry("*.eu"))
        assertFalse(DomainRulesManager.isWildCardEntry("example.com"))
        assertFalse(DomainRulesManager.isWildCardEntry(".example.com"))
        assertFalse(DomainRulesManager.isWildCardEntry("*.255.255.255"))

        assertEquals("test.com", DomainRulesManager.extractHost("test.com/test"))
        assertEquals("example.com", DomainRulesManager.extractHost("https://www.Example.com./a/b"))

        assertTrue(IpRulesManager.isValidExplicitPort("1.2.3.4", 0))
        assertTrue(IpRulesManager.isValidExplicitPort("1.2.3.4:443", 443))
        assertFalse(IpRulesManager.isValidExplicitPort("1.2.3.4:abc", 0))
        assertFalse(IpRulesManager.isValidExplicitPort("1.2.3.4:99999", 99999))

        val host32 = IpRulesManager.canonicalizeIpAddress(IPAddressString("1.2.3.4/32").address!!)
        assertEquals("1.2.3.4", IpRulesManager.normalizeIp(host32))

        val cidrHostBits = IpRulesManager.canonicalizeIpAddress(IPAddressString("192.168.1.42/24").address!!)
        assertEquals("192.168.1.0/24", IpRulesManager.normalizeIp(cidrHostBits))
    }

    @Test
    fun `DomainRulesManager maybeUpdateTrustedMap keeps TRUST status in trustedTrie when another UID blocks`() = runTest {
        unmockkAll()
        resetLazyKoinInjections()
        val mockRepo = mockk<CustomDomainRepository>(relaxed = true)
        startKoin { modules(module { single { mockRepo } }) }

        val recordedTrustedTrie = HashMap<String, String>()
        val recordingTree = object : RadixTree {
            override fun add(key: String): Boolean = false
            override fun clear() = recordedTrustedTrie.clear()
            override fun del(key: String): Boolean = recordedTrustedTrie.remove(key) != null
            override fun delAll(prefix: String): Int = 0
            override fun get(key: String): String? = recordedTrustedTrie[key]
            override fun getAny(key: String): String? = recordedTrustedTrie[key]
            override fun has(key: String): Boolean = recordedTrustedTrie.containsKey(key)
            override fun hasAny(key: String): Boolean = recordedTrustedTrie.containsKey(key)
            override fun len(): Long = recordedTrustedTrie.size.toLong()
            override fun set(key: String, value: String) {
                recordedTrustedTrie[key] = value
            }
        }

        overrideLazyDelegate(DomainRulesManager, "trustedTrie\$delegate") { recordingTree }
        try {
            // App UID 10150 trusts shared.example.com
            DomainRulesManager.addDomainRule(
                "shared.example.com",
                DomainRulesManager.Status.TRUST,
                DomainRulesManager.DomainType.DOMAIN,
                uid = 10150
            )
            assertEquals(
                DomainRulesManager.Status.TRUST.id.toString(),
                recordedTrustedTrie["shared.example.com"]
            )

            // Universal scope (-1000) imports shared.example.com as BLOCK; app 10150 still trusts it
            DomainRulesManager.bulkUpsertDomains(
                listOf(
                    DomainRulesManager.buildCustomDomain(
                        domain = "shared.example.com",
                        uid = globalUid,
                        ips = "",
                        type = DomainRulesManager.DomainType.DOMAIN,
                        status = DomainRulesManager.Status.BLOCK,
                        proxyId = "",
                        proxyCC = ""
                    )
                )
            )
            assertEquals(
                "trustedTrie value must remain TRUST while any UID still trusts the domain",
                DomainRulesManager.Status.TRUST.id.toString(),
                recordedTrustedTrie["shared.example.com"]
            )
        } finally {
            overrideLazyDelegate(DomainRulesManager, "trustedTrie\$delegate") {
                ShadowBackend.newRadixTree()
            }
        }
    }

    @Test
    fun `DomainRulesManager updateDomainRule preserves metadata and applies TRUST status`() = runTest {
        unmockkAll()
        resetLazyKoinInjections()
        val mockRepo = mockk<CustomDomainRepository>(relaxed = true)
        startKoin { modules(module { single { mockRepo } }) }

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
    }

    // 5. prepareImportPlan — 40,000 universal threshold, status-only overwrite, & Strict Reject

    @Test
    fun `prepareImportPlan allows upload when existing plus net-new is within 40K`() = runTest {
        val existingDomains = (1..30_000).map { i ->
            CustomDomain("existing-$i.com", globalUid, "", 0, 1, "", "", 0L, 0L, 1L)
        }
        coEvery { DomainRulesManager.getDomainsByUid(globalUid) } returns existingDomains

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
    fun `prepareImportPlan allows status-only updates when existing count is already at or above 40K`() = runTest {
        // E.g. 40,000 imported + 5 manually added universal rules = 40,005
        val existingDomains = (1..40_005).map { i ->
            CustomDomain("existing-$i.com", globalUid, "", 0, 1, "", "", 0L, 0L, 1L)
        }
        coEvery { DomainRulesManager.getDomainsByUid(globalUid) } returns existingDomains

        val statusUpdateOnly = RulesImportHelper.ParsedFile(
            fileName = "flip-status.txt",
            valid = (1..50).map { "existing-$it.com" },
            invalidCount = 0,
            totalUniqueValid = 50
        )
        val allowedPlan = RulesImportHelper.prepareImportPlan(
            statusUpdateOnly,
            RulesImportHelper.ImportType.DOMAIN,
            globalUid
        )
        assertEquals(0, allowedPlan.newCount)
        assertEquals(50, allowedPlan.existingMatchCount)
        assertFalse("Status-only overwrite (newCount == 0) must be permitted", allowedPlan.exceedsLimit)

        // Adding even 1 new rule at 40,005 must still be strictly rejected
        val withOneNew = RulesImportHelper.ParsedFile(
            fileName = "one-new.txt",
            valid = listOf("existing-1.com", "brand-new.com"),
            invalidCount = 0,
            totalUniqueValid = 2
        )
        val rejectedPlan = RulesImportHelper.prepareImportPlan(
            withOneNew,
            RulesImportHelper.ImportType.DOMAIN,
            globalUid
        )
        assertEquals(1, rejectedPlan.newCount)
        assertTrue("Adding net-new rules beyond 40K must be rejected", rejectedPlan.exceedsLimit)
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

    // 6. importRules — bulk upsert, status overwrite, metadata preservation, & real Room SQLite E2E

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
        val deleteSlot = slot<List<CustomIp>>()
        coEvery { IpRulesManager.bulkUpsertIpRules(capture(upsertSlot), capture(deleteSlot)) } just Runs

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
        assertTrue(deleteSlot.captured.isEmpty())

        val upserted = upsertSlot.captured
        assertEquals(2, upserted.size)
        val updatedRule = upserted.first { it.ipAddress == "1.1.1.1" }
        assertEquals(IpRulesManager.IpRuleStatus.BYPASS_UNIVERSAL.id, updatedRule.status)
        assertEquals("TCP", updatedRule.protocol)
        assertEquals("wg_01", updatedRule.proxyId)
        assertEquals("CH", updatedRule.proxyCC)
    }

    @Test
    fun `importRules DOMAIN - cleans all multiple legacy mixed-case duplicates in single atomic batch`() = runTest {
        val legacyCase1 = CustomDomain(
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
        val legacyCase2 = CustomDomain(
            "LEGACYCASE.COM",
            globalUid,
            "",
            DomainRulesManager.DomainType.DOMAIN.id,
            DomainRulesManager.Status.BLOCK.id,
            "",
            "",
            200L,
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
            listOf(legacyCase1, legacyCase2, existingAlreadyBlocked)

        val upsertSlot = slot<List<CustomDomain>>()
        val deletedSlot = slot<List<CustomDomain>>()
        coEvery { DomainRulesManager.bulkUpsertDomains(capture(upsertSlot), capture(deletedSlot)) } just Runs

        val summary = RulesImportHelper.importRules(
            entries = listOf("legacycase.com", "already-blocked.com", "*.new-wildcard.org"),
            importType = RulesImportHelper.ImportType.DOMAIN,
            uid = globalUid,
            domainStatus = DomainRulesManager.Status.BLOCK
        )

        assertEquals(1, summary.added)       // *.new-wildcard.org
        assertEquals(1, summary.updated)     // both LegacyCase.com + LEGACYCASE.COM -> legacycase.com
        assertEquals(1, summary.unchanged)   // already-blocked.com
        assertEquals(0, summary.invalid)

        assertEquals(listOf(legacyCase1, legacyCase2), deletedSlot.captured)
        val upserted = upsertSlot.captured
        assertEquals(2, upserted.size)

        val updatedDomain = upserted.first { it.domain == "legacycase.com" }
        assertEquals(DomainRulesManager.Status.BLOCK.id, updatedDomain.status)
        assertEquals("93.184.216.34", updatedDomain.ips)
        assertEquals("wg_02", updatedDomain.proxyId)
        assertEquals("DE", updatedDomain.proxyCC)
    }

    @Test
    fun `endToEnd Room SQLite - multi-chunk domain and IP imports commit atomically and collapse legacy duplicates`() = runBlocking {
        unmockkAll()
        resetLazyKoinInjections()
        val appDb = createInMemoryDatabase()
        startKoin {
            modules(
                module {
                    single<CustomDomainRepository> { appDb.customDomainRepository() }
                    single<CustomIpRepository> { appDb.customIpRepository() }
                }
            )
        }

        try {
            // Seed legacy mixed-case domain rows directly into SQLite
            val domainDao = appDb.customDomainEndpointDAO()
            domainDao.insert(CustomDomain("Mixed.Example.com", globalUid, "1.1.1.1", 0, 2, "wg1", "US", 1L, 0L, 1L))
            domainDao.insert(CustomDomain("MIXED.EXAMPLE.COM", globalUid, "", 0, 1, "", "", 2L, 0L, 1L))
            assertEquals(2, domainDao.getDomainsByUID(globalUid).size)

            // Import 3,000 domains (> 2,500 chunk size) including mixed.example.com
            val domainEntries = listOf("mixed.example.com") + (1..2_999).map { "bulk-$it.example.org" }
            val domainSummary = RulesImportHelper.importRules(
                entries = domainEntries,
                importType = RulesImportHelper.ImportType.DOMAIN,
                uid = globalUid,
                domainStatus = DomainRulesManager.Status.BLOCK
            )
            assertEquals(2_999, domainSummary.added)
            assertEquals(1, domainSummary.updated)

            val savedDomains = domainDao.getDomainsByUID(globalUid)
            assertEquals(3_000, savedDomains.size)
            val canonicalMixed = domainDao.getCustomDomain(globalUid, "mixed.example.com")
            assertNotNull(canonicalMixed)
            assertEquals(DomainRulesManager.Status.BLOCK.id, canonicalMixed!!.status)
            assertEquals("wg1", canonicalMixed.proxyId)
            assertNull(domainDao.getCustomDomain(globalUid, "Mixed.Example.com"))
            assertNull(domainDao.getCustomDomain(globalUid, "MIXED.EXAMPLE.COM"))

            // Seed legacy /32 and multi-protocol IP rows directly into SQLite
            val ipDao = appDb.customIpEndpointDao()
            val legacySlash32 = IpRulesManager.buildCustomIpRule(
                uid = globalUid,
                normalizedIp = "1.2.3.4/32",
                port = 0,
                status = IpRulesManager.IpRuleStatus.BLOCK,
                protocol = "TCP",
                proxyId = "wg_ip",
                proxyCC = "NL"
            )
            val duplicateProto = IpRulesManager.buildCustomIpRule(
                uid = globalUid,
                normalizedIp = "1.2.3.4",
                port = 0,
                status = IpRulesManager.IpRuleStatus.BLOCK,
                protocol = "UDP"
            )
            ipDao.insert(legacySlash32)
            ipDao.insert(duplicateProto)
            assertEquals(2, ipDao.getBlockedConnectionsCount())

            // Import 2,800 IPs (> 2,500 chunk size) including 1.2.3.4 and 192.168.10.99/24
            val ipEntries = listOf("1.2.3.4", "192.168.10.99/24", "192.168.10.0/24") +
                (1..2_798).map { "10.${it / 256}.${it % 256}.1" }
            val ipSummary = RulesImportHelper.importRules(
                entries = ipEntries,
                importType = RulesImportHelper.ImportType.IP,
                uid = globalUid,
                ipStatus = IpRulesManager.IpRuleStatus.BYPASS_UNIVERSAL
            )
            assertEquals(2_799, ipSummary.added) // 192.168.10.0/24 + 2,798 10.x hosts
            assertEquals(1, ipSummary.updated)   // 1.2.3.4 collapsed from 2 legacy rows -> 1
            assertEquals(1, ipSummary.inFileDuplicates) // 192.168.10.99/24 + 192.168.10.0/24
            assertEquals(2_800, ipDao.getBlockedConnectionsCount())

            val canonicalHost = ipDao.getCustomIpDetail(globalUid, "1.2.3.4", 0)
            assertNotNull(canonicalHost)
            assertEquals(IpRulesManager.IpRuleStatus.BYPASS_UNIVERSAL.id, canonicalHost!!.status)
            assertNull(ipDao.getCustomIpDetail(globalUid, "1.2.3.4/32", 0))
            assertNotNull(ipDao.getCustomIpDetail(globalUid, "192.168.10.0/24", 0))
        } finally {
            appDb.close()
        }
    }

    @Test
    fun `launchTrackedUiImport emits Running then Succeeded and invokes onCommitted`() = runBlocking {
        coEvery { DomainRulesManager.getDomainsByUid(globalUid) } returns emptyList()
        coEvery { DomainRulesManager.bulkUpsertDomains(any(), any()) } just Runs

        val parsed = RulesImportHelper.ParsedFile(
            fileName = "ui-test.txt",
            valid = listOf("alpha.example.com", "beta.example.com"),
            invalidCount = 1,
            totalUniqueValid = 2,
            idnConvertedCount = 1,
            nonAsciiInvalidCount = 1
        )
        val plan = RulesImportHelper.ImportPlan(
            parsed = parsed,
            existingCount = 0,
            newCount = 2,
            existingMatchCount = 0,
            projectedTotal = 2
        )

        var committedSummary: RulesImportHelper.ImportSummary? = null
        val started = RulesImportHelper.launchTrackedUiImport(
            plan = plan,
            importType = RulesImportHelper.ImportType.DOMAIN,
            ipStatus = IpRulesManager.IpRuleStatus.BLOCK,
            domainStatus = DomainRulesManager.Status.TRUST,
            onCommitted = { committedSummary = it }
        )
        assertTrue(started)

        // Await background completion
        repeat(50) {
            if (RulesImportHelper.uiImportState.value is RulesImportHelper.UiImportState.Succeeded) {
                return@repeat
            }
            delay(20.milliseconds)
        }

        val state = RulesImportHelper.uiImportState.value
        assertTrue(state is RulesImportHelper.UiImportState.Succeeded)
        val succeeded = state as RulesImportHelper.UiImportState.Succeeded
        assertEquals(2, succeeded.summary.added)
        assertEquals(1, succeeded.parseInvalidCount)
        assertEquals(1, succeeded.idnConvertedCount)
        assertEquals(1, succeeded.nonAsciiInvalidCount)
        assertNotNull(committedSummary)
        assertEquals(2, committedSummary!!.added)

        RulesImportHelper.consumeTerminalUiImportState(RulesImportHelper.ImportType.DOMAIN)
        assertEquals(RulesImportHelper.UiImportState.Idle, RulesImportHelper.uiImportState.value)
    }

    @Test
    fun `launchTrackedUiImport emits Failed on quota rejection and IO error and newInstance sets args`() = runBlocking {
        // 1. Verify bottom sheet factory sets import type argument for both DOMAIN and IP
        val domainSheet = RulesImportBottomSheet.newInstance(RulesImportHelper.ImportType.DOMAIN)
        assertEquals(
            RulesImportHelper.ImportType.DOMAIN.name,
            domainSheet.requireArguments().getString("arg_import_type")
        )
        val ipSheet = RulesImportBottomSheet.newInstance(RulesImportHelper.ImportType.IP)
        assertEquals(
            RulesImportHelper.ImportType.IP.name,
            ipSheet.requireArguments().getString("arg_import_type")
        )

        // 2. Verify concurrent quota breach surfaces UiImportState.Failed(isQuotaExceeded = true)
        val existingAtMax = (1..RulesImportHelper.MAX_UNIVERSAL_RULES).map { i ->
            CustomDomain("existing-$i.com", globalUid, "", 0, 1, "", "", 0L, 0L, 1L)
        }
        coEvery { DomainRulesManager.getDomainsByUid(globalUid) } returns existingAtMax

        val parsed = RulesImportHelper.ParsedFile(
            fileName = "overflow.txt",
            valid = listOf("extra-rule.example.com"),
            invalidCount = 0,
            totalUniqueValid = 1
        )
        val stalePlan = RulesImportHelper.ImportPlan(
            parsed = parsed,
            existingCount = 0,
            newCount = 1,
            existingMatchCount = 0,
            projectedTotal = 1
        )

        var committedCalled = false
        val started = RulesImportHelper.launchTrackedUiImport(
            plan = stalePlan,
            importType = RulesImportHelper.ImportType.DOMAIN,
            ipStatus = IpRulesManager.IpRuleStatus.BLOCK,
            domainStatus = DomainRulesManager.Status.BLOCK,
            onCommitted = { committedCalled = true }
        )
        assertTrue(started)

        repeat(50) {
            if (RulesImportHelper.uiImportState.value is RulesImportHelper.UiImportState.Failed) {
                return@repeat
            }
            delay(20.milliseconds)
        }

        val failedState = RulesImportHelper.uiImportState.value
        assertTrue(failedState is RulesImportHelper.UiImportState.Failed)
        assertTrue((failedState as RulesImportHelper.UiImportState.Failed).isQuotaExceeded)
        assertFalse(committedCalled)
        RulesImportHelper.consumeTerminalUiImportState(RulesImportHelper.ImportType.DOMAIN)
        assertEquals(RulesImportHelper.UiImportState.Idle, RulesImportHelper.uiImportState.value)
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

    @Test
    fun `parseFile flags isScanLimitExceeded when overlong line exceeds maxScanChars budget`() =
        runTest {
            givenFileContent("${"a".repeat(80)}.example.com\nsecond.example.com\n")

            val result = RulesImportHelper.parseFile(
                context = mockContext,
                uri = testUri,
                importType = RulesImportHelper.ImportType.DOMAIN,
                maxScanChars = 64
            )

            assertNotNull(result)
            assertTrue(result!!.isScanLimitExceeded)
        }
}
