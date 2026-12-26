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

import kotlinx.coroutines.CancellationException
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.annotation.VisibleForTesting
import androidx.core.net.toUri
import androidx.preference.PreferenceManager
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.celzero.bravedns.backup.BackupHelper.Companion.BACKUP_WG_DIR
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_RESTORE_PATH
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_RESTORE_URI
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_WG_RESTORE_POLICY
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_ERROR_REASON
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_LOGS_SKIPPED
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_APP_DB_MIGRATION_FAILED
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_CORRUPT_APP_DB
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_DB_SWAP_FAILED
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_INVALID_INPUT
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_MISSING_APP_DB
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_NEWER_BACKUP
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_PREFS_FAILED
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_STORAGE_FULL
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_UNKNOWN
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_UNSUPPORTED_VERSION
import com.celzero.bravedns.backup.BackupHelper.Companion.ERR_UNZIP_FAILED
import com.celzero.bravedns.backup.BackupHelper.Companion.METADATA_FILENAME
import com.celzero.bravedns.backup.BackupHelper.Companion.PREF_PENDING_POST_RESTORE
import com.celzero.bravedns.backup.BackupHelper.Companion.SHARED_PREFS_BACKUP_FILE_NAME
import com.celzero.bravedns.backup.BackupHelper.Companion.TEMP_WG_DIR
import com.celzero.bravedns.backup.BackupHelper.Companion.VERSION
import com.celzero.bravedns.backup.BackupHelper.Companion.WG_RESTORE_MANIFEST_FILE
import com.celzero.bravedns.backup.BackupHelper.Companion.getTempDir
import com.celzero.bravedns.backup.BackupHelper.Companion.getWgPreserveDir
import com.celzero.bravedns.backup.BackupHelper.Companion.isStorageFullError
import com.celzero.bravedns.backup.BackupHelper.Companion.isWgExcludedMetadata
import com.celzero.bravedns.backup.BackupHelper.Companion.serializeWgRestoreManifest
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.backup.BackupHelper.Companion.unzip
import com.celzero.bravedns.database.AppDatabase
import com.celzero.bravedns.database.LogDatabase
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2
import com.celzero.bravedns.service.EncryptedFileManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardConfigFileManager
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.util.Constants.Companion.RPN_PROXY_FOLDER_NAME
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_BACKUP_RESTORE
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.deleteRecursive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InvalidClassException
import java.io.ObjectInputStream
import java.io.ObjectStreamClass

class RestoreAgent(val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    internal var lastErrorReason: String = ERR_UNKNOWN
        private set
    internal var logsSkipped: Boolean = false
        private set
    private var lastProbeOneTimeCount: Int = 0
    private var closedLiveDbsForRestore: Boolean = false

    companion object {
        const val TAG = "RestoreAgent"

        // backups older than this were made before the log database was split out
        // of the main database and cannot be restored
        private const val MIN_SUPPORTED_BACKUP_VERSION = 24

        // sidecar files sqlite may place next to a main database file: WAL + shared
        // memory (WAL mode) and the rollback journal (TRUNCATE/PERSIST journal modes
        // seen on low-RAM devices or some OEM builds)
        private val DB_SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal")

        // file name prefix for the throwaway copies used to rehearse migrations
        private const val PROBE_PREFIX = "restore_probe_"
        private const val ROLLBACK_SUFFIX = ".restore_rollback"
        private const val WIN_STATE_FILE_NAME = "win_state.json"
        private const val WIN_ENTITLEMENT_FILE_NAME = "win_response.json"

        // must match PersistentState.firstTimeLaunch key
        private const val PREF_FIRST_TIME_LAUNCH = "is_first_time_launch"

        private val ALLOWED_PREF_CLASSES = setOf(
            "java.util.HashMap",
            "java.util.LinkedHashMap",
            "java.util.HashSet",
            "java.util.LinkedHashSet",
            "java.util.ArrayList",
            "java.util.AbstractMap",
            "java.util.AbstractSet",
            "java.util.Collections\$UnmodifiableMap",
            "java.util.Collections\$UnmodifiableSet",
            "java.util.Collections\$UnmodifiableCollection",
            "java.util.Collections\$UnmodifiableList",
            "java.util.Collections\$SingletonSet",
            "java.util.Collections\$EmptySet",
            "java.util.Collections\$EmptyMap",
            "java.util.Collections\$EmptyList",
            "java.lang.String",
            "java.lang.Boolean",
            "java.lang.Integer",
            "java.lang.Long",
            "java.lang.Float",
            "java.lang.Double",
            "java.lang.Number",
            "java.lang.Object"
        )

        private class RestrictedPrefsObjectInputStream(input: InputStream) :
            ObjectInputStream(input) {
            override fun resolveClass(desc: ObjectStreamClass): Class<*> {
                val name = desc.name
                if (name !in ALLOWED_PREF_CLASSES) {
                    throw InvalidClassException(name, "Disallowed class in backup preferences")
                }
                return super.resolveClass(desc)
            }
        }

        // device-local prefs that belong to this install/device rather than a backup archive
        internal val DEVICE_LOCAL_PREF_KEYS = setOf(
            "firebase_user_token",
            "firebase_user_token_timestamp",
            "app_test_mode",
            "rpn_state",
            "rpn_internal_storage_migration_version",
            "device_registration_timestamp",
            "last_forced_reconcile_timestamp",
            "iab_empty_subs_first_seen_ts",
            "identity_recovery_attempt_ts",
            "pcap_file_path",
            "pcap_mode",
            "memory_profile_dir_uri",
            "prev_trace_timestamp",
            "last_reported_tombstone_file",
            "tv_self_exemption_done",
            "pcap_start_time",
            "rdns_plus_apply_pending",
            "biometric_auth_time",
            "remote_svc_socks5_user",
            "remote_svc_socks5_password",
            "remote_svc_http_user",
            "remote_svc_http_password"
        )

        /**
         * Reconciles subscription rows after a backup restore.
         *
         * Subscription (SUBS) rows, device-bound RpnProxy rows, and orphan state history are
         * dropped; valid active subscriptions are recreated by Google Play billing reconciliation.
         * One-time (INAPP) rows are preserved for server re-validation.
         */
        suspend fun reconcileSubscriptionEntries(appDb: AppDatabase) {
            reconcileSubscriptionEntriesAndCountOneTime(appDb)
        }

        internal suspend fun reconcileSubscriptionEntriesAndCountOneTime(appDb: AppDatabase): Int? {
            return try {
                val statusDao = appDb.subscriptionStatusDao()
                val historyDao = appDb.subscriptionStateHistoryDao()
                val rpnProxyDao = appDb.rpnProxyDao()
                val restored = statusDao.getAllSubscriptions()
                val oneTimeIds = restored
                    .filter { SubscriptionStateMachineV2.isInAppProduct(it.productId) }
                    .map { it.id }
                    .toSet()

                appDb.withTransaction {
                    restored.filter { it.id !in oneTimeIds }.forEach { sub ->
                        statusDao.deleteById(sub.id)
                        historyDao.deleteHistoryBySubscriptionId(sub.id)
                    }
                    historyDao.deleteOrphans()
                    rpnProxyDao.deleteAll()
                }

                Logger.i(
                    LOG_TAG_BACKUP_RESTORE,
                    "reconciled restored subscription entries: preserved ${oneTimeIds.size} one-time, " +
                        "dropped ${restored.size - oneTimeIds.size} subscription row(s)"
                )
                oneTimeIds.size
            } catch (e: Exception) {
                Logger.crash(
                    LOG_TAG_BACKUP_RESTORE,
                    "err while reconciling subscription entries during restore, reason? ${e.message}",
                    e
                )
                null
            }
        }

        internal fun isBackupablePref(key: String): Boolean {
            return !key.contains("androidx.security", ignoreCase = true) &&
                !key.contains("keyset", ignoreCase = true) &&
                !key.contains("master_key", ignoreCase = true) &&
                key !in DEVICE_LOCAL_PREF_KEYS &&
                key != BackupHelper.PREF_PENDING_POST_RESTORE
        }

        internal fun clearStaleWinFiles(context: Context) {
            val dirs = listOfNotNull(
                File(context.filesDir, RPN_PROXY_FOLDER_NAME),
                context.getExternalFilesDir(RPN_PROXY_FOLDER_NAME)
            )
            dirs.forEach { dir ->
                listOf(WIN_STATE_FILE_NAME, WIN_ENTITLEMENT_FILE_NAME).forEach { name ->
                    val f = File(dir, name)
                    if (f.exists() && !f.delete()) {
                        Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to delete stale RPN file: ${f.path}")
                    }
                }
            }
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        Logger.i(LOG_TAG_BACKUP_RESTORE, "restore worker started, workId? $id, isStopped? $isStopped")
        val restoreUri = inputData.getString(DATA_BUILDER_RESTORE_URI)?.toUri()
        val restorePath = inputData.getString(DATA_BUILDER_RESTORE_PATH)
        val requestedPolicy =
            WgRestorePolicy.fromName(inputData.getString(DATA_BUILDER_WG_RESTORE_POLICY))
        if (restoreUri == null && restorePath == null) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "restore uri and path are null, return failure")
            return@withContext Result.failure(workDataOf(DATA_ERROR_REASON to ERR_INVALID_INPUT))
        }

        Logger.d(
            LOG_TAG_BACKUP_RESTORE,
            "begin restore process with file uri: $restoreUri, path: $restorePath, policy: $requestedPolicy"
        )
        val result = startRestore(restoreUri, restorePath, requestedPolicy)

        Logger.i(
            LOG_TAG_BACKUP_RESTORE,
            "completed restore process, is successful? $result, logsSkipped? $logsSkipped"
        )
        if (result) {
            Result.success(workDataOf(DATA_LOGS_SKIPPED to logsSkipped))
        } else {
            Result.failure(workDataOf(DATA_ERROR_REASON to lastErrorReason))
        }
    }

    private suspend fun startRestore(
        importUri: Uri?,
        importPath: String? = null,
        requestedPolicy: WgRestorePolicy = WgRestorePolicy.REPLACE
    ): Boolean {
        lastErrorReason = ERR_UNKNOWN
        logsSkipped = false
        closedLiveDbsForRestore = false
        // a failed restore must not leave a previously-running tunnel down
        val vpnWasRunning = VpnController.hasTunnel()
        VpnController.stopAwait("bkup", context)
        var restored = false
        try {
            restored = doRestore(importUri, importPath, requestedPolicy)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStorageFullError(e)) {
                lastErrorReason = ERR_STORAGE_FULL
            }
            Logger.crash(
                LOG_TAG_BACKUP_RESTORE,
                "exception during restore process, reason? ${e.message}",
                e
            )
        } finally {
            if (!restored && vpnWasRunning && !closedLiveDbsForRestore) {
                BackupHelper.startVpn(context)
            } else if (!restored && closedLiveDbsForRestore) {
                BackupHelper.isRestoreRestartPending = true
            }
        }
        return restored
    }

    @VisibleForTesting
    internal suspend fun doRestore(
        importUri: Uri?,
        importPath: String?,
        requestedPolicy: WgRestorePolicy = WgRestorePolicy.REPLACE
    ): Boolean {
        lastProbeOneTimeCount = 0
        closedLiveDbsForRestore = false
        val tempDir = getTempDir(context)
        var stagedPreserveDir = false
        var dbSwapAttempted = false
        // clear leftovers of a previously failed restore so a partial unzip of
        // one backup cannot contaminate the next
        deleteRecursive(tempDir)
        if (!tempDir.exists() && !tempDir.mkdirs()) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to create temp dir ${tempDir.path}")
            lastErrorReason = ERR_UNZIP_FAILED
            return false
        }
        Logger.d(LOG_TAG_BACKUP_RESTORE, "restore process, temp file dir: ${tempDir.path}")

        try {
            var unzipped = false
            if (importPath != null) {
                FileInputStream(File(importPath)).use { input ->
                    unzipped = unzip(input, tempDir.path)
                }
            } else {
                context.contentResolver.openInputStream(importUri ?: run {
                    lastErrorReason = ERR_INVALID_INPUT
                    return false
                })?.use { input ->
                    unzipped = unzip(input, tempDir.path)
                }
            }
            if (!unzipped) {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to unzip the backup into ${tempDir.path}")
                lastErrorReason = ERR_UNZIP_FAILED
                return false
            }

            // Parse shared preferences once with restricted class allowlist; reuse for metadata version and commit.
            val parsedPrefs = readAndValidateSharedPreferences(tempDir)

            if (!validateMetadata(tempDir, parsedPrefs)) {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "backup metadata missing or unsupported version")
                return false
            }

            if (parsedPrefs == null) {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to read shared preferences from backup")
                lastErrorReason = ERR_PREFS_FAILED
                return false
            }

            val metaFile = File(tempDir, METADATA_FILENAME)
            val metaText = if (metaFile.exists()) metaFile.readText(Charsets.UTF_8) else null
            val wgExcludedBackup = isWgExcludedMetadata(metaText)
            val effectivePolicy =
                if (wgExcludedBackup) WgRestorePolicy.KEEP_CURRENT else requestedPolicy

            // Hold restoreMutex across Steps 0-4 to close the TOCTOU window against
            // WireguardManager.load() and reconcilePendingRestoreIfNeeded().
            // Lock order is strictly restoreMutex -> blocklistDbMutex (never reversed).
            return WireguardManager.withRestoreLock {
                // 0. Refuse a new restore while a previous post-swap restore manifest is active;
                //    auto-clean provable pre-swap / post-rollback orphan manifests.
                val preserveDir = getWgPreserveDir(context)
                if (!clearOrRejectExistingManifest(preserveDir)) {
                    lastErrorReason = ERR_DB_SWAP_FAILED
                    return@withRestoreLock false
                }

                // 1. Validate database backup verdicts (and reconcile subscription rows on staged probe) before mutating on-disk state
                val usableDatabases = validateDatabaseBackup(tempDir) ?: run {
                    Logger.w(LOG_TAG_BACKUP_RESTORE, "database backup validation failed; aborting restore")
                    return@withRestoreLock false
                }

                // 2. Snapshot local WireGuard state (including wg_restore_manifest.json written atomically)
                //    while live Room database is still open. It remains inactive until swapDatabaseFile
                //    atomically replaces AppDatabase with the _wg_restore_state PENDING-stamped backup DB.
                //    Serialized under WireguardManager.restoreMutex against load()/reconcilePendingRestoreIfNeeded().
                try {
                    stagedPreserveDir = true
                    if (!snapshotLocalWireGuardState(effectivePolicy, wgExcludedBackup)) {
                        Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to snapshot local WireGuard state")
                        if (!File(preserveDir, WG_RESTORE_MANIFEST_FILE).exists()) {
                            deletePreserveDir(preserveDir, "snapshot failure")
                        }
                        return@withRestoreLock false
                    }

                    // 3. Serialize DB close/swap against local-blocklist DB writes so downloads cannot
                    //    touch AppDatabase while it is being closed, swapped, or awaiting restart.
                    val includeLogDb = usableDatabases.any { it.name == LogDatabase.LOGS_DATABASE_NAME }
                    return@withRestoreLock BackupHelper.runRestoreDbCriticalSection {
                        var rollbacks: List<DbRollbackEntry> = emptyList()
                        var dbSwapSucceeded = false
                        var commitCompleted = false
                        try {
                            closedLiveDbsForRestore = true
                            checkpointAndCloseLiveDatabases(includeLogDb = includeLogDb)
                            rollbacks = createDbRollbacks(usableDatabases)
                            if (rollbacks.any { it.existedBefore && it.rollbackFile == null }) {
                                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to create database rollback copies; aborting restore")
                                cleanupDbRollbacks(rollbacks)
                                deletePreserveDir(preserveDir, "createDbRollbacks failure")
                                lastErrorReason = ERR_DB_SWAP_FAILED
                                return@runRestoreDbCriticalSection false
                            }

                            // Re-verify the staged manifest still exists immediately before mutating DBs.
                            if (!File(preserveDir, WG_RESTORE_MANIFEST_FILE).exists()) {
                                Logger.e(
                                    LOG_TAG_BACKUP_RESTORE,
                                    "staged WireGuard restore manifest missing before DB swap; aborting restore"
                                )
                                cleanupDbRollbacks(rollbacks)
                                deletePreserveDir(preserveDir, "missing manifest before DB swap")
                                lastErrorReason = ERR_DB_SWAP_FAILED
                                return@runRestoreDbCriticalSection false
                            }

                            // Stage WireGuard config files before swapping databases so a restart
                            // immediately after DB swap (e.g. MERGE_INACTIVE) always sees them.
                            if (!restoreWireGuardFiles(tempDir, effectivePolicy)) {
                                Logger.w(
                                    LOG_TAG_BACKUP_RESTORE,
                                    "failed to stage wireguard files before DB swap; aborting restore"
                                )
                                cleanupDbRollbacks(rollbacks)
                                deletePreserveDir(preserveDir, "restoreWireGuardFiles failure")
                                deleteRecursive(File(context.filesDir, TEMP_WG_DIR))
                                lastErrorReason = ERR_DB_SWAP_FAILED
                                return@runRestoreDbCriticalSection false
                            }

                            // 4. Atomically swap validated database files (AppDatabase is stamped with
                            //    _wg_restore_state PENDING on its staged copy prior to rename).
                            dbSwapAttempted = true
                            if (!applyValidatedDatabaseRestore(usableDatabases)) {
                                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to restore databases; rolling back")
                                return@runRestoreDbCriticalSection rollbackAfterFailure(
                                    preserveDir,
                                    rollbacks,
                                    ERR_DB_SWAP_FAILED
                                )
                            }
                            dbSwapSucceeded = true

                            // 5. Commit shared preferences only after DB swap succeeds, preserving device-local keys
                            //    and leaving restored app_version intact so HomeScreenActivity.updateNewVersion()
                            //    runs any required version migrations after process restart.
                            if (!applySharedPreferences(parsedPrefs)) {
                                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to restore shared preferences; rolling back databases")
                                return@runRestoreDbCriticalSection rollbackAfterFailure(
                                    preserveDir,
                                    rollbacks,
                                    ERR_PREFS_FAILED
                                )
                            }
                            commitCompleted = true

                            cleanupDbRollbacks(rollbacks)
                            if (lastProbeOneTimeCount == 0) {
                                clearStaleWinFiles(context)
                            }

                            BackupHelper.isRestoreRestartScheduled = false
                            BackupHelper.isRestoreRestartPending = true
                            true
                        } catch (e: Throwable) {
                            if (dbSwapAttempted && !commitCompleted) {
                                val reason = if (dbSwapSucceeded) ERR_PREFS_FAILED else ERR_DB_SWAP_FAILED
                                Logger.w(
                                    LOG_TAG_BACKUP_RESTORE,
                                    "exception after DB swap attempt (${e.javaClass.simpleName}: ${e.message}); rolling back"
                                )
                                // rollbackAfterFailure is non-suspend, so it completes synchronously
                                // even when unwinding a CancellationException.
                                runCatching {
                                    rollbackAfterFailure(preserveDir, rollbacks, reason)
                                }.onFailure { rbErr ->
                                    Logger.e(
                                        LOG_TAG_BACKUP_RESTORE,
                                        "rollback threw while unwinding ${e.javaClass.simpleName}: ${rbErr.message}"
                                    )
                                }
                            }
                            throw e
                        } finally {
                            // Ensure queued blocklist writers stay blocked on any post-close failure or
                            // exception before the mutex is released and isRestoreDbSwapInProgress clears.
                            if (closedLiveDbsForRestore) {
                                BackupHelper.isRestoreRestartPending = true
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    if (stagedPreserveDir && !dbSwapAttempted) {
                        deletePreserveDir(preserveDir, "cancellation before DB swap")
                    }
                    throw e
                }
            }
        } finally {
            deleteRecursive(tempDir)
        }
    }

    @VisibleForTesting
    internal fun clearOrRejectExistingManifest(preserveDir: File): Boolean {
        val pendingManifest = File(preserveDir, WG_RESTORE_MANIFEST_FILE)
        val appDb = runCatching { GlobalContext.getOrNull()?.getOrNull<AppDatabase>() }.getOrNull()
        if (!pendingManifest.exists()) {
            if (!WireguardManager.clearWgRestoreState(appDb)) {
                Logger.w(
                    LOG_TAG_BACKUP_RESTORE,
                    "failed to clear stale ${WireguardManager.WG_RESTORE_STATE_TABLE} state before staging; aborting restore"
                )
                return false
            }
            return true
        }
        return when (WireguardManager.queryWgRestorePhase(appDb)) {
            WireguardManager.WgRestorePhase.IDLE -> {
                Logger.w(
                    LOG_TAG_BACKUP_RESTORE,
                    "found orphan WireGuard restore manifest with ${WireguardManager.WG_RESTORE_STATE_TABLE} phase IDLE; clearing preserve dir"
                )
                deletePreserveDir(preserveDir, "orphan manifest cleanup")
            }
            WireguardManager.WgRestorePhase.PENDING,
            WireguardManager.WgRestorePhase.COMMITTED,
            WireguardManager.WgRestorePhase.ERROR -> {
                Logger.w(
                    LOG_TAG_BACKUP_RESTORE,
                    "pending WireGuard restore state active; aborting new restore to preserve local profiles"
                )
                false
            }
        }
    }

    private fun rollbackAfterFailure(
        preserveDir: File,
        rollbacks: List<DbRollbackEntry>,
        errorReason: String
    ): Boolean {
        lastErrorReason = errorReason
        val rolledBack = restoreDbRollbacks(rollbacks)
        if (rolledBack) {
            deleteRecursive(File(context.filesDir, TEMP_WG_DIR))
            if (!deletePreserveDir(preserveDir, "rollback after $errorReason")) {
                Logger.w(
                    LOG_TAG_BACKUP_RESTORE,
                    "rollback succeeded after $errorReason; orphan snapshot at ${preserveDir.path} will be ignored and cleaned on next launch"
                )
            }
        } else {
            Logger.e(
                LOG_TAG_BACKUP_RESTORE,
                "database rollback failed after $errorReason; retaining preserved WireGuard snapshot at ${preserveDir.path} and staged $TEMP_WG_DIR"
            )
        }
        return false
    }

    @VisibleForTesting
    internal suspend fun snapshotLocalWireGuardState(
        policy: WgRestorePolicy,
        wgExcludedBackup: Boolean
    ): Boolean {
        val preserveDir = getWgPreserveDir(context)
        if (!clearOrRejectExistingManifest(preserveDir)) {
            return false
        }
        preserveDir.deleteRecursively()
        if (preserveDir.exists()) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to clear preserve dir: ${preserveDir.path}")
            return false
        }
        if (!preserveDir.mkdirs()) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to create preserve dir: ${preserveDir.path}")
            return false
        }

        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val localProxyProvider =
            prefs.getString("proxy_proxyprovider", AppConfig.ProxyProvider.NONE.name)
                ?: AppConfig.ProxyProvider.NONE.name
        val localProxyType =
            prefs.getString("proxy_proxytype", AppConfig.ProxyType.NONE.name)
                ?: AppConfig.ProxyType.NONE.name

        val preservedConfigs = mutableListOf<PreservedWgConfig>()
        val preservedHops = mutableListOf<PreservedWgHop>()
        val preservedAppMappings = mutableListOf<PreservedProxyAppMapping>()

        if (policy == WgRestorePolicy.KEEP_CURRENT || policy == WgRestorePolicy.MERGE_INACTIVE) {
            try {
                val appDatabase = GlobalContext.getOrNull()?.getOrNull<AppDatabase>()
                    ?: run {
                        Logger.w(LOG_TAG_BACKUP_RESTORE, "appDatabase unavailable while snapshotting local WireGuard state")
                        return false
                    }
                val localConfigs = appDatabase.wgConfigFilesDAO().getWgConfigs()
                val localHops =
                    appDatabase.wgHopMapDao().getAll().filter {
                        WireguardManager.isWgProxyId(it.src) || WireguardManager.isWgProxyId(it.hop)
                    }
                val localAppMappings =
                    appDatabase.wgApplicationMappingDao().getWgAppMapping().filter {
                        WireguardManager.isWgProxyId(it.proxyId)
                    }

                val liveWgDir = File(context.filesDir, BACKUP_WG_DIR)
                for (cfg in localConfigs) {
                    val primaryFile = File(cfg.configPath)
                    val fallbackFile = File(liveWgDir, "wg${cfg.id}.conf")
                    val srcFile =
                        when {
                            cfg.configPath.isNotEmpty() &&
                                primaryFile.isFile &&
                                primaryFile.length() > 0 -> primaryFile
                            fallbackFile.isFile && fallbackFile.length() > 0 -> fallbackFile
                            else -> null
                        }
                    val targetName = "wg${cfg.id}.conf"
                    var copied = false
                    if (srcFile != null && srcFile.canRead()) {
                        val destFile = File(preserveDir, targetName)
                        copied =
                            if (WireguardConfigFileManager.isPlaintextConfig(srcFile)) {
                                Utilities.copy(srcFile.path, destFile.path)
                            } else {
                                // Decrypt legacy encrypted configs before staging so replay
                                // receives plaintext WireGuard syntax instead of raw ciphertext.
                                try {
                                    val decrypted = EncryptedFileManager.readByteArray(context, srcFile)
                                    if (decrypted.isEmpty()) {
                                        false
                                    } else {
                                        destFile.writeBytes(decrypted)
                                        true
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Logger.w(
                                        LOG_TAG_BACKUP_RESTORE,
                                        "cannot decrypt WireGuard config ${srcFile.path} for preservation: ${e.message}"
                                    )
                                    false
                                }
                            }
                        if (!copied) {
                            Logger.w(
                                LOG_TAG_BACKUP_RESTORE,
                                "failed copying WireGuard config ${srcFile.path} to preserve dir; aborting preservation"
                            )
                            return false
                        }
                    }
                    preservedConfigs.add(
                        PreservedWgConfig(
                            id = cfg.id,
                            name = cfg.name,
                            configPath = cfg.configPath,
                            serverResponse = cfg.serverResponse,
                            isActive = cfg.isActive,
                            isCatchAll = cfg.isCatchAll,
                            isLockdown = cfg.isLockdown,
                            oneWireGuard = cfg.oneWireGuard,
                            useOnlyOnMetered = cfg.useOnlyOnMetered,
                            isDeletable = cfg.isDeletable,
                            ssidEnabled = cfg.ssidEnabled,
                            ssids = cfg.ssids,
                            modifiedTs = cfg.modifiedTs,
                            confFileName = if (copied) targetName else ""
                        )
                    )
                }

                for (hop in localHops) {
                    preservedHops.add(
                        PreservedWgHop(
                            src = hop.src,
                            hop = hop.hop,
                            isActive = hop.isActive,
                            status = hop.status
                        )
                    )
                }

                for (mapping in localAppMappings) {
                    preservedAppMappings.add(
                        PreservedProxyAppMapping(
                            uid = mapping.uid,
                            packageName = mapping.packageName,
                            proxyId = mapping.proxyId,
                            appName = mapping.appName,
                            proxyName = mapping.proxyName,
                            isActive = mapping.isActive
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(
                    LOG_TAG_BACKUP_RESTORE,
                    "err snapshotting local WireGuard state: ${e.message}",
                    e
                )
                return false
            }
        }

        return try {
            val manifest = WgRestoreManifest(
                policy = policy,
                wgExcludedBackup = wgExcludedBackup,
                localProxyProvider = localProxyProvider,
                localProxyType = localProxyType,
                configs = preservedConfigs,
                hops = preservedHops,
                appMappings = preservedAppMappings
            )
            val manifestFile = File(preserveDir, WG_RESTORE_MANIFEST_FILE)
            writeFileAtomically(manifestFile, serializeWgRestoreManifest(manifest))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "err writing WireGuard restore manifest: ${e.message}",
                e
            )
            false
        }
    }

    private fun deletePreserveDir(preserveDir: File, reason: String): Boolean {
        if (!preserveDir.exists()) return true
        val deleted = preserveDir.deleteRecursively()
        if (!deleted || preserveDir.exists()) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "failed deleting preserve dir (${preserveDir.path}) after $reason"
            )
            return false
        }
        return true
    }

    private fun writeFileAtomically(target: File, content: String): Boolean {
        val parent = target.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "failed creating parent dir for ${target.path}")
            return false
        }
        val tmp = File(parent, "${target.name}.tmp")
        return try {
            FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (tmp.renameTo(target)) {
                true
            } else {
                // Fallback for filesystems where renameTo refuses to overwrite an existing file.
                if (target.exists() && !target.delete()) {
                    Logger.w(LOG_TAG_BACKUP_RESTORE, "failed replacing existing file ${target.path}")
                    tmp.delete()
                    return false
                }
                if (tmp.renameTo(target)) {
                    true
                } else {
                    val copied = Utilities.copy(tmp.path, target.path)
                    tmp.delete()
                    copied
                }
            }
        } catch (e: CancellationException) {
            tmp.delete()
            throw e
        } catch (e: Exception) {
            tmp.delete()
            Logger.w(LOG_TAG_BACKUP_RESTORE, "failed atomic write to ${target.path}: ${e.message}", e)
            false
        }
    }

    internal fun validateMetadata(
        tempDir: File,
        preParsedPrefs: Map<String, Any?>? = null
    ): Boolean {
        val prefsVersion = preParsedPrefs?.get(PersistentState.APP_VERSION) as? Int
        val version = prefsVersion ?: readMetadataVersion(tempDir)
        if (version == null) {
            lastErrorReason = ERR_UNSUPPORTED_VERSION
            return false
        }
        if (version < MIN_SUPPORTED_BACKUP_VERSION) {
            lastErrorReason = ERR_UNSUPPORTED_VERSION
            return false
        }
        return true
    }

    private fun readMetadataVersion(tempDir: File): Int? {
        return try {
            val metadata = File(tempDir, METADATA_FILENAME).readText()
            if (!metadata.contains(VERSION)) return null
            // format: "version:<int>|package:<pkg>|createdTs:<ts>"
            metadata.split("|")
                .firstOrNull { it.startsWith("$VERSION:") }
                ?.substringAfter(':')
                ?.toIntOrNull()
                ?.takeIf { it > 0 }
        } catch (e: Exception) {
            Logger.crash(
                LOG_TAG_BACKUP_RESTORE,
                "error while reading metadata, reason? ${e.message}",
                e
            )
            null
        }
    }

    internal fun readAndValidateSharedPreferences(tempDir: File): Map<String, Any?>? {
        val file = File(tempDir, SHARED_PREFS_BACKUP_FILE_NAME)
        if (!file.exists()) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "shared prefs backup file missing: ${file.path}")
            return null
        }
        return try {
            RestrictedPrefsObjectInputStream(FileInputStream(file)).use { input ->
                val raw = input.readObject() as? Map<*, *> ?: return null
                val out = LinkedHashMap<String, Any?>(raw.size)
                raw.forEach { (k, v) ->
                    if (k is String) {
                        out[k] = v
                    }
                }
                out
            }
        } catch (e: Exception) {
            Logger.crash(
                LOG_TAG_BACKUP_RESTORE,
                "exception while reading shared pref backup, reason? ${e.message}",
                e
            )
            null
        }
    }

    internal fun applySharedPreferences(backup: Map<String, Any?>): Boolean {
        return try {
            val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
            // Snapshot device-local / security entries before clear() so they survive restore
            val preservedEntries = prefs.all.filterKeys { !shouldRestorePref(it) }
            val editor = prefs.edit()
            editor.clear()
            backup.forEach { (key, value) ->
                if (!shouldRestorePref(key)) {
                    Logger.i(LOG_TAG_BACKUP_RESTORE, "skipping protected/local pref: $key")
                    return@forEach
                }
                putPrefValue(editor, key, value)
            }
            preservedEntries.forEach { (key, value) ->
                putPrefValue(editor, key, value)
            }
            // Force RPN state disabled until billing/server reconciliation confirms entitlement
            editor.putInt(PersistentState.USE_RPN, RpnProxyManager.RpnState.DISABLED.id)
            // Restored installs must never fall back into first-time onboarding
            editor.putBoolean(PREF_FIRST_TIME_LAUNCH, false)
            // Persisted across process restart so HomeScreenActivity reconciles even if
            // INTENT_RESTART_APP is dropped by launcher/singleTask intent routing
            editor.putBoolean(PREF_PENDING_POST_RESTORE, true)
            if (!editor.commit()) {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to commit restored shared preferences")
                return false
            }
            Logger.i(LOG_TAG_BACKUP_RESTORE, "restored ${backup.size} shared pref entries")
            true
        } catch (e: Exception) {
            Logger.crash(
                LOG_TAG_BACKUP_RESTORE,
                "exception while restoring shared pref, reason? ${e.message}",
                e
            )
            false
        }
    }

    private fun putPrefValue(editor: SharedPreferences.Editor, key: String, value: Any?) {
        when (value) {
            is Boolean -> editor.putBoolean(key, value)
            is Float -> editor.putFloat(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is String -> editor.putString(key, value)
            is Set<*> -> {
                val strings = value.filterIsInstance<String>().toSet()
                editor.putStringSet(key, strings)
            }
            else -> Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "skipping pref of unsupported type for $key: ${value?.javaClass?.simpleName}"
            )
        }
    }

    // Encryption key material, device-local tokens, and restore-control flags must never
    // be overwritten from a backup archive.
    private fun shouldRestorePref(key: String): Boolean {
        return isBackupablePref(key) && key != PREF_FIRST_TIME_LAUNCH
    }

    // verdict for a single database file from the backup
    private enum class DbVerdict {
        // proven usable: swap it in
        RESTORE,

        // optional database not usable by this build: keep the current database
        SKIP,

        // fatal: abort the whole restore, change nothing on disk
        ABORT
    }

    // Validate backup database files before touching preferences or on-disk DB files.
    // AppDatabase is mandatory (any failure aborts); LogDatabase is optional (absent,
    // corrupt, newer, or unmigratable log DBs are skipped so settings/rules restore cleanly).
    internal fun validateDatabaseBackup(tempDir: File): List<File>? {
        val files = tempDir.listFiles()
        if (files == null) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "files to restore is empty, path: ${tempDir.path}")
            lastErrorReason = ERR_MISSING_APP_DB
            return null
        }

        val appDbFile = files.firstOrNull { it.name == AppDatabase.DATABASE_NAME } ?: run {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "backup is missing required database file: ${AppDatabase.DATABASE_NAME}, found: ${files.map { it.name }}"
            )
            lastErrorReason = ERR_MISSING_APP_DB
            return null
        }

        if (!AppDatabase.isValidSQLiteFile(appDbFile)) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "backup app db file is not a valid sqlite file: ${appDbFile.name}, size: ${appDbFile.length()}; aborting restore"
            )
            lastErrorReason = ERR_CORRUPT_APP_DB
            return null
        }

        val appVerdict = assessBackupDb(appDbFile, isRequired = true)
        if (appVerdict != DbVerdict.RESTORE) {
            return null
        }

        val usable = mutableListOf(appDbFile)
        val logDbFile = files.firstOrNull { it.name == LogDatabase.LOGS_DATABASE_NAME }
        if (logDbFile == null) {
            Logger.i(LOG_TAG_BACKUP_RESTORE, "backup does not contain ${LogDatabase.LOGS_DATABASE_NAME}; skipping logs")
            return usable
        }

        if (!AppDatabase.isValidSQLiteFile(logDbFile)) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "backup log db is not a valid sqlite file (${logDbFile.length()} bytes); skipping logs"
            )
            logsSkipped = true
            return usable
        }

        if (assessBackupDb(logDbFile, isRequired = false) == DbVerdict.RESTORE) {
            usable.add(logDbFile)
        } else {
            logsSkipped = true
        }
        return usable
    }

    @VisibleForTesting
    internal data class DbRollbackEntry(
        val dbName: String,
        val liveDest: File,
        val rollbackFile: File?,
        val existedBefore: Boolean
    )

    private fun createDbRollbacks(usable: Collection<File>): List<DbRollbackEntry> {
        return usable.map { file ->
            val dest = context.getDatabasePath(file.name)
            if (dest.exists()) {
                val rb = File(dest.path + ROLLBACK_SUFFIX)
                rb.delete()
                val copied = Utilities.copy(dest.path, rb.path)
                DbRollbackEntry(file.name, dest, if (copied) rb else null, existedBefore = true)
            } else {
                DbRollbackEntry(file.name, dest, null, existedBefore = false)
            }
        }
    }

    private fun checkpointAndCloseLiveDatabases(includeLogDb: Boolean) {
        val koin = runCatching { GlobalContext.getOrNull() }.getOrNull() ?: return
        runCatching {
            koin.getOrNull<AppDatabase>()?.let { db ->
                if (db.isOpen) {
                    runCatching {
                        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use {
                            it.moveToFirst()
                        }
                    }
                }
                db.close()
            }
        }
        if (includeLogDb) {
            runCatching {
                koin.getOrNull<LogDatabase>()?.let { db ->
                    if (db.isOpen) {
                        runCatching {
                            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use {
                                it.moveToFirst()
                            }
                        }
                    }
                    db.close()
                }
            }
        }
    }

    @VisibleForTesting
    internal fun restoreDbRollbacks(entries: List<DbRollbackEntry>): Boolean {
        deleteDatabaseSidecarFiles(entries.map { it.dbName })
        var allRestored = true
        entries.forEach { entry ->
            try {
                if (!entry.existedBefore) {
                    if (entry.liveDest.exists() && !entry.liveDest.delete()) {
                        Logger.w(
                            LOG_TAG_BACKUP_RESTORE,
                            "failed deleting newly created ${entry.dbName} during rollback: ${entry.liveDest.path}"
                        )
                        allRestored = false
                    }
                } else {
                    val rb = entry.rollbackFile
                    if (rb == null || !rb.exists()) {
                        Logger.w(
                            LOG_TAG_BACKUP_RESTORE,
                            "missing rollback file for ${entry.dbName}; cannot restore live database"
                        )
                        allRestored = false
                    } else if (Utilities.copy(rb.path, entry.liveDest.path)) {
                        if (!rb.delete()) {
                            Logger.w(
                                LOG_TAG_BACKUP_RESTORE,
                                "rolled back ${entry.dbName} but failed to delete rollback file: ${rb.path}"
                            )
                        }
                    } else {
                        Logger.w(
                            LOG_TAG_BACKUP_RESTORE,
                            "failed copying rollback for ${entry.dbName} from ${rb.path} to ${entry.liveDest.path}; retaining rollback file"
                        )
                        allRestored = false
                    }
                }
            } catch (e: Exception) {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed rolling back ${entry.dbName}: ${e.message}")
                allRestored = false
            }
        }
        deleteDatabaseSidecarFiles(entries.map { it.dbName })
        return allRestored
    }

    private fun cleanupDbRollbacks(entries: List<DbRollbackEntry>) {
        entries.forEach { entry ->
            entry.rollbackFile?.let { if (it.exists()) it.delete() }
        }
    }

    private fun applyValidatedDatabaseRestore(usable: Collection<File>): Boolean {
        if (usable.isEmpty()) return false
        deleteDatabaseSidecarFiles(usable.map { it.name })
        usable.forEach { file ->
            if (!swapDatabaseFile(file)) return false
        }
        deleteDatabaseSidecarFiles(usable.map { it.name })
        return true
    }

    private fun assessBackupDb(file: File, isRequired: Boolean): DbVerdict {
        val backupVersion = readUserVersion(file)
        val currentVersion = currentVersionOf(file.name)
        if (backupVersion <= 0) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "backup ${file.name} has invalid user_version=$backupVersion")
            if (isRequired) {
                lastErrorReason = ERR_CORRUPT_APP_DB
                return DbVerdict.ABORT
            }
            return DbVerdict.SKIP
        }
        if (backupVersion > currentVersion) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "backup ${file.name} (v$backupVersion) is newer than the app (v$currentVersion)"
            )
            if (isRequired) {
                lastErrorReason = ERR_NEWER_BACKUP
                return DbVerdict.ABORT
            }
            return DbVerdict.SKIP
        }
        if (!probeMigrations(file)) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "backup ${file.name} cannot be migrated to the current schema"
            )
            if (isRequired) {
                lastErrorReason = ERR_APP_DB_MIGRATION_FAILED
                return DbVerdict.ABORT
            }
            return DbVerdict.SKIP
        }
        return DbVerdict.RESTORE
    }

    private fun readUserVersion(dbFile: File): Int {
        return try {
            SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                SQLiteDatabase.OPEN_READONLY
            ).use { db ->
                db.rawQuery("PRAGMA user_version", null).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getInt(0) else -1
                }
            }
        } catch (e: Exception) {
            Logger.e(LOG_TAG_BACKUP_RESTORE, "failed reading db version: ${dbFile.name}", e)
            -1
        }
    }

    // Schema version this build expects, read directly from the Room companion
    // constants without opening the live singletons (important so LogDatabase is not
    // lazily opened right before its on-disk file is swapped).
    private fun currentVersionOf(dbName: String): Int {
        return when (dbName) {
            AppDatabase.DATABASE_NAME -> AppDatabase.SCHEMA_VERSION
            else -> LogDatabase.SCHEMA_VERSION
        }
    }

    // Rehearse the restore on a throwaway copy: the backup file is copied to a
    // private probe name and opened through Room with the app's real migration
    // chain. Room migrates the copy from whatever version the backup carries up
    // to the current one and validates the resulting schema against the entities
    // on open.
    private fun probeMigrations(file: File): Boolean {
        val probeName = PROBE_PREFIX + file.name
        deleteDatabaseFilesByName(probeName)

        val probeFile = context.getDatabasePath(probeName)
        if (!Utilities.copy(file.path, probeFile.path)) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to stage migration probe of ${file.name}")
            return false
        }

        var probeDb: RoomDatabase? = null
        try {
            probeDb = when (file.name) {
                AppDatabase.DATABASE_NAME -> AppDatabase.restoreProbeBuilder(context, probeName)
                else -> LogDatabase.restoreProbeBuilder(context, probeName)
            }
            probeDb.openHelper.writableDatabase // runs migrations + Room schema validation
            if (probeDb is AppDatabase) {
                val oneTimeCount = runBlocking { reconcileSubscriptionEntriesAndCountOneTime(probeDb) }
                if (oneTimeCount == null) {
                    Logger.w(
                        LOG_TAG_BACKUP_RESTORE,
                        "subscription reconciliation failed during restore probe for ${file.name}"
                    )
                    return false
                }
                lastProbeOneTimeCount = oneTimeCount
                runCatching {
                    probeDb.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use {
                        it.moveToFirst()
                    }
                }
                probeDb.close()
                if (!Utilities.copy(probeFile.path, file.path)) {
                    Logger.w(LOG_TAG_BACKUP_RESTORE, "failed copying reconciled probe back to ${file.path}")
                    return false
                }
            } else {
                probeDb.close()
            }
            Logger.i(
                LOG_TAG_BACKUP_RESTORE,
                "backup ${file.name} passed migration probe (v${readUserVersion(file)})"
            )
            return true
        } catch (e: Exception) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "migration probe failed for ${file.name}: ${e.message}",
                e
            )
            return false
        } finally {
            runCatching { probeDb?.close() }
            deleteDatabaseFilesByName(probeName)
        }
    }

    // delete a database file and any sidecars sqlite may have created for it
    private fun deleteDatabaseFilesByName(name: String) {
        (listOf("") + DB_SIDECAR_SUFFIXES).forEach { suffix ->
            val file = context.getDatabasePath(name + suffix)
            if (file.exists() && !file.delete()) {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to delete database file: ${file.path}")
            }
        }
    }

    private fun deleteDatabaseSidecarFiles(dbNames: Collection<String>) {
        dbNames.forEach { name ->
            DB_SIDECAR_SUFFIXES.forEach { suffix ->
                val sidecar = context.getDatabasePath(name + suffix)
                if (sidecar.exists() && !sidecar.delete()) {
                    Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to delete database sidecar: ${sidecar.path}")
                }
            }
        }
    }

    private fun deleteStagedDbFiles(staged: File) {
        (listOf("") + DB_SIDECAR_SUFFIXES).forEach { suffix ->
            val file = File(staged.path + suffix)
            if (file.exists() && !file.delete()) {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed deleting staged database file: ${file.path}")
            }
        }
    }

    @VisibleForTesting
    internal fun stampWgRestoreStatePending(dbFile: File): Boolean {
        return try {
            SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                SQLiteDatabase.OPEN_READWRITE
            ).use { db ->
                db.execSQL(WireguardManager.SQL_CREATE_WG_RESTORE_STATE)
                db.execSQL(WireguardManager.SQL_UPSERT_WG_RESTORE_PENDING)
                // Scrub any legacy marker tables carried over from older archive DBs.
                db.execSQL("DROP TABLE IF EXISTS _wg_restore_pending")
                db.execSQL("DROP TABLE IF EXISTS _wg_restore_commit_marker")
                val journalMode = db.rawQuery("PRAGMA journal_mode", null).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else ""
                }
                if (journalMode.equals("wal", ignoreCase = true)) {
                    val checkpointOk = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
                        cursor.moveToFirst() && cursor.getInt(0) == 0
                    }
                    if (!checkpointOk) {
                        Logger.w(
                            LOG_TAG_BACKUP_RESTORE,
                            "WAL checkpoint did not complete cleanly (busy) after stamping PENDING state: ${dbFile.path}"
                        )
                        return false
                    }
                }
            }
            DB_SIDECAR_SUFFIXES.forEach { suffix ->
                val sidecar = File(dbFile.path + suffix)
                if (sidecar.exists()) {
                    // In PERSIST rollback-journal mode SQLite intentionally leaves a zeroed-header
                    // non-empty -journal file after commit+close; only non-empty -wal indicates
                    // uncheckpointed pages that would be lost if sidecars are removed.
                    if (suffix == "-wal" && sidecar.length() > 0L) {
                        Logger.w(
                            LOG_TAG_BACKUP_RESTORE,
                            "non-empty WAL sidecar remained after stamping PENDING state: ${sidecar.path}"
                        )
                        return false
                    }
                    if (!sidecar.delete()) {
                        Logger.w(
                            LOG_TAG_BACKUP_RESTORE,
                            "failed deleting sidecar after stamping PENDING state: ${sidecar.path}"
                        )
                        return false
                    }
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "failed stamping ${WireguardManager.WG_RESTORE_STATE_TABLE} PENDING in ${dbFile.path}: ${e.message}",
                e
            )
            false
        }
    }

    // Stage the backup file next to its destination and rename it into place.
    // For AppDatabase, stamp _wg_restore_state=PENDING onto the staged file before rename so the
    // single rename atomically activates the pending state alongside the pre-written manifest.
    private fun swapDatabaseFile(backupFile: File): Boolean {
        val dest = context.getDatabasePath(backupFile.name)
        val staged = File(dest.path + ".restore_staged")
        deleteStagedDbFiles(staged)

        if (!Utilities.copy(backupFile.path, staged.path)) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "failed staging database file: ${backupFile.path} to ${staged.path}"
            )
            deleteStagedDbFiles(staged)
            return false
        }

        if (backupFile.name == AppDatabase.DATABASE_NAME && !stampWgRestoreStatePending(staged)) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "failed stamping WireGuard restore PENDING state on ${staged.path}; aborting swap"
            )
            deleteStagedDbFiles(staged)
            return false
        }

        if (staged.renameTo(dest)) {
            Logger.i(LOG_TAG_BACKUP_RESTORE, "database file: ${backupFile.name} restored to ${dest.path}")
            return true
        }

        // rename can fail if a stale file exists at the destination or the file
        // system refuses the swap; retry once without the old file, then fall
        // back to copying the staged file (preserving any stamped marker)
        dest.delete()
        if (staged.renameTo(dest)) {
            Logger.i(LOG_TAG_BACKUP_RESTORE, "database file: ${backupFile.name} restored to ${dest.path}")
            return true
        }
        val copied = Utilities.copy(staged.path, dest.path)
        deleteStagedDbFiles(staged)
        if (!copied) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "failed copying database file: ${staged.path} to ${dest.path}")
        }
        return copied
    }

    private fun restoreWireGuardFiles(
        dir: File,
        effectivePolicy: WgRestorePolicy = WgRestorePolicy.REPLACE
    ): Boolean {
        // clear stale restore proof from any earlier restore transaction before staging new files
        WireguardManager.clearLegacyRestoreInstalledIds()
        // store the wireguard files in the temp_wireguard folder; copying them into
        // the live wireguard folder (and clearing stale database entries) is handled
        // by RefreshDatabase after the app restarts
        val tempWgDir = File(context.filesDir, TEMP_WG_DIR)
        if (tempWgDir.exists() && !tempWgDir.deleteRecursively()) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to clear existing $TEMP_WG_DIR folder: ${tempWgDir.path}")
            return false
        }
        if (!tempWgDir.mkdirs()) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "failed to create $TEMP_WG_DIR folder")
            return false
        }

        if (effectivePolicy == WgRestorePolicy.KEEP_CURRENT) {
            Logger.i(LOG_TAG_BACKUP_RESTORE, "skipping backup WireGuard files copy for policy $effectivePolicy")
            return true
        }

        // .conf files may sit at the root of old backups or in the wireguard/
        // subdirectory written by the current backup agent; accept both
        val confFiles = sequenceOf(dir, File(dir, BACKUP_WG_DIR))
            .flatMap { d -> d.listFiles()?.asSequence() ?: emptySequence() }
            .filter { it.isFile && it.name.endsWith(".conf") }
            .distinctBy { it.name }
            .toList()

        Logger.i(LOG_TAG_BACKUP_RESTORE, "found ${confFiles.size} wireguard config files to restore")
        var allCopied = true
        confFiles.forEach { file ->
            val target = File(tempWgDir, file.name)
            if (!Utilities.copy(file.path, target.path)) {
                allCopied = false
                Logger.w(LOG_TAG_BACKUP_RESTORE, "failed copying wireguard file: ${file.path}")
            }
        }
        return allCopied
    }

    // endregion
}
