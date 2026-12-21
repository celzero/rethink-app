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
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.celzero.bravedns.backup.BackupHelper.Companion.BACKUP_WG_DIR
import com.celzero.bravedns.backup.BackupHelper.Companion.CREATED_TIME
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_BACKUP_PATH
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_BACKUP_URI
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_INCLUDE_WG
import com.celzero.bravedns.backup.BackupHelper.Companion.METADATA_FILENAME
import com.celzero.bravedns.backup.BackupHelper.Companion.PACKAGE_NAME
import com.celzero.bravedns.backup.BackupHelper.Companion.SHARED_PREFS_BACKUP_FILE_NAME
import com.celzero.bravedns.backup.BackupHelper.Companion.TEMP_ZIP_FILE_NAME
import com.celzero.bravedns.backup.BackupHelper.Companion.VERSION
import com.celzero.bravedns.backup.BackupHelper.Companion.WG_EXCLUDED
import com.celzero.bravedns.backup.BackupHelper.Companion.deleteResidue
import com.celzero.bravedns.backup.BackupHelper.Companion.getFileNameFromPath
import com.celzero.bravedns.backup.BackupHelper.Companion.getTempDir
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.AppDatabase
import com.celzero.bravedns.database.LogDatabase
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.copyWithStream
import kotlinx.coroutines.runBlocking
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
    Worker(context, workerParams), KoinComponent {

    var filesPathToZip: MutableList<String> = ArrayList()
    private val persistentState by inject<PersistentState>()
    private val appDatabase by inject<AppDatabase>()
    private val logDatabase by inject<LogDatabase>()

    companion object {
        const val TAG = "BackupExport"

        // buffer size for zipping backup files
        private const val BUFFER_SIZE = 80000
        private const val MAX_CHECKPOINT_COPY_ATTEMPTS = 3
        private const val SQLITE_JOURNAL_HEADER_CHECK_BYTES = 28
    }

    override fun doWork(): Result {
        val backupFileUri = inputData.getString(DATA_BUILDER_BACKUP_URI)?.toUri()
        val backupFilePath = inputData.getString(DATA_BUILDER_BACKUP_PATH)
        val includeWireGuard = inputData.getBoolean(DATA_BUILDER_INCLUDE_WG, true)
        if (backupFileUri == null && backupFilePath == null) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "backup file uri and path are null, return failure")
            return Result.failure()
        }

        Logger.d(
            LOG_TAG_BACKUP_RESTORE,
            "begin backup process with file uri: $backupFileUri, path: $backupFilePath, includeWireGuard: $includeWireGuard"
        )
        val isBackupSucceed = startBackupProcess(backupFileUri, backupFilePath, includeWireGuard)

        Logger.i(
            LOG_TAG_BACKUP_RESTORE,
            "completed backup process, is backup successful? $isBackupSucceed"
        )
        // the vpn was never stopped and the databases were never closed during the
        // backup, so there is no state to restore here
        return if (isBackupSucceed) {
            Result.success()
        } else {
            Result.failure()
        }
    }

    private fun startBackupProcess(
        backupFileUri: Uri?,
        backupFilePath: String? = null,
        includeWireGuard: Boolean = true
    ): Boolean {
        var processCompleted: Boolean
        try {
            // note: the vpn is NOT stopped and the Room instances are NOT closed for a
            // backup; snapshotDatabase() takes a consistent copy of the live databases.
            val tempDir = getTempDir(context)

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
                return false
            }

            processCompleted = saveDatabasesToFile(tempDir.path)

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
                return false
            }

            return zipAndCopyToDestination(tempDir, backupFileUri, backupFilePath)
        } catch (e: Exception) {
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
            filesPathToZip.clear()
        }
    }

    @VisibleForTesting
    internal fun backupWireGuardConfig(tempDir: File): Boolean {
        // get all the wireguard config from the database,
        // loop through them and get the path from the database
        // create a copy of a encrypted file to normal file in the temp dir
        // add the file to the zip list

        Logger.d(LOG_TAG_BACKUP_RESTORE, "init backup wireguard configs")
        val dir = File(tempDir, BACKUP_WG_DIR)
        if (!dir.exists()) {
            Logger.d(LOG_TAG_BACKUP_RESTORE, "creating wireguard backup dir, ${dir.path}")
            dir.mkdirs()
        }

        try {
            val mappings = try {
                runBlocking { WireguardManager.getAllMappingsFromDb() }
            } catch (_: Exception) {
                WireguardManager.getAllMappings()
            }
            var backedUp = 0
            mappings.forEach { m ->
                val file = WireguardManager.resolveConfigFile(m.id, m.configPath)
                if (!file.exists()) {
                    Logger.w(LOG_TAG_BACKUP_RESTORE, "wg config file missing for ${m.id}, ${m.configPath}")
                    return@forEach
                }
                val content = file.readText(Charsets.UTF_8)
                if (content.isNotEmpty()) {
                    val tmpWgFile = File(dir, "${m.id}.conf")
                    tmpWgFile.writer().use { writer ->
                        writer.write(content)
                        writer.flush()
                    }
                    filesPathToZip.add(tmpWgFile.absolutePath)
                    backedUp++
                    Logger.v(LOG_TAG_BACKUP_RESTORE, "wg ${m.id}.conf added to backup, path: ${tmpWgFile.path}")
                } else {
                    Logger.w(LOG_TAG_BACKUP_RESTORE, "empty config for ${m.id}, ${m.configPath}")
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
        return "$VERSION:${persistentState.appVersion}|$PACKAGE_NAME:${context.packageName}|$CREATED_TIME:${SystemClock.elapsedRealtime()}|$WG_EXCLUDED:${!includeWireGuard}"
    }

    @VisibleForTesting
    internal fun zipAndCopyToDestination(tempDir: File, destUri: Uri?, destPath: String?): Boolean {
        val bZipSucceeded: Boolean = zip(filesPathToZip, tempDir.path)

        Logger.i(
            LOG_TAG_BACKUP_RESTORE,
            "backup zip completed, is success? $bZipSucceeded, proceed to copy to $destUri / $destPath"
        )

        if (!bZipSucceeded) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "backup zip failed, do not proceed")
            return false
        }

        val tempZipFile = File(tempDir, TEMP_ZIP_FILE_NAME)
        try {
            // file-path fallback: destination is an app-accessible plain file, no SAF
            if (destPath != null) {
                val copySucceeded = FileInputStream(tempZipFile).use { input ->
                    FileOutputStream(File(destPath)).use { output -> copyWithStream(input, output) }
                }
                return if (copySucceeded) {
                    Logger.i(
                        LOG_TAG_BACKUP_RESTORE,
                        "Copy completed, delete the temp dir ${tempZipFile.path}"
                    )
                    true
                } else {
                    Logger.w(LOG_TAG_BACKUP_RESTORE, "copy failed to destination file, path: $destPath")
                    false
                }
            }

            val dest = destUri ?: return false
            val copySucceeded: Boolean = FileInputStream(tempZipFile).use { inputStream ->
                val rawOut = try {
                    context.contentResolver.openOutputStream(dest, "wt")
                } catch (_: Exception) {
                    null
                } ?: context.contentResolver.openOutputStream(dest) ?: return false
                rawOut.use { outputStream ->
                    // streams, not files: no write access to the destination dir
                    copyWithStream(inputStream, outputStream)
                }
            }
            return if (copySucceeded) {
                Logger.i(
                    LOG_TAG_BACKUP_RESTORE,
                    "Copy completed, delete the temp dir ${tempZipFile.path}"
                )
                true
            } else {
                Logger.w(
                    LOG_TAG_BACKUP_RESTORE,
                    "copy failed to destination dir, path: ${tempZipFile.path}"
                )
                false
            }
        } finally {
            deleteResidue(tempZipFile)
        }
    }

    private fun saveDatabasesToFile(path: String): Boolean {
        // snapshot the live databases without ever closing them
        if (!snapshotDatabase(appDatabase, AppDatabase.DATABASE_NAME, File(path))) return false
        if (!snapshotDatabase(logDatabase, LogDatabase.LOGS_DATABASE_NAME, File(path))) return false
        return true
    }

    // VACUUM INTO (sqlite >= 3.27, first shipped in Android 10 / API 29) writes a
    // consistent, fully checkpointed snapshot of the live database to a new file
    @VisibleForTesting
    internal fun snapshotDatabase(db: RoomDatabase, dbName: String, tempDir: File): Boolean {
        val dest = File(tempDir, dbName)
        if (dest.exists() && !dest.delete()) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to delete stale snapshot: ${dest.path}")
            return false
        }
        try {
            db.openHelper.writableDatabase.execSQL("VACUUM INTO ?", arrayOf(dest.path))
            if (dest.exists() && dest.length() > 0) {
                Logger.i(
                    LOG_TAG_BACKUP_RESTORE,
                    "$dbName snapshotted via VACUUM INTO, size: ${dest.length()}"
                )
                filesPathToZip.add(dest.absolutePath)
                return true
            }
            Logger.w(LOG_TAG_BACKUP_RESTORE, "VACUUM INTO produced empty/missing file for $dbName")
        } catch (e: Exception) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "VACUUM INTO failed for $dbName, falling back to checkpoint+copy: ${e.message}",
                e
            )
        }
        return try {
            snapshotDatabaseFallback(db, dbName, dest)
        } catch (e: Exception) {
            deleteResidue(dest)
            Logger.w(LOG_TAG_BACKUP_RESTORE, "checkpoint+copy failed for $dbName: ${e.message}", e)
            false
        }
    }

    // SQLite forbids PRAGMA wal_checkpoint inside an active transaction, so checkpoint
    // first and reject busy != 0, then acquire BEGIN IMMEDIATE (beginTransactionNonExclusive)
    // to block concurrent writers while confirming no WAL/journal bytes appeared between the
    // checkpoint and lock acquisition before copying the main database file.
    @VisibleForTesting
    internal fun snapshotDatabaseFallback(db: RoomDatabase, dbName: String, dest: File): Boolean {
        val dbFile = context.getDatabasePath(dbName)
        val walFile = File("${dbFile.path}-wal")
        val journalFile = File("${dbFile.path}-journal")
        val sqliteDb = db.openHelper.writableDatabase

        for (attempt in 1..MAX_CHECKPOINT_COPY_ATTEMPTS) {
            var busy = -1
            sqliteDb.query(SimpleSQLiteQuery("PRAGMA wal_checkpoint(TRUNCATE)")).use { cursor ->
                if (!cursor.moveToFirst()) {
                    Logger.w(
                        LOG_TAG_BACKUP_RESTORE,
                        "wal_checkpoint(TRUNCATE) returned no row for $dbName; rejecting snapshot"
                    )
                    return false
                }
                busy = cursor.getInt(0)
            }
            if (busy != 0) {
                Logger.w(
                    LOG_TAG_BACKUP_RESTORE,
                    "wal_checkpoint(TRUNCATE) busy=$busy for $dbName; rejecting incomplete snapshot"
                )
                return false
            }

            sqliteDb.beginTransactionNonExclusive()
            try {
                val walEmpty = !walFile.exists() || walFile.length() == 0L
                val journalEmpty = isJournalQuiescent(journalFile)
                if (!walEmpty || !journalEmpty) {
                    Logger.i(
                        LOG_TAG_BACKUP_RESTORE,
                        "concurrent write detected before lock for $dbName (attempt $attempt); retrying checkpoint"
                    )
                    continue
                }
                if (!Utilities.copy(dbFile.path, dest.path) ||
                    !dest.exists() ||
                    dest.length() <= 0
                ) {
                    Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to copy $dbName after checkpoint")
                    deleteResidue(dest)
                    return false
                }
                Logger.i(
                    LOG_TAG_BACKUP_RESTORE,
                    "$dbName snapshotted via checkpoint+copy, size: ${dest.length()}"
                )
                filesPathToZip.add(dest.absolutePath)
                return true
            } finally {
                sqliteDb.endTransaction()
            }
        }
        Logger.w(
            LOG_TAG_BACKUP_RESTORE,
            "checkpoint+copy exhausted $MAX_CHECKPOINT_COPY_ATTEMPTS attempts for $dbName due to concurrent writes"
        )
        deleteResidue(dest)
        return false
    }

    // In SQLite PERSIST journal mode, committing a transaction retains a non-zero
    // `-journal` file on disk but zeroes out its header (first 28 bytes). Treat a
    // missing, empty, or zeroed-header journal as quiescent while rejecting any
    // active/hot rollback journal with non-zero header bytes.
    private fun isJournalQuiescent(journalFile: File): Boolean {
        if (!journalFile.exists()) return true
        val length = journalFile.length()
        if (length == 0L) return true
        val bytesToCheck = minOf(length, SQLITE_JOURNAL_HEADER_CHECK_BYTES.toLong()).toInt()
        val header = ByteArray(bytesToCheck)
        return try {
            FileInputStream(journalFile).use { input ->
                var readTotal = 0
                while (readTotal < bytesToCheck) {
                    val n = input.read(header, readTotal, bytesToCheck - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                if (readTotal < bytesToCheck) return false
            }
            header.all { it == 0.toByte() }
        } catch (e: Exception) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "unable to inspect journal header for ${journalFile.name}: ${e.message}"
            )
            false
        }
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
            val allPrefs = HashMap<String, Any?>(sharedPrefs.all)
            if (!includeWireGuard &&
                allPrefs["proxy_proxyprovider"] == AppConfig.ProxyProvider.WIREGUARD.name
            ) {
                allPrefs["proxy_proxyprovider"] = AppConfig.ProxyProvider.NONE.name
                allPrefs["proxy_proxytype"] = AppConfig.ProxyType.NONE.name
            }
            output.writeObject(allPrefs)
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
