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
import com.celzero.bravedns.database.DoHEndpoint
import com.celzero.bravedns.database.DoTEndpoint
import com.celzero.bravedns.RethinkDnsApplication
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.CountryConfig
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.ProxyEndpoint
import com.celzero.bravedns.database.RethinkDnsEndpoint
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.database.WgConfigFilesImmutable
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.BraveVPNService
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.GlobalProxyHandler
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.util.Constants
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.DNSResolver
import com.celzero.firestack.backend.DNSTransport
import com.celzero.firestack.backend.Proxies
import com.celzero.firestack.backend.Proxy
import com.celzero.firestack.backend.RDNS
import com.celzero.firestack.backend.Router
import com.celzero.firestack.backend.RpnProxy
import com.celzero.firestack.backend.RpnServer
import com.celzero.firestack.backend.Server
import com.celzero.firestack.backend.Services
import com.celzero.firestack.intra.Bridge
import com.celzero.firestack.intra.Tunnel
import io.mockk.Runs
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.coVerify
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
import java.util.concurrent.ConcurrentHashMap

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
        GoVpnAdapter::class.java.getDeclaredField("trackedRemoteServiceKeys").apply {
            isAccessible = true
            set(adapter, ConcurrentHashMap.newKeySet<GoVpnAdapter.RemoteServiceKey>())
        }
        GoVpnAdapter::class.java.getDeclaredField("trackedRemoteServiceSpecs").apply {
            isAccessible = true
            set(adapter, ConcurrentHashMap<Any, Any>())
        }
        GoVpnAdapter::class.java.getDeclaredField("customProxyMutex").apply {
            isAccessible = true
            set(adapter, kotlinx.coroutines.sync.Mutex())
        }
        GoVpnAdapter::class.java.getDeclaredField("remoteServiceMutex").apply {
            isAccessible = true
            set(adapter, kotlinx.coroutines.sync.Mutex())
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
        val registered = mutableMapOf<String, Server>()
        val registeredTypes = mutableMapOf<String, String>()
        every { tunnel.isConnected } returns true
        every { tunnel.services } returns services
        every { tunnel.proxies } returns proxies
        every { proxies.rpn() } returns rpn
        every { rpn.win() } returns win
        every { win.id() } returns "win"
        every { services.addServer(any(), any(), any()) } answers {
            val svcType = firstArg<String>()
            val id = secondArg<String>()
            val entry = if (registered.isEmpty()) {
                server
            } else {
                mockk<Server>(relaxed = true) {
                    every { id() } returns id
                    every { type() } answers { registeredTypes[id] ?: svcType }
                    every { addr } returns if (svcType == Backend.SVCHTTP) ":8080" else ":1080"
                    every { localAddr } returns ""
                    every { status() } returns GoVpnAdapter.SVC_OK
                }
            }
            every { entry.id() } returns id
            every { entry.type() } answers { registeredTypes[id] ?: svcType }
            registeredTypes[id] = svcType
            registered[id] = entry
            entry
        }
        every { services.bridge(any(), any()) } answers {
            val sid = firstArg<String>()
            val pid = secondArg<String>()
            val currentType = registeredTypes[sid] ?: ""
            registeredTypes[sid] = when {
                pid.isNotEmpty() &&
                    (currentType == Backend.SVCSOCKS5 || currentType == Backend.PXSOCKS5) ->
                    Backend.PXSOCKS5
                pid.isNotEmpty() &&
                    (currentType == Backend.SVCHTTP || currentType == Backend.PXHTTP) ->
                    Backend.PXHTTP
                pid.isEmpty() && currentType == Backend.PXSOCKS5 -> Backend.SVCSOCKS5
                pid.isEmpty() && currentType == Backend.PXHTTP -> Backend.SVCHTTP
                else -> currentType
            }
        }
        every { services.getServer(any()) } answers { registered[firstArg()] }
        every { services.removeServer(any()) } answers {
            val id = firstArg<String>()
            registeredTypes.remove(id)
            registered.remove(id) != null
        }
        every { services.removeAll() } answers {
            registeredTypes.clear()
            registered.clear()
        }
        every { server.id() } returns Backend.SVCSOCKS5
        every { server.type() } answers { registeredTypes[Backend.SVCSOCKS5] ?: Backend.SVCSOCKS5 }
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
            verify { services.removeServer(Backend.SVCSOCKS5) }
            assertNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5))
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `http listener starts without stopping a fresh server and uses type label as id`() = runTest {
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
            assertEquals(Backend.SVCHTTP, info?.id)
            verify(exactly = 1) { services.addServer(Backend.SVCHTTP, Backend.SVCHTTP, "http://:8080") }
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
            verify(exactly = 1) { services.removeAll() }
            verify(exactly = 1) { tunnel.disconnect() }

            advanceUntilIdle()
            assertNull(starting.await())
            verify { server.stop() }
            verify { services.removeServer(Backend.SVCSOCKS5) }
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
                verify { services.removeServer(Backend.SVCHTTP) }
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
    fun `starting both socks5 and http runs concurrently and skips same running type`() = runTest {
        val (adapter, services, _) = listenerAdapter()
        every { persistentState.remoteSvcSocks5Port } returns 1080
        every { persistentState.remoteSvcHttpPort } returns 8080

        val first = async {
            adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
        }
        advanceUntilIdle()
        assertNotNull(first.await())

        val duplicate = async {
            adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
        }
        advanceUntilIdle()
        assertNotNull(duplicate.await())
        verify(exactly = 1) { services.addServer(Backend.SVCSOCKS5, Backend.SVCSOCKS5, any()) }

        val second = async {
            adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.HTTP, RemoteServiceConfig(port = 8080))
        }
        advanceUntilIdle()
        assertNotNull(second.await())
        verify(exactly = 0) { services.removeServer(Backend.SVCSOCKS5) }
        verify(exactly = 1) { services.addServer(Backend.SVCHTTP, Backend.SVCHTTP, "http://:8080") }
        assertNotNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5))
        assertNotNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.HTTP))

        adapter.stopRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5)
        assertNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5))
        assertNotNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.HTTP))

        adapter.stopAllRemoteServices()
        assertNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.HTTP))
        verify(exactly = 1) { services.removeAll() }
    }

    @Test
    fun `add failure cleans up a server already stored by firestack`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = true
        try {
            val (adapter, services, server) = listenerAdapter()
            every { services.addServer(any(), any(), any()) } throws IllegalStateException("bridge failed")
            every { services.getServer(Backend.SVCSOCKS5) } returnsMany listOf(null, server)

            assertNull(adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig()))
            verify { server.stop() }
            verify { services.removeServer(Backend.SVCSOCKS5) }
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
            every { services.bridge(Backend.SVCSOCKS5, "win") } throws IllegalStateException("bridge failed")
            assertNull(adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig()))
            verify { server.stop() }
            verify { services.removeServer(Backend.SVCSOCKS5) }

            every { services.bridge(Backend.SVCSOCKS5, "win") } answers {
                every { server.type() } returns Backend.PXSOCKS5
            }
            every { server.addr } throws IllegalStateException("address failed")
            assertNull(adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig()))
            verify(exactly = 2) { services.removeServer(Backend.SVCSOCKS5) }
            assertNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5))
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `socks5 start failure does not call stop then start and removes server`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = true
        try {
            val (adapter, services, server) = listenerAdapter()
            every { server.start() } throws IllegalStateException("svc: service is running")

            val starting = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
            }
            advanceUntilIdle()
            assertNull(starting.await())
            verify(exactly = 1) { server.start() }
            verify(exactly = 1) { server.stop() }
            verify(exactly = 1) { services.removeServer(Backend.SVCSOCKS5) }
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
                verify(exactly = 1) { services.removeServer(Backend.SVCSOCKS5) }
                assertNull(adapter.remoteServiceInfo(GoVpnAdapter.RemoteServiceType.SOCKS5))
            }
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `startRemoteService succeeds when DEBUG is false`() = runTest {
        val oldDebug = RethinkDnsApplication.DEBUG
        RethinkDnsApplication.DEBUG = false
        try {
            val (adapter, services, server) = listenerAdapter()
            every { server.localAddr } returns "0.0.0.0:1080"
            val starting = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig())
            }
            advanceUntilIdle()
            val info = starting.await()
            assertNotNull(info)
            assertEquals("1080", info?.port)
            verify(exactly = 1) { services.addServer(Backend.SVCSOCKS5, Backend.SVCSOCKS5, "socks5://:0") }
        } finally {
            RethinkDnsApplication.DEBUG = oldDebug
        }
    }

    @Test
    fun `serviceInfo prefers server localAddr over remote server addr`() = runTest {
        val (adapter, _, server) = listenerAdapter()
        every { server.localAddr } returns "0.0.0.0:45678"
        every { server.addr } returns "146.70.244.4:65142"

        val starting = async {
            adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig())
        }
        advanceUntilIdle()
        val info = starting.await()
        assertNotNull(info)
        assertEquals("0.0.0.0:45678", info?.addr)
        assertEquals("45678", info?.port)
    }

    @Test
    fun `serviceInfo falls back to server addr when localAddr is empty`() = runTest {
        val (adapter, _, server) = listenerAdapter()
        every { server.localAddr } returns ""
        every { server.addr } returns ":2080"

        val starting = async {
            adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig())
        }
        advanceUntilIdle()
        val info = starting.await()
        assertNotNull(info)
        assertEquals(":2080", info?.addr)
        assertEquals("2080", info?.port)
    }

    @Test
    fun `proxy and rpn refreshes do not call refreshServers on active remote service`() = runTest {
        val (adapter, services, server) = listenerAdapter()
        every { server.localAddr } returns "0.0.0.0:1080"
        stubWgAndRpnConfigs(emptyList(), rpnActive = false)

        val starting = async {
            adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig())
        }
        advanceUntilIdle()
        assertNotNull(starting.await())

        adapter.refreshProxies()
        adapter.refreshAndReAddProxies(cause = "test")
        assertTrue(adapter.refreshRpnProxy(""))

        verify(exactly = 0) { services.refreshServers() }
    }

    @Test
    fun `rebridgeActiveRemoteService bridges active remote servers to current win proxy without refreshServers`() =
        runTest {
            val tunnel = mockk<Tunnel>(relaxed = true)
            val (adapter, services, server) = listenerAdapter(tunnel)
            every { server.localAddr } returns "0.0.0.0:1080"

            val socks = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
            }
            val http = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.HTTP, RemoteServiceConfig(port = 8080))
            }
            advanceUntilIdle()
            assertNotNull(socks.await())
            assertNotNull(http.await())

            val rpn = tunnel.proxies.rpn()
            val win = mockk<com.celzero.firestack.backend.RpnProxy>(relaxed = true)
            every { win.id() } returns "win-new"
            every { rpn.win() } returns win

            adapter.rebridgeActiveRemoteService(rpn)

            verify { services.bridge(Backend.SVCSOCKS5, "win-new") }
            verify { services.bridge(Backend.SVCHTTP, "win-new") }
            verify(exactly = 0) { services.refreshServers() }
        }

    @Test
    fun `multi-server remote services use per-server ids bridge child proxies and rebridge on fork`() =
        runTest {
            val tunnel = mockk<Tunnel>(relaxed = true)
            val (adapter, services, _) = listenerAdapter(tunnel)
            val win = tunnel.proxies.rpn().win()
            val usProxy = mockk<Proxy>(relaxed = true)
            val deProxy = mockk<Proxy>(relaxed = true)
            val usReforkedProxy = mockk<Proxy>(relaxed = true)
            every { usProxy.id() } returns "wgyrpnus-nyc"
            every { deProxy.id() } returns "wgyrpnde-fra"
            every { usReforkedProxy.id() } returns "wgyrpnus-nyc-v2"
            every { win.get("us-nyc") } returns usProxy
            every { win.get("de-fra") } returns deProxy
            every { win.has("us-nyc") } returns false
            every { win.fork("us-nyc") } answers {
                every { win.get("us-nyc") } returns usReforkedProxy
                usReforkedProxy
            }

            every { persistentState.remoteSvcServerPortsJson } returns
                """{"us-nyc":{"socks5":1081,"http":0},"de-fra":{"socks5":0,"http":8082}}"""

            val usSocks = async {
                adapter.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.SOCKS5,
                    RemoteServiceConfig(port = 1081),
                    serverKey = "us-nyc"
                )
            }
            val deHttp = async {
                adapter.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.HTTP,
                    RemoteServiceConfig(port = 8082),
                    serverKey = "de-fra"
                )
            }
            advanceUntilIdle()

            val usInfo = usSocks.await()
            val deInfo = deHttp.await()
            assertNotNull(usInfo)
            assertNotNull(deInfo)
            assertEquals("svcsocks5:us-nyc", usInfo?.id)
            assertEquals("us-nyc", usInfo?.serverKey)
            assertEquals("1081", usInfo?.port)
            assertEquals("svchttp:de-fra", deInfo?.id)
            assertEquals("de-fra", deInfo?.serverKey)
            assertEquals("8082", deInfo?.port)

            verify { services.bridge("svcsocks5:us-nyc", "wgyrpnus-nyc") }
            verify { services.bridge("svchttp:de-fra", "wgyrpnde-fra") }

            // Re-adding/forking child server re-bridges its active listener without refreshServers
            val addRes = adapter.addNewWinServer("us-nyc")
            assertTrue(addRes.first)
            verify { services.bridge("svcsocks5:us-nyc", "wgyrpnus-nyc-v2") }
            verify(exactly = 0) { services.refreshServers() }

            // Stopping one child server leaves the other running
            adapter.stopRemoteServicesForServer("us-nyc")
            assertNull(adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.SOCKS5, "us-nyc"))
            assertNotNull(adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.HTTP, "de-fra"))

            adapter.stopAllRemoteServices()
            assertNull(adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.HTTP, "de-fra"))
            assertTrue(adapter.trackedRemoteServiceKeys().isEmpty())
        }

    @Test
    fun `stopRemoteServicesForServer matches tracked child keys case-insensitively`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        val (adapter, services, _) = listenerAdapter(tunnel)
        val win = tunnel.proxies.rpn().win()
        val usProxy = mockk<Proxy>(relaxed = true)
        every { usProxy.id() } returns "wgyrpnus-nyc"
        every { win.get("us-nyc") } returns usProxy
        every { persistentState.remoteSvcServerPortsJson } returns """{"us-nyc":{"socks5":1081,"http":0}}"""

        val started = async {
            adapter.startRemoteService(
                GoVpnAdapter.RemoteServiceType.SOCKS5,
                RemoteServiceConfig(port = 1081),
                serverKey = "us-nyc"
            )
        }
        advanceUntilIdle()
        assertNotNull(started.await())

        adapter.stopRemoteServicesForServer("US-NYC")
        verify { services.removeServer("svcsocks5:us-nyc") }
        assertNull(adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.SOCKS5, "us-nyc"))
        assertTrue(adapter.trackedRemoteServiceKeys().isEmpty())
    }

    @Test
    fun `unregisterWin stopRpnProxy and closeTun invoke removeAll and clear tracked keys`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        val (adapter, services, _) = listenerAdapter(tunnel)
        every { persistentState.remoteSvcSocks5Port } returns 1080

        val s1 = async {
            adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
        }
        advanceUntilIdle()
        assertNotNull(s1.await())
        assertTrue(adapter.trackedRemoteServiceKeys().isNotEmpty())

        adapter.unregisterWin()
        verify(exactly = 1) { services.removeAll() }
        assertTrue(adapter.trackedRemoteServiceKeys().isEmpty())

        val s2 = async {
            adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
        }
        advanceUntilIdle()
        assertNotNull(s2.await())

        adapter.stopRpnProxy()
        verify(exactly = 2) { services.removeAll() }
        assertTrue(adapter.trackedRemoteServiceKeys().isEmpty())

        val s3 = async {
            adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
        }
        advanceUntilIdle()
        assertNotNull(s3.await())

        adapter.closeTun()
        verify(exactly = 3) { services.removeAll() }
        verify(exactly = 1) { tunnel.disconnect() }
        assertTrue(adapter.trackedRemoteServiceKeys().isEmpty())
    }

    @Test
    fun `startRemoteService rebridges existing running server and discards if rebridge fails`() =
        runTest {
            val tunnel = mockk<Tunnel>(relaxed = true)
            val (adapter, services, server) = listenerAdapter(tunnel)
            val win = tunnel.proxies.rpn().win()
            every { persistentState.remoteSvcSocks5Port } returns 1080

            val first = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
            }
            advanceUntilIdle()
            assertNotNull(first.await())

            every { win.id() } returns "win-updated"
            val second = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
            }
            advanceUntilIdle()
            assertNotNull(second.await())
            verify(exactly = 1) { services.bridge(Backend.SVCSOCKS5, "win-updated") }
            verify(exactly = 1) { services.addServer(Backend.SVCSOCKS5, Backend.SVCSOCKS5, any()) }

            every { win.id() } returns null
            val failed = async {
                adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
            }
            advanceUntilIdle()
            assertNull(failed.await())
            verify(atLeast = 1) { server.stop() }
            verify(atLeast = 1) { services.removeServer(Backend.SVCSOCKS5) }
            assertNull(adapter.remoteServiceStatus(GoVpnAdapter.RemoteServiceType.SOCKS5))
        }

    @Test
    fun `rebridgeActiveRemoteService discards listener when bridge fails`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        val (adapter, services, server) = listenerAdapter(tunnel)
        every { persistentState.remoteSvcSocks5Port } returns 1080

        val started = async {
            adapter.startRemoteService(GoVpnAdapter.RemoteServiceType.SOCKS5, RemoteServiceConfig(port = 1080))
        }
        advanceUntilIdle()
        assertNotNull(started.await())

        val rpn = tunnel.proxies.rpn()
        val win = mockk<com.celzero.firestack.backend.RpnProxy>(relaxed = true)
        every { win.id() } returns "win-broken"
        every { rpn.win() } returns win
        every { services.bridge(Backend.SVCSOCKS5, "win-broken") } throws IllegalStateException("bridge failed")

        adapter.rebridgeActiveRemoteService(rpn)

        verify { services.removeServer(Backend.SVCSOCKS5) }
        verify { server.stop() }
        assertTrue(adapter.trackedRemoteServiceKeys().isEmpty())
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
    fun `resolveDohUrlAndIps prefers trimmed dohIp over catalog lookup`() {
        val adapter = newAdapter(mockk(relaxed = true))
        val doh = DoHEndpoint(
            id = 1,
            dohName = "Custom",
            dohURL = "https://dns.google/dns-query",
            dohIp = " 1.2.3.4 , , 5.6.7.8 ",
            dohExplanation = null,
            isSelected = true,
            isCustom = true,
            isSecure = true,
            modifiedDataTime = 0L,
            latency = 0,
        )

        val (url, ips) = adapter.resolveDohUrlAndIps(doh)

        assertEquals("https://dns.google/dns-query", url)
        assertEquals("1.2.3.4,5.6.7.8", ips)
    }

    @Test
    fun `resolveDohUrlAndIps falls back when dohIp blank and downgrades uppercase https when insecure`() {
        val adapter = newAdapter(mockk(relaxed = true))
        val doh = DoHEndpoint(
            id = 2,
            dohName = "Downgraded",
            dohURL = "HTTPS://dns.google/dns-query",
            dohIp = "   ",
            dohExplanation = null,
            isSelected = true,
            isCustom = true,
            isSecure = false,
            modifiedDataTime = 0L,
            latency = 0,
        )

        val (url, ips) = adapter.resolveDohUrlAndIps(doh)

        assertEquals("http://dns.google/dns-query", url)
        assertEquals(GoVpnAdapter.getIpString(context, "HTTPS://dns.google/dns-query"), ips)
    }

    @Test
    fun `resolveDotUrlAndIps normalizes uppercase tls scheme brackets ipv6 and respects isSecure`() {
        val adapter = newAdapter(mockk(relaxed = true))
        val bareIpv6Secure = DoTEndpoint(
            id = 1,
            name = "CF v6",
            url = "TLS://2606:4700:4700::1111",
            desc = null,
            isSelected = true,
            isCustom = true,
            isSecure = true,
            modifiedDataTime = 0L,
            latency = 0,
        )
        val insecure = DoTEndpoint(
            id = 2,
            name = "Insecure",
            url = "tls://dns.quad9.net",
            desc = null,
            isSelected = true,
            isCustom = true,
            isSecure = false,
            modifiedDataTime = 0L,
            latency = 0,
        )

        val (secureUrl, _) = adapter.resolveDotUrlAndIps(bareIpv6Secure)
        val (insecureUrl, _) = adapter.resolveDotUrlAndIps(insecure)

        assertEquals("tls://[2606:4700:4700::1111]", secureUrl)
        assertEquals("dns.quad9.net", insecureUrl)
    }

    @Test
    fun `resolveDohUrlAndIps trims dohIp list and preserves ipv6 brackets without double wrapping dot`() {
        val adapter = newAdapter(mockk(relaxed = true))
        val dohV6 = DoHEndpoint(
            id = 3,
            dohName = "CF v6",
            dohURL = "https://cloudflare-dns.com/dns-query",
            dohIp = " 2606:4700:4700::1111 , 2606:4700:4700::1001 ",
            dohExplanation = null,
            isSelected = true,
            isCustom = true,
            isSecure = true,
            modifiedDataTime = 0L,
            latency = 0,
        )
        val dotBracketedWithPort = DoTEndpoint(
            id = 3,
            name = "CF v6 Port",
            url = "TLS://[2606:4700:4700::1111]:853",
            desc = null,
            isSelected = true,
            isCustom = true,
            isSecure = true,
            modifiedDataTime = 0L,
            latency = 0,
        )

        val (dohUrl, dohIps) = adapter.resolveDohUrlAndIps(dohV6)
        val (dotUrl, _) = adapter.resolveDotUrlAndIps(dotBracketedWithPort)

        assertEquals("https://cloudflare-dns.com/dns-query", dohUrl)
        assertEquals("2606:4700:4700::1111,2606:4700:4700::1001", dohIps)
        assertEquals("tls://[2606:4700:4700::1111]:853", dotUrl)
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

    @Test
    fun `hasRpnProxy resolves main win id via win id() and child servers directly`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        val proxies = mockk<Proxies>(relaxed = true)
        val rpn = mockk<com.celzero.firestack.backend.Rpn>(relaxed = true)
        val win = mockk<RpnProxy>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.proxies } returns proxies
        every { proxies.rpn() } returns rpn
        every { rpn.win() } returns win
        every { win.id() } returns Backend.RpnWin + "**"
        every { win.has(Backend.RpnWin + "**") } returns true
        every { win.has(Backend.RpnWin + "US-NYC") } returns true
        every { win.has(Backend.RpnWin) } returns false

        val adapter = newAdapter(tunnel)

        assertTrue(adapter.hasRpnProxy(Backend.RpnWin))
        assertTrue(adapter.hasRpnProxy(RpnProxyManager.AUTO_SERVER_ID))
        assertTrue(adapter.hasRpnProxy(Backend.RpnWin + "US-NYC"))
    }

    @Test
    fun `removeWinServer removeWgProxy and unregisterWin untrack keys even when disconnected`() = runTest {
        GlobalProxyHandler.stop()
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns false
        val adapter = newAdapter(tunnel)

        GlobalProxyHandler.track(Backend.RpnWin)
        GlobalProxyHandler.track(Backend.RpnWin + "us-nyc")
        GlobalProxyHandler.track(ProxyManager.ID_WG_BASE + "7")

        adapter.removeWinServer("us-nyc")
        adapter.removeWgProxy(7)
        assertFalse(GlobalProxyHandler.stats().contains("us-nyc"))
        assertFalse(GlobalProxyHandler.stats().contains("wg7"))
        assertTrue(GlobalProxyHandler.stats().contains(Backend.RpnWin))

        adapter.unregisterWin()
        assertFalse(GlobalProxyHandler.stats().contains(Backend.RpnWin))
        GlobalProxyHandler.stop()
    }

    @Test
    fun `reconnectRpnProxy treats Backend RpnWin as auto and tracks canonical Backend RpnWin`() = runTest {
        GlobalProxyHandler.stop()
        val tunnel = mockk<Tunnel>(relaxed = true)
        val proxies = mockk<Proxies>(relaxed = true)
        val rpn = mockk<com.celzero.firestack.backend.Rpn>(relaxed = true)
        val win = mockk<RpnProxy>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.proxies } returns proxies
        every { proxies.rpn() } returns rpn
        every { rpn.win() } returns win
        every { win.id() } returns Backend.RpnWin + "**"
        every { win.fork(Backend.RpnWin + "**") } returns win

        val adapter = newAdapter(tunnel)
        assertTrue(adapter.reconnectRpnProxy(Backend.RpnWin))

        verify(exactly = 1) { win.fork(Backend.RpnWin + "**") }
        assertTrue(GlobalProxyHandler.stats().contains("id: ${Backend.RpnWin},"))
        assertFalse(GlobalProxyHandler.stats().contains(Backend.RpnWin + "**"))
        GlobalProxyHandler.stop()
    }

    @Test
    fun `addHttpEndpoint failure keeps proxy config in AppConfig and tracks for retry`() = runTest {
        GlobalProxyHandler.stop()
        val tunnel = mockk<Tunnel>(relaxed = true)
        val proxies = mockk<Proxies>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.proxies } returns proxies
        every { proxies.addProxy(ProxyManager.ID_HTTP_BASE, "http://127.0.0.1:8080") } throws RuntimeException("boom")
        every { appConfig.isCustomHttpProxyEnabled() } returns true
        val endpoint = ProxyEndpoint(
            id = 1,
            proxyName = "LocalHttp",
            proxyMode = 1,
            proxyType = "HTTP",
            proxyAppName = null,
            proxyIP = "http://127.0.0.1:8080",
            proxyPort = 8080,
            userName = null,
            password = null,
            isSelected = true,
            isCustom = true,
            isUDP = false,
            modifiedDataTime = 0L,
            latency = 0
        )
        coEvery { appConfig.getHttpProxyDetails() } returns endpoint

        val adapter = newAdapter(tunnel)
        adapter.readdHttpProxy()
        advanceUntilIdle()

        coVerify(exactly = 0) { appConfig.removeProxy(any(), any()) }
        assertTrue(GlobalProxyHandler.stats().contains("id: ${ProxyManager.ID_HTTP_BASE},"))
        GlobalProxyHandler.stop()
    }

    @Test
    fun `refreshAndReAddProxies readds custom proxies when wg and rpn lists are empty`() = runTest {
        GlobalProxyHandler.stop()
        mockkObject(WireguardManager)
        mockkObject(RpnProxyManager)
        every { WireguardManager.getActiveConfigs() } returns emptyList()
        coEvery { RpnProxyManager.getEnabledConfigs() } returns emptySet()
        every { RpnProxyManager.isRpnActive() } returns false

        val tunnel = mockk<Tunnel>(relaxed = true)
        val proxies = mockk<Proxies>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.proxies } returns proxies
        every { proxies.refreshProxies() } returns ""
        every { proxies.getProxy(ProxyManager.ID_S5_BASE) } throws RuntimeException("missing")
        every { proxies.getProxy(ProxyManager.ID_HTTP_BASE) } throws RuntimeException("missing")
        every { appConfig.isCustomSocks5Enabled() } returns true
        every { appConfig.isCustomHttpProxyEnabled() } returns true
        every { appConfig.isOrbotProxyEnabled() } returns false
        coEvery { appConfig.getSocks5ProxyDetails() } returns ProxyEndpoint(
            id = 1,
            proxyName = "S5",
            proxyMode = 0,
            proxyType = "SOCKS5",
            proxyAppName = null,
            proxyIP = "127.0.0.1",
            proxyPort = 1080,
            userName = null,
            password = null,
            isSelected = true,
            isCustom = true,
            isUDP = false,
            modifiedDataTime = 0L,
            latency = 0
        )
        coEvery { appConfig.getHttpProxyDetails() } returns ProxyEndpoint(
            id = 2,
            proxyName = "HTTP",
            proxyMode = 1,
            proxyType = "HTTP",
            proxyAppName = null,
            proxyIP = "http://127.0.0.1:8118",
            proxyPort = 8118,
            userName = null,
            password = null,
            isSelected = true,
            isCustom = true,
            isUDP = false,
            modifiedDataTime = 0L,
            latency = 0
        )

        val adapter = newAdapter(tunnel)
        adapter.refreshAndReAddProxies(cause = "test")

        verify(exactly = 1) { proxies.addProxy(ProxyManager.ID_S5_BASE, "socks5://127.0.0.1:1080") }
        verify(exactly = 1) { proxies.addProxy(ProxyManager.ID_HTTP_BASE, "http://127.0.0.1:8118") }
        GlobalProxyHandler.stop()
    }

    @Test
    fun `pauseAndResumeProxies pauses ssid-based rpn proxy on mobile data`() = runTest {
        mockkObject(RpnProxyManager)
        every { RpnProxyManager.isRpnActive() } returns true
        every { persistentState.wgTaskerAutomationEnabled } returns false

        val tunnel = mockk<Tunnel>(relaxed = true)
        val proxies = mockk<Proxies>(relaxed = true)
        val rpn = mockk<com.celzero.firestack.backend.Rpn>(relaxed = true)
        val win = mockk<RpnProxy>(relaxed = true)
        val childProxy = mockk<Proxy>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.proxies } returns proxies
        every { proxies.rpn() } returns rpn
        every { rpn.win() } returns win
        every { win.get("us-nyc") } returns childProxy
        every { childProxy.status() } returns Backend.TOK
        every { childProxy.pause() } returns true

        val ssidRpn = CountryConfig(
            id = "US-NYC",
            cc = "US",
            key = "us-nyc",
            isEnabled = true,
            ssidBased = true,
            ssids = ""
        )

        val adapter = newAdapter(tunnel)
        adapter.pauseAndResumeProxies(
            wgConfigs = emptyList(),
            rpnConfigs = setOf(ssidRpn),
            isMobileActive = true,
            isWifiActive = false,
            ssid = ""
        )

        verify(exactly = 1) { childProxy.pause() }
        verify(exactly = 0) { childProxy.resume() }
    }

    @Test
    fun `pauseAndResumeProxies pauses empty-ssid wg and rpn proxies when offline or ethernet and resumes on wifi`() =
        runTest {
            mockkObject(WireguardManager)
            mockkObject(RpnProxyManager)
            every { RpnProxyManager.isRpnActive() } returns true
            every { persistentState.wgTaskerAutomationEnabled } returns false

            val tunnel = mockk<Tunnel>(relaxed = true)
            val proxies = mockk<Proxies>(relaxed = true)
            val wgProxy = mockk<Proxy>(relaxed = true)
            val rpn = mockk<com.celzero.firestack.backend.Rpn>(relaxed = true)
            val win = mockk<RpnProxy>(relaxed = true)
            val rpnProxy = mockk<Proxy>(relaxed = true)
            every { tunnel.isConnected } returns true
            every { tunnel.proxies } returns proxies
            every { proxies.getProxy("wg1") } returns wgProxy
            every { proxies.rpn() } returns rpn
            every { rpn.win() } returns win
            every { win.get("us-nyc") } returns rpnProxy

            val wgCfg = mockk<com.celzero.bravedns.wireguard.Config>()
            every { wgCfg.getId() } returns 1
            val wgFiles = WgConfigFilesImmutable(
                id = 1,
                name = "wg-ssid",
                configPath = "/test/wg1.conf",
                serverResponse = "",
                isActive = true,
                isCatchAll = false,
                isLockdown = false,
                oneWireGuard = false,
                useOnlyOnMetered = false,
                isDeletable = true,
                ssidEnabled = true,
                ssids = "",
                isSplitProxy = false
            )
            every { WireguardManager.getConfigFilesById(1) } returns wgFiles

            val ssidRpn = CountryConfig(
                id = "US-NYC",
                cc = "US",
                key = "us-nyc",
                isEnabled = true,
                ssidBased = true,
                ssids = ""
            )

            // Offline / Ethernet: isMobileActive = false, isWifiActive = false -> pause both
            every { wgProxy.status() } returns Backend.TOK
            every { wgProxy.pause() } returns true
            every { rpnProxy.status() } returns Backend.TOK
            every { rpnProxy.pause() } returns true

            val adapter = newAdapter(tunnel)
            adapter.pauseAndResumeProxies(
                wgConfigs = listOf(wgCfg),
                rpnConfigs = setOf(ssidRpn),
                isMobileActive = false,
                isWifiActive = false,
                ssid = ""
            )

            verify(exactly = 1) { wgProxy.pause() }
            verify(exactly = 1) { rpnProxy.pause() }

            // Connected to Wi-Fi (SSID blank without location permission): resume both
            every { wgProxy.status() } returns Backend.TPU
            every { wgProxy.resume() } returns true
            every { rpnProxy.status() } returns Backend.TPU
            every { rpnProxy.resume() } returns true

            adapter.pauseAndResumeProxies(
                wgConfigs = listOf(wgCfg),
                rpnConfigs = setOf(ssidRpn),
                isMobileActive = false,
                isWifiActive = true,
                ssid = ""
            )

            verify(exactly = 1) { wgProxy.resume() }
            verify(exactly = 1) { rpnProxy.resume() }
        }

    @Test
    fun `pauseAndResumeProxies handles split-family wifi and mobile simultaneously`() = runTest {
        mockkObject(WireguardManager)
        mockkObject(RpnProxyManager)
        every { RpnProxyManager.isRpnActive() } returns false
        every { persistentState.wgTaskerAutomationEnabled } returns false

        val tunnel = mockk<Tunnel>(relaxed = true)
        val proxies = mockk<Proxies>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.proxies } returns proxies

        val mobileProxy = mockk<Proxy>(relaxed = true)
        val homeWifiProxy = mockk<Proxy>(relaxed = true)
        val officeWifiProxy = mockk<Proxy>(relaxed = true)
        every { proxies.getProxy("wg1") } returns mobileProxy
        every { proxies.getProxy("wg2") } returns homeWifiProxy
        every { proxies.getProxy("wg3") } returns officeWifiProxy

        every { mobileProxy.status() } returns Backend.TPU
        every { mobileProxy.resume() } returns true
        every { homeWifiProxy.status() } returns Backend.TPU
        every { homeWifiProxy.resume() } returns true
        every { officeWifiProxy.status() } returns Backend.TOK
        every { officeWifiProxy.pause() } returns true

        val cfg1 = mockk<com.celzero.bravedns.wireguard.Config>().apply { every { getId() } returns 1 }
        val cfg2 = mockk<com.celzero.bravedns.wireguard.Config>().apply { every { getId() } returns 2 }
        val cfg3 = mockk<com.celzero.bravedns.wireguard.Config>().apply { every { getId() } returns 3 }

        every { WireguardManager.getConfigFilesById(1) } returns WgConfigFilesImmutable(
            1, "mob", "/1.conf", "", isActive = true, isCatchAll = false, isLockdown = false,
            oneWireGuard = false, useOnlyOnMetered = true, isDeletable = true, ssidEnabled = false,
            ssids = "", isSplitProxy = false
        )
        every { WireguardManager.getConfigFilesById(2) } returns WgConfigFilesImmutable(
            2, "home", "/2.conf", "", isActive = true, isCatchAll = false, isLockdown = false,
            oneWireGuard = false, useOnlyOnMetered = false, isDeletable = true, ssidEnabled = true,
            ssids = """[{"name":"HomeWiFi","type":"equal_exact"}]""", isSplitProxy = false
        )
        every { WireguardManager.getConfigFilesById(3) } returns WgConfigFilesImmutable(
            3, "office", "/3.conf", "", isActive = true, isCatchAll = false, isLockdown = false,
            oneWireGuard = false, useOnlyOnMetered = false, isDeletable = true, ssidEnabled = true,
            ssids = """[{"name":"OfficeWiFi","type":"equal_exact"}]""", isSplitProxy = false
        )

        val adapter = newAdapter(tunnel)
        adapter.pauseAndResumeProxies(
            wgConfigs = listOf(cfg1, cfg2, cfg3),
            rpnConfigs = emptySet(),
            isMobileActive = true,
            isWifiActive = true,
            ssid = "HomeWiFi"
        )

        verify(exactly = 1) { mobileProxy.resume() }
        verify(exactly = 1) { homeWifiProxy.resume() }
        verify(exactly = 1) { officeWifiProxy.pause() }
    }

    @Test
    fun `pauseAndResumeProxies skips redundant pause when restricted proxy is already TPU`() = runTest {
        mockkObject(WireguardManager)
        mockkObject(RpnProxyManager)
        every { RpnProxyManager.isRpnActive() } returns false
        every { persistentState.wgTaskerAutomationEnabled } returns false

        val tunnel = mockk<Tunnel>(relaxed = true)
        val proxies = mockk<Proxies>(relaxed = true)
        val wgProxy = mockk<Proxy>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.proxies } returns proxies
        every { proxies.getProxy("wg1") } returns wgProxy
        every { wgProxy.status() } returns Backend.TPU

        val cfg = mockk<com.celzero.bravedns.wireguard.Config>().apply { every { getId() } returns 1 }
        every { WireguardManager.getConfigFilesById(1) } returns WgConfigFilesImmutable(
            1, "mob", "/1.conf", "", isActive = true, isCatchAll = false, isLockdown = false,
            oneWireGuard = false, useOnlyOnMetered = true, isDeletable = true, ssidEnabled = false,
            ssids = "", isSplitProxy = false
        )

        val adapter = newAdapter(tunnel)
        adapter.pauseAndResumeProxies(
            wgConfigs = listOf(cfg),
            rpnConfigs = emptySet(),
            isMobileActive = false,
            isWifiActive = true,
            ssid = "HomeWiFi"
        )

        verify(exactly = 0) { wgProxy.pause() }
        verify(exactly = 0) { wgProxy.resume() }
    }

    @Test
    fun `pauseAndResumeProxies keeps not-equal only SSID rules active on mobile and ethernet while pausing on excluded or unknown wifi`() =
        runTest {
            mockkObject(WireguardManager)
            mockkObject(RpnProxyManager)
            every { RpnProxyManager.isRpnActive() } returns true
            every { persistentState.wgTaskerAutomationEnabled } returns false

            val tunnel = mockk<Tunnel>(relaxed = true)
            val proxies = mockk<Proxies>(relaxed = true)
            val wgProxy = mockk<Proxy>(relaxed = true)
            val rpn = mockk<com.celzero.firestack.backend.Rpn>(relaxed = true)
            val win = mockk<RpnProxy>(relaxed = true)
            val rpnProxy = mockk<Proxy>(relaxed = true)
            every { tunnel.isConnected } returns true
            every { tunnel.proxies } returns proxies
            every { proxies.getProxy("wg1") } returns wgProxy
            every { proxies.rpn() } returns rpn
            every { rpn.win() } returns win
            every { win.get("us-nyc") } returns rpnProxy

            val exclJson = """[{"name":"HomeWiFi","type":"notequal_exact"}]"""
            val wgCfg = mockk<com.celzero.bravedns.wireguard.Config>().apply { every { getId() } returns 1 }
            every { WireguardManager.getConfigFilesById(1) } returns WgConfigFilesImmutable(
                1, "excl", "/1.conf", "", isActive = true, isCatchAll = false, isLockdown = false,
                oneWireGuard = false, useOnlyOnMetered = false, isDeletable = true, ssidEnabled = true,
                ssids = exclJson, isSplitProxy = false
            )
            val rpnCfg = CountryConfig(
                id = "US-NYC", cc = "US", key = "us-nyc", isEnabled = true,
                mobileOnly = false, ssidBased = true, ssids = exclJson
            )

            // Mobile data -> resumes both under Option A
            every { wgProxy.status() } returns Backend.TPU
            every { wgProxy.resume() } returns true
            every { rpnProxy.status() } returns Backend.TPU
            every { rpnProxy.resume() } returns true

            val adapter = newAdapter(tunnel)
            adapter.pauseAndResumeProxies(
                wgConfigs = listOf(wgCfg),
                rpnConfigs = setOf(rpnCfg),
                isMobileActive = true,
                isWifiActive = false,
                ssid = "",
                hasActiveNetwork = true
            )
            verify(exactly = 1) { wgProxy.resume() }
            verify(exactly = 1) { rpnProxy.resume() }

            // Ethernet -> stays resumed / resumes
            adapter.pauseAndResumeProxies(
                wgConfigs = listOf(wgCfg),
                rpnConfigs = setOf(rpnCfg),
                isMobileActive = false,
                isWifiActive = false,
                ssid = "",
                hasActiveNetwork = true
            )
            verify(exactly = 2) { wgProxy.resume() }
            verify(exactly = 2) { rpnProxy.resume() }

            // Excluded Wi-Fi HomeWiFi -> pauses both
            every { wgProxy.status() } returns Backend.TOK
            every { wgProxy.pause() } returns true
            every { rpnProxy.status() } returns Backend.TOK
            every { rpnProxy.pause() } returns true

            adapter.pauseAndResumeProxies(
                wgConfigs = listOf(wgCfg),
                rpnConfigs = setOf(rpnCfg),
                isMobileActive = false,
                isWifiActive = true,
                ssid = "HomeWiFi",
                hasActiveNetwork = true
            )
            verify(exactly = 1) { wgProxy.pause() }
            verify(exactly = 1) { rpnProxy.pause() }

            // Wi-Fi with unknown SSID -> fail closed (pauses)
            adapter.pauseAndResumeProxies(
                wgConfigs = listOf(wgCfg),
                rpnConfigs = setOf(rpnCfg),
                isMobileActive = false,
                isWifiActive = true,
                ssid = "",
                hasActiveNetwork = true
            )
            verify(exactly = 2) { wgProxy.pause() }
            verify(exactly = 2) { rpnProxy.pause() }
        }

    @Test
    fun `startRemoteService restarts when bindHost changes and prefers localAddr port over configuredPort`() =
        runTest {
            val tunnel = mockk<Tunnel>(relaxed = true)
            val (adapter, services, server) = listenerAdapter(tunnel)
            every { server.localAddr } returns "192.168.1.10:49152"
            every { persistentState.remoteSvcSocks5Port } returns 1080

            val first = async {
                adapter.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.SOCKS5,
                    RemoteServiceConfig(port = 1080),
                    bindHost = "192.168.1.10"
                )
            }
            advanceUntilIdle()
            val firstInfo = first.await()
            assertNotNull(firstInfo)
            assertEquals("49152", firstInfo?.port)
            verify(exactly = 1) {
                services.addServer(Backend.SVCSOCKS5, Backend.SVCSOCKS5, "socks5://192.168.1.10:1080")
            }

            // Re-calling with same bindHost and config rebridges without restarting
            val sameSpec = async {
                adapter.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.SOCKS5,
                    RemoteServiceConfig(port = 1080),
                    bindHost = "192.168.1.10"
                )
            }
            advanceUntilIdle()
            assertNotNull(sameSpec.await())
            verify(exactly = 1) { services.addServer(any(), any(), any()) }

            // Changing bindHost discards old listener and starts fresh bound to the new LAN IP
            every { server.localAddr } returns "192.168.1.99:1080"
            val rebound = async {
                adapter.startRemoteService(
                    GoVpnAdapter.RemoteServiceType.SOCKS5,
                    RemoteServiceConfig(port = 1080),
                    bindHost = "192.168.1.99"
                )
            }
            advanceUntilIdle()
            val reboundInfo = rebound.await()
            assertNotNull(reboundInfo)
            assertEquals("1080", reboundInfo?.port)
            verify(atLeast = 1) { server.stop() }
            verify(exactly = 1) {
                services.addServer(Backend.SVCSOCKS5, Backend.SVCSOCKS5, "socks5://192.168.1.99:1080")
            }
        }

    @Test
    fun `tunnel lifecycle methods log structured EventType and cause details`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true
        val resolver = mockk<DNSResolver>(relaxed = true)
        every { tunnel.resolver } returns resolver
        val transport = mockk<DNSTransport>(relaxed = true)
        every { resolver.get(Backend.Preferred) } returns transport
        every { transport.id() } returns Backend.Preferred
        every { transport.status() } returns 0
        every { appConfig.getBraveMode() } returns AppConfig.BraveMode.DNS_FIREWALL
        every { persistentState.enableDnsAlg } returns true
        every { persistentState.splitDns } returns false

        val adapter = spyk(newAdapter(tunnel), recordPrivateCalls = true)
        coEvery { adapter.initResolverProxiesPcap(any(), any(), any()) } just Runs
        every { adapter.setTunMode(any(), any(), any()) } just Runs

        assertTrue(adapter.updateLinkAndRoutes(11L, 1500, 1400, 3L, cause = "nwConnect"))
        assertTrue(adapter.restartTunnel(12L, 1500, 1400, 3L, cause = "lockdown"))
        adapter.unlink(cause = "restartVpn:lockdown")
        assertTrue(adapter.updateTun(tunnelOptions(), cause = "onStartCommand"))
        adapter.refreshResolvers(cause = "uiRefresh")
        adapter.setDnsAlg(cause = "pref:DNS_ALG")
        adapter.closeTun(cause = "stopVpn:home")

        coVerify(exactly = 1) {
            adapter.initResolverProxiesPcap(any(), "updateTun:onStartCommand", false)
        }
        verify(exactly = 1) {
            adapter.setTunMode(any(), "updateTun:onStartCommand", false)
        }
        verify(exactly = 0) {
            eventLogger.log(
                any(),
                any(),
                "update link (nwConnect)",
                any(),
                any(),
                any()
            )
            eventLogger.log(
                any(),
                any(),
                "restart tunnel (lockdown)",
                any(),
                any(),
                any()
            )
            eventLogger.log(
                any(),
                any(),
                "update tun (onStartCommand)",
                any(),
                any(),
                any()
            )
        }
        verify {
            eventLogger.log(
                EventType.TUN_UPDATE,
                Severity.MEDIUM,
                "tunnel unlinked (restartVpn:lockdown)",
                EventSource.VPN,
                false,
                "cause=restartVpn:lockdown"
            )
            eventLogger.log(
                EventType.DNS_SERVER_CHANGE,
                Severity.LOW,
                "refresh resolvers (uiRefresh)",
                EventSource.VPN,
                false,
                match { it.contains("cause=uiRefresh") && it.contains("mainDnsOK=true") }
            )
            eventLogger.log(
                EventType.DNS_SERVER_CHANGE,
                Severity.LOW,
                "set dns alg (pref:DNS_ALG)",
                EventSource.VPN,
                false,
                match { it.contains("cause=pref:DNS_ALG") && it.contains("enableDnsAlg=true") }
            )
            eventLogger.log(
                EventType.TUN_CLOSED,
                Severity.MEDIUM,
                "tunnel disconnected (stopVpn:home)",
                EventSource.VPN,
                false,
                "cause=stopVpn:home"
            )
        }
    }

    @Test
    fun `tunnel failure paths record lastTunnelError and log TUN_ERROR or DNS_FAIL`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.setLinkAndRoutes2(any(), any(), any(), any()) } throws IllegalStateException("bad link")
        every { tunnel.restart(any(), any(), any(), any()) } throws IllegalStateException("bad restart")
        every { tunnel.unlink() } throws IllegalStateException("bad unlink")

        val adapter = newAdapter(tunnel)
        assertFalse(adapter.updateLinkAndRoutes(11L, 1500, 1400, 3L, cause = "nwChg"))
        assertTrue(adapter.lastTunnelError?.contains("IllegalStateException: bad link") == true)

        assertFalse(adapter.restartTunnel(12L, 1500, 1400, 3L, cause = "lockdown"))
        assertTrue(adapter.lastTunnelError?.contains("IllegalStateException: bad restart") == true)

        adapter.unlink(cause = "preEstablish")

        every { tunnel.isConnected } returns false
        assertFalse(adapter.setSystemDns(listOf("1.1.1.1"), cause = "sysDns:nwConnect"))

        verify {
            eventLogger.log(
                EventType.TUN_ERROR,
                Severity.HIGH,
                "update link failed (nwChg)",
                EventSource.VPN,
                false,
                match { it.contains("cause=nwChg") && it.contains("bad link") }
            )
            eventLogger.log(
                EventType.TUN_ERROR,
                Severity.HIGH,
                "restart tunnel failed (lockdown)",
                EventSource.VPN,
                false,
                match { it.contains("cause=lockdown") && it.contains("bad restart") }
            )
            eventLogger.log(
                EventType.TUN_ERROR,
                Severity.HIGH,
                "tunnel unlink error (preEstablish)",
                EventSource.VPN,
                false,
                match { it.contains("cause=preEstablish") && it.contains("bad unlink") }
            )
            eventLogger.log(
                EventType.DNS_FAIL,
                Severity.CRITICAL,
                "set system dns failed (sysDns:nwConnect)",
                EventSource.VPN,
                false,
                match { it.contains("cause=sysDns:nwConnect") && it.contains("Tunnel is not connected") }
            )
        }
    }

    @Test
    fun `refreshRpnProxy forwards cause to refreshResolvers and logs cause in event`() = runTest {
        val tunnel = mockk<Tunnel>(relaxed = true)
        val proxies = mockk<Proxies>(relaxed = true)
        val rpn = mockk<com.celzero.firestack.backend.Rpn>(relaxed = true)
        val win = mockk<RpnProxy>(relaxed = true)
        val resolver = mockk<DNSResolver>(relaxed = true)
        val transport = mockk<DNSTransport>(relaxed = true)

        every { tunnel.isConnected } returns true
        every { tunnel.proxies } returns proxies
        every { proxies.rpn() } returns rpn
        every { rpn.win() } returns win
        every { tunnel.resolver } returns resolver
        every { resolver.get(Backend.Preferred) } returns transport
        every { transport.id() } returns Backend.Preferred
        every { transport.status() } returns 0

        val adapter = newAdapter(tunnel)
        assertTrue(adapter.refreshRpnProxy(Backend.RpnWin, cause = "ui:proxySettings"))

        verify(exactly = 1) { win.refresh() }
        verify(exactly = 1) { resolver.refresh() }
        verify {
            eventLogger.log(
                EventType.DNS_SERVER_CHANGE,
                Severity.LOW,
                "refresh resolvers (rpnRefresh:ui:proxySettings)",
                EventSource.VPN,
                false,
                match { it.contains("cause=rpnRefresh:ui:proxySettings") }
            )
        }
    }

    @Test
    fun `refreshAndReAddProxies with RPN proxy in TNT state propagates rpnTnt cause to refreshResolvers`() = runTest {
        GlobalProxyHandler.stop()
        mockkObject(WireguardManager)
        mockkObject(RpnProxyManager)
        every { WireguardManager.getActiveConfigs() } returns emptyList()
        every { RpnProxyManager.isRpnActive() } returns true
        val rpnCfg = CountryConfig(
            id = "US-NYC",
            cc = "US",
            key = "us-nyc",
            isEnabled = true
        )
        coEvery { RpnProxyManager.getEnabledConfigs() } returns setOf(rpnCfg)
        every { appConfig.isCustomSocks5Enabled() } returns false
        every { appConfig.isCustomHttpProxyEnabled() } returns false
        every { appConfig.isOrbotProxyEnabled() } returns false

        val tunnel = mockk<Tunnel>(relaxed = true)
        val proxies = mockk<Proxies>(relaxed = true)
        val rpn = mockk<com.celzero.firestack.backend.Rpn>(relaxed = true)
        val win = mockk<RpnProxy>(relaxed = true)
        val childProxy = mockk<Proxy>(relaxed = true)
        val resolver = mockk<DNSResolver>(relaxed = true)
        val transport = mockk<DNSTransport>(relaxed = true)

        every { tunnel.isConnected } returns true
        every { tunnel.proxies } returns proxies
        every { proxies.refreshProxies() } returns ""
        every { proxies.rpn() } returns rpn
        every { rpn.win() } returns win
        every { win.get("us-nyc") } returns childProxy
        every { childProxy.status() } returns Backend.TNT
        every { tunnel.resolver } returns resolver
        every { resolver.get(Backend.Preferred) } returns transport
        every { transport.id() } returns Backend.Preferred
        every { transport.status() } returns 0

        val adapter = newAdapter(tunnel)
        adapter.refreshAndReAddProxies(cause = "nwChange")

        verify(exactly = 1) { childProxy.refresh() }
        verify(exactly = 1) { resolver.refresh() }
        verify {
            eventLogger.log(
                EventType.DNS_SERVER_CHANGE,
                Severity.LOW,
                "refresh resolvers (rpnRefresh:rpnTnt:nwChange)",
                EventSource.VPN,
                false,
                match { it.contains("cause=rpnRefresh:rpnTnt:nwChange") }
            )
        }
        GlobalProxyHandler.stop()
    }

    @Test
    fun `setRDNS non-init flushes pending remote blocklist and calls addTransport with pendingRdnsBlocklist`() =
        runTest {
            val timestamp = 123456L
            val remoteDir = File(
                context.filesDir.canonicalPath +
                    File.separator +
                    Constants.REMOTE_BLOCKLIST_DOWNLOAD_FOLDER_NAME +
                    File.separator +
                    timestamp
            )
            remoteDir.mkdirs()
            File(remoteDir, Constants.FILE_TAG).writeText("{}")

            try {
                mockkObject(RethinkBlocklistManager)
                coEvery { RethinkBlocklistManager.getSelectedFileTagsRemote() } returns listOf(1)
                every { persistentState.remoteBlocklistTimestamp } returns timestamp
                every { persistentState.rdnsPlusApplyPending } returns true
                every { persistentState.blocklistEnabled } returns false
                coEvery { appConfig.getRethinkPlusEndpoint() } returns RethinkDnsEndpoint(
                    Constants.RETHINK_DNS_PLUS,
                    Constants.RETHINK_BASE_URL_SKY,
                    0,
                    "",
                    true,
                    false,
                    0,
                    0,
                    0L
                )
                coEvery { appConfig.isRethinkDnsPlusConnected() } returns true

                val tunnel = mockk<Tunnel>(relaxed = true)
                val resolver = mockk<DNSResolver>(relaxed = true)
                val remote = mockk<RDNS>(relaxed = true)
                every { tunnel.isConnected } returns true
                every { tunnel.resolver } returns resolver
                every { resolver.rdnsRemote } returns remote
                every { remote.flagsToStamp(any(), any()) } returns "1:test"

                val adapter = spyk(newAdapter(tunnel), recordPrivateCalls = true)
                coEvery { adapter.addTransport(any()) } just Runs

                adapter.setRDNS(fromInit = false)

                coVerify(exactly = 1) { adapter.addTransport("pendingRdnsBlocklist") }
            } finally {
                remoteDir.deleteRecursively()
            }
        }

    @Test
    fun `removeWgProxy untracks id and skips removeResolver when proxies handle is null`() = runTest {
        GlobalProxyHandler.stop()
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.proxies } returns null
        GlobalProxyHandler.track(ProxyManager.ID_WG_BASE + "7")

        val adapter = spyk(newAdapter(tunnel), recordPrivateCalls = true)
        adapter.removeWgProxy(7)

        assertFalse(GlobalProxyHandler.stats().contains("wg7"))
        verify(exactly = 0) { adapter["removeResolver"](ProxyManager.ID_WG_BASE + "7") }
        GlobalProxyHandler.stop()
    }
}
