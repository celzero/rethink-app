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

import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import androidx.work.testing.WorkManagerTestInitHelper
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.shadows.LenientResourcesShadow
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.OrbotHelper
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.Runs
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ShadowBackend::class, LenientResourcesShadow::class], sdk = [28])
class BraveVPNServiceProtoAndRestartTest : KoinTest {

    private lateinit var serviceController: ServiceController<BraveVPNService>
    private lateinit var service: BraveVPNService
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
    private val vpnAdapter = mockk<GoVpnAdapter>(relaxed = true)
    private var injectedTestScope: TestScope? = null
    private var testSerializer: ExecutorCoroutineDispatcher? = null

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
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
        mockkObject(VpnController)
        every { persistentState.advSettingForcePTModeId } returns -1
        every { persistentState.protocolTranslationType } returns true
        every { appConfig.newTunnelOptions(any(), any(), any()) } answers {
            val ptMode = thirdArg<AppConfig.ProtoTranslationMode>()
            mockk<AppConfig.TunnelOptions>(relaxed = true) {
                every { this@mockk.ptMode } returns ptMode
            }
        }
        stopKoin()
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
        serviceController = Robolectric.buildService(BraveVPNService::class.java)
        service = serviceController.create().get()
        try {
            val field = BraveVPNService::class.java.getDeclaredField("serializer")
            field.isAccessible = true
            (field.get(service) as? ExecutorCoroutineDispatcher)?.close()
        } catch (_: Exception) {
        }
        testSerializer = object : AbstractExecutorService() {
            @Volatile private var shutdown = false
            override fun shutdown() { shutdown = true }
            override fun shutdownNow(): MutableList<Runnable> {
                shutdown = true
                return mutableListOf()
            }
            override fun isShutdown(): Boolean = shutdown
            override fun isTerminated(): Boolean = shutdown
            override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = shutdown
            override fun execute(command: Runnable) = command.run()
        }.asCoroutineDispatcher()
        setField(service, "serializer", testSerializer)
        preResolveEventLogger(service)
        setField(service, "vpnAdapter", vpnAdapter)
    }

    @After
    fun tearDown() {
        injectedTestScope?.cancel()
        injectedTestScope = null
        try {
            service.vpnRestartChannel.close()
        } catch (_: Exception) {
        }
        testSerializer?.close()
        testSerializer = null
        // Cancel default vpnScope if still active so no background coroutines outlive Koin
        try {
            val scopeField = BraveVPNService::class.java.getDeclaredField("vpnScope")
            scopeField.isAccessible = true
            (scopeField.get(service) as? CoroutineScope)?.cancel()
        } catch (_: Exception) {
        }
        stopKoin()
        unmockkObject(IpRulesManager)
        unmockkObject(VpnController)
        Dispatchers.resetMain()
    }

    private fun preResolveEventLogger(target: BraveVPNService) {
        try {
            val field = BraveVPNService::class.java.getDeclaredField("eventLogger\$delegate")
            field.isAccessible = true
            (field.get(target) as Lazy<*>).value
        } catch (_: Exception) {
        }
    }

    private fun setField(target: Any, name: String, value: Any?) {
        val field = BraveVPNService::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    private fun mockNetProp(handle: Long): ConnectionMonitor.NetworkProperties {
        val nw = mockk<Network>(relaxed = true) {
            every { networkHandle } returns handle
        }
        val cap = mockk<NetworkCapabilities>(relaxed = true)
        val lp = mockk<LinkProperties>(relaxed = true)
        return ConnectionMonitor.NetworkProperties(nw, cap, lp, "WIFI", "test-ssid")
    }

    private fun makeUnderlyingNetworks(
        v4: List<ConnectionMonitor.NetworkProperties>,
        v6: List<ConnectionMonitor.NetworkProperties>,
        mtu: Int = 1500
    ): ConnectionMonitor.UnderlyingNetworks {
        return ConnectionMonitor.UnderlyingNetworks(
            ipv4Net = v4,
            ipv6Net = v6,
            vpnRoutes = Pair(v4.isNotEmpty(), v6.isNotEmpty()),
            useActive = false,
            minMtu = mtu,
            isActiveNetworkMetered = false,
            isActiveNetworkCellular = false,
            activeSsid = "test-ssid",
            lastUpdated = 1000L,
            dnsServers = emptyMap(),
            vpnLockdown = false,
            isActiveNetworkCaptive = false
        )
    }

    // --- Track 6A Tests ---

    @Test
    fun `handleIPProtoChanges notifies ConnectionMonitor and updates trigger and tunMode for all protocols`() = runTest {
        val mockMonitor = mockk<ConnectionMonitor>(relaxed = true)
        setField(service, "connectionMonitor", mockMonitor)

        val transitions = listOf(
            InternetProtocol.IPv46,   // Auto
            InternetProtocol.IPv4,    // leaving Auto -> IPv4
            InternetProtocol.IPv46,   // back to Auto
            InternetProtocol.IPv6,    // leaving Auto -> IPv6
            InternetProtocol.IPv46,   // back to Auto
            InternetProtocol.ALWAYSv46 // leaving Auto -> ALWAYSv46
        )

        transitions.forEachIndexed { idx, proto ->
            every { persistentState.internetProtocolType } returns proto.id
            every { appConfig.getInternetProtocol() } returns proto

            service.handleIPProtoChanges()

            assertEquals("ipProto: ${proto.id}", service.vpnRestartChannel.tryReceive().getOrNull()?.reason)
            verify(exactly = idx + 1) { mockMonitor.onUserPreferenceChanged() }
            verify(exactly = idx + 1) { vpnAdapter.setTunMode(any(), any(), any()) }
        }
    }

    @Test
    fun `onNetworkConnected in ALWAYSv46 refreshes tunMode to PTMODEFORCE when bound networks change without restart`() = runTest {
        every { persistentState.internetProtocolType } returns InternetProtocol.ALWAYSv46.id
        every { appConfig.getInternetProtocol() } returns InternetProtocol.ALWAYSv46
        every { persistentState.protocolTranslationType } returns true
        every { vpnAdapter.tunMtu() } returns 1500

        val v4Prop = mockNetProp(100L)
        val v6Prop = mockNetProp(200L)
        val dualStack = makeUnderlyingNetworks(listOf(v4Prop), listOf(v6Prop), mtu = 1500)
        val v6Only = makeUnderlyingNetworks(emptyList(), listOf(v6Prop), mtu = 1500)

        setField(service, "underlyingNetworks", dualStack)
        setField(service, "builderRoutes", Pair(true, true))

        service.onNetworkConnected(v6Only, forceRestart = false)

        val tunOptionsSlot = slot<AppConfig.TunnelOptions>()
        coVerify(exactly = 1) { vpnAdapter.setLinkMtu(1500) }
        verify(exactly = 1) {
            vpnAdapter.setTunMode(capture(tunOptionsSlot), any(), any())
        }
        assertEquals(AppConfig.ProtoTranslationMode.PTMODEFORCE, tunOptionsSlot.captured.ptMode)
        assertNull(service.vpnRestartChannel.tryReceive().getOrNull())
    }

    @Test
    fun `onNetworkConnected does not call setTunMode when bound networks are unchanged`() = runTest {
        every { persistentState.internetProtocolType } returns InternetProtocol.ALWAYSv46.id
        every { appConfig.getInternetProtocol() } returns InternetProtocol.ALWAYSv46
        every { persistentState.protocolTranslationType } returns true
        every { vpnAdapter.tunMtu() } returns 1500

        val v4Prop = mockNetProp(100L)
        val v6Prop = mockNetProp(200L)
        val dualStack1 = makeUnderlyingNetworks(listOf(v4Prop), listOf(v6Prop), mtu = 1500)
        val dualStack2 = makeUnderlyingNetworks(listOf(v4Prop), listOf(v6Prop), mtu = 1500)

        setField(service, "underlyingNetworks", dualStack1)
        setField(service, "builderRoutes", Pair(true, true))

        service.onNetworkConnected(dualStack2, forceRestart = false)

        coVerify(exactly = 1) { vpnAdapter.setLinkMtu(1500) }
        verify(exactly = 0) { vpnAdapter.setTunMode(any(), any(), any()) }
        assertNull(service.vpnRestartChannel.tryReceive().getOrNull())
    }

    // --- Track 6B Tests ---

    @Test
    fun `observeVpnRestartRequests does not trigger restart on cold start when trigger is null`() {
        val scheduler = TestCoroutineScheduler()
        val testScope = TestScope(StandardTestDispatcher(scheduler))
        injectedTestScope = testScope

        val spyService = spyk(service, recordPrivateCalls = true)
        preResolveEventLogger(spyService)
        setField(spyService, "vpnScope", testScope)
        coEvery { spyService.restartVpnWithNewAppConfig(any()) } just Runs

        spyService.observeVpnRestartRequests(clockMs = { scheduler.currentTime })
        testScope.runCurrent()
        testScope.advanceTimeBy(10_000)
        testScope.runCurrent()

        coVerify(exactly = 0) { spyService.restartVpnWithNewAppConfig(any()) }
        verify(exactly = 0) { eventLogger.logHigh(EventType.VPN_RESTART, any(), any(), any(), any()) }
    }

    @Test
    fun `observeVpnRestartRequests preserves trigger written before subscription after 3s debounce`() {
        val scheduler = TestCoroutineScheduler()
        val testScope = TestScope(StandardTestDispatcher(scheduler))
        injectedTestScope = testScope

        val spyService = spyk(service, recordPrivateCalls = true)
        preResolveEventLogger(spyService)
        setField(spyService, "vpnScope", testScope)
        coEvery { spyService.restartVpnWithNewAppConfig(any()) } just Runs

        spyService.requestVpnRestart("nwConnect;")
        spyService.observeVpnRestartRequests(clockMs = { scheduler.currentTime })
        testScope.runCurrent()

        testScope.advanceTimeBy(2_999)
        testScope.runCurrent()
        coVerify(exactly = 0) { spyService.restartVpnWithNewAppConfig(any()) }

        testScope.advanceTimeBy(2)
        testScope.runCurrent()
        coVerify(exactly = 1) { spyService.restartVpnWithNewAppConfig("nwConnect;") }
    }

    @Test
    fun `observeVpnRestartRequests debounces rapid toggles and emits only latest reason`() {
        val scheduler = TestCoroutineScheduler()
        val testScope = TestScope(StandardTestDispatcher(scheduler))
        injectedTestScope = testScope

        val spyService = spyk(service, recordPrivateCalls = true)
        preResolveEventLogger(spyService)
        setField(spyService, "vpnScope", testScope)
        coEvery { spyService.restartVpnWithNewAppConfig(any()) } just Runs

        spyService.observeVpnRestartRequests(clockMs = { scheduler.currentTime })
        testScope.runCurrent()

        spyService.requestVpnRestart("ipProto: 0")
        testScope.runCurrent()
        testScope.advanceTimeBy(1_500)
        testScope.runCurrent()

        spyService.requestVpnRestart("ipProto: 3")
        testScope.runCurrent()
        testScope.advanceTimeBy(2_999)
        testScope.runCurrent()
        coVerify(exactly = 0) { spyService.restartVpnWithNewAppConfig(any()) }

        testScope.advanceTimeBy(2)
        testScope.runCurrent()
        coVerify(exactly = 1) { spyService.restartVpnWithNewAppConfig("ipProto: 3") }
        coVerify(exactly = 0) { spyService.restartVpnWithNewAppConfig("ipProto: 0") }
    }
}
