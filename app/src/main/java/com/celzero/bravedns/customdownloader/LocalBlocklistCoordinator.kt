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
package com.celzero.bravedns.customdownloader

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_DOWNLOAD
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.celzero.bravedns.R
import com.celzero.bravedns.RethinkDnsApplication.Companion.DEBUG
import com.celzero.bravedns.backup.BackupHelper
import com.celzero.bravedns.customdownloader.RetrofitManager.Companion.getBlocklistBaseBuilder
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.download.BlocklistDownloadHelper
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Constants.Companion.INIT_TIME_MS
import com.celzero.bravedns.util.Constants.Companion.LOCAL_BLOCKLIST_DOWNLOAD_FOLDER_NAME
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.blocklistDownloadBasePath
import com.celzero.bravedns.util.Utilities.calculateMd5
import com.celzero.bravedns.util.Utilities.getTagValueFromJson
import com.celzero.bravedns.util.Utilities.tempDownloadBasePath
import com.celzero.bravedns.util.notifySafely
import okhttp3.ResponseBody
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class LocalBlocklistCoordinator(val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams), KoinComponent {

    val persistentState by inject<PersistentState>()
    val appConfig by inject<AppConfig>()
    private val downloadStatuses: ConcurrentHashMap<Long, DownloadStatus> = ConcurrentHashMap()

    // download request status
    enum class DownloadStatus {
        FAILED,
        RUNNING,
        SUCCESSFUL
    }

    private lateinit var builder: NotificationCompat.Builder

    companion object {
        private val BLOCKLIST_DOWNLOAD_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(40)
        const val CUSTOM_DOWNLOAD = "CUSTOM_DOWNLOAD_WORKER_LOCAL"
        const val KEY_ENABLE_ON_SUCCESS = "enableOnSuccess"

        private const val DOWNLOAD_NOTIFICATION_TAG = "DOWNLOAD_ALERTS"
        private const val DOWNLOAD_NOTIFICATION_ID = 110
        private const val MAX_RETRY_COUNT = 3

        // Buffer sizes for file download
        private const val BUFFERED_INPUT_STREAM_SIZE = 8192 // 8KB
        private const val BYTE_BUFFER_SIZE = 4096 // 4KB

        // Progress update intervals
        private const val PROGRESS_UPDATE_INTERVAL_MS = 1000 // 1 second

        // Byte conversion constants
        private const val BYTES_PER_MB = 1048576.0 // 1024 * 1024

        // Notification progress constants
        private const val NOTIFICATION_PROGRESS_MAX = 100
    }

    override suspend fun doWork(): Result {
        Logger.d(LOG_TAG_DOWNLOAD, "Local blocklist download started")
        try {
            val startTime = inputData.getLong("workerStartTime", 0)
            val timestamp = inputData.getLong("blocklistTimestamp", 0)
            val enableOnSuccess = inputData.getBoolean(KEY_ENABLE_ON_SUCCESS, true)

            if (runAttemptCount > MAX_RETRY_COUNT) {
                val msg = context.getString(R.string.download_err_internal)
                Logger.w(LOG_TAG_DOWNLOAD, "Max retries reached: $runAttemptCount")
                persistentState.lastDownloadFailureReason = msg
                return Result.failure()
            }

            if (SystemClock.elapsedRealtime() - startTime > BLOCKLIST_DOWNLOAD_TIMEOUT_MS) {
                val msg = context.getString(R.string.download_err_network)
                Logger.w(LOG_TAG_DOWNLOAD, "Timeout reached")
                persistentState.lastDownloadFailureReason = msg
                return Result.failure()
            }

            return when (processDownload(timestamp, enableOnSuccess)) {
                false -> {
                    if (isDownloadCancelled()) {
                        Logger.i(LOG_TAG_DOWNLOAD, "Local blocklist download cancelled")
                        notifyDownloadCancelled(context)
                    } else {
                        Logger.i(LOG_TAG_DOWNLOAD, "Local blocklist download failed")
                    }
                    Result.failure()
                }
                true -> {
                    // Persistence was already committed atomically inside readJson()'s
                    // blocklist write-exclusion lock.
                    Logger.i(LOG_TAG_DOWNLOAD, "Local blocklist download success, ts: $timestamp")
                    VpnController.setRDNS()
                    RethinkBlocklistManager.reconcileLocalBlocklistState(persistentState)
                    Result.success()
                }
            }
        } catch (ex: CancellationException) {
            Logger.e(
                LOG_TAG_DOWNLOAD,
                "Local blocklist download, received cancellation exception: ${ex.message}",
                ex
            )
            notifyDownloadCancelled(context)
        } catch (ex: Exception) {
            val msg = context.getString(R.string.download_err_internal)
            Logger.e(LOG_TAG_DOWNLOAD, msg, ex)
            persistentState.lastDownloadFailureReason = msg
            notifyDownloadFailure(context)
        } finally {
            clear(inputData.getLong("blocklistTimestamp", 0))
        }
        return Result.failure()
    }

    private suspend fun processDownload(timestamp: Long, enableOnSuccess: Boolean): Boolean {
        // create a temp folder to download, format (timestamp ==> -timestamp)
        val file = makeTempDownloadDir(timestamp)

        if (file == null) {
            val msg = context.getString(R.string.download_err_storage)
            Logger.e(LOG_TAG_DOWNLOAD, "Error creating temp folder")
            persistentState.lastDownloadFailureReason = msg
            return false
        }

        val totalFiles = Constants.ONDEVICE_BLOCKLISTS_IN_APP.size
        Constants.ONDEVICE_BLOCKLISTS_IN_APP.forEachIndexed { index, onDeviceBlocklistsMetadata ->
            val id = generateCustomDownloadId()

            downloadStatuses[id] = DownloadStatus.RUNNING
            val filePath = file.absolutePath + onDeviceBlocklistsMetadata.filename

            Logger.i(
                LOG_TAG_DOWNLOAD,
                "Downloading file: ${onDeviceBlocklistsMetadata.filename}, url: ${onDeviceBlocklistsMetadata.url}, id: $id"
            )

            if (isDownloadCancelled()) {
                Logger.i(LOG_TAG_DOWNLOAD, "Download cancelled, id: $id")
                return false
            }

            // Overall progress = (completed files) / total
            val initialProgress = (index * 100 / totalFiles)
            setProgress(workDataOf("progress" to initialProgress))
            // keep the notification's progress bar in sync at file boundaries too, so it
            // doesn't sit frozen at the previous file's percentage while the next file's
            // download connection is still being established
            updateProgress(context, initialProgress)

            when (startFileDownload(context, onDeviceBlocklistsMetadata.url, filePath, index, totalFiles)) {
                true -> {
                    Logger.i(LOG_TAG_DOWNLOAD, "Download successful for id: $id")
                    downloadStatuses[id] = DownloadStatus.SUCCESSFUL
                }
                false -> {
                    val msg = context.getString(R.string.download_err_network)
                    Logger.e(LOG_TAG_DOWNLOAD, "Download failed for ${onDeviceBlocklistsMetadata.filename}")
                    persistentState.lastDownloadFailureReason = msg
                    downloadStatuses[id] = DownloadStatus.FAILED
                    return false
                }
            }
        }

        // final progress before processing
        setProgress(workDataOf("progress" to 100))
        updateProgress(context, 100)

        // transition to processing
        setProgress(workDataOf("processing" to true))
        notifyProcessing(context)

        // check if all the files are downloaded, as of now the check if for only number of files
        // downloaded. TODO: Later add checksum matching as well
        if (!isDownloadComplete(file)) {
            val msg = context.getString(R.string.download_err_validation)
            Logger.e(LOG_TAG_DOWNLOAD, "Verification failed (files missing)")
            persistentState.lastDownloadFailureReason = msg
            notifyDownloadFailure(context)
            return false
        }

        if (isDownloadCancelled()) return false

        if (!moveLocalBlocklistFiles(context, timestamp)) {
            val msg = context.getString(R.string.download_err_storage)
            Logger.e(LOG_TAG_DOWNLOAD, "Error moving downloaded files")
            persistentState.lastDownloadFailureReason = msg
            notifyDownloadFailure(context)
            return false
        }

        if (isDownloadCancelled()) return false

        if (!isLocalBlocklistDownloadValid(context, timestamp)) {
            val msg = context.getString(R.string.download_err_validation)
            Logger.e(LOG_TAG_DOWNLOAD, "Verification failed (checksum mismatch)")
            persistentState.lastDownloadFailureReason = msg
            notifyDownloadFailure(context)
            return false
        }

        if (isDownloadCancelled()) return false

        val result = updateTagsToDb(timestamp, enableOnSuccess)
        if (!result) {
            val msg = context.getString(R.string.download_err_internal)
            Logger.e(LOG_TAG_DOWNLOAD, "Database update failed")
            persistentState.lastDownloadFailureReason = msg
            notifyDownloadFailure(context)
            return false
        }

        notifyDownloadSuccess(context)
        return true
    }

    private fun isDownloadCancelled(): Boolean {
        // return if the download is cancelled by the user
        // sometimes the worker cancellation is not received as exception
        Logger.i(LOG_TAG_DOWNLOAD, "Download cancel check, isStopped? $isStopped")
        return isStopped
    }

    private fun generateCustomDownloadId(): Long {
        val id = persistentState.customDownloaderLastGeneratedId + 1
        persistentState.customDownloaderLastGeneratedId = id
        return id
    }

    private fun makeTempDownloadDir(timestamp: Long): File? {
        try {
            val file =
                File(tempDownloadBasePath(context, LOCAL_BLOCKLIST_DOWNLOAD_FOLDER_NAME, timestamp))
            if (!file.exists()) {
                file.mkdirs()
            }
            return file
        } catch (ex: IOException) {
            Logger.e(LOG_TAG_DOWNLOAD, "Error creating temp folder $timestamp, ${ex.message}", ex)
        }
        return null
    }

    private suspend fun startFileDownload(
        context: Context,
        urlPath: String,
        filePath: String,
        fileIndex: Int,
        totalFiles: Int,
        retryCount: Int = 0
    ): Boolean {

        try {
            // create okhttp client with base url
            val retrofit =
                getBlocklistBaseBuilder(persistentState.routeRethinkInRethink).build().create(IBlocklistDownload::class.java)
            Logger.i(LOG_TAG_DOWNLOAD, "Downloading file: $filePath, urlPath: $urlPath")
            val response = retrofit.downloadLocalBlocklistFile(urlPath, persistentState.appVersion, "")
            if (response?.isSuccessful == true) {
                return downloadFile(context, response.body(), filePath, fileIndex, totalFiles)
            } else {
                Logger.e(
                    LOG_TAG_DOWNLOAD,
                    "Error in startFileDownload: ${response?.message()}, code: ${response?.code()}"
                )
            }
        } catch (e: CancellationException) {
            // never swallow cooperative cancellation; rethrow so WorkManager marks the
            // worker CANCELLED instead of mislabelling it as a network failure
            throw e
        } catch (e: Exception) {
            Logger.e(LOG_TAG_DOWNLOAD, "Error in startFileDownload: ${e.message}", e)
        }
        return if (isRetryRequired(retryCount)) {
            Logger.i(LOG_TAG_DOWNLOAD, "retrying download($urlPath) $filePath, count: $retryCount")
            startFileDownload(context, urlPath, filePath, fileIndex, totalFiles, retryCount + 1)
        } else {
            Logger.i(LOG_TAG_DOWNLOAD, "download failed for $filePath, retry: $retryCount")
            false
        }
    }

    private fun isRetryRequired(retryCount: Int): Boolean {
        Logger.i(LOG_TAG_DOWNLOAD, "Retry count: $retryCount")
        return retryCount < MAX_RETRY_COUNT
    }

    private suspend fun downloadFile(context: Context, body: ResponseBody?, fileName: String, fileIndex: Int, totalFiles: Int): Boolean {
        if (body == null) {
            return false
        }

        showNotification(context)
        var input: InputStream? = null
        var output: OutputStream? = null
        try {
            val outputFile = File(fileName)
            output = FileOutputStream(outputFile)
            // below code will download the code with additional calculation of
            // file size and download percentage
            var bytesRead: Int
            val contentLength = body.contentLength()
            val expectedMB: Double = if (contentLength > 0) contentLength / BYTES_PER_MB else 0.0
            var downloadedMB = 0.0
            input = BufferedInputStream(body.byteStream(), BUFFERED_INPUT_STREAM_SIZE)
            val startMs = SystemClock.elapsedRealtime()
            var progressJumpsMs = PROGRESS_UPDATE_INTERVAL_MS
            val buf = ByteArray(BYTE_BUFFER_SIZE)
            while (input.read(buf).also { bytesRead = it } != -1) {
                val elapsedMs = SystemClock.elapsedRealtime() - startMs
                downloadedMB += bytesToMB(bytesRead)

                val fileProgress =
                    if (expectedMB <= 0.0) 0
                    else (downloadedMB * 100 / expectedMB).toInt().coerceIn(0, 100)

                // Overall progress = (completed files + fraction of current file) / total
                val overallProgress = (((fileIndex.toDouble() * 100) + fileProgress) / totalFiles).toInt()

                if (elapsedMs >= progressJumpsMs) {
                    // notification must reflect the overall (all-files) progress, not just
                    // the current file's, otherwise the progress bar/percentage resets back
                    // towards 0% every time a new file starts downloading
                    updateProgress(context, overallProgress)
                    setProgress(workDataOf("progress" to overallProgress))
                    // increase the next update duration linearly by another sec; ie,
                    // update in the intervals of once every [1, 2, 3, 4, ...] secs
                    progressJumpsMs += PROGRESS_UPDATE_INTERVAL_MS
                }
                output.write(buf, 0, bytesRead)
            }
            output.flush()
            Logger.i(LOG_TAG_DOWNLOAD, "$fileName > ${downloadedMB}MB downloaded")
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(LOG_TAG_DOWNLOAD, "$fileName download err: ${e.message}", e)
        } finally {
            output?.close()
            input?.close()
        }
        return false
    }

    private fun bytesToMB(sz: Int): Double {
        return sz.toDouble() / BYTES_PER_MB
    }

    private fun isDownloadComplete(dir: File): Boolean {
        var result = false
        var total: Int? = 0
        try {
            Logger.d(LOG_TAG_DOWNLOAD, "Local block list validation: ${dir.absolutePath}")

            total =
                if (dir.isDirectory) {
                    dir.list()?.count()
                } else {
                    0
                }
            result = Constants.ONDEVICE_BLOCKLISTS_IN_APP.count() == total
        } catch (e: Exception) {
            Logger.w(LOG_TAG_DOWNLOAD, "Local block list validation failed: ${e.message}", e)
        }

        Logger.d(
            LOG_TAG_DOWNLOAD,
            "Valid on-device blocklist in folder (${dir.name}) download? $result, files: $total, dir? ${dir.isDirectory}"
        )
        return result
    }

    // move the files from temp location to actual location (folder name with timestamp)
    private fun moveLocalBlocklistFiles(context: Context, timestamp: Long): Boolean {
        try {
            val from =
                File(tempDownloadBasePath(context, LOCAL_BLOCKLIST_DOWNLOAD_FOLDER_NAME, timestamp))

            if (!from.isDirectory) {
                Logger.i(LOG_TAG_DOWNLOAD, "Invalid from: ${from.name} dir")
                return false
            }

            val to =
                File(
                    blocklistDownloadBasePath(
                        context,
                        LOCAL_BLOCKLIST_DOWNLOAD_FOLDER_NAME,
                        timestamp
                    )
                )
            if (!to.exists()) {
                to.mkdir()
            }

            from.listFiles()?.forEach {
                val dest = File(to.absolutePath + File.separator + it.name)
                val result = it.copyTo(dest, true)
                if (!result.isFile) {
                    Logger.d(LOG_TAG_DOWNLOAD, "Copy failed from ${it.path} to ${dest.path}")
                    return false
                }
            }

            Logger.d(LOG_TAG_DOWNLOAD, "Copied file from ${from.path} to ${to.path}")
            return true
        } catch (e: Exception) {
            Logger.e(LOG_TAG_DOWNLOAD, "err copying files to local blocklist folder", e)
        }
        return false
    }

    private fun isLocalBlocklistDownloadValid(context: Context, timestamp: Long): Boolean {
        try {
            val path: String =
                blocklistDownloadBasePath(context, LOCAL_BLOCKLIST_DOWNLOAD_FOLDER_NAME, timestamp)
            val tdmd5 = calculateMd5(path + Constants.ONDEVICE_BLOCKLIST_FILE_TD)
            val rdmd5 = calculateMd5(path + Constants.ONDEVICE_BLOCKLIST_FILE_RD)
            val remoteTdmd5 =
                getTagValueFromJson(path + Constants.ONDEVICE_BLOCKLIST_FILE_BASIC_CONFIG, "tdmd5")
            val remoteRdmd5 =
                getTagValueFromJson(path + Constants.ONDEVICE_BLOCKLIST_FILE_BASIC_CONFIG, "rdmd5")
            Logger.d(
                LOG_TAG_DOWNLOAD,
                "tdmd5: $tdmd5, rdmd5: $rdmd5, remotetd: $remoteTdmd5, remoterd: $remoteRdmd5"
            )
            val isDownloadValid = tdmd5 == remoteTdmd5 && rdmd5 == remoteRdmd5
            Logger.i(LOG_TAG_DOWNLOAD, "AppDownloadManager isDownloadValid? $isDownloadValid")
            return isDownloadValid
        } catch (e: Exception) {
            Logger.e(
                LOG_TAG_DOWNLOAD,
                "AppDownloadManager isDownloadValid exception: ${e.message}",
                e
            )
        }
        return false
    }

    private suspend fun updateTagsToDb(timestamp: Long, enableOnSuccess: Boolean): Boolean {
        // write the file tag json file into database and commit persistence prefs under the same
        // restore write-exclusion lock so a concurrent restore swap cannot be overwritten
        return RethinkBlocklistManager.readJson(
            context,
            RethinkBlocklistManager.DownloadType.LOCAL,
            timestamp
        ) {
            val pendingEnable = persistentState.pendingEnableLocalBlocklistOnDownload
            updatePersistenceOnCopySuccess(timestamp, enableOnSuccess || pendingEnable)
            if (pendingEnable) {
                persistentState.pendingEnableLocalBlocklistOnDownload = false
            }
        }
    }

    private fun getBuilder(context: Context): NotificationCompat.Builder {
        if (this::builder.isInitialized) {
            return builder
        }

        if (Utilities.isAtleastO()) {
            val name: CharSequence = context.getString(R.string.notif_channel_download)
            val description = context.resources.getString(R.string.notif_channed_desc_download)
            val importance = NotificationManager.IMPORTANCE_HIGH
            val channel = NotificationChannel(DOWNLOAD_NOTIFICATION_TAG, name, importance)
            channel.description = description
            getNotificationManager(context).createNotificationChannel(channel)
        }

        builder = NotificationCompat.Builder(context, DOWNLOAD_NOTIFICATION_TAG)
        val contentText = context.getString(R.string.notif_download_content_text)
        val contentTitle = context.getString(R.string.notif_download_content_title)

        builder
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setContentTitle(contentTitle)
            .setContentIntent(getPendingIntent(context))
            .setContentText(contentText)
        builder.setProgress(NOTIFICATION_PROGRESS_MAX, 0, false)
        builder.setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
        builder.color =
            ContextCompat.getColor(context, UIUtils.getAccentColor(persistentState.theme))

        // Secret notifications are not shown on the lock screen.  No need for this app to show
        // there.
        // Only available in API >= 21
        builder.setVisibility(NotificationCompat.VISIBILITY_SECRET)

        // If true, silences this instance of the notification, regardless of the sounds or
        // vibrations set on the notification or notification channel.
        builder.setSilent(true)
        builder.setAutoCancel(false)
        return builder
    }

    private fun getNotificationManager(context: Context): NotificationManager {
        return context.getSystemService(VpnService.NOTIFICATION_SERVICE) as NotificationManager
    }

    private fun getPendingIntent(context: Context): PendingIntent {
        return Utilities.getActivityPendingIntent(
            context,
            Utilities.getMainActivityIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            mutable = false
        )
    }

    private fun showNotification(context: Context) {
        getNotificationManager(context)
            .notifySafely(
                DOWNLOAD_NOTIFICATION_TAG,
                DOWNLOAD_NOTIFICATION_ID,
                getBuilder(context).build()
            )
    }

    private fun updateProgress(context: Context, progress: Int) {
        val builder = getBuilder(context)
        // clamp defensively: rounding in the overall-progress computation could otherwise
        // push this a hair past 100 on the last tick of the last file
        val cur = progress.coerceIn(0, NOTIFICATION_PROGRESS_MAX)
        val forever = cur <= 0
        val max = if (forever) 0 else NOTIFICATION_PROGRESS_MAX
        // surface the percentage as text as well, since the progress bar alone isn't a
        // reliable indicator of percent-complete across all devices/launchers
        val contentText = context.getString(R.string.notif_download_progress_content, cur)
        builder
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
        builder.setProgress(max, cur, forever)
        getNotificationManager(context)
            .notifySafely(DOWNLOAD_NOTIFICATION_TAG, DOWNLOAD_NOTIFICATION_ID, builder.build())
    }

    private fun notifyProcessing(context: Context) {
        val builder = getBuilder(context)
        val contentText = context.getString(R.string.notif_download_processing_content)
        builder
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
        // indeterminate spinner while files are being verified/validated
        builder.setProgress(0, 0, true)
        getNotificationManager(context)
            .notifySafely(DOWNLOAD_NOTIFICATION_TAG, DOWNLOAD_NOTIFICATION_ID, builder.build())
    }

    private fun notifyDownloadFailure(context: Context) {
        val builder = getBuilder(context)
        val contentText = context.getString(R.string.notif_download_failure_content)
        val contentTitle = context.getString(R.string.notif_download_content_title)

        builder
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setContentTitle(contentTitle)
            .setContentIntent(getPendingIntent(context))
            .setContentText(contentText)
        builder.setProgress(0, 0, false)
        builder.setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
        getNotificationManager(context)
            .notifySafely(DOWNLOAD_NOTIFICATION_TAG, DOWNLOAD_NOTIFICATION_ID, builder.build())
    }

    private fun notifyDownloadSuccess(context: Context) {
        val builder = getBuilder(context)
        val contentText = context.getString(R.string.notif_download_success_content)
        val contentTitle = context.getString(R.string.notif_download_content_title)

        builder
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setContentTitle(contentTitle)
            .setContentIntent(getPendingIntent(context))
            .setContentText(contentText)
        builder.setProgress(0, 0, false)
        builder.setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
        getNotificationManager(context)
            .notifySafely(DOWNLOAD_NOTIFICATION_TAG, DOWNLOAD_NOTIFICATION_ID, builder.build())
    }

    private fun notifyDownloadCancelled(context: Context) {
        val builder = getBuilder(context)
        val contentText = context.getString(R.string.notif_download_cancel_content)
        val contentTitle = context.getString(R.string.notif_download_content_title)

        builder
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setContentTitle(contentTitle)
            .setContentIntent(getPendingIntent(context))
            .setContentText(contentText)
        builder.setProgress(0, 0, false)
        builder.setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
        getNotificationManager(context)
            .notifySafely(DOWNLOAD_NOTIFICATION_TAG, DOWNLOAD_NOTIFICATION_ID, builder.build())
    }

    private fun clear(timestamp: Long) {
        downloadStatuses.clear()
        if (
            persistentState.pendingEnableLocalBlocklistOnDownload &&
            !BackupHelper.isRestoreDbSwapInProgress &&
            !BackupHelper.isRestoreRestartPending
        ) {
            persistentState.pendingEnableLocalBlocklistOnDownload = false
        }
        // deleteBlocklistResidue() is a no-op when localBlocklistTimestamp is still
        // INIT_TIME_MS (ie, no download has ever succeeded). That guard would otherwise
        // leave this attempt's own temp dir (tempDownloadBasePath, "-timestamp") behind
        // forever on a first-ever failed download, so always delete it explicitly here.
        if (timestamp > INIT_TIME_MS) {
            Utilities.deleteRecursive(
                File(tempDownloadBasePath(context, LOCAL_BLOCKLIST_DOWNLOAD_FOLDER_NAME, timestamp))
            )
        }
        BlocklistDownloadHelper.deleteBlocklistResidue(
            context,
            LOCAL_BLOCKLIST_DOWNLOAD_FOLDER_NAME,
            persistentState.localBlocklistTimestamp
        )
    }

    private fun updatePersistenceOnCopySuccess(timestamp: Long, enableOnSuccess: Boolean) {
        persistentState.localBlocklistTimestamp = timestamp
        if (enableOnSuccess) {
            persistentState.blocklistEnabled = true
        }
        // reset updatable time stamp
        persistentState.newestLocalBlocklistTimestamp = INIT_TIME_MS
    }
}
