/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.celzero.bravedns.receiver

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ContextWrapper
import android.content.Intent
import android.widget.Toast
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.OrbotHelper
import com.celzero.bravedns.util.Utilities
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
class NotificationActionReceiverTest {

    private lateinit var app: Application
    private lateinit var receiverContext: ContextWrapper
    private lateinit var receiver: NotificationActionReceiver
    private lateinit var pendingResult: BroadcastReceiver.PendingResult

    private val appConfig: AppConfig = mockk(relaxed = true)
    private val orbotHelper: OrbotHelper = mockk(relaxed = true)
    private val rdb: RefreshDatabase = mockk(relaxed = true)
    private val persistentState: PersistentState = mockk(relaxed = true)

    @Before
    fun setUp() {
        stopKoin()
        ShadowToast.reset()
        app = RuntimeEnvironment.getApplication()
        receiverContext = ContextWrapper(app)
        pendingResult = mockk(relaxed = true)

        startKoin {
            modules(
                module {
                    single<Application> { app }
                    single { appConfig }
                    single { orbotHelper }
                    single { rdb }
                    single { persistentState }
                    // unconfined so receiver.io{} runs synchronously during tests
                    single<CoroutineScope> { CoroutineScope(Dispatchers.Unconfined) }
                }
            )
        }

        mockkObject(VpnController, RpnProxyManager)
        every { VpnController.isVpnLockdown() } returns false
        every { appConfig.isProxyEnabled() } returns false
        every { RpnProxyManager.isRpnActive() } returns false
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.DNS_FIREWALL

        receiver = spyk(NotificationActionReceiver())
        every { receiver.goAsync() } returns pendingResult
    }

    @After
    fun tearDown() {
        unmockkObject(VpnController, RpnProxyManager)
        stopKoin()
        ShadowToast.reset()
    }

    private fun actionIntent(action: String): Intent {
        return Intent().apply { putExtra(Constants.NOTIFICATION_ACTION, action) }
    }

    @Test
    fun `dns action switches to DNS mode when unlocked and no proxy or RPN is active`() {
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.DNS_FIREWALL

        receiver.onReceive(receiverContext, actionIntent(Constants.NOTIF_ACTION_DNS_VPN))

        verify(exactly = 1) { appConfig.changeBraveMode(AppConfig.BraveMode.DNS.mode) }
        verify(exactly = 1) { pendingResult.finish() }
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `dns action is a no-op when already in DNS mode`() {
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.DNS

        receiver.onReceive(receiverContext, actionIntent(Constants.NOTIF_ACTION_DNS_VPN))

        verify(exactly = 0) { appConfig.changeBraveMode(any()) }
        verify(exactly = 0) { pendingResult.finish() }
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `dns action rejects switch and shows toast when VPN lockdown is enabled`() {
        every { VpnController.isVpnLockdown() } returns true

        receiver.onReceive(receiverContext, actionIntent(Constants.NOTIF_ACTION_DNS_VPN))

        verify(exactly = 0) { appConfig.changeBraveMode(any()) }
        verify(exactly = 0) { pendingResult.finish() }
        assertEquals(
            app.getString(R.string.notif_dns_mode_lockdown_error),
            ShadowToast.getTextOfLatestToast()
        )
    }

    @Test
    fun `dns action rejects switch and shows toast when proxy is enabled`() {
        every { appConfig.isProxyEnabled() } returns true

        receiver.onReceive(receiverContext, actionIntent(Constants.NOTIF_ACTION_DNS_VPN))

        verify(exactly = 0) { appConfig.changeBraveMode(any()) }
        verify(exactly = 0) { pendingResult.finish() }
        assertEquals(
            app.getString(R.string.notif_dns_mode_proxy_error),
            ShadowToast.getTextOfLatestToast()
        )
    }

    @Test
    fun `dns action rejects switch and shows toast when RPN is active`() {
        every { RpnProxyManager.isRpnActive() } returns true

        receiver.onReceive(receiverContext, actionIntent(Constants.NOTIF_ACTION_DNS_VPN))

        verify(exactly = 0) { appConfig.changeBraveMode(any()) }
        verify(exactly = 0) { pendingResult.finish() }
        assertEquals(
            app.getString(R.string.notif_dns_mode_proxy_error),
            ShadowToast.getTextOfLatestToast()
        )
    }

    @Test
    fun `dns firewall action switches to DNS_FIREWALL mode when in DNS mode`() {
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.DNS

        receiver.onReceive(receiverContext, actionIntent(Constants.NOTIF_ACTION_DNS_FIREWALL_VPN))

        verify(exactly = 1) { appConfig.changeBraveMode(AppConfig.BraveMode.DNS_FIREWALL.mode) }
        verify(exactly = 1) { pendingResult.finish() }
    }

    @Test
    fun `dns firewall action is a no-op when already in DNS_FIREWALL mode`() {
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.DNS_FIREWALL

        receiver.onReceive(receiverContext, actionIntent(Constants.NOTIF_ACTION_DNS_FIREWALL_VPN))

        verify(exactly = 0) { appConfig.changeBraveMode(any()) }
        verify(exactly = 0) { pendingResult.finish() }
    }

    @Test
    fun `showToastUiCentered displays toast when given ContextWrapper wrapping Application`() {
        val message = "Receiver toast message"

        Utilities.showToastUiCentered(receiverContext, message, Toast.LENGTH_SHORT)

        assertEquals(message, ShadowToast.getTextOfLatestToast())
    }
}
