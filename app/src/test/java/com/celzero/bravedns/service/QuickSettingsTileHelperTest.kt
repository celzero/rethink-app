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
import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.service.quicksettings.TileService
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.celzero.bravedns.util.Utilities
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.stopKoin
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class QuickSettingsTileHelperTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private lateinit var context: Context

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) {
            stopKoin()
        }
        context = RuntimeEnvironment.getApplication()
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        Shadows.shadowOf(uiModeManager).setCurrentModeType(Configuration.UI_MODE_TYPE_NORMAL)
    }

    @After
    fun tearDown() {
        unmockkStatic(TileService::class)
        unmockkObject(Utilities)
        unmockkObject(QuickSettingsTileHelper)
        VpnController.onVpnDestroyed()
        if (GlobalContext.getOrNull() != null) {
            stopKoin()
        }
    }

    @Test
    fun `requestTileUpdate invokes TileService requestListeningState on non-TV API 24+`() {
        mockkStatic(TileService::class)
        mockkObject(Utilities)
        every { Utilities.isAtleastN() } returns true
        every { Utilities.isTvFlavour() } returns false
        every { TileService.requestListeningState(any(), any()) } just Runs

        QuickSettingsTileHelper.requestTileUpdate(context)

        verify(exactly = 1) {
            TileService.requestListeningState(
                context,
                ComponentName(context, BraveTileService::class.java)
            )
        }
    }

    @Test
    fun `requestTileUpdate skips when TV flavour is enabled`() {
        mockkStatic(TileService::class)
        mockkObject(Utilities)
        every { Utilities.isAtleastN() } returns true
        every { Utilities.isTvFlavour() } returns true
        every { TileService.requestListeningState(any(), any()) } just Runs

        QuickSettingsTileHelper.requestTileUpdate(context)

        verify(exactly = 0) { TileService.requestListeningState(any(), any()) }
    }

    @Test
    fun `requestTileUpdate skips when UiModeManager reports television`() {
        mockkStatic(TileService::class)
        mockkObject(Utilities)
        every { Utilities.isAtleastN() } returns true
        every { Utilities.isTvFlavour() } returns false
        every { TileService.requestListeningState(any(), any()) } just Runs

        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        Shadows.shadowOf(uiModeManager).setCurrentModeType(Configuration.UI_MODE_TYPE_TELEVISION)

        QuickSettingsTileHelper.requestTileUpdate(context)

        verify(exactly = 0) { TileService.requestListeningState(any(), any()) }
    }

    @Test
    fun `requestTileUpdate skips below API 24`() {
        mockkStatic(TileService::class)
        mockkObject(Utilities)
        every { Utilities.isAtleastN() } returns false
        every { TileService.requestListeningState(any(), any()) } just Runs

        QuickSettingsTileHelper.requestTileUpdate(context)

        verify(exactly = 0) { TileService.requestListeningState(any(), any()) }
    }

    @Test
    fun `VpnController connectionState transitions push tile updates without spamming identical state`() {
        mockkObject(QuickSettingsTileHelper)
        every { QuickSettingsTileHelper.requestTileUpdate(any()) } just Runs

        val mockService = mockk<BraveVPNService>(relaxed = true)
        every { mockService.applicationContext } returns context
        VpnController.onVpnCreated(mockService)

        VpnController.onConnectionStateChanged(BraveVPNService.State.NEW)
        VpnController.onConnectionStateChanged(BraveVPNService.State.WORKING)
        VpnController.onConnectionStateChanged(BraveVPNService.State.WORKING)
        VpnController.onConnectionStateChanged(null)

        verify(exactly = 3) { QuickSettingsTileHelper.requestTileUpdate(context) }
    }

    @Test
    fun `VpnController onVpnDestroyed requests tile update and clears state without Koin`() {
        mockkObject(QuickSettingsTileHelper)
        every { QuickSettingsTileHelper.requestTileUpdate(any()) } just Runs

        val mockService = mockk<BraveVPNService>(relaxed = true)
        every { mockService.applicationContext } returns context
        VpnController.onVpnCreated(mockService)
        VpnController.onConnectionStateChanged(BraveVPNService.State.WORKING)

        // Koin is intentionally not started here to mirror test teardown ordering.
        VpnController.onVpnDestroyed()

        verify(exactly = 2) { QuickSettingsTileHelper.requestTileUpdate(context) }
        assertNull(VpnController.connectionStatus.value)
    }

    @Test
    fun `VpnController stop requests tile update even when vpnState was already null`() {
        mockkObject(QuickSettingsTileHelper)
        every { QuickSettingsTileHelper.requestTileUpdate(any()) } just Runs

        val mockService = mockk<BraveVPNService>(relaxed = true)
        every { mockService.applicationContext } returns context
        every { mockService.signalStopService(any(), any()) } just Runs
        VpnController.onVpnCreated(mockService)

        VpnController.stop("tile", context)

        verify(exactly = 1) { QuickSettingsTileHelper.requestTileUpdate(context) }
        verify(exactly = 1) { mockService.signalStopService("tile", true) }
    }
}
