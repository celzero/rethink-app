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
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.celzero.bravedns.database.AppDatabase
import com.celzero.bravedns.database.AppInfo
import com.celzero.bravedns.database.LogDatabase
import com.celzero.bravedns.database.RpnProxy
import com.celzero.bravedns.database.SubscriptionStateHistory
import com.celzero.bravedns.database.SubscriptionStatus
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.util.Constants
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.ObjectOutputStream
import java.net.URL
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [ShadowBackend::class])
class BackupRestoreTest {

    private lateinit var context: Context
    private lateinit var appDatabase: AppDatabase
    private lateinit var logDatabase: LogDatabase
    private lateinit var persistentState: PersistentState
    private lateinit var appConfig: AppConfig
    private lateinit var testWorkDir: File

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        testWorkDir = File(context.cacheDir, "backup_restore_test").apply {
            deleteRecursively()
            mkdirs()
        }
        cleanupDatabases()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()

        appDatabase = buildTestAppDb()
        logDatabase = buildTestLogDb()
        persistentState = PersistentState(context)
        appConfig = mockk(relaxed = true)

        mockkObject(VpnController)
        every { VpnController.hasTunnel() } returns false
        coEvery { VpnController.stopAwait(any(), any(), any()) } returns Unit
        every { VpnController.start(any(), any()) } returns Unit

        mockkObject(WireguardManager)
        coEvery { WireguardManager.getAllMappings() } returns emptyList()
        every { WireguardManager.clearWgRestorePendingMarker(any()) } returns true

        setupKoin(appDatabase, logDatabase, persistentState, appConfig)
    }

    @After
    fun tearDown() {
        runCatching { appDatabase.close() }
        runCatching { logDatabase.close() }
        unmockkAll()
        stopKoin()
        cleanupDatabases()
        BackupHelper.getTempDir(context).deleteRecursively()
        testWorkDir.deleteRecursively()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    private fun setupKoin(
        appDb: AppDatabase,
        logDb: LogDatabase,
        state: PersistentState,
        cfg: AppConfig
    ) {
        stopKoin()
        startKoin {
            modules(
                module {
                    single { context }
                    single { appDb }
                    single { logDb }
                    single { state }
                    single { cfg }
                }
            )
        }
    }

    private fun buildTestAppDb(): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, AppDatabase.DATABASE_NAME)
            .allowMainThreadQueries()
            .build()

    private fun buildTestLogDb(): LogDatabase =
        Room.databaseBuilder(context, LogDatabase::class.java, LogDatabase.LOGS_DATABASE_NAME)
            .allowMainThreadQueries()
            .build()

    private fun cleanupDatabases() {
        val dbDir = context.getDatabasePath(AppDatabase.DATABASE_NAME).parentFile ?: return
        dbDir.listFiles()?.forEach { file ->
            file.deleteRecursively()
        }
    }

    // --- BackupHelper.unzip tests ---

    @Test
    fun `unzip extracts valid nested archive cleanly`() {
        val zipFile = File(testWorkDir, "valid.rbk")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("nested/"))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("rethink_backup.txt"))
            zos.write("1".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("nested/config.conf"))
            zos.write("[Interface]\nPrivateKey=abc".toByteArray())
            zos.closeEntry()
        }

        val outDir = File(testWorkDir, "unzip_ok")
        val ok = FileInputStream(zipFile).use { BackupHelper.unzip(it, outDir.absolutePath) }

        assertTrue(ok)
        assertEquals("1", File(outDir, "rethink_backup.txt").readText())
        assertEquals("[Interface]\nPrivateKey=abc", File(outDir, "nested/config.conf").readText())
    }

    @Test
    fun `unzip rejects zip-slip traversal and writes nothing outside destination`() {
        val zipFile = File(testWorkDir, "zipslip.rbk")
        val escapedTarget = File(testWorkDir, "evil.txt")
        escapedTarget.delete()

        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("../evil.txt"))
            zos.write("pwned".toByteArray())
            zos.closeEntry()
        }

        val outDir = File(testWorkDir, "unzip_target").apply { mkdirs() }
        val ok = FileInputStream(zipFile).use { BackupHelper.unzip(it, outDir.absolutePath) }

        assertFalse(ok)
        assertFalse(escapedTarget.exists())
    }

    @Test
    fun `unzip rejects empty or non-zip streams`() {
        val emptyOut = File(testWorkDir, "empty_out")
        assertFalse(BackupHelper.unzip(ByteArrayInputStream(ByteArray(0)), emptyOut.absolutePath))

        val garbageOut = File(testWorkDir, "garbage_out")
        assertFalse(
            BackupHelper.unzip(
                ByteArrayInputStream("not-a-zip".toByteArray()),
                garbageOut.absolutePath
            )
        )

        val dirOnlyZip = File(testWorkDir, "dir_only.rbk")
        ZipOutputStream(FileOutputStream(dirOnlyZip)).use { zos ->
            zos.putNextEntry(ZipEntry("only_dir/"))
            zos.closeEntry()
        }
        val dirOnlyOut = File(testWorkDir, "dir_only_out")
        assertFalse(FileInputStream(dirOnlyZip).use { BackupHelper.unzip(it, dirOnlyOut.absolutePath) })
    }

    // --- BackupAgent tests ---

    @Test
    fun `backup omits logs by default and produces valid archive`() = runBlocking {
        seedSampleAppData()
        val outArchive = File(testWorkDir, "default_backup.rbk")

        val worker =
            TestListenableWorkerBuilder<BackupAgent>(context)
                .setInputData(workDataOf(BackupHelper.DATA_BUILDER_BACKUP_PATH to outArchive.absolutePath))
                .build()

        val result = worker.doWork()
        assertTrue(result is ListenableWorker.Result.Success)
        assertFalse(result.outputData.getBoolean(BackupHelper.DATA_LOGS_SKIPPED, true))
        assertTrue(outArchive.exists())

        val names = readZipEntryNames(outArchive)
        assertTrue(BackupHelper.METADATA_FILENAME in names)
        assertTrue(BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME in names)
        assertTrue(AppDatabase.DATABASE_NAME in names)
        assertFalse(LogDatabase.LOGS_DATABASE_NAME in names)
    }

    @Test
    fun `backup includes logs when DATA_INCLUDE_LOGS is true`() = runBlocking {
        seedSampleAppData()
        // Force LogDatabase creation so there is an active log DB to snapshot.
        logDatabase.openHelper.writableDatabase.version
        val outArchive = File(testWorkDir, "with_logs_backup.rbk")

        val worker =
            TestListenableWorkerBuilder<BackupAgent>(context)
                .setInputData(
                    workDataOf(
                        BackupHelper.DATA_BUILDER_BACKUP_PATH to outArchive.absolutePath,
                        BackupHelper.DATA_INCLUDE_LOGS to true
                    )
                )
                .build()

        val result = worker.doWork()
        assertTrue(result is ListenableWorker.Result.Success)
        assertFalse(result.outputData.getBoolean(BackupHelper.DATA_LOGS_SKIPPED, true))

        val names = readZipEntryNames(outArchive)
        assertTrue(AppDatabase.DATABASE_NAME in names)
        assertTrue(LogDatabase.LOGS_DATABASE_NAME in names)
    }

    @Test
    fun `backup succeeds with logsSkipped when log database snapshot fails`() = runBlocking {
        seedSampleAppData()
        val failingLogDb = mockk<LogDatabase>(relaxed = true)
        val failingOpenHelper = mockk<SupportSQLiteOpenHelper>()
        every { failingLogDb.openHelper } returns failingOpenHelper
        every { failingOpenHelper.writableDatabase } throws RuntimeException("simulated log db error")

        setupKoin(appDatabase, failingLogDb, persistentState, appConfig)

        val outArchive = File(testWorkDir, "logs_skipped_backup.rbk")
        val worker =
            TestListenableWorkerBuilder<BackupAgent>(context)
                .setInputData(
                    workDataOf(
                        BackupHelper.DATA_BUILDER_BACKUP_PATH to outArchive.absolutePath,
                        BackupHelper.DATA_INCLUDE_LOGS to true
                    )
                )
                .build()

        val result = worker.doWork()
        assertTrue(result is ListenableWorker.Result.Success)
        assertTrue(result.outputData.getBoolean(BackupHelper.DATA_LOGS_SKIPPED, false))

        val names = readZipEntryNames(outArchive)
        assertTrue(AppDatabase.DATABASE_NAME in names)
        assertFalse(LogDatabase.LOGS_DATABASE_NAME in names)
    }

    // --- RestoreAgent tests ---

    @Test
    fun `restore fails cleanly and preserves prefs when app database is missing`() = runBlocking {
        val baseArchive = createValidBackupArchive(includeLogs = true)
        val brokenArchive =
            rewriteZip(baseArchive, "missing_app_db.rbk") { entryName, _ ->
                entryName != AppDatabase.DATABASE_NAME
            }

        setSentinelLocalState()
        val result = runRestore(brokenArchive)

        assertTrue(result is ListenableWorker.Result.Failure)
        assertEquals(
            BackupHelper.ERR_MISSING_APP_DB,
            result.outputData.getString(BackupHelper.DATA_ERROR_REASON)
        )
        assertSentinelPrefsIntact()
    }

    @Test
    fun `restore fails cleanly and preserves prefs when app database is corrupt`() = runBlocking {
        val baseArchive = createValidBackupArchive(includeLogs = false)
        val corruptDbFile = File(testWorkDir, "corrupt_app.db").apply {
            writeBytes("not a sqlite database at all".toByteArray())
        }
        val corruptArchive =
            replaceZipEntry(baseArchive, "corrupt_app_db.rbk", AppDatabase.DATABASE_NAME, corruptDbFile)

        setSentinelLocalState()
        val result = runRestore(corruptArchive)

        assertTrue(result is ListenableWorker.Result.Failure)
        assertEquals(
            BackupHelper.ERR_CORRUPT_APP_DB,
            result.outputData.getString(BackupHelper.DATA_ERROR_REASON)
        )
        assertSentinelPrefsIntact()
    }

    @Test
    fun `restore fails with ERR_NEWER_BACKUP when app database version exceeds SCHEMA_VERSION`() =
        runBlocking {
            val baseArchive = createValidBackupArchive(includeLogs = false)
            val newerDbFile =
                createStandaloneSqliteFile(
                    File(testWorkDir, "newer_app.db"),
                    version = AppDatabase.SCHEMA_VERSION + 1,
                    createSql = "CREATE TABLE dummy(id INTEGER PRIMARY KEY)"
                )
            val newerArchive =
                replaceZipEntry(baseArchive, "newer_app_db.rbk", AppDatabase.DATABASE_NAME, newerDbFile)

            setSentinelLocalState()
            val result = runRestore(newerArchive)

            assertTrue(result is ListenableWorker.Result.Failure)
            assertEquals(
                BackupHelper.ERR_NEWER_BACKUP,
                result.outputData.getString(BackupHelper.DATA_ERROR_REASON)
            )
            assertSentinelPrefsIntact()
        }

    @Test
    fun `restore fails with ERR_APP_DB_MIGRATION_FAILED when app database schema cannot validate`() =
        runBlocking {
            val baseArchive = createValidBackupArchive(includeLogs = false)
            val badSchemaDbFile =
                createStandaloneSqliteFile(
                    File(testWorkDir, "bad_schema_app.db"),
                    version = AppDatabase.SCHEMA_VERSION,
                    createSql = "CREATE TABLE wrong_table(id INTEGER PRIMARY KEY)"
                )
            val badSchemaArchive =
                replaceZipEntry(
                    baseArchive,
                    "bad_schema_app_db.rbk",
                    AppDatabase.DATABASE_NAME,
                    badSchemaDbFile
                )

            setSentinelLocalState()
            val result = runRestore(badSchemaArchive)

            assertTrue(result is ListenableWorker.Result.Failure)
            assertEquals(
                BackupHelper.ERR_APP_DB_MIGRATION_FAILED,
                result.outputData.getString(BackupHelper.DATA_ERROR_REASON)
            )
            assertSentinelPrefsIntact()
        }

    @Test
    fun `restore succeeds when log database is missing from archive`() = runBlocking {
        val baseArchive = createValidBackupArchive(includeLogs = false)
        setSentinelLocalState()
        appDatabase.close()
        logDatabase.close()
        cleanupDatabases()

        val result = runRestore(baseArchive)

        assertTrue(result is ListenableWorker.Result.Success)
        assertFalse(result.outputData.getBoolean(BackupHelper.DATA_LOGS_SKIPPED, true))
        assertRestoredMarkerRowPresent()
        assertEquals(
            123,
            PreferenceManager.getDefaultSharedPreferences(context)
                .getInt(PersistentState.APP_VERSION, -1)
        )
    }

    @Test
    fun `restore skips corrupt log database and succeeds restoring app database and prefs`() =
        runBlocking {
            val baseArchive = createValidBackupArchive(includeLogs = false)
            val corruptLogsFile = File(testWorkDir, "corrupt_logs.db").apply {
                writeBytes("corrupt log bytes".toByteArray())
            }
            val archiveWithCorruptLogs =
                replaceZipEntry(
                    baseArchive,
                    "corrupt_logs.rbk",
                    LogDatabase.LOGS_DATABASE_NAME,
                    corruptLogsFile
                )

            setSentinelLocalState()
            appDatabase.close()
            logDatabase.close()
            cleanupDatabases()
            // Write a valid live log db first and ensure corrupt archive does not overwrite it.
            val liveLogFile = context.getDatabasePath(LogDatabase.LOGS_DATABASE_NAME)
            liveLogFile.parentFile?.mkdirs()
            createStandaloneSqliteFile(
                liveLogFile,
                version = LogDatabase.SCHEMA_VERSION,
                createSql = "CREATE TABLE keep_marker(id INTEGER PRIMARY KEY)"
            )

            val result = runRestore(archiveWithCorruptLogs)

            assertTrue(result is ListenableWorker.Result.Success)
            assertTrue(result.outputData.getBoolean(BackupHelper.DATA_LOGS_SKIPPED, false))
            assertRestoredMarkerRowPresent()
            SQLiteDatabase.openDatabase(liveLogFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                .use { db ->
                    val tables =
                        db.rawQuery(
                            "SELECT name FROM sqlite_master WHERE type='table' AND name='keep_marker'",
                            null
                        ).use { it.count }
                    assertEquals(1, tables)
                }
        }

    @Test
    fun `restore skips newer log database and succeeds restoring app database and prefs`() =
        runBlocking {
            val baseArchive = createValidBackupArchive(includeLogs = false)
            val newerLogsFile =
                createStandaloneSqliteFile(
                    File(testWorkDir, "newer_logs.db"),
                    version = LogDatabase.SCHEMA_VERSION + 1,
                    createSql = "CREATE TABLE future_logs(id INTEGER PRIMARY KEY)"
                )
            val archiveWithNewerLogs =
                replaceZipEntry(
                    baseArchive,
                    "newer_logs.rbk",
                    LogDatabase.LOGS_DATABASE_NAME,
                    newerLogsFile
                )

            setSentinelLocalState()
            appDatabase.close()
            logDatabase.close()
            cleanupDatabases()

            val result = runRestore(archiveWithNewerLogs)

            assertTrue(result is ListenableWorker.Result.Success)
            assertTrue(result.outputData.getBoolean(BackupHelper.DATA_LOGS_SKIPPED, false))
            assertRestoredMarkerRowPresent()
        }

    @Test
    fun `restore preserves string sets, security and local keys, and sets post-restore flags`() =
        runBlocking {
            seedSampleAppData()
            val backupPrefs = PreferenceManager.getDefaultSharedPreferences(context)
            backupPrefs
                .edit()
                .clear()
                .putInt(PersistentState.APP_VERSION, 456)
                .putBoolean("is_first_time_launch", true)
                .putBoolean(BackupHelper.PREF_PENDING_POST_RESTORE, false)
                .putStringSet("custom_string_set", linkedSetOf("alpha", "beta"))
                .putString("androidx.security.crypto.key", "backup_sec_value")
                .putString("tink_keyset_v1", "backup_keyset")
                .putString("master_key_alias", "backup_master_key")
                .putString("firebase_user_token", "backup_fb_token")
                .putLong("firebase_user_token_timestamp", 111L)
                .putBoolean("app_test_mode", false)
                .commit()

            val archive = File(testWorkDir, "prefs_roundtrip.rbk")
            val backupWorker =
                TestListenableWorkerBuilder<BackupAgent>(context)
                    .setInputData(workDataOf(BackupHelper.DATA_BUILDER_BACKUP_PATH to archive.absolutePath))
                    .build()
            assertTrue(backupWorker.doWork() is ListenableWorker.Result.Success)

            // Mutate current device prefs before restore
            backupPrefs
                .edit()
                .clear()
                .putInt(PersistentState.APP_VERSION, 999)
                .putBoolean("is_first_time_launch", true)
                .putStringSet("custom_string_set", setOf("stale"))
                .putString("androidx.security.crypto.key", "local_sec_value")
                .putString("tink_keyset_v1", "local_keyset")
                .putString("master_key_alias", "local_master_key")
                .putString("firebase_user_token", "local_fb_token")
                .putLong("firebase_user_token_timestamp", 999L)
                .putBoolean("app_test_mode", true)
                .commit()

            appDatabase.close()
            logDatabase.close()
            cleanupDatabases()

            val result = runRestore(archive)
            assertTrue(result is ListenableWorker.Result.Success)

            val restoredPrefs = PreferenceManager.getDefaultSharedPreferences(context)
            assertEquals(456, restoredPrefs.getInt(PersistentState.APP_VERSION, -1))
            assertFalse(restoredPrefs.getBoolean("is_first_time_launch", true))
            assertTrue(restoredPrefs.getBoolean(BackupHelper.PREF_PENDING_POST_RESTORE, false))
            assertEquals(
                setOf("alpha", "beta"),
                restoredPrefs.getStringSet("custom_string_set", emptySet())
            )
            assertEquals("local_sec_value", restoredPrefs.getString("androidx.security.crypto.key", null))
            assertEquals("local_keyset", restoredPrefs.getString("tink_keyset_v1", null))
            assertEquals("local_master_key", restoredPrefs.getString("master_key_alias", null))
            assertEquals("local_fb_token", restoredPrefs.getString("firebase_user_token", null))
            assertEquals(999L, restoredPrefs.getLong("firebase_user_token_timestamp", -1L))
            assertTrue(restoredPrefs.getBoolean("app_test_mode", false))
        }

    // --- Schema version & migration probe tests ---

    @Test
    fun `database SCHEMA_VERSION constants match openHelper versions`() {
        assertEquals(AppDatabase.SCHEMA_VERSION, appDatabase.openHelper.writableDatabase.version)
        assertEquals(LogDatabase.SCHEMA_VERSION, logDatabase.openHelper.writableDatabase.version)
    }

    @Test
    fun `AppDatabase restoreProbeBuilder migrates prepackaged v31 asset cleanly`() =
        runBlocking(Dispatchers.IO) {
            val probeName = "probe_v31_migration_test.db"
            val probeFile = context.getDatabasePath(probeName)
            probeFile.parentFile?.mkdirs()
            probeFile.delete()

            openPrepackagedV31Stream().use { input ->
                FileOutputStream(probeFile).use { output -> input.copyTo(output) }
            }

            val probedDb = AppDatabase.restoreProbeBuilder(context, probeName)
            try {
                val sqliteDb = probedDb.openHelper.writableDatabase
                assertEquals(AppDatabase.SCHEMA_VERSION, sqliteDb.version)
                val appCount = probedDb.appInfoDAO().getAllAppDetails().size
                assertTrue(appCount >= 0)
            } finally {
                probedDb.close()
                probeFile.delete()
            }
        }

    @Test
    fun `LogDatabase MIGRATION_10_11 quotes EMPTY_PACKAGE_NAME and runs cleanly on SQLite`() {
        val dbFile = File(testWorkDir, "log_v10_probe.db")
        val callback =
            object : SupportSQLiteOpenHelper.Callback(10) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE ConnectionTracker (id INTEGER PRIMARY KEY)")
                    db.execSQL("CREATE TABLE RethinkLog (id INTEGER PRIMARY KEY)")
                    db.execSQL("CREATE TABLE DnsLogs (id INTEGER PRIMARY KEY)")
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            }

        val config =
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(callback)
                .build()

        FrameworkSQLiteOpenHelperFactory().create(config).use { helper ->
            val db = helper.writableDatabase
            db.execSQL("INSERT INTO ConnectionTracker (id) VALUES (1)")
            db.execSQL("INSERT INTO RethinkLog (id) VALUES (1)")
            db.execSQL("INSERT INTO DnsLogs (id) VALUES (1)")

            LogDatabase.MIGRATION_10_11.migrate(db)

            db.query("SELECT packageName FROM ConnectionTracker WHERE id = 1").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(Constants.EMPTY_PACKAGE_NAME, cursor.getString(0))
            }
            db.query("SELECT packageName FROM DnsLogs WHERE id = 1").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(Constants.EMPTY_PACKAGE_NAME, cursor.getString(0))
            }
        }
    }

    @Test
    fun `unzip rejects archive exceeding max entry count`() {
        val tooManyZip = File(testWorkDir, "too_many_entries.rbk")
        ZipOutputStream(FileOutputStream(tooManyZip)).use { zos ->
            for (i in 0 until 257) {
                zos.putNextEntry(ZipEntry("e_$i.txt"))
                zos.write(byteArrayOf('a'.code.toByte()))
                zos.closeEntry()
            }
        }

        val outDir = File(testWorkDir, "too_many_entries_out").apply { mkdirs() }
        val ok = FileInputStream(tooManyZip).use { BackupHelper.unzip(it, outDir.absolutePath) }

        assertFalse(ok)
        assertFalse(File(outDir, "e_256.txt").exists())
    }

    @Test
    fun `restore rejects shared prefs backup containing disallowed serialized class`() = runBlocking {
        val baseArchive = createValidBackupArchive(includeLogs = false)
        val evilBytes = ByteArrayOutputStream().use { bos ->
            ObjectOutputStream(bos).use { oos ->
                oos.writeObject(
                    HashMap<String, Any?>(
                        mapOf(
                            PersistentState.APP_VERSION to 123,
                            "disallowed" to URL("https://example.com")
                        )
                    )
                )
            }
            bos.toByteArray()
        }
        val evilPrefsFile = File(testWorkDir, "evil_prefs.txt").apply { writeBytes(evilBytes) }
        val evilArchive = replaceZipEntry(
            baseArchive,
            "evil_prefs.rbk",
            BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME,
            evilPrefsFile
        )

        setSentinelLocalState()
        val result = runRestore(evilArchive)

        assertTrue(result is ListenableWorker.Result.Failure)
        assertEquals(
            BackupHelper.ERR_PREFS_FAILED,
            result.outputData.getString(BackupHelper.DATA_ERROR_REASON)
        )
        assertSentinelPrefsIntact()
    }

    @Test
    fun `restore forces USE_RPN disabled and preserves local rpn migration version`() = runBlocking {
        val baseArchive = createValidBackupArchive(includeLogs = false)
        val prefsBytes = ByteArrayOutputStream().use { bos ->
            ObjectOutputStream(bos).use { oos ->
                oos.writeObject(
                    HashMap<String, Any?>(
                        mapOf(
                            PersistentState.APP_VERSION to 123,
                            PersistentState.USE_RPN to RpnProxyManager.RpnState.ENABLED.id,
                            "rpn_internal_storage_migration_version" to 42
                        )
                    )
                )
            }
            bos.toByteArray()
        }
        val craftedPrefsFile = File(testWorkDir, "crafted_prefs.txt").apply { writeBytes(prefsBytes) }
        val craftedArchive = replaceZipEntry(
            baseArchive,
            "crafted_rpn_prefs.rbk",
            BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME,
            craftedPrefsFile
        )

        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putInt(PersistentState.USE_RPN, RpnProxyManager.RpnState.ENABLED.id)
            .putInt("rpn_internal_storage_migration_version", 9)
            .commit()

        appDatabase.close()
        logDatabase.close()
        cleanupDatabases()

        val result = runRestore(craftedArchive)

        assertTrue(result is ListenableWorker.Result.Success)
        val restoredPrefs = PreferenceManager.getDefaultSharedPreferences(context)
        assertEquals(
            RpnProxyManager.RpnState.DISABLED.id,
            restoredPrefs.getInt(PersistentState.USE_RPN, -1)
        )
        assertEquals(9, restoredPrefs.getInt("rpn_internal_storage_migration_version", -1))
    }

    @Test
    fun `backup strips RpnProxy, SUBS rows, session secrets, and remote service passwords`() =
        runBlocking {
            seedSampleAppData()
            appDatabase.rpnProxyDao().insert(
                RpnProxy(
                    id = 0,
                    name = "WIN-US",
                    configPath = "/tmp/win.conf",
                    serverResPath = "/tmp/win.json",
                    isActive = true,
                    isLockdown = false,
                    createdTs = 100L,
                    modifiedTs = 100L,
                    misc = "secret-misc",
                    tunId = "rpnwin0",
                    latency = 20,
                    lastRefreshTime = 100L
                )
            )
            val subsRow = SubscriptionStatus().apply {
                productId = InAppBillingHandler.STD_PRODUCT_ID
                planId = "monthly"
                purchaseToken = "tok-subs"
                sessionToken = "secret-subs-session"
                developerPayload = "{\"ws\":{\"sessiontoken\":\"secret-subs\"}}"
                status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
            }
            val inappRow = SubscriptionStatus().apply {
                productId = InAppBillingHandler.ONE_TIME_PRODUCT_ID
                planId = InAppBillingHandler.ONE_TIME_PRODUCT_ID
                purchaseToken = "tok-inapp"
                sessionToken = "secret-inapp-session"
                developerPayload = "{\"ws\":{\"sessiontoken\":\"secret-inapp\"}}"
                status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
            }
            val subsId = appDatabase.subscriptionStatusDao().insert(subsRow).toInt()
            val inappId = appDatabase.subscriptionStatusDao().insert(inappRow).toInt()
            appDatabase.subscriptionStateHistoryDao().insert(
                SubscriptionStateHistory(subscriptionId = subsId, fromState = 0, toState = 1, reason = "subs")
            )
            appDatabase.subscriptionStateHistoryDao().insert(
                SubscriptionStateHistory(subscriptionId = inappId, fromState = 0, toState = 1, reason = "inapp")
            )

            PreferenceManager.getDefaultSharedPreferences(context)
                .edit()
                .putString("remote_svc_socks5_password", "super-secret-s5")
                .putString("remote_svc_http_password", "super-secret-http")
                .putLong("pcap_start_time", 999L)
                .commit()

            val archive = File(testWorkDir, "sanitized_backup.rbk")
            val backupWorker =
                TestListenableWorkerBuilder<BackupAgent>(context)
                    .setInputData(workDataOf(BackupHelper.DATA_BUILDER_BACKUP_PATH to archive.absolutePath))
                    .build()
            assertTrue(backupWorker.doWork() is ListenableWorker.Result.Success)

            val extractDir = File(testWorkDir, "extracted_sanitized").apply { mkdirs() }
            FileInputStream(archive).use { assertTrue(BackupHelper.unzip(it, extractDir.absolutePath)) }

            val exportedDb = File(extractDir, AppDatabase.DATABASE_NAME)
            SQLiteDatabase.openDatabase(exportedDb.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val rpnCount = db.rawQuery("SELECT COUNT(*) FROM RpnProxy", null).use {
                    assertTrue(it.moveToFirst())
                    it.getInt(0)
                }
                assertEquals(0, rpnCount)

                val subTokens = mutableListOf<String>()
                db.rawQuery(
                    "SELECT purchaseToken, sessionToken, developerPayload FROM SubscriptionStatus",
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        subTokens.add(c.getString(0))
                        assertEquals("", c.getString(1))
                        assertEquals("", c.getString(2))
                    }
                }
                assertEquals(listOf("tok-inapp"), subTokens)

                val historySubIds = mutableListOf<Int>()
                db.rawQuery("SELECT subscriptionId FROM SubscriptionStateHistory", null).use { c ->
                    while (c.moveToNext()) historySubIds.add(c.getInt(0))
                }
                assertEquals(listOf(inappId), historySubIds)
            }

            val parsedPrefs =
                TestListenableWorkerBuilder<RestoreAgent>(context)
                    .build()
                    .readAndValidateSharedPreferences(extractDir)
            assertNotNull(parsedPrefs)
            assertFalse(parsedPrefs!!.containsKey("remote_svc_socks5_password"))
            assertFalse(parsedPrefs.containsKey("remote_svc_http_password"))
            assertFalse(parsedPrefs.containsKey("pcap_start_time"))
        }

    // --- Test helpers ---

    private fun seedSampleAppData() {
        val markerApp =
            AppInfo(null).apply {
                packageName = "com.example.backupmarker"
                appName = "Backup Marker"
                uid = 10420
                isSystemApp = false
            }
        appDatabase.appInfoDAO().insert(markerApp)

        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putInt(PersistentState.APP_VERSION, 123)
            .putBoolean("backup_marker_flag", true)
            .commit()
    }

    private fun setSentinelLocalState() {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .clear()
            .putString("sentinel_key", "must_remain_untouched")
            .putInt(PersistentState.APP_VERSION, 999)
            .commit()
    }

    private fun assertSentinelPrefsIntact() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        assertEquals("must_remain_untouched", prefs.getString("sentinel_key", null))
        assertEquals(999, prefs.getInt(PersistentState.APP_VERSION, -1))
    }

    private fun assertRestoredMarkerRowPresent() {
        val dbFile = context.getDatabasePath(AppDatabase.DATABASE_NAME)
        assertTrue(dbFile.exists())
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            val count =
                db.rawQuery(
                    "SELECT COUNT(*) FROM AppInfo WHERE packageName = ?",
                    arrayOf("com.example.backupmarker")
                ).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    cursor.getInt(0)
                }
            assertEquals(1, count)
        }
    }

    private suspend fun createValidBackupArchive(includeLogs: Boolean): File {
        seedSampleAppData()
        if (includeLogs) {
            logDatabase.openHelper.writableDatabase.version
        }
        val outArchive = File(testWorkDir, "base_backup_${includeLogs}.rbk")
        val worker =
            TestListenableWorkerBuilder<BackupAgent>(context)
                .setInputData(
                    workDataOf(
                        BackupHelper.DATA_BUILDER_BACKUP_PATH to outArchive.absolutePath,
                        BackupHelper.DATA_INCLUDE_LOGS to includeLogs
                    )
                )
                .build()
        val result = worker.doWork()
        assertTrue(result is ListenableWorker.Result.Success)
        return outArchive
    }

    private suspend fun runRestore(archive: File): ListenableWorker.Result {
        val worker =
            TestListenableWorkerBuilder<RestoreAgent>(context)
                .setInputData(workDataOf(BackupHelper.DATA_BUILDER_RESTORE_PATH to archive.absolutePath))
                .build()
        return worker.doWork()
    }

    private fun readZipEntryNames(zipFile: File): Set<String> {
        ZipFile(zipFile).use { zip ->
            return zip.entries().asSequence().map { it.name }.toSet()
        }
    }

    private fun rewriteZip(
        sourceZip: File,
        newName: String,
        predicate: (entryName: String, bytes: ByteArray) -> Boolean
    ): File {
        val target = File(testWorkDir, newName)
        ZipFile(sourceZip).use { src ->
            ZipOutputStream(FileOutputStream(target)).use { zos ->
                src.entries().asSequence().forEach { entry ->
                    if (entry.isDirectory) return@forEach
                    val bytes = src.getInputStream(entry).readBytes()
                    if (predicate(entry.name, bytes)) {
                        zos.putNextEntry(ZipEntry(entry.name))
                        zos.write(bytes)
                        zos.closeEntry()
                    }
                }
            }
        }
        return target
    }

    private fun replaceZipEntry(
        sourceZip: File,
        newName: String,
        entryName: String,
        replacementFile: File
    ): File {
        val target = File(testWorkDir, newName)
        var replaced = false
        ZipFile(sourceZip).use { src ->
            ZipOutputStream(FileOutputStream(target)).use { zos ->
                src.entries().asSequence().forEach { entry ->
                    if (entry.isDirectory) return@forEach
                    zos.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == entryName) {
                        zos.write(replacementFile.readBytes())
                        replaced = true
                    } else {
                        zos.write(src.getInputStream(entry).readBytes())
                    }
                    zos.closeEntry()
                }
                if (!replaced) {
                    zos.putNextEntry(ZipEntry(entryName))
                    zos.write(replacementFile.readBytes())
                    zos.closeEntry()
                }
            }
        }
        return target
    }

    private fun createStandaloneSqliteFile(
        file: File,
        version: Int,
        createSql: String
    ): File {
        file.parentFile?.mkdirs()
        file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() }
            db.execSQL(createSql)
            db.version = version
        }
        File("${file.absolutePath}-wal").delete()
        File("${file.absolutePath}-shm").delete()
        return file
    }

    private fun openPrepackagedV31Stream() =
        runCatching { context.assets.open("database/rethink_v31.db") }
            .getOrElse {
                val direct =
                    listOf(
                        File("src/main/assets/database/rethink_v31.db"),
                        File("app/src/main/assets/database/rethink_v31.db")
                    ).firstOrNull { f -> f.exists() }
                assertNotNull("rethink_v31.db asset not found", direct)
                FileInputStream(direct!!)
            }
}
