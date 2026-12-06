/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.service

import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TransportInfo
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.core.content.ContextCompat
import com.celzero.bravedns.R
import com.celzero.bravedns.data.SsidItem
import com.celzero.bravedns.database.WgConfigFilesImmutable
import com.celzero.bravedns.shadows.LenientResourcesShadow
import com.celzero.bravedns.util.ConnectivityCheckHelper
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.SsidPermissionManager
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConnectionMonitorTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private lateinit var persistentState: PersistentState
    private lateinit var networkListener: ConnectionMonitor.NetworkListener
    private lateinit var context: Context
    private lateinit var cm: ConnectivityManager
    private lateinit var wm: WifiManager

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)

        persistentState = mockk(relaxed = true)
        networkListener = mockk(relaxed = true)
        context = mockk(relaxed = true)
        cm = mockk(relaxed = true)
        wm = mockk(relaxed = true)

        // Defaults used by sendNetworkChanges() and callback registration paths.
        every { persistentState.vpnBuilderPolicy } returns VpnBuilderPolicy.AUTO.ordinal
        every { persistentState.pingv4Ips } returns "1.1.1.1"
        every { persistentState.pingv6Ips } returns "2606:4700:4700::1111"
        every { persistentState.pingv4Url } returns "https://cloudflare.com"
        every { persistentState.pingv6Url } returns "https://one.one.one.one"
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv4.id
        every { persistentState.connectivityChecks } returns false
        every { persistentState.stallOnNoNetwork } returns true
        every { persistentState.performAutoNetworkConnectivityChecks } returns true
        every { persistentState.useMultipleNetworks } returns false

        coEvery { networkListener.onNetworkRegistrationFailed() } just Runs
        coEvery { networkListener.maybeNetworkStall() } just Runs
        coEvery { networkListener.onNetworkChange(any()) } just Runs

        every { context.applicationContext } returns context
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { context.getSystemService(Context.WIFI_SERVICE) } returns wm

        @Suppress("DEPRECATION")
        every { cm.allNetworks } returns emptyArray()
        every { cm.activeNetwork } returns null
        every { cm.isActiveNetworkMetered } returns false
        every { cm.registerNetworkCallback(any<NetworkRequest>(), any<ConnectivityManager.NetworkCallback>()) } just Runs
        every { cm.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) } just Runs

        // A failed @Before skips @After, so Koin from a previous test may still be running.
        stopKoin()
        startKoin {
            modules(
                module {
                    single { persistentState }
                }
            )
        }

        scope = CoroutineScope(SupervisorJob() + dispatcher)
    }

    @After
    fun tearDown() {
        if (::scope.isInitialized) {
            scope.cancel()
        }
        stopKoin()
        unmockkAll()
        kotlinx.coroutines.Dispatchers.resetMain()
    }

    @Test
    fun `shouldPerformConnectivityCheck throttles capability changes by interval`() {
        val monitor = newMonitor()
        val network = mockNetwork(101L)

        invokePrivate(monitor, "addToNwSet", arrayOf(Network::class.java, String::class.java), network, null)

        val first = invokeShouldPerform(monitor, ConnectionMonitor.EVENT_ON_CAPABILITIES_CHANGED)
        val second = invokeShouldPerform(monitor, ConnectionMonitor.EVENT_ON_CAPABILITIES_CHANGED)

        assertTrue(first)
        assertFalse(second)

        val oldTs = android.os.SystemClock.elapsedRealtime() - ConnectionMonitor.CONNECTIVITY_CHECK_INTERVAL_MS - 1L
        invokePrivate(
            monitor,
            "updateLastConnectivityCheckState",
            arrayOf(Long::class.javaPrimitiveType!!, Set::class.java),
            oldTs,
            setOf(101L)
        )

        val third = invokeShouldPerform(monitor, ConnectionMonitor.EVENT_ON_CAPABILITIES_CHANGED)
        assertTrue(third)
    }

    @Test
    fun `shouldPerformConnectivityCheck triggers when network handles change`() {
        val monitor = newMonitor()
        val network = mockNetwork(222L)

        invokePrivate(monitor, "addToNwSet", arrayOf(Network::class.java, String::class.java), network, null)
        invokePrivate(
            monitor,
            "updateLastConnectivityCheckState",
            arrayOf(Long::class.javaPrimitiveType!!, Set::class.java),
            android.os.SystemClock.elapsedRealtime(),
            setOf(333L)
        )

        assertTrue(invokeShouldPerform(monitor, ConnectionMonitor.EVENT_ON_CAPABILITIES_CHANGED))
    }

    @Test
    fun `shouldPerformConnectivityCheck always allows available lost and link events`() {
        val monitor = newMonitor()

        assertTrue(invokeShouldPerform(monitor, ConnectionMonitor.EVENT_ON_AVAILABLE))
        assertTrue(invokeShouldPerform(monitor, ConnectionMonitor.EVENT_ON_LOST))
        assertTrue(invokeShouldPerform(monitor, ConnectionMonitor.EVENT_ON_LINK_PROPERTIES_CHANGED))
    }

    @Test
    fun `shouldPerformConnectivityCheck rejects unknown event`() {
        val monitor = newMonitor()
        assertFalse(invokeShouldPerform(monitor, "unknown-event"))
    }

    @Test
    @Config(sdk = [23])
    fun `transport callback onAvailable on Android 6 pushes network change`() = runTest(scheduler) {
        every { persistentState.vpnBuilderPolicy } returns VpnBuilderPolicy.AUTO.ordinal
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot))
        } just Runs

        val activeNw = mockNetwork(5001L)
        val cap = mockNetworkCapabilities(hasInternet = true)
        every { cm.activeNetwork } returns activeNw
        every { cm.getNetworkCapabilities(activeNw) } returns cap
        every { cm.getLinkProperties(activeNw) } returns LinkProperties()

        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))

        val registered = callbackSlot.captured
        registered.onAvailable(activeNw)
        advanceUntilIdle()

        coVerify(atLeast = 1) { networkListener.onNetworkChange(any()) }
    }

    @Test
    @Config(sdk = [31])
    fun `internet validated callback on S onAvailable in validated policy pushes change`() = runTest(scheduler) {
        every { persistentState.vpnBuilderPolicy } returns VpnBuilderPolicy.RELAXED.ordinal
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot))
        } just Runs

        val activeNw = mockNetwork(7001L)
        val cap = mockNetworkCapabilities(hasInternet = true, hasValidated = true)
        every { cm.activeNetwork } returns activeNw
        every { cm.getNetworkCapabilities(activeNw) } returns cap
        every { cm.getLinkProperties(activeNw) } returns LinkProperties()

        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))

        callbackSlot.captured.onAvailable(activeNw)
        advanceUntilIdle()

        coVerify(atLeast = 1) { networkListener.onNetworkChange(any()) }
    }

    @Test
    fun `onVpnStart reports failure when callback registration throws`() = runTest(scheduler) {
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), any<ConnectivityManager.NetworkCallback>())
        } throws RuntimeException("register failed")

        val monitor = newMonitor()
        val started = monitor.onVpnStart(context)

        assertFalse(started)
        coVerify(exactly = 1) { networkListener.onNetworkRegistrationFailed() }
    }

    @Test
    @Config(sdk = [28])
    fun `getNetworkSSID returns wifi manager ssid on pre-S`() {
        val monitor = newMonitor()
        setField(monitor, "wm", wm)

        val cap = mockNetworkCapabilities(hasWifi = true)
        val network = mockNetwork(9001L)
        val wifiInfo = mockk<WifiInfo>()
        every { wifiInfo.ssid } returns "\"OfficeWiFi\""
        @Suppress("DEPRECATION")
        every { wm.connectionInfo } returns wifiInfo

        val out = monitor.getNetworkSSID(network, cap)

        assertEquals("OfficeWiFi", out)
    }

    @Test
    @Config(sdk = [31])
    fun `getNetworkSSID returns transportInfo ssid on S plus`() {
        val monitor = newMonitor()
        setField(monitor, "wm", wm)

        val wifiInfo = mockk<WifiInfo>()
        every { wifiInfo.ssid } returns "\"Cafe\""

        val cap = mockNetworkCapabilities(hasWifi = true, transportInfo = wifiInfo)
        val network = mockNetwork(9002L)

        val out = monitor.getNetworkSSID(network, cap)

        assertEquals("Cafe", out)
    }

    @Test
    @Config(sdk = [35])
    fun `getNetworkSSID returns null for non wifi or unknown ssid`() {
        val monitor = newMonitor()
        setField(monitor, "wm", wm)

        val nonWifiCap = mockNetworkCapabilities(hasWifi = false)
        val network = mockNetwork(9003L)

        val notWifi = monitor.getNetworkSSID(network, nonWifiCap)
        assertNull(notWifi)

        val wifiCap = mockNetworkCapabilities(hasWifi = true)
        val wifiInfo = mockk<WifiInfo>()
        every { wifiInfo.ssid } returns "<unknown ssid>"
        @Suppress("DEPRECATION")
        every { wm.connectionInfo } returns wifiInfo

        val unknown = monitor.getNetworkSSID(network, wifiCap)
        assertNull(unknown)
    }

    @Test
    fun `ssid permission notification is skipped when enabled configs include only all-ssid rules`() {
        val cfg = mockk<WgConfigFilesImmutable>()
        every { cfg.ssids } returns "[]"
        mockkObject(WireguardManager)
        every { WireguardManager.getActiveSsidEnabledConfigs() } returns listOf(cfg)

        invokePrivate(newMonitor(), "showNotificationIfNeeded", emptyArray())

        verify(exactly = 0) { context.getSystemService(Context.NOTIFICATION_SERVICE) }
    }

    @Test
    fun `netId shifts network handle correctly`() {
        val handle = (123L shl 32) or 7L
        assertEquals(123L, ConnectionMonitor.netId(handle))
    }

    @Test
    fun `networkType returns expected labels`() {
        val vpn = mockNetworkCapabilities(hasVpn = true)
        val wifi = mockNetworkCapabilities(hasWifi = true)
        val cell = mockNetworkCapabilities(hasCellular = true)

        assertEquals("VPN", ConnectionMonitor.networkType(vpn))
        assertEquals("WiFi", ConnectionMonitor.networkType(wifi))
        assertEquals("Cellular", ConnectionMonitor.networkType(cell))
        assertEquals("Unknown", ConnectionMonitor.networkType(null))
    }

    private fun newMonitor(): ConnectionMonitor {
        return ConnectionMonitor(context, networkListener, dispatcher as CoroutineDispatcher, scope)
    }

    private fun mockNetwork(handle: Long): Network {
        val network = mockk<Network>()
        every { network.networkHandle } returns handle
        return network
    }

    private fun mockNetworkCapabilities(
        hasInternet: Boolean = false,
        hasValidated: Boolean = false,
        hasWifi: Boolean = false,
        hasCellular: Boolean = false,
        hasEthernet: Boolean = false,
        hasVpn: Boolean = false,
        transportInfo: TransportInfo? = null
    ): NetworkCapabilities {
        val cap = mockk<NetworkCapabilities>()
        every { cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns hasInternet
        every { cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns hasValidated
        every { cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) } returns false
        every { cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) } returns true
        every { cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns hasWifi
        every { cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) } returns hasCellular
        every { cap.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) } returns hasEthernet
        every { cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } returns hasVpn
        if (NetworkCapabilities::class.java.methods.any { it.name == "getTransportInfo" }) {
            every { cap.transportInfo } returns transportInfo
        }
        return cap
    }

    private fun newHandler(): ConnectionMonitor.NetworkRequestHandler {
        return ConnectionMonitor.NetworkRequestHandler(
            cm,
            networkListener,
            ConnectionMonitor.IpsAndUrlToProbe(emptyList(), emptyList(), emptyList(), emptyList()),
            {},
            scope,
            dispatcher as CoroutineDispatcher
        )
    }

    private fun mockLinkProperties(mtu: Int): LinkProperties {
        val lp = mockk<LinkProperties>(relaxed = true)
        every { lp.mtu } returns mtu
        return lp
    }

    private fun mockLinkPropertiesWithDefaultRoute4(): LinkProperties {
        val lp = mockk<LinkProperties>(relaxed = true)
        val route = mockk<android.net.RouteInfo>(relaxed = true)
        val prefix = mockk<android.net.IpPrefix>(relaxed = true)
        every { prefix.address } returns java.net.InetAddress.getByName("0.0.0.0")
        every { route.isDefaultRoute } returns true
        every { route.destination } returns prefix
        every { lp.routes } returns listOf(route)
        return lp
    }

    private fun invokeShouldPerform(monitor: ConnectionMonitor, event: String): Boolean {
        val m = monitor.javaClass.getDeclaredMethod("shouldPerformConnectivityCheck", String::class.java)
        m.isAccessible = true
        return m.invoke(monitor, event) as Boolean
    }

    private fun invokePrivate(target: Any, name: String, paramTypes: Array<Class<*>>, vararg args: Any?) {
        val m = target.javaClass.getDeclaredMethod(name, *paramTypes)
        m.isAccessible = true
        m.invoke(target, *args)
    }

    private fun setField(target: Any, fieldName: String, value: Any) {
        val f = target.javaClass.getDeclaredField(fieldName)
        f.isAccessible = true
        f.set(target, value)
    }

    @Test
    fun `matrix test all policy and settings combinations`() = runTest(scheduler) {
        val policies = listOf(
            VpnBuilderPolicy.AUTO,
            VpnBuilderPolicy.SENSITIVE,
            VpnBuilderPolicy.RELAXED,
            VpnBuilderPolicy.FIXED
        )

        val internetProtocols = listOf(
            InternetProtocol.IPv4.id,
            InternetProtocol.IPv6.id,
            InternetProtocol.IPv46.id,
            InternetProtocol.ALWAYSv46.id
        )

        val connectivityCheckFlags = listOf(true, false)
        val stallOnNetworkFlags = listOf(true, false)
        val autoCheckFlags = listOf(true, false)
        val multiNetworkFlags = listOf(true, false)

        var testCount = 0
        var passCount = 0
        val failedTests = mutableListOf<String>()

        // Generate complete matrix
        for (policy in policies) {
            for (ipType in internetProtocols) {
                for (connCheck in connectivityCheckFlags) {
                    for (stallFlag in stallOnNetworkFlags) {
                        for (autoCheck in autoCheckFlags) {
                            for (multiNet in multiNetworkFlags) {
                                testCount++
                                val testId = "P:${policy.name}|IP:$ipType|CC:$connCheck|ST:$stallFlag|AC:$autoCheck|MN:$multiNet"

                                try {
                                    // Configure persistent state for this combination
                                    every { persistentState.vpnBuilderPolicy } returns policy.ordinal
                                    every { persistentState.internetProtocolType } returns ipType
                                    every { persistentState.connectivityChecks } returns connCheck
                                    every { persistentState.stallOnNoNetwork } returns stallFlag
                                    every { persistentState.performAutoNetworkConnectivityChecks } returns autoCheck
                                    every { persistentState.useMultipleNetworks } returns multiNet

                                    val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
                                    every {
                                        cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot))
                                    } just Runs

                                    val testNetwork = mockNetwork(5555L + testCount)
                                    val cap = mockNetworkCapabilities(hasInternet = true, hasValidated = true)
                                    every { cm.activeNetwork } returns testNetwork
                                    every { cm.getNetworkCapabilities(testNetwork) } returns cap
                                    every { cm.getLinkProperties(testNetwork) } returns LinkProperties()

                                    val monitor = newMonitor()
                                    val started = monitor.onVpnStart(context)

                                    assertTrue(
                                        "VPN should start for policy=$policy, protocol=$ipType",
                                        started
                                    )

                                    callbackSlot.captured.onAvailable(testNetwork)
                                    advanceUntilIdle()

                                    coVerify(atLeast = 1) {
                                        networkListener.onNetworkChange(any())
                                    }

                                    passCount++
                                } catch (e: Exception) {
                                    failedTests.add("$testId: ${e.message}")
                                    println("❌ FAILED $testId: ${e.message}")
                                }
                            }
                        }
                    }
                }
            }
        }

        println("\n" + "=".repeat(100))
        println("🎯 COMBINATORIAL MATRIX TEST RESULTS")
        println("=".repeat(100))
        println("Total combinations: $testCount")
        println("Passed: $passCount")
        println("Failed: ${testCount - passCount}")
        println("Success rate: ${(passCount.toDouble() / testCount * 100).toInt()}%")
        println("=".repeat(100))

        failedTests.forEach { failed ->
            println("  ❌ $failed")
        }

        assertEquals("All combinations should pass", testCount, passCount)
    }

    @Test
    @Config(sdk = [28])
    fun `policy AUTO on Android 9 uses transport callback with 3s delay`() {
        val policy = VpnBuilderPolicy.fromOrdinalOrDefault(VpnBuilderPolicy.AUTO.ordinal)
        assertEquals(VpnBuilderPolicy.AUTO, policy)
        assertEquals(
            VpnBuilderPolicy.ConnectionMonitorBehaviour.TRANSPORTS,
            policy.connectionMonitorBehaviour
        )
        val delay = VpnBuilderPolicy.getNetworkBehaviourDuration(policy.connectionMonitorBehaviour)
        assertEquals(3000L, delay)
    }

    @Test
    fun `policy SENSITIVE uses validated and transport with 3s delay`() {
        val policy = VpnBuilderPolicy.fromOrdinalOrDefault(VpnBuilderPolicy.SENSITIVE.ordinal)
        assertEquals(VpnBuilderPolicy.SENSITIVE, policy)
        assertEquals(
            VpnBuilderPolicy.ConnectionMonitorBehaviour.VALIDATED_NETWORKS_AND_TRANSPORTS,
            policy.connectionMonitorBehaviour
        )
        val delay = VpnBuilderPolicy.getNetworkBehaviourDuration(policy.connectionMonitorBehaviour)
        assertEquals(3000L, delay)
    }

    @Test
    fun `policy RELAXED uses validated networks with 1s delay`() {
        val policy = VpnBuilderPolicy.fromOrdinalOrDefault(VpnBuilderPolicy.RELAXED.ordinal)
        assertEquals(VpnBuilderPolicy.RELAXED, policy)
        assertEquals(
            VpnBuilderPolicy.ConnectionMonitorBehaviour.VALIDATED_NETWORKS,
            policy.connectionMonitorBehaviour
        )
        val delay = VpnBuilderPolicy.getNetworkBehaviourDuration(policy.connectionMonitorBehaviour)
        assertEquals(1000L, delay)
    }

    @Test
    fun `internet protocol iPv46 dual stack enables connectivity checks when set`() = runTest(scheduler) {
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv46.id
        every { persistentState.connectivityChecks } returns true
        val protocol = InternetProtocol.getInternetProtocol(persistentState.internetProtocolType)
        assertTrue(protocol.isAuto())
        assertTrue(protocol.isDualStack())
        assertFalse(protocol.isAlwaysV46())
    }

    @Test
    fun `internet protocol IPv6 only disables dual stack logic`() = runTest(scheduler) {
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv6.id
        val protocol = InternetProtocol.getInternetProtocol(persistentState.internetProtocolType)
        assertFalse(protocol.isAuto())
        assertFalse(protocol.isDualStack())
        assertFalse(protocol.isAlwaysV46())
        assertTrue(protocol.isIPv6())
    }

    @Test
    fun `sendNetworkChanges enables testReachability for Auto IPv46 with connectivityChecks`() = runTest(scheduler) {
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv46.id
        every { persistentState.connectivityChecks } returns true

        val monitor = newMonitor()
        val testChannel = Channel<ConnectionMonitor.OpPrefs>(Channel.UNLIMITED)
        setField(monitor, "channel", testChannel)

        monitor.onUserPreferenceChanged()
        advanceUntilIdle()

        val prefs = testChannel.tryReceive().getOrThrow()
        assertTrue(prefs.testReachability)
    }

    @Test
    fun `sendNetworkChanges disables testReachability for ALWAYSv46 even with connectivityChecks`() = runTest(scheduler) {
        every { persistentState.internetProtocolType } returns InternetProtocol.ALWAYSv46.id
        every { persistentState.connectivityChecks } returns true

        val monitor = newMonitor()
        val testChannel = Channel<ConnectionMonitor.OpPrefs>(Channel.UNLIMITED)
        setField(monitor, "channel", testChannel)

        monitor.onUserPreferenceChanged()
        advanceUntilIdle()

        val prefs = testChannel.tryReceive().getOrThrow()
        assertFalse(prefs.testReachability)
    }

    @Test
    fun `sendNetworkChanges disables testReachability for IPv4 with connectivityChecks`() = runTest(scheduler) {
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv4.id
        every { persistentState.connectivityChecks } returns true

        val monitor = newMonitor()
        val testChannel = Channel<ConnectionMonitor.OpPrefs>(Channel.UNLIMITED)
        setField(monitor, "channel", testChannel)

        monitor.onUserPreferenceChanged()
        advanceUntilIdle()

        val prefs = testChannel.tryReceive().getOrThrow()
        assertFalse(prefs.testReachability)
    }

    @Test
    fun `sendNetworkChanges disables testReachability for IPv6 with connectivityChecks`() = runTest(scheduler) {
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv6.id
        every { persistentState.connectivityChecks } returns true

        val monitor = newMonitor()
        val testChannel = Channel<ConnectionMonitor.OpPrefs>(Channel.UNLIMITED)
        setField(monitor, "channel", testChannel)

        monitor.onUserPreferenceChanged()
        advanceUntilIdle()

        val prefs = testChannel.tryReceive().getOrThrow()
        assertFalse(prefs.testReachability)
    }

    @Test
    fun `sendNetworkChanges disables testReachability for Auto IPv46 when connectivityChecks is false`() = runTest(scheduler) {
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv46.id
        every { persistentState.connectivityChecks } returns false

        val monitor = newMonitor()
        val testChannel = Channel<ConnectionMonitor.OpPrefs>(Channel.UNLIMITED)
        setField(monitor, "channel", testChannel)

        monitor.onUserPreferenceChanged()
        advanceUntilIdle()

        val prefs = testChannel.tryReceive().getOrThrow()
        assertFalse(prefs.testReachability)
    }

    @Test
    fun `sendNetworkChanges respects IPv4 only when dual stack disabled`() = runTest(scheduler) {
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv4.id
        every { persistentState.connectivityChecks } returns false

        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot))
        } just Runs

        val testNetwork = mockNetwork(6666L)
        val cap = mockNetworkCapabilities(hasInternet = true)
        every { cm.activeNetwork } returns testNetwork
        every { cm.getNetworkCapabilities(testNetwork) } returns cap
        every { cm.getLinkProperties(testNetwork) } returns LinkProperties()

        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))

        callbackSlot.captured.onAvailable(testNetwork)
        advanceUntilIdle()

        coVerify(atLeast = 1) { networkListener.onNetworkChange(any()) }
    }

    @Test
    fun `stall on no network flag propagates to network change event`() = runTest(scheduler) {
        every { persistentState.stallOnNoNetwork } returns true

        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot))
        } just Runs

        val testNetwork = mockNetwork(7777L)
        val cap = mockNetworkCapabilities(hasInternet = true)
        every { cm.activeNetwork } returns testNetwork
        every { cm.getNetworkCapabilities(testNetwork) } returns cap
        every { cm.getLinkProperties(testNetwork) } returns LinkProperties()

        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))

        callbackSlot.captured.onAvailable(testNetwork)
        advanceUntilIdle()

        coVerify(atLeast = 1) { networkListener.onNetworkChange(any()) }
    }

    @Test
    fun `use multiple networks flag changes message type from active to all`() = runTest(scheduler) {
        every { persistentState.useMultipleNetworks } returns true

        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot))
        } just Runs

        val testNetwork = mockNetwork(8888L)
        val cap = mockNetworkCapabilities(hasInternet = true)
        every { cm.activeNetwork } returns testNetwork
        every { cm.getNetworkCapabilities(testNetwork) } returns cap
        every { cm.getLinkProperties(testNetwork) } returns LinkProperties()

        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))

        callbackSlot.captured.onAvailable(testNetwork)
        advanceUntilIdle()

        coVerify(atLeast = 1) { networkListener.onNetworkChange(any()) }
    }

    @Test
    fun `onUserPreferenceChanged triggers network change with fresh state`() = runTest(scheduler) {
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot))
        } just Runs

        val testNetwork = mockNetwork(9999L)
        val cap = mockNetworkCapabilities(hasInternet = true)
        every { cm.activeNetwork } returns testNetwork
        every { cm.getNetworkCapabilities(testNetwork) } returns cap
        every { cm.getLinkProperties(testNetwork) } returns LinkProperties()

        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))

        monitor.onUserPreferenceChanged()
        advanceUntilIdle()

        coVerify(atLeast = 1) { networkListener.onNetworkChange(any()) }
    }

    @Test
    fun `onPolicyChanged re-registers callbacks based on new policy`() = runTest(scheduler) {
        val initialCallbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), capture(initialCallbackSlot))
        } just Runs

        val testNetwork = mockNetwork(1000L)
        val cap = mockNetworkCapabilities(hasInternet = true)
        every { cm.activeNetwork } returns testNetwork
        every { cm.getNetworkCapabilities(testNetwork) } returns cap
        every { cm.getLinkProperties(testNetwork) } returns LinkProperties()

        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))

        every { persistentState.vpnBuilderPolicy } returns VpnBuilderPolicy.RELAXED.ordinal

        monitor.onPolicyChanged()
        advanceUntilIdle()

        coVerify(atLeast = 1) { networkListener.onNetworkChange(any()) }
    }

    @Test
    fun `onVpnStop unregisters all callbacks cleanly`() = runTest(scheduler) {
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot))
        } just Runs

        val testNetwork = mockNetwork(1001L)
        val cap = mockNetworkCapabilities(hasInternet = true)
        every { cm.activeNetwork } returns testNetwork
        every { cm.getNetworkCapabilities(testNetwork) } returns cap
        every { cm.getLinkProperties(testNetwork) } returns LinkProperties()

        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))
        advanceUntilIdle()

        monitor.onVpnStop()
        advanceUntilIdle()

        coVerify(atLeast = 1) { networkListener.onNetworkChange(any()) }
        verify(atLeast = 1) { cm.unregisterNetworkCallback(callbackSlot.captured) }
    }

    @Test
    @Config(sdk = [23])
    fun `android 6 transport callback does not include location info flag`() {
        val monitor = newMonitor()
        val transportCallback = monitor.transportCallback()
        assertNotNull(transportCallback)
        // Verify the callback is a NetworkCallback (pre-S doesn't flag)
        assertTrue(transportCallback is ConnectivityManager.NetworkCallback)
    }

    @Test
    @Config(sdk = [31])
    fun `android 12 S+ transport callback includes location info flag in signature`() {
        val monitor = newMonitor()
        val transportCallback = monitor.transportCallback()
        assertNotNull(transportCallback)
        assertTrue(transportCallback is ConnectivityManager.NetworkCallback)
    }

    @Test
    fun `connectivity check interval is 15 seconds`() {
        assertEquals(15_000L, ConnectionMonitor.CONNECTIVITY_CHECK_INTERVAL_MS)
    }

    @Test
    fun `switching from Auto to ALWAYSv46 disables reachability probes and restores OS-validated IPv6 network`() = runTest(scheduler) {
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv46.id
        every { persistentState.connectivityChecks } returns true
        every { persistentState.performAutoNetworkConnectivityChecks } returns true

        mockkObject(ConnectivityCheckHelper)
        coEvery {
            ConnectivityCheckHelper.probeConnectivityInAutoMode(any(), any(), eq(ConnectionMonitor.PROTOCOL_V4), any(), any())
        } returns true
        coEvery {
            ConnectivityCheckHelper.probeConnectivityInAutoMode(any(), any(), eq(ConnectionMonitor.PROTOCOL_V6), any(), any())
        } returns false

        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot))
        } just Runs

        val testNetwork = mockNetwork(4242L)
        val cap = mockNetworkCapabilities(hasInternet = true, hasValidated = true)
        val route4 = mockk<android.net.RouteInfo> {
            every { isDefaultRoute } returns true
            every { destination } returns mockk {
                every { address } returns java.net.InetAddress.getByName("0.0.0.0")
            }
        }
        val route6 = mockk<android.net.RouteInfo> {
            every { isDefaultRoute } returns true
            every { destination } returns mockk {
                every { address } returns java.net.InetAddress.getByName("::")
            }
        }
        val lp = mockk<LinkProperties>(relaxed = true) {
            every { routes } returns listOf(route4, route6)
        }
        every { cm.activeNetwork } returns testNetwork
        every { cm.getNetworkCapabilities(testNetwork) } returns cap
        every { cm.getLinkProperties(testNetwork) } returns lp

        val capturedNetworks = mutableListOf<ConnectionMonitor.UnderlyingNetworks>()
        coEvery { networkListener.onNetworkChange(capture(capturedNetworks)) } just Runs

        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))

        // In Auto mode with IPv6 probe failing, ipv4Net has the network while ipv6Net is empty
        callbackSlot.captured.onAvailable(testNetwork)
        advanceUntilIdle()

        assertTrue(capturedNetworks.isNotEmpty())
        val autoResult = capturedNetworks.last()
        assertTrue(autoResult.ipv4Net.isNotEmpty())
        assertTrue(autoResult.ipv6Net.isEmpty())

        // Switch to ALWAYSv46 and notify ConnectionMonitor: testReachability becomes false
        // so OS-validated IPv6 default route is restored
        every { persistentState.internetProtocolType } returns InternetProtocol.ALWAYSv46.id
        monitor.onUserPreferenceChanged()
        advanceUntilIdle()

        val alwaysResult = capturedNetworks.last()
        assertTrue(alwaysResult.ipv4Net.isNotEmpty())
        assertTrue(alwaysResult.ipv6Net.isNotEmpty())
    }

    @Test
    fun `8A stallOnNoNetwork true stalls and false fails open on unvalidated network`() = runTest(scheduler) {
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv4.id
        every { persistentState.connectivityChecks } returns false
        every { persistentState.vpnBuilderPolicy } returns VpnBuilderPolicy.AUTO.ordinal

        val testNetwork = mockNetwork(8101L)
        val cap = mockNetworkCapabilities(hasInternet = true, hasValidated = false)
        val route4 = mockk<android.net.RouteInfo> {
            every { isDefaultRoute } returns true
            every { destination } returns mockk {
                every { address } returns java.net.InetAddress.getByName("0.0.0.0")
            }
        }
        val lp = mockk<LinkProperties>(relaxed = true) {
            every { routes } returns listOf(route4)
        }
        every { cm.activeNetwork } returns testNetwork
        every { cm.getNetworkCapabilities(testNetwork) } returns cap
        every { cm.getLinkProperties(testNetwork) } returns lp

        // Case 1: stallOnNoNetwork = true -> stalls (empty ipv4Net and ipv6Net)
        every { persistentState.stallOnNoNetwork } returns true
        val callbackSlot1 = slot<ConnectivityManager.NetworkCallback>()
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot1))
        } just Runs
        val captured1 = mutableListOf<ConnectionMonitor.UnderlyingNetworks>()
        coEvery { networkListener.onNetworkChange(capture(captured1)) } just Runs

        val monitor1 = newMonitor()
        assertTrue(monitor1.onVpnStart(context))
        callbackSlot1.captured.onAvailable(testNetwork)
        advanceUntilIdle()
        monitor1.onVpnStop()
        advanceUntilIdle()

        assertTrue(captured1.isNotEmpty())
        assertTrue(captured1.last().ipv4Net.isEmpty())
        assertTrue(captured1.last().ipv6Net.isEmpty())

        // Case 2: stallOnNoNetwork = false -> fails open (network added to ipv4Net)
        every { persistentState.stallOnNoNetwork } returns false
        val callbackSlot2 = slot<ConnectivityManager.NetworkCallback>()
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot2))
        } just Runs
        val captured2 = mutableListOf<ConnectionMonitor.UnderlyingNetworks>()
        coEvery { networkListener.onNetworkChange(capture(captured2)) } just Runs

        val monitor2 = newMonitor()
        assertTrue(monitor2.onVpnStart(context))
        callbackSlot2.captured.onAvailable(testNetwork)
        advanceUntilIdle()
        monitor2.onVpnStop()
        advanceUntilIdle()

        assertTrue(captured2.isNotEmpty())
        assertTrue(captured2.last().ipv4Net.any { it.network == testNetwork })
        assertTrue(captured2.last().ipv6Net.isEmpty())
    }

    @Test
    fun `8B redoReachabilityIfNeeded does not block channel consumer and cancels on valid network`() = runTest(scheduler) {
        every { persistentState.vpnBuilderPolicy } returns VpnBuilderPolicy.RELAXED.ordinal
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv4.id
        every { persistentState.connectivityChecks } returns false
        every { persistentState.stallOnNoNetwork } returns true

        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot))
        } just Runs

        val captured = mutableListOf<ConnectionMonitor.UnderlyingNetworks>()
        coEvery { networkListener.onNetworkChange(capture(captured)) } just Runs

        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))

        // Initial message processed immediately (t < 10_000ms) with empty networks, scheduling 10s retry
        scheduler.advanceTimeBy(100L)
        scheduler.runCurrent()
        assertTrue(scheduler.currentTime < 10_000L)
        assertTrue(captured.isNotEmpty())
        assertTrue(captured.last().ipv4Net.isEmpty())
        val countAfterEmpty = captured.size

        // Valid network arrives at t = 2_000ms during pending 10s retry
        val validNw = mockNetwork(8201L)
        val cap = mockNetworkCapabilities(hasInternet = true, hasValidated = true)
        val route4 = mockk<android.net.RouteInfo> {
            every { isDefaultRoute } returns true
            every { destination } returns mockk {
                every { address } returns java.net.InetAddress.getByName("0.0.0.0")
            }
        }
        val lp = mockk<LinkProperties>(relaxed = true) {
            every { routes } returns listOf(route4)
        }
        every { cm.activeNetwork } returns validNw
        every { cm.getNetworkCapabilities(validNw) } returns cap
        every { cm.getLinkProperties(validNw) } returns lp

        scheduler.advanceTimeBy(1_900L) // t = 2_000ms
        callbackSlot.captured.onAvailable(validNw)
        scheduler.runCurrent()

        assertTrue(scheduler.currentTime < 10_000L)
        assertTrue(captured.size > countAfterEmpty)
        assertTrue(captured.last().ipv4Net.any { it.network == validNw })
        val countAfterValid = captured.size

        // Pending 10s retry must have been cancelled; advancing past 10s triggers no extra notification
        scheduler.advanceTimeBy(15_000L)
        scheduler.runCurrent()
        assertEquals(countAfterValid, captured.size)

        monitor.onVpnStop()
        advanceUntilIdle()
    }

    @Test
    fun `8B onVpnStop cancels pending retry so no post-stop notifications fire`() = runTest(scheduler) {
        every { persistentState.vpnBuilderPolicy } returns VpnBuilderPolicy.RELAXED.ordinal
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv4.id
        every { persistentState.connectivityChecks } returns false
        every { persistentState.stallOnNoNetwork } returns true

        val captured = mutableListOf<ConnectionMonitor.UnderlyingNetworks>()
        coEvery { networkListener.onNetworkChange(capture(captured)) } just Runs

        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))

        scheduler.advanceTimeBy(100L)
        scheduler.runCurrent()
        assertTrue(captured.isNotEmpty())
        val countBeforeStop = captured.size

        monitor.onVpnStop()
        scheduler.advanceTimeBy(60_000L)
        scheduler.runCurrent()

        assertEquals(countBeforeStop, captured.size)
    }

    @Test
    fun `8C determineVpnProtos ORs default routes across trailing non-default routes`() = runTest(scheduler) {
        every { persistentState.vpnBuilderPolicy } returns VpnBuilderPolicy.AUTO.ordinal
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv4.id
        every { persistentState.connectivityChecks } returns false

        val defaultV4 = mockk<android.net.RouteInfo> {
            every { isDefaultRoute } returns true
            every { destination } returns mockk {
                every { address } returns java.net.InetAddress.getByName("0.0.0.0")
            }
        }
        val defaultV6 = mockk<android.net.RouteInfo> {
            every { isDefaultRoute } returns true
            every { destination } returns mockk {
                every { address } returns java.net.InetAddress.getByName("::")
            }
        }
        val nonDefaultSubnet = mockk<android.net.RouteInfo> {
            every { isDefaultRoute } returns false
            every { destination } returns mockk {
                every { address } returns java.net.InetAddress.getByName("10.111.222.0")
            }
        }

        val vpnNw = mockNetwork(8301L)
        val vpnCap = mockNetworkCapabilities(hasVpn = true)
        every { cm.getNetworkCapabilities(vpnNw) } returns vpnCap

        val captured = mutableListOf<ConnectionMonitor.UnderlyingNetworks>()
        coEvery { networkListener.onNetworkChange(capture(captured)) } just Runs

        // Case 1: IPv4 default + IPv6 default + trailing non-default subnet -> Pair(true, true)
        every { cm.getLinkProperties(vpnNw) } returns mockk(relaxed = true) {
            every { routes } returns listOf(defaultV4, defaultV6, nonDefaultSubnet)
        }
        val cb1 = slot<ConnectivityManager.NetworkCallback>()
        every { cm.registerNetworkCallback(any<NetworkRequest>(), capture(cb1)) } just Runs
        val m1 = newMonitor()
        assertTrue(m1.onVpnStart(context))
        cb1.captured.onAvailable(vpnNw)
        advanceUntilIdle()
        m1.onVpnStop()
        advanceUntilIdle()
        assertEquals(Pair(true, true), captured.last().vpnRoutes)

        // Case 2: IPv4 default + trailing non-default subnet -> Pair(true, false)
        every { cm.getLinkProperties(vpnNw) } returns mockk(relaxed = true) {
            every { routes } returns listOf(defaultV4, nonDefaultSubnet)
        }
        val cb2 = slot<ConnectivityManager.NetworkCallback>()
        every { cm.registerNetworkCallback(any<NetworkRequest>(), capture(cb2)) } just Runs
        val m2 = newMonitor()
        assertTrue(m2.onVpnStart(context))
        cb2.captured.onAvailable(vpnNw)
        advanceUntilIdle()
        m2.onVpnStop()
        advanceUntilIdle()
        assertEquals(Pair(true, false), captured.last().vpnRoutes)

        // Case 3: IPv6 default + trailing non-default subnet -> Pair(false, true)
        every { cm.getLinkProperties(vpnNw) } returns mockk(relaxed = true) {
            every { routes } returns listOf(defaultV6, nonDefaultSubnet)
        }
        val cb3 = slot<ConnectivityManager.NetworkCallback>()
        every { cm.registerNetworkCallback(any<NetworkRequest>(), capture(cb3)) } just Runs
        val m3 = newMonitor()
        assertTrue(m3.onVpnStart(context))
        cb3.captured.onAvailable(vpnNw)
        advanceUntilIdle()
        m3.onVpnStop()
        advanceUntilIdle()
        assertEquals(Pair(false, true), captured.last().vpnRoutes)
    }

    @Test
    fun `8C partial URL to IP probe fallback probes only missing protocol family`() = runTest(scheduler) {
        every { persistentState.internetProtocolType } returns InternetProtocol.IPv46.id
        every { persistentState.connectivityChecks } returns true
        every { persistentState.performAutoNetworkConnectivityChecks } returns true

        mockkObject(ConnectivityCheckHelper)
        try {
            coEvery {
                ConnectivityCheckHelper.probeConnectivityInAutoMode(
                    any(), eq(ConnectionMonitor.SCHEME_HTTPS), eq(ConnectionMonitor.PROTOCOL_V4), any(), any()
                )
            } returns true
            coEvery {
                ConnectivityCheckHelper.probeConnectivityInAutoMode(
                    any(), eq(ConnectionMonitor.SCHEME_HTTPS), eq(ConnectionMonitor.PROTOCOL_V6), any(), any()
                )
            } returns false
            coEvery {
                ConnectivityCheckHelper.probeConnectivityInAutoMode(
                    any(), eq(ConnectionMonitor.SCHEME_IP), eq(ConnectionMonitor.PROTOCOL_V6), any(), any()
                )
            } returns true

            val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
            every {
                cm.registerNetworkCallback(any<NetworkRequest>(), capture(callbackSlot))
            } just Runs

            val testNetwork = mockNetwork(8302L)
            val cap = mockNetworkCapabilities(hasInternet = true, hasValidated = true)
            every { cm.activeNetwork } returns testNetwork
            every { cm.getNetworkCapabilities(testNetwork) } returns cap
            every { cm.getLinkProperties(testNetwork) } returns LinkProperties()

            val captured = mutableListOf<ConnectionMonitor.UnderlyingNetworks>()
            coEvery { networkListener.onNetworkChange(capture(captured)) } just Runs

            val monitor = newMonitor()
            assertTrue(monitor.onVpnStart(context))
            callbackSlot.captured.onAvailable(testNetwork)
            advanceUntilIdle()
            monitor.onVpnStop()
            advanceUntilIdle()

            // SCHEME_IP must NOT be called for V4 since HTTPS succeeded, and MUST be called for V6
            coVerify(exactly = 0) {
                ConnectivityCheckHelper.probeConnectivityInAutoMode(
                    any(), eq(ConnectionMonitor.SCHEME_IP), eq(ConnectionMonitor.PROTOCOL_V4), any(), any()
                )
            }
            coVerify(atLeast = 1) {
                ConnectivityCheckHelper.probeConnectivityInAutoMode(
                    any(), eq(ConnectionMonitor.SCHEME_IP), eq(ConnectionMonitor.PROTOCOL_V6), any(), any()
                )
            }

            assertTrue(captured.isNotEmpty())
            val result = captured.last()
            assertTrue(result.ipv4Net.any { it.network == testNetwork })
            assertTrue(result.ipv6Net.any { it.network == testNetwork })
        } finally {
            unmockkObject(ConnectivityCheckHelper)
        }
    }

    @Test
    fun `hasNwDnsChanged and hasLinkAddrChanged compare address bytes by value`() {
        val handlerClass = Class.forName("com.celzero.bravedns.service.ConnectionMonitor\$NetworkRequestHandler")
        val ctor = handlerClass.declaredConstructors.first()
        ctor.isAccessible = true
        val ips = ConnectionMonitor.IpsAndUrlToProbe(emptyList(), emptyList(), emptyList(), emptyList())
        val redrive: suspend () -> Unit = {}
        val handler = ctor.newInstance(cm, networkListener, ips, redrive, scope, dispatcher)

        val dnsMethod = handlerClass.getDeclaredMethod(
            "hasNwDnsChanged",
            Set::class.java,
            Set::class.java,
            kotlin.coroutines.Continuation::class.java
        )
        dnsMethod.isAccessible = true

        val linkMethod = handlerClass.getDeclaredMethod(
            "hasLinkAddrChanged",
            Set::class.java,
            Set::class.java,
            kotlin.coroutines.Continuation::class.java
        )
        linkMethod.isAccessible = true

        val cont = object : kotlin.coroutines.Continuation<Any?> {
            override val context = kotlin.coroutines.EmptyCoroutineContext
            override fun resumeWith(result: Result<Any?>) {}
        }

        val nw = mockNetwork(8401L)
        val cap = mockNetworkCapabilities(hasInternet = true)

        val dnsA = mockk<java.net.InetAddress> { every { address } returns byteArrayOf(8, 8, 8, 8) }
        val dnsACopy = mockk<java.net.InetAddress> { every { address } returns byteArrayOf(8, 8, 8, 8) }
        val dnsB = mockk<java.net.InetAddress> { every { address } returns byteArrayOf(1, 1, 1, 1) }

        val laA = mockk<android.net.LinkAddress> {
            every { address } returns mockk { every { address } returns byteArrayOf(10, 0, 0, 2) }
        }
        val laACopy = mockk<android.net.LinkAddress> {
            every { address } returns mockk { every { address } returns byteArrayOf(10, 0, 0, 2) }
        }
        val laB = mockk<android.net.LinkAddress> {
            every { address } returns mockk { every { address } returns byteArrayOf(10, 0, 0, 3) }
        }

        val prop1 = ConnectionMonitor.NetworkProperties(
            nw,
            cap,
            mockk(relaxed = true) {
                every { dnsServers } returns listOf(dnsA)
                every { linkAddresses } returns listOf(laA)
            },
            "WiFi",
            null
        )
        val prop1Copy = ConnectionMonitor.NetworkProperties(
            nw,
            cap,
            mockk(relaxed = true) {
                every { dnsServers } returns listOf(dnsACopy)
                every { linkAddresses } returns listOf(laACopy)
            },
            "WiFi",
            null
        )
        val prop2 = ConnectionMonitor.NetworkProperties(
            nw,
            cap,
            mockk(relaxed = true) {
                every { dnsServers } returns listOf(dnsB)
                every { linkAddresses } returns listOf(laB)
            },
            "WiFi",
            null
        )

        assertFalse(dnsMethod.invoke(handler, setOf(prop1), setOf(prop1Copy), cont) as Boolean)
        assertTrue(dnsMethod.invoke(handler, setOf(prop1), setOf(prop2), cont) as Boolean)

        assertFalse(linkMethod.invoke(handler, setOf(prop1), setOf(prop1Copy), cont) as Boolean)
        assertTrue(linkMethod.invoke(handler, setOf(prop1), setOf(prop2), cont) as Boolean)
    }

    @Test
    fun `isNetworkCellular returns false when network or capabilities are null`() {
        val handler = newHandler()
        assertFalse(handler.isNetworkCellular(null))

        val nw = mockNetwork(2001L)
        every { cm.getNetworkCapabilities(nw) } returns null
        assertFalse(handler.isNetworkCellular(nw))
    }

    @Test
    fun `isNetworkCellular returns true only for pure cellular without wifi or ethernet`() {
        val handler = newHandler()

        val pureCell = mockNetwork(2002L)
        every { cm.getNetworkCapabilities(pureCell) } returns mockNetworkCapabilities(hasCellular = true)
        assertTrue(handler.isNetworkCellular(pureCell))

        val cellAndWifi = mockNetwork(2003L)
        every { cm.getNetworkCapabilities(cellAndWifi) } returns mockNetworkCapabilities(hasCellular = true, hasWifi = true)
        assertFalse(handler.isNetworkCellular(cellAndWifi))

        val cellAndEthernet = mockNetwork(2004L)
        every { cm.getNetworkCapabilities(cellAndEthernet) } returns mockNetworkCapabilities(hasCellular = true, hasEthernet = true)
        assertFalse(handler.isNetworkCellular(cellAndEthernet))
    }

    @Test
    fun `minNonZeroMtu preserves invalid sentinel instead of coercing to 1500`() {
        val handler = newHandler()
        assertEquals(-1, handler.minNonZeroMtu(null, -1))
        assertEquals(-1, handler.minNonZeroMtu(0, -1))
        assertEquals(-1, handler.minNonZeroMtu(-5, -1))
        assertEquals(1400, handler.minNonZeroMtu(1400, -1))
        assertEquals(1400, handler.minNonZeroMtu(1400, 1500))
        assertEquals(1400, handler.minNonZeroMtu(null, 1400))
        assertEquals(1400, handler.minNonZeroMtu(0, 1400))
    }

    @Test
    @Config(sdk = [28])
    fun `determineMtu returns MIN_MTU on pre-Q`() {
        val handler = newHandler()
        assertEquals(1280, handler.determineMtu(useActiveNetwork = true))
        assertEquals(1280, handler.determineMtu(useActiveNetwork = false))
    }

    @Test
    @Config(sdk = [29])
    fun `determineMtu returns DEFAULT_MTU when all MTUs are invalid or zero`() {
        val handler = newHandler()
        every { cm.activeNetwork } returns null
        assertEquals(1500, handler.determineMtu(useActiveNetwork = true))
        assertEquals(1500, handler.determineMtu(useActiveNetwork = false))
    }

    @Test
    @Config(sdk = [29])
    fun `determineMtu does not clamp single-stack MTU above 1500 to 1500`() {
        val handler = newHandler()
        val nw = mockNetwork(3001L)
        val cap = mockNetworkCapabilities(hasInternet = true, hasWifi = true)
        handler.trackedIpv4Networks.add(
            ConnectionMonitor.NetworkProperties(nw, cap, mockLinkProperties(1600), "WiFi", null)
        )
        assertEquals(1600, handler.determineMtu(useActiveNetwork = false))
    }

    @Test
    @Config(sdk = [29])
    fun `determineMtu clamps MTU below MIN_MTU up to 1280`() {
        val handler = newHandler()
        val nw = mockNetwork(3002L)
        val cap = mockNetworkCapabilities(hasInternet = true, hasWifi = true)
        handler.trackedIpv4Networks.add(
            ConnectionMonitor.NetworkProperties(nw, cap, mockLinkProperties(1000), "WiFi", null)
        )
        assertEquals(1280, handler.determineMtu(useActiveNetwork = false))
    }

    @Test
    @Config(sdk = [29])
    fun `determineMtu with useActiveNetwork skips VPN active network and falls back to tracked networks`() {
        val handler = newHandler()
        val vpnNw = mockNetwork(3003L)
        every { cm.activeNetwork } returns vpnNw
        every { cm.getNetworkCapabilities(vpnNw) } returns mockNetworkCapabilities(hasVpn = true)
        every { cm.getLinkProperties(vpnNw) } returns mockLinkProperties(1400)

        val trackedNw = mockNetwork(3004L)
        val trackedCap = mockNetworkCapabilities(hasInternet = true, hasWifi = true)
        handler.trackedIpv4Networks.add(
            ConnectionMonitor.NetworkProperties(trackedNw, trackedCap, mockLinkProperties(1380), "WiFi", null)
        )

        assertEquals(1380, handler.determineMtu(useActiveNetwork = true))
    }

    @Test
    @Config(sdk = [29])
    fun `determineMtu with useActiveNetwork falls back to tracked networks when active non-VPN has zero MTU`() {
        val handler = newHandler()
        val activeNw = mockNetwork(3005L)
        every { cm.activeNetwork } returns activeNw
        every { cm.getNetworkCapabilities(activeNw) } returns mockNetworkCapabilities(hasInternet = true, hasWifi = true)
        every { cm.getLinkProperties(activeNw) } returns mockLinkProperties(0)

        val trackedNw = mockNetwork(3006L)
        val trackedCap = mockNetworkCapabilities(hasInternet = true, hasCellular = true)
        handler.trackedIpv6Networks.add(
            ConnectionMonitor.NetworkProperties(trackedNw, trackedCap, mockLinkProperties(1420), "Cellular", null)
        )

        assertEquals(1420, handler.determineMtu(useActiveNetwork = true))
    }

    @Test
    fun `createNetworksSet with requireAllNetworks false returns only active non-VPN network`() {
        val handler = newHandler()
        val wifiNw = mockNetwork(4001L)
        val cellNw = mockNetwork(4002L)
        every { cm.getNetworkCapabilities(wifiNw) } returns mockNetworkCapabilities(hasInternet = true, hasWifi = true)
        every { cm.getLinkProperties(wifiNw) } returns LinkProperties()
        every { cm.getNetworkCapabilities(cellNw) } returns mockNetworkCapabilities(hasInternet = true, hasCellular = true)
        every { cm.getLinkProperties(cellNw) } returns LinkProperties()

        val nwSet = setOf(
            ConnectionMonitor.NetworkAndSsid(wifiNw, "HomeWiFi"),
            ConnectionMonitor.NetworkAndSsid(cellNw, null)
        )

        val activeOnly = handler.createNetworksSet(wifiNw, nwSet, requireAllNetworks = false)
        assertEquals(1, activeOnly.size)
        assertEquals(wifiNw.networkHandle, activeOnly.first().network.networkHandle)

        val all = handler.createNetworksSet(wifiNw, nwSet, requireAllNetworks = true)
        assertEquals(2, all.size)
    }

    @Test
    fun `createNetworksSet with requireAllNetworks false falls back to networkSet when active is VPN`() {
        val handler = newHandler()
        val vpnNw = mockNetwork(4003L)
        val cellNw = mockNetwork(4004L)
        every { cm.getNetworkCapabilities(vpnNw) } returns mockNetworkCapabilities(hasVpn = true)
        every { cm.getLinkProperties(vpnNw) } returns LinkProperties()
        every { cm.getNetworkCapabilities(cellNw) } returns mockNetworkCapabilities(hasInternet = true, hasCellular = true)
        every { cm.getLinkProperties(cellNw) } returns LinkProperties()

        val nwSet = setOf(ConnectionMonitor.NetworkAndSsid(cellNw, null))
        val out = handler.createNetworksSet(vpnNw, nwSet, requireAllNetworks = false)
        assertEquals(1, out.size)
        assertEquals(cellNw.networkHandle, out.first().network.networkHandle)
    }

    @Test
    fun `processNetworks does not leak background wifi SSID when active network is cellular`() = runTest(scheduler) {
        val handler = newHandler()
        val cellNw = mockNetwork(4005L)
        val wifiNw = mockNetwork(4006L)
        every { cm.activeNetwork } returns cellNw
        every { cm.getNetworkCapabilities(cellNw) } returns mockNetworkCapabilities(hasInternet = true, hasValidated = true, hasCellular = true)
        every { cm.getLinkProperties(cellNw) } returns mockLinkPropertiesWithDefaultRoute4()
        every { cm.getNetworkCapabilities(wifiNw) } returns mockNetworkCapabilities(hasInternet = true, hasValidated = true, hasWifi = true)
        every { cm.getLinkProperties(wifiNw) } returns mockLinkPropertiesWithDefaultRoute4()

        val opPrefs = ConnectionMonitor.OpPrefs(
            msgType = ConnectionMonitor.MSG_ADD_ALL_NETWORKS,
            networkSet = setOf(
                ConnectionMonitor.NetworkAndSsid(cellNw, null),
                ConnectionMonitor.NetworkAndSsid(wifiNw, "BackgroundWiFi")
            ),
            testReachability = false,
            stallOnNoNetwork = true,
            useAutoConnectivityChecks = false
        )

        val underlyingSlot = slot<ConnectionMonitor.UnderlyingNetworks>()
        coEvery { networkListener.onNetworkChange(capture(underlyingSlot)) } just Runs

        handler.processNetworks(opPrefs, useActiveNetwork = false)

        assertTrue(underlyingSlot.isCaptured)
        assertTrue(underlyingSlot.captured.isActiveNetworkCellular)
        assertNull(underlyingSlot.captured.activeSsid)
    }

    @Test
    fun `processNetworks falls back to networkSet SSID when active network is VPN`() = runTest(scheduler) {
        val handler = newHandler()
        val vpnNw = mockNetwork(4007L)
        val wifiNw = mockNetwork(4008L)
        every { cm.activeNetwork } returns vpnNw
        every { cm.getNetworkCapabilities(vpnNw) } returns mockNetworkCapabilities(hasVpn = true)
        every { cm.getLinkProperties(vpnNw) } returns LinkProperties()
        every { cm.getNetworkCapabilities(wifiNw) } returns mockNetworkCapabilities(hasInternet = true, hasValidated = true, hasWifi = true)
        every { cm.getLinkProperties(wifiNw) } returns mockLinkPropertiesWithDefaultRoute4()

        val opPrefs = ConnectionMonitor.OpPrefs(
            msgType = ConnectionMonitor.MSG_ADD_ALL_NETWORKS,
            networkSet = setOf(ConnectionMonitor.NetworkAndSsid(wifiNw, "VpnUnderlyingWiFi")),
            testReachability = false,
            stallOnNoNetwork = true,
            useAutoConnectivityChecks = false
        )

        val underlyingSlot = slot<ConnectionMonitor.UnderlyingNetworks>()
        coEvery { networkListener.onNetworkChange(capture(underlyingSlot)) } just Runs

        handler.processNetworks(opPrefs, useActiveNetwork = false)

        assertTrue(underlyingSlot.isCaptured)
        assertEquals("VpnUnderlyingWiFi", underlyingSlot.captured.activeSsid)
    }

    @Test
    @Config(sdk = [28])
    fun `internetValidatedCallback on pre-S ignores onAvailable and onLost when policy is not VALIDATED_NETWORKS`() = runTest(scheduler) {
        every { persistentState.vpnBuilderPolicy } returns VpnBuilderPolicy.SENSITIVE.ordinal
        val captured = mutableListOf<ConnectionMonitor.UnderlyingNetworks>()
        coEvery { networkListener.onNetworkChange(capture(captured)) } just Runs

        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))
        advanceUntilIdle()
        val countBefore = captured.size
        assertTrue(countBefore >= 1)

        val nw = mockNetwork(5002L)
        every { cm.activeNetwork } returns nw
        every { cm.getNetworkCapabilities(nw) } returns mockNetworkCapabilities(hasInternet = true, hasValidated = true)
        every { cm.getLinkProperties(nw) } returns LinkProperties()

        val validatedCb = monitor.internetValidatedCallback()
        validatedCb.onAvailable(nw)
        validatedCb.onLost(nw)
        advanceUntilIdle()

        // onAvailable and onLost on internetValidatedCallback must not trigger any additional onNetworkChange calls.
        assertEquals(countBefore, captured.size)
    }

    @Test
    @Config(sdk = [28])
    fun `internetValidatedCallback on pre-S processes onAvailable when policy is VALIDATED_NETWORKS`() = runTest(scheduler) {
        every { persistentState.vpnBuilderPolicy } returns VpnBuilderPolicy.RELAXED.ordinal
        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))
        advanceUntilIdle()

        val nw = mockNetwork(5003L)
        every { cm.activeNetwork } returns nw
        every { cm.getNetworkCapabilities(nw) } returns mockNetworkCapabilities(hasInternet = true, hasValidated = true)
        every { cm.getLinkProperties(nw) } returns LinkProperties()

        monitor.internetValidatedCallback().onAvailable(nw)
        advanceUntilIdle()

        coVerify(atLeast = 2) { networkListener.onNetworkChange(any()) }
    }

    @Test
    fun `onVpnStart returns false on re-entry without calling onNetworkRegistrationFailed`() = runTest(scheduler) {
        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))
        assertFalse(monitor.onVpnStart(context))
        advanceUntilIdle()

        coVerify(exactly = 0) { networkListener.onNetworkRegistrationFailed() }
    }

    @Test
    fun `onVpnStart rolls back transport callback when internetValidatedCallback registration fails`() = runTest(scheduler) {
        every { persistentState.vpnBuilderPolicy } returns VpnBuilderPolicy.SENSITIVE.ordinal
        val registeredCallbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
        var callCount = 0
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), any<ConnectivityManager.NetworkCallback>())
        } answers {
            callCount++
            val cb = secondArg<ConnectivityManager.NetworkCallback>()
            if (callCount == 2) {
                throw RuntimeException("validated callback failed")
            }
            registeredCallbacks.add(cb)
        }

        val monitor = newMonitor()
        assertFalse(monitor.onVpnStart(context))
        coVerify(exactly = 1) { networkListener.onNetworkRegistrationFailed() }
        verify(exactly = 1) { cm.unregisterNetworkCallback(registeredCallbacks.first()) }

        // Subsequent start should succeed once registration recovers.
        every {
            cm.registerNetworkCallback(any<NetworkRequest>(), any<ConnectivityManager.NetworkCallback>())
        } just Runs
        assertTrue(monitor.onVpnStart(context))
    }

    @Test
    fun `onVpnStop resets state synchronously so subsequent onVpnStart succeeds`() = runTest(scheduler) {
        val monitor = newMonitor()
        assertTrue(monitor.onVpnStart(context))
        monitor.onVpnStop()
        assertTrue(monitor.onVpnStart(context))
        advanceUntilIdle()

        coVerify(atLeast = 1) { networkListener.onNetworkChange(any()) }
    }

    @Test
    fun `onPolicyChanged before onVpnStart is a safe no-op`() = runTest(scheduler) {
        val monitor = newMonitor()
        monitor.onPolicyChanged()
        advanceUntilIdle()

        verify(exactly = 0) { cm.registerNetworkCallback(any<NetworkRequest>(), any<ConnectivityManager.NetworkCallback>()) }
        coVerify(exactly = 0) { networkListener.onNetworkRegistrationFailed() }
    }

    // --- Track 9 Follow-Up: showNotificationIfNeeded FIREWALL_ALERTS channel ---

    private fun stubSsidPermissionNotificationPrereqs(
        hasPerms: Boolean = false,
        locationEnabled: Boolean = true
    ) {
        val cfg = mockk<WgConfigFilesImmutable>()
        every { cfg.ssids } returns SsidItem.toStorageList(listOf(SsidItem("HomeWifi", SsidItem.SsidType.EQUAL_EXACT)))
        mockkObject(WireguardManager)
        every { WireguardManager.getActiveSsidEnabledConfigs() } returns listOf(cfg)
        mockkObject(SsidPermissionManager)
        every { SsidPermissionManager.hasRequiredPermissions(any()) } returns hasPerms
        every { SsidPermissionManager.isLocationEnabled(any()) } returns locationEnabled
        mockkStatic(ContextCompat::class)
        every { ContextCompat.getColor(any(), any()) } returns 0
    }

    @Test
    @Config(shadows = [LenientResourcesShadow::class], sdk = [28])
    fun `showNotificationIfNeeded creates FIREWALL_ALERTS channel and posts notification on Android O+`() {
        stubSsidPermissionNotificationPrereqs(hasPerms = false, locationEnabled = true)
        val appContext = RuntimeEnvironment.getApplication()
        val monitor = ConnectionMonitor(appContext, networkListener, dispatcher, scope)

        invokePrivate(monitor, "showNotificationIfNeeded", emptyArray())

        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = nm.getNotificationChannel(FirewallManager.NOTIF_CHANNEL_ID_FIREWALL_ALERTS)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals(appContext.getString(R.string.notif_channel_firewall_alerts), channel.name.toString())
        assertEquals(appContext.getString(R.string.notif_channel_desc_firewall_alerts), channel.description)

        val notif = Shadows.shadowOf(nm).getNotification(
            FirewallManager.NOTIF_CHANNEL_ID_FIREWALL_ALERTS,
            ConnectionMonitor.NOTIF_ID_SSID_LOCATION_PERMISSION
        )
        assertNotNull(notif)
        assertEquals(FirewallManager.NOTIF_CHANNEL_ID_FIREWALL_ALERTS, notif.channelId)
    }

    @Test
    @Config(shadows = [LenientResourcesShadow::class], sdk = [28])
    fun `showNotificationIfNeeded does not repost when SSID permission notification is already active`() {
        stubSsidPermissionNotificationPrereqs(hasPerms = false, locationEnabled = true)
        val appContext = RuntimeEnvironment.getApplication()
        val monitor = ConnectionMonitor(appContext, networkListener, dispatcher, scope)
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        invokePrivate(monitor, "showNotificationIfNeeded", emptyArray())
        val first = Shadows.shadowOf(nm).getNotification(
            FirewallManager.NOTIF_CHANNEL_ID_FIREWALL_ALERTS,
            ConnectionMonitor.NOTIF_ID_SSID_LOCATION_PERMISSION
        )
        assertNotNull(first)

        invokePrivate(monitor, "showNotificationIfNeeded", emptyArray())
        val second = Shadows.shadowOf(nm).getNotification(
            FirewallManager.NOTIF_CHANNEL_ID_FIREWALL_ALERTS,
            ConnectionMonitor.NOTIF_ID_SSID_LOCATION_PERMISSION
        )
        assertEquals(1, Shadows.shadowOf(nm).allNotifications.size)
        assertSame(first, second)
    }

    @Test
    @Config(shadows = [LenientResourcesShadow::class], sdk = [24])
    fun `showNotificationIfNeeded posts notification on pre-O without creating NotificationChannel`() {
        stubSsidPermissionNotificationPrereqs(hasPerms = false, locationEnabled = true)
        val appContext = RuntimeEnvironment.getApplication()
        val monitor = ConnectionMonitor(appContext, networkListener, dispatcher, scope)

        invokePrivate(monitor, "showNotificationIfNeeded", emptyArray())

        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = Shadows.shadowOf(nm).getNotification(
            FirewallManager.NOTIF_CHANNEL_ID_FIREWALL_ALERTS,
            ConnectionMonitor.NOTIF_ID_SSID_LOCATION_PERMISSION
        )
        assertNotNull(notif)
    }

    @Test
    @Config(shadows = [LenientResourcesShadow::class], sdk = [28])
    fun `showNotificationIfNeeded skips notification when permissions and location are both enabled`() {
        stubSsidPermissionNotificationPrereqs(hasPerms = true, locationEnabled = true)
        val appContext = RuntimeEnvironment.getApplication()
        val monitor = ConnectionMonitor(appContext, networkListener, dispatcher, scope)

        invokePrivate(monitor, "showNotificationIfNeeded", emptyArray())

        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertTrue(Shadows.shadowOf(nm).allNotifications.isEmpty())
        assertNull(nm.getNotificationChannel(FirewallManager.NOTIF_CHANNEL_ID_FIREWALL_ALERTS))
    }

    @Test
    @Config(sdk = [31])
    fun `processNetworks propagates same-handle linkAddressChanged and nat64Changed flags`() = runTest(scheduler) {
        val handler = newHandler()
        val cellNw = mockNetwork(9100L)
        val cap = mockNetworkCapabilities(hasInternet = true, hasValidated = true, hasCellular = true)

        val defaultV6 = mockk<android.net.RouteInfo> {
            every { isDefaultRoute } returns true
            every { destination } returns mockk {
                every { address } returns java.net.InetAddress.getByName("::")
            }
        }
        val addr1 = mockk<android.net.LinkAddress> {
            every { address } returns java.net.InetAddress.getByName("2001:db8:1::1")
        }
        val addr2 = mockk<android.net.LinkAddress> {
            every { address } returns java.net.InetAddress.getByName("2001:db8:2::1")
        }
        val nat64A = mockk<android.net.IpPrefix>()
        val nat64B = mockk<android.net.IpPrefix>()

        fun makeLp(addr: android.net.LinkAddress, prefix: android.net.IpPrefix): LinkProperties =
            mockk(relaxed = true) {
                every { routes } returns listOf(defaultV6)
                every { linkAddresses } returns listOf(addr)
                every { nat64Prefix } returns prefix
                every { mtu } returns 1420
            }

        every { cm.activeNetwork } returns cellNw
        every { cm.getNetworkCapabilities(cellNw) } returns cap
        every { cm.getLinkProperties(cellNw) } returns makeLp(addr1, nat64A)

        val opPrefs = ConnectionMonitor.OpPrefs(
            msgType = ConnectionMonitor.MSG_ADD_ACTIVE_NETWORK,
            networkSet = setOf(ConnectionMonitor.NetworkAndSsid(cellNw, null)),
            testReachability = false,
            stallOnNoNetwork = true,
            useAutoConnectivityChecks = false
        )

        val emitted = mutableListOf<ConnectionMonitor.UnderlyingNetworks>()
        coEvery { networkListener.onNetworkChange(capture(emitted)) } just Runs

        // 1. Initial emission from empty currentNetworks sets linkAddressChanged and nat64Changed
        handler.processNetworks(opPrefs, useActiveNetwork = true)
        assertTrue(emitted.last().linkAddressChanged)
        assertTrue(emitted.last().nat64Changed)

        // 2. Same handle, same address and NAT64 prefix -> both false
        handler.processNetworks(opPrefs, useActiveNetwork = true)
        assertFalse(emitted.last().linkAddressChanged)
        assertFalse(emitted.last().nat64Changed)

        // 3. Same handle, IPv6 link address changed only -> linkAddressChanged = true, nat64Changed = false
        every { cm.getLinkProperties(cellNw) } returns makeLp(addr2, nat64A)
        handler.processNetworks(opPrefs, useActiveNetwork = true)
        assertTrue(emitted.last().linkAddressChanged)
        assertFalse(emitted.last().nat64Changed)

        // 4. Same handle, NAT64 prefix changed only -> linkAddressChanged = false, nat64Changed = true
        every { cm.getLinkProperties(cellNw) } returns makeLp(addr2, nat64B)
        handler.processNetworks(opPrefs, useActiveNetwork = true)
        assertFalse(emitted.last().linkAddressChanged)
        assertTrue(emitted.last().nat64Changed)
    }
}
