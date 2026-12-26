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

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.service.quicksettings.Tile
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.MutableLiveData
import com.celzero.bravedns.ui.activity.AppLockActivity
import com.celzero.bravedns.ui.activity.MiscSettingsActivity
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowVpnService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BraveTileServiceTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private lateinit var persistentState: PersistentState
    private lateinit var vpnEnabledLiveData: MutableLiveData<Boolean>
    private lateinit var connectionStatusLiveData: MutableLiveData<BraveVPNService.State?>
    private var currentVpnState = VpnState(requested = false, on = false, connectionState = null)
    private lateinit var service: BraveTileService

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) {
            stopKoin()
        }
        vpnEnabledLiveData = MutableLiveData()
        connectionStatusLiveData = MutableLiveData()
        persistentState = mockk(relaxed = true)
        every { persistentState.vpnEnabledLiveData } returns vpnEnabledLiveData
        every { persistentState.biometricAuthType } returns MiscSettingsActivity.BioMetricType.OFF.action

        startKoin {
            modules(module {
                single { persistentState }
            })
        }

        mockkObject(VpnController)
        every { VpnController.connectionStatus } returns connectionStatusLiveData
        every { VpnController.state() } answers { currentVpnState }
        every { VpnController.isAlwaysOn(any()) } returns false
        every { VpnController.start(any(), any()) } returns true
        every { VpnController.stop(any(), any(), any()) } just Runs

        val uiModeManager =
            RuntimeEnvironment.getApplication().getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        Shadows.shadowOf(uiModeManager).setCurrentModeType(Configuration.UI_MODE_TYPE_NORMAL)
        ShadowVpnService.setPrepareResult(null)

        service = Robolectric.buildService(BraveTileService::class.java).create().get()
    }

    @After
    fun tearDown() {
        unmockkObject(VpnController)
        VpnController.onVpnDestroyed()
        stopKoin()
    }

    @Test
    fun `onStartListening sets STATE_INACTIVE before boot auto-start finishes`() {
        currentVpnState = VpnState(requested = true, on = false, connectionState = null)

        service.onStartListening()

        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)
    }

    @Test
    fun `connectionStatus NEW and WORKING update tile to STATE_ACTIVE without vpnEnabledLiveData`() {
        currentVpnState = VpnState(requested = true, on = false, connectionState = null)
        service.onStartListening()
        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)

        currentVpnState = VpnState(requested = true, on = false, connectionState = BraveVPNService.State.NEW)
        connectionStatusLiveData.postValue(BraveVPNService.State.NEW)
        assertEquals(Tile.STATE_ACTIVE, service.qsTile.state)

        currentVpnState = VpnState(requested = true, on = true, connectionState = BraveVPNService.State.WORKING)
        connectionStatusLiveData.postValue(BraveVPNService.State.WORKING)
        assertEquals(Tile.STATE_ACTIVE, service.qsTile.state)
    }

    @Test
    fun `paused state keeps tile in STATE_ACTIVE`() {
        currentVpnState = VpnState(requested = true, on = true, connectionState = BraveVPNService.State.PAUSED)

        service.onStartListening()

        assertEquals(Tile.STATE_ACTIVE, service.qsTile.state)
    }

    @Test
    fun `onStopListening removes both vpnEnabled and connectionStatus observers`() {
        currentVpnState = VpnState(requested = false, on = false, connectionState = null)
        service.onStartListening()
        assertTrue(vpnEnabledLiveData.hasObservers())
        assertTrue(connectionStatusLiveData.hasObservers())
        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)

        service.onStopListening()

        assertFalse(vpnEnabledLiveData.hasObservers())
        assertFalse(connectionStatusLiveData.hasObservers())

        currentVpnState = VpnState(requested = true, on = true, connectionState = BraveVPNService.State.WORKING)
        vpnEnabledLiveData.postValue(true)
        connectionStatusLiveData.postValue(BraveVPNService.State.WORKING)
        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)
    }

    @Test
    fun `onTileAdded seeds initial tile state immediately`() {
        currentVpnState = VpnState(requested = true, on = true, connectionState = BraveVPNService.State.WORKING)

        service.onTileAdded()

        assertEquals(Tile.STATE_ACTIVE, service.qsTile.state)
    }

    @Test
    fun `onClick starts VPN when activationRequested is true but tunnel is not active`() {
        currentVpnState = VpnState(requested = true, on = false, connectionState = null)
        ShadowVpnService.setPrepareResult(null)

        service.onClick()

        verify(exactly = 1) { VpnController.start(service, false) }
        verify(exactly = 0) { VpnController.stop(any(), any(), any()) }
    }

    @Test
    fun `onClick stops VPN when active and not always-on`() {
        currentVpnState = VpnState(requested = true, on = true, connectionState = BraveVPNService.State.WORKING)

        service.onClick()

        verify(exactly = 1) { VpnController.stop("tile", service, true) }
        verify(exactly = 0) { VpnController.start(any(), any()) }
    }

    @Test
    fun `onClick opens app instead of stopping when always-on is enabled`() {
        currentVpnState = VpnState(requested = true, on = true, connectionState = BraveVPNService.State.WORKING)
        every { VpnController.isAlwaysOn(service) } returns true

        service.onClick()

        verify(exactly = 0) { VpnController.stop(any(), any(), any()) }
        val started = Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertNotNull(started)
        assertEquals(AppLockActivity::class.java.name, started.component?.className)
    }

    @Test
    fun `onClick opens app without starting or stopping when app lock is enabled`() {
        currentVpnState = VpnState(requested = true, on = true, connectionState = BraveVPNService.State.WORKING)
        every { persistentState.biometricAuthType } returns MiscSettingsActivity.BioMetricType.IMMEDIATE.action

        service.onClick()

        verify(exactly = 0) { VpnController.stop(any(), any(), any()) }
        verify(exactly = 0) { VpnController.start(any(), any()) }
        val started = Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertNotNull(started)
        assertEquals(AppLockActivity::class.java.name, started.component?.className)
    }

    @Test
    fun `onClick opens app when VPN is inactive and permission is not prepared`() {
        currentVpnState = VpnState(requested = false, on = false, connectionState = null)
        ShadowVpnService.setPrepareResult(Intent("android.net.VpnService"))

        service.onClick()

        verify(exactly = 0) { VpnController.start(any(), any()) }
        verify(exactly = 0) { VpnController.stop(any(), any(), any()) }
        val started = Shadows.shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertNotNull(started)
        assertEquals(AppLockActivity::class.java.name, started.component?.className)
    }
}
