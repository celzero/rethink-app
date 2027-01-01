/*
 * Copyright 2022 RethinkDNS and its authors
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

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_BACKUP_RESTORE
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.core.net.toUri
import androidx.preference.PreferenceManager
import androidx.room.RoomDatabase
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.celzero.bravedns.BuildConfig
import com.celzero.bravedns.backup.BackupHelper.Companion.BACKUP_WG_DIR
import com.celzero.bravedns.backup.BackupHelper.Companion.CREATED_TIME
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_BACKUP_PATH
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_BACKUP_URI
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_INCLUDE_WG
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_ERROR_REASON
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_INCLUDE_LOGS
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_LOGS_SKIPPED
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_BACKUP_DB_FAILED
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_BACKUP_WRITE_FAILED
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_BACKUP_ZIP_FAILED
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_INVALID_INPUT
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_PREFS_FAILED
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_STORAGE_FULL
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_UNKNOWN
import com.celzero.bravedns.backup.BackupHelper.Companion.METADATA_FILENAME
import com.celzero.bravedns.backup.BackupHelper.Companion.PACKAGE_NAME
import com.celzero.bravedns.backup.BackupHelper.Companion.SHARED_PREFS_BACKUP_FILE_NAME
import com.celzero.bravedns.backup.BackupHelper.Companion.TEMP_ZIP_FILE_NAME
import com.celzero.bravedns.backup.BackupHelper.Companion.VERSION
import com.celzero.bravedns.backup.BackupHelper.Companion.WG_EXCLUDED
import com.celzero.bravedns.backup.BackupHelper.Companion.deleteResidue
import com.celzero.bravedns.backup.BackupHelper.Companion.getFileNameFromPath
import com.celzero.bravedns.backup.BackupHelper.Companion.getTempDir
import com.celzero.bravedns.backup.BackupHelper.Companion.isStorageFullError
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.AppDatabase
import com.celzero.bravedns.database.LogDatabase
import com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2
import com.celzero.bravedns.service.EncryptedFileManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.WireguardConfigFileManager
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.ObjectOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

// ref:
// https://gavingt.medium.com/refactoring-my-backup-and-restore-feature-to-comply-with-scoped-storage-e2b6c792c3b
class BackupAgent(val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams), KoinComponent {

    var filesPathToZip: MutableList<String> = ArrayList()
    private val persistentState by inject<PersistentState>()
    private val appDatabase by inject<AppDatabase>()
    private val logDatabase by inject<LogDatabase>()
    private var errorReason: String = ERR_UNKNOWN
    private var logsSkipped: Boolean = false

    companion object {
        const val TAG = "BackupExport"

        // buffer size for zipping backup files
        private const val BUFFER_SIZE = 80000
        private const val CHECKPOINT_RETRY_COUNT = 3
        private const val CHECKPOINT_RETRY_DELAY_MS = 100L
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val backupFileUri = inputData.getString(DATA_BUILDER_BACKUP_URI)?.toUri()
        val backupFilePath = inputData.getString(DATA_BUILDER_BACKUP_PATH)
        val includeLogs = inputData.getBoolean(DATA_INCLUDE_LOGS, false)
        val includeWireGuard = inputData.getBoolean(DATA_BUILDER_INCLUDE_WG, true)
        if (backupFileUri == null && backupFilePath == null) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "backup file uri and path are null, return failure")
            return@withContext Result.failure(workDataOf(DATA_ERROR_REASON to ERR_INVALID_INPUT))
        }

        Logger.d(
            LOG_TAG_BACKUP_RESTORE,
            "begin backup process with file uri: $backupFileUri, path: $backupFilePath, includeLogs: $includeLogs, includeWireGuard: $includeWireGuard"
        )
        val isBackupSucceed = startBackupProcess(backupFileUri, backupFilePath, includeLogs, includeWireGuard)

        Logger.i(
            LOG_TAG_BACKUP_RESTORE,
            "completed backup process, is backup successful? $isBackupSucceed, logsSkipped? $logsSkipped"
        )
        // the vpn was never stopped and the databases were never closed during the
        // backup, so leave the tunnel in whatever state the user had it
        if (isBackupSucceed) {
            Result.success(workDataOf(DATA_LOGS_SKIPPED to logsSkipped))
        } else {
            Result.failure(workDataOf(DATA_ERROR_REASON to errorReason))
        }
    }

    private suspend fun startBackupProcess(
        backupFileUri: Uri?,
        backupFilePath: String? = null,
        includeLogs: Boolean = false,
        includeWireGuard: Boolean = true
    ): Boolean {
        var processCompleted: Boolean
        val tempDir = getTempDir(context)
        try {
            val restorePhase =
                runCatching { getKoin().getOrNull<AppDatabase>() }.getOrNull()?.let { db ->
                    WireguardManager.queryWgRestorePhase(db)
                } ?: WireguardManager.WgRestorePhase.IDLE
            if (includeWireGuard &&
                (WireguardManager.hasPendingWgRestoreManifest(context) ||
                    restorePhase != WireguardManager.WgRestorePhase.IDLE)
            ) {
                Logger.w(
                    LOG_TAG_BACKUP_RESTORE,
                    "blocking WireGuard-inclusive backup while WG restore manifest or state is active (phase=$restorePhase)"
                )
                errorReason = ERR_BACKUP_WRITE_FAILED
                return false
            }

            // note: the vpn is NOT stopped and the Room instances are NOT closed for a
            // backup; snapshotDatabase() takes a consistent copy of the live databases.
            val prefsBackupFile = File(tempDir, SHARED_PREFS_BACKUP_FILE_NAME)

            Logger.d(
                LOG_TAG_BACKUP_RESTORE,
                "backup process, temp file dir: ${tempDir.path}, prefs backup file: ${prefsBackupFile.path}"
            )
            processCompleted = saveSharedPreferencesToFile(context, prefsBackupFile, includeWireGuard)

            if (processCompleted) {
                Logger.d(LOG_TAG_BACKUP_RESTORE, "shared pref backup is added to the temp dir")
            } else {
                Logger.w(
                    LOG_TAG_BACKUP_RESTORE,
                    "failed to add shared pref to temp backup dir, return failure"
                )
                errorReason = ERR_PREFS_FAILED
                return false
            }

            processCompleted = saveDatabasesToFile(tempDir.path, includeLogs)

            if (processCompleted) {
                Logger.d(LOG_TAG_BACKUP_RESTORE, "database backup is added to the temp dir")
            } else {
                Logger.w(
                    LOG_TAG_BACKUP_RESTORE,
                    "failed to add database to temp backup dir, return failure"
                )
                return false
            }

            if (!includeWireGuard) {
                if (!stripWireGuardFromSnapshot(File(tempDir, AppDatabase.DATABASE_NAME))) {
                    Logger.w(
                        LOG_TAG_BACKUP_RESTORE,
                        "failed to strip WireGuard data from database snapshot, return failure"
                    )
                    return false
                }
            } else {
                // no need to check the return value, we can proceed even if the wireguard config backup
                // fails
                backupWireGuardConfig(tempDir)
            }

            processCompleted = createMetaData(tempDir, includeWireGuard)

            if (processCompleted) {
                Logger.d(LOG_TAG_BACKUP_RESTORE, "metadata is added to the temp dir")
            } else {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to create metadata file, return failure")
                if (errorReason == ERR_UNKNOWN) errorReason = ERR_BACKUP_WRITE_FAILED
                return false
            }

            return zipAndCopyToDestination(tempDir, backupFileUri, backupFilePath)
        } catch (e: Exception) {
            if (isStorageFullError(e)) {
                errorReason = ERR_STORAGE_FULL
            }
            Logger.crash(
                LOG_TAG_BACKUP_RESTORE,
                "exception during backup process, reason? ${e.message}",
                e
            )
            return false
        } finally {
            for (filePath in filesPathToZip) {
                val file = File(filePath)
                deleteResidue(file)
            }
            deleteResidue(File(tempDir, TEMP_ZIP_FILE_NAME))
            Utilities.deleteRecursive(File(tempDir, BACKUP_WG_DIR))
            filesPathToZip.clear()
        }
    }

    @VisibleForTesting
    internal suspend fun backupWireGuardConfig(tempDir: File): Boolean {
        // get all the wireguard config from cache or database,
        // copy plaintext configs (decrypting legacy encrypted configs if needed) into temp dir,
        // and add them to the zip list

        Logger.d(LOG_TAG_BACKUP_RESTORE, "init backup wireguard configs")
        val restorePhase =
            runCatching { getKoin().getOrNull<AppDatabase>() }.getOrNull()?.let { db ->
                WireguardManager.queryWgRestorePhase(db)
            } ?: WireguardManager.WgRestorePhase.IDLE
        if (WireguardManager.hasPendingWgRestoreManifest(context) ||
            restorePhase != WireguardManager.WgRestorePhase.IDLE
        ) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "backupWireGuardConfig: blocked while WG restore manifest or state is active (phase=$restorePhase)"
            )
            return false
        }

        val dir = File(tempDir, BACKUP_WG_DIR)
        if (!dir.exists()) {
            Logger.d(LOG_TAG_BACKUP_RESTORE, "creating wireguard backup dir, ${dir.path}")
            dir.mkdirs()
        }

        try {
            val mappings = try {
                WireguardManager.getAllMappingsFromDb()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val fallback = WireguardManager.getAllMappings()
                if (fallback.isEmpty()) throw e else fallback
            }.map { it.id to it.configPath }
            var backedUp = 0
            mappings.forEach { (id, configPath) ->
                val file = WireguardManager.resolveConfigFile(id, configPath)
                if (!file.exists()) {
                    Logger.w(LOG_TAG_BACKUP_RESTORE, "wg config file missing for $id, $configPath")
                    return@forEach
                }
                val content = if (WireguardConfigFileManager.isPlaintextConfig(file)) {
                    file.readText(Charsets.UTF_8)
                } else {
                    try {
                        EncryptedFileManager.readByteArray(context, file).toString(Charsets.UTF_8)
                    } catch (e: Exception) {
                        Logger.w(
                            LOG_TAG_BACKUP_RESTORE,
                            "cannot decrypt wg config $id; omitting from backup: ${e.message}"
                        )
                        return@forEach
                    }
                }
                if (content.isNotEmpty()) {
                    val tmpWgFile = File(dir, "$id.conf")
                    tmpWgFile.writer(Charsets.UTF_8).use { writer ->
                        writer.write(content)
                        writer.flush()
                    }
                    filesPathToZip.add(tmpWgFile.absolutePath)
                    backedUp++
                    Logger.v(LOG_TAG_BACKUP_RESTORE, "wg $id.conf added to backup, path: ${tmpWgFile.path}")
                } else {
                    Logger.w(LOG_TAG_BACKUP_RESTORE, "empty config for $id, $configPath")
                }
            }
            Logger.i(LOG_TAG_BACKUP_RESTORE, "backed up $backedUp of ${mappings.size} WireGuard configs")
            return true
        } catch (e: Exception) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "err while backing up wg config, ${e.message}", e)
        }
        return false
    }

    private fun createMetaData(backupDir: File, includeWireGuard: Boolean = true): Boolean {
        Logger.d(LOG_TAG_BACKUP_RESTORE, "creating meta data file, path: ${backupDir.path}")
        // check if the file exists already, if yes, delete it
        val file = File(backupDir, METADATA_FILENAME)
        if (file.exists()) {
            Logger.d(LOG_TAG_BACKUP_RESTORE, "metadata file exists, deleting it")
            file.delete()
            filesPathToZip.remove(file.absolutePath)
        }
        val metadata = backupMetadata(includeWireGuard)
        try {
            val metadataFile = File(backupDir, METADATA_FILENAME)
            metadataFile.writer().use {
                writer -> writer.write(metadata)
                writer.flush()
            }
            // add the metadata file to the list of files to be zipped
            filesPathToZip.add(metadataFile.absolutePath)
            return true
        } catch (e: Exception) {
            Logger.crash(
                LOG_TAG_BACKUP_RESTORE,
                "exception while creating meta data file, ${e.message}",
                e
            )
            return false
        }
    }

    private fun backupMetadata(includeWireGuard: Boolean = true): String {
        val version = persistentState.appVersion.takeIf { it > 0 } ?: BuildConfig.BASE_VERSION_CODE
        return "$VERSION:$version|$PACKAGE_NAME:${context.packageName}|$CREATED_TIME:${SystemClock.elapsedRealtime()}|$WG_EXCLUDED:${!includeWireGuard}"
    }

    private fun zipAndCopyToDestination(tempDir: File, destUri: Uri?, destPath: String?): Boolean {
        val bZipSucceeded: Boolean = zip(filesPathToZip, tempDir.path)

        Logger.i(
            LOG_TAG_BACKUP_RESTORE,
            "backup zip completed, is success? $bZipSucceeded, proceed to copy to $destUri / $destPath"
        )

        if (!bZipSucceeded) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "backup zip failed, do not proceed")
            if (errorReason == ERR_UNKNOWN) errorReason = ERR_BACKUP_ZIP_FAILED
            return false
        }

        val tempZipFile = File(tempDir, TEMP_ZIP_FILE_NAME)
        try {
            // file-path fallback: destination is an app-accessible plain file, no SAF
            if (destPath != null) {
                FileInputStream(tempZipFile).use { input ->
                    FileOutputStream(File(destPath)).use { output ->
                        input.copyTo(output, BUFFER_SIZE)
                    }
                }
                Logger.i(
                    LOG_TAG_BACKUP_RESTORE,
                    "Copy completed, delete the temp dir ${tempZipFile.path}"
                )
                return true
            }

            val dest = destUri ?: run {
                errorReason = ERR_INVALID_INPUT
                return false
            }
            val outputStream = try {
                context.contentResolver.openOutputStream(dest, "wt")
            } catch (_: Exception) {
                null
            } ?: context.contentResolver.openOutputStream(dest) ?: run {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to open output stream for $dest")
                errorReason = ERR_BACKUP_WRITE_FAILED
                return false
            }
            FileInputStream(tempZipFile).use { input ->
                outputStream.use { output ->
                    input.copyTo(output, BUFFER_SIZE)
                }
            }
            Logger.i(
                LOG_TAG_BACKUP_RESTORE,
                "Copy completed, delete the temp dir ${tempZipFile.path}"
            )
            return true
        } catch (e: Exception) {
            errorReason = if (isStorageFullError(e)) ERR_STORAGE_FULL else ERR_BACKUP_WRITE_FAILED
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "copy failed to destination ($destUri / $destPath): ${e.message}",
                e
            )
            return false
        } finally {
            deleteResidue(tempZipFile)
        }
    }

    private suspend fun saveDatabasesToFile(path: String, includeLogs: Boolean): Boolean {
        val tempDir = File(path)
        // snapshot the live databases without ever closing them
        if (!snapshotDatabase(appDatabase, AppDatabase.DATABASE_NAME, tempDir, isOptional = false)) {
            if (errorReason == ERR_UNKNOWN) errorReason = ERR_BACKUP_DB_FAILED
            return false
        }
        if (includeLogs) {
            if (!snapshotDatabase(logDatabase, LogDatabase.LOGS_DATABASE_NAME, tempDir, isOptional = true)) {
                logsSkipped = true
                deleteResidue(File(tempDir, LogDatabase.LOGS_DATABASE_NAME))
                Logger.w(
                    LOG_TAG_BACKUP_RESTORE,
                    "log database snapshot failed; skipping logs so settings backup still succeeds"
                )
            }
        }
        return true
    }

    // VACUUM INTO (sqlite >= 3.27, first shipped in Android 10 / API 29) writes a
    // consistent, fully checkpointed snapshot of the live database to a new file
    private suspend fun snapshotDatabase(
        db: RoomDatabase,
        dbName: String,
        tempDir: File,
        isOptional: Boolean
    ): Boolean {
        if (!tempDir.exists() && !tempDir.mkdirs()) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to create snapshot temp dir: ${tempDir.path}")
            return false
        }
        val dest = File(tempDir, dbName)
        if (dest.exists() && !dest.delete()) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to delete stale snapshot: ${dest.path}")
            return false
        }
        try {
            db.openHelper.writableDatabase.execSQL("VACUUM INTO ?", arrayOf(dest.path))
            if (dest.exists() && AppDatabase.isValidSQLiteFile(dest)) {
                if (dbName == AppDatabase.DATABASE_NAME && !sanitizeAppDatabaseSnapshot(dest)) {
                    deleteResidue(dest)
                    return false
                }
                Logger.i(
                    LOG_TAG_BACKUP_RESTORE,
                    "$dbName snapshotted via VACUUM INTO, size: ${dest.length()}"
                )
                filesPathToZip.add(dest.absolutePath)
                return true
            }
            Logger.w(LOG_TAG_BACKUP_RESTORE, "VACUUM INTO produced invalid file for $dbName")
            deleteResidue(dest)
        } catch (e: Exception) {
            if (!isOptional && isStorageFullError(e)) {
                errorReason = ERR_STORAGE_FULL
            }
            deleteResidue(dest)
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "VACUUM INTO failed for $dbName, falling back to checkpoint+copy: ${e.message}",
                e
            )
        }
        return try {
            var checkpointClean = checkpointWal(db, "TRUNCATE")
            if (!checkpointClean && !isOptional) {
                checkpointClean = checkpointWal(db, "FULL")
            }
            if (!checkpointClean) {
                Logger.w(
                    LOG_TAG_BACKUP_RESTORE,
                    "wal_checkpoint remained busy for $dbName; refusing partial copy"
                )
                return false
            }
            if (!Utilities.copy(context.getDatabasePath(dbName).path, dest.path)) {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to copy $dbName after checkpoint")
                deleteResidue(dest)
                false
            } else if (!AppDatabase.isValidSQLiteFile(dest) || !isIntegrityOk(dest)) {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "copied snapshot for $dbName is not valid SQLite")
                deleteResidue(dest)
                false
            } else if (dbName == AppDatabase.DATABASE_NAME && !sanitizeAppDatabaseSnapshot(dest)) {
                deleteResidue(dest)
                false
            } else {
                Logger.i(
                    LOG_TAG_BACKUP_RESTORE,
                    "$dbName snapshotted via checkpoint+copy, size: ${dest.length()}"
                )
                filesPathToZip.add(dest.absolutePath)
                true
            }
        } catch (e: Exception) {
            if (!isOptional && isStorageFullError(e)) {
                errorReason = ERR_STORAGE_FULL
            }
            deleteResidue(dest)
            Logger.w(LOG_TAG_BACKUP_RESTORE, "checkpoint+copy failed for $dbName: ${e.message}", e)
            false
        }
    }

    private fun isIntegrityOk(dbFile: File): Boolean {
        return try {
            SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                SQLiteDatabase.OPEN_READONLY
            ).use { db ->
                db.rawQuery("PRAGMA quick_check", null).use { cursor ->
                    cursor.moveToFirst() && cursor.getString(0).equals("ok", ignoreCase = true)
                }
            }
        } catch (e: Exception) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "quick_check failed for ${dbFile.name}: ${e.message}")
            false
        }
    }

    private fun sanitizeAppDatabaseSnapshot(snapshotFile: File): Boolean {
        return try {
            SQLiteDatabase.openDatabase(
                snapshotFile.path,
                null,
                SQLiteDatabase.OPEN_READWRITE
            ).use { db ->
                db.beginTransaction()
                try {
                    db.execSQL("DELETE FROM RpnProxy")
                    val nonInAppIds = mutableListOf<Int>()
                    db.rawQuery("SELECT id, productId FROM SubscriptionStatus", null).use { cursor ->
                        while (cursor.moveToNext()) {
                            val id = cursor.getInt(0)
                            val productId = cursor.getString(1).orEmpty()
                            if (!SubscriptionStateMachineV2.isInAppProduct(productId)) {
                                nonInAppIds.add(id)
                            }
                        }
                    }
                    nonInAppIds.forEach { id ->
                        db.execSQL("DELETE FROM SubscriptionStatus WHERE id = ?", arrayOf(id))
                    }
                    db.execSQL("UPDATE SubscriptionStatus SET sessionToken = '', developerPayload = ''")
                    db.execSQL(
                        "DELETE FROM SubscriptionStateHistory WHERE subscriptionId NOT IN (SELECT id FROM SubscriptionStatus)"
                    )
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            listOf("-wal", "-shm", "-journal").forEach { suffix ->
                deleteResidue(File(snapshotFile.path + suffix))
            }
            true
        } catch (e: Exception) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "failed sanitizing app database snapshot: ${e.message}",
                e
            )
            false
        }
    }

    private suspend fun checkpointWal(db: RoomDatabase, mode: String): Boolean {
        repeat(CHECKPOINT_RETRY_COUNT) { attempt ->
            val busy = db.openHelper.writableDatabase
                .query(SimpleSQLiteQuery("PRAGMA wal_checkpoint($mode)"))
                .use { cursor ->
                    if (cursor.moveToFirst() && cursor.columnCount > 0) cursor.getInt(0) else 0
                }
            if (busy == 0) return true
            if (attempt < CHECKPOINT_RETRY_COUNT - 1) {
                delay(CHECKPOINT_RETRY_DELAY_MS)
            }
        }
        return false
    }

    private fun zip(files: List<String>, zipDirectory: String): Boolean {
        val outputFileName = zipDirectory + File.separator + TEMP_ZIP_FILE_NAME
        Logger.d(LOG_TAG_BACKUP_RESTORE, "files: $files, output: $outputFileName")
        return try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(outputFileName))).use { out ->
                val buffer = ByteArray(BUFFER_SIZE)
                for (file in files) {
                    BufferedInputStream(FileInputStream(file), BUFFER_SIZE).use { origin ->
                        out.putNextEntry(ZipEntry(getFileNameFromPath(file)))
                        var count: Int
                        while (origin.read(buffer).also { count = it } != -1) {
                            out.write(buffer, 0, count)
                        }
                    }
                    Logger.d(LOG_TAG_BACKUP_RESTORE, "$file added to zip")
                }
            }
            Logger.i(LOG_TAG_BACKUP_RESTORE, "zipped ${files.size} files to $outputFileName")
            true
        } catch (e: Exception) {
            if (isStorageFullError(e)) {
                errorReason = ERR_STORAGE_FULL
            }
            Logger.e(LOG_TAG_BACKUP_RESTORE, "error while adding files to zip dir, ${e.message}", e)
            false
        }
    }

    @VisibleForTesting
    internal fun stripWireGuardFromSnapshot(dbFile: File): Boolean {
        if (!dbFile.exists()) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "snapshot db file missing: ${dbFile.path}")
            return false
        }
        var db: SQLiteDatabase? = null
        return try {
            val openedDb = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
            db = openedDb
            openedDb.rawQuery("PRAGMA secure_delete = ON", null).use { it.moveToFirst() }
            openedDb.beginTransaction()
            try {
                fun tableExists(name: String): Boolean {
                    openedDb.rawQuery(
                        "SELECT name FROM sqlite_master WHERE type='table' AND name=?",
                        arrayOf(name)
                    ).use { cursor ->
                        return cursor.moveToFirst()
                    }
                }

                if (tableExists("WgConfigFiles")) {
                    db.execSQL("DELETE FROM WgConfigFiles")
                }

                if (tableExists("WgHopMap")) {
                    val hopIdsToDelete = mutableListOf<Int>()
                    db.rawQuery("SELECT id, src, hop FROM WgHopMap", null).use { cursor ->
                        while (cursor.moveToNext()) {
                            val id = cursor.getInt(0)
                            val src = cursor.getString(1) ?: ""
                            val hop = cursor.getString(2) ?: ""
                            if (WireguardManager.isWgProxyId(src) || WireguardManager.isWgProxyId(hop)) {
                                hopIdsToDelete.add(id)
                            }
                        }
                    }
                    for (id in hopIdsToDelete) {
                        db.execSQL("DELETE FROM WgHopMap WHERE id = ?", arrayOf(id))
                    }
                }

                if (tableExists("ProxyApplicationMapping")) {
                    val rows = mutableListOf<Triple<Int, String, String>>()
                    db.rawQuery(
                        "SELECT uid, packageName, proxyId FROM ProxyApplicationMapping WHERE proxyId LIKE 'wg%'",
                        null
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            val uid = cursor.getInt(0)
                            val pkg = cursor.getString(1) ?: ""
                            val proxyId = cursor.getString(2) ?: ""
                            if (WireguardManager.isWgProxyId(proxyId)) {
                                rows.add(Triple(uid, pkg, proxyId))
                            }
                        }
                    }
                    for ((uid, pkg, proxyId) in rows) {
                        val otherCount = db.rawQuery(
                            "SELECT COUNT(*) FROM ProxyApplicationMapping WHERE uid = ? AND packageName = ? AND proxyId != ?",
                            arrayOf(uid.toString(), pkg, proxyId)
                        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

                        if (otherCount > 0) {
                            db.execSQL(
                                "DELETE FROM ProxyApplicationMapping WHERE uid = ? AND packageName = ? AND proxyId = ?",
                                arrayOf<Any>(uid, pkg, proxyId)
                            )
                        } else {
                            db.execSQL(
                                "UPDATE ProxyApplicationMapping SET proxyId = '', proxyName = '', isActive = 0 WHERE uid = ? AND packageName = ? AND proxyId = ?",
                                arrayOf<Any>(uid, pkg, proxyId)
                            )
                        }
                    }
                }

                if (tableExists("CustomDomain")) {
                    val domainRows = mutableListOf<Pair<String, Int>>()
                    db.rawQuery(
                        "SELECT domain, uid, proxyId FROM CustomDomain WHERE proxyId LIKE 'wg%'",
                        null
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            val domain = cursor.getString(0) ?: ""
                            val uid = cursor.getInt(1)
                            val proxyId = cursor.getString(2) ?: ""
                            if (WireguardManager.isWgProxyId(proxyId)) {
                                domainRows.add(domain to uid)
                            }
                        }
                    }
                    for ((domain, uid) in domainRows) {
                        db.execSQL(
                            "UPDATE CustomDomain SET proxyId = '' WHERE domain = ? AND uid = ?",
                            arrayOf<Any>(domain, uid)
                        )
                    }
                }

                if (tableExists("CustomIp")) {
                    val ipRows = mutableListOf<Array<Any>>()
                    db.rawQuery(
                        "SELECT uid, ipAddress, port, protocol, proxyId FROM CustomIp WHERE proxyId LIKE 'wg%'",
                        null
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            val uid = cursor.getInt(0)
                            val ipAddress = cursor.getString(1) ?: ""
                            val port = cursor.getInt(2)
                            val protocol = cursor.getString(3) ?: ""
                            val proxyId = cursor.getString(4) ?: ""
                            if (WireguardManager.isWgProxyId(proxyId)) {
                                ipRows.add(arrayOf(uid, ipAddress, port, protocol))
                            }
                        }
                    }
                    for (key in ipRows) {
                        db.execSQL(
                            "UPDATE CustomIp SET proxyId = '' WHERE uid = ? AND ipAddress = ? AND port = ? AND protocol = ?",
                            key
                        )
                    }
                }

                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }

            db.execSQL("VACUUM")
            db.close()
            db = null

            listOf("-journal", "-wal", "-shm").forEach { suffix ->
                val sidecar = File(dbFile.path + suffix)
                if (sidecar.exists()) {
                    sidecar.delete()
                }
            }
            true
        } catch (e: Exception) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "err stripping WireGuard from snapshot: ${e.message}", e)
            false
        } finally {
            try {
                db?.close()
            } catch (_: Exception) {
                // no-op
            }
        }
    }

    private fun saveSharedPreferencesToFile(
        context: Context,
        prefFile: File,
        includeWireGuard: Boolean = true
    ): Boolean {
        var output: ObjectOutputStream? = null

        Logger.i(LOG_TAG_BACKUP_RESTORE, "begin shared pref copy, file path:${prefFile.path}")
        val sharedPrefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

        try {
            output = ObjectOutputStream(FileOutputStream(prefFile))
            val exportablePrefs =
                HashMap<String, Any?>(
                    sharedPrefs.all.filterKeys { key -> RestoreAgent.isBackupablePref(key) }
                )
            if (!includeWireGuard) {
                exportablePrefs["proxy_wireguard_enabled"] = false
                if (exportablePrefs["proxy_proxyprovider"] == AppConfig.ProxyProvider.WIREGUARD.name) {
                    exportablePrefs["proxy_proxyprovider"] = AppConfig.ProxyProvider.NONE.name
                    exportablePrefs["proxy_proxytype"] = AppConfig.ProxyType.NONE.name
                }
            }
            output.writeObject(exportablePrefs)
        } catch (e: Exception) {
            Logger.crash(LOG_TAG_BACKUP_RESTORE, "exception during shared pref backup, ${e.message}", e)
            return false
        } finally {
            try {
                if (output != null) {
                    output.flush()
                    output.close()
                }
            } catch (_: IOException) {
                // no-op
            }
        }
        filesPathToZip.add(prefFile.absolutePath)
        return true
    }
}
