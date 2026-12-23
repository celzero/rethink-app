package com.celzero.bravedns.service

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.work.testing.WorkManagerTestInitHelper
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.database.WgConfigFilesImmutable
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.net.go.RemoteServiceStartResult
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.shadows.LenientResourcesShadow
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.shadows.ShadowDNSOpts
import com.celzero.bravedns.shadows.ShadowDNSSummary
import com.celzero.bravedns.shadows.ShadowGoSeq
import com.celzero.bravedns.shadows.ShadowMark
import com.celzero.bravedns.tunnel.TunDnsManager
import com.celzero.bravedns.util.CoFactory
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.OrbotHelper
import com.celzero.bravedns.wireguard.Config as WgConfig
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.DNSOpts
import com.celzero.firestack.backend.DNSSummary
import com.celzero.firestack.intra.Intra
import com.celzero.firestack.intra.Tunnel
import com.celzero.firestack.settings.Settings
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowSystemClock
import java.net.InetAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean

// SDK pinned: hermetic sandbox (see app/src/test/resources/robolectric.properties).
// LenientResourcesShadow: without merged app resources, notification-channel
// setup in onCreate() would throw Resources.NotFoundException.
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowBackend::class, LenientResourcesShadow::class], sdk = [28])
class BraveVPNServiceLifecycleTest : KoinTest {

    private lateinit var serviceController: ServiceController<BraveVPNService>
    private val appConfig = mockk<AppConfig>(relaxed = true)
    private val orbotHelper = mockk<OrbotHelper>(relaxed = true)
    private val persistentState = mockk<PersistentState>(relaxed = true)
    private val rdb = mockk<RefreshDatabase>(relaxed = true)
    private val netLogTracker = mockk<NetLogTracker>(relaxed = true)
    private val eventLogger = mockk<EventLogger>(relaxed = true)
    private val connTrackRepository = mockk<ConnectionTrackerRepository>(relaxed = true)
    private val logActivityAggregator = mockk<LogActivityAggregator>(relaxed = true)
    private val trafficStatsAggregator =
        spyk(TrafficStatsAggregator(mockk(relaxed = true), mockk(relaxed = true)))

    @Before
    fun setup() {
        // The service enqueues a SubscriptionCheckWorker during startup;
        // WorkManager must be initialized (the manifest initializer is not
        // active under Robolectric) or WorkManager.getInstance() throws.
        WorkManagerTestInitHelper.initializeTestWorkManager(RuntimeEnvironment.getApplication())
        every { trafficStatsAggregator.start(any(), any()) } just Runs
        coEvery { trafficStatsAggregator.reanchor() } just Runs
        every { trafficStatsAggregator.pulse } returns
            MutableStateFlow(TrafficPulseState(0L, emptyList())).asStateFlow()
        every { logActivityAggregator.activity } returns
            MutableStateFlow(LogActivityState.empty(0L)).asStateFlow()
        every { logActivityAggregator.blockedCount24h() } returns 0L
        every { logActivityAggregator.blockedCount24h(any()) } returns 0L
        every { logActivityAggregator.notificationSummary() } returns
            NotificationBlockedSummary(0L, 0L, 0L, 0L, 0L)
        every { logActivityAggregator.notificationSummary(any()) } returns
            NotificationBlockedSummary(0L, 0L, 0L, 0L, 0L)
        every { persistentState.showNotificationTrafficStats } returns true
        mockkObject(IpRulesManager)
        startKoin {
            modules(module {
                single<CoroutineScope> { CoroutineScope(Dispatchers.Unconfined) }
                single { appConfig }
                single { orbotHelper }
                single { persistentState }
                single { rdb }
                single { netLogTracker }
                single { eventLogger }
                single { connTrackRepository }
                single { logActivityAggregator }
                single { trafficStatsAggregator }
            })
        }
        mockkObject(VpnController)
        serviceController = Robolectric.buildService(BraveVPNService::class.java)
    }

    @After
    fun tearDown() {
        stopKoin()
        unmockkObject(IpRulesManager)
        unmockkObject(VpnController)
        VpnController.onVpnDestroyed()
        unmockkObject(RpnProxyManager)
        unmockkObject(WireguardManager)
    }

    @Test
    fun `service should register with VpnController on create`() {
        serviceController.create()
        verify { VpnController.onVpnCreated(any()) }
    }

    @Test
    fun `service should unregister from VpnController on destroy`() {
        serviceController.create().destroy()
        verify { VpnController.onVpnDestroyed() }
    }

    @Test
    fun `onStartCommand with stop action should signal stop service`() {
        val service = serviceController.create().get()
        // signalStopService() logs on Dispatchers.IO; the coroutine can outlive this
        // test and run after tearDown() stops Koin. Pre-resolve the `by inject()`
        // lazy here (while Koin is up) so the leaked coroutine uses the cached mock
        // instead of throwing "KoinApplication has not been started" on an IO thread
        // — which coroutines-test would attach to the *next* runTest in the suite.
        preResolveEventLogger(service)
        val intent = Intent(service, BraveVPNService::class.java).apply {
            action = BraveVPNService.NOTIF_ACTION_MODE_STOP.toString()
        }

        service.onStartCommand(intent, 0, 1)
    }

    private fun preResolveEventLogger(service: BraveVPNService) {
        try {
            val field = BraveVPNService::class.java.getDeclaredField("eventLogger\$delegate")
            field.isAccessible = true
            (field.get(service) as Lazy<*>).value
        } catch (_: Exception) {
        }
    }

    @Test
    fun `mtu should return at least MIN_MTU`() {
        val service = serviceController.create().get()
        
        // Mock underlying networks with very small MTU
        val underlyingNetworksField = BraveVPNService::class.java.getDeclaredField("underlyingNetworks")
        underlyingNetworksField.isAccessible = true
        val mockUnderlying = mockk<ConnectionMonitor.UnderlyingNetworks>()
        every { mockUnderlying.minMtu } returns 500
        underlyingNetworksField.set(service, mockUnderlying)
        
        val result = service.mtu()
        // BraveVPNService.MIN_MTU is 1280
        assertEquals(1280, result)
    }

    @Test
    fun `mtu should return minimum of overlay and underlying`() {
        val service = serviceController.create().get()
        
        // Set overlay MTU to 1400
        val overlayNetworksField = BraveVPNService::class.java.getDeclaredField("overlayNetworks")
        overlayNetworksField.isAccessible = true
        val overlayNetworks = BraveVPNService.OverlayNetworks(true, true, true, 1400)
        overlayNetworksField.set(service, overlayNetworks)

        // Set underlying MTU to 1500
        val underlyingNetworksField = BraveVPNService::class.java.getDeclaredField("underlyingNetworks")
        underlyingNetworksField.isAccessible = true
        val mockUnderlying = mockk<ConnectionMonitor.UnderlyingNetworks>()
        every { mockUnderlying.minMtu } returns 1500
        underlyingNetworksField.set(service, mockUnderlying)
        
        val result = service.mtu()
        assertEquals(1400, result)
    }

    private fun networkWithHandle(handle: Long): Network {
        return mockk {
            every { networkHandle } returns handle
        }
    }

    private fun capsFor(
        hasWifi: Boolean = false,
        hasEthernet: Boolean = false,
        hasCellular: Boolean = false,
        hasVpn: Boolean = false,
        hasInternet: Boolean = true
    ): NetworkCapabilities {
        return mockk {
            every { hasTransport(any()) } returns false
            every { hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns hasWifi
            every { hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) } returns hasEthernet
            every { hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) } returns hasCellular
            every { hasTransport(NetworkCapabilities.TRANSPORT_VPN) } returns hasVpn
            every { hasCapability(any()) } returns false
            every { hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns hasInternet
            every { hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) } returns hasWifi
        }
    }

    private fun linkPropsFor(vararg addrs: InetAddress): LinkProperties {
        val linkAddrs = addrs.map { addr ->
            mockk<LinkAddress>(relaxed = true) {
                every { address } returns addr
            }
        }
        return mockk(relaxed = true) {
            every { linkAddresses } returns linkAddrs
            every { dnsServers } returns emptyList()
        }
    }

    private fun linkPropsFor(vararg ips: String): LinkProperties {
        return linkPropsFor(*ips.map { InetAddress.getByName(it) }.toTypedArray())
    }

    private fun netProp(
        handle: Long,
        hasWifi: Boolean,
        lp: LinkProperties?,
        hasEthernet: Boolean = false,
        hasCellular: Boolean = !hasWifi && !hasEthernet,
    ): ConnectionMonitor.NetworkProperties {
        return ConnectionMonitor.NetworkProperties(
            network = networkWithHandle(handle),
            capabilities = capsFor(hasWifi = hasWifi, hasEthernet = hasEthernet, hasCellular = hasCellular),
            linkProperties = lp,
            networkType = when {
                hasWifi -> "WIFI"
                hasEthernet -> "ETHERNET"
                hasCellular -> "CELLULAR"
                else -> "OTHER"
            },
            ssid = if (hasWifi) "TestWifi" else null
        )
    }

    private fun underlyingNetworks(
        v4: List<ConnectionMonitor.NetworkProperties> = emptyList(),
        v6: List<ConnectionMonitor.NetworkProperties> = emptyList(),
        useActive: Boolean = true,
        isActiveNetworkCellular: Boolean = false,
        activeSsid: String? = null
    ): ConnectionMonitor.UnderlyingNetworks {
        return ConnectionMonitor.UnderlyingNetworks(
            ipv4Net = v4,
            ipv6Net = v6,
            vpnRoutes = null,
            useActive = useActive,
            minMtu = 1500,
            isActiveNetworkMetered = false,
            isActiveNetworkCellular = isActiveNetworkCellular,
            activeSsid = activeSsid,
            lastUpdated = 1L,
            dnsServers = emptyMap()
        )
    }

    @Test
    fun `resolveWifiIp returns null when underlyingNetworks is null`() {
        assertNull(BraveVPNService.resolveWifiIp(null, null, isActiveVpn = false))
    }

    @Test
    fun `resolveWifiIp respects useActive when active network is cellular`() {
        val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))
        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42"))
        val networks = underlyingNetworks(v4 = listOf(cell, wifi), useActive = true)

        assertNull(
            BraveVPNService.resolveWifiIp(
                networks = networks,
                activeNetwork = cell.network,
                isActiveVpn = false
            )
        )
        assertEquals(
            "192.168.1.42",
            BraveVPNService.resolveWifiIp(
                networks = networks,
                activeNetwork = wifi.network,
                isActiveVpn = false
            )
        )
    }

    @Test
    fun `resolveWifiIp under useActive rejects secondary wifi when active is vpn or null and cellular is active`() {
        val vpn = networkWithHandle(999L)
        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42"))
        val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))

        val cellularActiveNetworks = underlyingNetworks(
            v4 = listOf(wifi, cell),
            useActive = true,
            isActiveNetworkCellular = true
        )
        assertNull(
            BraveVPNService.resolveWifiIp(
                networks = cellularActiveNetworks,
                activeNetwork = vpn,
                isActiveVpn = true
            )
        )
        assertNull(
            BraveVPNService.resolveWifiIp(
                networks = cellularActiveNetworks,
                activeNetwork = null,
                isActiveVpn = false
            )
        )

        val wifiActiveNetworks = underlyingNetworks(
            v4 = listOf(wifi, cell),
            useActive = true,
            isActiveNetworkCellular = false
        )
        assertEquals(
            "192.168.1.42",
            BraveVPNService.resolveWifiIp(
                networks = wifiActiveNetworks,
                activeNetwork = vpn,
                isActiveVpn = true
            )
        )
    }

    @Test
    fun `resolveWifiIp returns wifi ip when useMultipleNetworks enables useActive false`() {
        val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("100.64.0.5"))
        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.50.10"))
        val networks = underlyingNetworks(v4 = listOf(cell, wifi), useActive = false)

        assertEquals(
            "192.168.50.10",
            BraveVPNService.resolveWifiIp(
                networks = networks,
                activeNetwork = cell.network,
                isActiveVpn = false
            )
        )
    }

    @Test
    fun `resolveWifiIp prioritizes site-local ipv4 then global ipv4 then ipv6 ula and strips scope id`() {
        val linkLocalScoped = java.net.Inet6Address.getByAddress(
            null,
            InetAddress.getByName("fe80::1").address,
            1
        )
        val ulaScoped = java.net.Inet6Address.getByAddress(
            null,
            InetAddress.getByName("fd00::42").address,
            1
        )
        val wifiUlaOnly = netProp(202L, hasWifi = true, lp = linkPropsFor(linkLocalScoped, ulaScoped))
        assertEquals(
            "fd00:0:0:0:0:0:0:42",
            BraveVPNService.resolveWifiIp(
                networks = underlyingNetworks(v6 = listOf(wifiUlaOnly), useActive = true),
                activeNetwork = wifiUlaOnly.network,
                isActiveVpn = false
            )
        )

        val wifiMulti = netProp(202L, hasWifi = true, lp = linkPropsFor("fd00::42", "198.51.100.2", "192.168.1.77"))
        assertEquals(
            "192.168.1.77",
            BraveVPNService.resolveWifiIp(
                networks = underlyingNetworks(v4 = listOf(wifiMulti), useActive = true),
                activeNetwork = wifiMulti.network,
                isActiveVpn = false
            )
        )
    }

    @Test
    fun `resolveWifiIp falls back to connectivityManager linkProperties when prop linkProperties is null`() {
        val wifiNoLp = netProp(202L, hasWifi = true, lp = null)
        val networks = underlyingNetworks(v4 = listOf(wifiNoLp), useActive = true)

        assertEquals(
            "192.168.1.88",
            BraveVPNService.resolveWifiIp(
                networks = networks,
                activeNetwork = wifiNoLp.network,
                isActiveVpn = false,
                fallbackLinkProps = { net ->
                    if (net.networkHandle == 202L) linkPropsFor("192.168.1.88") else null
                }
            )
        )
    }

    @Test
    fun `resolveWifiIp returns IPv4 when TRANSPORT_ETHERNET is active`() {
        val ethernet = netProp(
            303L,
            hasWifi = false,
            hasEthernet = true,
            lp = linkPropsFor("192.168.50.25"),
        )
        val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))

        assertEquals(
            "192.168.50.25",
            BraveVPNService.resolveWifiIp(
                networks = underlyingNetworks(v4 = listOf(cell, ethernet), useActive = true),
                activeNetwork = ethernet.network,
                isActiveVpn = false,
            ),
        )
        assertEquals(
            "192.168.50.25",
            BraveVPNService.resolveWifiIp(
                networks = underlyingNetworks(v4 = listOf(cell, ethernet), useActive = false),
                activeNetwork = null,
                isActiveVpn = false,
            ),
        )
    }

    @Test
    fun `remote service start requires wifi and posts running notification then posts error on wifi loss`() =
        runBlocking {
            val service = serviceController.create().get()
            mockkObject(RpnProxyManager)
            every { RpnProxyManager.isRpnActive() } returns true

            val adapter = mockk<GoVpnAdapter>(relaxed = true)
            every { adapter.hasTunnel() } returns true
            val startedInfo = GoVpnAdapter.RemoteServiceInfo(
                type = GoVpnAdapter.RemoteServiceType.SOCKS5,
                id = "exit",
                addr = "0.0.0.0:1080",
                port = "1080"
            )
            coEvery { adapter.startRemoteService(any(), any(), any(), any()) } returns startedInfo
            coEvery { adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.SOCKS5) } returns GoVpnAdapter.SVC_OK
            coEvery { adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.HTTP) } returns null
            every { adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5) } returns startedInfo

            val vpnAdapterField = BraveVPNService::class.java.getDeclaredField("vpnAdapter")
            vpnAdapterField.isAccessible = true
            vpnAdapterField.set(service, adapter)

            val mockCm = mockk<ConnectivityManager>(relaxed = true)
            val cmField = BraveVPNService::class.java.getDeclaredField("cm")
            cmField.isAccessible = true
            cmField.set(service, mockCm)

            // 1. Only cellular active -> NoWifi, adapter not started
            val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))
            every { mockCm.activeNetwork } returns cell.network
            every { mockCm.getNetworkCapabilities(cell.network) } returns cell.capabilities
            service.underlyingNetworks = underlyingNetworks(v4 = listOf(cell), useActive = true)

            val noWifiRes = service.startRemoteService(
                GoVpnAdapter.RemoteServiceType.SOCKS5,
                RemoteServiceConfig(port = 1080)
            )
            assertEquals(RemoteServiceStartResult.NoWifi, noWifiRes)
            coVerify(exactly = 0) { adapter.startRemoteService(any(), any(), any(), any()) }

            // 2. Wi-Fi active -> Started, running notification posted
            val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42"))
            every { mockCm.activeNetwork } returns wifi.network
            every { mockCm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
            service.underlyingNetworks = underlyingNetworks(v4 = listOf(wifi), useActive = true)

            val startedRes = service.startRemoteService(
                GoVpnAdapter.RemoteServiceType.SOCKS5,
                RemoteServiceConfig(port = 1080)
            )
            assertTrue(startedRes is RemoteServiceStartResult.Started)
            assertEquals("192.168.1.42", (startedRes as RemoteServiceStartResult.Started).lanIp)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val nm = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val shadowNm = Shadows.shadowOf(nm)
            assertNotNull(shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_NOTIFICATION_ID))
            assertNull(shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_ERROR_NOTIFICATION_ID))

            // 3. Wi-Fi IP changes -> rebinds active listeners to new Wi-Fi IP and updates notification
            val wifi2 = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.99"))
            every { mockCm.activeNetwork } returns wifi2.network
            every { mockCm.getNetworkCapabilities(wifi2.network) } returns wifi2.capabilities
            service.underlyingNetworks = underlyingNetworks(v4 = listOf(wifi2), useActive = true)
            service.reconcileRemoteServiceWithNetwork()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals("192.168.1.99", service.getRemoteServiceLanIp())
            coVerify(exactly = 1) {
                adapter.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.SOCKS5,
                    any(),
                    RemoteServiceConfig.AUTO_KEY,
                    "192.168.1.99"
                )
            }
            coVerify(exactly = 0) { adapter.stopAllRemoteServices() }
            assertNotNull(shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_NOTIFICATION_ID))

            // 4. Network changes to Cellular only -> stops service, cancels running notif, posts error notif
            service.underlyingNetworks = underlyingNetworks(v4 = listOf(cell), useActive = true)
            every { mockCm.activeNetwork } returns cell.network
            every { mockCm.getNetworkCapabilities(cell.network) } returns cell.capabilities
            service.reconcileRemoteServiceWithNetwork()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            coVerify(exactly = 1) { adapter.stopAllRemoteServices() }
            assertNull(shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_NOTIFICATION_ID))
            assertNotNull(shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_ERROR_NOTIFICATION_ID))

            // 5. Failed WIN re-registration stops orphaned remote service and clears notification
            every { mockCm.activeNetwork } returns wifi.network
            every { mockCm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
            service.underlyingNetworks = underlyingNetworks(v4 = listOf(wifi), useActive = true)
            service.startRemoteService(
                GoVpnAdapter.RemoteServiceType.SOCKS5,
                RemoteServiceConfig(port = 1080)
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_NOTIFICATION_ID))

            coEvery { adapter.registerAndFetchWinIfNeeded(any(), any(), any()) } returns null
            coEvery { adapter.isWinRegistered() } returns false
            service.registerAndFetchWinIfNeeded(null, null, "dev-1")
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            coVerify(exactly = 2) { adapter.stopAllRemoteServices() }
            assertNull(shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_NOTIFICATION_ID))

            // 6. Explicit stop cancels running notification cleanly without posting error notification
            service.startRemoteService(
                GoVpnAdapter.RemoteServiceType.SOCKS5,
                RemoteServiceConfig(port = 1080)
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_NOTIFICATION_ID))

            service.stopAllRemoteServices()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertNull(shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_NOTIFICATION_ID))
            assertNull(shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_ERROR_NOTIFICATION_ID))
        }

    @Test
    fun `starting both socks5 and http updates combined notification and partial stop keeps remaining`() =
        runBlocking {
            val service = serviceController.create().get()
            mockkObject(RpnProxyManager)
            every { RpnProxyManager.isRpnActive() } returns true

            val adapter = mockk<GoVpnAdapter>(relaxed = true)
            every { adapter.hasTunnel() } returns true
            val socksInfo = GoVpnAdapter.RemoteServiceInfo(
                type = GoVpnAdapter.RemoteServiceType.SOCKS5,
                id = "svcsocks5",
                addr = "0.0.0.0:1080",
                port = "1080"
            )
            val httpInfo = GoVpnAdapter.RemoteServiceInfo(
                type = GoVpnAdapter.RemoteServiceType.HTTP,
                id = "svchttp",
                addr = "0.0.0.0:8080",
                port = "8080"
            )
            val activeStatuses = mutableMapOf<GoVpnAdapter.RemoteServiceType, Int>()
            coEvery { adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, any(), any(), any()) } answers {
                activeStatuses[GoVpnAdapter.RemoteServiceType.SOCKS5] = GoVpnAdapter.SVC_OK
                socksInfo
            }
            coEvery { adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.HTTP, any(), any(), any()) } answers {
                activeStatuses[GoVpnAdapter.RemoteServiceType.HTTP] = GoVpnAdapter.SVC_OK
                httpInfo
            }
            coEvery { adapter.stopRemoteService(any()) } answers {
                activeStatuses.remove(firstArg())
            }
            coEvery { adapter.stopAllRemoteServices() } answers {
                activeStatuses.clear()
            }
            coEvery { adapter.remoteServiceStatus(any()) } answers { activeStatuses[firstArg()] }
            every { adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5) } answers {
                if (GoVpnAdapter.RemoteServiceType.SOCKS5 in activeStatuses) socksInfo else null
            }
            every { adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.HTTP) } answers {
                if (GoVpnAdapter.RemoteServiceType.HTTP in activeStatuses) httpInfo else null
            }

            val vpnAdapterField = BraveVPNService::class.java.getDeclaredField("vpnAdapter")
            vpnAdapterField.isAccessible = true
            vpnAdapterField.set(service, adapter)

            val mockCm = mockk<ConnectivityManager>(relaxed = true)
            val cmField = BraveVPNService::class.java.getDeclaredField("cm")
            cmField.isAccessible = true
            cmField.set(service, mockCm)

            val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42"))
            val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))
            every { mockCm.activeNetwork } returns wifi.network
            every { mockCm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
            service.underlyingNetworks = underlyingNetworks(v4 = listOf(wifi), useActive = true)

            assertTrue(
                service.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.SOCKS5,
                    RemoteServiceConfig(port = 1080)
                ) is RemoteServiceStartResult.Started
            )
            assertTrue(
                service.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.HTTP,
                    RemoteServiceConfig(port = 8080)
                ) is RemoteServiceStartResult.Started
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val activeServicesField = BraveVPNService::class.java.getDeclaredField("activeRemoteServices")
            activeServicesField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val activeServices = activeServicesField.get(service) as Map<GoVpnAdapter.RemoteServiceKey, *>
            val autoSocksKey =
                GoVpnAdapter.RemoteServiceKey.of(RpnProxyManager.AUTO_SERVER_ID, GoVpnAdapter.RemoteServiceType.SOCKS5)
            val autoHttpKey =
                GoVpnAdapter.RemoteServiceKey.of(RpnProxyManager.AUTO_SERVER_ID, GoVpnAdapter.RemoteServiceType.HTTP)
            assertEquals(setOf(autoSocksKey, autoHttpKey), activeServices.keys)

            val nm = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val shadowNm = Shadows.shadowOf(nm)
            val bothNotif = shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_NOTIFICATION_ID)
            assertNotNull(bothNotif)
            val bothBigText = bothNotif!!.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString()
            val bothSummary = bothNotif.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty()
            assertNotNull(bothBigText)
            assertTrue(bothBigText!!.contains("\n"))
            assertTrue(bothSummary.contains(" · "))

            service.stopRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(setOf(autoHttpKey), activeServices.keys)
            val httpOnlyNotif = shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_NOTIFICATION_ID)
            assertNotNull(httpOnlyNotif)
            assertNull(httpOnlyNotif!!.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT))
            val httpOnlySummary = httpOnlyNotif.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty()
            assertTrue(!httpOnlySummary.contains(" · "))

            service.underlyingNetworks = underlyingNetworks(v4 = listOf(cell), useActive = true)
            every { mockCm.activeNetwork } returns cell.network
            every { mockCm.getNetworkCapabilities(cell.network) } returns cell.capabilities
            service.reconcileRemoteServiceWithNetwork()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            coVerify(exactly = 1) { adapter.stopAllRemoteServices() }
            assertTrue(activeServices.isEmpty())
            assertNull(shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_NOTIFICATION_ID))
            assertNotNull(shadowNm.getNotification(BraveVPNService.REMOTE_SERVICE_ERROR_NOTIFICATION_ID))
        }

    @Test
    fun `multi-server remote services stop removed child server and preserve remaining`() =
        runBlocking {
            val service = serviceController.create().get()
            mockkObject(RpnProxyManager)
            every { RpnProxyManager.isRpnActive() } returns true
            coEvery { RpnProxyManager.getCountryConfigByKey("us-nyc") } returns null
            coEvery { RpnProxyManager.getCountryConfigByKey("de-fra") } returns null

            val adapter = mockk<GoVpnAdapter>(relaxed = true)
            every { adapter.hasTunnel() } returns true
            coEvery { adapter.getWinByKey(any()) } returns null
            coEvery { adapter.getWinByKey("us-nyc") } returns mockk(relaxed = true)
            coEvery { adapter.getWinByKey("de-fra") } returns mockk(relaxed = true)
            coEvery { adapter.removeWinServer(any()) } returns Pair(true, "ok")

            val activeStatuses = mutableMapOf<GoVpnAdapter.RemoteServiceKey, Int>()
            val activeInfos = mutableMapOf<GoVpnAdapter.RemoteServiceKey, GoVpnAdapter.RemoteServiceInfo>()
            coEvery { adapter.startRemoteService(any(), any(), any(), any()) } answers {
                val type = firstArg<GoVpnAdapter.RemoteServiceType>()
                val cfg = secondArg<RemoteServiceConfig>()
                val srvKey = RemoteServiceConfig.normalizeServerKey(thirdArg())
                val key = GoVpnAdapter.RemoteServiceKey.of(srvKey, type)
                val info = GoVpnAdapter.RemoteServiceInfo(
                    type = type,
                    id = if (srvKey == RemoteServiceConfig.AUTO_KEY) type.label else "${type.label}:$srvKey",
                    addr = "0.0.0.0:${cfg.port}",
                    port = cfg.port.toString(),
                    serverKey = srvKey
                )
                activeStatuses[key] = GoVpnAdapter.SVC_OK
                activeInfos[key] = info
                info
            }
            coEvery { adapter.stopRemoteServicesForServer(any()) } answers {
                val srvKey = RemoteServiceConfig.normalizeServerKey(firstArg())
                GoVpnAdapter.RemoteServiceType.entries.forEach { t ->
                    val k = GoVpnAdapter.RemoteServiceKey.of(srvKey, t)
                    activeStatuses.remove(k)
                    activeInfos.remove(k)
                }
            }
            coEvery { adapter.stopAllRemoteServices() } answers {
                activeStatuses.clear()
                activeInfos.clear()
            }
            every { adapter.trackedRemoteServiceKeys() } answers { activeStatuses.keys.toSet() }
            coEvery { adapter.remoteServiceStatus(any(), any()) } answers {
                val type = firstArg<GoVpnAdapter.RemoteServiceType>()
                val srvKey = secondArg<String>()
                activeStatuses[GoVpnAdapter.RemoteServiceKey.of(srvKey, type)]
            }
            every { adapter.remoteServiceInfo(any(), any()) } answers {
                val type = firstArg<GoVpnAdapter.RemoteServiceType>()
                val srvKey = secondArg<String>()
                activeInfos[GoVpnAdapter.RemoteServiceKey.of(srvKey, type)]
            }

            val vpnAdapterField = BraveVPNService::class.java.getDeclaredField("vpnAdapter")
            vpnAdapterField.isAccessible = true
            vpnAdapterField.set(service, adapter)

            val mockCm = mockk<ConnectivityManager>(relaxed = true)
            val cmField = BraveVPNService::class.java.getDeclaredField("cm")
            cmField.isAccessible = true
            cmField.set(service, mockCm)

            val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42"))
            every { mockCm.activeNetwork } returns wifi.network
            every { mockCm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
            service.underlyingNetworks = underlyingNetworks(v4 = listOf(wifi), useActive = true)

            // Missing child proxy returns ServerUnavailable without starting
            val unavailable = service.startRemoteService(
                GoVpnAdapter.RemoteServiceType.SOCKS5,
                RemoteServiceConfig(port = 1090),
                serverKey = "missing"
            )
            assertEquals(RemoteServiceStartResult.ServerUnavailable, unavailable)

            assertTrue(
                service.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.SOCKS5,
                    RemoteServiceConfig(port = 1080),
                    serverKey = RpnProxyManager.AUTO_SERVER_ID
                ) is RemoteServiceStartResult.Started
            )
            assertTrue(
                service.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.SOCKS5,
                    RemoteServiceConfig(port = 1081),
                    serverKey = "us-nyc"
                ) is RemoteServiceStartResult.Started
            )
            assertTrue(
                service.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.HTTP,
                    RemoteServiceConfig(port = 8082),
                    serverKey = "de-fra"
                ) is RemoteServiceStartResult.Started
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals(3, service.getActiveRemoteServices().size)

            // Removing child server us-nyc stops only its listeners and keeps AUTO + de-fra active
            val removed = service.removeWinServer("us-nyc")
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(removed.first)
            coVerify(exactly = 1) { adapter.stopRemoteServicesForServer("us-nyc") }

            val remainingKeys = service.getActiveRemoteServices().keys
            assertEquals(
                setOf(
                    GoVpnAdapter.RemoteServiceKey.of(RpnProxyManager.AUTO_SERVER_ID, GoVpnAdapter.RemoteServiceType.SOCKS5),
                    GoVpnAdapter.RemoteServiceKey.of("de-fra", GoVpnAdapter.RemoteServiceType.HTTP)
                ),
                remainingKeys
            )

            // AUTO / blank removal must never stop AUTO remote listeners via prefix match
            service.removeWinServer(RpnProxyManager.AUTO_SERVER_ID)
            service.removeWinServer("")
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            coVerify(exactly = 0) { adapter.stopRemoteServicesForServer(RpnProxyManager.AUTO_SERVER_ID) }
            coVerify(exactly = 0) { adapter.stopRemoteServicesForServer("") }
            assertEquals(remainingKeys, service.getActiveRemoteServices().keys)
        }

    @Test
    fun `debug mode falls back to loopback when wifi is absent`() = runBlocking {
        val service = serviceController.create().get()
        mockkObject(RpnProxyManager)
        every { RpnProxyManager.isRpnActive() } returns true

        val adapter = mockk<GoVpnAdapter>(relaxed = true)
        every { persistentState.getVpnEnabled() } returns true
        every { adapter.hasTunnel() } returns true
        coEvery { adapter.updateTun(any(), any()) } returns true
        val startedInfo = GoVpnAdapter.RemoteServiceInfo(
            type = GoVpnAdapter.RemoteServiceType.SOCKS5,
            id = "svcsocks5",
            addr = "0.0.0.0:1080",
            port = "1080"
        )
        coEvery { adapter.startRemoteService(any(), any()) } returns startedInfo
        coEvery { adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.SOCKS5) } returns GoVpnAdapter.SVC_OK
        coEvery { adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.HTTP) } returns null
        every { adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5) } returns startedInfo

        val vpnAdapterField = BraveVPNService::class.java.getDeclaredField("vpnAdapter")
        vpnAdapterField.isAccessible = true
        vpnAdapterField.set(service, adapter)

        val mockCm = mockk<ConnectivityManager>(relaxed = true)
        val cmField = BraveVPNService::class.java.getDeclaredField("cm")
        cmField.isAccessible = true
        cmField.set(service, mockCm)

        val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))
        every { mockCm.activeNetwork } returns cell.network
        every { mockCm.getNetworkCapabilities(cell.network) } returns cell.capabilities
        service.underlyingNetworks = underlyingNetworks(v4 = listOf(cell), useActive = true)

        val oldDebug = com.celzero.bravedns.RethinkDnsApplication.DEBUG
        com.celzero.bravedns.RethinkDnsApplication.DEBUG = true
        try {
            val res = service.startRemoteService(
                GoVpnAdapter.RemoteServiceType.SOCKS5,
                RemoteServiceConfig(port = 1080)
            )
            assertTrue(res is RemoteServiceStartResult.Started)
            assertEquals("127.0.0.1", (res as RemoteServiceStartResult.Started).lanIp)
            assertEquals("127.0.0.1", service.getRemoteServiceLanIp())
        } finally {
            com.celzero.bravedns.RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `unregisterWin stops remote services even when isRpnActive is true`() = runBlocking {
        val service = serviceController.create().get()
        mockkObject(RpnProxyManager)
        every { RpnProxyManager.isRpnActive() } returns true

        val adapter = mockk<GoVpnAdapter>(relaxed = true)
        coEvery { adapter.unregisterWin() } returns true

        val vpnAdapterField = BraveVPNService::class.java.getDeclaredField("vpnAdapter")
        vpnAdapterField.isAccessible = true
        vpnAdapterField.set(service, adapter)

        assertTrue(service.unregisterWin())
        coVerify(exactly = 1) { adapter.stopAllRemoteServices() }
        coVerify(exactly = 1) { adapter.unregisterWin() }
    }

    @Test
    fun `onProxyRemoved stops child server case-insensitively and stops all when main WIN removed`() =
        runBlocking {
            val service = serviceController.create().get()
            mockkObject(RpnProxyManager)
            every { RpnProxyManager.isRpnActive() } returns true
            coEvery { RpnProxyManager.getCountryConfigByKey(any()) } returns null

            val adapter = mockk<GoVpnAdapter>(relaxed = true)
            every { adapter.hasTunnel() } returns true
            coEvery { adapter.isWinRegistered() } returns true
            coEvery { adapter.getWinByKey(any()) } returns null
            coEvery { adapter.getWinByKey("us-nyc") } returns mockk(relaxed = true)

            val activeStatuses = mutableMapOf<GoVpnAdapter.RemoteServiceKey, Int>()
            val activeInfos = mutableMapOf<GoVpnAdapter.RemoteServiceKey, GoVpnAdapter.RemoteServiceInfo>()
            coEvery { adapter.startRemoteService(any(), any(), any(), any()) } answers {
                val type = firstArg<GoVpnAdapter.RemoteServiceType>()
                val cfg = secondArg<RemoteServiceConfig>()
                val srvKey = RemoteServiceConfig.normalizeServerKey(thirdArg())
                val key = GoVpnAdapter.RemoteServiceKey.of(srvKey, type)
                val info = GoVpnAdapter.RemoteServiceInfo(
                    type = type,
                    id = if (srvKey == RemoteServiceConfig.AUTO_KEY) type.label else "${type.label}:$srvKey",
                    addr = "0.0.0.0:${cfg.port}",
                    port = cfg.port.toString(),
                    serverKey = srvKey
                )
                activeStatuses[key] = GoVpnAdapter.SVC_OK
                activeInfos[key] = info
                info
            }
            coEvery { adapter.stopRemoteServicesForServer(any()) } answers {
                val norm = RemoteServiceConfig.normalizeServerKey(firstArg())
                activeStatuses.keys
                    .filter { it.serverKey.equals(norm, ignoreCase = true) }
                    .toList()
                    .forEach { k ->
                        activeStatuses.remove(k)
                        activeInfos.remove(k)
                    }
            }
            coEvery { adapter.stopAllRemoteServices() } answers {
                activeStatuses.clear()
                activeInfos.clear()
            }
            every { adapter.trackedRemoteServiceKeys() } answers { activeStatuses.keys.toSet() }
            coEvery { adapter.remoteServiceStatus(any(), any()) } answers {
                val type = firstArg<GoVpnAdapter.RemoteServiceType>()
                val srvKey = secondArg<String>()
                activeStatuses[GoVpnAdapter.RemoteServiceKey.of(srvKey, type)]
            }
            every { adapter.remoteServiceInfo(any(), any()) } answers {
                val type = firstArg<GoVpnAdapter.RemoteServiceType>()
                val srvKey = secondArg<String>()
                activeInfos[GoVpnAdapter.RemoteServiceKey.of(srvKey, type)]
            }

            val vpnAdapterField = BraveVPNService::class.java.getDeclaredField("vpnAdapter")
            vpnAdapterField.isAccessible = true
            vpnAdapterField.set(service, adapter)

            val mockCm = mockk<ConnectivityManager>(relaxed = true)
            val cmField = BraveVPNService::class.java.getDeclaredField("cm")
            cmField.isAccessible = true
            cmField.set(service, mockCm)

            val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42"))
            every { mockCm.activeNetwork } returns wifi.network
            every { mockCm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
            service.underlyingNetworks = underlyingNetworks(v4 = listOf(wifi), useActive = true)

            assertTrue(
                service.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.SOCKS5,
                    RemoteServiceConfig(port = 1080),
                    serverKey = RpnProxyManager.AUTO_SERVER_ID
                ) is RemoteServiceStartResult.Started
            )
            assertTrue(
                service.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.SOCKS5,
                    RemoteServiceConfig(port = 1081),
                    serverKey = "us-nyc"
                ) is RemoteServiceStartResult.Started
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, service.getActiveRemoteServices().size)

            // Firestack removes child proxy with uppercased CC ("wgyrpnUS-NYC")
            coEvery { adapter.getWinByKey("us-nyc") } returns null
            service.onProxyRemoved(Backend.RpnWin + "US-NYC", "h1")
            val firstDeadline = System.currentTimeMillis() + 3_000L
            while (service.getActiveRemoteServices().size > 1 && System.currentTimeMillis() < firstDeadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals(
                setOf(GoVpnAdapter.RemoteServiceKey.of(RpnProxyManager.AUTO_SERVER_ID, GoVpnAdapter.RemoteServiceType.SOCKS5)),
                service.getActiveRemoteServices().keys
            )

            // Main WIN removed -> stops all remaining remote services
            coEvery { adapter.isWinRegistered() } returns false
            service.onProxyRemoved(Backend.RpnWin + "**", "h2")
            val secondDeadline = System.currentTimeMillis() + 3_000L
            while (service.getActiveRemoteServices().isNotEmpty() && System.currentTimeMillis() < secondDeadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            coVerify(atLeast = 1) { adapter.stopAllRemoteServices() }
            assertTrue(service.getActiveRemoteServices().isEmpty())
        }

    @Test
    fun `onStartCommand coalesces duplicate starts while database refresh is pending`() {
        val service = serviceController.create().get()
        preResolveEventLogger(service)
        val refreshStarted = CompletableDeferred<Unit>()
        val refreshGate = CompletableDeferred<Unit>()
        coEvery { rdb.refresh(any(), any()) } coAnswers {
            refreshStarted.complete(Unit)
            refreshGate.await()
            secondArg<suspend () -> Unit>().invoke()
        }

        val intent = Intent(service, BraveVPNService::class.java)
        service.onStartCommand(intent, 0, 1)
        assertTrue(service.isStartCommandInProgress())

        Shadows.shadowOf(Looper.getMainLooper()).idle()
        runBlocking { refreshStarted.await() }
        assertTrue(service.isStartCommandInProgress())

        // Duplicate start while refresh + restart is still pending must coalesce cleanly.
        service.onStartCommand(intent, 0, 2)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        coVerify(exactly = 1) { rdb.refresh(any(), any()) }

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        refreshGate.complete(Unit)
        assertFalse(service.isStartCommandInProgress())
    }

    @Test
    fun `VpnController start skips autoAttempt only while start command is in progress`() {
        unmockkObject(VpnController)
        val mockService = mockk<BraveVPNService>(relaxed = true)
        every { mockService.hasTunnel() } returns false
        every { mockService.isStartCommandInProgress() } returns true
        VpnController.onVpnCreated(mockService)

        val ctx = mockk<Context>(relaxed = true)
        VpnController.start(ctx, autoAttempt = true)
        verify(exactly = 0) { ctx.startForegroundService(any()) }
        verify(exactly = 0) { ctx.startService(any()) }

        every { mockService.isStartCommandInProgress() } returns false
        VpnController.start(ctx, autoAttempt = true)
        verify(exactly = 1) { ctx.startForegroundService(any()) }
    }

    @Test
    fun `onStartCommand supersedes pending signalStopService and clears vpnStopRequested`() {
        val service = serviceController.create().get()
        preResolveEventLogger(service)

        val adapter = mockk<GoVpnAdapter>(relaxed = true)
        every { persistentState.getVpnEnabled() } returns true
        every { adapter.hasTunnel() } returns true
        coEvery { adapter.updateTun(any(), any()) } returns true
        val vpnAdapterField = BraveVPNService::class.java.getDeclaredField("vpnAdapter")
        vpnAdapterField.isAccessible = true
        vpnAdapterField.set(service, adapter)

        val vpnStopField = BraveVPNService::class.java.getDeclaredField("vpnStopRequested")
        vpnStopField.isAccessible = true
        val vpnStopRequested = vpnStopField.get(service) as AtomicBoolean

        val drainStarted = CompletableDeferred<Unit>()
        val drainGate = CompletableDeferred<Unit>()
        coEvery { trafficStatsAggregator.stopWithFinalDrain() } coAnswers {
            drainStarted.complete(Unit)
            drainGate.await()
        }

        val refreshStarted = CompletableDeferred<Unit>()
        val refreshGate = CompletableDeferred<Unit>()
        coEvery { rdb.refresh(any(), any()) } coAnswers {
            refreshStarted.complete(Unit)
            refreshGate.await()
            secondArg<suspend () -> Unit>().invoke()
        }

        service.signalStopService("testStop", userInitiated = true)
        assertTrue(vpnStopRequested.get())
        runBlocking { drainStarted.await() }

        // A new start arriving while stop teardown is still running must clear vpnStopRequested
        // and supersede the stale stopSelf / closeTun.
        service.onStartCommand(Intent(service, BraveVPNService::class.java), 0, 2)
        assertFalse(vpnStopRequested.get())
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        drainGate.complete(Unit)
        Thread.sleep(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse(Shadows.shadowOf(service).isStoppedBySelf)
        coVerify(exactly = 0) { adapter.closeTun(any()) }

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        refreshGate.complete(Unit)
    }

    @Test
    fun `onStartCommand recovers after completed signalStopServiceAwait on reused service`(): Unit =
        runBlocking {
            val service = serviceController.create().get()
            preResolveEventLogger(service)

            val adapter = mockk<GoVpnAdapter>(relaxed = true)
            every { adapter.hasTunnel() } returns true
            val vpnAdapterField = BraveVPNService::class.java.getDeclaredField("vpnAdapter")
            vpnAdapterField.isAccessible = true
            vpnAdapterField.set(service, adapter)

            val vpnStopField = BraveVPNService::class.java.getDeclaredField("vpnStopRequested")
            vpnStopField.isAccessible = true
            val vpnStopRequested = vpnStopField.get(service) as AtomicBoolean

            service.signalStopServiceAwait("testStopAwait", userInitiated = true)
            assertTrue(vpnStopRequested.get())
            assertTrue(Shadows.shadowOf(service).isStoppedBySelf)
            coVerify(exactly = 1) { adapter.closeTun(any()) }

            val refreshStarted = CompletableDeferred<Unit>()
            val refreshGate = CompletableDeferred<Unit>()
            coEvery { rdb.refresh(any(), any()) } coAnswers {
                refreshStarted.complete(Unit)
                refreshGate.await()
                secondArg<suspend () -> Unit>().invoke()
            }

            // Re-start delivered to the same Service instance before onDestroy must recover.
            service.onStartCommand(Intent(service, BraveVPNService::class.java), 0, 2)
            assertFalse(vpnStopRequested.get())
            assertTrue(service.isStartCommandInProgress())
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            refreshStarted.await()

            serviceController.destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            refreshGate.complete(Unit)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `collectCoalescedRestarts fires repeated identical reasons`() = runTest {
        val ch = Channel<BraveVPNService.RestartRequest>(Channel.CONFLATED)
        val fired = mutableListOf<String>()
        val job = launch {
            BraveVPNService.collectCoalescedRestarts(
                channel = ch,
                initialLastRestartMs = 0L,
                clockMs = { testScheduler.currentTime }
            ) { fired.add(it) }
        }

        ch.trySend(BraveVPNService.RestartRequest("nwDisconnect", testScheduler.currentTime))
        advanceTimeBy(BraveVPNService.VPN_RESTART_DEBOUNCE_MS - 1)
        runCurrent()
        assertTrue(fired.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("nwDisconnect"), fired)

        ch.trySend(BraveVPNService.RestartRequest("nwDisconnect", testScheduler.currentTime))
        advanceTimeBy(BraveVPNService.VPN_RESTART_DEBOUNCE_MS)
        runCurrent()
        assertEquals(listOf("nwDisconnect", "nwDisconnect"), fired)

        ch.close()
        job.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `collectCoalescedRestarts flushes at maxWait under continuous rapid bursts`() = runTest {
        val ch = Channel<BraveVPNService.RestartRequest>(Channel.CONFLATED)
        val fired = mutableListOf<String>()
        val job = launch {
            BraveVPNService.collectCoalescedRestarts(
                channel = ch,
                initialLastRestartMs = 0L,
                clockMs = { testScheduler.currentTime }
            ) { fired.add(it) }
        }

        ch.trySend(BraveVPNService.RestartRequest("burst-0", testScheduler.currentTime))
        for (i in 1..8) {
            advanceTimeBy(1000L)
            runCurrent()
            ch.trySend(BraveVPNService.RestartRequest("burst-$i", testScheduler.currentTime))
        }
        assertTrue(fired.isEmpty())

        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(listOf("burst-8"), fired)

        ch.close()
        job.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `collectCoalescedRestarts enforces minimum interval for Firestack uptimeThreshold`() =
        runTest {
            val ch = Channel<BraveVPNService.RestartRequest>(Channel.CONFLATED)
            val firedAt = mutableListOf<Pair<String, Long>>()
            val job = launch {
                BraveVPNService.collectCoalescedRestarts(
                    channel = ch,
                    initialLastRestartMs = 0L,
                    debounceMs = 500L,
                    maxWaitMs = 1500L,
                    minIntervalMs = BraveVPNService.VPN_RESTART_MIN_INTERVAL_MS,
                    clockMs = { testScheduler.currentTime }
                ) { reason ->
                    firedAt.add(reason to testScheduler.currentTime)
                }
            }

            ch.trySend(BraveVPNService.RestartRequest("first", testScheduler.currentTime))
            advanceTimeBy(3000L)
            runCurrent()
            assertEquals(listOf("first" to 3000L), firedAt)

            ch.trySend(BraveVPNService.RestartRequest("second", testScheduler.currentTime))
            advanceTimeBy(2999L)
            runCurrent()
            assertEquals(1, firedAt.size)

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(listOf("first" to 3000L, "second" to 6000L), firedAt)

            ch.close()
            job.cancel()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `collectCoalescedRestarts exits cleanly when channel closes while waiting`() = runTest {
        val ch = Channel<BraveVPNService.RestartRequest>(Channel.CONFLATED)
        val fired = mutableListOf<String>()
        val job = launch {
            BraveVPNService.collectCoalescedRestarts(
                channel = ch,
                initialLastRestartMs = 0L,
                clockMs = { testScheduler.currentTime }
            ) { fired.add(it) }
        }

        ch.trySend(BraveVPNService.RestartRequest("pending", testScheduler.currentTime))
        advanceTimeBy(1000L)
        runCurrent()
        ch.close()
        advanceTimeBy(5000L)
        runCurrent()

        assertTrue(fired.isEmpty())
        assertTrue(job.isCompleted)
    }

    @Test
    fun `resolveProxyNetworkState useActive true handles cellular without leaking wifi ssid`() {
        val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))
        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42"))
        val networks =
            ConnectionMonitor.UnderlyingNetworks(
                ipv4Net = listOf(wifi, cell),
                ipv6Net = listOf(cell),
                vpnRoutes = null,
                useActive = true,
                minMtu = 1500,
                isActiveNetworkMetered = true,
                isActiveNetworkCellular = true,
                activeSsid = null,
                lastUpdated = 1L,
                dnsServers = emptyMap()
            )

        val state =
            BraveVPNService.resolveProxyNetworkState(
                networks = networks,
                activeNetwork = cell.network,
                activeCapabilities = capsFor(hasCellular = true),
                observedNetworks = emptyList(),
                useMultipleNetworks = false
            )

        assertTrue(state.isMobileActive)
        assertFalse(state.isWifiActive)
        assertEquals("", state.ssid)
    }

    @Test
    fun `resolveProxyNetworkState useActive true reports no mobile or wifi on ethernet`() {
        val eth = netProp(303L, hasWifi = false, lp = linkPropsFor("192.168.2.10"), hasEthernet = true)
        val networks = underlyingNetworks(v4 = listOf(eth), useActive = true)

        val state =
            BraveVPNService.resolveProxyNetworkState(
                networks = networks,
                activeNetwork = eth.network,
                activeCapabilities = eth.capabilities,
                observedNetworks = emptyList(),
                useMultipleNetworks = false
            )

        assertFalse(state.isMobileActive)
        assertFalse(state.isWifiActive)
        assertEquals("", state.ssid)
    }

    @Test
    fun `resolveProxyNetworkState useMultipleNetworks Option A distinguishes dual-stack wifi vs split-family`() {
        val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))
        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42"))

        val dualWifi = underlyingNetworks(
            v4 = listOf(wifi, cell),
            v6 = listOf(wifi, cell),
            useActive = false
        )
        val dualWifiState =
            BraveVPNService.resolveProxyNetworkState(
                networks = dualWifi,
                activeNetwork = networkWithHandle(999L),
                activeCapabilities = capsFor(hasWifi = true, hasCellular = true, hasVpn = true),
                observedNetworks = emptyList(),
                useMultipleNetworks = true
            )
        assertFalse(dualWifiState.isMobileActive)
        assertTrue(dualWifiState.isWifiActive)
        assertEquals("TestWifi", dualWifiState.ssid)

        val split = underlyingNetworks(
            v4 = listOf(wifi),
            v6 = listOf(cell),
            useActive = false
        )
        val splitState =
            BraveVPNService.resolveProxyNetworkState(
                networks = split,
                activeNetwork = networkWithHandle(999L),
                activeCapabilities = capsFor(hasWifi = true, hasCellular = true, hasVpn = true),
                observedNetworks = emptyList(),
                useMultipleNetworks = true
            )
        assertTrue(splitState.isMobileActive)
        assertTrue(splitState.isWifiActive)
        assertEquals("TestWifi", splitState.ssid)
    }

    @Test
    fun `resolveProxyNetworkState in observer fallback handles ethernet active and offline empty state`() {
        val eth = netProp(303L, hasWifi = false, lp = null, hasEthernet = true)
        val standbyCell = netProp(101L, hasWifi = false, lp = null)

        val ethState =
            BraveVPNService.resolveProxyNetworkState(
                networks = null,
                activeNetwork = eth.network,
                activeCapabilities = eth.capabilities,
                observedNetworks = listOf(standbyCell),
                useMultipleNetworks = false,
                recentlyLostHandles = emptySet(),
                preferObserverFallback = true
            )
        assertFalse(ethState.isMobileActive)
        assertFalse(ethState.isWifiActive)
        assertEquals("", ethState.ssid)

        val offlineState =
            BraveVPNService.resolveProxyNetworkState(
                networks = null,
                activeNetwork = null,
                activeCapabilities = null,
                observedNetworks = emptyList(),
                useMultipleNetworks = false,
                recentlyLostHandles = setOf(standbyCell.network.networkHandle),
                preferObserverFallback = true
            )
        assertFalse(offlineState.isMobileActive)
        assertFalse(offlineState.isWifiActive)
        assertEquals("", offlineState.ssid)
    }

    @Test
    fun `resolveProxyNetworkState in observer fallback under useMultipleNetworks promotes cellular on wifi loss and keeps split family`() {
        val cell = netProp(101L, hasWifi = false, lp = null)
        val wifi = netProp(202L, hasWifi = true, lp = null)
        val multi = underlyingNetworks(
            v4 = listOf(wifi, cell),
            v6 = listOf(wifi, cell),
            useActive = false
        )

        val promotedState =
            BraveVPNService.resolveProxyNetworkState(
                networks = multi,
                activeNetwork = null,
                activeCapabilities = null,
                observedNetworks = listOf(cell),
                useMultipleNetworks = true,
                recentlyLostHandles = setOf(wifi.network.networkHandle),
                preferObserverFallback = true
            )
        assertTrue(promotedState.isMobileActive)
        assertFalse(promotedState.isWifiActive)
        assertEquals("", promotedState.ssid)

        val split = underlyingNetworks(
            v4 = listOf(wifi.copy(ssid = null)),
            v6 = listOf(cell),
            useActive = false
        )
        val updatedWifi = wifi.copy(ssid = "FreshWifi")
        val splitUpdatedState =
            BraveVPNService.resolveProxyNetworkState(
                networks = split,
                activeNetwork = null,
                activeCapabilities = null,
                observedNetworks = listOf(updatedWifi, cell),
                useMultipleNetworks = true,
                recentlyLostHandles = emptySet(),
                preferObserverFallback = true
            )
        assertTrue(splitUpdatedState.isMobileActive)
        assertTrue(splitUpdatedState.isWifiActive)
        assertEquals("FreshWifi", splitUpdatedState.ssid)
    }

    private data class PauseResumeInvocation(
        val isMobileActive: Boolean,
        val isWifiActive: Boolean,
        val ssid: String
    )

    private data class ProxyTestHarness(
        val service: BraveVPNService,
        val adapter: GoVpnAdapter,
        val cm: ConnectivityManager,
        val serializer: CoroutineDispatcher,
        val pauseResumeMutex: Mutex
    )

    private fun createProxyTestHarness(): ProxyTestHarness {
        val service = serviceController.create().get()
        preResolveEventLogger(service)
        every { persistentState.wgTaskerAutomationEnabled } returns false
        every { persistentState.useMultipleNetworks } returns false

        val adapter = mockk<GoVpnAdapter>(relaxed = true)
        every { persistentState.getVpnEnabled() } returns true
        every { adapter.hasTunnel() } returns true
        coEvery { adapter.updateTun(any(), any()) } returns true
        val vpnAdapterField = BraveVPNService::class.java.getDeclaredField("vpnAdapter")
        vpnAdapterField.isAccessible = true
        vpnAdapterField.set(service, adapter)

        val mockCm = mockk<ConnectivityManager>(relaxed = true)
        val cmField = BraveVPNService::class.java.getDeclaredField("cm")
        cmField.isAccessible = true
        cmField.set(service, mockCm)

        val serializerField = BraveVPNService::class.java.getDeclaredField("serializer")
        serializerField.isAccessible = true
        val serializer = serializerField.get(service) as CoroutineDispatcher

        val mutexField = BraveVPNService::class.java.getDeclaredField("proxyPauseResumeMutex")
        mutexField.isAccessible = true
        val mutex = mutexField.get(service) as Mutex

        return ProxyTestHarness(service, adapter, mockCm, serializer, mutex)
    }

    private fun stubSingleSsidWgConfig(
        id: Int = 1,
        useOnlyOnMetered: Boolean = false,
        ssidEnabled: Boolean = true,
        oneWireGuard: Boolean = false
    ) {
        mockkObject(WireguardManager)
        mockkObject(RpnProxyManager)
        every { RpnProxyManager.isRpnActive() } returns false
        coEvery { RpnProxyManager.getEnabledConfigs() } returns emptySet()

        val wgCfg = mockk<WgConfig>()
        every { wgCfg.getId() } returns id
        val wgFiles = WgConfigFilesImmutable(
            id = id,
            name = "wg-$id",
            configPath = "/test/wg$id.conf",
            serverResponse = "",
            isActive = true,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = oneWireGuard,
            useOnlyOnMetered = useOnlyOnMetered,
            isDeletable = true,
            ssidEnabled = ssidEnabled,
            ssids = "",
            isSplitProxy = false
        )
        every { WireguardManager.getActiveConfigs() } returns listOf(wgCfg)
        every { WireguardManager.getConfigFilesById(id) } returns wgFiles
    }

    private fun awaitCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("Timed out after ${timeoutMs}ms waiting for condition", predicate())
    }

    private fun runOnSerializer(harness: ProxyTestHarness, block: suspend () -> Unit) {
        val done = CompletableDeferred<Throwable?>()
        CoroutineScope(Dispatchers.IO).launch(harness.serializer) {
            try {
                block()
                done.complete(null)
            } catch (t: Throwable) {
                done.complete(t)
            }
        }
        awaitCondition { done.isCompleted }
        runBlocking { done.await() }?.let { throw it }
    }

    @Suppress("UNCHECKED_CAST")
    private fun snapshotObservedHandles(harness: ProxyTestHarness): List<Long> {
        var handles = emptyList<Long>()
        val field = BraveVPNService::class.java.getDeclaredField("observedNetworks")
        field.isAccessible = true
        runOnSerializer(harness) {
            val set = field.get(harness.service) as LinkedHashSet<ConnectionMonitor.NetworkProperties>
            handles = set.map { it.network.networkHandle }
        }
        return handles
    }

    @Suppress("UNCHECKED_CAST")
    private fun snapshotRecentlyLostHandles(harness: ProxyTestHarness): Set<Long> {
        var handles = emptySet<Long>()
        val field = BraveVPNService::class.java.getDeclaredField("recentlyLostObservedHandles")
        field.isAccessible = true
        runOnSerializer(harness) {
            handles = (field.get(harness.service) as LinkedHashSet<Long>).toSet()
        }
        return handles
    }

    @Test
    fun `refreshOrPauseOrResumeOrReAddProxies releases proxyPauseResumeMutex during refreshAndReAddProxies and snapshots post-refresh state`() {
        val harness = createProxyTestHarness()
        stubSingleSsidWgConfig(id = 1, ssidEnabled = true)

        val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))
        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42"))
        every { harness.cm.activeNetwork } returns cell.network
        every { harness.cm.getNetworkCapabilities(cell.network) } returns cell.capabilities
        harness.service.underlyingNetworks = underlyingNetworks(v4 = listOf(cell), useActive = true)

        val refreshStarted = CompletableDeferred<Unit>()
        val refreshGate = CompletableDeferred<Unit>()
        coEvery { harness.adapter.refreshAndReAddProxies(any()) } coAnswers {
            refreshStarted.complete(Unit)
            refreshGate.await()
        }

        val invocations = CopyOnWriteArrayList<PauseResumeInvocation>()
        coEvery {
            harness.adapter.pauseAndResumeProxies(any(), any(), any(), any(), any(), any())
        } coAnswers {
            invocations +=
                PauseResumeInvocation(
                    isMobileActive = thirdArg(),
                    isWifiActive = arg(3),
                    ssid = arg(4)
                )
        }

        // Pre-refresh reconciliation unpauses/aligns proxies before refreshAndReAddProxies runs,
        // then releases proxyPauseResumeMutex while refreshAndReAddProxies is stalled.
        runBlocking { harness.service.refreshOrPauseOrResumeOrReAddProxies() }
        awaitCondition { refreshStarted.isCompleted && invocations.size == 1 }
        assertEquals(PauseResumeInvocation(isMobileActive = true, isWifiActive = false, ssid = ""), invocations[0])

        // Switch to Wi-Fi while refreshAndReAddProxies() is still stalled on Firestack I/O:
        // the observer pause/resume path must complete immediately without waiting on refresh.
        every { harness.cm.activeNetwork } returns wifi.network
        every { harness.cm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
        harness.service.onNetworkEvent(wifi.network, NetworkLifecycleObserver.EventType.NETWORK_ADDED, "TestWifi")
        awaitCondition { invocations.size == 2 }
        assertFalse(refreshGate.isCompleted)
        assertEquals(PauseResumeInvocation(isMobileActive = false, isWifiActive = true, ssid = "TestWifi"), invocations[1])

        // Update ConnectionMonitor state and let refreshAndReAddProxies() finish: the subsequent
        // pauseAndResumeProxies() pass must snapshot the fresh post-refresh Wi-Fi state.
        harness.service.underlyingNetworks = underlyingNetworks(v4 = listOf(wifi), useActive = true)
        refreshGate.complete(Unit)
        awaitCondition { invocations.size == 3 }
        assertEquals(PauseResumeInvocation(isMobileActive = false, isWifiActive = true, ssid = "TestWifi"), invocations[2])

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `onNetworkDisconnected serializes disconnect pauses under proxyPauseResumeMutex including oneWireGuard`() {
        val harness = createProxyTestHarness()
        mockkObject(WireguardManager)
        mockkObject(RpnProxyManager)
        every { RpnProxyManager.isRpnActive() } returns true
        coEvery { RpnProxyManager.getEnabledConfigs() } returns emptySet()

        val oneWgCfg = mockk<WgConfig>()
        every { oneWgCfg.getId() } returns 1
        val oneWgFiles = WgConfigFilesImmutable(
            id = 1,
            name = "one-wg-mobile",
            configPath = "/test/wg1.conf",
            serverResponse = "",
            isActive = true,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = true,
            useOnlyOnMetered = true,
            isDeletable = true,
            ssidEnabled = false,
            ssids = "",
            isSplitProxy = false
        )
        val ssidWgCfg = mockk<WgConfig>()
        every { ssidWgCfg.getId() } returns 2
        val ssidWgFiles = WgConfigFilesImmutable(
            id = 2,
            name = "ssid-wg",
            configPath = "/test/wg2.conf",
            serverResponse = "",
            isActive = true,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false,
            isDeletable = true,
            ssidEnabled = true,
            ssids = "",
            isSplitProxy = false
        )
        every { WireguardManager.getActiveConfigs() } returns listOf(oneWgCfg, ssidWgCfg)
        every { WireguardManager.getConfigFilesById(1) } returns oneWgFiles
        every { WireguardManager.getConfigFilesById(2) } returns ssidWgFiles

        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42"))
        every { harness.cm.activeNetwork } returns wifi.network
        every { harness.cm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
        harness.service.underlyingNetworks = underlyingNetworks(v4 = listOf(wifi), useActive = true)

        val observerInLock = CompletableDeferred<Unit>()
        val observerGate = CompletableDeferred<Unit>()
        coEvery {
            harness.adapter.pauseAndResumeProxies(any(), any(), any(), any(), any(), any())
        } coAnswers {
            observerInLock.complete(Unit)
            observerGate.await()
        }

        harness.service.onNetworkEvent(wifi.network, NetworkLifecycleObserver.EventType.NETWORK_ADDED, "TestWifi")
        awaitCondition { observerInLock.isCompleted }

        val pausedIds = CopyOnWriteArrayList<String>()
        val rpnPaused = AtomicBoolean(false)
        coEvery { harness.adapter.pauseWireguard(any()) } coAnswers {
            pausedIds.add(firstArg())
            true
        }
        coEvery { harness.adapter.pauseMobileOrSsidRpnOnNoNw() } answers {
            rpnPaused.set(true)
        }

        runOnSerializer(harness) {
            harness.service.onNetworkDisconnected(underlyingNetworks(), forceRestart = true)
        }
        Thread.sleep(50)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("disconnect pauses must wait for proxyPauseResumeMutex", pausedIds.isEmpty())
        assertFalse(rpnPaused.get())

        observerGate.complete(Unit)
        awaitCondition {
            pausedIds.contains("${ProxyManager.ID_WG_BASE}1") &&
                pausedIds.contains("${ProxyManager.ID_WG_BASE}2") &&
                rpnPaused.get()
        }

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `onNetworkDisconnected skips stale disconnect pause when connectivity recovers before acquiring proxyPauseResumeMutex`() {
        val harness = createProxyTestHarness()
        stubSingleSsidWgConfig(id = 1, ssidEnabled = true)

        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42"))
        val pausedIds = CopyOnWriteArrayList<String>()
        val resumeSeen = CompletableDeferred<Unit>()
        coEvery { harness.adapter.pauseWireguard(any()) } coAnswers {
            pausedIds.add(firstArg())
            true
        }
        coEvery {
            harness.adapter.pauseAndResumeProxies(any(), any(), any(), any(), any(), any())
        } coAnswers {
            resumeSeen.complete(Unit).let {}
        }

        // Hold proxyPauseResumeMutex while disconnect and immediate recovery race.
        runBlocking { harness.pauseResumeMutex.lock() }
        try {
            runOnSerializer(harness) {
                harness.service.onNetworkDisconnected(underlyingNetworks(), forceRestart = true)
            }
            // Yield briefly so io("pauseOnNoNw") reaches proxyPauseResumeMutex.lock() before recovery runs.
            Thread.sleep(50)
            every { harness.cm.activeNetwork } returns wifi.network
            every { harness.cm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
            runOnSerializer(harness) {
                harness.service.onNetworkConnected(
                    underlyingNetworks(v4 = listOf(wifi), useActive = true),
                    forceRestart = false
                )
            }
        } finally {
            harness.pauseResumeMutex.unlock()
        }

        awaitCondition { resumeSeen.isCompleted }
        runBlocking { harness.service.pauseRestrictedProxiesOnDisconnect() }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("stale disconnect pause must be skipped after recovery", pausedIds.isEmpty())

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `onNetworkEvent applies observedNetworks in arrival order and coalesces bursts`() {
        val harness = createProxyTestHarness()
        stubSingleSsidWgConfig(id = 1, ssidEnabled = true)

        val wifi1 = netProp(201L, hasWifi = true, lp = null).copy(ssid = "WifiOne")
        val cell1 = netProp(101L, hasWifi = false, lp = null)
        val wifi2 = netProp(202L, hasWifi = true, lp = null).copy(ssid = "FinalWifi")

        every { harness.cm.activeNetwork } returns null
        every { harness.cm.getNetworkCapabilities(wifi1.network) } returns wifi1.capabilities
        every { harness.cm.getNetworkCapabilities(cell1.network) } returns cell1.capabilities
        every { harness.cm.getNetworkCapabilities(wifi2.network) } returns wifi2.capabilities

        val firstCallStarted = CompletableDeferred<Unit>()
        val firstCallGate = CompletableDeferred<Unit>()
        val invocations = CopyOnWriteArrayList<PauseResumeInvocation>()
        coEvery {
            harness.adapter.pauseAndResumeProxies(any(), any(), any(), any(), any(), any())
        } coAnswers {
            val idx = invocations.size
            invocations +=
                PauseResumeInvocation(
                    isMobileActive = thirdArg(),
                    isWifiActive = arg(3),
                    ssid = arg(4)
                )
            if (idx == 0) {
                firstCallStarted.complete(Unit)
                firstCallGate.await()
            }
        }

        harness.service.onNetworkEvent(wifi1.network, NetworkLifecycleObserver.EventType.NETWORK_ADDED, "WifiOne")
        awaitCondition { firstCallStarted.isCompleted }

        // Fire a rapid burst while the first call still holds proxyPauseResumeMutex.
        harness.service.onNetworkEvent(cell1.network, NetworkLifecycleObserver.EventType.NETWORK_ADDED, null)
        harness.service.onNetworkEvent(wifi2.network, NetworkLifecycleObserver.EventType.NETWORK_ADDED, "Burst1")
        harness.service.onNetworkEvent(wifi2.network, NetworkLifecycleObserver.EventType.CAPABILITY_CHANGE, "Burst2")
        harness.service.onNetworkEvent(wifi1.network, NetworkLifecycleObserver.EventType.NETWORK_LOST, null)
        harness.service.onNetworkEvent(wifi2.network, NetworkLifecycleObserver.EventType.CAPABILITY_CHANGE, "FinalWifi")

        // Barrier on single-threaded serializer guarantees all queued state updates ran in arrival order.
        val handles = snapshotObservedHandles(harness)
        assertEquals(listOf(202L, 101L), handles)

        firstCallGate.complete(Unit)
        awaitCondition { invocations.size == 2 }
        Thread.sleep(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals("6 queued events after lock busy should coalesce to 1 pass", 2, invocations.size)
        assertEquals(PauseResumeInvocation(isMobileActive = false, isWifiActive = true, ssid = "FinalWifi"), invocations[1])

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `recentlyLostObservedHandles retains unresolved handles preserves newest on overflow and prunes on connect`() {
        val harness = createProxyTestHarness()
        stubSingleSsidWgConfig(id = 1, ssidEnabled = true)

        val wifi1 = netProp(201L, hasWifi = true, lp = null)
        val wifi2 = netProp(202L, hasWifi = true, lp = null)
        every { harness.cm.getNetworkCapabilities(wifi1.network) } returns wifi1.capabilities
        every { harness.cm.getNetworkCapabilities(wifi2.network) } returns wifi2.capabilities
        every { harness.cm.activeNetwork } returns wifi2.network

        // Mark wifi1 lost; a stale snapshot still listing [wifi1, wifi2] must retain wifi1's lost handle.
        harness.service.onNetworkEvent(wifi1.network, NetworkLifecycleObserver.EventType.NETWORK_LOST, null)
        assertEquals(setOf(201L), snapshotRecentlyLostHandles(harness))

        runOnSerializer(harness) {
            harness.service.onNetworkConnected(
                underlyingNetworks(v4 = listOf(wifi1, wifi2), useActive = true),
                forceRestart = false
            )
        }
        assertEquals(setOf(201L), snapshotRecentlyLostHandles(harness))

        // Once ConnectionMonitor delivers a fresh snapshot without wifi1, the lost handle is pruned.
        runOnSerializer(harness) {
            harness.service.onNetworkConnected(
                underlyingNetworks(v4 = listOf(wifi2), useActive = true),
                forceRestart = false
            )
        }
        assertTrue(snapshotRecentlyLostHandles(harness).isEmpty())

        // Losing more than 64 networks evicts only the oldest entries rather than clearing all 64.
        for (h in 1L..70L) {
            val n = networkWithHandle(h)
            every { harness.cm.getNetworkCapabilities(n) } returns capsFor(hasCellular = true)
            harness.service.onNetworkEvent(n, NetworkLifecycleObserver.EventType.NETWORK_LOST, null)
        }
        val retained = snapshotRecentlyLostHandles(harness)
        assertEquals(64, retained.size)
        assertEquals((7L..70L).toSet(), retained)

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `onDestroy closes serializer and initialized CoFactory executors without touching lazy delegates`() {
        val service = serviceController.create().get()

        val serializerField = BraveVPNService::class.java.getDeclaredField("serializer")
        serializerField.isAccessible = true
        val serializer = serializerField.get(service) as ExecutorCoroutineDispatcher
        val serializerExec = serializer.executor as ExecutorService
        assertFalse(serializerExec.isShutdown)

        val bind4DelegateField = BraveVPNService::class.java.getDeclaredField("bind4Dispatcher\$delegate")
        bind4DelegateField.isAccessible = true
        val bind4Delegate = bind4DelegateField.get(service) as Lazy<*>

        val dnsQueryDelegateField = BraveVPNService::class.java.getDeclaredField("dnsQueryDispatcher\$delegate")
        dnsQueryDelegateField.isAccessible = true
        val dnsQueryDelegate = dnsQueryDelegateField.get(service) as Lazy<*>

        assertFalse(bind4Delegate.isInitialized())
        assertFalse(dnsQueryDelegate.isInitialized())

        val bind4Factory = bind4Delegate.value as CoFactory<*>
        assertTrue(bind4Delegate.isInitialized())
        assertFalse(bind4Factory.isShutdown())

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Expected serializer executor to shut down on destroy", serializerExec.isShutdown)
        assertTrue("Expected initialized CoFactory executor to shut down on destroy", bind4Factory.isShutdown())
        assertFalse("Untouched lazy CoFactory must not be initialized during destroy", dnsQueryDelegate.isInitialized())
    }

    @Test
    fun `onDestroy clears dangling vpnAdapter and closes tunnel on appScope`() {
        val service = serviceController.create().get()
        val adapter = mockk<GoVpnAdapter>(relaxed = true)
        val vpnAdapterField = BraveVPNService::class.java.getDeclaredField("vpnAdapter")
        vpnAdapterField.isAccessible = true
        vpnAdapterField.set(service, adapter)

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertNull(vpnAdapterField.get(service))
        coVerify(exactly = 1) { adapter.closeTun("onDestroy") }
    }

    @Test
    fun `hasTunnel returns false while vpnStopRequested is set even if vpnAdapter is still up`() {
        val service = serviceController.create().get()
        val adapter = mockk<GoVpnAdapter>(relaxed = true)
        every { adapter.hasTunnel() } returns true
        BraveVPNService::class.java.getDeclaredField("vpnAdapter").apply {
            isAccessible = true
            set(service, adapter)
        }
        assertTrue(service.hasTunnel())

        BraveVPNService::class.java.getDeclaredField("vpnStopRequested").apply {
            isAccessible = true
            (get(service) as java.util.concurrent.atomic.AtomicBoolean).set(true)
        }
        assertFalse(service.hasTunnel())

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `formatVpnDestroyedEvent includes header code possibleCause and state across stop reasons`() {
        val cases = listOf(
            "startFg1: systemExempted=[SecurityException: denied], connectedDevice=[SecurityException: denied]" to "Android 14+ foreground service promotion failed",
            "noTunRestart1: why=nwChg, builder.establish() returned null" to "VpnService.Builder.establish() returned null or threw",
            "noTunRestart2: why=nwChg, updateLinkAndRoutes returned false" to "Firestack GoVpnAdapter creation, FD handoff",
            "nwRegFail: onVpnStart/AUTO/validated: SecurityException: err" to "ConnectivityManager.registerNetworkCallback failed",
            "goNotif(memLog): fatal socket error" to "Firestack/Go network engine emitted a USER-level fatal notification",
            "revoked: onRevoke callback (alwaysOn=false, lockdown=false)" to "System invoked onRevoke",
            "tasker_stop: caller=net.dinglisch.android.taskerm" to "External automation app sent VPN_STOP broadcast",
            "automation: caller=com.example.auto" to "External automation app sent VPN_STOP broadcast",
            "outOfSync: updateTun with vpnEnabled=false, hasTunnel=true" to "updateTun ran while persistentState.vpnEnabled was false",
            "customUnknown: detail" to "Non-user-initiated stop (customUnknown)"
        )

        for ((reason, expectedCausePrefix) in cases) {
            val expectedHeader = reason.substringBefore(':').trim()
            val (msg, details) = BraveVPNService.formatVpnDestroyedEvent(
                reason = reason,
                userInitiated = false,
                hadTunnel = true,
                vpnEnabled = true
            )
            assertEquals("vpn service destroyed ($expectedHeader)", msg)
            assertTrue("Missing reason in details for $reason: $details", details.contains("reason: $reason"))
            assertTrue(
                "Expected possibleCause prefix '$expectedCausePrefix' for $reason, got: $details",
                details.contains("possibleCause: $expectedCausePrefix")
            )
            assertTrue(
                "Missing state summary for $reason: $details",
                details.contains("state: userInitiated=false, hadTunnel=true, vpnEnabled=true")
            )
        }
    }

    @Test
    fun `signalStopServiceAwait logs VPN_STOP with detailed reason possibleCause and pre-teardown state`(): Unit =
        runBlocking {
            val service = serviceController.create().get()
            preResolveEventLogger(service)
            val persistentStateField = BraveVPNService::class.java.getDeclaredField("persistentState\$delegate")
            persistentStateField.isAccessible = true
            (persistentStateField.get(service) as Lazy<*>).value

            val adapter = mockk<GoVpnAdapter>(relaxed = true)
            every { adapter.hasTunnel() } returns true
            every { persistentState.getVpnEnabled() } returns true
            val vpnAdapterField = BraveVPNService::class.java.getDeclaredField("vpnAdapter")
            vpnAdapterField.isAccessible = true
            vpnAdapterField.set(service, adapter)

            val capturedMsg = mutableListOf<String>()
            val capturedDetails = mutableListOf<String?>()
            every {
                eventLogger.logHigh(
                    EventType.VPN_STOP,
                    capture(capturedMsg),
                    EventSource.SERVICE,
                    false,
                    captureNullable(capturedDetails)
                )
            } just Runs

            val fullReason = "noTunRestart1: why=nwChg, builder.establish() returned null"
            service.signalStopServiceAwait(fullReason, userInitiated = false)

            assertEquals(1, capturedMsg.size)
            assertEquals("vpn service destroyed (noTunRestart1)", capturedMsg.single())
            val details = capturedDetails.single()!!
            assertTrue(details.contains("reason: $fullReason"))
            assertTrue(details.contains("possibleCause: VpnService.Builder.establish() returned null or threw"))
            assertTrue(details.contains("state: userInitiated=false, hadTunnel=true, vpnEnabled=true"))

            serviceController.destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }

    @Test
    fun `onNetworkRegistrationFailed logs VPN_STOP with ConnectionMonitor registration failure reason`(): Unit =
        runBlocking {
            val service = serviceController.create().get()
            preResolveEventLogger(service)
            val persistentStateField = BraveVPNService::class.java.getDeclaredField("persistentState\$delegate")
            persistentStateField.isAccessible = true
            (persistentStateField.get(service) as Lazy<*>).value
            every { persistentState.getVpnEnabled() } returns true

            val cmField = BraveVPNService::class.java.getDeclaredField("connectionMonitor")
            cmField.isAccessible = true
            val monitor = cmField.get(service) as ConnectionMonitor
            val reasonField = ConnectionMonitor::class.java.getDeclaredField("lastRegistrationFailureReason")
            reasonField.isAccessible = true
            reasonField.set(monitor, "onVpnStart/AUTO/validated: SecurityException: quota exceeded")

            val logged = CompletableDeferred<Pair<String, String?>>()
            every {
                eventLogger.logHigh(
                    EventType.VPN_STOP,
                    any(),
                    EventSource.SERVICE,
                    false,
                    any()
                )
            } answers {
                logged.complete(secondArg<String>() to arg<String?>(4))
            }

            service.onNetworkRegistrationFailed()
            awaitCondition { logged.isCompleted }

            val (msg, details) = logged.await()
            assertEquals("vpn service destroyed (nwRegFail)", msg)
            assertNotNull(details)
            assertTrue(details!!.contains("nwRegFail: onVpnStart/AUTO/validated: SecurityException: quota exceeded"))
            assertTrue(details.contains("ConnectivityManager.registerNetworkCallback failed"))

            serviceController.destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }

    @Test
    fun `maybeNetworkStall logs diags stall detected event with stall duration and reason`(): Unit =
        runBlocking {
            val service = serviceController.create().get()
            preResolveEventLogger(service)

            val lastRxField = TunFlowManager::class.java.getDeclaredField("lastRxTrafficTime")
            lastRxField.isAccessible = true
            val prevLastRx = lastRxField.getLong(TunFlowManager)
            try {
                lastRxField.setLong(TunFlowManager, android.os.SystemClock.elapsedRealtime() - 35_000L)

                service.maybeNetworkStall()

                verify(exactly = 1) {
                    eventLogger.logMedium(
                        EventType.VPN_RESTART,
                        "diags stall detected",
                        EventSource.SERVICE,
                        false,
                        match { details ->
                            details != null &&
                                details.contains("reason=diags ") &&
                                details.contains("stallMs=") &&
                                details.contains("lastRxMs=")
                        }
                    )
                }
            } finally {
                lastRxField.setLong(TunFlowManager, prevLastRx)
                serviceController.destroy()
                Shadows.shadowOf(Looper.getMainLooper()).idle()
            }
        }

    @Test
    fun `maybeNetworkStall suppresses duplicate stall restarts within cooldown and allows after cooldown`(): Unit =
        runBlocking {
            val service = serviceController.create().get()
            preResolveEventLogger(service)

            val lastRxField = TunFlowManager::class.java.getDeclaredField("lastRxTrafficTime")
            lastRxField.isAccessible = true
            val prevLastRx = lastRxField.getLong(TunFlowManager)
            val channelField = BraveVPNService::class.java.getDeclaredField("vpnRestartChannel")
            channelField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val restartChannel = channelField.get(service) as Channel<BraveVPNService.RestartRequest>

            try {
                lastRxField.setLong(TunFlowManager, SystemClock.elapsedRealtime() - 35_000L)

                service.maybeNetworkStall()
                val first = restartChannel.tryReceive().getOrNull()
                assertNotNull(first)
                assertTrue(first!!.reason.startsWith("diags "))

                // Within DIAGS_RESTART_COOLDOWN_MS (10s): duplicate diags signal must be skipped.
                ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
                service.maybeNetworkStall()
                assertNull(restartChannel.tryReceive().getOrNull())

                // Once cooldown expires (>= 10s total), a subsequent stall signal restarts again.
                ShadowSystemClock.advanceBy(Duration.ofSeconds(6))
                service.maybeNetworkStall()
                val afterCooldown = restartChannel.tryReceive().getOrNull()
                assertNotNull(afterCooldown)
                assertTrue(afterCooldown!!.reason.startsWith("diags "))

                verify(exactly = 2) {
                    eventLogger.logMedium(
                        EventType.VPN_RESTART,
                        "diags stall detected",
                        EventSource.SERVICE,
                        false,
                        any()
                    )
                }
            } finally {
                lastRxField.setLong(TunFlowManager, prevLastRx)
                serviceController.destroy()
                Shadows.shadowOf(Looper.getMainLooper()).idle()
            }
        }

    @Test
    @Config(
        shadows = [
            ShadowBackend::class,
            LenientResourcesShadow::class,
            LifecycleShadowVpnBuilder::class,
            LifecycleShadowIntraInit::class,
            LifecycleShadowSettingsInit::class
        ],
        sdk = [28]
    )
    fun `onStartCommand drains requests queued during awaitDatabaseRefresh while preserving post-cutoff restarts`() {
        runStartupDrainScenario(enqueueDuringRefresh = true, enqueueDuringEstablish = false)
        tearDown()
        setup()
        runStartupDrainScenario(enqueueDuringRefresh = false, enqueueDuringEstablish = true)
    }

    private fun runStartupDrainScenario(
        enqueueDuringRefresh: Boolean,
        enqueueDuringEstablish: Boolean
    ) {
        val service = serviceController.create().get()
        preResolveEventLogger(service)

        every { persistentState.getVpnEnabled() } returns true
        every { persistentState.routeRethinkInRethink } returns true
        every { persistentState.vpnBuilderPolicy } returns VpnBuilderPolicy.AUTO.ordinal
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.FIREWALL
        every { appConfig.getDnsType() } returns AppConfig.DnsType.SYSTEM_DNS
        every { appConfig.getDefaultDns() } returns ""
        every { appConfig.getInternetProtocol() } returns InternetProtocol.IPv4

        val mockTunnel = mockk<Tunnel>(relaxed = true)
        every { mockTunnel.isConnected } returns true

        val channelField = BraveVPNService::class.java.getDeclaredField("vpnRestartChannel")
        channelField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val restartChannel = channelField.get(service) as Channel<BraveVPNService.RestartRequest>

        val observersField = BraveVPNService::class.java.getDeclaredField("observersRegistered")
        observersField.isAccessible = true
        val observersRegistered = observersField.get(service) as AtomicBoolean

        val establishEntered = CompletableDeferred<Unit>()
        LifecycleShadowVpnBuilder.onEstablishHook = {
            if (enqueueDuringEstablish) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(5))
                restartChannel.trySend(
                    BraveVPNService.RestartRequest("during_restart", SystemClock.elapsedRealtime())
                )
            }
            establishEntered.complete(Unit)
        }

        val refreshEntered = CompletableDeferred<Unit>()
        coEvery { rdb.refresh(any(), any()) } coAnswers {
            // Let initial ConnectionMonitor.onVpnStart work settle on serializer before cutoffMs.
            Thread.sleep(50)
            if (enqueueDuringRefresh) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(10))
                restartChannel.trySend(
                    BraveVPNService.RestartRequest(
                        "nwConnect_during_refresh",
                        SystemClock.elapsedRealtime()
                    )
                )
                ShadowSystemClock.advanceBy(Duration.ofMillis(50))
            }
            refreshEntered.complete(Unit)
            secondArg<suspend () -> Unit>().invoke()
        }

        mockkStatic(Intra::class, Settings::class)
        try {
            every { Intra.logLevel(any(), any(), any()) } just Runs
            every {
                Intra.connect(any(), any(), any(), any(), any(), any(), any())
            } returns mockTunnel
            every { Intra.loopback(any()) } just Runs
            every { Intra.lowMem(any()) } just Runs
            every { Intra.transparency(any(), any()) } just Runs
            every { Intra.undelegatedDomains(any()) } just Runs
            every { Intra.experimentalWireGuard(any()) } just Runs
            every { Intra.floodWireGuard(any()) } just Runs
            every { Intra.wireGuardSearchDomains(any()) } just Runs
            every { Settings.dupTunFd(any()) } returns false
            every { Settings.setTunMode(any(), any(), any()) } just Runs
            every { Settings.setDialerOpts(any(), any(), any(), any(), any()) } returns false
            every { Settings.setAutoMode(any()) } returns 0
            every { Settings.setAutoDialsParallel(any()) } returns false
            every { Settings.setPlusStrategy(any(), any()) } returns false

            service.onStartCommand(Intent(service, BraveVPNService::class.java), 0, 1)
            val shadowLooper = Shadows.shadowOf(Looper.getMainLooper())
            shadowLooper.idle()
            runBlocking { refreshEntered.await() }

            // Wait for establishVpn's main-thread hop and run only until observersRegistered flips
            // true (after drainPendingRestartRequests), before observeVpnRestartRequests executes.
            val deadline = System.currentTimeMillis() + 5_000L
            while (!observersRegistered.get() && System.currentTimeMillis() < deadline) {
                if (!establishEntered.isCompleted) {
                    shadowLooper.idle()
                }
                Thread.sleep(10)
            }
            assertTrue(
                "Timed out waiting for startup to register observers " +
                    "(establishEntered=${establishEntered.isCompleted}, " +
                    "hasTunnel=${service.hasTunnel()})",
                observersRegistered.get()
            )
            // Give the microsecond between compareAndSet(false, true) and drainPendingRestartRequests return.
            Thread.sleep(20)

            val pending = restartChannel.tryReceive().getOrNull()
            if (enqueueDuringRefresh) {
                assertNull(
                    "Requests queued during awaitDatabaseRefresh must be drained before startup completes",
                    pending
                )
            } else {
                assertNotNull(
                    "Requests queued during restartVpn (after awaitDatabaseRefresh cutoff) must be preserved",
                    pending
                )
                assertEquals("during_restart", pending!!.reason)
            }
        } finally {
            LifecycleShadowVpnBuilder.onEstablishHook = null
            unmockkStatic(Intra::class, Settings::class)
            serviceController.destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    @Config(
        shadows = [
            ShadowBackend::class,
            LenientResourcesShadow::class,
            ShadowGoSeq::class,
            ShadowDNSSummary::class
        ],
        sdk = [28]
    )
    fun `handleBootstrapDnsResponse skips monitoring and resets active alert when default DNS is None`() {
        val service = serviceController.create().get()
        preResolveEventLogger(service)
        try {
            every { persistentState.connectivityChecks } returns true
            every { persistentState.defaultDnsUrl } returns ""

            val monitorField = BraveVPNService::class.java.getDeclaredField("bootstrapDnsHealthMonitor")
            monitorField.isAccessible = true
            val monitor = monitorField.get(service) as BootstrapDnsHealthMonitor

            val alertField = BootstrapDnsHealthMonitor::class.java.getDeclaredField("alertShown")
            alertField.isAccessible = true
            alertField.setBoolean(monitor, true)
            assertTrue(monitor.isAlertActive())

            val summary = mockk<DNSSummary>(relaxed = true)
            every { summary.id } returns Backend.Default
            every { summary.status } returns Backend.SendFailed
            every { summary.cached } returns false

            val handlerMethod = BraveVPNService::class.java.getDeclaredMethod(
                "handleBootstrapDnsResponse",
                DNSSummary::class.java
            )
            handlerMethod.isAccessible = true
            handlerMethod.invoke(service, summary)

            assertFalse(monitor.isAlertActive())

            val nameMethod = BraveVPNService::class.java.getDeclaredMethod("resolveBootstrapDnsDisplayName")
            nameMethod.isAccessible = true
            assertEquals(Constants.DEFAULT_DNS_LIST[0].name, nameMethod.invoke(service))

            every { persistentState.defaultDnsUrl } returns "https://custom.example/dns-query"
            assertEquals("https://custom.example/dns-query", nameMethod.invoke(service))

            verify(exactly = 0) {
                eventLogger.logHigh(
                    EventType.DNS_FAIL,
                    "bootstrap dns unreachable",
                    any(),
                    any(),
                    any()
                )
            }
        } finally {
            serviceController.destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `updateNotificationBuilder renders 10m, 24h, and blocked lines and respects logsEnabled`() {
        val service = serviceController.create().get()
        try {
            val summary = NotificationTrafficSummary(
                rxP50 = 0L,
                txP50 = 0L,
                rxP99 = 0L,
                txP99 = 0L,
                rxBytes24h = 128L * 1024L * 1024L,
                txBytes24h = 14L * 1024L * 1024L,
                rxBytes10m = (2.4 * 1024.0 * 1024.0).toLong(),
                txBytes10m = 380L * 1024L
            )
            every { trafficStatsAggregator.notificationSummary() } returns summary
            every { logActivityAggregator.notificationSummary() } returns
                NotificationBlockedSummary(42L, 192L, 31L, 11L, 3L)
            every { persistentState.logsEnabled } returns true
            every { persistentState.showNotificationTrafficStats } returns true

            val updateMethod = BraveVPNService::class.java.getDeclaredMethod(
                "updateNotificationBuilder",
                Boolean::class.javaPrimitiveType
            )
            updateMethod.isAccessible = true

            val withBlocked = updateMethod.invoke(service, false) as android.app.Notification
            val collapsedWithBlocked =
                withBlocked.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
            val expandedWithBlocked =
                withBlocked.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString()
            assertNotNull(collapsedWithBlocked)
            assertNotNull(expandedWithBlocked)
            val collapsedText = collapsedWithBlocked!!
            val expandedLines = expandedWithBlocked!!.split('\n')
            assertEquals(3, expandedLines.size)
            assertTrue(collapsedText.indexOf('↑') in 0 until collapsedText.indexOf('↓'))

            every { persistentState.showNotificationTrafficStats } returns false
            val statsDisabled = updateMethod.invoke(service, false) as android.app.Notification
            assertNull(statsDisabled.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
            assertNull(statsDisabled.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT))
            every { persistentState.showNotificationTrafficStats } returns true

            every { persistentState.logsEnabled } returns false
            val withoutBlocked = updateMethod.invoke(service, false) as android.app.Notification
            val expandedWithoutBlocked =
                withoutBlocked.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString()
            assertNotNull(expandedWithoutBlocked)
            assertEquals(2, expandedWithoutBlocked!!.split('\n').size)

            every { trafficStatsAggregator.notificationSummary() } returns null
            every { persistentState.logsEnabled } returns true
            val blockedFallback = updateMethod.invoke(service, false) as android.app.Notification
            val expandedBlockedFallback =
                blockedFallback.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString()
            assertNotNull(expandedBlockedFallback)
            assertEquals(1, expandedBlockedFallback!!.split('\n').size)

            every { logActivityAggregator.notificationSummary() } returns
                NotificationBlockedSummary(0L, 0L, 0L, 0L, 0L)
            val emptyNotif = updateMethod.invoke(service, false) as android.app.Notification
            assertNull(emptyNotif.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
            assertNull(emptyNotif.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT))
        } finally {
            serviceController.destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `refreshResolvers, refreshRpnProxy, and refreshOrPauseOrResumeOrReAddProxies forward cause to GoVpnAdapter`() {
        val harness = createProxyTestHarness()
        stubSingleSsidWgConfig(id = 1, ssidEnabled = true)
        val refreshDone = CompletableDeferred<Unit>()
        val postRefreshPauseDone = CompletableDeferred<Unit>()
        coEvery { harness.adapter.refreshAndReAddProxies(any()) } coAnswers {
            refreshDone.complete(Unit)
        }
        coEvery { harness.adapter.refreshRpnProxy(any(), any()) } returns true
        coEvery {
            harness.adapter.pauseAndResumeProxies(any(), any(), any(), any(), any(), any())
        } coAnswers {
            if (refreshDone.isCompleted) {
                postRefreshPauseDone.complete(Unit)
            }
        }

        try {
            runBlocking {
                harness.service.refreshResolvers("ui:dnsSettings")
                assertTrue(harness.service.refreshRpnProxy(Backend.RpnWin, "ui:proxySettings"))
                harness.service.refreshOrPauseOrResumeOrReAddProxies("nwChange")
            }

            awaitCondition { refreshDone.isCompleted && postRefreshPauseDone.isCompleted }

            coVerify(exactly = 1) { harness.adapter.refreshResolvers("ui:dnsSettings") }
            coVerify(exactly = 1) { harness.adapter.refreshRpnProxy(Backend.RpnWin, "ui:proxySettings") }
            coVerify(exactly = 1) { harness.adapter.refreshAndReAddProxies("nwChange") }
        } finally {
            serviceController.destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `onNetworkEvent ignores non-internet carrier cellular events and avoids pausing wifi proxies`() {
        val harness = createProxyTestHarness()
        stubSingleSsidWgConfig(id = 1, ssidEnabled = true)

        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42"))
        val imsCell = networkWithHandle(909L)
        every { harness.cm.activeNetwork } returns wifi.network
        every { harness.cm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
        every { harness.cm.getNetworkCapabilities(imsCell) } returns capsFor(hasCellular = true, hasInternet = false)
        harness.service.underlyingNetworks = underlyingNetworks(v4 = listOf(wifi), useActive = true)

        val invocations = CopyOnWriteArrayList<PauseResumeInvocation>()
        coEvery {
            harness.adapter.pauseAndResumeProxies(any(), any(), any(), any(), any(), any())
        } coAnswers {
            invocations +=
                PauseResumeInvocation(
                    isMobileActive = thirdArg(),
                    isWifiActive = arg(3),
                    ssid = arg(4)
                )
        }

        harness.service.onNetworkEvent(wifi.network, NetworkLifecycleObserver.EventType.NETWORK_ADDED, "TestWifi")
        awaitCondition { invocations.size == 1 }

        harness.service.onNetworkEvent(imsCell, NetworkLifecycleObserver.EventType.NETWORK_ADDED, null)
        harness.service.onNetworkEvent(imsCell, NetworkLifecycleObserver.EventType.CAPABILITY_CHANGE, null)

        val handles = snapshotObservedHandles(harness)
        assertEquals(listOf(202L), handles)
        Thread.sleep(50)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("non-internet cellular event must not retrigger pause/resume", 1, invocations.size)

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `resolveProxyNetworkState preserves underlyingNetworks avoids stale ssid and handles offline recovery fallback`() {
        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42")).copy(ssid = "HomeWifi")
        val newWifi = netProp(203L, hasWifi = true, lp = linkPropsFor("192.168.2.42")).copy(ssid = null)
        val standbyCell = netProp(101L, hasWifi = false, lp = null)
        val singleUnderlying = underlyingNetworks(v4 = listOf(wifi), useActive = true, activeSsid = "HomeWifi")

        val vpnActiveState =
            BraveVPNService.resolveProxyNetworkState(
                networks = singleUnderlying,
                activeNetwork = networkWithHandle(999L),
                activeCapabilities = capsFor(hasWifi = true, hasVpn = true),
                observedNetworks = listOf(standbyCell),
                useMultipleNetworks = false,
                recentlyLostHandles = emptySet(),
                preferObserverFallback = true
            )
        assertFalse(vpnActiveState.isMobileActive)
        assertTrue(vpnActiveState.isWifiActive)
        assertEquals("HomeWifi", vpnActiveState.ssid)

        val untrackedFallbackSsid =
            BraveVPNService.resolveProxyNetworkState(
                networks = singleUnderlying,
                activeNetwork = wifi.network,
                activeCapabilities = wifi.capabilities,
                observedNetworks = emptyList(),
                useMultipleNetworks = false,
                recentlyLostHandles = emptySet(),
                preferObserverFallback = true
            )
        assertTrue(untrackedFallbackSsid.isWifiActive)
        assertEquals("HomeWifi", untrackedFallbackSsid.ssid)

        val newWifiNoStaleSsid =
            BraveVPNService.resolveProxyNetworkState(
                networks = singleUnderlying,
                activeNetwork = newWifi.network,
                activeCapabilities = newWifi.capabilities,
                observedNetworks = emptyList(),
                useMultipleNetworks = false,
                recentlyLostHandles = emptySet(),
                preferObserverFallback = true
            )
        assertTrue(newWifiNoStaleSsid.isWifiActive)
        assertEquals("", newWifiNoStaleSsid.ssid)

        val multiUnderlying = underlyingNetworks(
            v4 = listOf(wifi),
            v6 = listOf(wifi),
            useActive = false,
            activeSsid = "HomeWifi"
        )
        val multiWithStandbyEvent =
            BraveVPNService.resolveProxyNetworkState(
                networks = multiUnderlying,
                activeNetwork = null,
                activeCapabilities = null,
                observedNetworks = listOf(standbyCell, wifi),
                useMultipleNetworks = true,
                recentlyLostHandles = emptySet(),
                preferObserverFallback = true
            )
        assertFalse(multiWithStandbyEvent.isMobileActive)
        assertTrue(multiWithStandbyEvent.isWifiActive)
        assertEquals("HomeWifi", multiWithStandbyEvent.ssid)

        val emptyUnderlying = underlyingNetworks(v4 = emptyList(), v6 = emptyList(), useActive = true)
        val authoritativeOffline =
            BraveVPNService.resolveProxyNetworkState(
                networks = emptyUnderlying,
                activeNetwork = null,
                activeCapabilities = null,
                observedNetworks = listOf(wifi),
                useMultipleNetworks = false,
                recentlyLostHandles = emptySet(),
                preferObserverFallback = false
            )
        assertFalse(authoritativeOffline.hasActiveNetwork)

        val observerRecovery =
            BraveVPNService.resolveProxyNetworkState(
                networks = emptyUnderlying,
                activeNetwork = null,
                activeCapabilities = null,
                observedNetworks = listOf(wifi),
                useMultipleNetworks = false,
                recentlyLostHandles = emptySet(),
                preferObserverFallback = true
            )
        assertTrue(observerRecovery.hasActiveNetwork)
        assertTrue(observerRecovery.isWifiActive)
        assertEquals("HomeWifi", observerRecovery.ssid)

        val dyingActivePromotesCell =
            BraveVPNService.resolveProxyNetworkState(
                networks = singleUnderlying,
                activeNetwork = wifi.network,
                activeCapabilities = wifi.capabilities,
                observedNetworks = listOf(standbyCell),
                useMultipleNetworks = false,
                recentlyLostHandles = setOf(wifi.network.networkHandle),
                preferObserverFallback = true
            )
        assertTrue(dyingActivePromotesCell.isMobileActive)
        assertFalse(dyingActivePromotesCell.isWifiActive)
        assertEquals("", dyingActivePromotesCell.ssid)

        val multiStaleCellUnderlying = underlyingNetworks(
            v4 = listOf(standbyCell),
            v6 = listOf(standbyCell),
            useActive = false
        )
        val newlyAddedWifiWins =
            BraveVPNService.resolveProxyNetworkState(
                networks = multiStaleCellUnderlying,
                activeNetwork = null,
                activeCapabilities = null,
                observedNetworks = listOf(wifi, standbyCell),
                useMultipleNetworks = true,
                recentlyLostHandles = emptySet(),
                preferObserverFallback = true
            )
        assertFalse(newlyAddedWifiWins.isMobileActive)
        assertTrue(newlyAddedWifiWins.isWifiActive)
        assertEquals("HomeWifi", newlyAddedWifiWins.ssid)

        val untrackedActiveNullCaps =
            BraveVPNService.resolveProxyNetworkState(
                networks = singleUnderlying,
                activeNetwork = networkWithHandle(999L),
                activeCapabilities = null,
                observedNetworks = emptyList(),
                useMultipleNetworks = false,
                recentlyLostHandles = emptySet(),
                preferObserverFallback = true
            )
        assertTrue(untrackedActiveNullCaps.hasActiveNetwork)
        assertTrue(untrackedActiveNullCaps.isWifiActive)
        assertEquals("HomeWifi", untrackedActiveNullCaps.ssid)
    }

    @Test
    fun `onNetworkConnected with unchanged bound handles still reconciles proxy pause and resume`() {
        val harness = createProxyTestHarness()
        stubSingleSsidWgConfig(id = 1, ssidEnabled = true)

        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42")).copy(ssid = "TestWifi")
        val initial = underlyingNetworks(v4 = listOf(wifi), useActive = true, activeSsid = "TestWifi")
        val sameHandleUpdate = underlyingNetworks(v4 = listOf(wifi), useActive = true, activeSsid = "TestWifi")
        every { harness.cm.activeNetwork } returns wifi.network
        every { harness.cm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
        harness.service.underlyingNetworks = initial

        val reconciled = CompletableDeferred<PauseResumeInvocation>()
        coEvery {
            harness.adapter.pauseAndResumeProxies(any(), any(), any(), any(), any(), any())
        } coAnswers {
            reconciled.complete(
                PauseResumeInvocation(
                    isMobileActive = thirdArg(),
                    isWifiActive = arg(3),
                    ssid = arg(4)
                )
            )
        }

        runOnSerializer(harness) {
            harness.service.onNetworkConnected(sameHandleUpdate, forceRestart = false)
        }

        awaitCondition { reconciled.isCompleted }
        val call = runBlocking { reconciled.await() }
        assertEquals(PauseResumeInvocation(isMobileActive = false, isWifiActive = true, ssid = "TestWifi"), call)
        coVerify(exactly = 0) { harness.adapter.refreshAndReAddProxies(any()) }

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `resolveProxyNetworkState in !multiNet observer fallback promotes untracked wifi over stale cellular when active is VPN`() {
        val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))
        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42")).copy(ssid = "HomeWifi")
        val staleCellUnderlying = underlyingNetworks(v4 = listOf(cell), useActive = true)
        val vpnNet = networkWithHandle(999L)
        val vpnCaps = capsFor(hasWifi = true, hasCellular = true, hasVpn = true)

        val state =
            BraveVPNService.resolveProxyNetworkState(
                networks = staleCellUnderlying,
                activeNetwork = vpnNet,
                activeCapabilities = vpnCaps,
                observedNetworks = listOf(wifi, cell),
                useMultipleNetworks = false,
                recentlyLostHandles = emptySet(),
                preferObserverFallback = true
            )

        assertFalse(state.isMobileActive)
        assertTrue(state.isWifiActive)
        assertEquals("HomeWifi", state.ssid)
    }

    @Test
    fun `onNetworkConnected with stale bound handles preserves recentlyLostObservedHandles in reconcileProxyPauseResume`() {
        val harness = createProxyTestHarness()
        every { persistentState.useMultipleNetworks } returns true
        stubSingleSsidWgConfig(id = 1, ssidEnabled = true)

        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42")).copy(ssid = "TestWifi")
        val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))
        val vpnNet = networkWithHandle(999L)
        val vpnCaps = capsFor(hasWifi = true, hasCellular = true, hasVpn = true)

        every { harness.cm.activeNetwork } returns vpnNet
        every { harness.cm.getNetworkCapabilities(vpnNet) } returns vpnCaps
        every { harness.cm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
        every { harness.cm.getNetworkCapabilities(cell.network) } returns cell.capabilities

        val initial = underlyingNetworks(
            v4 = listOf(wifi, cell),
            v6 = listOf(wifi, cell),
            useActive = false,
            activeSsid = "TestWifi"
        )
        harness.service.underlyingNetworks = initial

        val invocations = CopyOnWriteArrayList<PauseResumeInvocation>()
        coEvery {
            harness.adapter.pauseAndResumeProxies(any(), any(), any(), any(), any(), any())
        } coAnswers {
            invocations +=
                PauseResumeInvocation(
                    isMobileActive = thirdArg(),
                    isWifiActive = arg(3),
                    ssid = arg(4)
                )
        }

        harness.service.onNetworkEvent(wifi.network, NetworkLifecycleObserver.EventType.NETWORK_LOST, null)
        harness.service.onNetworkEvent(cell.network, NetworkLifecycleObserver.EventType.NETWORK_ADDED, null)
        awaitCondition { invocations.size == 1 }
        assertEquals(PauseResumeInvocation(isMobileActive = true, isWifiActive = false, ssid = ""), invocations[0])

        val staleSameHandles = underlyingNetworks(
            v4 = listOf(wifi, cell),
            v6 = listOf(wifi, cell),
            useActive = false,
            activeSsid = "TestWifi"
        )
        runOnSerializer(harness) {
            harness.service.onNetworkConnected(staleSameHandles, forceRestart = false)
        }
        awaitCondition { invocations.size == 2 }
        assertEquals(
            "reconcileProxyPauseResume must not revert to recently-lost Wi-Fi on stale ConnectionMonitor snapshot",
            PauseResumeInvocation(isMobileActive = true, isWifiActive = false, ssid = ""),
            invocations[1]
        )

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    @Config(
        shadows = [
            ShadowBackend::class,
            LenientResourcesShadow::class,
            ShadowGoSeq::class,
            ShadowDNSOpts::class,
            ShadowMark::class
        ],
        sdk = [28]
    )
    fun `onQuery uses live observer state during Wi-Fi to Mobile handoff under useMultipleNetworks`() {
        val harness = createProxyTestHarness()
        every { persistentState.useMultipleNetworks } returns true
        stubSingleSsidWgConfig(id = 1, ssidEnabled = true)

        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42")).copy(ssid = "TestWifi")
        val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))
        val vpnNet = networkWithHandle(999L)
        val vpnCaps = capsFor(hasWifi = true, hasCellular = true, hasVpn = true)

        every { harness.cm.activeNetwork } returns vpnNet
        every { harness.cm.getNetworkCapabilities(vpnNet) } returns vpnCaps
        every { harness.cm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
        every { harness.cm.getNetworkCapabilities(cell.network) } returns cell.capabilities

        val invocations = CopyOnWriteArrayList<PauseResumeInvocation>()
        coEvery {
            harness.adapter.pauseAndResumeProxies(any(), any(), any(), any(), any(), any())
        } coAnswers {
            invocations +=
                PauseResumeInvocation(
                    isMobileActive = thirdArg(),
                    isWifiActive = arg(3),
                    ssid = arg(4)
                )
        }

        val capturedParams = CopyOnWriteArrayList<TunDnsManager.DnsParams>()
        mockkObject(TunDnsManager)
        try {
            coEvery { TunDnsManager.handleOnQuery(any()) } answers {
                capturedParams += firstArg<TunDnsManager.DnsParams>()
                DNSOpts()
            }

            // Stale ConnectionMonitor snapshot still has Wi-Fi ahead of Cellular
            harness.service.underlyingNetworks = underlyingNetworks(
                v4 = listOf(wifi, cell),
                v6 = listOf(wifi, cell),
                useActive = false,
                activeSsid = "TestWifi"
            )
            harness.service.onNetworkEvent(wifi.network, NetworkLifecycleObserver.EventType.NETWORK_LOST, null)
            harness.service.onNetworkEvent(cell.network, NetworkLifecycleObserver.EventType.NETWORK_ADDED, null)
            runOnSerializer(harness) {}
            awaitCondition { invocations.isNotEmpty() }

            harness.service.onQuery("10.111.222.1", "fid-stale", "10150", "example.com", 1L)
            assertEquals(1, capturedParams.size)
            val staleQueryParams = capturedParams[0]
            assertTrue("Expected mobile active during Wi-Fi->Mobile handoff with stale underlyingNetworks", staleQueryParams.isIfaceCellular)
            assertFalse("Expected Wi-Fi inactive after Wi-Fi loss", staleQueryParams.isWifiActive)
            assertTrue(staleQueryParams.hasActiveNetwork)

            // Transient empty ConnectionMonitor snapshot while Cellular reachability probes run
            harness.service.underlyingNetworks = underlyingNetworks(
                v4 = emptyList(),
                v6 = emptyList(),
                useActive = false
            )
            harness.service.onQuery("10.111.222.1", "fid-empty", "10150", "example.com", 1L)
            assertEquals(2, capturedParams.size)
            val emptyQueryParams = capturedParams[1]
            assertTrue("Expected mobile active during Wi-Fi->Mobile handoff with empty underlyingNetworks", emptyQueryParams.isIfaceCellular)
            assertFalse(emptyQueryParams.isWifiActive)
            assertTrue("Expected active network from observer when underlyingNetworks is transiently empty", emptyQueryParams.hasActiveNetwork)
        } finally {
            unmockkObject(TunDnsManager)
            serviceController.destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `buildFlowContext exposes updated observedNetworks and recentlyLostHandles snapshots immediately after onNetworkEvent`() {
        val harness = createProxyTestHarness()
        stubSingleSsidWgConfig(id = 1, ssidEnabled = true)

        val wifi = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.42")).copy(ssid = "TestWifi")
        val cell = netProp(101L, hasWifi = false, lp = linkPropsFor("10.0.0.5"))
        every { harness.cm.activeNetwork } returns cell.network
        every { harness.cm.getNetworkCapabilities(wifi.network) } returns wifi.capabilities
        every { harness.cm.getNetworkCapabilities(cell.network) } returns cell.capabilities

        val invocations = CopyOnWriteArrayList<PauseResumeInvocation>()
        coEvery {
            harness.adapter.pauseAndResumeProxies(any(), any(), any(), any(), any(), any())
        } coAnswers {
            invocations +=
                PauseResumeInvocation(
                    isMobileActive = thirdArg(),
                    isWifiActive = arg(3),
                    ssid = arg(4)
                )
        }

        harness.service.underlyingNetworks = underlyingNetworks(v4 = listOf(wifi, cell), useActive = false)
        harness.service.onNetworkEvent(wifi.network, NetworkLifecycleObserver.EventType.NETWORK_LOST, null)
        harness.service.onNetworkEvent(cell.network, NetworkLifecycleObserver.EventType.NETWORK_ADDED, null)
        runOnSerializer(harness) {}
        awaitCondition { invocations.isNotEmpty() }

        val buildCtx = BraveVPNService::class.java.getDeclaredMethod("buildFlowContext")
        buildCtx.isAccessible = true
        val flowCtx = buildCtx.invoke(harness.service) as TunFlowManager.FlowContext
        assertEquals(listOf(101L), flowCtx.observedNetworks.map { it.network.networkHandle })
        assertEquals(setOf(202L), flowCtx.recentlyLostHandles)

        runOnSerializer(harness) {
            harness.service.onNetworkDisconnected(underlyingNetworks(useActive = false), forceRestart = false)
        }
        val disconnectedCtx = buildCtx.invoke(harness.service) as TunFlowManager.FlowContext
        assertTrue(disconnectedCtx.recentlyLostHandles.isEmpty())

        serviceController.destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
}

@Implements(VpnService.Builder::class)
class LifecycleShadowVpnBuilder {
    @RealObject
    private lateinit var realBuilder: VpnService.Builder

    companion object {
        @Volatile
        var onEstablishHook: (() -> Unit)? = null
    }

    @Implementation
    fun addAddress(address: String, prefixLength: Int): VpnService.Builder = realBuilder

    @Implementation
    fun addRoute(address: String, prefixLength: Int): VpnService.Builder = realBuilder

    @Implementation
    fun addDnsServer(address: String): VpnService.Builder = realBuilder

    @Implementation
    fun addDisallowedApplication(packageName: String): VpnService.Builder = realBuilder

    @Implementation
    fun addAllowedApplication(packageName: String): VpnService.Builder = realBuilder

    @Implementation
    fun establish(): ParcelFileDescriptor? {
        onEstablishHook?.invoke()
        val pipe = ParcelFileDescriptor.createPipe()
        try {
            pipe[1].close()
        } catch (_: Exception) {
        }
        return pipe[0]
    }
}

@Implements(Intra::class)
class LifecycleShadowIntraInit {
    companion object {
        @Implementation
        @JvmStatic
        fun `__staticInitializer__`() {
        }
    }
}

@Implements(Settings::class)
class LifecycleShadowSettingsInit {
    companion object {
        @Implementation
        @JvmStatic
        fun `__staticInitializer__`() {
        }
    }
}
