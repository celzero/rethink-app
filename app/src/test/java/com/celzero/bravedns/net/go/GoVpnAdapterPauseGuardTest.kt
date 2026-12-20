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
package com.celzero.bravedns.net.go

import android.content.Context
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.CountryConfig
import com.celzero.bravedns.database.WgConfigFilesImmutable
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager.ID_WG_BASE
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.wireguard.Config as WgConfig
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.Proxies
import com.celzero.firestack.backend.Proxy
import com.celzero.firestack.backend.Rpn
import com.celzero.firestack.backend.RpnProxy
import com.celzero.firestack.backend.Server
import com.celzero.firestack.intra.Tunnel
import io.mockk.Runs
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.objenesis.ObjenesisStd
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Verifies M25.3a idempotent pause guards in [GoVpnAdapter.pauseAndResumeProxies]:
 * already-paused (`Backend.TPU`) WireGuard and RPN proxies must not be re-paused on repeated
 * refresh passes, while active (`Backend.TOK`/`Backend.TUP`) proxies still pause and paused
 * proxies still resume when conditions are satisfied.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class GoVpnAdapterPauseGuardTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val dispatcher = StandardTestDispatcher()
    private val homeSsidStorage = """[{"name":"HomeWifi","type":"equal_exact"}]"""

    private lateinit var context: Context
    private lateinit var persistentState: PersistentState
    private lateinit var appConfig: AppConfig
    private lateinit var connTracker: ConnectionTrackerRepository
    private lateinit var eventLogger: EventLogger

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        context = RuntimeEnvironment.getApplication()
        persistentState = mockk(relaxed = true)
        appConfig = mockk(relaxed = true)
        connTracker = mockk(relaxed = true)
        eventLogger = mockk(relaxed = true)

        every { persistentState.wgTaskerAutomationEnabled } returns false
        every { eventLogger.log(any(), any(), any(), any(), any(), any()) } just Runs
        mockkObject(WireguardManager)
        mockkObject(RpnProxyManager)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkAll()
        clearAllMocks()
    }

    private fun newAdapter(tunnel: Tunnel): GoVpnAdapter {
        val adapter = ObjenesisStd().newInstance(GoVpnAdapter::class.java)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        GoVpnAdapter::class.java.getDeclaredField("persistentState\$delegate").apply {
            isAccessible = true
            set(adapter, lazy { persistentState })
        }
        GoVpnAdapter::class.java.getDeclaredField("appConfig\$delegate").apply {
            isAccessible = true
            set(adapter, lazy { appConfig })
        }
        GoVpnAdapter::class.java.getDeclaredField("connTrackerDb\$delegate").apply {
            isAccessible = true
            set(adapter, lazy { connTracker })
        }
        GoVpnAdapter::class.java.getDeclaredField("eventLogger\$delegate").apply {
            isAccessible = true
            set(adapter, lazy { eventLogger })
        }
        GoVpnAdapter::class.java.getDeclaredField("context").apply {
            isAccessible = true
            set(adapter, context)
        }
        GoVpnAdapter::class.java.getDeclaredField("externalScope").apply {
            isAccessible = true
            set(adapter, scope)
        }
        GoVpnAdapter::class.java.getDeclaredField("tunnel").apply {
            isAccessible = true
            set(adapter, tunnel)
        }
        GoVpnAdapter::class.java.getDeclaredField("remoteServices").apply {
            isAccessible = true
            set(adapter, mutableMapOf<GoVpnAdapter.RemoteServiceType, Server>())
        }
        return adapter
    }

    private fun setupWgMocks(
        wgId: Int,
        proxyStatus: Int,
        useOnlyOnMetered: Boolean = false,
        ssidEnabled: Boolean = false,
        ssids: String = "",
        ssidMatches: Boolean = false
    ): Pair<GoVpnAdapter, Pair<WgConfig, Proxy>> {
        val proxy = mockk<Proxy>(relaxed = true)
        every { proxy.status() } returns proxyStatus
        every { proxy.pause() } returns true
        every { proxy.resume() } returns true

        val proxies = mockk<Proxies>(relaxed = true)
        every { proxies.getProxy(ID_WG_BASE + wgId) } returns proxy

        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.proxies } returns proxies

        val config = mockk<WgConfig>(relaxed = true)
        every { config.getId() } returns wgId

        val wgFiles =
            WgConfigFilesImmutable(
                id = wgId,
                name = "wg$wgId",
                configPath = "",
                serverResponse = "",
                isActive = true,
                isCatchAll = false,
                isLockdown = false,
                oneWireGuard = false,
                useOnlyOnMetered = useOnlyOnMetered,
                isDeletable = true,
                ssidEnabled = ssidEnabled,
                ssids = ssids,
                isSplitProxy = false
            )

        every { WireguardManager.getConfigFilesById(wgId) } returns wgFiles
        every { WireguardManager.matchesSsidList(any(), any()) } returns ssidMatches

        every { RpnProxyManager.isRpnActive() } returns false

        return Pair(newAdapter(tunnel), Pair(config, proxy))
    }

    private fun setupRpnMocks(
        key: String,
        proxyStatus: Int
    ): Pair<GoVpnAdapter, Proxy> {
        val rpnWin = mockk<RpnProxy>(relaxed = true)
        val proxy = mockk<Proxy>(relaxed = true)
        every { proxy.status() } returns proxyStatus
        every { proxy.pause() } returns true
        every { proxy.resume() } returns true
        every { rpnWin.get(key) } returns proxy

        val rpn = mockk<Rpn>(relaxed = true)
        every { rpn.win() } returns rpnWin

        val proxies = mockk<Proxies>(relaxed = true)
        every { proxies.rpn() } returns rpn

        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.proxies } returns proxies

        every { RpnProxyManager.isRpnActive() } returns true
        every { RpnProxyManager.matchesSsidList(any(), any()) } answers {
            secondArg<String>() == "HomeWifi"
        }

        return Pair(newAdapter(tunnel), proxy)
    }

    @Test
    fun `wg mobile-only does not re-pause TPU but pauses TOK and TUP and resumes TPU on mobile`() =
        runTest {
            // Already paused on Wi-Fi -> must NOT call pause().
            val (tpuAdapter, tpuPair) = setupWgMocks(1, Backend.TPU, useOnlyOnMetered = true)
            tpuAdapter.pauseAndResumeProxies(listOf(tpuPair.first), emptySet(), isMobileActive = false, ssid = "HomeWifi")
            verify(exactly = 0) { tpuPair.second.pause() }

            // Active TOK on Wi-Fi -> MUST call pause().
            val (tokAdapter, tokPair) = setupWgMocks(2, Backend.TOK, useOnlyOnMetered = true)
            tokAdapter.pauseAndResumeProxies(listOf(tokPair.first), emptySet(), isMobileActive = false, ssid = "HomeWifi")
            verify(exactly = 1) { tokPair.second.pause() }

            // Active TUP on Wi-Fi -> MUST call pause().
            val (tupAdapter, tupPair) = setupWgMocks(3, Backend.TUP, useOnlyOnMetered = true)
            tupAdapter.pauseAndResumeProxies(listOf(tupPair.first), emptySet(), isMobileActive = false, ssid = "HomeWifi")
            verify(exactly = 1) { tupPair.second.pause() }

            // Paused TPU on mobile -> MUST call resume().
            val (resumeAdapter, resumePair) = setupWgMocks(4, Backend.TPU, useOnlyOnMetered = true)
            resumeAdapter.pauseAndResumeProxies(listOf(resumePair.first), emptySet(), isMobileActive = true, ssid = "")
            verify(exactly = 1) { resumePair.second.resume() }
        }

    @Test
    fun `wg ssid-only does not re-pause TPU on mismatch but pauses TOK and resumes TPU on match`() =
        runTest {
            val (tpuAdapter, tpuPair) =
                setupWgMocks(1, Backend.TPU, ssidEnabled = true, ssids = homeSsidStorage, ssidMatches = false)
            tpuAdapter.pauseAndResumeProxies(listOf(tpuPair.first), emptySet(), isMobileActive = false, ssid = "OtherWifi")
            verify(exactly = 0) { tpuPair.second.pause() }

            val (tokAdapter, tokPair) =
                setupWgMocks(2, Backend.TOK, ssidEnabled = true, ssids = homeSsidStorage, ssidMatches = false)
            tokAdapter.pauseAndResumeProxies(listOf(tokPair.first), emptySet(), isMobileActive = false, ssid = "OtherWifi")
            verify(exactly = 1) { tokPair.second.pause() }

            val (resumeAdapter, resumePair) =
                setupWgMocks(3, Backend.TPU, ssidEnabled = true, ssids = homeSsidStorage, ssidMatches = true)
            resumeAdapter.pauseAndResumeProxies(listOf(resumePair.first), emptySet(), isMobileActive = false, ssid = "HomeWifi")
            verify(exactly = 1) { resumePair.second.resume() }
        }

    @Test
    fun `rpn mobile-only and ssid-only do not re-pause TPU but pause active and resume matching`() =
        runTest {
            val mobileCfg =
                CountryConfig(id = "us-1", cc = "US", key = "us-key", mobileOnly = true)
            val ssidCfg =
                CountryConfig(id = "de-1", cc = "DE", key = "de-key", ssidBased = true, ssids = homeSsidStorage)

            // RPN mobile-only: TPU stays paused without re-pause.
            val (rpnTpuMobileAdapter, rpnTpuMobile) = setupRpnMocks("us-key", Backend.TPU)
            rpnTpuMobileAdapter.pauseAndResumeProxies(emptyList(), setOf(mobileCfg), isMobileActive = false, ssid = "HomeWifi")
            verify(exactly = 0) { rpnTpuMobile.pause() }

            // RPN mobile-only: TOK pauses on Wi-Fi.
            val (rpnTokMobileAdapter, rpnTokMobile) = setupRpnMocks("us-key", Backend.TOK)
            rpnTokMobileAdapter.pauseAndResumeProxies(emptyList(), setOf(mobileCfg), isMobileActive = false, ssid = "HomeWifi")
            verify(exactly = 1) { rpnTokMobile.pause() }

            // RPN mobile-only: TPU resumes on mobile.
            val (rpnResumeMobileAdapter, rpnResumeMobile) = setupRpnMocks("us-key", Backend.TPU)
            rpnResumeMobileAdapter.pauseAndResumeProxies(emptyList(), setOf(mobileCfg), isMobileActive = true, ssid = "")
            verify(exactly = 1) { rpnResumeMobile.resume() }

            // RPN ssid-only: TPU on mismatch is not re-paused.
            val (rpnTpuSsidAdapter, rpnTpuSsid) = setupRpnMocks("de-key", Backend.TPU)
            rpnTpuSsidAdapter.pauseAndResumeProxies(emptyList(), setOf(ssidCfg), isMobileActive = false, ssid = "OtherWifi")
            verify(exactly = 0) { rpnTpuSsid.pause() }

            // RPN ssid-only: TUP on mismatch pauses.
            val (rpnTupSsidAdapter, rpnTupSsid) = setupRpnMocks("de-key", Backend.TUP)
            rpnTupSsidAdapter.pauseAndResumeProxies(emptyList(), setOf(ssidCfg), isMobileActive = false, ssid = "OtherWifi")
            verify(exactly = 1) { rpnTupSsid.pause() }

            // RPN ssid-only: TPU on matching SSID resumes.
            val (rpnResumeSsidAdapter, rpnResumeSsid) = setupRpnMocks("de-key", Backend.TPU)
            rpnResumeSsidAdapter.pauseAndResumeProxies(emptyList(), setOf(ssidCfg), isMobileActive = false, ssid = "HomeWifi")
            verify(exactly = 1) { rpnResumeSsid.resume() }
        }
}
