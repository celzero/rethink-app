package com.celzero.bravedns.service

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.work.testing.WorkManagerTestInitHelper
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.net.go.RemoteServiceStartResult
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.shadows.LenientResourcesShadow
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.util.OrbotHelper
import com.celzero.firestack.backend.Backend
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.net.InetAddress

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

    @Before
    fun setup() {
        // The service enqueues a SubscriptionCheckWorker during startup;
        // WorkManager must be initialized (the manifest initializer is not
        // active under Robolectric) or WorkManager.getInstance() throws.
        WorkManagerTestInitHelper.initializeTestWorkManager(RuntimeEnvironment.getApplication())
        mockkObject(IpRulesManager)
        startKoin {
            modules(module {
                single { appConfig }
                single { orbotHelper }
                single { persistentState }
                single { rdb }
                single { netLogTracker }
                single { eventLogger }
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

    private fun capsFor(hasWifi: Boolean, hasEthernet: Boolean = false): NetworkCapabilities {
        return mockk {
            every { hasTransport(any()) } returns false
            every { hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns hasWifi
            every { hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) } returns hasEthernet
        }
    }

    private fun linkPropsFor(vararg addrs: InetAddress): LinkProperties {
        val linkAddrs = addrs.map { addr ->
            mockk<LinkAddress> {
                every { address } returns addr
            }
        }
        return mockk {
            every { linkAddresses } returns linkAddrs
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
    ): ConnectionMonitor.NetworkProperties {
        return ConnectionMonitor.NetworkProperties(
            network = networkWithHandle(handle),
            capabilities = capsFor(hasWifi = hasWifi, hasEthernet = hasEthernet),
            linkProperties = lp,
            networkType = when {
                hasWifi -> "WIFI"
                hasEthernet -> "ETHERNET"
                else -> "CELLULAR"
            },
            ssid = if (hasWifi) "TestWifi" else null
        )
    }

    private fun underlyingNetworks(
        v4: List<ConnectionMonitor.NetworkProperties> = emptyList(),
        v6: List<ConnectionMonitor.NetworkProperties> = emptyList(),
        useActive: Boolean = true,
        isActiveNetworkCellular: Boolean = false
    ): ConnectionMonitor.UnderlyingNetworks {
        return ConnectionMonitor.UnderlyingNetworks(
            ipv4Net = v4,
            ipv6Net = v6,
            vpnRoutes = null,
            useActive = useActive,
            minMtu = 1500,
            isActiveNetworkMetered = false,
            isActiveNetworkCellular = isActiveNetworkCellular,
            activeSsid = null,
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
            coVerify(exactly = 0) { adapter.startRemoteService(any(), any()) }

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

            // 3. Wi-Fi IP changes -> updates notification IP without stopping/restarting listener
            val wifi2 = netProp(202L, hasWifi = true, lp = linkPropsFor("192.168.1.99"))
            every { mockCm.activeNetwork } returns wifi2.network
            every { mockCm.getNetworkCapabilities(wifi2.network) } returns wifi2.capabilities
            service.underlyingNetworks = underlyingNetworks(v4 = listOf(wifi2), useActive = true)
            service.reconcileRemoteServiceWithNetwork()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals("192.168.1.99", service.getRemoteServiceLanIp())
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
            coEvery { adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, any()) } answers {
                activeStatuses[GoVpnAdapter.RemoteServiceType.SOCKS5] = GoVpnAdapter.SVC_OK
                socksInfo
            }
            coEvery { adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.HTTP, any()) } answers {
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
            coEvery { adapter.startRemoteService(any(), any(), any()) } answers {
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
        every { adapter.hasTunnel() } returns true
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
            coEvery { adapter.startRemoteService(any(), any(), any()) } answers {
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
}
