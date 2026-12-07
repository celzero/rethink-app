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
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.shadows.LenientResourcesShadow
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.OrbotHelper
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
import org.koin.test.KoinTest
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.util.concurrent.TimeUnit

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
    private val vpnAdapter = mockk<GoVpnAdapter>(relaxed = true)
    private var injectedTestScope: TestScope? = null

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        WorkManagerTestInitHelper.initializeTestWorkManager(RuntimeEnvironment.getApplication())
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
        setField(service, "serializer", UnconfinedTestDispatcher())
        preResolveEventLogger(service)
        setField(service, "vpnAdapter", vpnAdapter)
    }

    @After
    fun tearDown() {
        injectedTestScope?.cancel()
        injectedTestScope = null
        // Cancel default vpnScope and wait for all IO coroutines to finish before stopping Koin
        try {
            val scopeField = BraveVPNService::class.java.getDeclaredField("vpnScope")
            scopeField.isAccessible = true
            val scope = scopeField.get(service) as? CoroutineScope
            runBlocking { scope?.coroutineContext?.get(Job)?.cancelAndJoin() }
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

            assertEquals("ipProto: ${proto.id}", service.vpnRestartTrigger.value?.reason)
            verify(exactly = idx + 1) { mockMonitor.onUserPreferenceChanged() }
            verify(exactly = idx + 1) { vpnAdapter.setTunMode(any()) }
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
            vpnAdapter.setTunMode(capture(tunOptionsSlot))
        }
        assertEquals(AppConfig.ProtoTranslationMode.PTMODEFORCE, tunOptionsSlot.captured.ptMode)
        assertNull(service.vpnRestartTrigger.value)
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
        verify(exactly = 0) { vpnAdapter.setTunMode(any()) }
        assertNull(service.vpnRestartTrigger.value)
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

        spyService.observeVpnRestartRequests()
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
        spyService.observeVpnRestartRequests()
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

        spyService.observeVpnRestartRequests()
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

    // --- Track 8D Part 1 Tests ---

    @Test
    fun `observeVpnRestartRequests triggers twice for consecutive identical reasons separated by debounce window`() {
        val scheduler = TestCoroutineScheduler()
        val testScope = TestScope(StandardTestDispatcher(scheduler))
        injectedTestScope = testScope

        val spyService = spyk(service, recordPrivateCalls = true)
        preResolveEventLogger(spyService)
        setField(spyService, "vpnScope", testScope)
        coEvery { spyService.restartVpnWithNewAppConfig(any()) } just Runs

        spyService.observeVpnRestartRequests()
        testScope.runCurrent()

        spyService.requestVpnRestart("dnsProxy: 1")
        testScope.runCurrent()
        testScope.advanceTimeBy(3_001)
        testScope.runCurrent()

        spyService.requestVpnRestart("dnsProxy: 1")
        testScope.runCurrent()
        testScope.advanceTimeBy(3_001)
        testScope.runCurrent()

        coVerify(exactly = 2) { spyService.restartVpnWithNewAppConfig("dnsProxy: 1") }
    }

    @Test
    fun `maybeNetworkStall emits once per 10s bucket and emits again in next bucket`() = runTest {
        mockkObject(TunFlowManager)
        try {
            every { TunFlowManager.getLastRxTrafficTime() } returns 0L
            ShadowSystemClock.advanceBy(40_000, TimeUnit.MILLISECONDS)

            service.maybeNetworkStall()
            val firstReq = service.vpnRestartTrigger.value
            assertEquals(1L, firstReq?.seq)

            // Same 10s bucket: should not emit a new RestartRequest
            service.maybeNetworkStall()
            assertEquals(1L, service.vpnRestartTrigger.value?.seq)

            // Advance into next 10s bucket: should emit a new RestartRequest
            ShadowSystemClock.advanceBy(10_000, TimeUnit.MILLISECONDS)
            service.maybeNetworkStall()
            val secondReq = service.vpnRestartTrigger.value
            assertEquals(2L, secondReq?.seq)
        } finally {
            unmockkObject(TunFlowManager)
        }
    }

    // --- Track 8D Part 2 Tests ---

    @Test
    fun `startOrUpdateVpnOnStartCommand awaits rdb refresh before restartVpn and connectionMonitor onVpnStart`() = runTest {
        val spyService = spyk(service, recordPrivateCalls = true)
        preResolveEventLogger(spyService)
        val mockMonitor = mockk<ConnectionMonitor>(relaxed = true)
        val mockLifecycleObserver = mockk<NetworkLifecycleObserver>(relaxed = true)
        every { mockLifecycleObserver.start() } returns true
        setField(spyService, "connectionMonitor", mockMonitor)
        setField(spyService, "networkLifecycleObserver", mockLifecycleObserver)

        mockkObject(GlobalProxyHandler)
        try {
            every { GlobalProxyHandler.start(any()) } just Runs
            every { spyService["startOrbotAsyncIfNeeded"]() } returns Unit
            coEvery { spyService["observeChanges"]() } returns Unit
            coEvery { spyService.restartVpn(any(), any(), any()) } returns true
            every { spyService.observeVpnRestartRequests() } just Runs

            val refreshCallbackSlot = slot<suspend () -> Unit>()
            coEvery { rdb.refresh(any(), capture(refreshCallbackSlot)) } just Runs

            val job = launch { spyService.startOrUpdateVpnOnStartCommand() }
            runCurrent()

            assertTrue(refreshCallbackSlot.isCaptured)
            coVerify(exactly = 0) { spyService.restartVpn(any(), any(), any()) }
            coVerify(exactly = 0) { mockMonitor.onVpnStart(any()) }

            refreshCallbackSlot.captured.invoke()
            job.join()

            coVerifyOrder {
                rdb.refresh(RefreshDatabase.ACTION_REFRESH_AUTO, any())
                spyService.restartVpn(any(), any(), "startVpn")
                spyService.observeVpnRestartRequests()
                mockMonitor.onVpnStart(any())
            }
            assertTrue(spyService.isVpnInitialized)
        } finally {
            unmockkObject(GlobalProxyHandler)
        }
    }

    @Test
    fun `concurrent startOrUpdateVpnOnStartCommand runs cold start once and second caller updates tun`() = runTest {
        val spyService = spyk(service, recordPrivateCalls = true)
        preResolveEventLogger(spyService)
        val mockMonitor = mockk<ConnectionMonitor>(relaxed = true)
        val mockLifecycleObserver = mockk<NetworkLifecycleObserver>(relaxed = true)
        every { mockLifecycleObserver.start() } returns true
        setField(spyService, "connectionMonitor", mockMonitor)
        setField(spyService, "networkLifecycleObserver", mockLifecycleObserver)

        mockkObject(GlobalProxyHandler)
        try {
            every { GlobalProxyHandler.start(any()) } just Runs
            every { spyService["startOrbotAsyncIfNeeded"]() } returns Unit
            coEvery { spyService["observeChanges"]() } returns Unit
            coEvery { spyService.restartVpn(any(), any(), any()) } returns true
            coEvery { spyService.updateTun(any()) } just Runs
            every { spyService.observeVpnRestartRequests() } just Runs
            every { spyService.signalStopService(any(), any()) } just Runs

            val refreshCallbackSlot = slot<suspend () -> Unit>()
            coEvery { rdb.refresh(any(), capture(refreshCallbackSlot)) } just Runs

            val job1 = launch { spyService.startOrUpdateVpnOnStartCommand() }
            val job2 = launch { spyService.startOrUpdateVpnOnStartCommand() }
            runCurrent()

            coVerify(exactly = 1) { rdb.refresh(any(), any()) }
            coVerify(exactly = 0) { spyService.restartVpn(any(), any(), any()) }
            coVerify(exactly = 0) { spyService.updateTun(any()) }

            refreshCallbackSlot.captured.invoke()
            job1.join()
            job2.join()

            coVerify(exactly = 1) { rdb.refresh(any(), any()) }
            coVerify(exactly = 1) { spyService.restartVpn(any(), any(), "startVpn") }
            verify(exactly = 1) { spyService.observeVpnRestartRequests() }
            coVerify(exactly = 1) { mockMonitor.onVpnStart(any()) }
            coVerify(exactly = 1) { spyService.updateTun(any()) }
            coVerifyOrder {
                spyService.restartVpn(any(), any(), "startVpn")
                spyService.updateTun(any())
            }
            verify(exactly = 0) { spyService.signalStopService(any(), any()) }
        } finally {
            unmockkObject(GlobalProxyHandler)
        }
    }

    // --- Track 9 Follow-Up Tests ---

    @Test
    fun `startOrUpdateVpnOnStartCommand bails out when restartVpn returns false`() = runTest {
        val spyService = spyk(service, recordPrivateCalls = true)
        preResolveEventLogger(spyService)
        val mockMonitor = mockk<ConnectionMonitor>(relaxed = true)
        val mockLifecycleObserver = mockk<NetworkLifecycleObserver>(relaxed = true)
        setField(spyService, "connectionMonitor", mockMonitor)
        setField(spyService, "networkLifecycleObserver", mockLifecycleObserver)

        mockkObject(GlobalProxyHandler)
        try {
            every { GlobalProxyHandler.start(any()) } just Runs
            every { spyService["startOrbotAsyncIfNeeded"]() } returns Unit
            coEvery { spyService["observeChanges"]() } returns Unit
            every { spyService.observeVpnRestartRequests() } just Runs
            coEvery { spyService.restartVpn(any(), any(), any()) } returns false
            coEvery { rdb.refresh(any(), any()) } coAnswers { secondArg<suspend () -> Unit>().invoke() }

            spyService.startOrUpdateVpnOnStartCommand()

            assertFalse(spyService.isVpnInitialized)
            coVerify(exactly = 1) { rdb.refresh(RefreshDatabase.ACTION_REFRESH_AUTO, any()) }
            coVerify(exactly = 1) { spyService.restartVpn(any(), any(), "startVpn") }
            verify(exactly = 0) { spyService.observeVpnRestartRequests() }
            verify(exactly = 0) { GlobalProxyHandler.start(any()) }
            coVerify(exactly = 0) { mockMonitor.onVpnStart(any()) }
            verify(exactly = 0) { mockLifecycleObserver.start() }
            verify(exactly = 0) { eventLogger.logLow(EventType.VPN_START, any(), any()) }
        } finally {
            unmockkObject(GlobalProxyHandler)
        }
    }

    @Test
    fun `startOrUpdateVpnOnStartCommand retries cold start on next call after restartVpn failure`() = runTest {
        val spyService = spyk(service, recordPrivateCalls = true)
        preResolveEventLogger(spyService)
        val mockMonitor = mockk<ConnectionMonitor>(relaxed = true)
        val mockLifecycleObserver = mockk<NetworkLifecycleObserver>(relaxed = true)
        every { mockLifecycleObserver.start() } returns true
        setField(spyService, "connectionMonitor", mockMonitor)
        setField(spyService, "networkLifecycleObserver", mockLifecycleObserver)

        mockkObject(GlobalProxyHandler)
        try {
            every { GlobalProxyHandler.start(any()) } just Runs
            every { spyService["startOrbotAsyncIfNeeded"]() } returns Unit
            coEvery { spyService["observeChanges"]() } returns Unit
            every { spyService.observeVpnRestartRequests() } just Runs
            coEvery { spyService.restartVpn(any(), any(), any()) } returnsMany listOf(false, true)
            coEvery { spyService.updateTun(any()) } just Runs
            coEvery { rdb.refresh(any(), any()) } coAnswers { secondArg<suspend () -> Unit>().invoke() }

            spyService.startOrUpdateVpnOnStartCommand()
            assertFalse(spyService.isVpnInitialized)
            coVerify(exactly = 0) { mockMonitor.onVpnStart(any()) }

            spyService.startOrUpdateVpnOnStartCommand()
            assertTrue(spyService.isVpnInitialized)
            coVerify(exactly = 2) { rdb.refresh(RefreshDatabase.ACTION_REFRESH_AUTO, any()) }
            coVerify(exactly = 2) { spyService.restartVpn(any(), any(), "startVpn") }
            coVerify(exactly = 0) { spyService.updateTun(any()) }
            verify(exactly = 1) { spyService.observeVpnRestartRequests() }
            coVerify(exactly = 1) { mockMonitor.onVpnStart(any()) }
            verify(exactly = 1) { mockLifecycleObserver.start() }
        } finally {
            unmockkObject(GlobalProxyHandler)
        }
    }

    @Test
    fun `concurrent startOrUpdateVpnOnStartCommand lets second caller retry cold start when first restartVpn fails`() = runTest {
        val spyService = spyk(service, recordPrivateCalls = true)
        preResolveEventLogger(spyService)
        val mockMonitor = mockk<ConnectionMonitor>(relaxed = true)
        val mockLifecycleObserver = mockk<NetworkLifecycleObserver>(relaxed = true)
        every { mockLifecycleObserver.start() } returns true
        setField(spyService, "connectionMonitor", mockMonitor)
        setField(spyService, "networkLifecycleObserver", mockLifecycleObserver)

        mockkObject(GlobalProxyHandler)
        try {
            every { GlobalProxyHandler.start(any()) } just Runs
            every { spyService["startOrbotAsyncIfNeeded"]() } returns Unit
            coEvery { spyService["observeChanges"]() } returns Unit
            every { spyService.observeVpnRestartRequests() } just Runs
            coEvery { spyService.restartVpn(any(), any(), any()) } returnsMany listOf(false, true)
            coEvery { spyService.updateTun(any()) } just Runs

            val refreshCallbackSlot = slot<suspend () -> Unit>()
            var refreshCount = 0
            coEvery { rdb.refresh(any(), any()) } coAnswers {
                refreshCount++
                val callback = secondArg<suspend () -> Unit>()
                if (refreshCount == 1) {
                    refreshCallbackSlot.captured = callback
                } else {
                    callback.invoke()
                }
            }

            val job1 = launch { spyService.startOrUpdateVpnOnStartCommand() }
            val job2 = launch { spyService.startOrUpdateVpnOnStartCommand() }
            runCurrent()

            coVerify(exactly = 1) { rdb.refresh(any(), any()) }
            assertTrue(refreshCallbackSlot.isCaptured)

            refreshCallbackSlot.captured.invoke()
            job1.join()
            job2.join()

            assertTrue(spyService.isVpnInitialized)
            coVerify(exactly = 2) { rdb.refresh(RefreshDatabase.ACTION_REFRESH_AUTO, any()) }
            coVerify(exactly = 2) { spyService.restartVpn(any(), any(), "startVpn") }
            coVerify(exactly = 0) { spyService.updateTun(any()) }
            verify(exactly = 1) { spyService.observeVpnRestartRequests() }
            coVerify(exactly = 1) { mockMonitor.onVpnStart(any()) }
        } finally {
            unmockkObject(GlobalProxyHandler)
        }
    }
}
