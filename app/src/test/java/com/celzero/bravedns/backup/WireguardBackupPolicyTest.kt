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
import com.celzero.bravedns.database.WgConfigFiles
import com.celzero.bravedns.database.WgConfigFilesRepository
import com.celzero.bravedns.database.WgHopMap
import com.celzero.bravedns.database.WgHopMapRepository
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.VpnController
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
        return TestWorkerBuilder<BackupAgent>(
            context = context,
            executor = Executors.newSingleThreadExecutor(),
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
        assertEquals(ListenableWorker.Result.success(), agent.doWork())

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
        assertEquals(ListenableWorker.Result.success(), agent.doWork())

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
                    single { context }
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
                    single { context }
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
                    single { context }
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

    private fun writeManifest(manifest: WgRestoreManifest, preservedConfs: Map<String, String> = emptyMap()) {
        val preserveDir = BackupHelper.getWgPreserveDir(context).apply { mkdirs() }
        File(preserveDir, BackupHelper.WG_RESTORE_MANIFEST_FILE)
            .writeText(BackupHelper.serializeWgRestoreManifest(manifest))
        preservedConfs.forEach { (fileName, content) ->
            File(preserveDir, fileName).writeText(content)
        }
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
}
