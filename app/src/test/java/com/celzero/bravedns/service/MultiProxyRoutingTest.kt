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

import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.data.ConnTrackerMetaData
import com.celzero.bravedns.database.ProxyEndpoint
import com.celzero.bravedns.database.ProxyEndpoint.Companion.DEFAULT_PROXY_TYPE
import com.celzero.bravedns.net.manager.ConnectionTracer
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.ui.activity.HttpProxyConfigActivity
import com.celzero.bravedns.util.Constants
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.intra.Mark
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.AfterClass
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import com.celzero.bravedns.shadows.LenientResourcesShadow
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.shadows.ShadowGoSeq
import com.celzero.bravedns.shadows.ShadowMark
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28],
    shadows = [ShadowBackend::class, ShadowGoSeq::class, ShadowMark::class, LenientResourcesShadow::class]
)
class MultiProxyRoutingTest {

    private lateinit var context: Context

    companion object {
        // TunFlowManager is a singleton whose Koin `by inject()` delegates cache their first
        // resolved instances across the JVM. Keep single shared mocks and clearMocks per test.
        private val appConfig = mockk<AppConfig>(relaxed = true)
        private val persistentState = mockk<PersistentState>(relaxed = true)
        private val netLogTracker = mockk<NetLogTracker>(relaxed = true)
        private val activityAggregator = mockk<LogActivityAggregator>(relaxed = true)

        @BeforeClass
        @JvmStatic
        fun setUpClass() {
            try { stopKoin() } catch (_: Exception) {}
            startKoin {
                modules(
                    module {
                        single { appConfig }
                        single { persistentState }
                        single { netLogTracker }
                        single { activityAggregator }
                    }
                )
            }
        }

        @AfterClass
        @JvmStatic
        fun tearDownClass() {
            stopKoin()
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        clearMocks(appConfig, persistentState, netLogTracker, activityAggregator)

        TunFlowManager.setMarkFactoryForTest {
            var pidcsv = ""
            var cid = ""
            var uid = ""
            mockk<Mark>(relaxed = true).apply {
                every { getPIDCSV() } answers { pidcsv }
                every { setPIDCSV(any()) } answers { pidcsv = firstArg<String?>().orEmpty() }
                every { getCID() } answers { cid }
                every { setCID(any()) } answers { cid = firstArg<String?>().orEmpty() }
                every { getUID() } answers { uid }
                every { setUID(any()) } answers { uid = firstArg<String?>().orEmpty() }
            }
        }

        mockkObject(FirewallManager)
        mockkObject(ProxyManager)
        mockkObject(WireguardManager)
        mockkObject(RpnProxyManager)

        coEvery { FirewallManager.isAppExcludedFromProxy(any()) } returns false
        coEvery { FirewallManager.getPackageNameByUid(any()) } returns "com.example.app"
        every { ProxyManager.getProxyIdsForApp(any()) } returns emptySet()
        every { RpnProxyManager.isRpnActive() } returns false
        coEvery { RpnProxyManager.isAnyProxyLockdown(any()) } returns false
        coEvery {
            RpnProxyManager.getAllPossibleConfigIdsForApp(any(), any(), any(), any(), any(), any(), any(), any())
        } returns emptyList()
        every { WireguardManager.oneWireGuardEnabled() } returns false
        every { WireguardManager.getOneWireGuardProxyId() } returns null
        every { WireguardManager.isAnyProxyLockdown(any()) } returns false
        coEvery {
            WireguardManager.getAllPossibleConfigIdsForApp(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns emptyList()

        every { persistentState.autoProxyEnabled } returns false
        every { persistentState.wgGlobalLockdown } returns false
        every { appConfig.isCustomSocks5Enabled() } returns false
        every { appConfig.isCustomSocks5AllApps() } returns false
        every { appConfig.isCustomHttpProxyEnabled() } returns false
        every { appConfig.isCustomHttpAllApps() } returns false
        every { appConfig.isOrbotProxyEnabled() } returns false
        every { appConfig.isDnsProxyActive() } returns false
    }

    @After
    fun tearDown() {
        TunFlowManager.setMarkFactoryForTest(::Mark)
        TunFlowManager.clear()
        unmockkObject(FirewallManager)
        unmockkObject(ProxyManager)
        unmockkObject(WireguardManager)
        unmockkObject(RpnProxyManager)
    }

    private fun createFlowContext(
        cm: ConnectivityManager = mockk(relaxed = true),
        underlyingNetworks: ConnectionMonitor.UnderlyingNetworks? = null,
        observedNetworks: List<ConnectionMonitor.NetworkProperties> = emptyList(),
        recentlyLostHandles: Set<Long> = emptySet(),
    ): TunFlowManager.FlowContext {
        return TunFlowManager.FlowContext(
            connectivityManager = cm,
            underlyingNetworks = underlyingNetworks,
            keyguardManager = null,
            vpnAdapter = null,
            connTracer = mockk<ConnectionTracer>(relaxed = true),
            prevDns = emptySet(),
            isPrimaryUser = true,
            context = context,
            notificationManager = mockk<NotificationManager>(relaxed = true),
            scope = CoroutineScope(SupervisorJob()),
            isLockdownEnabled = { false },
            isAppPaused = { false },
            accessibilityServiceFunctional = { true },
            onAccessibilityFailure = {},
            onVpnLockdownStateChanged = {},
            handleWgOrRpnProxiesToPing = {},
            isIfaceCellular = { false },
            isIfaceMetered = { false },
            isActiveIfaceCellular = { false },
            isActiveIfaceMetered = { false },
            observedNetworks = observedNetworks,
            recentlyLostHandles = recentlyLostHandles,
        )
    }

    private fun networkWithHandle(handle: Long): Network {
        return mockk {
            every { networkHandle } returns handle
        }
    }

    private fun capsFor(
        hasWifi: Boolean = false,
        hasCellular: Boolean = false,
        hasVpn: Boolean = false,
    ): NetworkCapabilities {
        return mockk {
            every { hasTransport(any()) } returns false
            every { hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns hasWifi
            every { hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) } returns hasCellular
            every { hasTransport(NetworkCapabilities.TRANSPORT_VPN) } returns hasVpn
            every { hasCapability(any()) } returns false
            every { hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
            every { hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) } returns hasWifi
        }
    }

    private fun netProp(
        handle: Long,
        hasWifi: Boolean,
        ssid: String? = if (hasWifi) "HomeWifi" else null,
    ): ConnectionMonitor.NetworkProperties {
        return ConnectionMonitor.NetworkProperties(
            network = networkWithHandle(handle),
            capabilities = capsFor(hasWifi = hasWifi, hasCellular = !hasWifi),
            linkProperties = null,
            networkType = if (hasWifi) "WiFi" else "Cellular",
            ssid = ssid
        )
    }

    private fun underlyingNetworks(
        v4: List<ConnectionMonitor.NetworkProperties> = emptyList(),
        v6: List<ConnectionMonitor.NetworkProperties> = emptyList(),
        useActive: Boolean = true,
        activeSsid: String? = null,
    ): ConnectionMonitor.UnderlyingNetworks {
        return ConnectionMonitor.UnderlyingNetworks(
            ipv4Net = v4,
            ipv6Net = v6,
            vpnRoutes = null,
            useActive = useActive,
            minMtu = 1500,
            isActiveNetworkMetered = false,
            isActiveNetworkCellular = false,
            activeSsid = activeSsid,
            lastUpdated = 1L,
            dnsServers = emptyMap()
        )
    }

    private fun stubDualCatchAllAutomationProxies(
        enableWg: Boolean = true,
        enableRpn: Boolean = false
    ) {
        val homeSsidRule = """[{"name":"HomeWifi","type":"equal_exact"}]"""
        fun evaluateDualIds(
            ssidProxyId: String,
            mobileProxyId: String,
            usesMobileNw: Boolean,
            ssid: String,
            isWifiActive: Boolean,
            hasActiveNetwork: Boolean
        ): List<String> {
            val ids = mutableListOf<String>()
            val ssidDecision = ProxyAutomationEvaluator.evaluate(
                mobileOnly = false,
                isMobileActive = usesMobileNw,
                ssidBased = true,
                isWifiActive = isWifiActive,
                hasActiveNetwork = hasActiveNetwork,
                configuredSsids = homeSsidRule,
                ssid = ssid,
                matchesSsidList = { _, current -> current.equals("HomeWifi", ignoreCase = true) }
            )
            if (ssidDecision.canResume) ids.add(ssidProxyId)
            val mobileDecision = ProxyAutomationEvaluator.evaluate(
                mobileOnly = true,
                isMobileActive = usesMobileNw,
                ssidBased = false,
                isWifiActive = isWifiActive,
                hasActiveNetwork = hasActiveNetwork,
                configuredSsids = "",
                ssid = ssid,
                matchesSsidList = { _, _ -> false }
            )
            if (mobileDecision.canResume) ids.add(mobileProxyId)
            return ids
        }

        if (enableWg) {
            coEvery {
                WireguardManager.getAllPossibleConfigIdsForApp(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } answers {
                evaluateDualIds(
                    ssidProxyId = "wg1",
                    mobileProxyId = "wg2",
                    usesMobileNw = arg(4),
                    ssid = arg(5),
                    isWifiActive = arg(7),
                    hasActiveNetwork = arg(8)
                )
            }
        }
        if (enableRpn) {
            every { RpnProxyManager.isRpnActive() } returns true
            coEvery {
                RpnProxyManager.getAllPossibleConfigIdsForApp(any(), any(), any(), any(), any(), any(), any(), any())
            } answers {
                evaluateDualIds(
                    ssidProxyId = "${Backend.RpnWin}US",
                    mobileProxyId = "${Backend.RpnWin}DE",
                    usesMobileNw = arg(4),
                    ssid = arg(5),
                    isWifiActive = arg(6),
                    hasActiveNetwork = arg(7)
                )
            }
        }
    }

    private fun createConnMeta(uid: Int = 10150, destIP: String = "93.184.216.34"): ConnTrackerMetaData {
        return ConnTrackerMetaData(
            uid = uid,
            usrId = 0,
            sourceIP = "10.111.222.1",
            sourcePort = 54321,
            destIP = destIP,
            destPort = 443,
            timestamp = System.currentTimeMillis(),
            isBlocked = false,
            blockedByRule = "",
            proxyDetails = "",
            blocklists = "",
            protocol = 6,
            query = "example.com",
            connId = "cid-test-1",
            connType = "unmetered",
        )
    }

    @Test
    fun `determineProxyDetails combines per-app WG, SOCKS5, HTTP, Orbot, and catch-all WG`() = runTest {
        val uid = 10150
        every { ProxyManager.getProxyIdsForApp(uid) } returns setOf(
            "wg1",
            ProxyManager.ID_S5_BASE,
            ProxyManager.ID_HTTP_BASE,
            ProxyManager.ID_ORBOT_BASE,
        )
        coEvery {
            WireguardManager.getAllPossibleConfigIdsForApp(uid, any(), any(), any(), any(), any(), any(), any(), any())
        } returns listOf("wg1", "wg2") // wg1 = per-app, wg2 = catch-all

        every { appConfig.isCustomSocks5Enabled() } returns true
        coEvery { appConfig.getSocks5ProxyDetails() } returns null
        every { appConfig.isCustomHttpProxyEnabled() } returns true
        coEvery { appConfig.getHttpProxyDetails() } returns null
        every { appConfig.isOrbotProxyEnabled() } returns true
        every { appConfig.getOrbotProxyType() } returns AppConfig.ProxyType.HTTP_SOCKS5.name

        val mark = TunFlowManager.determineProxyDetails(createFlowContext(), createConnMeta(uid), rinr = false)

        // Tier 1 (wg1, S5, ORBOT, ORBOT_HTTP, HTTP) + Tier 2 (wg2); no Base/Exit appended because local non-split proxy is present
        assertEquals("wg1,S5,ORBOT,ORBOT_HTTP,HTTP,wg2", mark.pidcsv)
    }

    @Test
    fun `determineProxyDetails retains all per-app Tier 1 proxies under per-app WG lockdown while omitting catch-all`() = runTest {
        val uid = 10152
        every { ProxyManager.getProxyIdsForApp(uid) } returns setOf(
            "wg1",
            ProxyManager.ID_S5_BASE,
            ProxyManager.ID_HTTP_BASE,
        )
        coEvery {
            WireguardManager.getAllPossibleConfigIdsForApp(uid, any(), any(), any(), any(), any(), any(), any(), any())
        } returns listOf("wg1", "wg2") // wg1 = per-app lockdown, wg2 = catch-all
        every { WireguardManager.isAnyProxyLockdown(listOf("wg1")) } returns true
        every { WireguardManager.isAnyProxyLockdown(listOf("wg1", "wg2")) } returns true

        every { appConfig.isCustomSocks5Enabled() } returns true
        coEvery { appConfig.getSocks5ProxyDetails() } returns null
        every { appConfig.isCustomHttpProxyEnabled() } returns true
        coEvery { appConfig.getHttpProxyDetails() } returns null
        every { appConfig.isCustomHttpAllApps() } returns true // must be ignored under app lockdown

        val mark = TunFlowManager.determineProxyDetails(createFlowContext(), createConnMeta(uid), rinr = false)

        assertEquals("wg1,S5,HTTP", mark.pidcsv)
    }

    @Test
    fun `determineProxyDetails combines One-WG with SOCKS5 all-apps and HTTP all-apps`() = runTest {
        val uid = 10150
        every { WireguardManager.oneWireGuardEnabled() } returns true
        every { WireguardManager.getOneWireGuardProxyId() } returns 3
        every { WireguardManager.isOneWgSplitProxy(3) } returns false
        coEvery {
            WireguardManager.getAllPossibleConfigIdsForApp(uid, any(), any(), any(), any(), any(), any(), any(), any())
        } returns listOf("wg3")
        every { appConfig.isCustomSocks5Enabled() } returns true
        every { appConfig.isCustomSocks5AllApps() } returns true
        every { appConfig.isCustomHttpProxyEnabled() } returns true
        every { appConfig.isCustomHttpAllApps() } returns true

        val mark = TunFlowManager.determineProxyDetails(createFlowContext(), createConnMeta(uid), rinr = false)

        assertEquals("wg3,S5,HTTP", mark.pidcsv)
    }

    @Test
    fun `determineProxyDetails excludes SOCKS5 forwarder app from SOCKS5 all-apps loop while keeping WG`() = runTest {
        val uid = 10155
        val fwdrPkg = "com.forwarder.socks"
        coEvery { FirewallManager.getPackageNameByUid(uid) } returns fwdrPkg
        coEvery {
            WireguardManager.getAllPossibleConfigIdsForApp(uid, any(), any(), any(), any(), any(), any(), any(), any())
        } returns listOf("wg2") // catch-all WG
        every { appConfig.isCustomSocks5Enabled() } returns true
        every { appConfig.isCustomSocks5AllApps() } returns true
        coEvery { appConfig.getSocks5ProxyDetails() } returns ProxyEndpoint(
            1, "SOCKS5", ProxyManager.ProxyMode.SOCKS5.value, DEFAULT_PROXY_TYPE,
            fwdrPkg, "127.0.0.1", 1080, "", "", true, true, false, 0L, 0
        )

        val mark = TunFlowManager.determineProxyDetails(createFlowContext(), createConnMeta(uid), rinr = false)

        assertFalse("Forwarder app must never be looped back into S5", mark.pidcsv.contains(ProxyManager.ID_S5_BASE))
        assertTrue("Forwarder app can still traverse catch-all WireGuard", mark.pidcsv.contains("wg2"))
    }

    @Test
    fun `determineProxyDetails enforces global proxy lockdown for unproxied apps and allows HTTP-proxied apps`() = runTest {
        every { persistentState.wgGlobalLockdown } returns true

        val blockedMeta = createConnMeta(uid = 10200)
        val blockedMark = TunFlowManager.determineProxyDetails(createFlowContext(), blockedMeta, rinr = false)
        assertEquals(Backend.Block, blockedMark.pidcsv)
        assertTrue(blockedMeta.isBlocked)

        val proxiedUid = 10201
        every { ProxyManager.getProxyIdsForApp(proxiedUid) } returns setOf(ProxyManager.ID_HTTP_BASE)
        every { appConfig.isCustomHttpProxyEnabled() } returns true
        val allowedMeta = createConnMeta(uid = proxiedUid)
        val allowedMark = TunFlowManager.determineProxyDetails(createFlowContext(), allowedMeta, rinr = false)
        assertEquals(ProxyManager.ID_HTTP_BASE, allowedMark.pidcsv)
        assertFalse(allowedMeta.isBlocked)
    }

    @Test
    fun `HttpProxyConfigActivity redactEndpointDisplay strips credentials and formats clean URL`() {
        val epWithCreds = ProxyEndpoint(
            1, "HTTP", ProxyManager.ProxyMode.HTTP.value, DEFAULT_PROXY_TYPE,
            "", "https://alice:s3cr3t@proxy.example.com:8443", 0, "alice", "s3cr3t",
            true, true, false, 0L, 0
        )
        assertEquals(
            "https://proxy.example.com:8443",
            HttpProxyConfigActivity.redactEndpointDisplay(epWithCreds)
        )

        val epPlain = ProxyEndpoint(
            2, "HTTP", ProxyManager.ProxyMode.HTTP.value, DEFAULT_PROXY_TYPE,
            "", "127.0.0.1", 8118, "", "",
            true, true, false, 0L, 0
        )
        assertEquals(
            "http://127.0.0.1:8118",
            HttpProxyConfigActivity.redactEndpointDisplay(epPlain)
        )
    }

    @Test
    fun `AppConfig migrateMultiProxyIfNeeded decouples legacy slots while preserving TCP`() = runTest {
        val realState = PersistentState(context)
        val realConfig = AppConfig(
            context,
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            realState,
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
        )

        // 1. Legacy CUSTOM + HTTP_SOCKS5 migrates both SOCKS5 and HTTP with allApps=true and clears slot
        realState.proxyProvider = AppConfig.ProxyProvider.CUSTOM.name
        realState.proxyType = AppConfig.ProxyType.HTTP_SOCKS5.name
        realState.customSocks5Migrated = false
        realState.multiProxyMigrated = false
        every { WireguardManager.isAnyWgActive() } returns true

        realConfig.migrateMultiProxyIfNeeded()

        assertTrue(realConfig.isCustomSocks5Enabled())
        assertTrue(realConfig.isCustomSocks5AllApps())
        assertTrue(realConfig.isCustomHttpProxyEnabled())
        assertTrue(realConfig.isCustomHttpAllApps())
        assertTrue(realConfig.isWireGuardEnabled())
        assertEquals(AppConfig.ProxyProvider.NONE.name, realState.proxyProvider)
        assertEquals(AppConfig.ProxyType.NONE.name, realState.proxyType)

        // 2. Enabling Orbot does not disable WireGuard, SOCKS5, or HTTP
        realConfig.addProxy(AppConfig.ProxyType.HTTP_SOCKS5, AppConfig.ProxyProvider.ORBOT)
        assertTrue(realConfig.isOrbotProxyEnabled())
        assertEquals(AppConfig.ProxyType.HTTP_SOCKS5.name, realConfig.getOrbotProxyType())
        assertTrue(realConfig.isWireGuardEnabled())
        assertTrue(realConfig.isCustomSocks5Enabled())
        assertTrue(realConfig.isCustomHttpProxyEnabled())

        // 3. Removing Orbot leaves WireGuard, SOCKS5, and HTTP enabled
        realConfig.removeProxy(AppConfig.ProxyType.NONE, AppConfig.ProxyProvider.ORBOT)
        assertFalse(realConfig.isOrbotProxyEnabled())
        assertTrue(realConfig.isWireGuardEnabled())
        assertTrue(realConfig.isCustomSocks5Enabled())
        assertTrue(realConfig.isCustomHttpProxyEnabled())

        // 4. Legacy TCP remains in provider/type slot untouched
        realState.proxyProvider = AppConfig.ProxyProvider.TCP.name
        realState.proxyType = AppConfig.ProxyType.TCP.name
        realConfig.migrateMultiProxyIfNeeded()
        assertEquals(AppConfig.ProxyProvider.TCP.name, realState.proxyProvider)
        assertEquals(AppConfig.ProxyType.TCP.name, realState.proxyType)
    }

    @Test
    fun `determineProxyDetails routes only apps mapped to the active SOCKS5 and HTTP profile IDs`() = runTest {
        val activeS5 = ProxyEndpoint(
            10, "Home SOCKS", ProxyManager.ProxyMode.SOCKS5.value, DEFAULT_PROXY_TYPE,
            "", "10.0.0.2", 1080, "", "", true, true, false, 0L, 0
        )
        val activeHttp = ProxyEndpoint(
            20, "Work HTTP", ProxyManager.ProxyMode.HTTP.value, DEFAULT_PROXY_TYPE,
            "", "http://10.0.0.3:8118", 0, "", "", true, true, false, 0L, 0
        )
        every { appConfig.isCustomSocks5Enabled() } returns true
        coEvery { appConfig.getSocks5ProxyDetails() } returns activeS5
        every { appConfig.isCustomHttpProxyEnabled() } returns true
        coEvery { appConfig.getHttpProxyDetails() } returns activeHttp

        // uid1 is mapped to active S510 and inactive HTTP21
        val uid1 = 10301
        every { ProxyManager.getProxyIdsForApp(uid1) } returns setOf(
            ProxyManager.s5ProxyId(10),
            ProxyManager.httpProxyId(21),
        )
        val mark1 = TunFlowManager.determineProxyDetails(createFlowContext(), createConnMeta(uid1), rinr = false)
        assertEquals(ProxyManager.ID_S5_BASE, mark1.pidcsv)

        // uid2 is mapped to inactive S511 and active HTTP20
        val uid2 = 10302
        every { ProxyManager.getProxyIdsForApp(uid2) } returns setOf(
            ProxyManager.s5ProxyId(11),
            ProxyManager.httpProxyId(20),
        )
        val mark2 = TunFlowManager.determineProxyDetails(createFlowContext(), createConnMeta(uid2), rinr = false)
        assertEquals(ProxyManager.ID_HTTP_BASE, mark2.pidcsv)
    }

    @Test
    fun `AppConfig per-profile allApps toggle syncs active protocol flag independently`() = runTest {
        val realState = PersistentState(context)
        val s5One = ProxyEndpoint(
            1, "S5 One", ProxyManager.ProxyMode.SOCKS5.value, DEFAULT_PROXY_TYPE,
            "", "127.0.0.1", 1080, "", "", false, true, false, 0L, 0
        )
        val s5Two = ProxyEndpoint(
            2, "S5 Two", ProxyManager.ProxyMode.SOCKS5.value, DEFAULT_PROXY_TYPE,
            "", "127.0.0.2", 1081, "", "", false, true, false, 0L, 0
        )
        val repo = mockk<com.celzero.bravedns.database.ProxyEndpointRepository>(relaxed = true)
        coEvery { repo.getCustomSocks5Endpoint() } returns s5One
        coEvery { repo.getById(1) } returns s5One
        coEvery { repo.getById(2) } returns s5Two

        val realConfig = AppConfig(
            context,
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            repo,
            realState,
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
        )

        realState.customProxyAllAppsMigrated = true
        realConfig.setAllAppsForProxyProfile(ProxyManager.ProxyMode.SOCKS5.value, 1, true)
        realConfig.setAllAppsForProxyProfile(ProxyManager.ProxyMode.SOCKS5.value, 2, false)

        realConfig.activateCustomProxyEndpoint(s5One)
        assertTrue(realConfig.isCustomSocks5AllApps())

        realConfig.activateCustomProxyEndpoint(s5Two)
        assertFalse(realConfig.isCustomSocks5AllApps())
    }

    @Test
    fun `determineProxyDetails selects mobile-only proxy on transiently empty underlyingNetworks during Wi-Fi to Mobile handoff under global lockdown`() = runTest {
        every { persistentState.wgGlobalLockdown } returns true
        every { persistentState.useMultipleNetworks } returns true
        stubDualCatchAllAutomationProxies()

        val cell = netProp(101L, hasWifi = false)
        val cm = mockk<ConnectivityManager>(relaxed = true)
        every { cm.activeNetwork } returns cell.network
        every { cm.getNetworkCapabilities(cell.network) } returns cell.capabilities

        // Transiently empty snapshot emitted by ConnectionMonitor when Wi-Fi drops before Cellular probes complete
        val emptyCurnet = underlyingNetworks(v4 = emptyList(), v6 = emptyList(), useActive = false)
        val meta = createConnMeta(10401)
        val mark = TunFlowManager.determineProxyDetails(
            createFlowContext(cm = cm, underlyingNetworks = emptyCurnet),
            meta,
            rinr = false
        )

        assertFalse("Connection must not be blocked with RULE17 when cellular is already active", meta.isBlocked)
        assertEquals("wg2", mark.pidcsv)
    }

    @Test
    fun `determineProxyDetails selects mobile-only WG and RPN proxies on stale multi-network snapshot when wifi is recently lost under global lockdown`() = runTest {
        every { persistentState.wgGlobalLockdown } returns true
        every { persistentState.useMultipleNetworks } returns true
        stubDualCatchAllAutomationProxies(enableWg = true, enableRpn = true)

        val wifi = netProp(202L, hasWifi = true, ssid = "HomeWifi")
        val cell = netProp(101L, hasWifi = false, ssid = null)
        val vpn = networkWithHandle(999L)
        val cm = mockk<ConnectivityManager>(relaxed = true)
        every { cm.activeNetwork } returns vpn
        every { cm.getNetworkCapabilities(vpn) } returns capsFor(hasWifi = true, hasCellular = true, hasVpn = true)

        // Stale ConnectionMonitor snapshot still has Wi-Fi ahead of Cellular; observer already lost Wi-Fi
        val staleCurnet = underlyingNetworks(v4 = listOf(wifi, cell), v6 = listOf(wifi, cell), useActive = false, activeSsid = "HomeWifi")
        val meta = createConnMeta(10402)
        val mark = TunFlowManager.determineProxyDetails(
            createFlowContext(
                cm = cm,
                underlyingNetworks = staleCurnet,
                observedNetworks = listOf(cell),
                recentlyLostHandles = setOf(wifi.network.networkHandle)
            ),
            meta,
            rinr = false
        )

        assertFalse("Must not block during Wi-Fi->Mobile handoff", meta.isBlocked)
        assertEquals("${Backend.RpnWin}DE,wg2", mark.pidcsv)
    }

    @Test
    fun `determineProxyDetails selects mobile-only proxy on transiently empty underlyingNetworks with active VPN and observer cellular`() = runTest {
        every { persistentState.wgGlobalLockdown } returns true
        every { persistentState.useMultipleNetworks } returns true
        stubDualCatchAllAutomationProxies(enableWg = true, enableRpn = true)

        val cell = netProp(101L, hasWifi = false, ssid = null)
        val vpn = networkWithHandle(999L)
        val cm = mockk<ConnectivityManager>(relaxed = true)
        every { cm.activeNetwork } returns vpn
        every { cm.getNetworkCapabilities(vpn) } returns capsFor(hasCellular = true, hasVpn = true)

        val emptyCurnet = underlyingNetworks(v4 = emptyList(), v6 = emptyList(), useActive = false)
        val meta = createConnMeta(10403)
        val mark = TunFlowManager.determineProxyDetails(
            createFlowContext(
                cm = cm,
                underlyingNetworks = emptyCurnet,
                observedNetworks = listOf(cell)
            ),
            meta,
            rinr = false
        )

        assertFalse(meta.isBlocked)
        assertEquals("${Backend.RpnWin}DE,wg2", mark.pidcsv)
    }

    @Test
    fun `determineProxyDetails selects SSID proxy on Mobile to Wi-Fi handoff when useMultipleNetworks is on under global lockdown`() = runTest {
        every { persistentState.wgGlobalLockdown } returns true
        every { persistentState.useMultipleNetworks } returns true
        stubDualCatchAllAutomationProxies(enableWg = true, enableRpn = true)

        val wifi = netProp(202L, hasWifi = true, ssid = "HomeWifi")
        val cell = netProp(101L, hasWifi = false, ssid = null)
        val vpn = networkWithHandle(999L)
        val cm = mockk<ConnectivityManager>(relaxed = true)
        every { cm.activeNetwork } returns vpn
        every { cm.getNetworkCapabilities(vpn) } returns capsFor(hasWifi = true, hasCellular = true, hasVpn = true)

        // Stale ConnectionMonitor snapshot still lists only Cellular while observer has already seen Wi-Fi
        val staleCellCurnet = underlyingNetworks(v4 = listOf(cell), v6 = listOf(cell), useActive = false)
        val meta = createConnMeta(10404)
        val mark = TunFlowManager.determineProxyDetails(
            createFlowContext(
                cm = cm,
                underlyingNetworks = staleCellCurnet,
                observedNetworks = listOf(wifi, cell)
            ),
            meta,
            rinr = false
        )

        assertFalse(meta.isBlocked)
        assertEquals("${Backend.RpnWin}US,wg1", mark.pidcsv)
    }

    @Test
    fun `determineProxyDetails preserves split-family per-destination routing under useMultipleNetworks`() = runTest {
        every { persistentState.wgGlobalLockdown } returns true
        every { persistentState.useMultipleNetworks } returns true
        stubDualCatchAllAutomationProxies(enableWg = true, enableRpn = false)

        val wifi = netProp(202L, hasWifi = true, ssid = "HomeWifi")
        val cell = netProp(101L, hasWifi = false, ssid = null)
        val splitCurnet = underlyingNetworks(v4 = listOf(wifi), v6 = listOf(cell), useActive = false, activeSsid = "HomeWifi")
        val cm = mockk<ConnectivityManager>(relaxed = true)

        val v4Meta = createConnMeta(10405, destIP = "93.184.216.34")
        val v4Mark = TunFlowManager.determineProxyDetails(
            createFlowContext(
                cm = cm,
                underlyingNetworks = splitCurnet,
                observedNetworks = listOf(wifi, cell)
            ),
            v4Meta,
            rinr = false
        )
        assertEquals("wg1", v4Mark.pidcsv)

        val v6Meta = createConnMeta(10406, destIP = "2606:4700:4700::1111")
        val v6Mark = TunFlowManager.determineProxyDetails(
            createFlowContext(
                cm = cm,
                underlyingNetworks = splitCurnet,
                observedNetworks = listOf(wifi, cell)
            ),
            v6Meta,
            rinr = false
        )
        assertEquals("wg2", v6Mark.pidcsv)
    }

    @Test
    fun `determineProxyDetails selects SSID proxy on Mobile to Wi-Fi handoff when useActive is true and activeNet is wifi`() = runTest {
        every { persistentState.wgGlobalLockdown } returns true
        every { persistentState.useMultipleNetworks } returns false
        stubDualCatchAllAutomationProxies(enableWg = true, enableRpn = true)

        val wifi = netProp(202L, hasWifi = true, ssid = "HomeWifi")
        val cell = netProp(101L, hasWifi = false, ssid = null)
        val cm = mockk<ConnectivityManager>(relaxed = true)
        every { cm.activeNetwork } returns wifi.network
        every { cm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities

        val staleCellCurnet = underlyingNetworks(v4 = listOf(cell), v6 = listOf(cell), useActive = true)
        val meta = createConnMeta(10407)
        val mark = TunFlowManager.determineProxyDetails(
            createFlowContext(
                cm = cm,
                underlyingNetworks = staleCellCurnet,
                observedNetworks = listOf(wifi, cell)
            ),
            meta,
            rinr = false
        )

        assertFalse(meta.isBlocked)
        assertEquals("${Backend.RpnWin}US,wg1", mark.pidcsv)
    }

    @Test
    fun `determineProxyDetails blocks with RULE17 when truly offline under global lockdown`() = runTest {
        every { persistentState.wgGlobalLockdown } returns true
        every { persistentState.useMultipleNetworks } returns true
        stubDualCatchAllAutomationProxies(enableWg = true, enableRpn = true)

        val cm = mockk<ConnectivityManager>(relaxed = true)
        every { cm.activeNetwork } returns null
        val emptyCurnet = underlyingNetworks(v4 = emptyList(), v6 = emptyList(), useActive = false)
        val meta = createConnMeta(10408)
        val mark = TunFlowManager.determineProxyDetails(
            createFlowContext(
                cm = cm,
                underlyingNetworks = emptyCurnet,
                observedNetworks = emptyList(),
                recentlyLostHandles = emptySet()
            ),
            meta,
            rinr = false
        )

        assertTrue(meta.isBlocked)
        assertEquals(FirewallRuleset.RULE17.id, meta.blockedByRule)
        assertEquals(Backend.Block, mark.pidcsv)
    }
}
