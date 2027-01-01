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
package com.celzero.bravedns.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.preference.PreferenceManager
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.TestWorkerBuilder
import androidx.work.workDataOf
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.AppDatabase
import com.celzero.bravedns.database.LogDatabase
import com.celzero.bravedns.database.ProxyApplicationMapping
import com.celzero.bravedns.database.WgConfigFiles
import com.celzero.bravedns.database.WgConfigFilesRepository
import com.celzero.bravedns.database.WgHopMap
import com.celzero.bravedns.database.WgHopMapRepository
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardConfigFileManager
import com.celzero.bravedns.service.WireguardManager
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WireguardBackupPolicyTest {

    companion object {
        // WireguardManager is a Kotlin object whose `by inject()` delegates resolve once and
        // cache the injected instances across test methods, so share these mocks.
        private val persistentState: PersistentState = mockk(relaxed = true)
        private val wgConfigRepo: WgConfigFilesRepository = mockk(relaxed = true)
        private val wgHopRepo: WgHopMapRepository = mockk(relaxed = true)
        private val appConfig: AppConfig = mockk(relaxed = true)
        private var activeFilesDir: File = File(".")
        private val wgAppContext: Context = mockk(relaxed = true) {
            every { filesDir } answers { activeFilesDir }
            every { applicationContext } returns this@mockk
        }
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var appDatabase: AppDatabase
    private lateinit var logDatabase: LogDatabase

    private val inMemoryWgConfigs = mutableListOf<WgConfigFiles>()
    private val inMemoryWgHops = mutableListOf<WgHopMap>()
    private var currentProxyProvider: String = AppConfig.ProxyProvider.NONE.name
    private var currentProxyType: String = AppConfig.ProxyType.NONE.name

    private val confKeyA_PeerB = """
        [Interface]
        PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
        Address = 10.0.0.2/32

        [Peer]
        PublicKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=
        AllowedIPs = 0.0.0.0/0
        Endpoint = 1.2.3.4:51820
    """.trimIndent() + "\n"

    private val confKeyA_PeerC = """
        [Interface]
        PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
        Address = 10.0.0.3/32

        [Peer]
        PublicKey = CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC=
        AllowedIPs = 0.0.0.0/0
        Endpoint = 5.6.7.8:51820
    """.trimIndent() + "\n"

    private val confKeyD_PeerE = """
        [Interface]
        PrivateKey = DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD=
        Address = 10.0.0.4/32

        [Peer]
        PublicKey = EEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEEE=
        AllowedIPs = 0.0.0.0/0
        Endpoint = 9.10.11.12:51820
    """.trimIndent() + "\n"

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        activeFilesDir = context.filesDir
        clearWgDirs()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()

        appDatabase = Room.databaseBuilder(context, AppDatabase::class.java, AppDatabase.DATABASE_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        logDatabase = Room.databaseBuilder(context, LogDatabase::class.java, LogDatabase.LOGS_DATABASE_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        appDatabase.openHelper.writableDatabase
        logDatabase.openHelper.writableDatabase

        clearMocks(persistentState, wgConfigRepo, wgHopRepo, appConfig)
        inMemoryWgConfigs.clear()
        inMemoryWgHops.clear()
        currentProxyProvider = AppConfig.ProxyProvider.NONE.name
        currentProxyType = AppConfig.ProxyType.NONE.name

        every { persistentState.appVersion } returns 100
        every { persistentState.proxyProvider } answers { currentProxyProvider }
        every { persistentState.proxyProvider = any() } answers { currentProxyProvider = firstArg() }
        every { persistentState.proxyType } answers { currentProxyType }
        every { persistentState.proxyType = any() } answers { currentProxyType = firstArg() }

        coEvery { wgConfigRepo.getWgConfigs() } answers { inMemoryWgConfigs.toList() }
        coEvery { wgConfigRepo.insert(any()) } answers {
            val cfg = firstArg<WgConfigFiles>()
            inMemoryWgConfigs.removeAll { it.id == cfg.id }
            inMemoryWgConfigs.add(cfg)
            cfg.id.toLong()
        }
        coEvery { wgConfigRepo.update(any()) } answers {
            val cfg = firstArg<WgConfigFiles>()
            inMemoryWgConfigs.removeAll { it.id == cfg.id }
            inMemoryWgConfigs.add(cfg)
        }
        coEvery { wgConfigRepo.deleteConfig(any()) } answers {
            val id = firstArg<Int>()
            inMemoryWgConfigs.removeAll { it.id == id }
        }
        coEvery { wgConfigRepo.deleteOnAppRestore() } answers {
            val count = inMemoryWgConfigs.size
            inMemoryWgConfigs.clear()
            count
        }

        coEvery { wgHopRepo.getAll() } answers { inMemoryWgHops.toList() }
        coEvery { wgHopRepo.insert(any()) } answers {
            val hop = firstArg<WgHopMap>()
            inMemoryWgHops.add(hop)
            0L
        }
        coEvery { wgHopRepo.delete(any()) } answers {
            val hop = firstArg<WgHopMap>()
            if (inMemoryWgHops.remove(hop)) 1 else 0
        }

        mockkObject(BackupHelper.Companion)
        every { BackupHelper.getTempDir(any()) } answers {
            File(tempFolder.root, "rethink_temp").apply { mkdirs() }
        }

        mockkObject(ProxyManager)
        coEvery { ProxyManager.removeProxyId(any()) } just Runs
        coEvery { ProxyManager.load() } returns 0

        mockkObject(VpnController)
        coEvery { VpnController.hasTunnel() } returns false
        coEvery { VpnController.stopAwait(any(), any(), any()) } just Runs

        try {
            stopKoin()
        } catch (_: Exception) {
        }
        startKoin {
            modules(
                module {
                    single { wgAppContext }
                    single { appDatabase }
                    single { logDatabase }
                    single { appConfig }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                }
            )
        }
    }

    @After
    fun tearDown() {
        clearWgDirs()
        try {
            WireguardManager.clearWgRestoreState(appDatabase)
        } catch (_: Exception) {
        }
        try {
            appDatabase.close()
        } catch (_: Exception) {
        }
        try {
            logDatabase.close()
        } catch (_: Exception) {
        }
        try {
            stopKoin()
        } catch (_: Exception) {
        }
        unmockkAll()
    }

    private fun clearWgDirs() {
        File(context.filesDir, BackupHelper.BACKUP_WG_DIR).deleteRecursively()
        File(context.filesDir, BackupHelper.TEMP_WG_DIR).deleteRecursively()
        File(context.filesDir, BackupHelper.TEMP_WG_PRESERVE_DIR).deleteRecursively()
    }

    private fun createZipBytes(entries: List<Pair<String, ByteArray?>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (name, data) ->
                zos.putNextEntry(ZipEntry(name))
                if (data != null) zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun writeSerializedPrefs(file: File, map: HashMap<String, Any>) {
        ObjectOutputStream(FileOutputStream(file)).use { oos ->
            oos.writeObject(map)
        }
    }

    private fun createSqliteDbWithVersion(file: File, userVersion: Int) {
        file.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS dummy (id INTEGER PRIMARY KEY)")
            db.version = userVersion
        }
    }

    private fun makeWgConfig(
        id: Int,
        name: String,
        isActive: Boolean = false,
        isCatchAll: Boolean = false,
        isLockdown: Boolean = false,
        oneWireGuard: Boolean = false,
        configPath: String = File(File(context.filesDir, BackupHelper.BACKUP_WG_DIR), "wg$id.conf").absolutePath
    ): WgConfigFiles {
        return WgConfigFiles(
            id = id,
            name = name,
            configPath = configPath,
            serverResponse = "",
            isActive = isActive,
            isCatchAll = isCatchAll,
            isLockdown = isLockdown,
            oneWireGuard = oneWireGuard,
            useOnlyOnMetered = false,
            isDeletable = true,
            ssidEnabled = false,
            ssids = ""
        )
    }

    // ------------------------------------------------------------------------
    // 1. BackupHelper metadata, archive inspection, and manifest serialization
    // ------------------------------------------------------------------------

    @Test
    fun `BackupHelper inspectBackupArchive parseMetadata and isWgExcludedMetadata handle excluded included and legacy`() {
        val excludedMeta = "version:100|package:com.celzero.bravedns|createdTs:123|wgExcluded:true"
        val excludedZip = createZipBytes(
            listOf(
                BackupHelper.METADATA_FILENAME to excludedMeta.toByteArray(),
                AppDatabase.DATABASE_NAME to "db".toByteArray()
            )
        )
        val excludedInspection = BackupHelper.inspectBackupArchive(ByteArrayInputStream(excludedZip))
        assertTrue(excludedInspection.wgExcluded)
        assertFalse(excludedInspection.hasWgConfEntries)
        assertTrue(excludedInspection.metadataFound)
        assertTrue(BackupHelper.isWgExcludedMetadata(excludedMeta))

        val includedMeta = "version:100|package:com.celzero.bravedns|createdTs:123|wgExcluded:false"
        val includedZip = createZipBytes(
            listOf(
                BackupHelper.METADATA_FILENAME to includedMeta.toByteArray(),
                "${BackupHelper.BACKUP_WG_DIR}/1.conf" to confKeyA_PeerB.toByteArray()
            )
        )
        val includedInspection = BackupHelper.inspectBackupArchive(ByteArrayInputStream(includedZip))
        assertFalse(includedInspection.wgExcluded)
        assertTrue(includedInspection.hasWgConfEntries)
        assertTrue(includedInspection.metadataFound)
        assertFalse(BackupHelper.isWgExcludedMetadata(includedMeta))

        val legacyMeta = "version:90|package:com.celzero.bravedns|createdTs:456"
        val parsedLegacy = BackupHelper.parseMetadata(legacyMeta)
        assertEquals("90", parsedLegacy[BackupHelper.VERSION])
        assertNull(parsedLegacy[BackupHelper.WG_EXCLUDED])
        assertFalse(BackupHelper.isWgExcludedMetadata(legacyMeta))
        val legacyZip = createZipBytes(
            listOf(BackupHelper.METADATA_FILENAME to legacyMeta.toByteArray())
        )
        val legacyInspection = BackupHelper.inspectBackupArchive(ByteArrayInputStream(legacyZip))
        assertFalse(legacyInspection.wgExcluded)
        assertFalse(legacyInspection.hasWgConfEntries)
        assertTrue(legacyInspection.metadataFound)
    }

    @Test
    fun `BackupHelper serializeWgRestoreManifest and parseWgRestoreManifest round-trip cleanly`() {
        val manifest = WgRestoreManifest(
            policy = WgRestorePolicy.MERGE_INACTIVE,
            wgExcludedBackup = false,
            localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
            localProxyType = AppConfig.ProxyType.WIREGUARD.name,
            configs = listOf(
                PreservedWgConfig(
                    id = 1,
                    name = "Home",
                    configPath = "/data/user/0/pkg/files/wireguard/wg1.conf",
                    serverResponse = "ok",
                    isActive = true,
                    isCatchAll = true,
                    isLockdown = false,
                    oneWireGuard = true,
                    useOnlyOnMetered = false,
                    isDeletable = true,
                    ssidEnabled = true,
                    ssids = "MyWifi",
                    modifiedTs = 123456L,
                    confFileName = "wg1.conf"
                )
            ),
            hops = listOf(
                PreservedWgHop(src = "wg1", hop = "wg2", isActive = true, status = "ok"),
                PreservedWgHop(src = "wgwin", hop = "wg1", isActive = true, status = "ok")
            )
        )

        val json = BackupHelper.serializeWgRestoreManifest(manifest)
        val parsed = BackupHelper.parseWgRestoreManifest(json)
        assertEquals(manifest, parsed)
        assertNull(BackupHelper.parseWgRestoreManifest("   "))
        assertNull(BackupHelper.parseWgRestoreManifest("""{"wgExcludedBackup":false,"configs":[],"hops":[]}"""))
        assertNull(BackupHelper.parseWgRestoreManifest("""{"policy":null,"wgExcludedBackup":false,"configs":[],"hops":[]}"""))
        assertNull(BackupHelper.parseWgRestoreManifest("""{"policy":"","wgExcludedBackup":false,"configs":[],"hops":[]}"""))
        assertNull(BackupHelper.parseWgRestoreManifest("""{"policy":"   ","wgExcludedBackup":false,"configs":[],"hops":[]}"""))
        assertNull(BackupHelper.parseWgRestoreManifest("""{"policy":"UNKNOWN_POLICY","wgExcludedBackup":false,"configs":[],"hops":[]}"""))
        assertNull(BackupHelper.parseWgRestoreManifest("""{"policy":"keep_current","wgExcludedBackup":false,"configs":[],"hops":[]}"""))
    }

    // ------------------------------------------------------------------------
    // 4. WireguardManager.performRestore() end-to-end replay
    // ------------------------------------------------------------------------

    private fun writeManifest(
        manifest: WgRestoreManifest,
        preservedConfs: Map<String, String> = emptyMap(),
        stampPending: Boolean = true
    ) {
        val preserveDir = BackupHelper.getWgPreserveDir(context).apply { mkdirs() }
        File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE)
            .writeText(BackupHelper.serializeWgRestoreManifest(manifest))
        preservedConfs.forEach { (fileName, content) ->
            File(preserveDir, fileName).writeText(content)
        }
        if (stampPending) {
            assertTrue(WireguardManager.stampWgRestorePending(appDatabase))
        }
    }

    private fun stampCommitted() {
        val sqlDb = appDatabase.openHelper.writableDatabase
        sqlDb.execSQL(WireguardManager.SQL_CREATE_WG_RESTORE_STATE)
        sqlDb.execSQL(WireguardManager.SQL_UPSERT_WG_RESTORE_COMMITTED)
    }

    @Test
    fun `performRestore REPLACE restores backup configs cleans stale wg files and resets proxyProvider when none active`() = runBlocking {
        val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        val staleFile = File(wgDir, "wg99.conf").apply { writeText("stale") }

        currentProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name
        currentProxyType = AppConfig.ProxyType.WIREGUARD.name

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.REPLACE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = emptyList(),
                hops = emptyList()
            )
        )

        // Case A: backup has 0 WG configs -> stale file deleted and proxyProvider reset to NONE
        WireguardManager.performRestore()
        assertFalse("Stale wg99.conf must be deleted", staleFile.exists())
        assertEquals(AppConfig.ProxyProvider.NONE.name, currentProxyProvider)
        assertEquals(AppConfig.ProxyType.NONE.name, currentProxyType)
        assertFalse(BackupHelper.getWgPreserveDir(context).exists())

        // Case B: backup has 1 inactive config -> restored to canonical path, stale deleted, proxyProvider reset
        File(wgDir, "wg88.conf").writeText("stale2")
        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "5.conf").writeText(confKeyA_PeerB)
        inMemoryWgConfigs.add(makeWgConfig(id = 5, name = "BackupCfg", isActive = false, configPath = "/old/wg5.conf"))
        currentProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name
        currentProxyType = AppConfig.ProxyType.WIREGUARD.name

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.REPLACE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = emptyList(),
                hops = emptyList()
            )
        )

        WireguardManager.performRestore()
        assertTrue(File(wgDir, "wg5.conf").exists())
        assertFalse(File(wgDir, "wg88.conf").exists())
        assertEquals(AppConfig.ProxyProvider.NONE.name, currentProxyProvider)
    }

    @Test
    fun `performRestore KEEP_CURRENT wipes backup rows replays local configs and hops preserves RPN and reconciles proxyProvider`() = runBlocking {
        // Backup DB had config id 10 and WG hop wg10->wg11 plus RPN hop wgwin->rpn_exit
        inMemoryWgConfigs.add(makeWgConfig(id = 10, name = "BackupOnly", isActive = false))
        inMemoryWgHops.add(WgHopMap(0, "wg10", "wg11", true, "ok"))
        inMemoryWgHops.add(WgHopMap(0, "wgwin", "rpn_exit", false, "rpn"))

        // Backup prefs had NONE, but local state had WIREGUARD + active local config id 1
        currentProxyProvider = AppConfig.ProxyProvider.NONE.name
        currentProxyType = AppConfig.ProxyType.NONE.name

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.KEEP_CURRENT,
                wgExcludedBackup = true,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(
                        id = 1,
                        name = "LocalActive",
                        configPath = "",
                        serverResponse = "",
                        isActive = true,
                        isCatchAll = true,
                        isLockdown = false,
                        oneWireGuard = false,
                        useOnlyOnMetered = false,
                        isDeletable = true,
                        ssidEnabled = false,
                        ssids = "",
                        modifiedTs = 100L,
                        confFileName = "wg1.conf"
                    ),
                    PreservedWgConfig(
                        id = 2,
                        name = "LocalHopTarget",
                        configPath = "",
                        serverResponse = "",
                        isActive = false,
                        isCatchAll = false,
                        isLockdown = false,
                        oneWireGuard = false,
                        useOnlyOnMetered = false,
                        isDeletable = true,
                        ssidEnabled = false,
                        ssids = "",
                        modifiedTs = 101L,
                        confFileName = "wg2.conf"
                    )
                ),
                hops = listOf(PreservedWgHop("wg1", "wg2", true, "local"))
            ),
            preservedConfs = mapOf(
                "wg1.conf" to confKeyA_PeerB,
                "wg2.conf" to confKeyD_PeerE
            )
        )

        WireguardManager.performRestore()

        coVerify { ProxyManager.removeProxyId("wg10") }
        assertEquals(setOf(1, 2), inMemoryWgConfigs.map { it.id }.toSet())
        assertTrue(inMemoryWgConfigs.first { it.id == 1 }.isActive)
        assertTrue(File(File(context.filesDir, BackupHelper.BACKUP_WG_DIR), "wg1.conf").exists())
        assertEquals(
            setOf("wgwin" to "rpn_exit", "wg1" to "wg2"),
            inMemoryWgHops.map { it.src to it.hop }.toSet()
        )
        assertEquals(AppConfig.ProxyProvider.WIREGUARD.name, currentProxyProvider)
        assertEquals(AppConfig.ProxyType.WIREGUARD.name, currentProxyType)
        assertFalse(BackupHelper.getWgPreserveDir(context).exists())
    }

    @Test
    fun `performRestore MERGE_INACTIVE deduplicates disambiguates forces inactive remaps hops and preserves RPN`() = runBlocking {
        // Local preserved: id=1 ("Home", keyA+peerB, active) and id=2 ("Home (imported)", keyD+peerE, inactive)
        // Local hop: wg1 -> wg2 (active)
        // Backup RPN hop: wgwin -> rpn_exit (preserved in DB)
        inMemoryWgHops.add(WgHopMap(0, "wgwin", "rpn_exit", false, "rpn"))

        // Backup configs in temp_wireguard + backup DB:
        // - id=1 ("DupExact", keyA+peerB) -> exact-key duplicate, MUST be skipped
        // - id=2 ("Home", keyA+peerC) -> same client key, different peer -> kept, id=3, name="Home (imported 2)"
        // - id=3 ("Fresh", keyD+peerE_alt) -> kept, id=4, name="Fresh"
        val confKeyD_PeerF = """
            [Interface]
            PrivateKey = DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD=
            Address = 10.0.0.5/32

            [Peer]
            PublicKey = FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 13.14.15.16:51820
        """.trimIndent() + "\n"

        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "1.conf").writeText(confKeyA_PeerB)
        File(tempWgDir, "2.conf").writeText(confKeyA_PeerC)
        File(tempWgDir, "3.conf").writeText(confKeyD_PeerF)

        inMemoryWgConfigs.addAll(
            listOf(
                makeWgConfig(id = 1, name = "DupExact", isActive = true, isCatchAll = true, isLockdown = true, oneWireGuard = true),
                makeWgConfig(id = 2, name = "home", isActive = true, isCatchAll = true, isLockdown = true, oneWireGuard = true),
                makeWgConfig(id = 3, name = "Fresh", isActive = true, isCatchAll = false, isLockdown = false, oneWireGuard = true)
            )
        )
        // Backup hops:
        // - wg2 -> wg3 (both remapped: wg3 -> wg4, forced inactive)
        // - wg1 -> wg2 (wg1 was skipped as duplicate, so MUST be dropped)
        inMemoryWgHops.add(WgHopMap(0, "wg2", "wg3", true, "active"))
        inMemoryWgHops.add(WgHopMap(0, "wg1", "wg2", true, "dropped"))

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.MERGE_INACTIVE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(1, "Home", "", "", true, true, false, false, false, true, false, "", 1L, "wg1.conf"),
                    PreservedWgConfig(2, "Home (imported)", "", "", false, false, false, false, false, true, false, "", 2L, "wg2.conf")
                ),
                hops = listOf(PreservedWgHop("wg1", "wg2", true, "local"))
            ),
            preservedConfs = mapOf(
                "wg1.conf" to confKeyA_PeerB,
                "wg2.conf" to confKeyD_PeerE
            )
        )

        WireguardManager.performRestore()

        val byId = inMemoryWgConfigs.associateBy { it.id }
        assertEquals(setOf(1, 2, 3, 4), byId.keys)

        // Local active config preserved
        assertTrue(byId[1]!!.isActive)
        assertEquals("Home", byId[1]!!.name)

        // Merged configs forced inactive & non-catchAll / non-oneWg / non-lockdown, case-insensitive disambiguation
        val mergedHome = byId[3]!!
        assertEquals("home (imported 2)", mergedHome.name)
        assertFalse(mergedHome.isActive)
        assertFalse(mergedHome.isCatchAll)
        assertFalse(mergedHome.isLockdown)
        assertFalse(mergedHome.oneWireGuard)

        val mergedFresh = byId[4]!!
        assertEquals("Fresh", mergedFresh.name)
        assertFalse(mergedFresh.isActive)
        assertFalse(mergedFresh.oneWireGuard)

        // Hops: RPN preserved, local wg1->wg2 preserved, remapped wg3->wg4 inactive, dropped wg1->wg2 absent
        val rpnHop = inMemoryWgHops.find { it.src == "wgwin" }
        assertNotNull(rpnHop)
        val localHop = inMemoryWgHops.find { it.src == "wg1" && it.hop == "wg2" }
        assertNotNull(localHop)
        assertTrue(localHop!!.isActive)
        val remappedHop = inMemoryWgHops.find { it.src == "wg3" && it.hop == "wg4" }
        assertNotNull(remappedHop)
        assertFalse(remappedHop!!.isActive)
        assertEquals("", remappedHop.status)
        assertEquals(3, inMemoryWgHops.size)

        assertFalse(tempWgDir.exists())
        assertFalse(BackupHelper.getWgPreserveDir(context).exists())
    }

    @Test
    fun `inspectBackupArchive enforces entry count and total inflated byte bounds`() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("skip1.bin"))
            zos.write(ByteArray(2048) { 1 })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("skip2.bin"))
            zos.write(ByteArray(2048) { 2 })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry(BackupHelper.METADATA_FILENAME))
            zos.write("${BackupHelper.WG_EXCLUDED}:true".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("wireguard/1.conf"))
            zos.write(confKeyA_PeerB.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val zipBytes = baos.toByteArray()

        // Stopping on inflated byte limit before metadata/.conf
        val byteBounded = BackupHelper.inspectBackupArchive(
            ByteArrayInputStream(zipBytes),
            maxTotalInflatedBytes = 1024L
        )
        assertFalse(byteBounded.metadataFound)
        assertFalse(byteBounded.hasWgConfEntries)

        // Stopping on entry count limit before metadata/.conf
        val countBounded = BackupHelper.inspectBackupArchive(
            ByteArrayInputStream(zipBytes),
            maxEntries = 2
        )
        assertFalse(countBounded.metadataFound)
        assertFalse(countBounded.hasWgConfEntries)

        // Sufficient bounds inspect full archive
        val full = BackupHelper.inspectBackupArchive(ByteArrayInputStream(zipBytes))
        assertTrue(full.metadataFound)
        assertTrue(full.wgExcluded)
        assertTrue(full.hasWgConfEntries)
    }

    @Test
    fun `performRestore MERGE_INACTIVE rolls back backup configs when merge insert fails`() = runBlocking {
        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "3.conf").writeText(confKeyD_PeerE)
        val backupCfg = makeWgConfig(id = 3, name = "BackupOnly", isActive = true, isCatchAll = false, isLockdown = false, oneWireGuard = false)
        inMemoryWgConfigs.add(backupCfg)

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.MERGE_INACTIVE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(1, "Local", "", "", true, false, false, false, false, true, false, "", 1L, "wg1.conf")
                ),
                hops = emptyList()
            ),
            preservedConfs = mapOf("wg1.conf" to confKeyA_PeerB)
        )

        // Simulate insert failure on the merged (inactive) row; verify the active backup row is restored.
        coEvery { wgConfigRepo.insert(match { it.name == "BackupOnly" && !it.isActive }) } throws RuntimeException("simulated insert failure")
        // Unregister AppDatabase briefly to exercise best-effort fallback rollback on mocked repo.
        val koin = org.koin.core.context.GlobalContext.get()
        val prevAppDb = koin.get<AppDatabase>()
        stopKoin()
        startKoin {
            modules(module {
                single { persistentState }
                single { wgConfigRepo }
                single { wgHopRepo }
                single { appConfig }
                single { wgAppContext }
            })
        }

        try {
            WireguardManager.performRestore()
        } finally {
            stopKoin()
            startKoin {
                modules(module {
                    single { prevAppDb }
                    single { logDatabase }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                    single { appConfig }
                    single { wgAppContext }
                })
            }
        }

        assertTrue("Original backup config must be preserved after failed merge", inMemoryWgConfigs.any { it.id == 3 && it.name == "BackupOnly" })
        val preserveDir = BackupHelper.getWgPreserveDir(context)
        assertTrue("Manifest must remain for retry after failed merge", File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE).exists())
        assertTrue("Preserve dir must remain for retry after failed merge", preserveDir.exists())
        assertEquals(
            WireguardManager.WgRestorePhase.PENDING,
            WireguardManager.queryWgRestorePhase(appDatabase)
        )
    }

    @Test
    fun `performRestore MERGE_INACTIVE insert failure with AppDatabase keeps PENDING phase and restores live files`() = runBlocking {
        val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        val existingWg1 = File(wgDir, "wg1.conf").apply { writeText("ORIGINAL_WG1") }
        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "3.conf").writeText(confKeyD_PeerE)
        inMemoryWgConfigs.add(makeWgConfig(id = 3, name = "BackupOnly", isActive = true))

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.MERGE_INACTIVE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(1, "Local", "", "", true, false, false, false, false, true, false, "", 1L, "wg1.conf")
                ),
                hops = emptyList()
            ),
            preservedConfs = mapOf("wg1.conf" to confKeyA_PeerB)
        )
        coEvery { wgConfigRepo.insert(match { it.name == "BackupOnly" && !it.isActive }) } throws RuntimeException("simulated insert failure")

        assertFalse(WireguardManager.performRestore())
        assertEquals("ORIGINAL_WG1", existingWg1.readText())
        assertEquals(
            WireguardManager.WgRestorePhase.PENDING,
            WireguardManager.queryWgRestorePhase(appDatabase)
        )
        assertTrue(BackupHelper.getWgPreserveDir(context).exists())

        // Retry after transient failure succeeds and clears _wg_restore_state.
        coEvery { wgConfigRepo.insert(any()) } answers {
            val cfg = firstArg<WgConfigFiles>()
            inMemoryWgConfigs.removeAll { it.id == cfg.id }
            inMemoryWgConfigs.add(cfg)
            cfg.id.toLong()
        }
        assertTrue(WireguardManager.performRestore())
        assertEquals(
            WireguardManager.WgRestorePhase.IDLE,
            WireguardManager.queryWgRestorePhase(appDatabase)
        )
        assertFalse(BackupHelper.getWgPreserveDir(context).exists())
    }

    @Test
    fun `inspectBackupArchive enforces inflated byte limit on directory entries`() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("fake_dir/"))
            zos.write(ByteArray(2048) { 7 })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry(BackupHelper.METADATA_FILENAME))
            zos.write("${BackupHelper.WG_EXCLUDED}:true".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val inspection = BackupHelper.inspectBackupArchive(
            ByteArrayInputStream(baos.toByteArray()),
            maxTotalInflatedBytes = 1024L
        )
        assertFalse("Directory entry overflow must stop archive inspection before metadata", inspection.metadataFound)
    }

    @Test
    fun `performRestore MERGE_INACTIVE preserves colliding local app mapping removes backup wg mapping and skips removeProxyId for preserved id`() = runBlocking {
        val mappingDao = appDatabase.wgApplicationMappingDao()
        // Backup DB has colliding wg10 mapping (appB -> wg10), backup-only wg30 mapping (appC -> wg30), and non-WG mapping (appD -> S51)
        mappingDao.insert(ProxyApplicationMapping(200, "com.backup.b", "BackupB", "Backup10", true, "wg10"))
        mappingDao.insert(ProxyApplicationMapping(300, "com.backup.c", "BackupC", "Backup30", true, "wg30"))
        mappingDao.insert(ProxyApplicationMapping(400, "com.keep.s5", "KeepS5", "Socks", true, "S51"))

        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "10.conf").writeText(confKeyD_PeerE)
        inMemoryWgConfigs.add(makeWgConfig(id = 10, name = "Backup10", isActive = false))
        inMemoryWgConfigs.add(makeWgConfig(id = 30, name = "Backup30", isActive = false))

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.MERGE_INACTIVE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(10, "Local10", "", "", true, false, false, false, false, true, false, "", 1L, "wg10.conf")
                ),
                hops = emptyList(),
                appMappings = listOf(
                    PreservedProxyAppMapping(100, "com.local.a", "wg10", "LocalA", "Local10", true)
                )
            ),
            preservedConfs = mapOf("wg10.conf" to confKeyA_PeerB)
        )

        assertTrue(WireguardManager.performRestore())

        coVerify(exactly = 0) { ProxyManager.removeProxyId("wg10") }
        coVerify(exactly = 1) { ProxyManager.removeProxyId("wg30") }
        val survivingMappings = mappingDao.getWgAppMapping()
        assertTrue("Preserved local mapping on colliding wg10 must remain", survivingMappings.any { it.uid == 100 && it.proxyId == "wg10" })
        assertFalse("Backup mapping on colliding wg10 must be removed", survivingMappings.any { it.uid == 200 })
        assertFalse("Backup-only wg30 mapping must be removed", survivingMappings.any { it.uid == 300 })
        assertTrue("Non-WG mapping must remain untouched", survivingMappings.any { it.uid == 400 && it.proxyId == "S51" })
    }

    @Test
    fun `performRestore IDLE deletes orphan preserveDir without merging or disabling configs`() = runBlocking {
        val preserveDir = BackupHelper.getWgPreserveDir(context).apply { mkdirs() }
        val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        File(wgDir, "wg10.conf").writeText(confKeyA_PeerB)
        inMemoryWgConfigs.add(makeWgConfig(id = 10, name = "Healthy10", isActive = true))

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.MERGE_INACTIVE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(20, "Orphan20", "", "", true, false, false, false, false, true, false, "", 1L, "wg20.conf")
                ),
                hops = emptyList()
            ),
            preservedConfs = mapOf("wg20.conf" to confKeyD_PeerE),
            stampPending = false
        )
        assertEquals(
            WireguardManager.WgRestorePhase.IDLE,
            WireguardManager.queryWgRestorePhase(appDatabase)
        )

        assertTrue(WireguardManager.performRestore())
        assertFalse("Orphan preserveDir must be deleted when state is IDLE", preserveDir.exists())
        assertEquals(setOf(10), inMemoryWgConfigs.map { it.id }.toSet())
        assertTrue(File(wgDir, "wg10.conf").exists())
        assertFalse(File(wgDir, "wg20.conf").exists())
        coVerify(exactly = 0) { wgConfigRepo.disableConfig(10) }
        coVerify(exactly = 0) { wgConfigRepo.deleteOnAppRestore() }
    }

    @Test
    fun `performRestore MERGE_INACTIVE retry after COMMITTED phase skips rebuilding merge and drops state table`() = runBlocking {
        val preserveDir = BackupHelper.getWgPreserveDir(context).apply { mkdirs() }
        val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "30.conf").writeText(confKeyD_PeerE)
        File(wgDir, "wg10.conf").writeText(confKeyA_PeerB)
        File(wgDir, "wg11.conf").writeText(confKeyD_PeerE)
        File(wgDir, "wg99.conf").writeText("stale")

        inMemoryWgConfigs.add(makeWgConfig(id = 10, name = "Local10", isActive = true))
        inMemoryWgConfigs.add(makeWgConfig(id = 11, name = "Imported11", isActive = false))

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.MERGE_INACTIVE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(10, "Local10", "", "", true, false, false, false, false, true, false, "", 1L, "wg10.conf")
                ),
                hops = emptyList()
            ),
            preservedConfs = mapOf("wg10.conf" to confKeyA_PeerB),
            stampPending = false
        )
        stampCommitted()
        clearMocks(wgConfigRepo, answers = false, recordedCalls = true)

        assertTrue(WireguardManager.performRestore())

        coVerify(exactly = 0) { wgConfigRepo.deleteOnAppRestore() }
        coVerify(exactly = 0) { wgConfigRepo.insert(any()) }
        assertEquals(setOf(10, 11), inMemoryWgConfigs.map { it.id }.toSet())
        assertTrue(File(wgDir, "wg10.conf").exists())
        assertTrue(File(wgDir, "wg11.conf").exists())
        assertFalse(File(wgDir, "wg99.conf").exists())
        assertFalse(preserveDir.exists())
        assertFalse(tempWgDir.exists())
        assertEquals(
            WireguardManager.WgRestorePhase.IDLE,
            WireguardManager.queryWgRestorePhase(appDatabase)
        )
    }

    @Test
    fun `performRestore MERGE_INACTIVE restores live files when installing staged file fails`() = runBlocking {
        val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        val existingLive = File(wgDir, "wg2.conf").apply { writeText("ORIGINAL_WG2") }
        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "1.conf").writeText(confKeyD_PeerE)
        File(tempWgDir, "2.conf").writeText(confKeyA_PeerC)

        inMemoryWgConfigs.add(makeWgConfig(id = 1, name = "B1", isActive = false))
        inMemoryWgConfigs.add(makeWgConfig(id = 2, name = "B2", isActive = false))

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.MERGE_INACTIVE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(1, "Local1", "", "", true, false, false, false, false, true, false, "", 1L, "wg1.conf")
                ),
                hops = emptyList()
            ),
            preservedConfs = mapOf("wg1.conf" to confKeyA_PeerB)
        )

        mockkObject(WireguardConfigFileManager)
        coEvery { WireguardConfigFileManager.write(any<Context>(), any(), eq("wg3.conf")) } throws java.io.IOException("disk full")

        assertFalse(WireguardManager.performRestore())
        assertEquals("ORIGINAL_WG2", existingLive.readText())
        assertFalse(File(wgDir, "wg3.conf").exists())
        assertTrue(BackupHelper.getWgPreserveDir(context).exists())
    }

    @Test
    fun `performRestore KEEP_CURRENT returns false and keeps manifest when preserved insert fails`() = runBlocking {
        inMemoryWgConfigs.add(makeWgConfig(id = 9, name = "Backup9", isActive = false))
        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.KEEP_CURRENT,
                wgExcludedBackup = true,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(1, "P1", "", "", true, false, false, false, false, true, false, "", 1L, "wg1.conf"),
                    PreservedWgConfig(2, "P2", "", "", false, false, false, false, false, true, false, "", 2L, "wg2.conf")
                ),
                hops = emptyList()
            ),
            preservedConfs = mapOf("wg1.conf" to confKeyA_PeerB, "wg2.conf" to confKeyD_PeerE)
        )
        coEvery { wgConfigRepo.insert(match { it.id == 2 }) } throws RuntimeException("simulated keep insert failure")

        val koin = org.koin.core.context.GlobalContext.get()
        val prevAppDb = koin.get<AppDatabase>()
        stopKoin()
        startKoin {
            modules(module {
                single { persistentState }
                single { wgConfigRepo }
                single { wgHopRepo }
                single { appConfig }
                single { wgAppContext }
            })
        }
        try {
            assertFalse(WireguardManager.performRestore())
        } finally {
            stopKoin()
            startKoin {
                modules(module {
                    single { prevAppDb }
                    single { logDatabase }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                    single { appConfig }
                    single { wgAppContext }
                })
            }
        }
        assertTrue(inMemoryWgConfigs.any { it.id == 9 && it.name == "Backup9" })
        assertTrue(BackupHelper.getWgPreserveDir(context).exists())
    }

    @Test
    fun `performRestore REPLACE returns false and keeps manifest when legacy file write fails`() = runBlocking {
        val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        // Make target wg5.conf a directory so writeBytes() throws IOException cross-platform.
        File(wgDir, "wg5.conf").mkdirs()
        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "5.conf").writeText(confKeyA_PeerB)
        inMemoryWgConfigs.add(makeWgConfig(id = 5, name = "BackupCfg", isActive = false))

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.REPLACE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = emptyList(),
                hops = emptyList()
            )
        )

        assertFalse(WireguardManager.performRestore())
        val preserveDir = BackupHelper.getWgPreserveDir(context)
        assertTrue("Manifest must remain after legacy restore write failure", File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE).exists())
        assertTrue("Temp dir must remain after legacy restore write failure", tempWgDir.exists())
        assertTrue("DB row must be preserved on legacy write failure for retry", inMemoryWgConfigs.any { it.id == 5 })
        coVerify(exactly = 0) { wgConfigRepo.deleteConfig(5) }
        coVerify(exactly = 0) { ProxyManager.removeProxyId("wg5") }
        coVerify(exactly = 0) { wgHopRepo.deleteBySrcOrHop("wg5") }
    }

    @Test
    fun `performRestore REPLACE retains DB row and mappings when parent dir cannot be created`() = runBlocking {
        // Create BACKUP_WG_DIR as a regular file so mkdirs/createTempFile fails cross-platform.
        val wgDirAsFile = File(context.filesDir, BackupHelper.BACKUP_WG_DIR)
        wgDirAsFile.writeText("not-a-directory")
        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "6.conf").writeText(confKeyA_PeerB)
        inMemoryWgConfigs.add(makeWgConfig(id = 6, name = "BackupCfg6", isActive = false))

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.REPLACE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = emptyList(),
                hops = emptyList()
            )
        )

        assertFalse(WireguardManager.performRestore())
        assertTrue("DB row must be preserved when parent dir creation fails", inMemoryWgConfigs.any { it.id == 6 })
        assertTrue("Temp dir must remain for retry when parent dir creation fails", tempWgDir.exists())
        coVerify(exactly = 0) { wgConfigRepo.deleteConfig(6) }
        coVerify(exactly = 0) { ProxyManager.removeProxyId("wg6") }
        coVerify(exactly = 0) { wgHopRepo.deleteBySrcOrHop("wg6") }
    }

    @Test
    fun `performRestore retains preserveDir and skips legacy fallback when manifest read throws IOException`() = runBlocking {
        val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        val liveWg10 = File(wgDir, "wg10.conf").apply { writeText("LOCAL_LIVE_WG10") }
        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "10.conf").writeText(confKeyD_PeerE)
        inMemoryWgConfigs.add(makeWgConfig(id = 10, name = "Backup10", isActive = false))

        val preserveDir = BackupHelper.getWgPreserveDir(context).apply { mkdirs() }
        assertTrue(WireguardManager.stampWgRestorePending(appDatabase))
        // Make manifest path a directory so manifestFile.readText() throws IOException cross-platform.
        File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE).mkdirs()
        val preservedWg10 = File(preserveDir, "wg10.conf").apply { writeText(confKeyA_PeerB) }

        assertFalse(WireguardManager.performRestore())
        assertTrue("preserveDir must remain when manifest cannot be read", preserveDir.exists())
        assertTrue("preserved config must remain when manifest cannot be read", preservedWg10.exists())
        assertEquals("Live wg10.conf must not be overwritten by legacy fallback", "LOCAL_LIVE_WG10", liveWg10.readText())
    }

    @Test
    fun `performRestore KEEP_CURRENT resumes cleanup from _wg_restore_state COMMITTED without re-merging`() = runBlocking {
        val preserveDir = BackupHelper.getWgPreserveDir(context).apply { mkdirs() }
        val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "30.conf").writeText(confKeyD_PeerE)
        File(wgDir, "wg10.conf").writeText(confKeyA_PeerB)
        File(wgDir, "wg11.conf").writeText(confKeyD_PeerE)
        File(wgDir, "wg99.conf").writeText("stale")

        inMemoryWgConfigs.add(makeWgConfig(id = 10, name = "Local10", isActive = true))
        inMemoryWgConfigs.add(makeWgConfig(id = 11, name = "Imported11", isActive = false))

        val manifest = WgRestoreManifest(
            policy = WgRestorePolicy.KEEP_CURRENT,
            wgExcludedBackup = false,
            localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
            localProxyType = AppConfig.ProxyType.WIREGUARD.name,
            configs = listOf(
                PreservedWgConfig(10, "Local10", "", "", true, false, false, false, false, true, false, "", 1L, "wg10.conf")
            ),
            hops = emptyList()
        )
        writeManifest(manifest, preservedConfs = mapOf("wg10.conf" to confKeyA_PeerB), stampPending = false)
        stampCommitted()
        clearMocks(wgConfigRepo, answers = false, recordedCalls = true)

        assertTrue(WireguardManager.performRestore())

        coVerify(exactly = 0) { wgConfigRepo.deleteOnAppRestore() }
        coVerify(exactly = 0) { wgConfigRepo.insert(any()) }
        assertEquals(setOf(10, 11), inMemoryWgConfigs.map { it.id }.toSet())
        assertTrue(File(wgDir, "wg10.conf").exists())
        assertTrue(File(wgDir, "wg11.conf").exists())
        assertFalse(File(wgDir, "wg99.conf").exists())
        assertFalse(preserveDir.exists())
        assertFalse(tempWgDir.exists())
        val stateTableExists = appDatabase.openHelper.writableDatabase.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
            arrayOf(WireguardManager.WG_RESTORE_STATE_TABLE)
        ).use { it.moveToFirst() }
        assertFalse("_wg_restore_state table must be dropped after cleanup", stateTableExists)
    }

    @Test
    fun `load initializes mappings and lastAddedConfigId but skips conf files while wg_restore_manifest is pending`() = runBlocking {
        WireguardManager.awaitInit()
        clearMocks(wgConfigRepo, answers = false, recordedCalls = true)

        val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        File(wgDir, "wg42.conf").writeText(confKeyA_PeerB)
        inMemoryWgConfigs.add(makeWgConfig(id = 42, name = "Pending42", isActive = true, isLockdown = true))
        coEvery { wgConfigRepo.getLastAddedConfigId() } returns 42
        every { persistentState.wireguardPlainFileMigrationDone } returns true

        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.MERGE_INACTIVE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = emptyList(),
                hops = emptyList()
            )
        )

        val loadedFalse = WireguardManager.load(forceRefresh = false)
        val loadedTrue = WireguardManager.load(forceRefresh = true)

        assertEquals(0, loadedFalse)
        assertEquals(0, loadedTrue)
        assertNull("Pending manifest must skip parsing .conf files", WireguardManager.getConfigById(42))
        val mapping = WireguardManager.getConfigFilesById(42)
        assertNotNull("Pending manifest must still load DB mappings for lockdown checks", mapping)
        assertEquals("Pending42", mapping!!.name)
        assertTrue(WireguardManager.isAnyProxyLockdown(listOf("wg42")))
        val lastIdField = WireguardManager::class.java.getDeclaredField("lastAddedConfigId").apply {
            isAccessible = true
        }
        assertEquals(42, lastIdField.getInt(WireguardManager))
        coVerify(exactly = 2) { wgConfigRepo.getWgConfigs() }
        coVerify(exactly = 2) { wgConfigRepo.getLastAddedConfigId() }
    }

    @Test
    fun `performRestore KEEP_CURRENT fails fast without mutating db when preserved canonical and legacy conf are all missing`() = runBlocking {
        WireguardManager.awaitInit()
        inMemoryWgConfigs.add(makeWgConfig(id = 9, name = "Backup9", isActive = false))
        val missingLegacy = File(tempFolder.root, "does_not_exist.conf").absolutePath
        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.KEEP_CURRENT,
                wgExcludedBackup = true,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(1, "Missing1", missingLegacy, "", true, false, false, false, false, true, false, "", 1L, "wg1.conf")
                ),
                hops = emptyList()
            )
        )

        assertFalse(WireguardManager.performRestore())
        assertTrue(inMemoryWgConfigs.any { it.id == 9 && it.name == "Backup9" })
        val manifestFile = File(BackupHelper.getWgPreserveDir(context), BackupHelper.WG_RESTORE_MANIFEST_FILE)
        assertTrue("Manifest must remain for retry when preserved conf is missing", manifestFile.exists())
    }

    @Test
    fun `performRestore KEEP_CURRENT falls back to legacy entry configPath when preserved and canonical files are missing`() = runBlocking {
        WireguardManager.awaitInit()
        val legacyFile = File(tempFolder.root, "legacy_wg1.conf").apply { writeText(confKeyA_PeerB) }
        try {
            writeManifest(
                WgRestoreManifest(
                    policy = WgRestorePolicy.KEEP_CURRENT,
                    wgExcludedBackup = true,
                    localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                    localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                    configs = listOf(
                        PreservedWgConfig(1, "Legacy1", legacyFile.absolutePath, "", true, false, false, false, false, true, false, "", 1L, "wg1.conf")
                    ),
                    hops = emptyList()
                )
            )

            assertTrue(WireguardManager.performRestore())
            assertTrue(inMemoryWgConfigs.any { it.id == 1 && it.name == "Legacy1" })
            assertEquals(
                WireguardManager.WgRestorePhase.IDLE,
                WireguardManager.queryWgRestorePhase(appDatabase)
            )
            assertFalse(File(BackupHelper.getWgPreserveDir(context), BackupHelper.WG_RESTORE_MANIFEST_FILE).exists())
        } finally {
            WireguardManager.clearLegacyRestoreInstalledIds()
        }
    }

    @Test
    fun `restoreProcessRetrieveWireGuardConfigs returns false and repopulates db mappings and lastAddedConfigId on failure`() = runBlocking {
        WireguardManager.awaitInit()
        inMemoryWgConfigs.add(makeWgConfig(id = 77, name = "Lockdown77", isActive = true, isLockdown = true))
        coEvery { wgConfigRepo.getLastAddedConfigId() } returns 77
        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.KEEP_CURRENT,
                wgExcludedBackup = true,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(77, "Lockdown77", "", "", true, false, true, false, false, true, false, "", 1L, "wg77.conf")
                ),
                hops = emptyList()
            )
        )

        assertFalse(WireguardManager.restoreProcessRetrieveWireGuardConfigs())
        assertNull(WireguardManager.getConfigById(77))
        val mapping = WireguardManager.getConfigFilesById(77)
        assertNotNull("DB-backed mapping must be repopulated after failed restore", mapping)
        assertTrue(WireguardManager.isAnyProxyLockdown(listOf("wg77")))
        val lastIdField = WireguardManager::class.java.getDeclaredField("lastAddedConfigId").apply {
            isAccessible = true
        }
        assertTrue(lastIdField.getInt(WireguardManager) >= 77)
    }

    @Test
    fun `finishRestoreCleanup drops _wg_restore_state without writing legacy restore proof`() = runBlocking {
        WireguardManager.awaitInit()
        try {
            WireguardManager.clearLegacyRestoreInstalledIds()
            writeManifest(
                WgRestoreManifest(
                    policy = WgRestorePolicy.KEEP_CURRENT,
                    wgExcludedBackup = true,
                    localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                    localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                    configs = listOf(
                        PreservedWgConfig(10, "Local10", "", "", true, false, false, false, false, true, false, "", 1L, "wg10.conf")
                    ),
                    hops = emptyList()
                ),
                preservedConfs = mapOf("wg10.conf" to confKeyA_PeerB)
            )

            assertTrue(WireguardManager.performRestore())
            assertEquals(
                WireguardManager.WgRestorePhase.IDLE,
                WireguardManager.queryWgRestorePhase(appDatabase)
            )
            assertTrue(
                "Policy restore cleanup must not write legacy restore proof",
                WireguardManager.readLegacyRestoreInstalledIds().isEmpty()
            )
            assertFalse(File(BackupHelper.getWgPreserveDir(context), BackupHelper.WG_RESTORE_MANIFEST_FILE).exists())
        } finally {
            WireguardManager.clearLegacyRestoreInstalledIds()
        }
    }

    @Test
    fun `finishRestoreCleanup returns false and retains manifest when dropping _wg_restore_state fails`() = runBlocking {
        WireguardManager.awaitInit()
        val koin = org.koin.core.context.GlobalContext.get()
        val prevAppDb = koin.get<AppDatabase>()
        val failingSqlDb = mockk<androidx.sqlite.db.SupportSQLiteDatabase>(relaxed = true) {
            every { query(match<String> { it.contains("sqlite_master") }, any()) } answers {
                android.database.MatrixCursor(arrayOf("exists")).apply { addRow(arrayOf(1)) }
            }
            every { query(match<String> { it.contains("SELECT phase FROM") }) } answers {
                android.database.MatrixCursor(arrayOf("phase")).apply { addRow(arrayOf("PENDING")) }
            }
            every { execSQL(WireguardManager.SQL_DROP_WG_RESTORE_STATE) } throws RuntimeException("simulated db locked")
        }
        val failingOpenHelper = mockk<androidx.sqlite.db.SupportSQLiteOpenHelper>(relaxed = true) {
            every { writableDatabase } returns failingSqlDb
        }
        val failingAppDb = mockk<AppDatabase>(relaxed = true) {
            every { openHelper } returns failingOpenHelper
        }

        val manifestFile = File(BackupHelper.getWgPreserveDir(context), BackupHelper.WG_RESTORE_MANIFEST_FILE)
        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.REPLACE,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.NONE.name,
                localProxyType = AppConfig.ProxyType.NONE.name,
                configs = emptyList(),
                hops = emptyList()
            )
        )

        stopKoin()
        startKoin {
            modules(module {
                single { failingAppDb }
                single { logDatabase }
                single { persistentState }
                single { wgConfigRepo }
                single { wgHopRepo }
                single { appConfig }
                single { wgAppContext }
            })
        }
        try {
            assertFalse(WireguardManager.performRestore())
            assertTrue("Manifest must be retained when dropping _wg_restore_state fails", manifestFile.exists())
        } finally {
            stopKoin()
            startKoin {
                modules(module {
                    single { prevAppDb }
                    single { logDatabase }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                    single { appConfig }
                    single { wgAppContext }
                })
            }
        }
    }

    @Test
    fun `performRestore COMMITTED resume keeps all surviving db configs and removes stale conf files`() = runBlocking {
        WireguardManager.awaitInit()
        try {
            WireguardManager.clearLegacyRestoreInstalledIds()
            val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
            File(wgDir, "wg10.conf").writeText(confKeyA_PeerB)
            File(wgDir, "wg11.conf").writeText(confKeyD_PeerE)
            File(wgDir, "wg99.conf").writeText("stale")

            inMemoryWgConfigs.add(makeWgConfig(id = 10, name = "Local10", isActive = true))
            inMemoryWgConfigs.add(makeWgConfig(id = 11, name = "Imported11", isActive = false))

            writeManifest(
                WgRestoreManifest(
                    policy = WgRestorePolicy.MERGE_INACTIVE,
                    wgExcludedBackup = false,
                    localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                    localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                    configs = listOf(
                        PreservedWgConfig(10, "Local10", "", "", true, false, false, false, false, true, false, "", 1L, "wg10.conf")
                    ),
                    hops = emptyList()
                ),
                preservedConfs = mapOf("wg10.conf" to confKeyA_PeerB),
                stampPending = false
            )
            stampCommitted()

            assertTrue(WireguardManager.performRestore())
            assertTrue(File(wgDir, "wg10.conf").exists())
            assertTrue("Imported config 11 must be kept from surviving DB rows", File(wgDir, "wg11.conf").exists())
            assertFalse(File(wgDir, "wg99.conf").exists())
            assertEquals(
                WireguardManager.WgRestorePhase.IDLE,
                WireguardManager.queryWgRestorePhase(appDatabase)
            )
            assertTrue(WireguardManager.readLegacyRestoreInstalledIds().isEmpty())
        } finally {
            WireguardManager.clearLegacyRestoreInstalledIds()
        }
    }

    @Test
    fun `mutations are blocked while restore db swap is in progress or pending manifest reconciliation fails`() = runBlocking {
        WireguardManager.awaitInit()
        inMemoryWgConfigs.add(makeWgConfig(id = 50, name = "Existing50", isActive = false))
        clearMocks(wgConfigRepo, answers = false, recordedCalls = true)

        BackupHelper.isRestoreDbSwapInProgress = true
        try {
            assertFalse(WireguardManager.ensureRestoreReconciledForMutation())
            assertNull(WireguardManager.addConfig(mockk(relaxed = true), "Blocked"))
            assertNull(WireguardManager.addOrUpdateInterface(0, "BlockedIface", mockk(relaxed = true)))
            WireguardManager.deleteConfig(50)
            WireguardManager.deleteAllConfigs()
            coVerify(exactly = 0) { wgConfigRepo.insert(any()) }
            coVerify(exactly = 0) { wgConfigRepo.deleteConfig(any()) }
            assertTrue(inMemoryWgConfigs.any { it.id == 50 })
        } finally {
            BackupHelper.isRestoreDbSwapInProgress = false
        }

        // With swap flag cleared but an unrecoverable pending manifest, mutations stay blocked.
        val manifestFile = File(BackupHelper.getWgPreserveDir(context), BackupHelper.WG_RESTORE_MANIFEST_FILE)
        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.KEEP_CURRENT,
                wgExcludedBackup = true,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(50, "Missing50", "", "", true, false, false, false, false, true, false, "", 1L, "wg50.conf")
                ),
                hops = emptyList()
            )
        )
        assertFalse(WireguardManager.ensureRestoreReconciledForMutation())
        WireguardManager.deleteConfig(50)
        WireguardManager.deleteAllConfigs()
        coVerify(exactly = 0) { wgConfigRepo.deleteConfig(any()) }
        assertTrue(manifestFile.exists())
        assertTrue(inMemoryWgConfigs.any { it.id == 50 })
    }

    @Test
    fun `ensureRestoreReconciledForMutation reconciles healthy pending and committed state before allowing mutations`() = runBlocking {
        WireguardManager.awaitInit()
        try {
            val manifestFile = File(BackupHelper.getWgPreserveDir(context), BackupHelper.WG_RESTORE_MANIFEST_FILE)
            writeManifest(
                WgRestoreManifest(
                    policy = WgRestorePolicy.KEEP_CURRENT,
                    wgExcludedBackup = true,
                    localProxyProvider = AppConfig.ProxyProvider.NONE.name,
                    localProxyType = AppConfig.ProxyType.NONE.name,
                    configs = emptyList(),
                    hops = emptyList()
                )
            )
            assertTrue(manifestFile.exists())
            assertEquals(
                WireguardManager.WgRestorePhase.PENDING,
                WireguardManager.queryWgRestorePhase(appDatabase)
            )

            assertTrue(WireguardManager.ensureRestoreReconciledForMutation())
            assertFalse("Healthy pending manifest must be cleared by reconciliation", manifestFile.exists())
            assertEquals(
                WireguardManager.WgRestorePhase.IDLE,
                WireguardManager.queryWgRestorePhase(appDatabase)
            )

            // Also verify COMMITTED state reconciles and blocks only until cleanup completes.
            writeManifest(
                WgRestoreManifest(
                    policy = WgRestorePolicy.MERGE_INACTIVE,
                    wgExcludedBackup = false,
                    localProxyProvider = AppConfig.ProxyProvider.NONE.name,
                    localProxyType = AppConfig.ProxyType.NONE.name,
                    configs = emptyList(),
                    hops = emptyList()
                ),
                stampPending = false
            )
            stampCommitted()
            assertEquals(
                WireguardManager.WgRestorePhase.COMMITTED,
                WireguardManager.queryWgRestorePhase(appDatabase)
            )
            assertTrue(WireguardManager.ensureRestoreReconciledForMutation())
            assertFalse(manifestFile.exists())
            assertEquals(
                WireguardManager.WgRestorePhase.IDLE,
                WireguardManager.queryWgRestorePhase(appDatabase)
            )
        } finally {
            WireguardManager.clearLegacyRestoreInstalledIds()
        }
    }

    @Test
    fun `mutations are blocked while COMMITTED restore cannot be cleared`() = runBlocking {
        WireguardManager.awaitInit()
        inMemoryWgConfigs.add(makeWgConfig(id = 60, name = "Existing60", isActive = false))
        val koin = org.koin.core.context.GlobalContext.get()
        val prevAppDb = koin.get<AppDatabase>()
        val failingSqlDb = mockk<androidx.sqlite.db.SupportSQLiteDatabase>(relaxed = true) {
            every { query(match<String> { it.contains("sqlite_master") }, any()) } answers {
                android.database.MatrixCursor(arrayOf("exists")).apply { addRow(arrayOf(1)) }
            }
            every { query(match<String> { it.contains("SELECT phase FROM") }) } answers {
                android.database.MatrixCursor(arrayOf("phase")).apply { addRow(arrayOf("COMMITTED")) }
            }
            every { execSQL(WireguardManager.SQL_DROP_WG_RESTORE_STATE) } throws RuntimeException("simulated db locked")
        }
        val failingOpenHelper = mockk<androidx.sqlite.db.SupportSQLiteOpenHelper>(relaxed = true) {
            every { writableDatabase } returns failingSqlDb
        }
        val failingAppDb = mockk<AppDatabase>(relaxed = true) {
            every { openHelper } returns failingOpenHelper
        }

        stopKoin()
        startKoin {
            modules(module {
                single { failingAppDb }
                single { logDatabase }
                single { persistentState }
                single { wgConfigRepo }
                single { wgHopRepo }
                single { appConfig }
                single { wgAppContext }
            })
        }
        try {
            assertFalse(WireguardManager.ensureRestoreReconciledForMutation())
            clearMocks(wgConfigRepo, answers = false, recordedCalls = true)
            WireguardManager.deleteConfig(60)
            WireguardManager.deleteAllConfigs()
            coVerify(exactly = 0) { wgConfigRepo.deleteConfig(any()) }
            assertTrue(inMemoryWgConfigs.any { it.id == 60 })
        } finally {
            stopKoin()
            startKoin {
                modules(module {
                    single { prevAppDb }
                    single { logDatabase }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                    single { appConfig }
                    single { wgAppContext }
                })
            }
        }
    }
}
