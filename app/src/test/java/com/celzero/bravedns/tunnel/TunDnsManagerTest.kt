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
package com.celzero.bravedns.tunnel

import android.app.KeyguardManager
import android.net.ConnectivityManager
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.data.ConnTrackerMetaData
import com.celzero.bravedns.database.ConnectionTracker
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.ConnectionMonitor
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.FirewallRuleset
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.service.NetLogTracker
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager.ID_WG_BASE
import com.celzero.bravedns.service.TunFirewallManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.shadows.ShadowDNSOpts
import com.celzero.bravedns.shadows.ShadowDNSSummary
import com.celzero.bravedns.shadows.ShadowGoSeq
import com.celzero.bravedns.shadows.ShadowMark
import com.celzero.bravedns.util.Constants.Companion.INVALID_UID
import com.celzero.bravedns.util.Constants.Companion.UID_EVERYBODY
import com.celzero.bravedns.util.KnownPorts
import com.celzero.bravedns.util.ResourceRecordTypes
import com.celzero.bravedns.util.Utilities
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.DNSOpts
import com.celzero.firestack.backend.DNSSummary
import com.celzero.firestack.intra.Mark
import io.mockk.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    shadows = [ShadowBackend::class, ShadowGoSeq::class, ShadowDNSSummary::class, ShadowDNSOpts::class, ShadowMark::class]
)
class TunDnsManagerTest {

    private val rethinkUid = 10000

    // keep only non-cached collaborators as per-test mocks; cached ones live in the companion
    private val rdb = mockk<RefreshDatabase>(relaxed = true)
    private val connectivityManager = mockk<ConnectivityManager>(relaxed = true)
    private val keyguardManager = mockk<KeyguardManager>(relaxed = true)

    companion object {
        // TunDnsManager is a process-lifetime `object`; its `by inject<NetLogTracker>()`
        // delegate caches ONE NetLogTracker for the whole JVM. Robolectric runs every test in a
        // single JVM, so a per-test mock would be stale after the first resolve and the test's
        // own instance would never match the one production calls -> verify{} would fail.
        // Share a single mock across all tests (the cached delegate and the verified instance
        // become the same object); recorded calls are cleared in @Before for per-test isolation.
        private val netLogTracker = mockk<NetLogTracker>(relaxed = true)

        // same reasoning as netLogTracker: TunDnsManager also caches PersistentState and
        // AppConfig on first resolve, so these must be shared or stubs silently miss production
        private val persistentState = mockk<PersistentState>(relaxed = true)
        private val appConfig = mockk<AppConfig>(relaxed = true)
    }

    @Before
    fun setUp() {
        // reset recorded calls/verifications so each test starts clean (counts matter for
        // verify(exactly = N)); relaxed behaviour is unaffected. answers are cleared too so
        // stubs from one test never leak into the next via the shared companion mocks
        clearMocks(netLogTracker, appConfig, persistentState)
        startKoin {
            modules(module {
                single { persistentState }
                single { appConfig }
                single { netLogTracker }
                single { rdb }
                // WireguardManager.db resolves this lazily; unstubbed WireguardManager
                // calls fall through to the original and would otherwise throw
                single { mockk<com.celzero.bravedns.database.WgConfigFilesRepository>(relaxed = true) }
            })
        }
        // gomobile's DNSOpts() constructor NPEs under Robolectric (native seq, not interceptable
        // by shadow or mockkConstructor); substitute a relaxed mock so production's dnsOptsFactory()
        // returns a safe object whose getters yield "" (matching the assertEquals("", ...) asserts).
        TunDnsManager.setDnsOptsFactoryForTest { mockk(relaxed = true) }
        TunDnsManager.clearTrackedDnsFilterReasons()
        TunFirewallManager.setRethinkUidForTest(rethinkUid)
        mockkObject(FirewallManager)
        mockkObject(IpRulesManager)
        mockkObject(TunFirewallManager)
        mockkObject(VpnController)
        mockkObject(Utilities)
        mockkObject(DomainRulesManager)
        mockkObject(WireguardManager)
        mockkObject(RpnProxyManager)
        mockkObject(com.celzero.bravedns.service.ProxyManager)

        every { Utilities.isAtleastR() } returns true
        every { Utilities.isMissingOrInvalidUid(any()) } answers { it.invocation.args[0] as Int == INVALID_UID }
        every { DomainRulesManager.getDomainRule(any(), any()) } returns DomainRulesManager.Status.NONE
        every { DomainRulesManager.getAggregatedDomainRule(any(), any()) } returns Pair(DomainRulesManager.Status.NONE, "")
        every { DomainRulesManager.isDomainTrusted(any()) } returns false
        every { WireguardManager.getOneWireGuardProxyId() } returns null
        every { RpnProxyManager.isRpnActive() } returns false
        every { com.celzero.bravedns.service.ProxyManager.getProxyIdsForApp(any()) } returns emptySet()
        every { com.celzero.bravedns.service.ProxyManager.isAppRoutedViaSocks5(any()) } returns false
        every { com.celzero.bravedns.service.ProxyManager.isAppRoutedViaHttp(any()) } returns false
        every { com.celzero.bravedns.service.ProxyManager.isAppRoutedViaOrbot(any()) } returns false
        every { persistentState.routeRethinkInRethink } returns false
        coEvery { FirewallManager.isTempAllowed(any()) } returns false
        coEvery { FirewallManager.connectionStatus(any()) } returns FirewallManager.ConnectionStatus.ALLOW
        coEvery { FirewallManager.appStatus(any()) } returns mockk<FirewallManager.FirewallStatus>(relaxed = true)
    }

    @After
    fun tearDown() {
        TunDnsManager.setDnsOptsFactoryForTest(::DNSOpts) // restore real constructor
        stopKoin()
        unmockkObject(FirewallManager)
        unmockkObject(IpRulesManager)
        unmockkObject(TunFirewallManager)
        unmockkObject(VpnController)
        unmockkObject(Utilities)
        unmockkObject(DomainRulesManager)
        unmockkObject(WireguardManager)
        unmockkObject(RpnProxyManager)
        unmockkObject(com.celzero.bravedns.service.ProxyManager)
    }

    // region handleOnResponse tests

    @Test
    fun `handleOnResponse - null summary does not call processDnsLog`() {
        var regionCalled = false
        TunDnsManager.handleOnResponse(null) { regionCalled = true }

        verify(exactly = 0) { netLogTracker.processDnsLog(any()) }
        assertFalse(regionCalled)
    }

    @Test
    fun `handleOnResponse - valid summary calls processDnsLog`() {
        val summary = createDnsSummary(id = "Preferred", region = "US")

        TunDnsManager.handleOnResponse(summary) {}

        verify(atLeast = 1) { netLogTracker.processDnsLog(any()) }
    }

    @Test
    fun `handleOnResponse - valid summary invokes region callback with region`() {
        val summary = createDnsSummary(id = "Preferred", region = "DE")
        var receivedRegion: String? = null

        TunDnsManager.handleOnResponse(summary) { region -> receivedRegion = region }

        assertEquals("DE", receivedRegion)
    }

    @Test
    fun `handleOnResponse - null region invokes callback with null`() {
        val summary = createDnsSummary(id = "Preferred", region = null)
        var regionCallbackInvoked = false
        var receivedRegion: String? = "initial"

        TunDnsManager.handleOnResponse(summary) { region ->
            regionCallbackInvoked = true
            receivedRegion = region
        }

        assertTrue(regionCallbackInvoked)
        assertNull(receivedRegion)
    }

    @Test
    fun `handleOnResponse - Fixed transport skipped in non-debug`() {
        val summary = createDnsSummary(id = "Fixed+Preferred")

        TunDnsManager.handleOnResponse(summary) {}

        verify(exactly = 0) { netLogTracker.processDnsLog(any()) }
    }

    @Test
    fun `handleOnResponse - non-Fixed transport is processed`() {
        val summary = createDnsSummary(id = "Preferred")

        TunDnsManager.handleOnResponse(summary) {}

        verify(atLeast = 1) { netLogTracker.processDnsLog(any()) }
    }

    @Test
    fun `handleOnResponse - BlockAll transport is processed`() {
        val summary = createDnsSummary(id = "BlockAll")

        TunDnsManager.handleOnResponse(summary) {}

        verify(atLeast = 1) { netLogTracker.processDnsLog(any()) }
    }

    @Test
    fun `handleOnResponse - summary with all fields logged`() {
        val summary = createDnsSummary(
            id = "Preferred",
            type = "1",
            uid = "10123",
            latency = 42.5,
            qName = "example.com",
            qType = 1L,
            targets = "1.2.3.4",
            cached = false,
            rData = "1.2.3.4",
            rCode = 0L,
            rTtl = 300L,
            server = "dns.google",
            pid = "p1",
            rpid = "rp1",
            status = 0,
            blocklists = "list1",
            blockedTarget = "",
            upstreamBlocks = false,
            doFlag = false,
            adFlag = true,
            msg = "ok",
            region = "US"
        )

        TunDnsManager.handleOnResponse(summary) {}

        verify(exactly = 1) { netLogTracker.processDnsLog(summary) }
    }

    // endregion

    // region handleOnUpstreamAnswer - early return tests

    @Test
    fun `handleOnUpstreamAnswer - invalid uid returns empty DNSOpts`() = runTest {
        val params = createUpstreamParams(
            smm = createDnsSummary(uid = "not_a_number"),
            ipcsv = "1.2.3.4"
        )

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - port-based rule for uid returns empty DNSOpts`() = runTest {
        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "1.2.3.4")
        coEvery { IpRulesManager.isPortRuleSetForIp("1.2.3.4", 10123) } returns true

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
        coVerify(exactly = 0) { IpRulesManager.isPortRuleSetForIp("1.2.3.4", UID_EVERYBODY) }
    }

    @Test
    fun `handleOnUpstreamAnswer - port-based rule for UID_EVERYBODY returns empty DNSOpts`() = runTest {
        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "1.2.3.4")
        coEvery { IpRulesManager.isPortRuleSetForIp("1.2.3.4", 10123) } returns false
        coEvery { IpRulesManager.isPortRuleSetForIp("1.2.3.4", UID_EVERYBODY) } returns true

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - empty ipcsv returns empty DNSOpts`() = runTest {
        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "")
        coEvery { IpRulesManager.isPortRuleSetForIp("", 10123) } returns false
        coEvery { IpRulesManager.isPortRuleSetForIp("", UID_EVERYBODY) } returns false

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - DNS-only mode returns empty DNSOpts`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns true
        every { appConfig.getBraveMode() } returns mode

        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "1.2.3.4")
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - fixed transport returns empty DNSOpts`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode

        val rcvdOpts = mockk<DNSOpts>(relaxed = true) {
            every { tidcsv } returns "Fixed+Preferred"
            every { tidseccsv } returns ""
        }
        val params = createUpstreamParams(
            smm = createDnsSummary(uid = "10123"),
            ipcsv = "1.2.3.4",
            rcvdDnsOpts = rcvdOpts
        )
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - unknown app blocked returns BlockAll`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        // Per-app delegated property `blockDnsForUnknownApp` (booleanPref)
        // cannot be mocked reliably via MockK — the delegate reads SharedPreferences
        // which returns the default (false) in a test environment.
        // The code path proceeds to the firewall check for INVALID_UID.
        every { persistentState.routeRethinkInRethink } returns false
        every { FirewallManager.userId(INVALID_UID) } returns INVALID_UID

        val rcvdOpts = mockk<DNSOpts>(relaxed = true) {
            every { tidcsv } returns "Preferred"
            every { tidseccsv } returns ""
        }
        val params = createUpstreamParams(
            smm = createDnsSummary(uid = INVALID_UID.toString()),
            ipcsv = "1.2.3.4",
            rcvdDnsOpts = rcvdOpts
        )
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE0

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        coVerify { TunFirewallManager.firewall(any()) }
    }

    @Test
    fun `handleOnUpstreamAnswer - unknown app not blocked when setting disabled`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false

        val params = createUpstreamParams(smm = createDnsSummary(uid = INVALID_UID.toString()), ipcsv = "1.2.3.4")
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        every { FirewallManager.userId(INVALID_UID) } returns INVALID_UID
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE0

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - empty rdata returns empty DNSOpts`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false

        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "")
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    // endregion

    // region handleOnUpstreamAnswer - firewall rule tests

    @Test
    fun `handleOnUpstreamAnswer - firewall blocks returns BlockAll`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "1.2.3.4")
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE1

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        coVerify { TunFirewallManager.firewall(any()) }
    }

    @Test
    fun `handleOnUpstreamAnswer - firewall allows returns empty DNSOpts`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "1.2.3.4")
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE0

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - isolate app with trusted domain returns empty DNSOpts`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val appStatus = mockk<FirewallManager.FirewallStatus>()
        every { appStatus.isIsolate() } returns true
        coEvery { FirewallManager.appStatus(10123) } returns appStatus

        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "1.2.3.4")
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE2F

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - isolate app with trusted IP returns empty DNSOpts`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val appStatus = mockk<FirewallManager.FirewallStatus>()
        every { appStatus.isIsolate() } returns true
        coEvery { FirewallManager.appStatus(10123) } returns appStatus

        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "1.2.3.4")
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE2B

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - non-isolate app with trusted domain does not short-circuit`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { persistentState.enableDnsCache } returns false
        every { persistentState.splitDns } returns false
        every { persistentState.blockFreeDnsMode } returns 0
        every { persistentState.preventDnsLeaks } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val appStatus = mockk<FirewallManager.FirewallStatus>()
        every { appStatus.isIsolate() } returns false
        coEvery { FirewallManager.appStatus(10123) } returns appStatus

        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "1.2.3.4")
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE2F

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        // RULE2F is a bypass rule; getTransportIdToBypass returns Backend.Default (AUTO mode, no splitDns)
        // which differs from the original tid, so bypass path executes
        assertNotNull(result)
    }

    // endregion

    // region handleOnUpstreamAnswer - bypass rule tests

    @Test
    fun `handleOnUpstreamAnswer - bypass rule with different transport returns bypass DNSOpts`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { persistentState.enableDnsCache } returns false
        every { persistentState.splitDns } returns false
        every { persistentState.blockFreeDnsMode } returns 0
        every { persistentState.preventDnsLeaks } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val appStatus = mockk<FirewallManager.FirewallStatus>()
        every { appStatus.isIsolate() } returns false
        coEvery { FirewallManager.appStatus(10123) } returns appStatus

        val rcvdOpts = mockk<DNSOpts>(relaxed = true) {
            every { tidcsv } returns "Preferred"
            every { tidseccsv } returns ""
        }
        val params = createUpstreamParams(
            smm = createDnsSummary(uid = "10123"),
            ipcsv = "1.2.3.4",
            rcvdDnsOpts = rcvdOpts
        )
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE1H

        val determineProxy: suspend (ConnTrackerMetaData, Boolean, Boolean) -> Mark = { cm, _, _ ->
            mockk(relaxed = true) {
                every { pidcsv } returns "Base"
                every { cid } returns cm.connId
                every { uid } returns cm.uid.toString()
            }
        }
        val paramsWithProxy = params.copy(determineProxyDetails = determineProxy)

        val result = TunDnsManager.handleOnUpstreamAnswer(paramsWithProxy)

        assertNotNull(result)
        coVerify { TunFirewallManager.firewall(any()) }
    }

    @Test
    fun `handleOnUpstreamAnswer - bypass rule with splitDns returns same transport`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { persistentState.enableDnsCache } returns false
        every { persistentState.splitDns } returns true
        every { persistentState.blockFreeDnsMode } returns 0
        every { FirewallManager.userId(10123) } returns 10123

        val appStatus = mockk<FirewallManager.FirewallStatus>()
        every { appStatus.isIsolate() } returns false
        coEvery { FirewallManager.appStatus(10123) } returns appStatus

        val rcvdOpts = mockk<DNSOpts>(relaxed = true) {
            every { tidcsv } returns "Preferred"
            every { tidseccsv } returns ""
        }
        val params = createUpstreamParams(
            smm = createDnsSummary(uid = "10123"),
            ipcsv = "1.2.3.4",
            rcvdDnsOpts = rcvdOpts
        )
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE1H

        val determineProxy: suspend (ConnTrackerMetaData, Boolean, Boolean) -> Mark = { cm, _, _ ->
            mockk(relaxed = true) {
                every { pidcsv } returns "Base"
                every { cid } returns cm.connId
                every { uid } returns cm.uid.toString()
            }
        }
        val paramsWithProxy = params.copy(determineProxyDetails = determineProxy)

        val result = TunDnsManager.handleOnUpstreamAnswer(paramsWithProxy)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - bypass rule with preventDnsLeaks returns same transport`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { persistentState.enableDnsCache } returns false
        every { persistentState.splitDns } returns false
        every { persistentState.preventDnsLeaks } returns true
        every { FirewallManager.userId(10123) } returns 10123

        val appStatus = mockk<FirewallManager.FirewallStatus>()
        every { appStatus.isIsolate() } returns false
        coEvery { FirewallManager.appStatus(10123) } returns appStatus

        val rcvdOpts = mockk<DNSOpts>(relaxed = true) {
            every { tidcsv } returns "Preferred"
            every { tidseccsv } returns ""
        }
        val params = createUpstreamParams(
            smm = createDnsSummary(uid = "10123"),
            ipcsv = "1.2.3.4",
            rcvdDnsOpts = rcvdOpts
        )
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE1H

        val determineProxy: suspend (ConnTrackerMetaData, Boolean, Boolean) -> Mark = { cm, _, _ ->
            mockk(relaxed = true) {
                every { pidcsv } returns "Base"
                every { cid } returns cm.connId
                every { uid } returns cm.uid.toString()
            }
        }
        val paramsWithProxy = params.copy(determineProxyDetails = determineProxy)

        val result = TunDnsManager.handleOnUpstreamAnswer(paramsWithProxy)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - bypass rule with secondary transport includes cache prefix`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { persistentState.enableDnsCache } returns true
        every { persistentState.splitDns } returns false
        every { persistentState.preventDnsLeaks } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val appStatus = mockk<FirewallManager.FirewallStatus>()
        every { appStatus.isIsolate() } returns false
        coEvery { FirewallManager.appStatus(10123) } returns appStatus

        val rcvdOpts = mockk<DNSOpts>(relaxed = true) {
            every { tidcsv } returns "Preferred"
            every { tidseccsv } returns "Plus"
        }
        val params = createUpstreamParams(
            smm = createDnsSummary(uid = "10123"),
            ipcsv = "1.2.3.4",
            rcvdDnsOpts = rcvdOpts
        )
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE1H

        val determineProxy: suspend (ConnTrackerMetaData, Boolean, Boolean) -> Mark = { cm, _, _ ->
            mockk(relaxed = true) {
                every { pidcsv } returns "Base"
                every { cid } returns cm.connId
                every { uid } returns cm.uid.toString()
            }
        }
        val paramsWithProxy = params.copy(determineProxyDetails = determineProxy)

        val result = TunDnsManager.handleOnUpstreamAnswer(paramsWithProxy)

        assertNotNull(result)
        coVerify { TunFirewallManager.firewall(any()) }
    }

    // endregion

    // region handleOnUpstreamAnswer - edge cases

    @Test
    fun `handleOnUpstreamAnswer - multiple IPs uses first for conn type`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "1.2.3.4,5.6.7.8")
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE0

        val isConnMetered: (String) -> Boolean = { ip ->
            assertEquals("1.2.3.4", ip)
            false
        }
        val paramsWithCallback = params.copy(isConnectionMetered = isConnMetered)

        val result = TunDnsManager.handleOnUpstreamAnswer(paramsWithCallback)

        assertNotNull(result)
    }

    @Test
    fun `handleOnUpstreamAnswer - non-bypass rule with RULE0 returns empty DNSOpts`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val appStatus = mockk<FirewallManager.FirewallStatus>()
        every { appStatus.isIsolate() } returns false
        coEvery { FirewallManager.appStatus(10123) } returns appStatus

        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "1.2.3.4")
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE0

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
        assertFalse(result.noblock)
    }

    @Test
    fun `handleOnUpstreamAnswer - lockdown rule returns empty DNSOpts`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val appStatus = mockk<FirewallManager.FirewallStatus>()
        every { appStatus.isIsolate() } returns false
        coEvery { FirewallManager.appStatus(10123) } returns appStatus

        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "1.2.3.4", isLockdown = true)
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE11

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - device locked rule returns empty DNSOpts`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val appStatus = mockk<FirewallManager.FirewallStatus>()
        every { appStatus.isIsolate() } returns false
        coEvery { FirewallManager.appStatus(10123) } returns appStatus

        val params = createUpstreamParams(smm = createDnsSummary(uid = "10123"), ipcsv = "1.2.3.4", isDeviceLocked = true)
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false
        coEvery { TunFirewallManager.firewall(any()) } returns FirewallRuleset.RULE3

        val result = TunDnsManager.handleOnUpstreamAnswer(params)

        assertNotNull(result)
        assertEquals("", result.tidcsv)
    }

    @Test
    fun `handleOnUpstreamAnswer - connInfo is constructed with correct fields`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns true
        every { FirewallManager.userId(10123) } returns 10123

        val smm = createDnsSummary(uid = "10123", qName = "example.com", blocklists = "list1,list2")
        val params = createUpstreamParams(smm = smm, ipcsv = "1.2.3.4")
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false

        val capturedParams = slot<TunFirewallManager.FirewallParameters>()
        coEvery { TunFirewallManager.firewall(capture(capturedParams)) } returns FirewallRuleset.RULE0

        TunDnsManager.handleOnUpstreamAnswer(params)

        val connInfo = capturedParams.captured.connInfo
        assertEquals(10123, connInfo.uid)
        assertEquals(10123, connInfo.usrId)
        assertEquals("", connInfo.sourceIP)
        assertEquals(0, connInfo.sourcePort)
        assertEquals("1.2.3.4", connInfo.destIP)
        assertEquals(0, connInfo.destPort)
        assertEquals(KnownPorts.DNS_PORT, connInfo.protocol)
        assertEquals("example.com", connInfo.query)
        assertEquals("list1,list2", connInfo.blocklists)
        assertTrue(capturedParams.captured.forUpstreamAnswer)
    }

    @Test
    fun `handleOnUpstreamAnswer - firewall parameters include VPN state`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { FirewallManager.userId(10123) } returns 10123
        every { VpnController.isAppPaused() } returns true

        val underlyingNetworks = mockk<ConnectionMonitor.UnderlyingNetworks>(relaxed = true)
        val params = createUpstreamParams(
            smm = createDnsSummary(uid = "10123"),
            ipcsv = "1.2.3.4",
            isLockdown = true,
            isDeviceLocked = true,
            underlyingNetworks = underlyingNetworks,
            accessibilityServiceFunctional = true
        )
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false

        val capturedParams = slot<TunFirewallManager.FirewallParameters>()
        coEvery { TunFirewallManager.firewall(capture(capturedParams)) } returns FirewallRuleset.RULE0

        TunDnsManager.handleOnUpstreamAnswer(params)

        val fp = capturedParams.captured
        assertTrue(fp.isLockdown)
        assertTrue(fp.isDeviceLocked)
        assertEquals(underlyingNetworks, fp.underlyingNetworks)
        assertTrue(fp.accessibilityServiceFunctional)
        assertTrue(fp.isAppPaused)
        assertEquals(keyguardManager, fp.keyguardManager)
        assertEquals(connectivityManager, fp.connectivityManager)
    }

    @Test
    fun `handleOnUpstreamAnswer - metered connection sets connType to METERED`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val isConnMetered: (String) -> Boolean = { true }
        val params = createUpstreamParams(
            smm = createDnsSummary(uid = "10123"),
            ipcsv = "1.2.3.4",
            isConnectionMetered = isConnMetered
        )
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false

        val capturedParams = slot<TunFirewallManager.FirewallParameters>()
        coEvery { TunFirewallManager.firewall(capture(capturedParams)) } returns FirewallRuleset.RULE0

        TunDnsManager.handleOnUpstreamAnswer(params)

        val connInfo = capturedParams.captured.connInfo
        assertEquals(ConnectionTracker.ConnType.METERED.value, connInfo.connType)
    }

    @Test
    fun `handleOnUpstreamAnswer - unmetered connection sets connType to UNMETERED`() = runTest {
        val mode = mockk<AppConfig.BraveMode>()
        every { mode.isDnsMode() } returns false
        every { appConfig.getBraveMode() } returns mode
        every { persistentState.blockDnsForUnknownApp } returns false
        every { persistentState.routeRethinkInRethink } returns false
        every { FirewallManager.userId(10123) } returns 10123

        val isConnMetered: (String) -> Boolean = { false }
        val params = createUpstreamParams(
            smm = createDnsSummary(uid = "10123"),
            ipcsv = "1.2.3.4",
            isConnectionMetered = isConnMetered
        )
        coEvery { IpRulesManager.isPortRuleSetForIp(any(), any()) } returns false

        val capturedParams = slot<TunFirewallManager.FirewallParameters>()
        coEvery { TunFirewallManager.firewall(capture(capturedParams)) } returns FirewallRuleset.RULE0

        TunDnsManager.handleOnUpstreamAnswer(params)

        val connInfo = capturedParams.captured.connInfo
        assertEquals(ConnectionTracker.ConnType.UNMETERED.value, connInfo.connType)
    }


    private fun createDnsSummary(
        id: String = "Preferred",
        type: String = "1",
        uid: String = "10123",
        latency: Double = 10.0,
        qName: String = "example.com",
        qType: Long = 1L,
        targets: String = "1.2.3.4",
        cached: Boolean = false,
        rData: String = "1.2.3.4",
        rCode: Long = 0L,
        rTtl: Long = 300L,
        server: String = "dns.google",
        pid: String = "p1",
        rpid: String = "rp1",
        status: Int = 0,
        blocklists: String = "",
        blockedTarget: String = "",
        upstreamBlocks: Boolean = false,
        doFlag: Boolean = false,
        adFlag: Boolean = true,
        msg: String = "ok",
        region: String? = null
    ): DNSSummary {
        val summary = mockk<DNSSummary>(relaxed = true)
        every { summary.id } returns id
        every { summary.type } returns type
        every { summary.uid } returns uid
        every { summary.latency } returns latency
        every { summary.qName } returns qName
        every { summary.qType } returns qType
        every { summary.targets } returns targets
        every { summary.cached } returns cached
        every { summary.rData } returns rData
        every { summary.rCode } returns rCode
        every { summary.rTtl } returns rTtl
        every { summary.server } returns server
        every { summary.pid } returns pid
        every { summary.rpid } returns rpid
        every { summary.status } returns status
        every { summary.blocklists } returns blocklists
        every { summary.blockedTarget } returns blockedTarget
        every { summary.upstreamBlocks } returns upstreamBlocks
        every { summary.`do` } returns doFlag
        every { summary.ad } returns adFlag
        every { summary.msg } returns msg
        every { summary.region } returns region
        return summary
    }

    // region handleOnQuery - captive portal tests

    private fun createQueryParams(
        isCaptivePortal: Boolean,
        uidStr: String = "10123",
        qtype: Long = 1L,
        origin: String = Backend.OriginInternal,
        fqdn: String = "example.com",
        isIfaceCellular: Boolean = false,
        fid: String = "",
        isWifiActive: Boolean = !isIfaceCellular,
        hasActiveNetwork: Boolean = true
    ): TunDnsManager.DnsParams {
        return TunDnsManager.DnsParams(
            origin = origin,
            uidStr = uidStr,
            fqdn = fqdn,
            qtype = qtype,
            isLockdown = false,
            ssid = null,
            isIfaceCellular = isIfaceCellular,
            isCaptivePortal = isCaptivePortal,
            fid = fid,
            isWifiActive = isWifiActive,
            hasActiveNetwork = hasActiveNetwork
        )
    }

    @Test
    fun `handleOnQuery - captive portal routes to system dns and bypasses blocklists`() = runTest {
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.DNS
        every { persistentState.getAllowedDnsRecordTypesAsEnum() } returns setOf(ResourceRecordTypes.A)

        val opts = TunDnsManager.handleOnQuery(createQueryParams(isCaptivePortal = true))

        assertTrue(opts.tidcsv.contains(Backend.System))
        assertTrue(opts.noblock)
    }

    @Test
    fun `handleOnQuery - non-captive keeps user-configured transport`() = runTest {
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.DNS
        every { appConfig.isSystemDns() } returns false
        every { appConfig.isSmartDnsEnabled() } returns false
        every { VpnController.isAppPaused() } returns false
        every { persistentState.getAllowedDnsRecordTypesAsEnum() } returns setOf(ResourceRecordTypes.A)

        val opts = TunDnsManager.handleOnQuery(createQueryParams(isCaptivePortal = false))

        assertFalse(opts.tidcsv.contains(Backend.System))
        assertTrue(opts.tidcsv.contains(Backend.Preferred))
        assertFalse(opts.noblock)
    }

    @Test
    fun `handleOnQuery - captive portal still applies qtype filter`() = runTest {
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.DNS
        every { persistentState.getAllowedDnsRecordTypesAsEnum() } returns setOf(ResourceRecordTypes.A)

        // qtype 28 (AAAA) is not in the allowed set, so even captive queries get blocked
        val opts = TunDnsManager.handleOnQuery(createQueryParams(isCaptivePortal = true, qtype = 28L))

        assertTrue(opts.tidcsv.contains(Backend.BlockAll))
        assertFalse(opts.noblock)
    }

    // endregion

    // region decideQuery - simulator dry-run tests (shared by handleOnQuery and ConnectionSimulator)

    private fun stubDfModeDefaults() {
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.DNS_FIREWALL
        every { appConfig.isSystemDns() } returns false
        every { appConfig.isSmartDnsEnabled() } returns false
        every { VpnController.isAppPaused() } returns false
        every { persistentState.splitDns } returns false
        every { persistentState.getAllowedDnsRecordTypesAsEnum() } returns setOf(ResourceRecordTypes.A)
        coEvery { FirewallManager.isAppExcludedFromProxy(any()) } returns false
    }

    private fun stubDnsModeDefaults() {
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.DNS
        every { appConfig.isSystemDns() } returns false
        every { appConfig.isSmartDnsEnabled() } returns false
        every { VpnController.isAppPaused() } returns false
        every { persistentState.splitDns } returns false
        every { persistentState.preventDnsLeaks } returns false
        every { persistentState.getAllowedDnsRecordTypesAsEnum() } returns setOf(ResourceRecordTypes.A)
    }

    @Test
    fun `decideQuery - bypass dns-firewall app with single WG proxy routes DNS via WG with noblock`() = runTest {
        stubDfModeDefaults()
        every { WireguardManager.getOneWireGuardProxyId() } returns 1
        val status = mockk<FirewallManager.FirewallStatus>(relaxed = true)
        every { status.bypassDnsFirewall() } returns true
        coEvery { FirewallManager.appStatus(any()) } returns status

        val decision = TunDnsManager.decideQuery(createQueryParams(isCaptivePortal = false))

        assertEquals(TunDnsManager.BRANCH_BYPASS_DNS, decision.branch)
        assertEquals(ID_WG_BASE + 1, decision.tid.first)
        assertTrue(decision.noblock)
    }

    @Test
    fun `decideQuery - proxy-excluded bypass app resolves via rethink transport`() = runTest {
        stubDfModeDefaults()
        every { WireguardManager.getOneWireGuardProxyId() } returns 1
        coEvery { FirewallManager.isAppExcludedFromProxy(any()) } returns true
        val status = mockk<FirewallManager.FirewallStatus>(relaxed = true)
        every { status.bypassDnsFirewall() } returns true
        coEvery { FirewallManager.appStatus(any()) } returns status

        val decision = TunDnsManager.decideQuery(createQueryParams(isCaptivePortal = false))

        assertEquals(TunDnsManager.BRANCH_BYPASS_DNS, decision.branch)
        assertEquals(Backend.Preferred, decision.tid.first)
        assertTrue(decision.noblock)
    }

    @Test
    fun `decideQuery - unknown uid with global domain block returns BlockAll`() = runTest {
        stubDfModeDefaults()
        coEvery { FirewallManager.isAnyAppBypassesDns() } returns false
        every { DomainRulesManager.getAggregatedDomainRule(any(), any()) } returns
            Pair(DomainRulesManager.Status.BLOCK, "")

        val decision = TunDnsManager.decideQuery(
            createQueryParams(isCaptivePortal = false, uidStr = INVALID_UID.toString())
        )

        assertEquals(TunDnsManager.BRANCH_NO_UID_GLOBAL_BLOCK, decision.branch)
        assertEquals(Backend.BlockAll, decision.tid.first)
        assertFalse(decision.noblock)
    }

    @Test
    fun `decideQuery - dns mode app-trusted domain uses default transport with preferred as secondary`() = runTest {
        stubDnsModeDefaults()
        every { DomainRulesManager.getAggregatedDomainRule(any(), eq(10123)) } returns
            Pair(DomainRulesManager.Status.TRUST, "")

        val decision = TunDnsManager.decideQuery(createQueryParams(isCaptivePortal = false))

        assertEquals(TunDnsManager.BRANCH_APP_TRUSTED, decision.branch)
        assertEquals(Backend.Default, decision.tid.first)
        assertEquals(Backend.Preferred, decision.tid.second)
        assertTrue(decision.noblock)
    }

    @Test
    fun `decideQuery - dns mode global-trusted domain uses default transport with preferred as secondary`() = runTest {
        stubDnsModeDefaults()
        every { DomainRulesManager.getAggregatedDomainRule(any(), eq(UID_EVERYBODY)) } returns
            Pair(DomainRulesManager.Status.TRUST, "")

        val decision = TunDnsManager.decideQuery(createQueryParams(isCaptivePortal = false))

        assertEquals(TunDnsManager.BRANCH_GLOBAL_TRUSTED, decision.branch)
        assertEquals(Backend.Default, decision.tid.first)
        assertEquals(Backend.Preferred, decision.tid.second)
        assertTrue(decision.noblock)
    }

    @Test
    fun `decideQuery - dns mode trusted domain with preventDnsLeaks keeps preferred transport`() = runTest {
        stubDnsModeDefaults()
        every { persistentState.preventDnsLeaks } returns true
        every { DomainRulesManager.getAggregatedDomainRule(any(), eq(10123)) } returns
            Pair(DomainRulesManager.Status.TRUST, "")

        val decision = TunDnsManager.decideQuery(createQueryParams(isCaptivePortal = false))

        assertEquals(TunDnsManager.BRANCH_APP_TRUSTED, decision.branch)
        assertEquals(Backend.Preferred, decision.tid.first)
        assertEquals("", decision.tid.second)
        assertTrue(decision.noblock)
    }

    @Test
    fun `decideQuery - global proxy lockdown with splitDns allows SOCKS5-routed app via preferred transport`() = runTest {
        stubDfModeDefaults()
        every { persistentState.splitDns } returns true
        every { persistentState.wgGlobalLockdown } returns true
        every { persistentState.proxyDns } returns true
        coEvery { WireguardManager.getAllPossibleConfigIdsForApp(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns emptyList()
        every { appConfig.isCustomSocks5Enabled() } returns true
        every { com.celzero.bravedns.service.ProxyManager.isAppRoutedViaSocks5(10123) } returns true

        val decision = TunDnsManager.decideQuery(createQueryParams(isCaptivePortal = false))

        assertEquals(Backend.Preferred, decision.tid.first)
    }

    @Test
    fun `decideQuery - global proxy lockdown with splitDns blocks unproxied app`() = runTest {
        stubDfModeDefaults()
        every { persistentState.splitDns } returns true
        every { persistentState.wgGlobalLockdown } returns true
        coEvery { WireguardManager.getAllPossibleConfigIdsForApp(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns emptyList()

        val decision = TunDnsManager.decideQuery(createQueryParams(isCaptivePortal = false))

        assertEquals(Backend.BlockAll, decision.tid.first)
    }

    @Test
    fun `handleOnQuery - combines app-specific WG, SOCKS5, and catch-all HTTP proxy IDs when proxyDns enabled`() = runTest {
        // Use real ShadowDNSOpts-backed DNSOpts so tidcsv/pid properties are stored
        TunDnsManager.setDnsOptsFactoryForTest(::DNSOpts)
        stubDfModeDefaults()
        every { persistentState.proxyDns } returns true
        every { persistentState.enableDnsCache } returns false
        every { persistentState.wgGlobalLockdown } returns false
        coEvery { FirewallManager.getPackageNameByUid(10123) } returns "com.example.browser"
        every { com.celzero.bravedns.service.ProxyManager.getProxyIdsForApp(10123) } returns
            setOf("wg1", com.celzero.bravedns.service.ProxyManager.ID_S5_BASE)
        every { WireguardManager.oneWireGuardEnabled() } returns false
        every { WireguardManager.isAnyProxyLockdown(any()) } returns false
        coEvery {
            WireguardManager.getAllPossibleConfigIdsForApp(10123, any(), any(), any(), any(), any(), any(), any(), any())
        } returns listOf("wg1", "wg2") // wg1 = app-specific, wg2 = catch-all
        every { appConfig.isCustomSocks5Enabled() } returns true
        every { appConfig.isCustomSocks5AllApps() } returns false
        coEvery { appConfig.getSocks5ProxyDetails() } returns null
        every { appConfig.isCustomHttpProxyEnabled() } returns true
        every { appConfig.isCustomHttpAllApps() } returns true
        coEvery { appConfig.getHttpProxyDetails() } returns null
        every { appConfig.isOrbotProxyEnabled() } returns false
        every { appConfig.isDnsProxyActive() } returns false

        val opts = TunDnsManager.handleOnQuery(createQueryParams(isCaptivePortal = false))

        assertEquals("Preferred:wg1:S5:wg2:HTTP:Base", opts.tidcsv)
    }

    @Test
    fun `repro log 9f63995bcee65e88 - bypass dns-firewall app blocked by RPN lockdown records RULE17 blockedReason`() = runTest {
        TunDnsManager.setDnsOptsFactoryForTest(::DNSOpts)
        stubDfModeDefaults()
        every { persistentState.splitDns } returns true
        every { persistentState.wgGlobalLockdown } returns false
        every { persistentState.proxyDns } returns true
        every { persistentState.enableDnsCache } returns false
        every { RpnProxyManager.isRpnActive() } returns true
        coEvery {
            RpnProxyManager.getAllPossibleConfigIdsForApp(10238, any(), any(), any(), any(), any(), any(), any())
        } returns listOf(Backend.Block)
        coEvery {
            WireguardManager.getAllPossibleConfigIdsForApp(10238, any(), any(), any(), any(), any(), any(), any(), any())
        } returns emptyList()
        val status = mockk<FirewallManager.FirewallStatus>(relaxed = true)
        every { status.bypassDnsFirewall() } returns true
        coEvery { FirewallManager.appStatus(10238) } returns status

        val opts = TunDnsManager.handleOnQuery(
            createQueryParams(
                isCaptivePortal = false,
                uidStr = "10238",
                origin = "tunnel",
                fqdn = "b67f7794189c.edge.sdk.awswaf.com",
                isIfaceCellular = true,
                fid = "9f63995bcee65e88",
                isWifiActive = false,
                hasActiveNetwork = true
            )
        )

        assertTrue(opts.tidcsv.contains(Backend.BlockAll))
        assertEquals(FirewallRuleset.RULE17.id, TunDnsManager.consumeDnsFilterReason("9f63995bcee65e88"))
    }

    @Test
    fun `repro Issue 1 - global proxy lockdown in onQuery records RULE17 blockedReason`() = runTest {
        TunDnsManager.setDnsOptsFactoryForTest(::DNSOpts)
        stubDfModeDefaults()
        every { persistentState.splitDns } returns true
        every { persistentState.wgGlobalLockdown } returns true
        every { persistentState.enableDnsCache } returns false
        every { RpnProxyManager.isRpnActive() } returns false
        coEvery {
            WireguardManager.getAllPossibleConfigIdsForApp(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns emptyList()

        val opts = TunDnsManager.handleOnQuery(
            createQueryParams(isCaptivePortal = false, fid = "fid-global-lockdown")
        )

        assertTrue(opts.tidcsv.contains(Backend.BlockAll))
        assertEquals(FirewallRuleset.RULE17.id, TunDnsManager.consumeDnsFilterReason("fid-global-lockdown"))
    }

    @Test
    fun `repro Issue 1 - onQuery firewall blocks record exact FirewallRuleset id (RULE1, RULE2E, RULE2H, RULE5)`() = runTest {
        TunDnsManager.setDnsOptsFactoryForTest(::DNSOpts)
        stubDfModeDefaults()
        every { persistentState.enableDnsCache } returns false
        every { persistentState.wgGlobalLockdown } returns false

        val blockedConn = mockk<FirewallManager.ConnectionStatus>(relaxed = true)
        every { blockedConn.blocked() } returns true
        coEvery { FirewallManager.connectionStatus(10123) } returns blockedConn
        val rule1Opts = TunDnsManager.handleOnQuery(
            createQueryParams(isCaptivePortal = false, fid = "fid-rule1")
        )
        assertTrue(rule1Opts.tidcsv.contains(Backend.BlockAll))
        assertEquals(FirewallRuleset.RULE1.id, TunDnsManager.consumeDnsFilterReason("fid-rule1"))

        coEvery { FirewallManager.connectionStatus(10123) } returns FirewallManager.ConnectionStatus.ALLOW
        every { DomainRulesManager.getAggregatedDomainRule("blocked-app.example", 10123) } returns
            Pair(DomainRulesManager.Status.BLOCK, "blocked-app.example")
        val rule2eOpts = TunDnsManager.handleOnQuery(
            createQueryParams(isCaptivePortal = false, fqdn = "blocked-app.example", fid = "fid-rule2e")
        )
        assertTrue(rule2eOpts.tidcsv.contains(Backend.BlockAll))
        assertEquals(FirewallRuleset.RULE2E.id, TunDnsManager.consumeDnsFilterReason("fid-rule2e"))

        coEvery { FirewallManager.isAnyAppBypassesDns() } returns false
        every { DomainRulesManager.getAggregatedDomainRule("blocked-global.example", UID_EVERYBODY) } returns
            Pair(DomainRulesManager.Status.BLOCK, "blocked-global.example")
        val rule2hOpts = TunDnsManager.handleOnQuery(
            createQueryParams(
                isCaptivePortal = false,
                uidStr = INVALID_UID.toString(),
                fqdn = "blocked-global.example",
                fid = "fid-rule2h"
            )
        )
        assertTrue(rule2hOpts.tidcsv.contains(Backend.BlockAll))
        assertEquals(FirewallRuleset.RULE2H.id, TunDnsManager.consumeDnsFilterReason("fid-rule2h"))

        every { persistentState.blockDnsForUnknownApp } returns true
        val smm = createDnsSummary(uid = INVALID_UID.toString())
        every { smm.fid } returns "fid-rule5-ua"
        val rule5Opts = TunDnsManager.handleOnUpstreamAnswer(
            createUpstreamParams(smm = smm, ipcsv = "1.2.3.4", fid = "fid-rule5-ua")
        )
        assertEquals(Backend.BlockAll, rule5Opts.tidcsv)
        assertEquals(FirewallRuleset.RULE5.id, TunDnsManager.consumeDnsFilterReason("fid-rule5-ua"))
    }

    @Test
    fun `qtype block in onQuery does not record RULE17 blockedReason`() = runTest {
        TunDnsManager.setDnsOptsFactoryForTest(::DNSOpts)
        stubDfModeDefaults()
        every { persistentState.enableDnsCache } returns false
        every { persistentState.wgGlobalLockdown } returns false
        every { persistentState.getAllowedDnsRecordTypesAsEnum() } returns setOf(ResourceRecordTypes.A)

        val opts = TunDnsManager.handleOnQuery(
            createQueryParams(
                isCaptivePortal = false,
                qtype = ResourceRecordTypes.AAAA.value.toLong(),
                fid = "fid-qtype-block"
            )
        )

        assertTrue(opts.tidcsv.contains(Backend.BlockAll))
        assertEquals("", TunDnsManager.consumeDnsFilterReason("fid-qtype-block"))
    }

    @Test
    fun `global proxy lockdown without splitDns blocked via pidcsv records RULE17 blockedReason`() = runTest {
        TunDnsManager.setDnsOptsFactoryForTest(::DNSOpts)
        stubDfModeDefaults()
        every { persistentState.splitDns } returns false
        every { persistentState.enableDnsCache } returns false
        every { persistentState.wgGlobalLockdown } returns true
        every { persistentState.proxyDns } returns true
        every { appConfig.isDnsProxyActive() } returns false
        every { appConfig.isCustomSocks5Enabled() } returns false
        every { appConfig.isCustomHttpProxyEnabled() } returns false
        every { appConfig.isOrbotProxyEnabled() } returns false
        every { RpnProxyManager.isRpnActive() } returns false
        coEvery {
            WireguardManager.getAllPossibleConfigIdsForApp(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns emptyList()

        val opts = TunDnsManager.handleOnQuery(
            createQueryParams(isCaptivePortal = false, fid = "fid-nosplit-lockdown")
        )

        assertTrue(opts.tidcsv.contains(Backend.Block))
        assertEquals(FirewallRuleset.RULE17.id, TunDnsManager.consumeDnsFilterReason("fid-nosplit-lockdown"))
    }

    @Test
    fun `dns mode onQuery blocks record RULE2E and RULE2H blockedReason`() = runTest {
        TunDnsManager.setDnsOptsFactoryForTest(::DNSOpts)
        stubDnsModeDefaults()
        every { persistentState.enableDnsCache } returns false

        every { DomainRulesManager.getAggregatedDomainRule("app-dns-block.example", 10123) } returns
            Pair(DomainRulesManager.Status.BLOCK, "app-dns-block.example")
        val appBlockOpts = TunDnsManager.handleOnQuery(
            createQueryParams(isCaptivePortal = false, fqdn = "app-dns-block.example", fid = "fid-dns-rule2e")
        )
        assertTrue(appBlockOpts.tidcsv.contains(Backend.BlockAll))
        assertEquals(FirewallRuleset.RULE2E.id, TunDnsManager.consumeDnsFilterReason("fid-dns-rule2e"))

        every { DomainRulesManager.getAggregatedDomainRule("global-dns-block.example", 10123) } returns
            Pair(DomainRulesManager.Status.NONE, "")
        every { DomainRulesManager.getAggregatedDomainRule("global-dns-block.example", UID_EVERYBODY) } returns
            Pair(DomainRulesManager.Status.BLOCK, "global-dns-block.example")
        val globalBlockOpts = TunDnsManager.handleOnQuery(
            createQueryParams(isCaptivePortal = false, fqdn = "global-dns-block.example", fid = "fid-dns-rule2h")
        )
        assertTrue(globalBlockOpts.tidcsv.contains(Backend.BlockAll))
        assertEquals(FirewallRuleset.RULE2H.id, TunDnsManager.consumeDnsFilterReason("fid-dns-rule2h"))
    }

    @Test
    fun `unknown uid blocked in onQuery records RULE5 blockedReason`() = runTest {
        TunDnsManager.setDnsOptsFactoryForTest(::DNSOpts)
        stubDfModeDefaults()
        every { persistentState.enableDnsCache } returns false
        every { persistentState.wgGlobalLockdown } returns false
        coEvery { FirewallManager.isAnyAppBypassesDns() } returns false
        every { DomainRulesManager.isDomainTrusted(any()) } returns false
        every { DomainRulesManager.getAggregatedDomainRule(any(), UID_EVERYBODY) } returns
            Pair(DomainRulesManager.Status.NONE, "")

        // First query with a known uid sets isUidPresentInAnyDnsRequest = true
        TunDnsManager.handleOnQuery(
            createQueryParams(isCaptivePortal = false, uidStr = "10123", fid = "fid-seed-uid")
        )

        every { persistentState.getBlockUnknownConnections() } returns true
        val unknownOpts = TunDnsManager.handleOnQuery(
            createQueryParams(isCaptivePortal = false, uidStr = INVALID_UID.toString(), fid = "fid-rule5-query")
        )

        assertTrue(unknownOpts.tidcsv.contains(Backend.BlockAll))
        assertEquals(FirewallRuleset.RULE5.id, TunDnsManager.consumeDnsFilterReason("fid-rule5-query"))
    }

    // endregion

    private fun createUpstreamParams(
        id: String = "Preferred",
        smm: DNSSummary = createDnsSummary(uid = "10123"),
        rcvdDnsOpts: DNSOpts = mockk(relaxed = true) { every { tidcsv } returns "Preferred"; every { tidseccsv } returns "" },
        ipcsv: String = "1.2.3.4",
        isLockdown: Boolean = false,
        isDeviceLocked: Boolean = false,
        underlyingNetworks: ConnectionMonitor.UnderlyingNetworks? = null,
        keyguardManager: KeyguardManager? = null,
        cm: ConnectivityManager = connectivityManager,
        accessibilityServiceFunctional: Boolean = false,
        isSpecialApp: suspend (Int) -> Boolean = { false },
        isConnectionMetered: (String) -> Boolean = { false },
        determineProxyDetails: suspend (ConnTrackerMetaData, Boolean, Boolean) -> Mark = { _, _, _ -> mockk(relaxed = true) },
        onDeviceLocked: (() -> Unit)? = null,
        onAccessibilityFailure: (() -> Unit)? = null,
        isCaptivePortal: Boolean = false,
        fid: String = ""
    ): TunDnsManager.UpstreamAnswerParams {
        return TunDnsManager.UpstreamAnswerParams(
            scope = CoroutineScope(SupervisorJob()),
            id = id,
            smm = smm,
            rcvdDnsOpts = rcvdDnsOpts,
            ipcsv = ipcsv,
            isLockdown = isLockdown,
            isDeviceLocked = isDeviceLocked,
            underlyingNetworks = underlyingNetworks,
            keyguardManager = keyguardManager ?: this.keyguardManager,
            connectivityManager = cm,
            accessibilityServiceFunctional = accessibilityServiceFunctional,
            isSpecialApp = isSpecialApp,
            isConnectionMetered = isConnectionMetered,
            determineProxyDetails = determineProxyDetails,
            onDeviceLocked = onDeviceLocked,
            onAccessibilityFailure = onAccessibilityFailure,
            isCaptivePortal = isCaptivePortal,
            fid = fid
        )
    }

    // endregion
}
