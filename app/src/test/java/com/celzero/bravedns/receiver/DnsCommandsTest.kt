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
package com.celzero.bravedns.receiver

import android.content.Context
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.DnsCryptEndpoint
import com.celzero.bravedns.database.DnsProxyEndpoint
import com.celzero.bravedns.database.DoHEndpoint
import com.celzero.bravedns.database.DoTEndpoint
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.ODoHEndpoint
import com.celzero.bravedns.database.RethinkDnsEndpoint
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.database.SmartDnsEndpoint
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.ui.bottomsheet.BlockFreeDnsModeBottomSheet.BlockFreeDnsMode
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Logger
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DnsCommandsTest {

    private lateinit var context: Context
    private lateinit var appConfig: AppConfig
    private lateinit var persistentState: PersistentState
    private lateinit var eventLogger: EventLogger
    private var tunnelUp = true
    private var atleastR = true

    private lateinit var commands: DnsCommands

    @Before
    fun setup() {
        Logger.uiLogLevel = Logger.LoggerLevel.NONE.id
        Logger.updateConfigLevel(Logger.LoggerLevel.NONE.id)
        context = mockk(relaxed = true)
        appConfig = mockk(relaxed = true)
        persistentState = mockk(relaxed = true)
        eventLogger = mockk(relaxed = true)
        tunnelUp = true
        atleastR = true

        every { context.getString(R.string.cd_custom_dns_proxy_default_app) } returns "None"
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.DNS_FIREWALL
        every { persistentState.wgGlobalLockdown } returns false
        every { persistentState.splitDns } returns true
        every { persistentState.enableDnsAlg } returns false
        every { persistentState.excludeAppsInProxy } returns true
        every { appConfig.isDnsProxyActive() } returns false

        commands = DnsCommands(
            context = context,
            appConfig = appConfig,
            persistentState = persistentState,
            eventLogger = eventLogger,
            hasTunnel = { tunnelUp },
            isAtleastR = { atleastR }
        )
    }

    @After
    fun tearDown() {
        Logger.uiLogLevel = Logger.LoggerLevel.ERROR.id
        Logger.updateConfigLevel(Logger.LoggerLevel.ERROR.id)
    }

    // ── Parsers & RDNS ordinal IDs ───────────────────────────────────────────

    @Test
    fun `parseDnsType supports all 8 types case-insensitively and aliases`() {
        assertEquals(AppConfig.DnsType.DOH, DnsCommands.parseDnsType("DoH"))
        assertEquals(AppConfig.DnsType.DOT, DnsCommands.parseDnsType(" dot "))
        assertEquals(AppConfig.DnsType.ODOH, DnsCommands.parseDnsType("ODOH"))
        assertEquals(AppConfig.DnsType.DNSCRYPT, DnsCommands.parseDnsType("dnscrypt"))
        assertEquals(AppConfig.DnsType.DNS_PROXY, DnsCommands.parseDnsType("dnsproxy"))
        assertEquals(AppConfig.DnsType.DNS_PROXY, DnsCommands.parseDnsType("proxy"))
        assertEquals(AppConfig.DnsType.RETHINK_REMOTE, DnsCommands.parseDnsType("rdns"))
        assertEquals(AppConfig.DnsType.RETHINK_REMOTE, DnsCommands.parseDnsType("rethink"))
        assertEquals(AppConfig.DnsType.SMART_DNS, DnsCommands.parseDnsType("smart"))
        assertEquals(AppConfig.DnsType.SYSTEM_DNS, DnsCommands.parseDnsType("system"))
        assertEquals(AppConfig.DnsType.SYSTEM_DNS, DnsCommands.parseDnsType("network"))
        assertNull(DnsCommands.parseDnsType(null))
        assertNull(DnsCommands.parseDnsType(""))
        assertNull(DnsCommands.parseDnsType("invalid"))
    }

    @Test
    fun `parseDnsId rejects non-positive and non-numeric values`() {
        assertEquals(1, DnsCommands.parseDnsId("1"))
        assertEquals(42, DnsCommands.parseDnsId(" 42 "))
        assertNull(DnsCommands.parseDnsId("0"))
        assertNull(DnsCommands.parseDnsId("-5"))
        assertNull(DnsCommands.parseDnsId("abc"))
        assertNull(DnsCommands.parseDnsId(null))
    }

    @Test
    fun `parseBooleanExtra parses Booleans and String variants`() {
        assertEquals(true, DnsCommands.parseBooleanExtra(true))
        assertEquals(false, DnsCommands.parseBooleanExtra(false))
        assertEquals(true, DnsCommands.parseBooleanExtra("TRUE"))
        assertEquals(true, DnsCommands.parseBooleanExtra(" 1 "))
        assertEquals(true, DnsCommands.parseBooleanExtra("yes"))
        assertEquals(true, DnsCommands.parseBooleanExtra("on"))
        assertEquals(false, DnsCommands.parseBooleanExtra("false"))
        assertEquals(false, DnsCommands.parseBooleanExtra("0"))
        assertEquals(false, DnsCommands.parseBooleanExtra("no"))
        assertEquals(false, DnsCommands.parseBooleanExtra("off"))
        assertNull(DnsCommands.parseBooleanExtra("maybe"))
        assertNull(DnsCommands.parseBooleanExtra(123))
    }

    @Test
    fun `parseBypassMode supports bootstrap, fallback, global, and auto`() {
        assertEquals(BlockFreeDnsMode.FALLBACK, DnsCommands.parseBypassMode("bootstrap"))
        assertEquals(BlockFreeDnsMode.FALLBACK, DnsCommands.parseBypassMode("FALLBACK"))
        assertEquals(BlockFreeDnsMode.GLOBAL, DnsCommands.parseBypassMode(" global "))
        assertEquals(BlockFreeDnsMode.AUTO, DnsCommands.parseBypassMode("auto"))
        assertNull(DnsCommands.parseBypassMode("invalid"))
        assertNull(DnsCommands.parseBypassMode(null))
    }

    @Test
    fun `rethink ordinal ids remain deterministic regardless of active status`() {
        val rdnsPlus = RethinkDnsEndpoint("RDNS Plus", "https://sky.rethinkdns.com/", Constants.MISSING_UID, "", true, true, 0, 1, 0L)
        val rdnsDefault = RethinkDnsEndpoint("RDNS Default", "https://sky.rethinkdns.com/rec", Constants.MISSING_UID, "", false, false, 0, 0, 0L)
        val rdnsPrivacy = RethinkDnsEndpoint("RDNS Privacy", "https://sky.rethinkdns.com/1:QAcCAIAcAhCkAg==", Constants.MISSING_UID, "", false, false, 0, 11, 0L)
        val custom = RethinkDnsEndpoint("Custom B", "https://example.com/dns", Constants.MISSING_UID, "", false, true, 0, 0, 0L)

        // Even when passed active-first (as the DAO query returns), RDNS Default is 1 and RDNS Plus is 2
        val list = listOf(rdnsPlus, custom, rdnsPrivacy, rdnsDefault)
        assertEquals(1, RethinkDnsEndpoint.automationId(rdnsDefault, list))
        assertEquals(2, RethinkDnsEndpoint.automationId(rdnsPlus, list))
        assertEquals(7, RethinkDnsEndpoint.automationId(rdnsPrivacy, list))
        assertEquals(8, RethinkDnsEndpoint.automationId(custom, list))
        assertEquals(rdnsPlus, RethinkDnsEndpoint.findByAutomationId(2, list))
        assertEquals(custom, RethinkDnsEndpoint.findByAutomationId(8, list))
        assertNull(RethinkDnsEndpoint.findByAutomationId(9, list))
    }

    // ── setDns ───────────────────────────────────────────────────────────────

    @Test
    fun `setDns fails with VPN_OFF and logs automation event when tunnel is down`() = runTest {
        tunnelUp = false
        val failures = commands.setDns("rdns", "2", "com.trusted.app")
        assertEquals(listOf(DnsCommands.Failure("rdns #2", DnsCommandError.VPN_OFF)), failures)
        verify(exactly = 1) {
            eventLogger.log(
                EventType.DNS_SERVER_CHANGE,
                Severity.MEDIUM,
                any(),
                EventSource.AUTOMATION,
                false,
                match { it.contains("VPN_OFF") && it.contains("com.trusted.app") }
            )
        }
    }

    @Test
    fun `setDns fails with FIREWALL_MODE in firewall-only mode`() = runTest {
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.FIREWALL
        val failures = commands.setDns("doh", "1", "com.trusted.app")
        assertEquals(listOf(DnsCommands.Failure("doh #1", DnsCommandError.FIREWALL_MODE)), failures)
        verify(exactly = 1) {
            eventLogger.log(
                EventType.DNS_SERVER_CHANGE,
                Severity.MEDIUM,
                any(),
                EventSource.AUTOMATION,
                false,
                match { it.contains("FIREWALL_MODE") }
            )
        }
    }

    @Test
    fun `setDns switches to System DNS without requiring id`() = runTest {
        val failures = commands.setDns("system", null, "com.trusted.app")
        assertTrue(failures.isEmpty())
        coVerify(exactly = 1) {
            appConfig.enableSystemDns(EventSource.AUTOMATION, match { it.contains("com.trusted.app") })
        }
    }

    @Test
    fun `setDns blocks System DNS under global proxy lockdown`() = runTest {
        every { persistentState.wgGlobalLockdown } returns true
        val failures = commands.setDns("system", "99", "com.trusted.app")
        assertEquals(listOf(DnsCommands.Failure("system", DnsCommandError.LOCKDOWN_CONFLICT)), failures)
        coVerify(exactly = 0) { appConfig.enableSystemDns(any(), any()) }
    }

    @Test
    fun `setDns switches RDNS Plus by ordinal id 2`() = runTest {
        val rdnsDefault = RethinkDnsEndpoint("RDNS Default", "https://sky.rethinkdns.com/rec", Constants.MISSING_UID, "", true, false, 0, 0, 0L)
        val rdnsPlus = RethinkDnsEndpoint("RDNS Plus", "https://sky.rethinkdns.com/", Constants.MISSING_UID, "", false, true, 0, 0, 0L)
        coEvery { appConfig.getGlobalRethinkEndpoints() } returns listOf(rdnsDefault, rdnsPlus)

        val failures = commands.setDns("rdns", "2", "com.trusted.app")
        assertTrue(failures.isEmpty())
        assertTrue(rdnsPlus.isActive)
        coVerify(exactly = 1) {
            appConfig.handleRethinkChanges(rdnsPlus, EventSource.AUTOMATION, match { it.contains("com.trusted.app") })
        }
    }

    @Test
    fun `setDns switches DoH, DoT, ODoH, DNSCrypt, Smart, and non-app DnsProxy`() = runTest {
        val doh = DoHEndpoint(1, "CF", "https://1.1.1.1/dns-query", null, null, false, false, true, 0L, 0)
        val dot = DoTEndpoint(2, "Quad9", "tls://dns.quad9.net", null, false, false, true, 0L, 0)
        val odoh = ODoHEndpoint(3, "ODoH", "https://proxy", "https://resolver", "", null, false, false, 0L, 0)
        val crypt = DnsCryptEndpoint(4, "Crypt", "sdns://abc", null, false, false, 0L, 0)
        val smart = SmartDnsEndpoint(2, "Security", 1, "desc", false, 0L, 0)
        val proxy = DnsProxyEndpoint(5, "Local", "External", "", "127.0.0.1", 5353, false, true, 0L, 0)

        coEvery { appConfig.getDoHEndpointById(1) } returns doh
        coEvery { appConfig.getDoTEndpointById(2) } returns dot
        coEvery { appConfig.getODoHEndpointById(3) } returns odoh
        coEvery { appConfig.getDnsCryptEndpointById(4) } returns crypt
        coEvery { appConfig.getSmartDnsEndpointById(2) } returns smart
        coEvery { appConfig.getDnsProxyEndpointById(5) } returns proxy

        assertTrue(commands.setDns("doh", "1", "com.trusted.app").isEmpty())
        assertTrue(commands.setDns("dot", "2", "com.trusted.app").isEmpty())
        assertTrue(commands.setDns("odoh", "3", "com.trusted.app").isEmpty())
        assertTrue(commands.setDns("dnscrypt", "4", "com.trusted.app").isEmpty())
        assertTrue(commands.setDns("smart", "2", "com.trusted.app").isEmpty())
        assertTrue(commands.setDns("dnsproxy", "5", "com.trusted.app").isEmpty())

        coVerify(exactly = 1) { appConfig.handleDoHChanges(doh, EventSource.AUTOMATION, any()) }
        coVerify(exactly = 1) { appConfig.handleDoTChanges(dot, EventSource.AUTOMATION, any()) }
        coVerify(exactly = 1) { appConfig.handleODoHChanges(odoh, EventSource.AUTOMATION, any()) }
        coVerify(exactly = 1) { appConfig.handleDnscryptChanges(crypt, EventSource.AUTOMATION, any()) }
        coVerify(exactly = 1) { appConfig.enableSmartDns(2, EventSource.AUTOMATION, any()) }
        coVerify(exactly = 1) { appConfig.handleDnsProxyChanges(proxy, EventSource.AUTOMATION, any()) }
    }

    @Test
    fun `setDns blocks app-backed DnsProxy under global proxy lockdown`() = runTest {
        every { persistentState.wgGlobalLockdown } returns true
        val orbotProxy = DnsProxyEndpoint(1, "Orbot", "External", "org.torproject.android", "127.0.0.1", 5400, false, false, 0L, 0)
        coEvery { appConfig.getDnsProxyEndpointById(1) } returns orbotProxy

        val failures = commands.setDns("dnsproxy", "1", "com.trusted.app")
        assertEquals(listOf(DnsCommands.Failure("dnsproxy #1", DnsCommandError.LOCKDOWN_CONFLICT)), failures)
        coVerify(exactly = 0) { appConfig.handleDnsProxyChanges(any(), any(), any()) }
    }

    @Test
    fun `setDns reports ENDPOINT_NOT_FOUND when id is missing from DB`() = runTest {
        coEvery { appConfig.getODoHEndpointById(99) } returns null
        val failures = commands.setDns("odoh", "99", "com.trusted.app")
        assertEquals(listOf(DnsCommands.Failure("odoh #99", DnsCommandError.ENDPOINT_NOT_FOUND)), failures)
    }

    // ── applySettings ────────────────────────────────────────────────────────

    @Test
    fun `applySettings fails with VPN_OFF when tunnel is down`() = runTest {
        tunnelUp = false
        val req = DnsCommands.DnsSettingsRequest(true, true, null, false, null, false, null, false)
        val failures = commands.applySettings(req, "com.trusted.app")
        assertEquals(listOf(DnsCommands.Failure("dns_settings", DnsCommandError.VPN_OFF)), failures)
        verify(exactly = 1) {
            eventLogger.log(
                EventType.UI_SETTING_CHANGED,
                Severity.MEDIUM,
                any(),
                EventSource.AUTOMATION,
                false,
                match { it.contains("VPN_OFF") }
            )
        }
    }

    @Test
    fun `applySettings maps never_proxy_dns with inverted polarity`() = runTest {
        val req = DnsCommands.DnsSettingsRequest(
            neverProxyDnsRaw = "true",
            hasNeverProxyDns = true,
            splitDnsRaw = null,
            hasSplitDns = false,
            preventDnsLeaksRaw = null,
            hasPreventDnsLeaks = false,
            dnsForBypassRaw = null,
            hasDnsForBypass = false
        )
        val failures = commands.applySettings(req, "com.trusted.app")
        assertTrue(failures.isEmpty())
        verify(exactly = 1) { persistentState.proxyDns = false }
    }

    @Test
    fun `applySettings enables ALG automatically below Android R when enabling split_dns`() = runTest {
        atleastR = false
        every { persistentState.enableDnsAlg } returns false
        val req = DnsCommands.DnsSettingsRequest(
            neverProxyDnsRaw = null,
            hasNeverProxyDns = false,
            splitDnsRaw = true,
            hasSplitDns = true,
            preventDnsLeaksRaw = null,
            hasPreventDnsLeaks = false,
            dnsForBypassRaw = null,
            hasDnsForBypass = false
        )
        val failures = commands.applySettings(req, "com.trusted.app")
        assertTrue(failures.isEmpty())
        verify(exactly = 1) { persistentState.splitDns = true }
        verify(exactly = 1) { persistentState.enableDnsAlg = true }
    }

    @Test
    fun `applySettings processes split_dns before dns_for_bypass in combined broadcast`() = runTest {
        var splitState = false
        every { persistentState.splitDns } answers { splitState }
        every { persistentState.splitDns = any() } answers { splitState = firstArg() }

        val req = DnsCommands.DnsSettingsRequest(
            neverProxyDnsRaw = null,
            hasNeverProxyDns = false,
            splitDnsRaw = "true",
            hasSplitDns = true,
            preventDnsLeaksRaw = null,
            hasPreventDnsLeaks = false,
            dnsForBypassRaw = "global",
            hasDnsForBypass = true
        )
        val failures = commands.applySettings(req, "com.trusted.app")
        assertTrue("combined split_dns=true + dns_for_bypass=global must succeed", failures.isEmpty())
        verify(exactly = 1) { persistentState.splitDns = true }
        verify(exactly = 1) { persistentState.blockFreeDnsMode = BlockFreeDnsMode.GLOBAL.mode }
    }

    @Test
    fun `applySettings rejects dns_for_bypass when split_dns is false`() = runTest {
        every { persistentState.splitDns } returns false
        val req = DnsCommands.DnsSettingsRequest(
            neverProxyDnsRaw = null,
            hasNeverProxyDns = false,
            splitDnsRaw = null,
            hasSplitDns = false,
            preventDnsLeaksRaw = null,
            hasPreventDnsLeaks = false,
            dnsForBypassRaw = "bootstrap",
            hasDnsForBypass = true
        )
        val failures = commands.applySettings(req, "com.trusted.app")
        assertEquals(
            listOf(DnsCommands.Failure(VpnControlReceiver.EXTRA_DNS_FOR_BYPASS, DnsCommandError.SETTING_CONFLICT)),
            failures
        )
        verify(exactly = 0) { persistentState.blockFreeDnsMode = any() }
    }

    @Test
    fun `applySettings enforces app-backed dns proxy guards for never_proxy_dns and prevent_dns_leaks`() = runTest {
        every { appConfig.isDnsProxyActive() } returns true
        coEvery { appConfig.getSelectedDnsProxyDetails() } returns DnsProxyEndpoint(
            1, "Orbot", "External", "org.torproject.android", "127.0.0.1", 5400, true, false, 0L, 0
        )
        every { persistentState.excludeAppsInProxy } returns false

        val req = DnsCommands.DnsSettingsRequest(
            neverProxyDnsRaw = true,
            hasNeverProxyDns = true,
            splitDnsRaw = null,
            hasSplitDns = false,
            preventDnsLeaksRaw = false,
            hasPreventDnsLeaks = true,
            dnsForBypassRaw = null,
            hasDnsForBypass = false
        )
        val failures = commands.applySettings(req, "com.trusted.app")
        assertEquals(2, failures.size)
        assertTrue(failures.all { it.error == DnsCommandError.SETTING_CONFLICT })
        verify(exactly = 0) { persistentState.proxyDns = any() }
        verify(exactly = 0) { persistentState.preventDnsLeaks = any() }
    }

    @Test
    fun `isAppBackedProxyAppName treats literal None and Nobody as non-app proxies even under localization`() = runTest {
        every { context.getString(R.string.cd_custom_dns_proxy_default_app) } returns "Keine"
        every { appConfig.isDnsProxyActive() } returns true
        coEvery { appConfig.getSelectedDnsProxyDetails() } returns DnsProxyEndpoint(
            1, "Google IPv6", "External", "None", "2001:4860:4860::8888", 53, true, false, 0L, 0
        )

        val req = DnsCommands.DnsSettingsRequest(
            neverProxyDnsRaw = true,
            hasNeverProxyDns = true,
            splitDnsRaw = null,
            hasSplitDns = false,
            preventDnsLeaksRaw = null,
            hasPreventDnsLeaks = false,
            dnsForBypassRaw = null,
            hasDnsForBypass = false
        )
        val failures = commands.applySettings(req, "com.trusted.app")
        assertTrue("literal None proxyAppName must not conflict under localized default string", failures.isEmpty())
        verify(exactly = 1) { persistentState.proxyDns = false }

        every { persistentState.wgGlobalLockdown } returns true
        val legacyNobody = DnsProxyEndpoint(
            2, "Quad9 IPv6", "External", "Nobody", "2620:fe::fe", 53, false, false, 0L, 0
        )
        coEvery { appConfig.getDnsProxyEndpointById(2) } returns legacyNobody
        val dnsFailures = commands.setDns("dnsproxy", "2", "com.trusted.app")
        assertTrue("literal Nobody proxyAppName must not trigger lockdown conflict", dnsFailures.isEmpty())
    }

    @Test
    fun `applySettings fails with FIREWALL_MODE in firewall-only mode`() = runTest {
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.FIREWALL
        val req = DnsCommands.DnsSettingsRequest(
            neverProxyDnsRaw = true,
            hasNeverProxyDns = true,
            splitDnsRaw = null,
            hasSplitDns = false,
            preventDnsLeaksRaw = null,
            hasPreventDnsLeaks = false,
            dnsForBypassRaw = null,
            hasDnsForBypass = false
        )

        val failures = commands.applySettings(req, "com.trusted.app")
        assertEquals(listOf(DnsCommands.Failure("dns_settings", DnsCommandError.FIREWALL_MODE)), failures)
        verify(exactly = 0) { persistentState.proxyDns = any() }
        verify(exactly = 1) {
            eventLogger.log(
                EventType.UI_SETTING_CHANGED,
                Severity.MEDIUM,
                any(),
                EventSource.AUTOMATION,
                false,
                match { it.contains("FIREWALL_MODE") && it.contains("com.trusted.app") }
            )
        }
    }

    @Test
    fun `setDns logs HIGH severity when execution throws unexpectedly`() = runTest {
        coEvery { appConfig.getDoHEndpointById(1) } throws IllegalStateException("db failure")

        val failures = commands.setDns("doh", "1", "com.trusted.app")
        assertEquals(listOf(DnsCommands.Failure("doh #1", DnsCommandError.ACTION_FAILED)), failures)
        verify(exactly = 1) {
            eventLogger.log(
                EventType.DNS_SERVER_CHANGE,
                Severity.HIGH,
                any(),
                EventSource.AUTOMATION,
                false,
                match { it.contains("ACTION_FAILED") && it.contains("db failure") }
            )
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `concurrent mutations across separate DnsCommands instances serialize via companion mutex`() =
        runTest {
            val events = mutableListOf<String>()
            val firstEntered = CompletableDeferred<Unit>()
            val allowFirstToFinish = CompletableDeferred<Unit>()
            val endpoint = DoHEndpoint(
                1,
                "Cloudflare",
                "https://cloudflare-dns.com/dns-query",
                null,
                null,
                false,
                false,
                true,
                0L,
                0
            )
            coEvery { appConfig.getDoHEndpointById(1) } coAnswers {
                events.add("first-enter")
                firstEntered.complete(Unit)
                allowFirstToFinish.await()
                events.add("first-exit")
                endpoint
            }
            every { persistentState.proxyDns = any() } answers {
                events.add("second-enter")
            }

            val secondInstance = DnsCommands(
                context = context,
                appConfig = appConfig,
                persistentState = persistentState,
                eventLogger = eventLogger,
                hasTunnel = { tunnelUp },
                isAtleastR = { atleastR }
            )

            val job1 = launch {
                commands.setDns("doh", "1", "com.app.one")
            }
            firstEntered.await()

            val settingsReq = DnsCommands.DnsSettingsRequest(
                neverProxyDnsRaw = true,
                hasNeverProxyDns = true,
                splitDnsRaw = null,
                hasSplitDns = false,
                preventDnsLeaksRaw = null,
                hasPreventDnsLeaks = false,
                dnsForBypassRaw = null,
                hasDnsForBypass = false
            )
            val job2 = launch {
                secondInstance.applySettings(settingsReq, "com.app.two")
            }
            runCurrent()

            assertTrue(job2.isActive)
            assertFalse(job2.isCompleted)
            assertEquals(listOf("first-enter"), events)

            allowFirstToFinish.complete(Unit)
            job1.join()
            job2.join()

            assertEquals(listOf("first-enter", "first-exit", "second-enter"), events)
        }
}
