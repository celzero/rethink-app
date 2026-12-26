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
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkerParameters
import com.celzero.bravedns.backup.BackupAgent
import com.celzero.bravedns.backup.BackupHelper
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.ProxyAppMappingRepository
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.database.WgConfigFiles
import com.celzero.bravedns.database.WgConfigFilesImmutable
import com.celzero.bravedns.database.WgConfigFilesRepository
import com.celzero.bravedns.database.WgHopMapRepository
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.shadows.ShadowGoSeq
import com.celzero.bravedns.util.InstalledAppsPermission
import com.celzero.bravedns.wireguard.Config
import com.celzero.bravedns.wireguard.KeyPair
import com.celzero.bravedns.wireguard.Peer
import com.celzero.bravedns.wireguard.WgConfigExporter
import com.celzero.bravedns.wireguard.WgHopManager
import com.celzero.bravedns.wireguard.WgInterface
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.WgKey
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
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
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import org.robolectric.annotation.Config as RobolectricConfig

@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@RobolectricConfig(sdk = [28], shadows = [ShadowBackend::class, ShadowGoSeq::class])
class WireguardPortabilityAndExportTest : KoinTest {

    companion object {
        // WireguardManager is a Kotlin object whose `by inject()` delegates resolve once and
        // cache the injected instances across test methods, so share these mocks.
        private val mockDb: WgConfigFilesRepository = mockk(relaxed = true)
        private val mockWgHopMapDb: WgHopMapRepository = mockk(relaxed = true)
        private val mockContext: Context = mockk(relaxed = true)
        private val mockAppConfig: AppConfig = mockk(relaxed = true)
        private val mockPersistentState: PersistentState = mockk(relaxed = true)
    }

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var filesDir: File

    private val sampleWgConfig = """
        [Interface]
        PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
        Address = 10.0.0.2/32

        [Peer]
        PublicKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=
        AllowedIPs = 0.0.0.0/0
        Endpoint = 1.2.3.4:51820
    """.trimIndent() + "\n"

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)

        filesDir = tempFolder.newFolder("app_files")
        clearMocks(mockDb, mockWgHopMapDb, mockContext, mockAppConfig, mockPersistentState)

        every { mockContext.applicationContext } returns mockContext
        every { mockContext.filesDir } returns filesDir
        every { mockPersistentState.wireguardPlainFileMigrationDone } returns true
        every { mockPersistentState.goLoggerLevel } returns 0

        startKoin {
            modules(module {
                single { mockPersistentState }
                single { mockDb }
                single { mockContext }
                single { mockAppConfig }
                single { mockWgHopMapDb }
                single<ProxyAppMappingRepository> { mockk(relaxed = true) }
            })
        }

        coEvery { mockDb.getLastAddedConfigId() } returns 0
        coEvery { mockDb.getWgConfigs() } returns emptyList()
        coEvery { mockDb.update(any()) } just Runs
        coEvery { mockDb.updateConfigPath(any(), any()) } just Runs
        coEvery { mockDb.deleteConfig(any()) } just Runs
        coEvery { mockDb.disableConfig(any()) } just Runs
        coEvery { mockWgHopMapDb.deleteBySrcOrHop(any()) } just Runs

        every { mockAppConfig.removeProxy(AppConfig.ProxyType.WIREGUARD, AppConfig.ProxyProvider.WIREGUARD) } just Runs

        mockkObject(ProxyManager)
        coEvery { ProxyManager.removeProxyId(any()) } just Runs

        mockkObject(WgHopManager)
        coEvery { WgHopManager.handleWgDelete(any()) } just Runs

        mockkObject(VpnController)
        coEvery { VpnController.removeWireGuardProxy(any()) } just Runs

        mockBackendKeys()
        runBlocking { WireguardManager.awaitInit() }
        clearWireguardManagerState()
    }

    @After
    fun tearDown() {
        clearWireguardManagerState()
        Dispatchers.resetMain()
        stopKoin()
        unmockkAll()
    }

    private fun mockBackendKeys() {
        mockkStatic(Backend::class)
        every { Backend.newWgPrivateKeyOf(any()) } answers {
            val b64 = firstArg<String>()
            mockk<WgKey>(relaxed = true) {
                every { base64() } returns b64
                every { hex() } returns "aa".repeat(32)
                every { mult() } returns mockk(relaxed = true) {
                    every { base64() } returns "pub_$b64"
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun clearWireguardManagerState() {
        val mappingsField = WireguardManager::class.java.getDeclaredField("mappings")
        mappingsField.isAccessible = true
        (mappingsField.get(WireguardManager) as CopyOnWriteArraySet<WgConfigFilesImmutable>).clear()

        val configsField = WireguardManager::class.java.getDeclaredField("configs")
        configsField.isAccessible = true
        (configsField.get(WireguardManager) as CopyOnWriteArraySet<Config>).clear()

        val lastIdField = WireguardManager::class.java.getDeclaredField("lastAddedConfigId")
        lastIdField.isAccessible = true
        lastIdField.set(WireguardManager, 0)
    }

    @Test
    fun `performRestore rebases foreign configPath and updates db without deleting config`() = runBlocking {
        val tempWgDir = File(filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "7.conf").writeText(sampleWgConfig)

        val foreignPath = "/data/user/10/com.other.pkg/files/wireguard/wg7.conf"
        val dbEntry = WgConfigFiles(
            id = 7,
            name = "ForeignWg",
            configPath = foreignPath,
            serverResponse = "",
            isActive = false,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(dbEntry)

        WireguardManager.performRestore()

        val canonicalTarget = File(File(filesDir, "wireguard"), "wg7.conf")
        assertTrue("Restored canonical file must exist", canonicalTarget.exists())
        assertEquals(sampleWgConfig, canonicalTarget.readText())
        assertFalse("temp_wireguard should be removed after restore", tempWgDir.exists())

        coVerify(exactly = 1) {
            mockDb.update(match { it.id == 7 && it.configPath == canonicalTarget.absolutePath })
        }
        coVerify(exactly = 0) { mockDb.deleteConfig(7) }
    }

    @Test
    fun `performRestore matches wg-id-conf staged naming fallback and removes temp_wireguard`() = runBlocking {
        val tempWgDir = File(filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "wg9.conf").writeText(sampleWgConfig)

        val dbEntry = WgConfigFiles(
            id = 9,
            name = "StagedFallback",
            configPath = "/old/path/wg9.conf",
            serverResponse = "",
            isActive = false,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(dbEntry)

        WireguardManager.performRestore()

        val canonicalTarget = File(File(filesDir, "wireguard"), "wg9.conf")
        assertTrue("Restored canonical file must exist", canonicalTarget.exists())
        assertEquals(sampleWgConfig, canonicalTarget.readText())
        assertFalse("temp_wireguard must be deleted cleanly", tempWgDir.exists())
        coVerify(exactly = 1) {
            mockDb.update(match { it.id == 9 && it.configPath == canonicalTarget.absolutePath })
        }
    }

    @Test
    fun `load with forceRefresh rebases stale foreign configPath when canonical file exists`() = runBlocking {
        val wgDir = File(filesDir, "wireguard").apply { mkdirs() }
        val canonicalFile = File(wgDir, "wg5.conf")
        canonicalFile.writeText(sampleWgConfig)

        val staleEntry = WgConfigFiles(
            id = 5,
            name = "StalePath",
            configPath = "/data/user/10/com.other.pkg/files/wireguard/wg5.conf",
            serverResponse = "",
            isActive = false,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(staleEntry)

        val loadedCount = WireguardManager.load(forceRefresh = true)

        assertEquals(1, loadedCount)
        coVerify(exactly = 1) {
            mockDb.updateConfigPath(5, canonicalFile.absolutePath)
        }
        coVerify(exactly = 0) { mockDb.update(any()) }
        val mapping = WireguardManager.getAllMappings().find { it.id == 5 }
        assertNotNull(mapping)
        assertEquals(canonicalFile.absolutePath, mapping!!.configPath)
    }

    @Test
    fun `deleteAllConfigs deletes ghost DB rows absent from in-memory configs`() = runBlocking {
        val ghostEntry = WgConfigFiles(
            id = 11,
            name = "GhostConfig",
            configPath = "/nonexistent/wg11.conf",
            serverResponse = "",
            isActive = false,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(ghostEntry)

        WireguardManager.deleteAllConfigs()

        coVerify(exactly = 1) { mockDb.deleteConfig(11) }
        coVerify(exactly = 1) { mockWgHopMapDb.deleteAllWgMappings() }
        coVerify(exactly = 0) { mockWgHopMapDb.deleteAll() }
        verify(exactly = 1) { mockAppConfig.removeProxy(AppConfig.ProxyType.WIREGUARD, AppConfig.ProxyProvider.WIREGUARD) }
    }

    @Test
    fun `deleteAllConfigs deletes only wg hop mappings when no wg configs exist`() = runBlocking {
        coEvery { mockDb.getWgConfigs() } returns emptyList()
        coEvery { mockWgHopMapDb.deleteAllWgMappings() } just Runs

        WireguardManager.deleteAllConfigs()

        coVerify(exactly = 1) { mockWgHopMapDb.deleteAllWgMappings() }
        coVerify(exactly = 0) { mockWgHopMapDb.deleteAll() }
    }

    @Test
    fun `backupWireGuardConfig backs up from Room DB and canonical fallback when in-memory mappings empty`() = runBlocking {
        val wgDir = File(filesDir, "wireguard").apply { mkdirs() }
        val canonicalFile = File(wgDir, "wg12.conf")
        canonicalFile.writeText(sampleWgConfig)

        val dbEntry = WgConfigFiles(
            id = 12,
            name = "DbOnlyConfig",
            configPath = "/stale/foreign/wg12.conf",
            serverResponse = "",
            isActive = false,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(dbEntry)
        assertTrue(WireguardManager.getAllMappings().isEmpty())

        val backupTempDir = tempFolder.newFolder("backup_temp")
        val agent = BackupAgent(mockContext, mockk<WorkerParameters>(relaxed = true))
        val success = agent.backupWireGuardConfig(backupTempDir)

        assertTrue(success)
        val backedUpFile = File(File(backupTempDir, BackupHelper.BACKUP_WG_DIR), "12.conf")
        assertTrue("Backed up 12.conf must exist", backedUpFile.exists())
        assertEquals(sampleWgConfig, backedUpFile.readText())
        assertTrue(agent.filesPathToZip.contains(backedUpFile.absolutePath))
    }

    @Test
    fun `WgInterface toWgQuickString emits search domain DNS and round-trips through Config parse`() {
        val key = Backend.newWgPrivateKeyOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
        val wgInterface = WgInterface.Builder()
            .setKeyPair(KeyPair(key))
            .parseAddresses("10.0.0.2/32")
            .parseDnsServers("corp.local")
            .build()

        assertTrue(wgInterface.dnsServers.isEmpty())
        assertTrue(wgInterface.dnsSearchDomains.contains("corp.local"))

        val quickInterface = wgInterface.toWgQuickString()
        assertTrue("Expected DNS = corp.local in:\n$quickInterface", quickInterface.contains("DNS = corp.local\n"))

        val peer = Peer.Builder()
            .parsePublicKey("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=")
            .parseAllowedIPs("0.0.0.0/0")
            .parseEndpoint("1.2.3.4:51820")
            .build()
        val config = Config.Builder()
            .setId(1)
            .setName("CorpTest")
            .setInterface(wgInterface)
            .addPeer(peer)
            .build()

        val serialized = config.toWgQuickString()
        val reparsed = Config.parse(ByteArrayInputStream(serialized.toByteArray(Charsets.UTF_8)))
        assertTrue(reparsed.getInterface()!!.dnsServers.isEmpty())
        assertEquals(setOf("corp.local"), reparsed.getInterface()!!.dnsSearchDomains)
    }

    @Test
    fun `WgConfigExporter sanitizeFileName formatConfigForExport and generateQrBitmap behave as expected`() {
        assertEquals("My_VPN_Home.conf", WgConfigExporter.sanitizeFileName("My VPN @ Home! ", 1))
        assertEquals("work.conf", WgConfigExporter.sanitizeFileName("work.conf", 2))
        assertEquals("work.conf", WgConfigExporter.sanitizeFileName("work.CONF", 3))
        assertEquals("wg42.conf", WgConfigExporter.sanitizeFileName("   ///   ", 42))

        val parsed = Config.parse(ByteArrayInputStream(sampleWgConfig.toByteArray(Charsets.UTF_8)))
        val exported = WgConfigExporter.formatConfigForExport(parsed)
        val roundTripped = Config.parse(ByteArrayInputStream(exported.toByteArray(Charsets.UTF_8)))
        assertEquals(parsed.getInterface()!!.getAddresses(), roundTripped.getInterface()!!.getAddresses())
        assertEquals(parsed.getPeers()!!.size, roundTripped.getPeers()!!.size)

        val validBitmap = WgConfigExporter.generateQrBitmap(exported, sizePx = 256)
        assertNotNull("Valid config should produce a QR bitmap", validBitmap)
        assertEquals(256, validBitmap!!.width)
        assertEquals(256, validBitmap.height)

        assertNull("Blank content must return null", WgConfigExporter.generateQrBitmap("   "))
        val oversized = "a".repeat(WgConfigExporter.MAX_QR_PAYLOAD_BYTES + 1)
        assertNull("Oversized content must return null", WgConfigExporter.generateQrBitmap(oversized))
    }

    @Test
    fun `WgConfigExporter encodes max 2953-byte pure ASCII payload without ECI overhead`() {
        val maxAscii = "a".repeat(WgConfigExporter.MAX_QR_PAYLOAD_BYTES)
        assertTrue(WgConfigExporter.isWithinQrLimit(maxAscii))
        val bitmap = WgConfigExporter.generateQrBitmap(maxAscii, sizePx = 256)
        assertNotNull("2953-byte pure ASCII payload must encode non-null QR bitmap", bitmap)

        val overAscii = "a".repeat(WgConfigExporter.MAX_QR_PAYLOAD_BYTES + 1)
        assertFalse(WgConfigExporter.isWithinQrLimit(overAscii))
        assertNull(WgConfigExporter.generateQrBitmap(overAscii, sizePx = 256))
    }

    @Test
    fun `WgConfigExporter accounts for UTF-8 ECI overhead on non-ASCII boundary`() {
        // "é" encodes to 2 UTF-8 bytes; total 2952 UTF-8 bytes + 1-byte ECI overhead = 2953.
        val maxNonAscii = "é" + "a".repeat(WgConfigExporter.MAX_QR_PAYLOAD_BYTES - 3)
        assertEquals(2952, maxNonAscii.toByteArray(Charsets.UTF_8).size)
        assertTrue(WgConfigExporter.isWithinQrLimit(maxNonAscii))
        val bitmap = WgConfigExporter.generateQrBitmap(maxNonAscii, sizePx = 256)
        assertNotNull("2952-byte non-ASCII payload must encode non-null QR bitmap", bitmap)

        // Total 2953 UTF-8 bytes + 1-byte ECI overhead = 2954 > 2953.
        val overNonAscii = "é" + "a".repeat(WgConfigExporter.MAX_QR_PAYLOAD_BYTES - 2)
        assertEquals(2953, overNonAscii.toByteArray(Charsets.UTF_8).size)
        assertFalse(WgConfigExporter.isWithinQrLimit(overNonAscii))
        assertNull(WgConfigExporter.generateQrBitmap(overNonAscii, sizePx = 256))
    }

    @Test
    fun `performRestore disables unmatched restored rows when temp dir has no conf files`() = runBlocking {
        val activeEntry = WgConfigFiles(
            id = 3,
            name = "ActiveWithoutTemp",
            configPath = "/data/user/0/com.other.pkg/files/wireguard/wg3.conf",
            serverResponse = "",
            isActive = true,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = true,
            useOnlyOnMetered = false
        )
        val inactiveEntry = WgConfigFiles(
            id = 4,
            name = "InactiveWithoutTemp",
            configPath = "/data/user/0/com.other.pkg/files/wireguard/wg4.conf",
            serverResponse = "",
            isActive = false,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(activeEntry, inactiveEntry)

        WireguardManager.performRestore()

        coVerify(exactly = 1) { mockDb.disableConfig(3) }
        coVerify(exactly = 1) { VpnController.removeWireGuardProxy(3) }
        coVerify(exactly = 1) { mockDb.disableConfig(4) }
        coVerify(exactly = 0) { VpnController.removeWireGuardProxy(4) }
        coVerify(exactly = 0) { mockDb.deleteConfig(any()) }
    }

    @Test
    fun `performRestore deleteOrphanedConfig calls deleteBySrcOrHop for missing conf entry`() = runBlocking {
        val tempWgDir = File(filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        // Present an unrelated temp file so performRestore takes the per-entry orphan deletion path.
        File(tempWgDir, "99.conf").writeText(sampleWgConfig)

        val orphanedEntry = WgConfigFiles(
            id = 8,
            name = "OrphanedWg",
            configPath = "/old/path/wg8.conf",
            serverResponse = "",
            isActive = false,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(orphanedEntry)

        WireguardManager.performRestore()

        val expectedProxyId = ProxyManager.ID_WG_BASE + 8
        coVerify(exactly = 1) { mockDb.deleteConfig(8) }
        coVerify(exactly = 1) { ProxyManager.removeProxyId(expectedProxyId) }
        coVerify(exactly = 1) { WgHopManager.handleWgDelete(8) }
        coVerify(exactly = 1) { mockWgHopMapDb.deleteBySrcOrHop(expectedProxyId) }
    }

    @Test
    fun `performRestore disables pre-existing same-ID live file when temp dir is empty without restore proof`() = runBlocking {
        val wgDir = File(filesDir, "wireguard").apply { mkdirs() }
        val preExistingFile = File(wgDir, "wg3.conf").apply { writeText(sampleWgConfig) }

        val restoredEntry = WgConfigFiles(
            id = 3,
            name = "UnprovenSameId",
            configPath = preExistingFile.absolutePath,
            serverResponse = "",
            isActive = true,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(restoredEntry)

        WireguardManager.performRestore()

        coVerify(exactly = 1) { mockDb.disableConfig(3) }
        coVerify(exactly = 1) { VpnController.removeWireGuardProxy(3) }
        coVerify(exactly = 0) { mockDb.deleteConfig(any()) }
        assertTrue(preExistingFile.exists())
    }

    @Test
    fun `performRestore preserves restored configs when temp dir is empty and restore proof exists`() = runBlocking {
        val wgDir = File(filesDir, "wireguard").apply { mkdirs() }
        File(wgDir, "3.conf").delete()
        val canonicalFile = File(wgDir, "wg3.conf").apply { writeText(sampleWgConfig) }
        WireguardManager.writeLegacyRestoreInstalledIds(setOf(3))

        val restoredEntry = WgConfigFiles(
            id = 3,
            name = "AlreadyRestored",
            configPath = canonicalFile.absolutePath,
            serverResponse = "",
            isActive = true,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(restoredEntry)

        WireguardManager.performRestore()

        coVerify(exactly = 0) { mockDb.disableConfig(3) }
        coVerify(exactly = 0) { VpnController.removeWireGuardProxy(3) }
        coVerify(exactly = 0) { mockDb.deleteConfig(any()) }
    }

    @Test
    fun `performRestore preserves restored configs and removes temp dir when temp dir exists but is empty and proof exists`() = runBlocking {
        val tempWgDir = File(filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        val wgDir = File(filesDir, "wireguard").apply { mkdirs() }
        val canonicalFile = File(wgDir, "wg3.conf").apply { writeText(sampleWgConfig) }
        WireguardManager.writeLegacyRestoreInstalledIds(setOf(3))

        val activeEntry = WgConfigFiles(
            id = 3,
            name = "RestoredCanonicalActive",
            configPath = canonicalFile.absolutePath,
            serverResponse = "",
            isActive = true,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(activeEntry)

        WireguardManager.performRestore()

        coVerify(exactly = 0) { mockDb.disableConfig(3) }
        coVerify(exactly = 0) { VpnController.removeWireGuardProxy(3) }
        assertTrue(canonicalFile.exists())
        assertTrue(!tempWgDir.exists())
    }

    @Test
    fun `performRestore preserves active row pointing to existing legacy stored path when restore proof exists`() = runBlocking {
        val wgDir = File(filesDir, "wireguard").apply { mkdirs() }
        val legacyFile = File(wgDir, "1.conf").apply { writeText(sampleWgConfig) }
        WireguardManager.writeLegacyRestoreInstalledIds(setOf(1))

        val legacyActive = WgConfigFiles(
            id = 1,
            name = "LegacyActive",
            configPath = legacyFile.absolutePath,
            serverResponse = "",
            isActive = true,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = true,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(legacyActive)

        WireguardManager.performRestore()

        coVerify(exactly = 0) { mockDb.disableConfig(1) }
        coVerify(exactly = 0) { VpnController.removeWireGuardProxy(1) }
        assertTrue(legacyFile.exists())
    }

    @Test
    fun `clearLegacyRestoreInstalledIds prevents empty-temp restore from binding to pre-existing same-ID file`() = runBlocking {
        val wgDir = File(filesDir, "wireguard").apply { mkdirs() }
        val preExistingFile = File(wgDir, "wg3.conf").apply { writeText(sampleWgConfig) }
        WireguardManager.writeLegacyRestoreInstalledIds(setOf(3))

        WireguardManager.clearLegacyRestoreInstalledIds()
        assertFalse(WireguardManager.legacyRestoreInstalledIdsFile().exists())

        val restoredEntry = WgConfigFiles(
            id = 3,
            name = "StaleProofRow",
            configPath = preExistingFile.absolutePath,
            serverResponse = "",
            isActive = true,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(restoredEntry)

        WireguardManager.performRestore()

        coVerify(exactly = 1) { mockDb.disableConfig(3) }
        coVerify(exactly = 1) { VpnController.removeWireGuardProxy(3) }
        coVerify(exactly = 0) { mockDb.deleteConfig(any()) }
        assertTrue(preExistingFile.exists())
    }

    @Test
    fun `deleteConfig removes id from legacy restore proof so empty-temp restore cannot bind to pre-existing file`() = runBlocking {
        val wgDir = File(filesDir, "wireguard").apply { mkdirs() }
        val file3 = File(wgDir, "wg3.conf").apply { writeText(sampleWgConfig) }
        val file4 = File(wgDir, "wg4.conf").apply { writeText(sampleWgConfig) }
        WireguardManager.writeLegacyRestoreInstalledIds(setOf(3, 4))

        WireguardManager.deleteConfig(3)
        assertEquals(setOf(4), WireguardManager.readLegacyRestoreInstalledIds())

        // Recreate an unrelated pre-existing wg3.conf before a subsequent empty-temp restore.
        file3.writeText(sampleWgConfig)
        val entry3 = WgConfigFiles(
            id = 3,
            name = "ReusedId3",
            configPath = file3.absolutePath,
            serverResponse = "",
            isActive = true,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        val entry4 = WgConfigFiles(
            id = 4,
            name = "StillProvenId4",
            configPath = file4.absolutePath,
            serverResponse = "",
            isActive = true,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(entry3, entry4)

        WireguardManager.performRestore()

        coVerify(exactly = 1) { mockDb.disableConfig(3) }
        coVerify(exactly = 1) { VpnController.removeWireGuardProxy(3) }
        coVerify(exactly = 0) { mockDb.disableConfig(4) }
        coVerify(exactly = 0) { VpnController.removeWireGuardProxy(4) }
        assertTrue(file3.exists())
        assertTrue(file4.exists())
    }

    @Test
    fun `performRestore clears stale legacy restore proof when temp dir and db are both empty`() = runBlocking {
        WireguardManager.writeLegacyRestoreInstalledIds(setOf(3))
        coEvery { mockDb.getWgConfigs() } returns emptyList()

        WireguardManager.performRestore()

        assertFalse(WireguardManager.legacyRestoreInstalledIdsFile().exists())
    }

    @Test
    fun `backupWireGuardConfig returns false when DB lookup throws and in-memory mappings empty`() = runBlocking {
        // RA-15: unloaded cache must not swallow a DB failure and report success (0 of 0).
        coEvery { mockDb.getWgConfigs() } throws RuntimeException("db unavailable")
        assertTrue(WireguardManager.getAllMappings().isEmpty())

        val backupTempDir = tempFolder.newFolder("backup_temp_db_fail")
        val agent = BackupAgent(mockContext, mockk<WorkerParameters>(relaxed = true))
        val success = agent.backupWireGuardConfig(backupTempDir)

        assertFalse(success)
    }

    @Test
    fun `deleteAllConfigs removes staged temp_wireguard conf files`() = runBlocking {
        // RA-18: staged restore .conf files must not linger after deleting all configs.
        val tempWgDir = File(filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        val stagedFile = File(tempWgDir, "99.conf").apply { writeText(sampleWgConfig) }
        coEvery { mockDb.getWgConfigs() } returns emptyList()

        WireguardManager.deleteAllConfigs()

        assertFalse("Staged temp_wireguard/99.conf must be deleted", stagedFile.exists())
        assertFalse("temp_wireguard directory must be deleted", tempWgDir.exists())
    }

    @Test
    fun `performRestore returns false on exception and leaves temp dir intact`() = runBlocking {
        val tempWgDir = File(filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "12.conf").writeText(sampleWgConfig)
        coEvery { mockDb.getWgConfigs() } throws RuntimeException("db failure")

        val ok = WireguardManager.performRestore()

        assertFalse("performRestore must return false on exception", ok)
        assertTrue("temp_wireguard must remain for retry on failure", tempWgDir.exists())
    }

    @Test
    fun `performRestore rethrows CancellationException`() = runBlocking {
        coEvery { mockDb.getWgConfigs() } throws CancellationException("cancelled")

        var caughtCancellation = false
        try {
            WireguardManager.performRestore()
        } catch (_: CancellationException) {
            caughtCancellation = true
        }

        assertTrue("performRestore must rethrow CancellationException", caughtCancellation)
    }

    @Test
    fun `performRestore leaves targetFile untouched and cleans tmp when atomic replace fails`() = runBlocking {
        val tempWgDir = File(filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "12.conf").writeText(sampleWgConfig)

        val wgDir = File(filesDir, "wireguard").apply { mkdirs() }
        val originalContent = "[Interface]\nPrivateKey = ORIGINAL_KEY\n"
        val targetFile = File(wgDir, "wg12.conf").apply { writeText(originalContent) }

        val dbEntry = WgConfigFiles(
            id = 12,
            name = "AtomicFailWg",
            configPath = "/old/path/wg12.conf",
            serverResponse = "",
            isActive = true,
            isCatchAll = false,
            isLockdown = false,
            oneWireGuard = false,
            useOnlyOnMetered = false
        )
        coEvery { mockDb.getWgConfigs() } returns listOf(dbEntry)

        mockkObject(WireguardManager)
        every { WireguardManager.moveAtomically(any(), any()) } throws IOException("simulated ENOSPC")

        val ok = WireguardManager.performRestore()

        assertFalse("performRestore must return false when atomic install fails", ok)
        assertEquals("Existing live targetFile must remain untouched", originalContent, targetFile.readText())
        val leftoverTmps = wgDir.listFiles()?.filter { it.name.endsWith(".tmp") } ?: emptyList()
        assertTrue("Temp sibling files must be cleaned up on failure: $leftoverTmps", leftoverTmps.isEmpty())
        assertTrue("temp_wireguard must be preserved for retry", tempWgDir.exists())
        coVerify(exactly = 0) { mockDb.update(any()) }
    }

    @Test
    fun `RefreshDatabase ACTION_REFRESH_RESTORE retains PREF_PENDING_POST_RESTORE when performRestore fails`() = runBlocking {
        val appCtx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = appCtx.getSharedPreferences("test_pending_post_restore", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putBoolean(BackupHelper.PREF_PENDING_POST_RESTORE, true).commit())

        val mockPm = mockk<PackageManager>(relaxed = true)
        val selfPkg = PackageInfo().apply {
            packageName = "com.celzero.bravedns"
            applicationInfo = ApplicationInfo().apply {
                packageName = "com.celzero.bravedns"
                uid = 10200
                flags = 0
            }
        }
        every { mockContext.packageManager } returns mockPm
        every { mockContext.packageName } returns "com.celzero.bravedns"
        every { mockContext.getSystemService(Context.NOTIFICATION_SERVICE) } returns
            mockk<android.app.NotificationManager>(relaxed = true)
        every { mockPm.getInstalledPackages(any<Int>()) } returns listOf(selfPkg)
        every { mockPersistentState.tombstoneApps } returns true

        mockkObject(FirewallManager)
        mockkObject(IpRulesManager)
        mockkObject(DomainRulesManager)
        mockkObject(WgHopManager)
        mockkObject(RpnProxyManager)
        mockkObject(InstalledAppsPermission)
        mockkObject(WireguardManager)

        coEvery { FirewallManager.load() } returns 0
        coEvery { FirewallManager.getAllApps() } returns setOf(
            FirewallManager.AppInfoTuple(10200, "com.celzero.bravedns")
        )
        coEvery { IpRulesManager.load() } returns 0
        coEvery { DomainRulesManager.load() } returns 0L
        coEvery { ProxyManager.load() } returns 0
        coEvery { ProxyManager.migrateCustomSocks5IfNeeded() } just Runs
        coEvery { WgHopManager.load(any()) } returns 0
        coEvery { RpnProxyManager.load() } returns 0
        every { InstalledAppsPermission.isPackageQueryRestricted(any(), any()) } returns true
        coEvery { WireguardManager.load(any()) } returns 0
        coEvery { WireguardManager.restoreProcessRetrieveWireGuardConfigs() } returns false

        val refreshDb = RefreshDatabase(
            ctx = mockContext,
            connTrackerRepository = mockk(relaxed = true),
            dnsLogRepository = mockk(relaxed = true),
            rethinkLogRepository = mockk(relaxed = true),
            remoteServiceLogRepository = mockk(relaxed = true),
            persistentState = mockPersistentState,
            eventLogger = mockk(relaxed = true)
        )

        var cbInvoked = false
        refreshDb.process(
            RefreshDatabase.Action(
                action = RefreshDatabase.ACTION_REFRESH_RESTORE,
                cb = {
                    cbInvoked = true
                    prefs.edit().putBoolean(BackupHelper.PREF_PENDING_POST_RESTORE, false).commit()
                }
            )
        )

        assertFalse("Completion callback must not run when WireGuard restore fails", cbInvoked)
        assertTrue(
            "PREF_PENDING_POST_RESTORE must remain true when WireGuard restore fails",
            prefs.getBoolean(BackupHelper.PREF_PENDING_POST_RESTORE, false)
        )
    }
}
