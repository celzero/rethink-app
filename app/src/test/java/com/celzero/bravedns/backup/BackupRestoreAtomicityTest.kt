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
import android.database.MatrixCursor
import android.database.sqlite.SQLiteDatabase
import androidx.preference.PreferenceManager
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.TestWorkerBuilder
import androidx.work.workDataOf
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.AppDatabase
import com.celzero.bravedns.database.LogDatabase
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager
import io.mockk.clearAllMocks
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.io.ObjectOutputStream
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupRestoreAtomicityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var appDatabase: AppDatabase
    private lateinit var logDatabase: LogDatabase
    private lateinit var appConfig: AppConfig
    private lateinit var persistentState: PersistentState

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        appDatabase = Room.databaseBuilder(context, AppDatabase::class.java, AppDatabase.DATABASE_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        logDatabase = Room.databaseBuilder(context, LogDatabase::class.java, LogDatabase.LOGS_DATABASE_NAME)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .build()
        // Ensure the databases exist on disk and have their current user_version
        appDatabase.openHelper.writableDatabase
        logDatabase.openHelper.writableDatabase

        appConfig = mockk(relaxed = true)
        persistentState = mockk(relaxed = true)
        every { persistentState.appVersion } returns 100

        // Resources are not merged in plain Robolectric unit tests; stub getTempDir so
        // context.getString(R.string.app_name) is not invoked.
        mockkObject(BackupHelper.Companion)
        every { BackupHelper.getTempDir(any()) } answers {
            File(tempFolder.root, "rethink_temp").apply { mkdirs() }
        }

        try {
            stopKoin()
        } catch (_: Exception) {
        }
        startKoin {
            modules(
                module {
                    single { appDatabase }
                    single { logDatabase }
                    single { appConfig }
                    single { persistentState }
                }
            )
        }
    }

    @After
    fun tearDown() {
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
        clearAllMocks()
    }

    private fun buildRestoreAgent(): RestoreAgent {
        return TestListenableWorkerBuilder<RestoreAgent>(context).build()
    }

    private fun buildBackupAgent(backupPath: String): BackupAgent {
        return TestWorkerBuilder<BackupAgent>(
            context = context,
            executor = Executors.newSingleThreadExecutor(),
            inputData = workDataOf(BackupHelper.DATA_BUILDER_BACKUP_PATH to backupPath)
        ).build()
    }

    private fun createSqliteDbWithVersion(file: File, userVersion: Int) {
        file.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS dummy (id INTEGER PRIMARY KEY)")
            db.version = userVersion
        }
    }

    private fun writeSerializedPrefs(file: File, map: HashMap<String, Any>) {
        ObjectOutputStream(FileOutputStream(file)).use { oos ->
            oos.writeObject(map)
        }
    }

    private fun createZipBytes(entries: List<Pair<String, ByteArray?>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (name, data) ->
                zos.putNextEntry(ZipEntry(name))
                if (data != null) {
                    zos.write(data)
                }
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    // ------------------------------------------------------------------------
    // BackupHelper.unzip
    // ------------------------------------------------------------------------

    @Test
    fun `unzip rejects null, zero-byte, and non-zip streams`() {
        val targetDir = tempFolder.newFolder("unzip_invalid")

        assertFalse(BackupHelper.unzip(null, targetDir.path))
        assertFalse(BackupHelper.unzip(ByteArrayInputStream(ByteArray(0)), targetDir.path))
        assertFalse(BackupHelper.unzip(ByteArrayInputStream("not a zip stream".toByteArray()), targetDir.path))
    }

    @Test
    fun `unzip rejects zip-slip entry and does not write outside target dir`() {
        val parentDir = tempFolder.newFolder("zipslip_parent")
        val targetDir = File(parentDir, "target").apply { mkdirs() }
        val escapedFile = File(parentDir, "escape.txt")

        val zipBytes = createZipBytes(listOf("../escape.txt" to "pwned".toByteArray()))
        val result = BackupHelper.unzip(ByteArrayInputStream(zipBytes), targetDir.path)

        assertFalse(result)
        assertFalse(escapedFile.exists())
    }

    @Test
    fun `unzip handles directory entries and extracts valid files cleanly`() {
        val targetDir = tempFolder.newFolder("unzip_valid")
        val zipBytes = createZipBytes(
            listOf(
                "subdir/" to null,
                "subdir/hello.txt" to "world".toByteArray(),
                "root.txt" to "ok".toByteArray()
            )
        )

        val result = BackupHelper.unzip(ByteArrayInputStream(zipBytes), targetDir.path)

        assertTrue(result)
        assertTrue(File(targetDir, "subdir").isDirectory)
        assertEquals("world", File(targetDir, "subdir/hello.txt").readText())
        assertEquals("ok", File(targetDir, "root.txt").readText())
    }

    // ------------------------------------------------------------------------
    // RestoreAgent
    // ------------------------------------------------------------------------

    @Test
    fun `app db probe failure returns ABORT and leaves live SharedPreferences untouched on doRestore`() = runBlocking {
        val agent = buildRestoreAgent()
        val livePrefs = PreferenceManager.getDefaultSharedPreferences(context)
        livePrefs.edit().clear().putString("live_key", "live_value").commit()

        val staging = tempFolder.newFolder("abort_backup_src")
        val badAppDb = File(staging, AppDatabase.DATABASE_NAME)
        val currentAppVersion = appDatabase.openHelper.writableDatabase.version
        createSqliteDbWithVersion(badAppDb, currentAppVersion + 1)

        // Direct assessBackupDb check
        assertEquals(RestoreAgent.DbVerdict.ABORT, agent.assessBackupDb(badAppDb))

        val validLogDb = File(staging, LogDatabase.LOGS_DATABASE_NAME)
        val currentLogVersion = logDatabase.openHelper.writableDatabase.version
        createSqliteDbWithVersion(validLogDb, currentLogVersion)

        val prefsFile = File(staging, BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME)
        writeSerializedPrefs(
            prefsFile,
            hashMapOf(
                PersistentState.APP_VERSION to 100,
                "live_key" to "overwritten_value",
                "new_key" to "should_not_exist"
            )
        )

        val metaFile = File(staging, BackupHelper.METADATA_FILENAME)
        metaFile.writeText("${BackupHelper.VERSION}:100|${BackupHelper.PACKAGE_NAME}:${context.packageName}|${BackupHelper.CREATED_TIME}:1")

        val backupRbk = File(tempFolder.root, "abort_test.rbk")
        val zipBytes = createZipBytes(
            listOf(
                AppDatabase.DATABASE_NAME to badAppDb.readBytes(),
                LogDatabase.LOGS_DATABASE_NAME to validLogDb.readBytes(),
                BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME to prefsFile.readBytes(),
                BackupHelper.METADATA_FILENAME to metaFile.readBytes()
            )
        )
        backupRbk.writeBytes(zipBytes)

        val restored = agent.doRestore(null, backupRbk.absolutePath)

        assertFalse(restored)
        assertEquals("live_value", livePrefs.getString("live_key", null))
        assertFalse(livePrefs.contains("new_key"))
    }

    @Test
    fun `log db probe failure returns SKIP and preserves rethink_logs_db sidecars`() {
        val agent = buildRestoreAgent()
        val tempDir = tempFolder.newFolder("log_skip")

        // Copy valid live app db so bravedns.db passes probe -> RESTORE
        val currentAppVersion = appDatabase.openHelper.writableDatabase.version
        val currentLogVersion = logDatabase.openHelper.writableDatabase.version
        val liveAppDbFile = context.getDatabasePath(AppDatabase.DATABASE_NAME)
        val backupAppDb = File(tempDir, AppDatabase.DATABASE_NAME)
        appDatabase.close()
        logDatabase.close()
        liveAppDbFile.copyTo(backupAppDb, overwrite = true)

        // Replace Koin DBs with lightweight version stubs so Windows does not hold
        // bravedns.db open during swapDatabaseFile's atomic rename.
        val appDbStub = mockk<AppDatabase>(relaxed = true)
        every { appDbStub.openHelper.writableDatabase.version } returns currentAppVersion
        val logDbStub = mockk<LogDatabase>(relaxed = true)
        every { logDbStub.openHelper.writableDatabase.version } returns currentLogVersion
        stopKoin()
        startKoin {
            modules(
                module {
                    single { appDbStub }
                    single { logDbStub }
                    single { appConfig }
                    single { persistentState }
                }
            )
        }
        val skipAgent = buildRestoreAgent()

        // Create newer-version log db -> SKIP
        val badLogDb = File(tempDir, LogDatabase.LOGS_DATABASE_NAME)
        createSqliteDbWithVersion(badLogDb, currentLogVersion + 1)

        assertEquals(RestoreAgent.DbVerdict.SKIP, skipAgent.assessBackupDb(badLogDb))

        // Create sidecar files for rethink_logs.db in live database directory
        val logSidecars = listOf("-wal", "-shm", "-journal").map { suffix ->
            context.getDatabasePath(LogDatabase.LOGS_DATABASE_NAME + suffix).apply {
                parentFile?.mkdirs()
                writeText("keep-me")
            }
        }

        val result = skipAgent.restoreDatabaseFile(tempDir)

        assertTrue(result)
        logSidecars.forEach { sidecar ->
            assertTrue("Expected sidecar ${sidecar.name} to be preserved", sidecar.exists())
        }
    }

    @Test
    fun `restoreSharedPreferencesFromFile restores supported types synchronously and skips security keys`() {
        val agent = buildRestoreAgent()
        val tempDir = tempFolder.newFolder("prefs_restore")

        val livePrefs = PreferenceManager.getDefaultSharedPreferences(context)
        livePrefs.edit().clear().putString("stale_key", "old").commit()

        val prefsMap = hashMapOf<String, Any>(
            "bool_key" to true,
            "int_key" to 42,
            "long_key" to 9876543210L,
            "str_key" to "restored_str",
            "set_key" to hashSetOf("alpha", "beta"),
            "androidx.security.crypto.pref" to "skip_me_1",
            "__androidx_security_crypto_encrypted_prefs_keyset__" to "skip_me_2",
            "master_key_alias" to "skip_me_3"
        )
        writeSerializedPrefs(File(tempDir, BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME), prefsMap)

        val result = agent.restoreSharedPreferencesFromFile(tempDir)

        assertTrue(result)
        assertFalse(livePrefs.contains("stale_key"))
        assertTrue(livePrefs.getBoolean("bool_key", false))
        assertEquals(42, livePrefs.getInt("int_key", 0))
        assertEquals(9876543210L, livePrefs.getLong("long_key", 0L))
        assertEquals("restored_str", livePrefs.getString("str_key", null))
        assertEquals(setOf("alpha", "beta"), livePrefs.getStringSet("set_key", null))
        assertFalse(livePrefs.contains("androidx.security.crypto.pref"))
        assertFalse(livePrefs.contains("__androidx_security_crypto_encrypted_prefs_keyset__"))
        assertFalse(livePrefs.contains("master_key_alias"))
    }

    @Test
    fun `deleteDatabaseSidecarFiles deletes wal shm journal for target db only`() {
        val agent = buildRestoreAgent()
        val suffixes = listOf("-wal", "-shm", "-journal")

        val targetMain = context.getDatabasePath("target_test.db").apply {
            parentFile?.mkdirs()
            writeText("main")
        }
        val targetSidecars = suffixes.map { suffix ->
            context.getDatabasePath("target_test.db$suffix").apply { writeText("sidecar") }
        }
        val otherMain = context.getDatabasePath("other_test.db").apply { writeText("other") }
        val otherSidecars = suffixes.map { suffix ->
            context.getDatabasePath("other_test.db$suffix").apply { writeText("other-sidecar") }
        }

        agent.deleteDatabaseSidecarFiles("target_test.db")

        assertTrue(targetMain.exists())
        targetSidecars.forEach { assertFalse("Expected ${it.name} to be deleted", it.exists()) }
        assertTrue(otherMain.exists())
        otherSidecars.forEach { assertTrue("Expected ${it.name} to remain", it.exists()) }
    }

    // ------------------------------------------------------------------------
    // BackupAgent
    // ------------------------------------------------------------------------

    @Test
    fun `BackupAgent doWork creates valid non-empty rbk zip without stopping or starting VPN`() {
        mockkObject(VpnController)
        mockkObject(WireguardManager)
        every { WireguardManager.getAllMappings() } returns emptyList()

        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit().putString("backup_probe_key", "backup_probe_val").commit()

        val outFile = File(tempFolder.root, "out_backup.rbk")
        val agent = buildBackupAgent(outFile.absolutePath)

        val result = agent.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(outFile.exists())
        assertTrue(outFile.length() > 0)

        ZipFile(outFile).use { zip ->
            val entryNames = zip.entries().asSequence().map { it.name }.toSet()
            assertTrue(entryNames.contains(BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME))
            assertTrue(entryNames.contains(AppDatabase.DATABASE_NAME))
            assertTrue(entryNames.contains(LogDatabase.LOGS_DATABASE_NAME))
            assertTrue(entryNames.contains(BackupHelper.METADATA_FILENAME))
        }

        verify(exactly = 0) { VpnController.stop(any(), any()) }
        coVerify(exactly = 0) { VpnController.stopAwait(any(), any(), any()) }
        verify(exactly = 0) { VpnController.start(any()) }
    }

    @Test
    fun `BackupAgent snapshotDatabaseFallback rejects busy checkpoint without acquiring lock or copying`() {
        val dbName = "fallback_busy_test.db"
        val dbFile = context.getDatabasePath(dbName).apply {
            parentFile?.mkdirs()
            writeText("sqlite-content")
        }
        val dest = File(tempFolder.root, dbName)
        val sqliteDb = mockk<SupportSQLiteDatabase>(relaxed = true)
        every { sqliteDb.query(any<SupportSQLiteQuery>()) } answers {
            MatrixCursor(arrayOf("busy", "log", "checkpointed")).apply {
                addRow(arrayOf(1, 4, 3))
            }
        }
        val dbStub = mockk<AppDatabase>(relaxed = true)
        every { dbStub.openHelper.writableDatabase } returns sqliteDb

        val agent = buildBackupAgent(File(tempFolder.root, "unused.rbk").absolutePath)
        val ok = agent.snapshotDatabaseFallback(dbStub, dbName, dest)

        assertFalse(ok)
        assertFalse(dest.exists())
        assertTrue(agent.filesPathToZip.isEmpty())
        verify(exactly = 0) { sqliteDb.beginTransactionNonExclusive() }
        dbFile.delete()
    }

    @Test
    fun `BackupAgent snapshotDatabaseFallback retries and fails when WAL stays non-empty under lock`() {
        val dbName = "fallback_wal_race_test.db"
        val dbFile = context.getDatabasePath(dbName).apply {
            parentFile?.mkdirs()
            writeText("sqlite-content")
        }
        val walFile = File("${dbFile.path}-wal").apply { writeText("concurrent-wal-frame") }
        val dest = File(tempFolder.root, dbName)
        val sqliteDb = mockk<SupportSQLiteDatabase>(relaxed = true)
        every { sqliteDb.query(any<SupportSQLiteQuery>()) } answers {
            MatrixCursor(arrayOf("busy", "log", "checkpointed")).apply {
                addRow(arrayOf(0, 0, 0))
            }
        }
        val dbStub = mockk<AppDatabase>(relaxed = true)
        every { dbStub.openHelper.writableDatabase } returns sqliteDb

        val agent = buildBackupAgent(File(tempFolder.root, "unused2.rbk").absolutePath)
        val ok = agent.snapshotDatabaseFallback(dbStub, dbName, dest)

        assertFalse(ok)
        assertFalse(dest.exists())
        assertTrue(agent.filesPathToZip.isEmpty())
        verify(exactly = 3) { sqliteDb.beginTransactionNonExclusive() }
        verify(exactly = 3) { sqliteDb.endTransaction() }
        walFile.delete()
        dbFile.delete()
    }

    @Test
    fun `BackupAgent snapshotDatabaseFallback copies database while holding BEGIN IMMEDIATE lock`() {
        val dbName = "fallback_ok_test.db"
        val dbFile = context.getDatabasePath(dbName).apply {
            parentFile?.mkdirs()
            writeText("consistent-sqlite-bytes")
        }
        File("${dbFile.path}-wal").delete()
        File("${dbFile.path}-journal").delete()
        val dest = File(tempFolder.root, dbName)
        val sqliteDb = mockk<SupportSQLiteDatabase>(relaxed = true)
        every { sqliteDb.query(any<SupportSQLiteQuery>()) } answers {
            MatrixCursor(arrayOf("busy", "log", "checkpointed")).apply {
                addRow(arrayOf(0, 0, 0))
            }
        }
        val dbStub = mockk<AppDatabase>(relaxed = true)
        every { dbStub.openHelper.writableDatabase } returns sqliteDb

        val agent = buildBackupAgent(File(tempFolder.root, "unused3.rbk").absolutePath)
        val ok = agent.snapshotDatabaseFallback(dbStub, dbName, dest)

        assertTrue(ok)
        assertTrue(dest.exists())
        assertEquals("consistent-sqlite-bytes", dest.readText())
        assertTrue(agent.filesPathToZip.contains(dest.absolutePath))
        verify(exactly = 1) { sqliteDb.beginTransactionNonExclusive() }
        verify(exactly = 1) { sqliteDb.endTransaction() }
        dbFile.delete()
    }

    @Test
    fun `RestoreAgent doRestore rejects unreadable preferences before calling restoreDatabaseFile`() = runBlocking {
        val agent = spyk(buildRestoreAgent())
        every { agent.restoreDatabaseFile(any()) } returns true

        val staging = tempFolder.newFolder("bad_prefs_src")
        val currentAppVersion = appDatabase.openHelper.writableDatabase.version
        val currentLogVersion = logDatabase.openHelper.writableDatabase.version
        val validAppDb = File(staging, AppDatabase.DATABASE_NAME)
        val validLogDb = File(staging, LogDatabase.LOGS_DATABASE_NAME)
        createSqliteDbWithVersion(validAppDb, currentAppVersion)
        createSqliteDbWithVersion(validLogDb, currentLogVersion)

        val metaFile = File(staging, BackupHelper.METADATA_FILENAME)
        metaFile.writeText("${BackupHelper.VERSION}:100|${BackupHelper.PACKAGE_NAME}:${context.packageName}|${BackupHelper.CREATED_TIME}:1")

        val badPrefsFile = File(staging, BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME)
        badPrefsFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04))

        val backupRbk = File(tempFolder.root, "bad_prefs_test.rbk")
        backupRbk.writeBytes(
            createZipBytes(
                listOf(
                    AppDatabase.DATABASE_NAME to validAppDb.readBytes(),
                    LogDatabase.LOGS_DATABASE_NAME to validLogDb.readBytes(),
                    BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME to badPrefsFile.readBytes(),
                    BackupHelper.METADATA_FILENAME to metaFile.readBytes()
                )
            )
        )

        val restored = agent.doRestore(null, backupRbk.absolutePath)

        assertFalse(restored)
        verify(exactly = 0) { agent.restoreDatabaseFile(any()) }
    }

    @Test
    fun `RestoreAgent restoreSharedPreferencesFromFile returns false when editor commit fails`() {
        val agent = buildRestoreAgent()
        val tempDir = tempFolder.newFolder("prefs_commit_fail")
        writeSerializedPrefs(
            File(tempDir, BackupHelper.SHARED_PREFS_BACKUP_FILE_NAME),
            hashMapOf("k" to "v")
        )

        val failingEditor = mockk<android.content.SharedPreferences.Editor>(relaxed = true)
        every { failingEditor.commit() } returns false
        val failingPrefs = mockk<android.content.SharedPreferences>(relaxed = true)
        every { failingPrefs.edit() } returns failingEditor

        io.mockk.mockkStatic(PreferenceManager::class)
        every { PreferenceManager.getDefaultSharedPreferences(any()) } returns failingPrefs

        assertFalse(agent.restoreSharedPreferencesFromFile(tempDir))
        verify(exactly = 1) { failingEditor.commit() }
    }

    @Test
    fun `BackupAgent snapshotDatabaseFallback accepts PERSIST-mode journal with zeroed header`() {
        val dbName = "fallback_persist_ok_test.db"
        val dbFile = context.getDatabasePath(dbName).apply {
            parentFile?.mkdirs()
            writeText("persist-sqlite-bytes")
        }
        File("${dbFile.path}-wal").delete()
        val journalFile = File("${dbFile.path}-journal").apply {
            writeBytes(ByteArray(512))
        }
        val dest = File(tempFolder.root, dbName)
        val sqliteDb = mockk<SupportSQLiteDatabase>(relaxed = true)
        every { sqliteDb.query(any<SupportSQLiteQuery>()) } answers {
            MatrixCursor(arrayOf("busy", "log", "checkpointed")).apply {
                addRow(arrayOf(0, 0, 0))
            }
        }
        val dbStub = mockk<AppDatabase>(relaxed = true)
        every { dbStub.openHelper.writableDatabase } returns sqliteDb

        val agent = buildBackupAgent(File(tempFolder.root, "unused_persist.rbk").absolutePath)
        val ok = agent.snapshotDatabaseFallback(dbStub, dbName, dest)

        assertTrue(ok)
        assertTrue(dest.exists())
        assertEquals("persist-sqlite-bytes", dest.readText())
        journalFile.delete()
        dbFile.delete()
    }

    @Test
    fun `BackupAgent snapshotDatabaseFallback retries and fails when rollback journal header is active`() {
        val dbName = "fallback_hot_journal_test.db"
        val dbFile = context.getDatabasePath(dbName).apply {
            parentFile?.mkdirs()
            writeText("sqlite-content")
        }
        File("${dbFile.path}-wal").delete()
        val journalFile = File("${dbFile.path}-journal").apply {
            writeBytes(byteArrayOf(0xd9.toByte(), 0xd5.toByte(), 0x05, 0xf9.toByte(), 0x20, 0xa1.toByte(), 0x63, 0xd7.toByte()) + ByteArray(64))
        }
        val dest = File(tempFolder.root, dbName)
        val sqliteDb = mockk<SupportSQLiteDatabase>(relaxed = true)
        every { sqliteDb.query(any<SupportSQLiteQuery>()) } answers {
            MatrixCursor(arrayOf("busy", "log", "checkpointed")).apply {
                addRow(arrayOf(0, 0, 0))
            }
        }
        val dbStub = mockk<AppDatabase>(relaxed = true)
        every { dbStub.openHelper.writableDatabase } returns sqliteDb

        val agent = buildBackupAgent(File(tempFolder.root, "unused_hot_journal.rbk").absolutePath)
        val ok = agent.snapshotDatabaseFallback(dbStub, dbName, dest)

        assertFalse(ok)
        assertFalse(dest.exists())
        verify(exactly = 3) { sqliteDb.beginTransactionNonExclusive() }
        verify(exactly = 3) { sqliteDb.endTransaction() }
        journalFile.delete()
        dbFile.delete()
    }
}
