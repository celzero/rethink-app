package com.celzero.bravedns.service

import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import androidx.work.testing.WorkManagerTestInitHelper
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.shadows.LenientResourcesShadow
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.util.Constants.Companion.INIT_TIME_MS
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.OrbotHelper
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.FileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowBackend::class, LenientResourcesShadow::class], sdk = [28])
class BraveVPNServiceLifecycleAndProxyTest : KoinTest {

    private lateinit var serviceController: ServiceController<BraveVPNService>
    private lateinit var service: BraveVPNService
    private val appConfig = mockk<AppConfig>(relaxed = true)
    private val orbotHelper = mockk<OrbotHelper>(relaxed = true)
    private val persistentState = mockk<PersistentState>(relaxed = true)
    private val rdb = mockk<RefreshDatabase>(relaxed = true)
    private val netLogTracker = mockk<NetLogTracker>(relaxed = true)
    private val eventLogger = mockk<EventLogger>(relaxed = true)
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        WorkManagerTestInitHelper.initializeTestWorkManager(RuntimeEnvironment.getApplication())
        mockkObject(IpRulesManager)
        mockkObject(VpnController)
        mockkStatic(ContextCompat::class)
        every { ContextCompat.getColor(any(), any()) } returns 0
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
        serviceController = Robolectric.buildService(BraveVPNService::class.java)
        service = serviceController.create().get()
        preResolveEventLogger(service)
        setField(service, "serializer", testDispatcher)
    }

    @After
    fun tearDown() {
        try {
            val vpnScope = getField<CoroutineScope>(service, "vpnScope")
            runBlocking { vpnScope.coroutineContext[Job]?.cancelAndJoin() }
        } catch (_: Exception) {
        }
        unmockkStatic(ParcelFileDescriptor::class)
        unmockkStatic(ContextCompat::class)
        stopKoin()
        unmockkObject(IpRulesManager)
        unmockkObject(VpnController)
        Dispatchers.resetMain()
    }

    private fun preResolveEventLogger(svc: BraveVPNService) {
        try {
            val field = BraveVPNService::class.java.getDeclaredField("eventLogger\$delegate")
            field.isAccessible = true
            (field.get(svc) as Lazy<*>).value
        } catch (_: Exception) {
        }
    }

    private fun setField(target: Any, name: String, value: Any?) {
        val field = BraveVPNService::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> getField(target: Any, name: String): T {
        val field = BraveVPNService::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target) as T
    }

    private fun makeNetProp(network: Network = mockk(relaxed = true)): ConnectionMonitor.NetworkProperties {
        return ConnectionMonitor.NetworkProperties(
            network = network,
            capabilities = mockk<NetworkCapabilities>(relaxed = true),
            linkProperties = null,
            networkType = "wifi",
            ssid = null
        )
    }

    private fun makeUnderlyingNetworks(
        ipv4: List<ConnectionMonitor.NetworkProperties> = emptyList(),
        ipv6: List<ConnectionMonitor.NetworkProperties> = emptyList(),
        useActive: Boolean = false,
        dnsServers: Map<InetAddress, Network> = emptyMap(),
        linkAddressChanged: Boolean = false,
        nat64Changed: Boolean = false
    ): ConnectionMonitor.UnderlyingNetworks {
        return ConnectionMonitor.UnderlyingNetworks(
            ipv4Net = ipv4,
            ipv6Net = ipv6,
            vpnRoutes = null,
            useActive = useActive,
            minMtu = 1500,
            isActiveNetworkMetered = false,
            isActiveNetworkCellular = false,
            activeSsid = null,
            lastUpdated = 0L,
            dnsServers = dnsServers,
            linkAddressChanged = linkAddressChanged,
            nat64Changed = nat64Changed
        )
    }

    // -------------------------------------------------------------------------
    // 1. Accessibility listener registration / unregistration
    // -------------------------------------------------------------------------

    @Test
    fun `registerAccessibilityServiceState registers listener and resets heartbeat`() {
        val mockAm = mockk<AccessibilityManager>(relaxed = true)
        setField(service, "accessibilityManager", mockAm)
        service.accessibilityHearbeatTimestamp = 123456L

        service.registerAccessibilityServiceState()

        val listener = getField<AccessibilityManager.AccessibilityStateChangeListener?>(service, "accessibilityListener")
        assertNotNull(listener)
        assertEquals(INIT_TIME_MS, service.accessibilityHearbeatTimestamp)
        verify(exactly = 1) { mockAm.addAccessibilityStateChangeListener(listener!!) }
    }

    @Test
    fun `registerAccessibilityServiceState twice unregisters previous listener first`() {
        val mockAm = mockk<AccessibilityManager>(relaxed = true)
        setField(service, "accessibilityManager", mockAm)

        service.registerAccessibilityServiceState()
        val firstListener = getField<AccessibilityManager.AccessibilityStateChangeListener?>(service, "accessibilityListener")
        assertNotNull(firstListener)

        service.registerAccessibilityServiceState()
        val secondListener = getField<AccessibilityManager.AccessibilityStateChangeListener?>(service, "accessibilityListener")
        assertNotNull(secondListener)

        verify(exactly = 1) { mockAm.removeAccessibilityStateChangeListener(firstListener!!) }
        verify(exactly = 1) { mockAm.addAccessibilityStateChangeListener(firstListener!!) }
        verify(exactly = 1) { mockAm.addAccessibilityStateChangeListener(secondListener!!) }
    }

    @Test
    fun `unregisterAccessibilityServiceState removes listener and clears reference`() {
        val mockAm = mockk<AccessibilityManager>(relaxed = true)
        setField(service, "accessibilityManager", mockAm)

        service.registerAccessibilityServiceState()
        val listener = getField<AccessibilityManager.AccessibilityStateChangeListener?>(service, "accessibilityListener")
        assertNotNull(listener)

        service.unregisterAccessibilityServiceState()

        verify(exactly = 1) { mockAm.removeAccessibilityStateChangeListener(listener!!) }
        assertNull(getField<AccessibilityManager.AccessibilityStateChangeListener?>(service, "accessibilityListener"))
    }

    @Test
    fun `accessibility listener invokes handleAccessibilityFailure only when disabled`() {
        val spyService = spyk(service, recordPrivateCalls = true)
        every { spyService["handleAccessibilityFailure"]() } returns Unit
        val mockAm = mockk<AccessibilityManager>(relaxed = true)
        val listenerSlot = slot<AccessibilityManager.AccessibilityStateChangeListener>()
        every { mockAm.addAccessibilityStateChangeListener(capture(listenerSlot)) } returns true
        setField(spyService, "accessibilityManager", mockAm)

        spyService.registerAccessibilityServiceState()
        assertTrue(listenerSlot.isCaptured)

        // When enabled = true, handleAccessibilityFailure should not be triggered
        listenerSlot.captured.onAccessibilityStateChanged(true)
        verify(exactly = 0) { spyService["handleAccessibilityFailure"]() }

        // When enabled = false, handleAccessibilityFailure should be triggered once
        listenerSlot.captured.onAccessibilityStateChanged(false)
        verify(exactly = 1) { spyService["handleAccessibilityFailure"]() }
    }

    @Test
    fun `accessibility registration and unregistration are safe when manager uninitialized`() {
        val freshService = Robolectric.buildService(BraveVPNService::class.java).get()
        val mockListener = mockk<AccessibilityManager.AccessibilityStateChangeListener>(relaxed = true)
        setField(freshService, "accessibilityListener", mockListener)

        freshService.unregisterAccessibilityServiceState()
        assertNull(getField<AccessibilityManager.AccessibilityStateChangeListener?>(freshService, "accessibilityListener"))

        freshService.registerAccessibilityServiceState()
        assertNull(getField<AccessibilityManager.AccessibilityStateChangeListener?>(freshService, "accessibilityListener"))
    }

    // -------------------------------------------------------------------------
    // 2. onDestroy teardown & mismatch notification cancellation
    // -------------------------------------------------------------------------

    @Test
    fun `onDestroy completes onVpnStop and stopVpnAdapter and cancels mismatch notification`() {
        val mockCm = mockk<ConnectionMonitor>(relaxed = true)
        val mockAdapter = mockk<GoVpnAdapter>(relaxed = true)
        val mockNm = mockk<NotificationManager>(relaxed = true)
        setField(service, "connectionMonitor", mockCm)
        setField(service, "vpnAdapter", mockAdapter)
        setField(service, "notificationManager", mockNm)
        val mismatchShown = getField<AtomicBoolean>(service, "ipMismatchNotifShown")
        mismatchShown.set(true)

        service.onDestroy()

        coVerify(exactly = 1) { mockCm.onVpnStop() }
        coVerify(exactly = 1) { mockAdapter.closeTun() }
        assertNull(getField<GoVpnAdapter?>(service, "vpnAdapter"))
        verify(exactly = 1) { mockNm.cancel(BraveVPNService.IP_MISMATCH_NOTIFICATION_ID) }
        assertFalse(mismatchShown.get())
    }

    // -------------------------------------------------------------------------
    // 3. bindAny null-address & fd guards
    // -------------------------------------------------------------------------

    @Test
    fun `bindAny returns early on invalid negative fd without protecting or adopting`() = runBlocking {
        val spyService = spyk(service)
        mockkStatic(ParcelFileDescriptor::class)
        val nw = makeNetProp()

        spyService.bindAny("Base", "1.1.1.1:53", -1L, listOf(nw))

        verify(exactly = 0) { spyService.protect(any<Int>()) }
        verify(exactly = 0) { ParcelFileDescriptor.adoptFd(any()) }
    }

    @Test
    fun `bindAny handles empty addrPort and hostname without throwing NPE`() = runBlocking {
        val spyService = spyk(service)
        every { spyService.protect(any<Int>()) } returns true
        mockkStatic(ParcelFileDescriptor::class)
        val mockPfd = mockk<ParcelFileDescriptor>(relaxed = true)
        every { ParcelFileDescriptor.adoptFd(any()) } returns mockPfd
        val mockNet = mockk<Network>(relaxed = true)
        every { mockNet.bindSocket(any<FileDescriptor>()) } just runs
        val nw = makeNetProp(mockNet)
        setField(spyService, "underlyingNetworks", makeUnderlyingNetworks(ipv4 = listOf(nw), useActive = false))

        spyService.bindAny("Base", "", 10L, listOf(nw))
        spyService.bindAny("Base", "example.com:443", 11L, listOf(nw))

        verify(atLeast = 2) { mockPfd.detachFd() }
    }

    @Test
    fun `bindAny binds to dns server network and detaches fd`() = runBlocking {
        val spyService = spyk(service)
        every { spyService.protect(any<Int>()) } returns true
        mockkStatic(ParcelFileDescriptor::class)
        val mockPfd = mockk<ParcelFileDescriptor>(relaxed = true)
        every { ParcelFileDescriptor.adoptFd(42) } returns mockPfd
        val dnsNet = mockk<Network>(relaxed = true)
        every { dnsNet.bindSocket(any<FileDescriptor>()) } just runs
        val nw = makeNetProp(dnsNet)
        val dnsAddr = InetAddress.getByName("8.8.8.8")
        setField(
            spyService,
            "underlyingNetworks",
            makeUnderlyingNetworks(ipv4 = listOf(nw), useActive = true, dnsServers = mapOf(dnsAddr to dnsNet))
        )

        spyService.bindAny("Base", "8.8.8.8:53", 42L, listOf(nw))

        verify(exactly = 1) { ParcelFileDescriptor.adoptFd(42) }
        verify(exactly = 1) { dnsNet.bindSocket(any<FileDescriptor>()) }
        verify(exactly = 1) { mockPfd.detachFd() }
    }

    @Test
    fun `bindAny returns before adopting fd when net is null and useActive is true`() = runBlocking {
        val spyService = spyk(service)
        every { spyService.protect(any<Int>()) } returns true
        mockkStatic(ParcelFileDescriptor::class)
        val nw = makeNetProp()
        setField(spyService, "underlyingNetworks", makeUnderlyingNetworks(ipv4 = listOf(nw), useActive = true))

        spyService.bindAny("Base", "1.2.3.4:443", 55L, listOf(nw))

        verify(exactly = 1) { spyService.protect(55) }
        verify(exactly = 0) { ParcelFileDescriptor.adoptFd(any()) }
    }

    // -------------------------------------------------------------------------
    // 4. handleIPProtoChanges & isIpProtocolMismatch
    // -------------------------------------------------------------------------

    @Test
    fun `handleIPProtoChanges shows and clears mismatch notification immediately`() = runBlocking {
        val mockNm = mockk<NotificationManager>(relaxed = true)
        setField(service, "notificationManager", mockNm)
        val v6Net = makeNetProp()
        setField(service, "underlyingNetworks", makeUnderlyingNetworks(ipv6 = listOf(v6Net), useActive = false))

        // Switch to IPv4 on IPv6-only network -> mismatch shown
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv4.id
        service.handleIPProtoChanges()

        val mismatchShown = getField<AtomicBoolean>(service, "ipMismatchNotifShown")
        assertTrue(mismatchShown.get())

        // Switch to Auto (IPv46) -> mismatch cleared
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv46.id
        service.handleIPProtoChanges()

        assertFalse(mismatchShown.get())
        verify(atLeast = 1) { mockNm.cancel(BraveVPNService.IP_MISMATCH_NOTIFICATION_ID) }
    }

    @Test
    fun `handleIpProtocolMismatch with null networks cancels active notification`() {
        val mockNm = mockk<NotificationManager>(relaxed = true)
        setField(service, "notificationManager", mockNm)
        val mismatchShown = getField<AtomicBoolean>(service, "ipMismatchNotifShown")
        mismatchShown.set(true)

        service.handleIpProtocolMismatch(null)

        assertFalse(mismatchShown.get())
        verify(exactly = 1) { mockNm.cancel(BraveVPNService.IP_MISMATCH_NOTIFICATION_ID) }
    }

    @Test
    fun `isIpProtocolMismatch respects useActive so inactive secondary network does not mask mismatch`() {
        val activeV6Net = mockk<Network>(relaxed = true)
        every { activeV6Net.networkHandle } returns 100L
        val inactiveV4Net = mockk<Network>(relaxed = true)
        every { inactiveV4Net.networkHandle } returns 200L

        val mockCm = mockk<ConnectivityManager>(relaxed = true)
        every { mockCm.activeNetwork } returns activeV6Net
        setField(service, "cm", mockCm)
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv4.id

        // Active network is IPv6-only; inactive secondary network has IPv4.
        // With useActive = true, IPv4 is NOT available on the active network -> mismatch = true.
        val useActiveNets = makeUnderlyingNetworks(
            ipv4 = listOf(makeNetProp(inactiveV4Net)),
            ipv6 = listOf(makeNetProp(activeV6Net)),
            useActive = true
        )
        assertTrue(service.isIpProtocolMismatch(useActiveNets))

        // With useActive = false, all underlying networks count -> both v4 and v6 present -> false.
        val allNets = makeUnderlyingNetworks(
            ipv4 = listOf(makeNetProp(inactiveV4Net)),
            ipv6 = listOf(makeNetProp(activeV6Net)),
            useActive = false
        )
        assertFalse(service.isIpProtocolMismatch(allNets))
    }

    // -------------------------------------------------------------------------
    // 5. handleProxyChange
    // -------------------------------------------------------------------------

    @Test
    fun `handleProxyChange NONE removes orbot and http proxies and triggers restart`() = runBlocking {
        val mockAdapter = mockk<GoVpnAdapter>(relaxed = true)
        setField(service, "vpnAdapter", mockAdapter)
        every { appConfig.getTunProxyMode() } returns AppConfig.TunProxyMode.NONE
        every { appConfig.getProxyProvider() } returns AppConfig.ProxyProvider.NONE.name

        service.handleProxyChange()

        val restartTrigger = getField<MutableStateFlow<BraveVPNService.RestartRequest?>>(service, "vpnRestartTrigger")
        assertEquals("proxyNone: ${AppConfig.TunProxyMode.NONE}", restartTrigger.value?.reason)
        coVerify(exactly = 1) { mockAdapter.removeOrbotAndHttpProxies() }
        coVerify(exactly = 1) { mockAdapter.setCustomProxy(AppConfig.TunProxyMode.NONE) }
    }

    @Test
    fun `handleProxyChange ORBOT and CUSTOM set custom proxy without removing`() = runBlocking {
        val mockAdapter = mockk<GoVpnAdapter>(relaxed = true)
        setField(service, "vpnAdapter", mockAdapter)

        every { appConfig.getTunProxyMode() } returns AppConfig.TunProxyMode.ORBOT
        every { appConfig.getProxyProvider() } returns AppConfig.ProxyProvider.ORBOT.name
        every { appConfig.isOrbotProxyEnabled() } returns true
        service.handleProxyChange()
        coVerify(exactly = 1) { mockAdapter.setCustomProxy(AppConfig.TunProxyMode.ORBOT) }

        every { appConfig.getTunProxyMode() } returns AppConfig.TunProxyMode.HTTPS
        every { appConfig.getProxyProvider() } returns AppConfig.ProxyProvider.CUSTOM.name
        service.handleProxyChange()
        coVerify(exactly = 1) { mockAdapter.setCustomProxy(AppConfig.TunProxyMode.HTTPS) }

        coVerify(exactly = 0) { mockAdapter.removeOrbotAndHttpProxies() }
    }

    @Test
    fun `handleProxyChange WIREGUARD and TCP are no-ops`() = runBlocking {
        val mockAdapter = mockk<GoVpnAdapter>(relaxed = true)
        setField(service, "vpnAdapter", mockAdapter)
        val restartTrigger = getField<MutableStateFlow<BraveVPNService.RestartRequest?>>(service, "vpnRestartTrigger")
        val initialTrigger = restartTrigger.value?.reason

        every { appConfig.getTunProxyMode() } returns AppConfig.TunProxyMode.WIREGUARD
        every { appConfig.getProxyProvider() } returns AppConfig.ProxyProvider.WIREGUARD.name
        service.handleProxyChange()

        every { appConfig.getTunProxyMode() } returns AppConfig.TunProxyMode.TCP
        every { appConfig.getProxyProvider() } returns AppConfig.ProxyProvider.TCP.name
        service.handleProxyChange()

        assertEquals(initialTrigger, restartTrigger.value?.reason)
        coVerify(exactly = 0) { mockAdapter.removeOrbotAndHttpProxies() }
        coVerify(exactly = 0) { mockAdapter.setCustomProxy(any()) }
    }

    @Test
    fun `onStartCommand stop action does not leak koin in tearDown`() {
        val intent = Intent(service, BraveVPNService::class.java).apply {
            action = BraveVPNService.NOTIF_ACTION_MODE_STOP.toString()
        }
        service.onStartCommand(intent, 0, 1)
    }

    // 6. getAddresses custom LAN gateway fallback (Track 9 follow-up)

    private fun invokeGetAddresses(): String {
        val method = BraveVPNService::class.java.getDeclaredMethod("getAddresses")
        method.isAccessible = true
        return method.invoke(service) as String
    }

    @Test
    fun `getAddresses returns default LAN addresses when customLanIpMode is disabled`() {
        every { persistentState.customLanIpMode } returns false
        every { persistentState.customLanGatewayIpv4 } returns "192.168.50.1/24"
        every { persistentState.customLanGatewayIpv6 } returns "fd00::1/64"

        assertEquals("10.111.222.1/24,fd66:f83a:c650:0:0:0:0:1/120", invokeGetAddresses())
    }

    @Test
    fun `getAddresses uses valid custom gateways with explicit and default prefixes`() {
        every { persistentState.customLanIpMode } returns true

        every { persistentState.customLanGatewayIpv4 } returns "192.168.50.1/24"
        every { persistentState.customLanGatewayIpv6 } returns "FD00:0000::1/64"
        assertEquals("192.168.50.1/24,fd00:0:0:0:0:0:0:1/64", invokeGetAddresses())

        every { persistentState.customLanGatewayIpv4 } returns "192.168.50.1"
        every { persistentState.customLanGatewayIpv6 } returns "fd00::1"
        assertEquals("192.168.50.1/24,fd00:0:0:0:0:0:0:1/120", invokeGetAddresses())

        every { persistentState.customLanGatewayIpv4 } returns "192.168.50.1/abc"
        every { persistentState.customLanGatewayIpv6 } returns "fd00::1/xyz"
        assertEquals("192.168.50.1/24,fd00:0:0:0:0:0:0:1/120", invokeGetAddresses())
    }

    @Test
    fun `getAddresses falls back to defaults when custom gateways are empty malformed out-of-range or cross-family`() {
        every { persistentState.customLanIpMode } returns true
        val expectedDefault = "10.111.222.1/24,fd66:f83a:c650:0:0:0:0:1/120"

        every { persistentState.customLanGatewayIpv4 } returns ""
        every { persistentState.customLanGatewayIpv6 } returns ""
        assertEquals(expectedDefault, invokeGetAddresses())

        every { persistentState.customLanGatewayIpv4 } returns "/24"
        every { persistentState.customLanGatewayIpv6 } returns "/64"
        assertEquals(expectedDefault, invokeGetAddresses())

        every { persistentState.customLanGatewayIpv4 } returns "not-an-ip/24"
        every { persistentState.customLanGatewayIpv6 } returns "also-invalid/64"
        assertEquals(expectedDefault, invokeGetAddresses())

        every { persistentState.customLanGatewayIpv4 } returns "192.168.50.1/33"
        every { persistentState.customLanGatewayIpv6 } returns "fd00::1/129"
        assertEquals(expectedDefault, invokeGetAddresses())

        every { persistentState.customLanGatewayIpv4 } returns "192.168.50.1/-1"
        every { persistentState.customLanGatewayIpv6 } returns "fd00::1/-5"
        assertEquals(expectedDefault, invokeGetAddresses())

        every { persistentState.customLanGatewayIpv4 } returns "fd00::1/64"
        every { persistentState.customLanGatewayIpv6 } returns "192.168.50.1/24"
        assertEquals(expectedDefault, invokeGetAddresses())
    }

    @Test
    fun `getAddresses falls back independently per address family`() {
        every { persistentState.customLanIpMode } returns true

        every { persistentState.customLanGatewayIpv4 } returns "192.168.50.1/24"
        every { persistentState.customLanGatewayIpv6 } returns "not-ipv6/64"
        assertEquals("192.168.50.1/24,fd66:f83a:c650:0:0:0:0:1/120", invokeGetAddresses())

        every { persistentState.customLanGatewayIpv4 } returns "999.999.999.999/24"
        every { persistentState.customLanGatewayIpv6 } returns "fd00::1/64"
        assertEquals("10.111.222.1/24,fd00:0:0:0:0:0:0:1/64", invokeGetAddresses())
    }

    // -------------------------------------------------------------------------
    // 7. onNetworkConnected same-handle linkAddressChanged / nat64Changed
    // -------------------------------------------------------------------------

    @Test
    fun `onNetworkConnected refreshes proxies without restart on same-handle linkAddressChanged or nat64Changed`() = runBlocking {
        val spyService = spyk(service, recordPrivateCalls = true)
        val mockAdapter = mockk<GoVpnAdapter>(relaxed = true)
        every { mockAdapter.tunMtu() } returns 1500
        setField(spyService, "vpnAdapter", mockAdapter)
        setField(spyService, "builderRoutes", Pair(true, true))
        every { appConfig.getInternetProtocol() } returns InternetProtocol.IPv46
        every { persistentState.useMaxMtu } returns true
        every { spyService.setUnderlyingNetworks(any()) } returns true
        coEvery { spyService["setNetworkAndDefaultDnsIfNeeded"](any<Boolean>()) } returns Unit
        coEvery { spyService["refreshOrPauseOrResumeOrReAddProxies"]() } returns Unit

        val mockNet = mockk<Network>(relaxed = true)
        every { mockNet.networkHandle } returns 777L
        val mockCm = mockk<ConnectivityManager>(relaxed = true)
        every { mockCm.activeNetwork } returns mockNet
        setField(spyService, "cm", mockCm)

        val netProp = makeNetProp(mockNet)
        val base = makeUnderlyingNetworks(ipv4 = listOf(netProp), ipv6 = listOf(netProp), useActive = true)
        setField(spyService, "underlyingNetworks", base)
        val restartTrigger = getField<MutableStateFlow<BraveVPNService.RestartRequest?>>(spyService, "vpnRestartTrigger")

        // Unchanged flags -> no proxy refresh, no restart
        spyService.onNetworkConnected(makeUnderlyingNetworks(ipv4 = listOf(netProp), ipv6 = listOf(netProp), useActive = true))
        coVerify(exactly = 0) { spyService["refreshOrPauseOrResumeOrReAddProxies"]() }
        coVerify(exactly = 1) { spyService["setNetworkAndDefaultDnsIfNeeded"](false) }
        assertNull(restartTrigger.value)

        // linkAddressChanged = true -> refreshes proxies and updates DNS without restart
        spyService.onNetworkConnected(makeUnderlyingNetworks(ipv4 = listOf(netProp), ipv6 = listOf(netProp), useActive = true, linkAddressChanged = true))
        coVerify(exactly = 1) { spyService["refreshOrPauseOrResumeOrReAddProxies"]() }
        coVerify(exactly = 1) { spyService["setNetworkAndDefaultDnsIfNeeded"](true) }
        assertNull(restartTrigger.value)

        // nat64Changed = true -> refreshes proxies and updates DNS without restart
        spyService.onNetworkConnected(makeUnderlyingNetworks(ipv4 = listOf(netProp), ipv6 = listOf(netProp), useActive = true, nat64Changed = true))
        coVerify(exactly = 2) { spyService["refreshOrPauseOrResumeOrReAddProxies"]() }
        coVerify(exactly = 2) { spyService["setNetworkAndDefaultDnsIfNeeded"](true) }
        assertNull(restartTrigger.value)
    }
}
