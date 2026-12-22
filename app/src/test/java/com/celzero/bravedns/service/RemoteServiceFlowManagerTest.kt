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

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celzero.bravedns.database.LogDatabase
import com.celzero.bravedns.database.RemoteServiceLogRepository
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.shadows.ShadowGoSeq
import com.celzero.bravedns.shadows.ShadowServerSummary
import com.celzero.bravedns.shadows.ShadowTab
import com.celzero.bravedns.util.Protocol
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.ServerSummary
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(
    sdk = [28],
    manifest = Config.NONE,
    shadows = [ShadowBackend::class, ShadowGoSeq::class, ShadowTab::class, ShadowServerSummary::class],
)
class RemoteServiceFlowManagerTest {

    private lateinit var db: LogDatabase
    private lateinit var repository: RemoteServiceLogRepository
    private lateinit var persistentState: PersistentState
    private var logsEnabled = true

    @Before
    fun setUp() {
        stopKoin()
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, LogDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = RemoteServiceLogRepository(db.remoteServiceLogDAO())
        logsEnabled = true
        persistentState = mockk(relaxed = true)
        every { persistentState.logsEnabled } answers { logsEnabled }

        startKoin {
            modules(
                module {
                    single { repository }
                    single { persistentState }
                },
            )
        }
    }

    @After
    fun tearDown() {
        runBlocking { RemoteServiceFlowManager.awaitIdleForTest() }
        stopKoin()
        db.close()
    }

    @Test
    fun `handleSvcRoute always allows and preserves non-empty cid`() {
        logsEnabled = false
        val tab = RemoteServiceFlowManager.handleSvcRoute(
            sid = "svcsocks51",
            pid = "win",
            cid = "cid-42",
            network = "tcp",
            sipport = "192.168.1.5:51234",
            dipport = "example.com:443",
        )

        assertEquals("cid-42", tab.cid)
        assertFalse(tab.block)
    }

    @Test
    fun `handleSvcRoute generates fallback cid when input cid is empty`() {
        logsEnabled = false
        val tab = RemoteServiceFlowManager.handleSvcRoute(
            sid = "svchttp1",
            pid = "win",
            cid = "",
            network = "tcp6",
            sipport = "[fe80::1]:51234",
            dipport = "[2606:4700:4700::1111]:443",
        )

        assertTrue(tab.cid.startsWith("svc-"))
        assertFalse(tab.block)
    }

    @Test
    fun `handleSvcRoute and handleSvcComplete persist in FIFO order and update summary in ms by cid`() = runBlocking {
        logsEnabled = true
        val tab = RemoteServiceFlowManager.handleSvcRoute(
            sid = "svcsocks51",
            pid = "win",
            cid = "cid-fifo-1",
            network = "tcp6",
            sipport = "[fe80::1]:54321",
            dipport = "api.example.com:8443",
        )
        assertEquals("cid-fifo-1", tab.cid)
        assertFalse(tab.block)

        val summary = ServerSummary().apply {
            cid = "cid-fifo-1"
            sid = "svcsocks51"
            type = "socks5"
            pid = "win-fr"
            rx = 4096L
            tx = 1024L
            duration = 320L
            msg = "closed"
        }
        RemoteServiceFlowManager.handleSvcComplete(summary)
        RemoteServiceFlowManager.awaitIdleForTest()

        val row = repository.getByConnId("cid-fifo-1")
        assertNotNull(row)
        assertEquals(Backend.SVCSOCKS5, row!!.serviceType)
        assertEquals("fe80::1", row.clientIp)
        assertEquals(54321, row.clientPort)
        assertEquals("api.example.com", row.targetHost)
        assertEquals(8443, row.targetPort)
        assertEquals(Protocol.TCP.protocolType, row.protocol)
        assertEquals("win-fr", row.proxyId)
        assertEquals(4096L, row.downloadBytes)
        assertEquals(1024L, row.uploadBytes)
        assertEquals(320L, row.durationMs)
        assertEquals("closed", row.message)
        assertTrue(row.isCompleted)
    }

    @Test
    fun `handleSvcComplete inserts completed fallback row when cid was not previously logged`() = runBlocking {
        logsEnabled = true
        val summary = ServerSummary().apply {
            cid = "cid-missing"
            sid = "svchttp1"
            type = ""
            pid = "win"
            rx = 900L
            tx = 300L
            duration = 85L
            msg = "timeout"
        }
        RemoteServiceFlowManager.handleSvcComplete(summary)
        RemoteServiceFlowManager.awaitIdleForTest()

        val row = repository.getByConnId("cid-missing")
        assertNotNull(row)
        assertTrue(row!!.isCompleted)
        assertEquals(Backend.SVCHTTP, row.serviceType)
        assertEquals(900L, row.downloadBytes)
        assertEquals(300L, row.uploadBytes)
        assertEquals(85L, row.durationMs)
        assertEquals("timeout", row.message)
    }

    @Test
    fun `handleSvcComplete ignores null summary and empty cid`() = runBlocking {
        RemoteServiceFlowManager.handleSvcComplete(null)

        val emptySummary = ServerSummary().apply {
            cid = ""
        }
        RemoteServiceFlowManager.handleSvcComplete(emptySummary)
        RemoteServiceFlowManager.awaitIdleForTest()

        assertNull(repository.getByConnId(""))
    }

    @Test
    fun `handleSvcRoute and handleSvcComplete skip DB writes when logsEnabled is false`() = runBlocking {
        logsEnabled = false
        val tab = RemoteServiceFlowManager.handleSvcRoute(
            sid = "svchttp1",
            pid = "win",
            cid = "cid-nolog",
            network = "tcp",
            sipport = "192.168.1.9:1234",
            dipport = "example.org:80",
        )
        assertEquals("cid-nolog", tab.cid)
        assertFalse(tab.block)

        val summary = ServerSummary().apply {
            cid = "cid-nolog"
            sid = "svchttp1"
            type = "http"
            pid = "win"
            rx = 100L
            tx = 50L
            duration = 10L
        }
        RemoteServiceFlowManager.handleSvcComplete(summary)
        RemoteServiceFlowManager.awaitIdleForTest()

        assertNull(repository.getByConnId("cid-nolog"))
    }

    @Test
    fun `markOrphanedActiveClosed closes active rows and is safe when koin is stopped`() = runBlocking {
        logsEnabled = true
        RemoteServiceFlowManager.handleSvcRoute(
            sid = "svcsocks51",
            pid = "win",
            cid = "cid-orphan",
            network = "tcp",
            sipport = "192.168.1.9:1234",
            dipport = "example.org:443",
        )
        RemoteServiceFlowManager.awaitIdleForTest()

        RemoteServiceFlowManager.markOrphanedActiveClosed()
        RemoteServiceFlowManager.awaitIdleForTest()

        val row = repository.getByConnId("cid-orphan")
        assertNotNull(row)
        assertTrue(row!!.isCompleted)
        assertEquals("session ended", row.message)

        stopKoin()
        RemoteServiceFlowManager.markOrphanedActiveClosed()
        RemoteServiceFlowManager.awaitIdleForTest()
    }

    @Test
    fun `parseNetworkProtocol and resolveServiceType normalize variants cleanly`() {
        assertEquals(Protocol.TCP.protocolType, RemoteServiceFlowManager.parseNetworkProtocol("tcp"))
        assertEquals(Protocol.TCP.protocolType, RemoteServiceFlowManager.parseNetworkProtocol("tcp6"))
        assertEquals(Protocol.UDP.protocolType, RemoteServiceFlowManager.parseNetworkProtocol("udp4"))
        assertEquals(Protocol.ICMP.protocolType, RemoteServiceFlowManager.parseNetworkProtocol("icmp"))
        assertEquals(Protocol.ICMPV6.protocolType, RemoteServiceFlowManager.parseNetworkProtocol("icmpv6"))
        assertEquals(Protocol.OTHER.protocolType, RemoteServiceFlowManager.parseNetworkProtocol("unknown"))

        assertEquals(Backend.SVCSOCKS5, RemoteServiceFlowManager.resolveServiceType("svcsocks51"))
        assertEquals(Backend.SVCHTTP, RemoteServiceFlowManager.resolveServiceType("svchttp2"))
        assertEquals("custom-svc", RemoteServiceFlowManager.resolveServiceType("custom-svc"))
    }

    @Test
    fun `isAllowedLanPeer accepts RFC1918, ULA, link-local, loopback and IPv4-mapped LAN while rejecting non-LAN`() {
        // Allowed peers
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("127.0.0.1"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("::1"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("[::1]"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("10.0.0.42"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("172.16.0.1"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("172.31.255.254"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("192.168.1.55"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("169.254.10.20"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("fe80::1%wlan0"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("[fe80::1234%eth0]"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("fd00::1"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("fc00::abcd"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("100.64.0.1"))
        assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("::ffff:192.168.1.10"))

        // Rejected peers
        assertFalse(RemoteServiceFlowManager.isAllowedLanPeer(""))
        assertFalse(RemoteServiceFlowManager.isAllowedLanPeer("   "))
        assertFalse(RemoteServiceFlowManager.isAllowedLanPeer("not-an-ip"))
        assertFalse(RemoteServiceFlowManager.isAllowedLanPeer("0.0.0.0"))
        assertFalse(RemoteServiceFlowManager.isAllowedLanPeer("8.8.8.8"))
        assertFalse(RemoteServiceFlowManager.isAllowedLanPeer("172.15.255.255"))
        assertFalse(RemoteServiceFlowManager.isAllowedLanPeer("172.32.0.1"))
        assertFalse(RemoteServiceFlowManager.isAllowedLanPeer("2606:4700:4700::1111"))
        assertFalse(RemoteServiceFlowManager.isAllowedLanPeer("::ffff:8.8.8.8"))
        assertFalse(RemoteServiceFlowManager.isAllowedLanPeer("::"))
        assertFalse(RemoteServiceFlowManager.isAllowedLanPeer("192.168.1.0/24"))
    }

    @Test
    fun `handleSvcRoute blocks public IPv4, public IPv6 and empty peer and records blocked log`() = runBlocking {
        logsEnabled = true
        val blockedPublicV4 = RemoteServiceFlowManager.handleSvcRoute(
            sid = "svcsocks51",
            pid = "win",
            cid = "cid-pub-v4",
            network = "tcp",
            sipport = "8.8.8.8:51234",
            dipport = "example.com:443",
        )
        assertTrue(blockedPublicV4.block)
        assertEquals("cid-pub-v4", blockedPublicV4.cid)

        val blockedPublicV6 = RemoteServiceFlowManager.handleSvcRoute(
            sid = "svchttp1",
            pid = "win",
            cid = "cid-pub-v6",
            network = "tcp6",
            sipport = "[2001:db8::1]:51234",
            dipport = "example.com:443",
        )
        assertTrue(blockedPublicV6.block)
        assertEquals("cid-pub-v6", blockedPublicV6.cid)

        val blockedEmpty = RemoteServiceFlowManager.handleSvcRoute(
            sid = "svcsocks51",
            pid = "win",
            cid = "cid-empty",
            network = "tcp",
            sipport = "",
            dipport = "example.com:443",
        )
        assertTrue(blockedEmpty.block)

        RemoteServiceFlowManager.awaitIdleForTest()

        val row = repository.getByConnId("cid-pub-v4")
        assertNotNull(row)
        assertTrue(row!!.isBlocked)
        assertTrue(row.isCompleted)
        assertEquals("non-LAN peer blocked", row.message)
    }

    @Test
    fun `on-link prefixes strip IPv6 zones and match IPv4-mapped peers`() {
        val scopedBytes = byteArrayOf(
            0xFE.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 1,
        )
        val scopedV6 = java.net.Inet6Address.getByAddress("fe80::1", scopedBytes, 1)
        val publicV4Prefix = java.net.InetAddress.getByName("198.51.100.0")
        try {
            RemoteServiceFlowManager.setActiveLanPrefixes(
                listOf(scopedV6 to 64, publicV4Prefix to 24),
            )
            assertTrue(RemoteServiceFlowManager.isAllowedLanPeer("::ffff:198.51.100.25"))
            assertFalse(RemoteServiceFlowManager.isAllowedLanPeer("::ffff:203.0.113.5"))
        } finally {
            RemoteServiceFlowManager.setActiveLanPrefixes(emptyList())
        }
    }
}
