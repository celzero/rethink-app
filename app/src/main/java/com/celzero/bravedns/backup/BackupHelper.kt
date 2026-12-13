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
import android.net.Uri
import android.provider.OpenableColumns
import androidx.work.WorkManager
import com.celzero.bravedns.R
import com.celzero.bravedns.database.AppDatabase
import com.celzero.bravedns.service.VpnController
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

data class WgRestoreManifest(
    val policy: WgRestorePolicy,
    val wgExcludedBackup: Boolean,
    val localProxyProvider: String,
    val localProxyType: String,
    val configs: List<PreservedWgConfig>,
    val hops: List<PreservedWgHop>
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

        // wireguard dir to backup the wireguard configs
        const val BACKUP_WG_DIR = "wireguard"

        // while restoring the wireguard config, the temp dir to store the wireguard config
        const val TEMP_WG_DIR = "temp_wireguard"

        // wireguard backup opt-out and restore policy constants
        const val DATA_BUILDER_INCLUDE_WG = "includeWireGuard"
        const val DATA_BUILDER_WG_RESTORE_POLICY = "wgRestorePolicy"
        const val WG_EXCLUDED = "wgExcluded"
        const val TEMP_WG_PRESERVE_DIR = "temp_wireguard_preserve"
        const val WG_RESTORE_MANIFEST_FILE = "wg_restore_manifest.json"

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
                WorkManager.getInstance(context)
                    .getWorkInfosForUniqueWork(BACKUP_RESTORE_WORK_NAME)
                    .get()
                    .any { !it.state.isFinished }
            } catch (e: Exception) {
                Logger.w(Logger.LOG_TAG_BACKUP_RESTORE, "err querying unique work: ${e.message}")
                false
            }
        }

        fun deleteResidue(backupFile: File) {
            if (backupFile.exists()) {
                backupFile.delete()
            }
        }

        fun unzip(inputStream: InputStream?, path: String): Boolean {
            if (inputStream == null) return false
            val targetDir = File(path).canonicalFile
            val targetDirPrefix = targetDir.path + File.separator
            var filesExtracted = 0
            val buffer = ByteArray(8192)
            var zis: ZipInputStream? = null
            try {
                zis = ZipInputStream(BufferedInputStream(inputStream))
                var ze: ZipEntry? = zis.nextEntry
                while (ze != null) {
                    val outFile = File(targetDir, ze.name).canonicalFile
                    if (!outFile.path.startsWith(targetDirPrefix) && outFile != targetDir) {
                        Logger.e(
                            Logger.LOG_TAG_BACKUP_RESTORE,
                            "zip-slip entry rejected: ${ze.name}"
                        )
                        return false
                    }
                    if (ze.isDirectory) {
                        outFile.mkdirs()
                        zis.closeEntry()
                        ze = zis.nextEntry
                        continue
                    }
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fout ->
                        var count: Int
                        while (zis.read(buffer).also { count = it } != -1) {
                            fout.write(buffer, 0, count)
                        }
                    }
                    filesExtracted++
                    zis.closeEntry()
                    ze = zis.nextEntry
                }
            } catch (e: Exception) {
                Logger.e(Logger.LOG_TAG_BACKUP_RESTORE, "error unzipping backup: ${e.message}", e)
                return false
            } finally {
                zis?.close()
            }
            return filesExtracted > 0
        }

        fun getFileNameFromPath(file: String): String {
            return File(file).name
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

        fun inspectBackupArchive(inputStream: InputStream): BackupArchiveInspection {
            var wgExcluded = false
            var hasWgConfEntries = false
            var metadataFound = false
            val maxMetadataBytes = 8192
            val buffer = ByteArray(1024)
            try {
                ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
                    var entry: ZipEntry? = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val baseName = getFileNameFromPath(entry.name)
                            if (baseName == METADATA_FILENAME) {
                                val out = ByteArrayOutputStream()
                                var totalRead = 0
                                while (totalRead < maxMetadataBytes) {
                                    val toRead = minOf(buffer.size, maxMetadataBytes - totalRead)
                                    val read = zis.read(buffer, 0, toRead)
                                    if (read == -1) break
                                    out.write(buffer, 0, read)
                                    totalRead += read
                                }
                                val text = out.toString(Charsets.UTF_8.name())
                                metadataFound = true
                                wgExcluded = isWgExcludedMetadata(text)
                            } else if (baseName.endsWith(".conf", ignoreCase = true)) {
                                hasWgConfEntries = true
                            }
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

            return root.toString()
        }

        fun parseWgRestoreManifest(json: String): WgRestoreManifest? {
            if (json.isBlank()) return null
            return try {
                val root = JSONObject(json)
                val policy = WgRestorePolicy.fromName(root.optString("policy", null))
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

                WgRestoreManifest(
                    policy = policy,
                    wgExcludedBackup = wgExcludedBackup,
                    localProxyProvider = localProxyProvider,
                    localProxyType = localProxyType,
                    configs = configs,
                    hops = hops
                )
            } catch (e: Exception) {
                Logger.w(Logger.LOG_TAG_BACKUP_RESTORE, "err parsing wg restore manifest: ${e.message}")
                null
            }
        }
    }
}
