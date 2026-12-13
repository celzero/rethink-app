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
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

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
            return file.substring(file.lastIndexOf("/") + 1)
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
    }
}
