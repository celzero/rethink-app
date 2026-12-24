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
import com.celzero.bravedns.util.Utilities
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
        BackupHelper.isRestoreDbSwapInProgress = false
        try {
            WireguardManager::class.java.getDeclaredField("lastAddedConfigId").apply {
                isAccessible = true
                setInt(WireguardManager, 0)
            }
        } catch (_: Exception) {
        }
        clearWgDirs()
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

    private fun buildBackupAgent(backupPath: String, includeWg: Boolean? = null): BackupAgent {
        val data = if (includeWg == null) {
            workDataOf(BackupHelper.DATA_BUILDER_BACKUP_PATH to backupPath)
        } else {
            workDataOf(
                BackupHelper.DATA_BUILDER_BACKUP_PATH to backupPath,
                BackupHelper.DATA_BUILDER_INCLUDE_WG to includeWg
            )
        }
        return TestListenableWorkerBuilder<BackupAgent>(
            context = context,
            inputData = data
        ).build()
    }

    private fun buildRestoreAgent(
        restorePath: String? = null,
        policy: WgRestorePolicy? = null
    ): RestoreAgent {
        val pairs = mutableListOf<Pair<String, Any?>>()
        if (restorePath != null) pairs.add(BackupHelper.DATA_BUILDER_RESTORE_PATH to restorePath)
        if (policy != null) pairs.add(BackupHelper.DATA_BUILDER_WG_RESTORE_POLICY to policy.name)
        return TestListenableWorkerBuilder<RestoreAgent>(
            context = context,
            inputData = workDataOf(*pairs.toTypedArray())
        ).build()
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
    }

    // ------------------------------------------------------------------------
    // 2. BackupAgent opt-out and opt-in
    // ------------------------------------------------------------------------

    @Test
    fun `BackupAgent opt-out strips WG from snapshot and prefs while keeping live data intact`() = runBlocking {
        val liveWgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        val liveConf = File(liveWgDir, "wg1.conf").apply { writeText(confKeyA_PeerB) }

        val cfg1 = makeWgConfig(id = 1, name = "Home", isActive = true)
        appDatabase.wgConfigFilesDAO().insert(cfg1)
        inMemoryWgConfigs.add(cfg1)

        // WG hop + RPN hop
        appDatabase.wgHopMapDao().insert(WgHopMap(0, "wg1", "wg2", true, "ok"))
        appDatabase.wgHopMapDao().insert(WgHopMap(0, "wgwin", "rpn_exit", false, "rpn"))

        // ProxyApplicationMapping: uid 1001 sole wg1; uid 1002 has wg2 + SOCKS5
        val rawDb = appDatabase.openHelper.writableDatabase
        rawDb.execSQL(
            "INSERT INTO ProxyApplicationMapping (uid, packageName, appName, proxyId, proxyName, isActive) VALUES (1001, 'com.sole.app', 'Sole App', 'wg1', 'Home', 1)"
        )
        rawDb.execSQL(
            "INSERT INTO ProxyApplicationMapping (uid, packageName, appName, proxyId, proxyName, isActive) VALUES (1002, 'com.dual.app', 'Dual App', 'wg2', 'Work', 1)"
        )
        rawDb.execSQL(
            "INSERT INTO ProxyApplicationMapping (uid, packageName, appName, proxyId, proxyName, isActive) VALUES (1002, 'com.dual.app', 'Dual App', 'socks5', 'Socks', 1)"
        )

        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit()
            .putString("proxy_proxyprovider", AppConfig.ProxyProvider.WIREGUARD.name)
            .putString("proxy_proxytype", AppConfig.ProxyType.WIREGUARD.name)
            .commit()

        val outFile = File(tempFolder.root, "opt_out.rbk")
        val agent = buildBackupAgent(outFile.absolutePath, includeWg = false)
        assertEquals(
            ListenableWorker.Result.success(workDataOf(BackupHelper.DATA_LOGS_SKIPPED to false)),
            agent.doWork()
        )

        // Inspect archive
        val extractDir = tempFolder.newFolder("extracted_opt_out")
        ZipFile(outFile).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toList()
            assertFalse("Archive must contain 0 .conf files", names.any { it.endsWith(".conf") })
            zip.entries().asSequence().forEach { entry ->
                val target = File(extractDir, entry.name)
                zip.getInputStream(entry).use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }

        val metaText = File(extractDir, BackupHelper.METADATA_FILENAME).readText()
        assertTrue(BackupHelper.isWgExcludedMetadata(metaText))

        // Verify stripped snapshot DB
        val snapDbFile = File(extractDir, AppDatabase.DATABASE_NAME)
        SQLiteDatabase.openDatabase(snapDbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { snapDb ->
            snapDb.rawQuery("SELECT COUNT(*) FROM WgConfigFiles", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0, c.getInt(0))
            }
            val hops = mutableListOf<String>()
            snapDb.rawQuery("SELECT src FROM WgHopMap", null).use { c ->
                while (c.moveToNext()) hops.add(c.getString(0))
            }
            assertEquals(listOf("wgwin"), hops)

            // uid 1001 cleared to ""
            snapDb.rawQuery(
                "SELECT proxyId, proxyName, isActive FROM ProxyApplicationMapping WHERE uid = 1001",
                null
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("", c.getString(0))
                assertEquals("", c.getString(1))
                assertEquals(0, c.getInt(2))
            }
            // uid 1002 wg2 deleted, socks5 preserved
            val dualProxies = mutableListOf<String>()
            snapDb.rawQuery(
                "SELECT proxyId FROM ProxyApplicationMapping WHERE uid = 1002",
                null
            ).use { c ->
                while (c.moveToNext()) dualProxies.add(c.getString(0))
            }
            assertEquals(listOf("socks5"), dualProxies)
        }

        // Verify stripped prefs
        ObjectInputStream(File(extractDir, BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME).inputStream()).use { ois ->
            @Suppress("UNCHECKED_CAST")
            val snapPrefs = ois.readObject() as Map<String, *>
            assertEquals(AppConfig.ProxyProvider.NONE.name, snapPrefs["proxy_proxyprovider"])
            assertEquals(AppConfig.ProxyType.NONE.name, snapPrefs["proxy_proxytype"])
        }

        // Verify live state remained untouched
        assertTrue(liveConf.exists())
        assertEquals(1, appDatabase.wgConfigFilesDAO().getWgConfigs().size)
        assertEquals(2, appDatabase.wgHopMapDao().getAll().size)
        assertEquals(
            AppConfig.ProxyProvider.WIREGUARD.name,
            prefs.getString("proxy_proxyprovider", null)
        )
    }

    @Test
    fun `BackupAgent opt-in includes conf files and keeps WgConfigFiles and WgHopMap intact`() = runBlocking {
        val liveWgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        File(liveWgDir, "wg1.conf").writeText(confKeyA_PeerB)

        val cfg1 = makeWgConfig(id = 1, name = "Home", isActive = true)
        appDatabase.wgConfigFilesDAO().insert(cfg1)
        inMemoryWgConfigs.add(cfg1)
        appDatabase.wgHopMapDao().insert(WgHopMap(0, "wg1", "wg2", true, "ok"))

        val outFile = File(tempFolder.root, "opt_in.rbk")
        val agent = buildBackupAgent(outFile.absolutePath, includeWg = true)
        assertEquals(
            ListenableWorker.Result.success(workDataOf(BackupHelper.DATA_LOGS_SKIPPED to false)),
            agent.doWork()
        )

        val extractDir = tempFolder.newFolder("extracted_opt_in")
        ZipFile(outFile).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            assertTrue(names.contains("1.conf"))
            zip.entries().asSequence().forEach { entry ->
                val target = File(extractDir, entry.name)
                zip.getInputStream(entry).use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }

        val metaText = File(extractDir, BackupHelper.METADATA_FILENAME).readText()
        assertFalse(BackupHelper.isWgExcludedMetadata(metaText))

        SQLiteDatabase.openDatabase(
            File(extractDir, AppDatabase.DATABASE_NAME).path,
            null,
            SQLiteDatabase.OPEN_READONLY
        ).use { snapDb ->
            snapDb.rawQuery("SELECT COUNT(*) FROM WgConfigFiles", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
            snapDb.rawQuery("SELECT COUNT(*) FROM WgHopMap", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
        }
    }

    // ------------------------------------------------------------------------
    // 3. RestoreAgent pre-swap snapshot & policy enforcement
    // ------------------------------------------------------------------------

    private fun prepareBackupRbkForRestoreTest(
        fileName: String,
        wgExcluded: Boolean,
        includeConf: Boolean,
        appDbVersion: Int
    ): File {
        val staging = tempFolder.newFolder("staging_$fileName")
        val backupAppDb = File(staging, AppDatabase.DATABASE_NAME)
        val currentAppDbFile = context.getDatabasePath(AppDatabase.DATABASE_NAME)
        if (appDbVersion == appDatabase.openHelper.writableDatabase.version) {
            appDatabase.close()
            logDatabase.close()
            currentAppDbFile.copyTo(backupAppDb, overwrite = true)
        } else {
            createSqliteDbWithVersion(backupAppDb, appDbVersion)
        }
        val backupLogDb = File(staging, LogDatabase.LOGS_DATABASE_NAME)
        createSqliteDbWithVersion(backupLogDb, 1)

        val prefsFile = File(staging, BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME)
        writeSerializedPrefs(prefsFile, hashMapOf(PersistentState.APP_VERSION to 100))

        val metaFile = File(staging, BackupHelper.METADATA_FILENAME)
        metaFile.writeText(
            "${BackupHelper.VERSION}:100|${BackupHelper.PACKAGE_NAME}:${context.packageName}|${BackupHelper.CREATED_TIME}:1|${BackupHelper.WG_EXCLUDED}:$wgExcluded"
        )

        val entries = mutableListOf(
            AppDatabase.DATABASE_NAME to backupAppDb.readBytes(),
            LogDatabase.LOGS_DATABASE_NAME to backupLogDb.readBytes(),
            BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME to prefsFile.readBytes(),
            BackupHelper.METADATA_FILENAME to metaFile.readBytes()
        )
        if (includeConf) {
            entries.add("${BackupHelper.BACKUP_WG_DIR}/10.conf" to confKeyD_PeerE.toByteArray())
        }

        val rbk = File(tempFolder.root, fileName)
        rbk.writeBytes(createZipBytes(entries))
        return rbk
    }

    private fun swapKoinToVersionStubs(appVersion: Int, logVersion: Int) {
        val appDbStub = mockk<AppDatabase>(relaxed = true)
        every { appDbStub.openHelper.writableDatabase.version } returns appVersion
        val logDbStub = mockk<LogDatabase>(relaxed = true)
        every { logDbStub.openHelper.writableDatabase.version } returns logVersion
        stopKoin()
        startKoin {
            modules(
                module {
                    single { wgAppContext }
                    single { appDbStub }
                    single { logDbStub }
                    single { appConfig }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                }
            )
        }
    }

    @Test
    fun `RestoreAgent wgExcluded forces KEEP_CURRENT over REPLACE`() = runBlocking {
        val liveWgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        File(liveWgDir, "wg1.conf").writeText(confKeyA_PeerB)
        val localCfg = makeWgConfig(id = 1, name = "LocalTunnel", isActive = true)

        val curAppVer = appDatabase.openHelper.writableDatabase.version
        val curLogVer = logDatabase.openHelper.writableDatabase.version
        val rbk = prepareBackupRbkForRestoreTest(
            fileName = "wg_excluded.rbk",
            wgExcluded = true,
            includeConf = true,
            appDbVersion = curAppVer
        )

        // Replace Koin DBs with stubs (Windows file lock avoidance for swapDatabaseFile)
        val appDbStub = mockk<AppDatabase>(relaxed = true)
        every { appDbStub.openHelper.writableDatabase.version } returns curAppVer
        coEvery { appDbStub.wgConfigFilesDAO().getWgConfigs() } returns listOf(localCfg)
        coEvery { appDbStub.wgHopMapDao().getAll() } returns emptyList()
        val logDbStub = mockk<LogDatabase>(relaxed = true)
        every { logDbStub.openHelper.writableDatabase.version } returns curLogVer
        stopKoin()
        startKoin {
            modules(
                module {
                    single { wgAppContext }
                    single { appDbStub }
                    single { logDbStub }
                    single { appConfig }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                }
            )
        }

        val agent = buildRestoreAgent()
        val ok = agent.doRestore(null, rbk.absolutePath, WgRestorePolicy.REPLACE)
        assertTrue(ok)

        val preserveDir = BackupHelper.getWgPreserveDir(context)
        val manifest = BackupHelper.parseWgRestoreManifest(
            File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE).readText()
        )
        assertNotNull(manifest)
        assertEquals(WgRestorePolicy.KEEP_CURRENT, manifest!!.policy)
        assertTrue(manifest.wgExcludedBackup)
        assertTrue(File(preserveDir, "wg1.conf").exists())

        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR)
        assertTrue(tempWgDir.listFiles()?.none { it.name.endsWith(".conf") } ?: true)
    }

    @Test
    fun `RestoreAgent MERGE_INACTIVE writes both preserve manifest and backup confs`() = runBlocking {
        val liveWgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        File(liveWgDir, "wg1.conf").writeText(confKeyA_PeerB)
        val localCfg = makeWgConfig(id = 1, name = "LocalTunnel", isActive = true)

        val curAppVer = appDatabase.openHelper.writableDatabase.version
        val curLogVer = logDatabase.openHelper.writableDatabase.version
        val rbk = prepareBackupRbkForRestoreTest(
            fileName = "wg_merge.rbk",
            wgExcluded = false,
            includeConf = true,
            appDbVersion = curAppVer
        )

        val appDbStub = mockk<AppDatabase>(relaxed = true)
        every { appDbStub.openHelper.writableDatabase.version } returns curAppVer
        coEvery { appDbStub.wgConfigFilesDAO().getWgConfigs() } returns listOf(localCfg)
        coEvery { appDbStub.wgHopMapDao().getAll() } returns emptyList()
        val logDbStub = mockk<LogDatabase>(relaxed = true)
        every { logDbStub.openHelper.writableDatabase.version } returns curLogVer
        stopKoin()
        startKoin {
            modules(
                module {
                    single { wgAppContext }
                    single { appDbStub }
                    single { logDbStub }
                    single { appConfig }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                }
            )
        }

        val agent = buildRestoreAgent()
        assertTrue(agent.doRestore(null, rbk.absolutePath, WgRestorePolicy.MERGE_INACTIVE))

        val preserveDir = BackupHelper.getWgPreserveDir(context)
        val manifest = BackupHelper.parseWgRestoreManifest(
            File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE).readText()
        )
        assertEquals(WgRestorePolicy.MERGE_INACTIVE, manifest!!.policy)
        assertTrue(File(preserveDir, "wg1.conf").exists())

        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR)
        assertTrue(File(tempWgDir, "10.conf").exists())
    }

    @Test
    fun `RestoreAgent failed restore cleans up temp_wireguard_preserve`() = runBlocking {
        val curAppVer = appDatabase.openHelper.writableDatabase.version
        val rbk = prepareBackupRbkForRestoreTest(
            fileName = "wg_abort.rbk",
            wgExcluded = false,
            includeConf = true,
            appDbVersion = curAppVer + 1
        )
        val agent = buildRestoreAgent()
        val ok = agent.doRestore(null, rbk.absolutePath, WgRestorePolicy.KEEP_CURRENT)
        assertFalse(ok)
        assertFalse(BackupHelper.getWgPreserveDir(context).exists())
    }

    // ------------------------------------------------------------------------
    // 4. WireguardManager.performRestore() end-to-end replay
    // ------------------------------------------------------------------------

    private fun writeManifest(
        manifest: WgRestoreManifest,
        preservedConfs: Map<String, String> = emptyMap(),
        stampPendingInDb: AppDatabase? = null
    ) {
        val preserveDir = BackupHelper.getWgPreserveDir(context).apply { mkdirs() }
        File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE)
            .writeText(BackupHelper.serializeWgRestoreManifest(manifest))
        preservedConfs.forEach { (fileName, content) ->
            File(preserveDir, fileName).writeText(content)
        }
        stampPendingInDb?.let { stampPendingMarker(it) }
    }

    private fun stampPendingMarker(db: AppDatabase) {
        val sqlDb = db.openHelper.writableDatabase
        sqlDb.execSQL(WireguardManager.SQL_CREATE_WG_RESTORE_PENDING)
        sqlDb.execSQL(WireguardManager.SQL_INSERT_WG_RESTORE_PENDING)
    }

    private fun hasPendingMarker(db: AppDatabase): Boolean {
        return WireguardManager.queryWgRestorePendingMarker(db) ==
            WireguardManager.PendingMarkerState.PRESENT
    }

    private fun hasPendingMarkerInFile(dbFile: File): Boolean {
        return SQLiteDatabase.openDatabase(
            dbFile.path,
            null,
            SQLiteDatabase.OPEN_READONLY
        ).use { db ->
            val hasTable = db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
                arrayOf(WireguardManager.WG_RESTORE_PENDING_TABLE)
            ).use { it.moveToFirst() }
            if (!hasTable) {
                false
            } else {
                db.rawQuery(
                    "SELECT 1 FROM ${WireguardManager.WG_RESTORE_PENDING_TABLE} WHERE id = 1",
                    null
                ).use { it.moveToFirst() }
            }
        }
    }

    private fun makePendingMarkerStubDb(
        appVersion: Int,
        state: WireguardManager.PendingMarkerState,
        localConfigs: List<WgConfigFiles> = emptyList()
    ): AppDatabase {
        val sqlDb = mockk<androidx.sqlite.db.SupportSQLiteDatabase>(relaxed = true)
        when (state) {
            WireguardManager.PendingMarkerState.PRESENT -> {
                every { sqlDb.query(any<String>(), any<Array<Any?>>()) } answers {
                    android.database.MatrixCursor(arrayOf("1")).apply { addRow(arrayOf(1)) }
                }
                every { sqlDb.query(any<String>()) } answers {
                    android.database.MatrixCursor(arrayOf("1")).apply { addRow(arrayOf(1)) }
                }
            }
            WireguardManager.PendingMarkerState.ABSENT -> {
                every { sqlDb.query(any<String>(), any<Array<Any?>>()) } answers {
                    android.database.MatrixCursor(arrayOf("1"))
                }
                every { sqlDb.query(any<String>()) } answers {
                    android.database.MatrixCursor(arrayOf("1"))
                }
            }
            WireguardManager.PendingMarkerState.ERROR -> {
                every { sqlDb.query(any<String>(), any<Array<Any?>>()) } throws
                    android.database.sqlite.SQLiteException("simulated unreadable db")
                every { sqlDb.query(any<String>()) } throws
                    android.database.sqlite.SQLiteException("simulated unreadable db")
            }
        }
        every { sqlDb.version } returns appVersion
        val appDbStub = mockk<AppDatabase>(relaxed = true)
        every { appDbStub.openHelper.writableDatabase } returns sqlDb
        every { appDbStub.openHelper.readableDatabase } returns sqlDb
        coEvery { appDbStub.wgConfigFilesDAO().getWgConfigs() } returns localConfigs
        coEvery { appDbStub.wgHopMapDao().getAll() } returns emptyList()
        coEvery { appDbStub.wgApplicationMappingDao().getWgAppMapping() } returns emptyList()
        return appDbStub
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
    fun `performRestore MERGE_INACTIVE retry after commit marker skips rebuilding merge`() = runBlocking {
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
            preservedConfs = mapOf("wg10.conf" to confKeyA_PeerB)
        )
        File(preserveDir, BackupHelper.WG_RESTORE_COMMITTED_MARKER).writeText("10,11")

        assertTrue(WireguardManager.performRestore())

        assertEquals(setOf(10, 11), inMemoryWgConfigs.map { it.id }.toSet())
        assertTrue(File(wgDir, "wg10.conf").exists())
        assertTrue(File(wgDir, "wg11.conf").exists())
        assertFalse(File(wgDir, "wg99.conf").exists())
        assertFalse(preserveDir.exists())
        assertFalse(tempWgDir.exists())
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
    }

    @Test
    fun `performRestore retains preserveDir and skips legacy fallback when manifest read throws IOException`() = runBlocking {
        val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        val liveWg10 = File(wgDir, "wg10.conf").apply { writeText("LOCAL_LIVE_WG10") }
        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "10.conf").writeText(confKeyD_PeerE)
        inMemoryWgConfigs.add(makeWgConfig(id = 10, name = "Backup10", isActive = false))

        val preserveDir = BackupHelper.getWgPreserveDir(context).apply { mkdirs() }
        // Make manifest path a directory so manifestFile.readText() throws IOException cross-platform.
        File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE).mkdirs()
        val preservedWg10 = File(preserveDir, "wg10.conf").apply { writeText(confKeyA_PeerB) }

        assertFalse(WireguardManager.performRestore())
        assertTrue("preserveDir must remain when manifest cannot be read", preserveDir.exists())
        assertTrue("preserved config must remain when manifest cannot be read", preservedWg10.exists())
        assertEquals("Live wg10.conf must not be overwritten by legacy fallback", "LOCAL_LIVE_WG10", liveWg10.readText())
    }

    @Test
    fun `performRestore MERGE_INACTIVE resumes cleanup from atomic DB commit marker when file marker is absent`() = runBlocking {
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
            policy = WgRestorePolicy.MERGE_INACTIVE,
            wgExcludedBackup = false,
            localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
            localProxyType = AppConfig.ProxyType.WIREGUARD.name,
            configs = listOf(
                PreservedWgConfig(10, "Local10", "", "", true, false, false, false, false, true, false, "", 1L, "wg10.conf")
            ),
            hops = emptyList()
        )
        writeManifest(manifest, preservedConfs = mapOf("wg10.conf" to confKeyA_PeerB))

        // Simulate crash after Room transaction commit but before filesystem marker write.
        val manifestText = File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE).readText(Charsets.UTF_8)
        val manifestKey = java.security.MessageDigest.getInstance("SHA-256")
            .digest(manifestText.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val sqlDb = appDatabase.openHelper.writableDatabase
        sqlDb.execSQL(
            "CREATE TABLE IF NOT EXISTS _wg_restore_commit_marker (" +
                "id INTEGER PRIMARY KEY, manifest_key TEXT NOT NULL, committed_ids TEXT NOT NULL)"
        )
        sqlDb.execSQL(
            "INSERT OR REPLACE INTO _wg_restore_commit_marker (id, manifest_key, committed_ids) VALUES (1, ?, ?)",
            arrayOf(manifestKey, "10,11")
        )
        assertFalse(File(preserveDir, BackupHelper.WG_RESTORE_COMMITTED_MARKER).exists())

        assertTrue(WireguardManager.performRestore())

        assertEquals(setOf(10, 11), inMemoryWgConfigs.map { it.id }.toSet())
        assertTrue(File(wgDir, "wg10.conf").exists())
        assertTrue(File(wgDir, "wg11.conf").exists())
        assertFalse(File(wgDir, "wg99.conf").exists())
        assertFalse(preserveDir.exists())
        assertFalse(tempWgDir.exists())
        val markerTableExists = sqlDb.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '_wg_restore_commit_marker'"
        ).use { it.moveToFirst() }
        assertFalse("DB commit marker table must be dropped after cleanup", markerTableExists)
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
            ),
            stampPendingInDb = appDatabase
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

    private fun stubWgConfigParse() {
        val parsed = mockk<com.celzero.bravedns.wireguard.Config>(relaxed = true)
        val iface = mockk<com.celzero.bravedns.wireguard.WgInterface>(relaxed = true)
        every { parsed.getInterface() } returns iface
        every { parsed.getPeers() } returns emptyList()
        mockkObject(com.celzero.bravedns.wireguard.Config.Companion)
        every {
            com.celzero.bravedns.wireguard.Config.parse(any<java.io.InputStream>())
        } returns parsed
    }

    @Test
    fun `load auto-cleans orphan wg_restore_manifest without db pending marker and loads conf normally`() = runBlocking {
        WireguardManager.awaitInit()
        clearMocks(wgConfigRepo, answers = false, recordedCalls = true)
        stubWgConfigParse()

        val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        val confFile = File(wgDir, "wg43.conf").apply { writeText(confKeyA_PeerB) }
        inMemoryWgConfigs.add(
            makeWgConfig(id = 43, name = "Orphan43", isActive = true, configPath = confFile.absolutePath)
        )
        coEvery { wgConfigRepo.getLastAddedConfigId() } returns 43
        every { persistentState.wireguardPlainFileMigrationDone } returns true

        val preserveDir = BackupHelper.getWgPreserveDir(context)
        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.KEEP_CURRENT,
                wgExcludedBackup = false,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = emptyList(),
                hops = emptyList()
            )
            // Intentionally NO _wg_restore_pending marker in appDatabase (pre-swap / post-rollback orphan)
        )
        assertFalse(hasPendingMarker(appDatabase))

        val loaded = WireguardManager.load(forceRefresh = true)
        assertTrue("Orphan manifest must not block loading .conf files", loaded >= 1)
        assertNotNull(WireguardManager.getConfigById(43))
        assertFalse("Orphan preserveDir must be auto-cleaned by load()", preserveDir.exists())
    }

    @Test
    fun `RestoreAgent refuses new restore when db pending marker is present and auto-cleans orphan when absent`() = runBlocking {
        val preserveDir = BackupHelper.getWgPreserveDir(context).apply { mkdirs() }
        val manifestFile = File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE).apply {
            writeText("PENDING_MANIFEST_CONTENT")
        }
        val preservedWg1 = File(preserveDir, "wg1.conf").apply { writeText(confKeyA_PeerB) }
        stampPendingMarker(appDatabase)

        val curAppVer = appDatabase.openHelper.writableDatabase.version
        val curLogVer = logDatabase.openHelper.writableDatabase.version
        val rbk = prepareBackupRbkForRestoreTest(
            fileName = "wg_second_restore.rbk",
            wgExcluded = false,
            includeConf = true,
            appDbVersion = curAppVer
        )

        val pendingStubDb = makePendingMarkerStubDb(curAppVer, WireguardManager.PendingMarkerState.PRESENT)
        val logDbStub = mockk<LogDatabase>(relaxed = true)
        every { logDbStub.openHelper.writableDatabase.version } returns curLogVer
        stopKoin()
        startKoin {
            modules(
                module {
                    single { wgAppContext }
                    single { pendingStubDb }
                    single { logDbStub }
                    single { appConfig }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                }
            )
        }

        val agent = buildRestoreAgent()
        assertFalse(agent.doRestore(null, rbk.absolutePath, WgRestorePolicy.REPLACE))
        assertTrue("Pending manifest must survive rejected restore", manifestFile.exists())
        assertEquals("PENDING_MANIFEST_CONTENT", manifestFile.readText())
        assertTrue("Preserved config must survive rejected restore", preservedWg1.exists())

        // Now simulate an orphan manifest (DB marker ABSENT) -> retry auto-cleans orphan and proceeds.
        val orphanStubDb = makePendingMarkerStubDb(curAppVer, WireguardManager.PendingMarkerState.ABSENT)
        stopKoin()
        startKoin {
            modules(
                module {
                    single { wgAppContext }
                    single { orphanStubDb }
                    single { logDbStub }
                    single { appConfig }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                }
            )
        }

        val retryAgent = buildRestoreAgent()
        assertTrue("Retry must clean orphan manifest and succeed", retryAgent.doRestore(null, rbk.absolutePath, WgRestorePolicy.REPLACE))
        assertFalse("Orphan preserved wg1.conf must be replaced by fresh snapshot", preservedWg1.exists())
    }

    // ------------------------------------------------------------------------
    // 5. Atomic DB pending marker, rollback retention, cancellation & recovery tests
    // ------------------------------------------------------------------------

    @Test
    fun `snapshotLocalWireGuardState writes active manifest atomically without staging file`() = runBlocking {
        val liveWgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        File(liveWgDir, "wg1.conf").writeText(confKeyA_PeerB)
        val localCfg = makeWgConfig(id = 1, name = "LocalTunnel", isActive = true)

        val appDbStub = mockk<AppDatabase>(relaxed = true)
        coEvery { appDbStub.wgConfigFilesDAO().getWgConfigs() } returns listOf(localCfg)
        coEvery { appDbStub.wgHopMapDao().getAll() } returns emptyList()
        coEvery { appDbStub.wgApplicationMappingDao().getWgAppMapping() } returns emptyList()
        stopKoin()
        startKoin {
            modules(
                module {
                    single { wgAppContext }
                    single { appDbStub }
                    single { logDatabase }
                    single { appConfig }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                }
            )
        }

        val agent = buildRestoreAgent()
        assertTrue(agent.snapshotLocalWireGuardState(WgRestorePolicy.KEEP_CURRENT, false))

        val preserveDir = BackupHelper.getWgPreserveDir(context)
        val activeManifest = File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE)
        val tmpManifest = File(preserveDir, "${BackupHelper.WG_RESTORE_MANIFEST_FILE}.tmp")
        val legacyStaging = File(preserveDir, "${BackupHelper.WG_RESTORE_MANIFEST_FILE}.staging")

        assertTrue("Manifest must exist directly after snapshot", activeManifest.exists())
        assertFalse("Temp manifest file must be renamed away", tmpManifest.exists())
        assertFalse("Staging manifest file must no longer be created", legacyStaging.exists())
        val parsed = BackupHelper.parseWgRestoreManifest(activeManifest.readText(Charsets.UTF_8))
        assertNotNull(parsed)
        assertEquals(WgRestorePolicy.KEEP_CURRENT, parsed!!.policy)
        assertTrue(File(preserveDir, "wg1.conf").exists())
    }

    @Test
    fun `restoreDbRollbacks deletes only succeeded rollback files and returns false on failure`() {
        val dbDir = tempFolder.newFolder("rb_test")
        val liveOk = File(dbDir, "ok.db").apply { writeText("NEW_OK") }
        val rbOk = File(dbDir, "ok.db.restore_rollback").apply { writeText("OLD_OK") }
        val liveFail = File(dbDir, "fail.db").apply { writeText("NEW_FAIL") }
        val rbFail = File(dbDir, "fail.db.restore_rollback").apply { writeText("OLD_FAIL") }

        mockkObject(Utilities)
        every { Utilities.copy(any(), any()) } answers { callOriginal() }
        every { Utilities.copy(rbFail.path, liveFail.path) } returns false

        val agent = buildRestoreAgent()
        val ok = agent.restoreDbRollbacks(
            listOf(
                RestoreAgent.DbRollbackEntry("ok.db", liveOk, rbOk, existedBefore = true),
                RestoreAgent.DbRollbackEntry("fail.db", liveFail, rbFail, existedBefore = true)
            )
        )

        assertFalse("Partial rollback failure must return false", ok)
        assertEquals("OLD_OK", liveOk.readText())
        assertFalse("Succeeded rollback file must be deleted", rbOk.exists())
        assertEquals("NEW_FAIL", liveFail.readText())
        assertTrue("Failed rollback file must be retained", rbFail.exists())
    }

    @Test
    fun `RestoreAgent failed DB swap with failed rollback retains snapshot and blocks retry when marker error`() = runBlocking {
        val liveWgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        File(liveWgDir, "wg1.conf").writeText(confKeyA_PeerB)
        val localCfg = makeWgConfig(id = 1, name = "LocalTunnel", isActive = true)

        val curAppVer = appDatabase.openHelper.writableDatabase.version
        val curLogVer = logDatabase.openHelper.writableDatabase.version
        val rbk = prepareBackupRbkForRestoreTest(
            fileName = "wg_swap_rb_fail.rbk",
            wgExcluded = false,
            includeConf = true,
            appDbVersion = curAppVer
        )

        val appDbStub = makePendingMarkerStubDb(
            curAppVer,
            WireguardManager.PendingMarkerState.ERROR,
            listOf(localCfg)
        )
        val logDbStub = mockk<LogDatabase>(relaxed = true)
        every { logDbStub.openHelper.writableDatabase.version } returns curLogVer
        stopKoin()
        startKoin {
            modules(
                module {
                    single { wgAppContext }
                    single { appDbStub }
                    single { logDbStub }
                    single { appConfig }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                }
            )
        }

        val liveAppDb = context.getDatabasePath(AppDatabase.DATABASE_NAME)
        val rbAppDb = File(liveAppDb.path + ".restore_rollback")

        mockkObject(Utilities)
        every { Utilities.copy(any(), any()) } answers { callOriginal() }
        every { Utilities.copy(any(), match { it.endsWith(".restore_staged") }) } returns false
        every { Utilities.copy(eq(rbAppDb.path), eq(liveAppDb.path)) } returns false

        val agent = buildRestoreAgent()
        assertFalse(agent.doRestore(null, rbk.absolutePath, WgRestorePolicy.KEEP_CURRENT))
        assertEquals(BackupHelper.ERR_DB_SWAP_FAILED, agent.lastErrorReason)

        val preserveDir = BackupHelper.getWgPreserveDir(context)
        val activeManifest = File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE)
        val preservedWg1 = File(preserveDir, "wg1.conf")
        assertTrue("Preserve dir must be retained when rollback fails", preserveDir.exists())
        assertTrue("Preserved wg1.conf must be retained when rollback fails", preservedWg1.exists())
        assertTrue("Active manifest must exist when rollback fails", activeManifest.exists())
        assertTrue("Failed DB rollback file must be retained", rbAppDb.exists())

        val retryAgent = buildRestoreAgent()
        assertFalse("Retry must abort fail-safe when DB marker state is ERROR", retryAgent.doRestore(null, rbk.absolutePath, WgRestorePolicy.REPLACE))
        assertFalse("snapshotLocalWireGuardState must refuse to overwrite retained snapshot on ERROR", retryAgent.snapshotLocalWireGuardState(WgRestorePolicy.REPLACE, false))
        assertTrue("Preserved wg1.conf must survive rejected retry", preservedWg1.exists())
        assertTrue("Active manifest must survive rejected retry", activeManifest.exists())
    }

    @Test
    fun `RestoreAgent failed DB swap with successful rollback cleans preserveDir without leaving manifest`() = runBlocking {
        val liveWgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        File(liveWgDir, "wg1.conf").writeText(confKeyA_PeerB)
        val localCfg = makeWgConfig(id = 1, name = "LocalTunnel", isActive = true)

        val curAppVer = appDatabase.openHelper.writableDatabase.version
        val curLogVer = logDatabase.openHelper.writableDatabase.version
        val rbk = prepareBackupRbkForRestoreTest(
            fileName = "wg_swap_rb_ok.rbk",
            wgExcluded = false,
            includeConf = true,
            appDbVersion = curAppVer
        )

        val appDbStub = makePendingMarkerStubDb(
            curAppVer,
            WireguardManager.PendingMarkerState.ABSENT,
            listOf(localCfg)
        )
        val logDbStub = mockk<LogDatabase>(relaxed = true)
        every { logDbStub.openHelper.writableDatabase.version } returns curLogVer
        stopKoin()
        startKoin {
            modules(
                module {
                    single { wgAppContext }
                    single { appDbStub }
                    single { logDbStub }
                    single { appConfig }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                }
            )
        }

        val liveAppDb = context.getDatabasePath(AppDatabase.DATABASE_NAME)
        val rbAppDb = File(liveAppDb.path + ".restore_rollback")

        mockkObject(Utilities)
        every { Utilities.copy(any(), any()) } answers { callOriginal() }
        every { Utilities.copy(any(), match { it.endsWith(".restore_staged") }) } returns false

        val agent = buildRestoreAgent()
        assertFalse(agent.doRestore(null, rbk.absolutePath, WgRestorePolicy.KEEP_CURRENT))
        assertEquals(BackupHelper.ERR_DB_SWAP_FAILED, agent.lastErrorReason)
        assertFalse("Preserve dir must be cleaned when rollback succeeds", BackupHelper.getWgPreserveDir(context).exists())
        assertFalse("Rollback file must be cleaned when rollback succeeds", rbAppDb.exists())
    }

    @Test
    fun `RestoreAgent failed prefs commit stamps pending marker on swap retains on failed rollback and clears on succeeded rollback`() = runBlocking {
        val liveWgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        File(liveWgDir, "wg1.conf").writeText(confKeyA_PeerB)
        val localCfg = makeWgConfig(id = 1, name = "LocalTunnel", isActive = true)

        val curAppVer = appDatabase.openHelper.writableDatabase.version
        val curLogVer = logDatabase.openHelper.writableDatabase.version
        val rbk = prepareBackupRbkForRestoreTest(
            fileName = "wg_prefs_rb.rbk",
            wgExcluded = false,
            includeConf = true,
            appDbVersion = curAppVer
        )

        val appDbStub = makePendingMarkerStubDb(
            curAppVer,
            WireguardManager.PendingMarkerState.ABSENT,
            listOf(localCfg)
        )
        val logDbStub = mockk<LogDatabase>(relaxed = true)
        every { logDbStub.openHelper.writableDatabase.version } returns curLogVer
        stopKoin()
        startKoin {
            modules(
                module {
                    single { wgAppContext }
                    single { appDbStub }
                    single { logDbStub }
                    single { appConfig }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                }
            )
        }

        val liveAppDb = context.getDatabasePath(AppDatabase.DATABASE_NAME)
        val rbAppDb = File(liveAppDb.path + ".restore_rollback")

        // Case 1: prefs fail + rollback fails -> live DB has _wg_restore_pending, snapshot & manifest retained, ERR_PREFS_FAILED
        mockkObject(Utilities)
        every { Utilities.copy(any(), any()) } answers { callOriginal() }
        every { Utilities.copy(eq(rbAppDb.path), eq(liveAppDb.path)) } returns false

        val failingAgent = spyk(buildRestoreAgent())
        every { failingAgent.applySharedPreferences(any()) } returns false

        assertFalse(failingAgent.doRestore(null, rbk.absolutePath, WgRestorePolicy.KEEP_CURRENT))
        assertEquals(BackupHelper.ERR_PREFS_FAILED, failingAgent.lastErrorReason)
        val preserveDir = BackupHelper.getWgPreserveDir(context)
        assertTrue("Preserve dir must be retained after prefs+rollback failure", preserveDir.exists())
        assertTrue("Manifest must remain after prefs+rollback failure", File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE).exists())
        assertTrue("Rollback file must remain after prefs+rollback failure", rbAppDb.exists())
        assertTrue(
            "Swapped live AppDatabase must carry _wg_restore_pending marker when rollback fails",
            hasPendingMarkerInFile(liveAppDb)
        )

        // Clean up retained state before Case 2
        preserveDir.deleteRecursively()
        rbAppDb.delete()
        // Remove marker from liveAppDb so Case 2 starts from an unmarked original local DB
        SQLiteDatabase.openDatabase(liveAppDb.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL(WireguardManager.SQL_DROP_WG_RESTORE_PENDING)
        }

        // Case 2: prefs fail + rollback succeeds -> live DB restored without marker, preserve dir cleaned, ERR_PREFS_FAILED
        every { Utilities.copy(eq(rbAppDb.path), eq(liveAppDb.path)) } answers { callOriginal() }
        val cleanRollbackAgent = spyk(buildRestoreAgent())
        every { cleanRollbackAgent.applySharedPreferences(any()) } returns false

        assertFalse(cleanRollbackAgent.doRestore(null, rbk.absolutePath, WgRestorePolicy.KEEP_CURRENT))
        assertEquals(BackupHelper.ERR_PREFS_FAILED, cleanRollbackAgent.lastErrorReason)
        assertFalse("Preserve dir must be deleted after prefs failure with successful rollback", preserveDir.exists())
        assertFalse("Rollback file must be deleted after successful rollback", rbAppDb.exists())
        assertFalse(
            "Rolled-back live AppDatabase must NOT carry _wg_restore_pending marker",
            hasPendingMarkerInFile(liveAppDb)
        )
    }

    @Test
    fun `RestoreAgent cancellation before DB swap cleans preserveDir and rethrows from startRestore`() = runBlocking {
        val liveWgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        File(liveWgDir, "wg1.conf").writeText(confKeyA_PeerB)
        val localCfg = makeWgConfig(id = 1, name = "LocalTunnel", isActive = true)

        val curAppVer = appDatabase.openHelper.writableDatabase.version
        val curLogVer = logDatabase.openHelper.writableDatabase.version
        val rbk = prepareBackupRbkForRestoreTest(
            fileName = "wg_cancel_pre_swap.rbk",
            wgExcluded = false,
            includeConf = true,
            appDbVersion = curAppVer
        )

        val appDbStub = makePendingMarkerStubDb(
            curAppVer,
            WireguardManager.PendingMarkerState.ABSENT,
            listOf(localCfg)
        )
        val logDbStub = mockk<LogDatabase>(relaxed = true)
        every { logDbStub.openHelper.writableDatabase.version } returns curLogVer
        stopKoin()
        startKoin {
            modules(
                module {
                    single { wgAppContext }
                    single { appDbStub }
                    single { logDbStub }
                    single { appConfig }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                }
            )
        }

        coEvery {
            BackupHelper.runRestoreDbCriticalSection<Boolean>(any())
        } throws CancellationException("simulated cancel before DB swap")

        val agent = buildRestoreAgent(restorePath = rbk.absolutePath, policy = WgRestorePolicy.KEEP_CURRENT)
        var cancelled = false
        try {
            agent.doWork()
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue("CancellationException must propagate from startRestore/doWork", cancelled)
        assertFalse(
            "Pre-swap preserve dir must be cleaned on cancellation",
            BackupHelper.getWgPreserveDir(context).exists()
        )
    }

    @Test
    fun `HomeScreenActivity keeps isPostRestorePendingOrRestart pure and reconcilePendingRestoreIfNeeded handles orphan vs pending`() = runBlocking {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putBoolean(BackupHelper.PREF_PENDING_POST_RESTORE, false)
            .commit()

        val activity = org.objenesis.ObjenesisStd().newInstance(com.celzero.bravedns.ui.HomeScreenActivity::class.java)
        val baseField = android.content.ContextWrapper::class.java.getDeclaredField("mBase").apply {
            isAccessible = true
        }
        baseField.set(activity, context)

        val method = com.celzero.bravedns.ui.HomeScreenActivity::class.java.getDeclaredMethod(
            "isPostRestorePendingOrRestart",
            android.content.Intent::class.java
        ).apply {
            isAccessible = true
        }

        val emptyIntent = android.content.Intent()
        assertFalse(method.invoke(activity, emptyIntent) as Boolean)
        assertFalse(WireguardManager.hasPendingWgRestoreManifest(context))

        // Simulate successful DB rollback where preserveDir deletion failed: manifest exists, DB marker ABSENT
        val localWg = makeWgConfig(id = 7, name = "OriginalLocal7", isActive = true)
        inMemoryWgConfigs.add(localWg)
        val preserveDir = BackupHelper.getWgPreserveDir(context)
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
        assertFalse(
            "Manifest alone must NOT trigger ACTION_REFRESH_RESTORE via isPostRestorePendingOrRestart",
            method.invoke(activity, emptyIntent) as Boolean
        )
        assertTrue(WireguardManager.hasPendingWgRestoreManifest(context))
        assertFalse(
            "Orphan manifest without DB marker must NOT replay performRestore()",
            WireguardManager.reconcilePendingRestoreIfNeeded()
        )
        assertFalse("Orphan preserveDir must be cleaned", preserveDir.exists())
        assertEquals(setOf(7), inMemoryWgConfigs.map { it.id }.toSet())

        // Now simulate post-swap crash where both manifest AND _wg_restore_pending marker exist
        WireguardManager.awaitInit()
        stubWgConfigParse()
        every { persistentState.wireguardPlainFileMigrationDone } returns true
        inMemoryWgConfigs.clear()
        inMemoryWgConfigs.add(makeWgConfig(id = 99, name = "Backup99", isActive = false))
        writeManifest(
            WgRestoreManifest(
                policy = WgRestorePolicy.KEEP_CURRENT,
                wgExcludedBackup = true,
                localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
                localProxyType = AppConfig.ProxyType.WIREGUARD.name,
                configs = listOf(
                    PreservedWgConfig(1, "LocalRecovered", "", "", true, false, false, false, false, true, false, "", 1L, "wg1.conf")
                ),
                hops = emptyList()
            ),
            preservedConfs = mapOf("wg1.conf" to confKeyA_PeerB),
            stampPendingInDb = appDatabase
        )
        assertTrue(hasPendingMarker(appDatabase))
        assertTrue(
            "Active manifest + DB pending marker must run WG-only recovery",
            WireguardManager.reconcilePendingRestoreIfNeeded()
        )
        assertFalse("Pending marker must be dropped upon completion", hasPendingMarker(appDatabase))
        assertFalse("preserveDir must be cleaned upon completion", preserveDir.exists())
        assertEquals(setOf(1), inMemoryWgConfigs.map { it.id }.toSet())
    }

    @Test
    fun `performRestore REPLACE drops wg_restore_pending marker upon completion`() = runBlocking {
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
            ),
            stampPendingInDb = appDatabase
        )
        assertTrue(hasPendingMarker(appDatabase))
        assertTrue(WireguardManager.performRestore())
        assertFalse("REPLACE completion must drop _wg_restore_pending marker", hasPendingMarker(appDatabase))
        assertFalse(BackupHelper.getWgPreserveDir(context).exists())
    }

    @Test
    fun `stampWgRestorePendingMarker succeeds on PERSIST journal mode DB with non-empty journal sidecar`() {
        val dbFile = tempFolder.newFile("persist_mode.db")
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.rawQuery("PRAGMA journal_mode=PERSIST", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("persist", cursor.getString(0).lowercase())
            }
            db.execSQL("CREATE TABLE IF NOT EXISTS dummy (id INTEGER PRIMARY KEY, val TEXT)")
            db.execSQL("INSERT INTO dummy (id, val) VALUES (1, 'seed')")
        }
        val journalFile = File(dbFile.path + "-journal")
        if (!journalFile.exists() || journalFile.length() == 0L) {
            journalFile.writeBytes(ByteArray(512))
        }
        assertTrue("Precondition: non-empty -journal sidecar present", journalFile.exists() && journalFile.length() > 0L)

        val agent = buildRestoreAgent()
        assertTrue(agent.stampWgRestorePendingMarker(dbFile))
        assertTrue("Pending marker must be stamped in DB", hasPendingMarkerInFile(dbFile))
        assertFalse("Sidecar -journal must be deleted after clean commit/close", journalFile.exists())
        assertFalse("Sidecar -wal must not remain", File(dbFile.path + "-wal").exists())
        assertFalse("Sidecar -shm must not remain", File(dbFile.path + "-shm").exists())
    }

    @Test
    fun `startRestore restarts VPN when cancelled before closing live DBs and still rethrows CancellationException`() = runBlocking {
        val liveWgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        File(liveWgDir, "wg1.conf").writeText(confKeyA_PeerB)
        val localCfg = makeWgConfig(id = 1, name = "LocalTunnel", isActive = true)

        val curAppVer = appDatabase.openHelper.writableDatabase.version
        val curLogVer = logDatabase.openHelper.writableDatabase.version
        val rbk = prepareBackupRbkForRestoreTest(
            fileName = "wg_cancel_vpn_restart.rbk",
            wgExcluded = false,
            includeConf = true,
            appDbVersion = curAppVer
        )

        val appDbStub = makePendingMarkerStubDb(
            curAppVer,
            WireguardManager.PendingMarkerState.ABSENT,
            listOf(localCfg)
        )
        val logDbStub = mockk<LogDatabase>(relaxed = true)
        every { logDbStub.openHelper.writableDatabase.version } returns curLogVer
        stopKoin()
        startKoin {
            modules(
                module {
                    single { wgAppContext }
                    single { appDbStub }
                    single { logDbStub }
                    single { appConfig }
                    single { persistentState }
                    single { wgConfigRepo }
                    single { wgHopRepo }
                }
            )
        }

        BackupHelper.isRestoreRestartPending = false
        coEvery { VpnController.hasTunnel() } returns true
        every { BackupHelper.startVpn(any()) } just Runs
        coEvery {
            BackupHelper.runRestoreDbCriticalSection<Boolean>(any())
        } throws CancellationException("simulated cancel before closing live DBs")

        val agent = buildRestoreAgent(restorePath = rbk.absolutePath, policy = WgRestorePolicy.KEEP_CURRENT)
        var cancelled = false
        try {
            agent.doWork()
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue("CancellationException must propagate from startRestore/doWork", cancelled)
        verify(exactly = 1) { BackupHelper.startVpn(any()) }
        assertFalse("isRestoreRestartPending must remain false when cancelled pre-close", BackupHelper.isRestoreRestartPending)
    }

    @Test
    fun `post-commit crash keeps pending marker until finishRestoreCleanup drops both markers`() = runBlocking {
        WireguardManager.awaitInit()
        stubWgConfigParse()
        every { persistentState.wireguardPlainFileMigrationDone } returns true

        val preserveDir = BackupHelper.getWgPreserveDir(context).apply { mkdirs() }
        val wgDir = File(context.filesDir, BackupHelper.BACKUP_WG_DIR).apply { mkdirs() }
        val tempWgDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
        File(tempWgDir, "30.conf").writeText(confKeyD_PeerE)
        File(wgDir, "wg99.conf").writeText("stale")
        inMemoryWgConfigs.add(makeWgConfig(id = 30, name = "Backup30", isActive = false))

        val manifest = WgRestoreManifest(
            policy = WgRestorePolicy.MERGE_INACTIVE,
            wgExcludedBackup = false,
            localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
            localProxyType = AppConfig.ProxyType.WIREGUARD.name,
            configs = listOf(
                PreservedWgConfig(10, "Local10", "", "", true, false, false, false, false, true, false, "", 1L, "wg10.conf")
            ),
            hops = emptyList()
        )
        writeManifest(manifest, preservedConfs = mapOf("wg10.conf" to confKeyA_PeerB), stampPendingInDb = appDatabase)

        // Force failure right after DB commit (before finishRestoreCleanup) via ProxyManager.removeProxyId().
        coEvery { ProxyManager.removeProxyId(any()) } throws RuntimeException("simulated crash after DB commit")
        assertFalse(WireguardManager.performRestore())

        val sqlDb = appDatabase.openHelper.writableDatabase
        val commitMarkerAfterCrash = sqlDb.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '_wg_restore_commit_marker'"
        ).use { it.moveToFirst() }
        assertTrue("Pending marker must stay PRESENT after post-commit failure before cleanup", hasPendingMarker(appDatabase))
        assertTrue("Commit marker must be present after DB commit", commitMarkerAfterCrash)
        assertTrue("preserveDir must remain for resume cleanup", preserveDir.exists())

        // On next launch, reconcilePendingRestoreIfNeeded() sees PRESENT, resumes cleanup, and drops both markers.
        coEvery { ProxyManager.removeProxyId(any()) } just Runs
        assertTrue(WireguardManager.reconcilePendingRestoreIfNeeded())

        val commitMarkerAfterCleanup = sqlDb.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '_wg_restore_commit_marker'"
        ).use { it.moveToFirst() }
        assertFalse("Pending marker must be dropped in finishRestoreCleanup", hasPendingMarker(appDatabase))
        assertFalse("Commit marker must be dropped in finishRestoreCleanup", commitMarkerAfterCleanup)
        assertFalse("preserveDir must be removed after cleanup", preserveDir.exists())
        assertFalse("tempWgDir must be removed after cleanup", tempWgDir.exists())
        assertFalse("stale wg99.conf must be cleaned", File(wgDir, "wg99.conf").exists())
        assertEquals(setOf(10, 11), inMemoryWgConfigs.map { it.id }.toSet())
    }

    @Test
    fun `load and reconcilePendingRestoreIfNeeded preserve manifest while restore lock or DB swap is active`() = runBlocking {
        every { persistentState.wireguardPlainFileMigrationDone } returns true

        val preserveDir = BackupHelper.getWgPreserveDir(context).apply { mkdirs() }
        val manifest = WgRestoreManifest(
            policy = WgRestorePolicy.KEEP_CURRENT,
            wgExcludedBackup = false,
            localProxyProvider = AppConfig.ProxyProvider.WIREGUARD.name,
            localProxyType = AppConfig.ProxyType.WIREGUARD.name,
            configs = emptyList(),
            hops = emptyList()
        )
        // No _wg_restore_pending row in live DB (simulates pre-swap staging window).
        writeManifest(manifest, preservedConfs = mapOf("wg10.conf" to confKeyA_PeerB), stampPendingInDb = null)
        assertFalse(hasPendingMarker(appDatabase))

        try {
            // While withRestoreLock is held, concurrent load() and reconcilePendingRestoreIfNeeded()
            // must wait rather than deleting the in-flight manifest as an orphan.
            val lockAcquired = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val restoreJob = launch(Dispatchers.IO) {
                WireguardManager.withRestoreLock {
                    lockAcquired.complete(Unit)
                    releaseLock.await()
                    // Stamp the pending DB marker before releasing restoreMutex (simulating swapDatabaseFile).
                    val sqlDb = appDatabase.openHelper.writableDatabase
                    sqlDb.execSQL(WireguardManager.SQL_CREATE_WG_RESTORE_PENDING)
                    sqlDb.execSQL(WireguardManager.SQL_INSERT_WG_RESTORE_PENDING)
                }
            }
            lockAcquired.await()
            val loadJob = launch(Dispatchers.IO) {
                WireguardManager.load(forceRefresh = true)
            }
            delay(50)
            assertTrue("preserveDir must not be deleted while restoreMutex is held", preserveDir.exists())
            releaseLock.complete(Unit)
            restoreJob.join()
            loadJob.join()
            assertTrue("preserveDir must remain intact after DB pending marker is stamped", preserveDir.exists())

            // Also verify explicit DB swap flag defers load() and reconcilePendingRestoreIfNeeded().
            WireguardManager.clearWgRestorePendingMarker(appDatabase)
            assertFalse(hasPendingMarker(appDatabase))
            BackupHelper.isRestoreDbSwapInProgress = true
            WireguardManager.load(forceRefresh = true)
            assertTrue("preserveDir must not be deleted by load() during DB swap", preserveDir.exists())
            assertFalse(WireguardManager.reconcilePendingRestoreIfNeeded())
            assertTrue("preserveDir must not be deleted by reconcile() during DB swap", preserveDir.exists())
        } finally {
            BackupHelper.isRestoreDbSwapInProgress = false
        }
    }

    @Test
    fun `clearOrRejectExistingManifest drops stale pending marker when manifest absent and fails closed if clear fails`() {
        val preserveDir = BackupHelper.getWgPreserveDir(context).apply { mkdirs() }
        val manifestFile = File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE)
        manifestFile.delete()
        assertFalse(manifestFile.exists())

        // Simulate a prior restore killed mid-finishRestoreCleanup() leaving _wg_restore_pending behind.
        val sqlDb = appDatabase.openHelper.writableDatabase
        sqlDb.execSQL(WireguardManager.SQL_CREATE_WG_RESTORE_PENDING)
        sqlDb.execSQL(WireguardManager.SQL_INSERT_WG_RESTORE_PENDING)
        assertTrue(hasPendingMarker(appDatabase))

        val agent = RestoreAgent(context, mockk(relaxed = true))
        assertTrue(
            "clearOrRejectExistingManifest must succeed and drop stale pending marker",
            agent.clearOrRejectExistingManifest(preserveDir)
        )
        assertFalse(
            "stale _wg_restore_pending marker must be dropped before new snapshot",
            hasPendingMarker(appDatabase)
        )

        // When AppDatabase cannot be resolved (clearing fails), fail closed before snapshotting.
        stopKoin()
        assertFalse(
            "clearOrRejectExistingManifest must fail closed when stale pending marker cannot be cleared",
            agent.clearOrRejectExistingManifest(preserveDir)
        )
    }
}
