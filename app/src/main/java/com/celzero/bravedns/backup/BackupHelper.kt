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
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteFullException
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.celzero.bravedns.R
import com.celzero.bravedns.database.AppDatabase
import com.celzero.bravedns.database.LogDatabase
import com.celzero.bravedns.service.VpnController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject

enum class WgRestorePolicy {
    REPLACE,
    KEEP_CURRENT,
    MERGE_INACTIVE;

    companion object {
        fun fromName(value: String?): WgRestorePolicy =
            entries.firstOrNull { it.name == value } ?: REPLACE
    }
}

data class BackupArchiveInspection(
    val wgExcluded: Boolean,
    val hasWgConfEntries: Boolean,
    val metadataFound: Boolean
)

data class PreservedWgConfig(
    val id: Int,
    val name: String,
    val configPath: String,
    val serverResponse: String,
    val isActive: Boolean,
    val isCatchAll: Boolean,
    val isLockdown: Boolean,
    val oneWireGuard: Boolean,
    val useOnlyOnMetered: Boolean,
    val isDeletable: Boolean,
    val ssidEnabled: Boolean,
    val ssids: String,
    val modifiedTs: Long,
    val confFileName: String
)

data class PreservedWgHop(
    val src: String,
    val hop: String,
    val isActive: Boolean,
    val status: String
)

data class PreservedProxyAppMapping(
    val uid: Int,
    val packageName: String,
    val proxyId: String,
    val appName: String,
    val proxyName: String,
    val isActive: Boolean
)

data class WgRestoreManifest(
    val policy: WgRestorePolicy,
    val wgExcludedBackup: Boolean,
    val localProxyProvider: String,
    val localProxyType: String,
    val configs: List<PreservedWgConfig>,
    val hops: List<PreservedWgHop>,
    val appMappings: List<PreservedProxyAppMapping> = emptyList()
)

class BackupHelper {

    companion object {
        // MIME type is used for unknown binary files (if stored locally)
        const val INTENT_TYPE_OCTET = "application/octet-stream"

        // google drive will have its own mimetypes changed to "x-zip"
        const val INTENT_TYPE_XZIP = "application/x-zip"

        // file name for the backup file
        const val BACKUP_FILE_NAME = "Rethink_"

        // date format for backup  file name
        const val BACKUP_FILE_NAME_DATETIME = "yyMMddHHmmss"

        // backup file extension
        const val BACKUP_FILE_EXTN = ".rbk"
        const val BACKUP_FILE_EXTN_ALPHA = ".rbka"

        // backup shared pref file name
        const val SHARED_PREFS_BACKUP_FILE_NAME = "shared_prefs_backup.txt"

        // metadata file name
        const val METADATA_FILENAME = "rethink_backup.txt"

        // data builder uri string for restore worker
        const val DATA_BUILDER_RESTORE_URI = "restoreFileUri"

        // data builder uri string for backup worker
        const val DATA_BUILDER_BACKUP_URI = "backupFileUri"

        // data builder file-path string for backup worker (no file picker on device)
        const val DATA_BUILDER_BACKUP_PATH = "backupFilePath"

        // data builder file-path string for restore worker (no file picker on device)
        const val DATA_BUILDER_RESTORE_PATH = "restoreFilePath"

        // app-specific folder for backups when no SAF file picker is available
        const val BACKUP_EXPORT_DIR_NAME = "backup"

        // temp zip  file name
        const val TEMP_ZIP_FILE_NAME = "temp.rbk"

        // intent scheme
        const val INTENT_SCHEME = "content"

        // restart app after database restore
        const val INTENT_RESTART_APP = "restartApp"

        // unique work name shared by backup and restore so they never run concurrently
        const val BACKUP_RESTORE_WORK_NAME = "backupRestoreWork"

        // opt-in flag to include LogDatabase (rethink_logs.db) in backups
        const val DATA_INCLUDE_LOGS = "includeLogs"

        // structured worker output keys
        const val DATA_ERROR_REASON = "errorReason"
        const val DATA_LOGS_SKIPPED = "logsSkipped"

        // persisted in default SharedPreferences across process restart so post-restore
        // reconciliation runs even if INTENT_RESTART_APP is dropped by launcher/task routing
        const val PREF_PENDING_POST_RESTORE = "pending_post_restore_refresh"

        // structured error reason codes returned via WorkManager outputData
        const val ERR_INVALID_INPUT = "invalid_input"
        const val ERR_UNZIP_FAILED = "unzip_failed"
        const val ERR_UNSUPPORTED_VERSION = "unsupported_version"
        const val ERR_NEWER_BACKUP = "newer_backup"
        const val ERR_MISSING_APP_DB = "missing_app_db"
        const val ERR_CORRUPT_APP_DB = "corrupt_app_db"
        const val ERR_APP_DB_MIGRATION_FAILED = "app_db_migration_failed"
        const val ERR_PREFS_FAILED = "prefs_failed"
        const val ERR_DB_SWAP_FAILED = "db_swap_failed"
        const val ERR_BACKUP_DB_FAILED = "backup_db_failed"
        const val ERR_BACKUP_ZIP_FAILED = "backup_zip_failed"
        const val ERR_BACKUP_WRITE_FAILED = "backup_write_failed"
        const val ERR_STORAGE_FULL = "storage_full"
        const val ERR_UNKNOWN = "unknown"

        // wireguard dir to backup the wireguard configs
        const val BACKUP_WG_DIR = "wireguard"

        // while restoring the wireguard config, the temp dir to store the wireguard config
        const val TEMP_WG_DIR = "temp_wireguard"

        // Hard bounds on ZIP extraction to prevent zip bombs or storage exhaustion on untrusted .rbk files.
        private const val MAX_UNZIP_ENTRIES = 256
        private const val MAX_UNZIP_BYTES = 256L * 1024L * 1024L

        // wireguard backup opt-out and restore policy constants
        const val DATA_BUILDER_INCLUDE_WG = "includeWireGuard"
        const val DATA_BUILDER_WG_RESTORE_POLICY = "wgRestorePolicy"
        const val WG_EXCLUDED = "wgExcluded"
        const val TEMP_WG_PRESERVE_DIR = "temp_wireguard_preserve"
        const val WG_RESTORE_MANIFEST_FILE = "wg_restore_manifest.json"

        // process-scoped flag set once RestoreAgent swaps database files on disk so any UI
        // screen returning to foreground restarts the process even if the initiating sheet
        // or observer was detached while the worker ran
        @Volatile
        var isRestoreRestartPending: Boolean = false

        // Coordinated across BaseActivity, HomeScreenActivity, and BackupRestoreBottomSheet
        // so two restart paths never race or prematurely exit(0) before post-restore toast/cleanup.
        @Volatile
        var isRestoreRestartScheduled: Boolean = false

        // Mutual exclusion between restore DB close/swap and local-blocklist DB writes so
        // an in-flight blocklist download cannot write to a closing or replaced database.
        private val blocklistDbMutex = Mutex()

        @Volatile
        var isRestoreDbSwapInProgress: Boolean = false

        suspend fun <T> runWithBlocklistWriteExclusion(block: suspend () -> T): T? {
            return blocklistDbMutex.withLock {
                if (isRestoreDbSwapInProgress || isRestoreRestartPending) {
                    return@withLock null
                }
                block()
            }
        }

        suspend fun <T> runRestoreDbCriticalSection(block: suspend () -> T): T {
            isRestoreDbSwapInProgress = true
            return try {
                // Wait for any in-progress local-blocklist DB write to finish before DB close/swap.
                blocklistDbMutex.withLock {
                    block()
                }
            } finally {
                isRestoreDbSwapInProgress = false
            }
        }

        // Do a force restart of app: sometimes a restored database throws SQLITE_READONLY_DBMOVED
        // (error code 1032) if modified on an already-open connection; restarting gives Room fresh
        // SQLite handles. https://issuetracker.google.com/issues/37047677
        fun restartApp(context: Context) {
            val appContext = context.applicationContext
            val launchIntent =
                appContext.packageManager.getLaunchIntentForPackage(appContext.packageName) ?: return
            val componentName = launchIntent.component ?: return
            val mainIntent = Intent.makeRestartActivityTask(componentName)
            mainIntent.putExtra(INTENT_RESTART_APP, true)
            appContext.startActivity(mainIntent)
            Runtime.getRuntime().exit(0)
        }

        fun scheduleAppRestart(context: Context, delayMs: Long = 1000L): Boolean {
            if (isRestoreRestartScheduled) return false
            isRestoreRestartScheduled = true
            val appContext = context.applicationContext
            Handler(Looper.getMainLooper()).postDelayed({ restartApp(appContext) }, delayMs)
            return true
        }

        // metadata constants
        // version
        const val VERSION = "version"
        // package name
        const val PACKAGE_NAME = "package"
        // time when the backup  is taken
        const val CREATED_TIME = "createdTs"

        fun getBackupExportDir(context: Context): File? {
            val dir = File(context.getExternalFilesDir(null) ?: return null, BACKUP_EXPORT_DIR_NAME)
            if (!dir.exists() && !dir.mkdirs()) return null
            return dir
        }

        fun getTempDir(context: Context): File {
            // temp dir (files/Rethink/)
            val backupDirectoryPath: String =
                context.filesDir.absolutePath +
                    File.separator +
                    context.getString(R.string.app_name)
            val file = File(backupDirectoryPath)
            if (!file.exists()) {
                file.mkdir()
            }

            return file
        }

        fun getRethinkDatabase(context: Context): File? {
            val path =
                (context.getDatabasePath(AppDatabase.DATABASE_NAME).parentFile?.path
                    ?: return null) + File.separator
            return File(path)
        }

        fun stopVpn(context: Context) {
            Logger.i(Logger.LOG_TAG_BACKUP_RESTORE, "calling vpn stop from backup helper")
            VpnController.stop("bkup", context)
        }

        fun startVpn(context: Context) {
            Logger.i(Logger.LOG_TAG_BACKUP_RESTORE, "calling vpn start from backup helper")
            VpnController.start(context)
        }

        // fail-open false: a failed lookup must not block a new backup/restore
        fun isBackupRestoreActive(context: Context): Boolean {
            return try {
                WorkManager.getInstance(context.applicationContext)
                    .getWorkInfosForUniqueWork(BACKUP_RESTORE_WORK_NAME)
                    .get()
                    .any { !it.state.isFinished }
            } catch (e: Exception) {
                Logger.w(Logger.LOG_TAG_BACKUP_RESTORE, "err querying unique work: ${e.message}")
                false
            }
        }

        // non-blocking lookup on IO so UI can inspect or reconnect to an active worker
        suspend fun getActiveWorkInfo(context: Context): WorkInfo? =
            withContext(Dispatchers.IO) {
                try {
                    WorkManager.getInstance(context.applicationContext)
                        .getWorkInfosForUniqueWork(BACKUP_RESTORE_WORK_NAME)
                        .get()
                        .firstOrNull { !it.state.isFinished }
                } catch (e: Exception) {
                    Logger.w(Logger.LOG_TAG_BACKUP_RESTORE, "err querying active work: ${e.message}")
                    null
                }
            }

        fun deleteResidue(backupFile: File) {
            if (backupFile.exists()) {
                backupFile.delete()
            }
        }

        fun unzip(inputStream: InputStream?, path: String): Boolean {
            if (inputStream == null) return false
            val destDir = File(path)
            if (!destDir.exists() && !destDir.mkdirs()) {
                Logger.w(Logger.LOG_TAG_BACKUP_RESTORE, "unzip: cannot create dest dir: $path")
                return false
            }
            val canonicalDest = destDir.canonicalFile
            val canonicalDestPrefix = canonicalDest.path + File.separator
            var entryCount = 0
            var extractedCount = 0
            var totalBytes = 0L
            return try {
                ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
                    val buffer = ByteArray(8192)
                    var ze: ZipEntry? = zis.nextEntry
                    while (ze != null) {
                        entryCount++
                        if (entryCount > MAX_UNZIP_ENTRIES) {
                            Logger.w(
                                Logger.LOG_TAG_BACKUP_RESTORE,
                                "unzip: exceeded max entry limit ($MAX_UNZIP_ENTRIES)"
                            )
                            return false
                        }
                        val outFile = File(canonicalDest, ze.name).canonicalFile
                        if (
                            outFile.path != canonicalDest.path &&
                                !outFile.path.startsWith(canonicalDestPrefix)
                        ) {
                            Logger.w(
                                Logger.LOG_TAG_BACKUP_RESTORE,
                                "unzip: blocked zip-slip entry: ${ze.name}"
                            )
                            return false
                        }
                        if (ze.isDirectory) {
                            if (!outFile.exists() && !outFile.mkdirs()) {
                                Logger.w(
                                    Logger.LOG_TAG_BACKUP_RESTORE,
                                    "unzip: cannot create entry dir: ${outFile.path}"
                                )
                                return false
                            }
                        } else {
                            val parent = outFile.parentFile
                            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                                Logger.w(
                                    Logger.LOG_TAG_BACKUP_RESTORE,
                                    "unzip: cannot create parent dir: ${parent.path}"
                                )
                                return false
                            }
                            val isOptionalLogEntry =
                                outFile.parentFile == canonicalDest &&
                                    outFile.name == LogDatabase.LOGS_DATABASE_NAME
                            var entryWritten = 0L
                            var skippedOptional = false
                            FileOutputStream(outFile).use { fout ->
                                var count: Int
                                while (zis.read(buffer).also { count = it } != -1) {
                                    if (totalBytes + count > MAX_UNZIP_BYTES) {
                                        if (isOptionalLogEntry) {
                                            skippedOptional = true
                                            break
                                        }
                                        Logger.w(
                                            Logger.LOG_TAG_BACKUP_RESTORE,
                                            "unzip: exceeded max extracted size ($MAX_UNZIP_BYTES bytes)"
                                        )
                                        return false
                                    }
                                    totalBytes += count
                                    entryWritten += count
                                    fout.write(buffer, 0, count)
                                }
                            }
                            if (skippedOptional) {
                                totalBytes = (totalBytes - entryWritten).coerceAtLeast(0L)
                                outFile.delete()
                                Logger.w(
                                    Logger.LOG_TAG_BACKUP_RESTORE,
                                    "unzip: skipped oversized optional log entry (${ze.name})"
                                )
                            } else {
                                extractedCount++
                            }
                        }
                        zis.closeEntry()
                        ze = zis.nextEntry
                    }
                }
                extractedCount > 0
            } catch (e: Exception) {
                Logger.w(Logger.LOG_TAG_BACKUP_RESTORE, "unzip failed: ${e.message}", e)
                false
            }
        }

        fun getFileNameFromPath(file: String): String {
            return File(file).name
        }

        fun resolveBackupErrorMessageRes(reason: String?): Int {
            return when (reason) {
                ERR_INVALID_INPUT -> R.string.brbs_err_invalid_input
                ERR_PREFS_FAILED -> R.string.brbs_err_prefs_failed
                ERR_BACKUP_DB_FAILED -> R.string.brbs_err_backup_db_failed
                ERR_BACKUP_ZIP_FAILED -> R.string.brbs_err_backup_zip_failed
                ERR_BACKUP_WRITE_FAILED -> R.string.brbs_err_backup_write_failed
                ERR_STORAGE_FULL -> R.string.brbs_err_storage_full
                else -> R.string.brbs_backup_dialog_failure_message
            }
        }

        fun resolveRestoreErrorMessageRes(reason: String?): Int {
            return when (reason) {
                ERR_INVALID_INPUT -> R.string.brbs_err_invalid_input
                ERR_UNZIP_FAILED -> R.string.brbs_err_unzip_failed
                ERR_UNSUPPORTED_VERSION -> R.string.brbs_err_unsupported_version
                ERR_NEWER_BACKUP -> R.string.brbs_err_newer_backup
                ERR_MISSING_APP_DB -> R.string.brbs_err_missing_app_db
                ERR_CORRUPT_APP_DB -> R.string.brbs_err_corrupt_app_db
                ERR_APP_DB_MIGRATION_FAILED -> R.string.brbs_err_app_db_migration_failed
                ERR_PREFS_FAILED -> R.string.brbs_err_prefs_failed
                ERR_DB_SWAP_FAILED -> R.string.brbs_err_db_swap_failed
                ERR_STORAGE_FULL -> R.string.brbs_err_storage_full
                else -> R.string.brbs_restore_dialog_failure_message
            }
        }

        // display name for a document uri; falls back to the path segment when the
        // provider does not expose DISPLAY_NAME (file:// uris, some cloud providers)
        fun getBackupFileNameFromUri(context: Context, uri: Uri): String {
            try {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            cursor.getString(idx)?.takeIf { it.isNotBlank() }?.let { return it }
                        }
                    }
                }
            } catch (e: Exception) {
                Logger.w(Logger.LOG_TAG_BACKUP_RESTORE, "err querying uri name: ${e.message}")
            }
            return uri.lastPathSegment?.substringAfterLast('/') ?: ""
        }

        fun isStorageFullError(e: Throwable?): Boolean {
            var current = e
            while (current != null) {
                if (current is SQLiteFullException) return true
                val msg = current.message.orEmpty()
                if (msg.contains("ENOSPC", ignoreCase = true) ||
                    msg.contains("No space left", ignoreCase = true) ||
                    msg.contains("database or disk is full", ignoreCase = true)
                ) {
                    return true
                }
                current = current.cause
            }
            return false
        }

        fun getWgPreserveDir(context: Context): File = File(context.filesDir, TEMP_WG_PRESERVE_DIR)

        fun parseMetadata(content: String): Map<String, String> {
            if (content.isBlank()) return emptyMap()
            val result = mutableMapOf<String, String>()
            for (part in content.split("|")) {
                val kv = part.split(":", limit = 2)
                if (kv.size == 2) {
                    val key = kv[0].trim()
                    val value = kv[1].trim()
                    if (key.isNotEmpty()) {
                        result[key] = value
                    }
                }
            }
            return result
        }

        fun isWgExcludedMetadata(content: String?): Boolean {
            return content != null && parseMetadata(content)[WG_EXCLUDED].equals("true", ignoreCase = true)
        }

        private const val DEFAULT_MAX_INSPECT_ENTRIES = 2048
        private const val DEFAULT_MAX_INSPECT_INFLATED_BYTES = 64L * 1024L * 1024L

        fun inspectBackupArchive(
            inputStream: InputStream,
            maxEntries: Int = DEFAULT_MAX_INSPECT_ENTRIES,
            maxTotalInflatedBytes: Long = DEFAULT_MAX_INSPECT_INFLATED_BYTES
        ): BackupArchiveInspection {
            var wgExcluded = false
            var hasWgConfEntries = false
            var metadataFound = false
            val maxMetadataBytes = 8192
            val buffer = ByteArray(4096)
            var entryCount = 0
            var totalInflatedBytes = 0L
            var limitExceeded = false
            try {
                ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
                    var entry: ZipEntry? = zis.nextEntry
                    while (entry != null) {
                        entryCount++
                        if (entryCount > maxEntries) {
                            Logger.w(
                                Logger.LOG_TAG_BACKUP_RESTORE,
                                "inspectBackupArchive: entry count limit ($maxEntries) exceeded"
                            )
                            break
                        }
                        val baseName = if (!entry.isDirectory) getFileNameFromPath(entry.name) else ""
                        if (!entry.isDirectory && baseName == METADATA_FILENAME) {
                            val out = ByteArrayOutputStream()
                            var metaRead = 0
                            while (true) {
                                val remaining = maxTotalInflatedBytes - totalInflatedBytes
                                if (remaining <= 0L) {
                                    Logger.w(
                                        Logger.LOG_TAG_BACKUP_RESTORE,
                                        "inspectBackupArchive: inflated byte limit ($maxTotalInflatedBytes) exceeded in metadata"
                                    )
                                    limitExceeded = true
                                    break
                                }
                                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                                val read = zis.read(buffer, 0, toRead)
                                if (read == -1) break
                                totalInflatedBytes += read
                                if (metaRead < maxMetadataBytes) {
                                    val keep = minOf(read, maxMetadataBytes - metaRead)
                                    out.write(buffer, 0, keep)
                                    metaRead += keep
                                }
                            }
                            if (limitExceeded) break
                            val text = out.toString(Charsets.UTF_8.name())
                            metadataFound = true
                            wgExcluded = isWgExcludedMetadata(text)
                        } else {
                            if (!entry.isDirectory && baseName.endsWith(".conf", ignoreCase = true)) {
                                hasWgConfEntries = true
                            }
                            // Drain every non-metadata entry (including directory entries with trailing '/')
                            // against totalInflatedBytes instead of letting closeEntry() inflate unboundedly.
                            while (true) {
                                val remaining = maxTotalInflatedBytes - totalInflatedBytes
                                if (remaining <= 0L) {
                                    Logger.w(
                                        Logger.LOG_TAG_BACKUP_RESTORE,
                                        "inspectBackupArchive: inflated byte limit ($maxTotalInflatedBytes) exceeded in ${entry.name}"
                                    )
                                    limitExceeded = true
                                    break
                                }
                                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                                val read = zis.read(buffer, 0, toRead)
                                if (read == -1) break
                                totalInflatedBytes += read
                            }
                            if (limitExceeded) break
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            } catch (e: Exception) {
                Logger.w(Logger.LOG_TAG_BACKUP_RESTORE, "err inspecting backup archive: ${e.message}")
            }
            return BackupArchiveInspection(
                wgExcluded = wgExcluded,
                hasWgConfEntries = hasWgConfEntries,
                metadataFound = metadataFound
            )
        }

        fun serializeWgRestoreManifest(manifest: WgRestoreManifest): String {
            val root = JSONObject()
            root.put("policy", manifest.policy.name)
            root.put("wgExcludedBackup", manifest.wgExcludedBackup)
            root.put("localProxyProvider", manifest.localProxyProvider)
            root.put("localProxyType", manifest.localProxyType)

            val configsArr = JSONArray()
            for (cfg in manifest.configs) {
                val obj = JSONObject()
                obj.put("id", cfg.id)
                obj.put("name", cfg.name)
                obj.put("configPath", cfg.configPath)
                obj.put("serverResponse", cfg.serverResponse)
                obj.put("isActive", cfg.isActive)
                obj.put("isCatchAll", cfg.isCatchAll)
                obj.put("isLockdown", cfg.isLockdown)
                obj.put("oneWireGuard", cfg.oneWireGuard)
                obj.put("useOnlyOnMetered", cfg.useOnlyOnMetered)
                obj.put("isDeletable", cfg.isDeletable)
                obj.put("ssidEnabled", cfg.ssidEnabled)
                obj.put("ssids", cfg.ssids)
                obj.put("modifiedTs", cfg.modifiedTs)
                obj.put("confFileName", cfg.confFileName)
                configsArr.put(obj)
            }
            root.put("configs", configsArr)

            val hopsArr = JSONArray()
            for (hop in manifest.hops) {
                val obj = JSONObject()
                obj.put("src", hop.src)
                obj.put("hop", hop.hop)
                obj.put("isActive", hop.isActive)
                obj.put("status", hop.status)
                hopsArr.put(obj)
            }
            root.put("hops", hopsArr)

            val appMappingsArr = JSONArray()
            for (mapping in manifest.appMappings) {
                val obj = JSONObject()
                obj.put("uid", mapping.uid)
                obj.put("packageName", mapping.packageName)
                obj.put("proxyId", mapping.proxyId)
                obj.put("appName", mapping.appName)
                obj.put("proxyName", mapping.proxyName)
                obj.put("isActive", mapping.isActive)
                appMappingsArr.put(obj)
            }
            root.put("appMappings", appMappingsArr)

            return root.toString()
        }

        fun parseWgRestoreManifest(json: String): WgRestoreManifest? {
            if (json.isBlank()) return null
            return try {
                val root = JSONObject(json)
                if (!root.has("policy") || root.isNull("policy")) return null
                val rawPolicy = root.optString("policy", "").trim()
                if (rawPolicy.isEmpty()) return null
                val policy = WgRestorePolicy.entries.firstOrNull { it.name == rawPolicy } ?: return null
                val wgExcludedBackup = root.optBoolean("wgExcludedBackup", false)
                val localProxyProvider = root.optString("localProxyProvider", "")
                val localProxyType = root.optString("localProxyType", "")

                val configs = mutableListOf<PreservedWgConfig>()
                val configsArr = root.optJSONArray("configs")
                if (configsArr != null) {
                    for (i in 0 until configsArr.length()) {
                        val obj = configsArr.optJSONObject(i) ?: continue
                        configs.add(
                            PreservedWgConfig(
                                id = obj.optInt("id"),
                                name = obj.optString("name", ""),
                                configPath = obj.optString("configPath", ""),
                                serverResponse = obj.optString("serverResponse", ""),
                                isActive = obj.optBoolean("isActive", false),
                                isCatchAll = obj.optBoolean("isCatchAll", false),
                                isLockdown = obj.optBoolean("isLockdown", false),
                                oneWireGuard = obj.optBoolean("oneWireGuard", false),
                                useOnlyOnMetered = obj.optBoolean("useOnlyOnMetered", false),
                                isDeletable = obj.optBoolean("isDeletable", true),
                                ssidEnabled = obj.optBoolean("ssidEnabled", false),
                                ssids = obj.optString("ssids", ""),
                                modifiedTs = obj.optLong("modifiedTs", 0L),
                                confFileName = obj.optString("confFileName", "")
                            )
                        )
                    }
                }

                val hops = mutableListOf<PreservedWgHop>()
                val hopsArr = root.optJSONArray("hops")
                if (hopsArr != null) {
                    for (i in 0 until hopsArr.length()) {
                        val obj = hopsArr.optJSONObject(i) ?: continue
                        hops.add(
                            PreservedWgHop(
                                src = obj.optString("src", ""),
                                hop = obj.optString("hop", ""),
                                isActive = obj.optBoolean("isActive", false),
                                status = obj.optString("status", "")
                            )
                        )
                    }
                }

                val appMappings = mutableListOf<PreservedProxyAppMapping>()
                val appMappingsArr = root.optJSONArray("appMappings")
                if (appMappingsArr != null) {
                    for (i in 0 until appMappingsArr.length()) {
                        val obj = appMappingsArr.optJSONObject(i) ?: continue
                        appMappings.add(
                            PreservedProxyAppMapping(
                                uid = obj.optInt("uid"),
                                packageName = obj.optString("packageName", ""),
                                proxyId = obj.optString("proxyId", ""),
                                appName = obj.optString("appName", ""),
                                proxyName = obj.optString("proxyName", ""),
                                isActive = obj.optBoolean("isActive", false)
                            )
                        )
                    }
                }

                WgRestoreManifest(
                    policy = policy,
                    wgExcludedBackup = wgExcludedBackup,
                    localProxyProvider = localProxyProvider,
                    localProxyType = localProxyType,
                    configs = configs,
                    hops = hops,
                    appMappings = appMappings
                )
            } catch (e: Exception) {
                Logger.w(Logger.LOG_TAG_BACKUP_RESTORE, "err parsing wg restore manifest: ${e.message}")
                null
            }
        }
    }
}
