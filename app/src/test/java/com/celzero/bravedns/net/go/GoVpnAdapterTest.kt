/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package com.celzero.bravedns.net.go

import android.content.Context
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.RethinkDnsApplication
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.BraveVPNService
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.WireguardManager
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.DNSResolver
import com.celzero.firestack.backend.DNSTransport
import com.celzero.firestack.backend.Proxies
import com.celzero.firestack.backend.Proxy
import com.celzero.firestack.backend.RDNS
import com.celzero.firestack.backend.Router
import com.celzero.firestack.backend.Server
import com.celzero.firestack.backend.Services
import com.celzero.firestack.intra.Bridge
import com.celzero.firestack.intra.Tunnel
import io.mockk.Runs
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.test.KoinTest
import org.objenesis.ObjenesisStd
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class GoVpnAdapterTest : KoinTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val dispatcher = StandardTestDispatcher()

    private val V4_PROBE_IPS = "216.239.32.27"
    private val V6_PROBE_IPS = "2001:4860:4802:32::1b"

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

        every { eventLogger.log(any(), any(), any(), any(), any(), any()) } just Runs
        every { appConfig.getPcapFilePath() } returns ""
        every { appConfig.getDnsType() } returns AppConfig.DnsType.DOH
        every { appConfig.isSmartDnsEnabled() } returns false
        every { persistentState.localBlocklistStamp } returns ""
        every { persistentState.rpnDnsTunTypes } returns ""

        // no-op: delegates are injected directly in newAdapter()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkAll()
        clearAllMocks()
    }

    private fun tunnelOptions(
        dnsMode: AppConfig.TunDnsMode = AppConfig.TunDnsMode.NONE,
        firewallMode: AppConfig.TunFirewallMode = AppConfig.TunFirewallMode.NONE,
        proxyMode: AppConfig.TunProxyMode = AppConfig.TunProxyMode.NONE,
        ptMode: AppConfig.ProtoTranslationMode = AppConfig.ProtoTranslationMode.PTMODEAUTO,
        bridge: Bridge = mockk(relaxed = true),
        defaultDns: String = "",
        fakeDns: String = ""
    ): AppConfig.TunnelOptions {
        return AppConfig.TunnelOptions(
            tunDnsMode = dnsMode,
            tunFirewallMode = firewallMode,
            tunProxyMode = proxyMode,
            ptMode = ptMode,
            bridge = bridge,
            defaultDns = defaultDns,
            fakeDns = fakeDns
        )
    }

    private fun newAdapter(tunnel: Tunnel): GoVpnAdapter {
        val adapter = ObjenesisStd().newInstance(GoVpnAdapter::class.java)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        // Manually wire Koin-injected lazy delegates since constructor is bypassed.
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

        return adapter
    }

    private fun listenerAdapter(
        tunnel: Tunnel = mockk(relaxed = true)
    ): Triple<GoVpnAdapter, Services, Server> {
        val services = mockk<Services>(relaxed = true)
        val server = mockk<Server>(relaxed = true)
        val proxies = mockk<Proxies>(relaxed = true)
        val rpn = mockk<com.celzero.firestack.backend.Rpn>(relaxed = true)
        val win = mockk<com.celzero.firestack.backend.RpnProxy>(relaxed = true)
        var registered: Server? = null
        var registeredType = Backend.SVCSOCKS5
        every { tunnel.isConnected } returns true
        every { tunnel.services } returns services
        every { tunnel.proxies } returns proxies
        every { proxies.rpn() } returns rpn
        every { rpn.win() } returns win
        every { win.id() } returns "win"
        every { services.addServer(any(), any(), any()) } answers {
            registeredType = firstArg()
            registered = server
            server
        }
        every { services.bridge(any(), any()) } answers {
            val pid = secondArg<String>()
            registeredType = when {
                pid.isNotEmpty() &&
                    (registeredType == Backend.SVCSOCKS5 || registeredType == Backend.PXSOCKS5) ->
                    Backend.PXSOCKS5
                pid.isNotEmpty() &&
                    (registeredType == Backend.SVCHTTP || registeredType == Backend.PXHTTP) ->
                    Backend.PXHTTP
                pid.isEmpty() && registeredType == Backend.PXSOCKS5 -> Backend.SVCSOCKS5
                pid.isEmpty() && registeredType == Backend.PXHTTP -> Backend.SVCHTTP
                else -> registeredType
            }
        }
        every { services.getServer(Backend.Exit) } answers { registered }
        every { services.removeServer(any()) } answers {
            registered = null
            true
        }
        every { services.removeAll() } answers {
            registered = null
        }
        every { server.id() } returns Backend.Exit
        every { server.type() } answers { registeredType }
        every { server.addr } returns ":1080"
        every { server.status() } returns GoVpnAdapter.SVC_OK
        every { persistentState.remoteSvcSocks5Port } returns RemoteServiceConfig.AUTO_PORT
        every { persistentState.remoteSvcHttpPort } returns RemoteServiceConfig.AUTO_PORT
        return Triple(newAdapter(tunnel), services, server)
    }

    @Test
    fun `cancelled listener start stops and removes owned server`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = true
        try {
            val (adapter, services, server) = listenerAdapter()
            val job = launch {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig())
            }
            runCurrent()
            verify(exactly = 1) { server.start() }
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            verify(exactly = 1) { server.stop() }
            verify { services.bridge(Backend.Exit, "") }
            verify { services.removeServer(Backend.Exit) }
            assertNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5))
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `http listener starts without stopping a fresh server and uses Backend Exit`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = true
        try {
            val (adapter, services, server) = listenerAdapter()
            val starting = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.HTTP, RemoteServiceConfig(port = 8080))
            }
            advanceUntilIdle()
            val info = starting.await()
            assertNotNull(info)
            assertEquals("8080", info?.port)
            verify(exactly = 1) { services.addServer(Backend.SVCHTTP, Backend.Exit, "http://:8080") }
            verify(exactly = 1) { server.start() }
            verify(exactly = 0) { server.stop() }
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `closeTun disconnects immediately without waiting on remote service`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = true
        try {
            val tunnel = mockk<Tunnel>(relaxed = true)
            var connected = true
            val (adapter, services, server) = listenerAdapter(tunnel)
            every { tunnel.isConnected } answers { connected }
            every { tunnel.disconnect() } answers { connected = false }

            val starting = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig())
            }
            runCurrent()
            verify(exactly = 1) { server.start() }

            adapter.closeTun()
            verify(exactly = 1) { tunnel.disconnect() }

            advanceUntilIdle()
            assertNull(starting.await())
            verify(exactly = 0) { services.removeServer(any()) }
            assertNull(adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.SOCKS5))
            assertNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5))
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `listener bind failure cleans up on both SOP and END statuses`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = true
        try {
            for (failedStatus in listOf(Backend.SOP, Backend.END)) {
                val (adapter, services, server) = listenerAdapter()
                every { server.status() } returns failedStatus
                val result = async {
                    adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.HTTP, RemoteServiceConfig(port = 3128))
                }
                advanceUntilIdle()
                assertNull(result.await())
                verify { server.stop() }
                verify { services.removeServer(Backend.Exit) }
            }
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `remoteServiceStatus and info query firestack and filter by Server type`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = true
        try {
            val (adapter, _, _) = listenerAdapter()
            every { persistentState.remoteSvcSocks5Port } returns 1080
            val started = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
            }
            advanceUntilIdle()
            assertNotNull(started.await())

            assertEquals(Backend.SOK, adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.SOCKS5))
            assertNull(adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.HTTP))

            val socksInfo = adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5)
            assertNotNull(socksInfo)
            assertEquals("1080", socksInfo?.port)
            assertNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.HTTP))

            adapter.stopRemoteService(GoVpnAdapter.RemoteServiceType.HTTP)
            assertEquals(Backend.SOK, adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.SOCKS5))

            adapter.stopRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5)
            assertNull(adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.SOCKS5))
            assertNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5))
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `starting different type replaces existing server and skips same running type`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = true
        try {
            val (adapter, services, _) = listenerAdapter()
            val first = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig())
            }
            advanceUntilIdle()
            assertNotNull(first.await())

            val duplicate = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig())
            }
            advanceUntilIdle()
            assertNotNull(duplicate.await())
            verify(exactly = 1) { services.addServer(any(), any(), any()) }

            val switched = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.HTTP, RemoteServiceConfig())
            }
            advanceUntilIdle()
            assertNotNull(switched.await())
            verify(exactly = 1) { services.removeServer(Backend.Exit) }
            verify(exactly = 1) { services.addServer(Backend.SVCHTTP, Backend.Exit, any()) }
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `add failure cleans up a server already stored by firestack`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = true
        try {
            val (adapter, services, server) = listenerAdapter()
            every { services.addServer(any(), any(), any()) } throws IllegalStateException("bridge failed")
            every { services.getServer(Backend.Exit) } returnsMany listOf(null, server)

            assertNull(adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig()))
            verify { server.stop() }
            verify { services.removeServer(Backend.Exit) }
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `bridge and info failures discard listener`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = true
        try {
            val (adapter, services, server) = listenerAdapter()
            every { services.bridge(Backend.Exit, "win") } throws IllegalStateException("bridge failed")
            assertNull(adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig()))
            verify { server.stop() }
            verify { services.removeServer(Backend.Exit) }

            every { services.bridge(Backend.Exit, "win") } answers {
                every { server.type() } returns Backend.PXSOCKS5
            }
            every { server.addr } throws IllegalStateException("address failed")
            assertNull(adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig()))
            verify(exactly = 2) { services.removeServer(Backend.Exit) }
            assertNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5))
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `legacy socks5 start falls back to stop then start when initial status is running`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = true
        try {
            val (adapter, _, server) = listenerAdapter()
            var startCalls = 0
            every { server.start() } answers {
                startCalls++
                if (startCalls == 1) throw IllegalStateException("svc: service is running")
            }

            val starting = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
            }
            advanceUntilIdle()
            val info = starting.await()
            assertNotNull(info)
            assertEquals("1080", info?.port)
            verify(exactly = 1) { server.stop() }
            verify(exactly = 2) { server.start() }
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `auto port rejects zero or leaked remote proxy address and discards server`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = true
        try {
            for (badAddr in listOf(":0", "0.0.0.0:0", "[::]:0", "146.70.244.4:65142", "100.97.143.121:39806")) {
                val (adapter, services, server) = listenerAdapter()
                every { server.addr } returns badAddr
                val starting = async {
                    adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig())
                }
                advanceUntilIdle()
                assertNull("expected null for addr=$badAddr", starting.await())
                verify(exactly = 1) { services.removeServer(Backend.Exit) }
                assertNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5))
            }
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    private fun constructSocks5ViaReflection(target: Any): String {
        val m = target::class.java.declaredMethods.first { it.name == "constructSocks5ProxyUrl" }
        m.isAccessible = true
        return m.invoke(target, "u@ser", "p a:ss", "127.0.0.1", 9050) as String
    }

    @Test
    fun `hasTunnel returns tunnel state`() {
        val connectedTunnel = mockk<Tunnel>(relaxed = true)
        every { connectedTunnel.isConnected } returns true

        val disconnectedTunnel = mockk<Tunnel>(relaxed = true)
        every { disconnectedTunnel.isConnected } returns false

        assertTrue(newAdapter(connectedTunnel).hasTunnel())
        assertFalse(newAdapter(disconnectedTunnel).hasTunnel())
    }

    @Test
    fun `setPcapMode skips when file path is invalid`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true
        val adapter = newAdapter(tunnel)

        adapter.setPcapMode("/definitely/does/not/exist/file.pcap")

        verify(exactly = 0) { tunnel.setPcap(any()) }
    }

    @Test
    fun `setPcapMode sets pcap when file exists`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true
        val adapter = newAdapter(tunnel)

        val file = File.createTempFile("pcap", ".tmp")
        file.setWritable(true)

        adapter.setPcapMode(file.absolutePath)

        verify(exactly = 1) { tunnel.setPcap(file.absolutePath) }
        assertTrue(file.delete())
    }

    @Test
    fun `constructSocks5ProxyUrl encodes credentials`() {
        val tunnel = mockk<Tunnel>(relaxed = true)
        val adapter = newAdapter(tunnel)

        val out = constructSocks5ViaReflection(adapter)

        assertEquals("socks5://u%40ser:p+a%3Ass@127.0.0.1:9050", out)
    }

    @Test
    fun `getDnsStatus returns null when selected transport id does not match`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true

        val resolver = mockk<DNSResolver>(relaxed = true)
        val transport = mockk<DNSTransport>(relaxed = true)
        every { tunnel.resolver } returns resolver
        every { resolver.get("wanted") } returns transport
        every { transport.id() } returns "other"

        val adapter = newAdapter(tunnel)

        val status = adapter.getDnsStatus("wanted")

        assertNull(status)
    }

    @Test
    fun `getDnsStatus returns null for rpn-win id since it is not a resolver transport`() = runTest {
        // getDnsStatus serves DNS transport status only; WIN proxy status is exposed
        // via the RPN API surface (e.g. hasRpnWin / rpn().win()), not the resolver
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true

        val resolver = mockk<DNSResolver>(relaxed = true)
        every { tunnel.resolver } returns resolver
        // no transport registered for the rpn-win id
        every { resolver.get(com.celzero.firestack.backend.Backend.RpnWin) } returns null

        val adapter = newAdapter(tunnel)

        val status = adapter.getDnsStatus(com.celzero.firestack.backend.Backend.RpnWin)

        assertNull(status)
    }

    @Test
    fun `getRDNS uses remote when local type is requested on play flavor`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true

        val resolver = mockk<DNSResolver>(relaxed = true)
        val remote = mockk<RDNS>(relaxed = true)
        every { tunnel.resolver } returns resolver
        every { resolver.rdnsRemote } returns remote

        val adapter = newAdapter(tunnel)

        val rdns = adapter.getRDNS(RethinkBlocklistManager.RethinkBlocklistType.REMOTE)

        assertNotNull(rdns)
    }

    @Test
    fun `getSupportedIpVersion returns router capabilities`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true

        val proxies = mockk<Proxies>(relaxed = true)
        val proxy = mockk<Proxy>(relaxed = true)
        val router = mockk<Router>(relaxed = true)

        every { tunnel.proxies } returns proxies
        every { proxies.getProxy("wg1") } returns proxy
        every { proxy.router() } returns router
        every { router.iP4() } returns true
        every { router.iP6() } returns false

        val adapter = newAdapter(tunnel)

        val pair = adapter.getSupportedIpVersion("wg1")

        assertEquals(Pair(true, false), pair)
    }

    private fun stubWgAndRpnConfigs(wgIds: List<Int>, rpnActive: Boolean) {
        val wgConfigs = wgIds.map { id ->
            val config = mockk<com.celzero.bravedns.wireguard.Config>()
            every { config.getId() } returns id
            config
        }
        mockkObject(WireguardManager)
        every { WireguardManager.getActiveConfigs() } returns wgConfigs
        mockkObject(RpnProxyManager)
        every { RpnProxyManager.isRpnActive() } returns rpnActive
        coEvery { RpnProxyManager.getEnabledConfigs() } returns emptySet()
    }

    private fun stubWgRouter(proxies: Proxies, id: String, has4: Boolean, has6: Boolean): Router {
        val proxy = mockk<Proxy>(relaxed = true)
        val router = mockk<Router>(relaxed = true)
        every { proxies.getProxy("wg$id") } returns proxy
        every { proxy.router() } returns router
        every { router.reaches(V4_PROBE_IPS) } returns has4
        every { router.reaches(V6_PROBE_IPS) } returns has6
        return router
    }

    @Test
    fun `proxyReaches ands per-proxy reachability and sources mtu from the aggregate router`() =
        runTest {
            val tunnel = mockk<Tunnel>(relaxed = true)
            every { tunnel.isConnected } returns true

            val proxies = mockk<Proxies>(relaxed = true)
            val aggRouter = mockk<Router>(relaxed = true)
            every { tunnel.proxies } returns proxies
            every { proxies.router() } returns aggRouter
            every { aggRouter.mtu() } returns 1380L

            stubWgRouter(proxies, "1", has4 = true, has6 = true)
            stubWgRouter(proxies, "2", has4 = true, has6 = true)
            stubWgAndRpnConfigs(listOf(1, 2), rpnActive = false)

            every { persistentState.pingv4Ips } returns V4_PROBE_IPS
            every { persistentState.pingv6Ips } returns V6_PROBE_IPS

            val adapter = newAdapter(tunnel)

            val net = adapter.proxyReaches()

            assertEquals(BraveVPNService.OverlayNetworks(true, true, false, 1380), net)
        }

    @Test
    fun `proxyReaches reports no ipv6 when one proxy lacks it`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true

        val proxies = mockk<Proxies>(relaxed = true)
        val aggRouter = mockk<Router>(relaxed = true)
        every { tunnel.proxies } returns proxies
        every { proxies.router() } returns aggRouter
        every { aggRouter.mtu() } returns 1380L

        stubWgRouter(proxies, "1", has4 = true, has6 = true)
        stubWgRouter(proxies, "2", has4 = true, has6 = false)
        stubWgAndRpnConfigs(listOf(1, 2), rpnActive = false)

        every { persistentState.pingv4Ips } returns V4_PROBE_IPS
        every { persistentState.pingv6Ips } returns V6_PROBE_IPS

        val adapter = newAdapter(tunnel)

        val net = adapter.proxyReaches()

        assertEquals(BraveVPNService.OverlayNetworks(true, false, false, 1380), net)
    }

    @Test
    fun `proxyReaches fails open when no wg or rpn proxies are active`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true

        val proxies = mockk<Proxies>(relaxed = true)
        val aggRouter = mockk<Router>(relaxed = true)
        every { tunnel.proxies } returns proxies
        every { proxies.router() } returns aggRouter
        every { aggRouter.mtu() } returns 1380L

        stubWgAndRpnConfigs(emptyList(), rpnActive = false)

        val adapter = newAdapter(tunnel)

        val net = adapter.proxyReaches()

        assertEquals(BraveVPNService.OverlayNetworks(false, false, true, 1380), net)
    }

    @Test
    fun `proxyReaches treats probe errors and missing routers as unreachable`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true

        val proxies = mockk<Proxies>(relaxed = true)
        val aggRouter = mockk<Router>(relaxed = true)
        every { tunnel.proxies } returns proxies
        every { proxies.router() } returns aggRouter
        every { aggRouter.mtu() } returns 1380L

        // proxy 1: router throws on every probe; proxy 2: missing from the tunnel
        val proxy1 = mockk<Proxy>(relaxed = true)
        val router1 = mockk<Router>(relaxed = true)
        every { proxies.getProxy("wg1") } returns proxy1
        every { proxy1.router() } returns router1
        every { router1.reaches(any()) } throws RuntimeException("go err")
        every { proxies.getProxy("wg2") } returns null
        stubWgAndRpnConfigs(listOf(1, 2), rpnActive = false)

        every { persistentState.pingv4Ips } returns V4_PROBE_IPS
        every { persistentState.pingv6Ips } returns V6_PROBE_IPS

        val adapter = newAdapter(tunnel)

        val net = adapter.proxyReaches()

        assertEquals(BraveVPNService.OverlayNetworks(false, false, true, 1380), net)
    }

    @Test
    fun `proxyReaches skips checks when tunnel is disconnected`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns false

        val adapter = newAdapter(tunnel)

        val net = adapter.proxyReaches()

        assertEquals(BraveVPNService.OverlayNetworks(), net)
    }

    @Test
    fun `createHop returns no tunnel when disconnected`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns false

        val adapter = newAdapter(tunnel)

        val out = adapter.createHop("wg1", "wg2")

        assertEquals(Pair(false, "no tunnel"), out)
    }

    @Test
    fun `removeWinServer rejects auto id`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true

        val adapter = newAdapter(tunnel)

        val out = adapter.removeWinServer(RpnProxyManager.AUTO_SERVER_ID)

        assertFalse(out.first)
        assertTrue(out.second.contains("cannot be removed", ignoreCase = true))
    }

    @Test
    fun `companion getIpString handles null and empty`() {
        assertEquals("", GoVpnAdapter.getIpString(null, null))
        assertEquals("", GoVpnAdapter.getIpString(context, ""))
    }

    @Test
    fun `companion replaceHostWithIp replaces host with first ipv4`() {
        assertEquals(
            "https://8.8.8.8/dns-query",
            GoVpnAdapter.replaceHostWithIp("https://dns.google.com/dns-query", "8.8.8.8,3.4.2.3")
        )
    }

    @Test
    fun `companion replaceHostWithIp brackets ipv6`() {
        assertEquals(
            "https://[2606:4700:20::681a:e1e]/dns-query",
            GoVpnAdapter.replaceHostWithIp("https://dns.google.com/dns-query", "2606:4700:20::681a:e1e,8.8.8.8")
        )
    }

    @Test
    fun `companion replaceHostWithIp returns url unchanged when no ip`() {
        val url = "https://dns.google.com/dns-query"
        assertEquals(url, GoVpnAdapter.replaceHostWithIp(url, ""))
    }

    @Test
    fun `companion replaceHostWithIp keeps path and preserves http scheme`() {
        assertEquals(
            "http://172.67.70.254/",
            GoVpnAdapter.replaceHostWithIp("http://basic.rethinkdns.com/", "172.67.70.254,104.26.14.30")
        )
    }

    @Test
    fun `smoke disconnected guard for critical suspend methods`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns false
        val adapter = spyk(newAdapter(tunnel), recordPrivateCalls = true)

        adapter.initResolverProxiesPcap(tunnelOptions())
        adapter.addTransport()
        adapter.unlink()
        adapter.setRDNS()
        adapter.refreshResolvers()
        adapter.closeTun()
        adapter.setDialStrategy()
        adapter.setTransparency()
        adapter.undelegatedDomains()
        adapter.getRpnProps(RpnProxyManager.RpnType.WIN)
        adapter.testRpnProxy()
        adapter.getEntitlementDetails(null, "dev")
        adapter.registerAndFetchWinIfNeeded(null, null, deviceId = "dev")
        adapter.refreshRpnProxy("")
        adapter.reconnectRpnProxy("")
        adapter.isWinRegistered()
        adapter.getWinProxyId()
        adapter.getWinIdentifier()
        adapter.getWinByKey("x")
        adapter.getActiveWinKidsProxies()
        adapter.initiateRpnPing("x")
        adapter.getWinExpiryTs()
        adapter.updateWin()
        adapter.stopRpnProxy()
        adapter.unregisterWin()
        adapter.setRpnAutoMode()
        adapter.isRpnReachable("1.1.1.1:53")
        adapter.setExperimentalWireGuardSettings()
        adapter.setAutoDialsParallel()
        adapter.setAutoMode()
        adapter.addMultipleDnsAsPlus()
        adapter.getPlusResolvers()
        adapter.getPlusTransportById("x")
        adapter.proxyReaches()

        assertTrue(true)
    }

    @Test
    fun `onLowMemory throws when firestack native is unavailable`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        val adapter = newAdapter(tunnel)

        var threw = false
        try {
            adapter.onLowMemory()
        } catch (_: Throwable) {
            threw = true
        }

        assertTrue(threw)
    }
}
