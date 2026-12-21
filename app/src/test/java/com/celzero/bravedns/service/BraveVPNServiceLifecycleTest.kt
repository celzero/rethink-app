package com.celzero.bravedns.service

import android.content.Intent
import androidx.work.testing.WorkManagerTestInitHelper
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.shadows.LenientResourcesShadow
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.util.OrbotHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
        try {
            val svc = serviceController.get()
            val scopeField = BraveVPNService::class.java.getDeclaredField("vpnScope")
            scopeField.isAccessible = true
            val scope = scopeField.get(svc) as? CoroutineScope
            runBlocking { scope?.coroutineContext?.get(Job)?.cancelAndJoin() }
        } catch (_: Exception) {
        }
        stopKoin()
        unmockkObject(IpRulesManager)
        unmockkObject(VpnController)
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
}
