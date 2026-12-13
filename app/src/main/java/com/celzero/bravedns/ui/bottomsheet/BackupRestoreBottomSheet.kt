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
package com.celzero.bravedns.ui.bottomsheet

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_BACKUP_RESTORE
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkRequest
import com.celzero.bravedns.R
import com.celzero.bravedns.backup.BackupAgent
import com.celzero.bravedns.backup.BackupArchiveInspection
import com.celzero.bravedns.backup.BackupHelper
import com.celzero.bravedns.backup.BackupHelper.Companion.BACKUP_FILE_EXTN
import com.celzero.bravedns.backup.BackupHelper.Companion.BACKUP_FILE_EXTN_ALPHA
import com.celzero.bravedns.backup.BackupHelper.Companion.BACKUP_FILE_NAME
import com.celzero.bravedns.backup.BackupHelper.Companion.BACKUP_FILE_NAME_DATETIME
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_BACKUP_PATH
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_BACKUP_URI
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_INCLUDE_WG
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_RESTORE_PATH
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_RESTORE_URI
import com.celzero.bravedns.backup.BackupHelper.Companion.DATA_BUILDER_WG_RESTORE_POLICY
import com.celzero.bravedns.backup.BackupHelper.Companion.INTENT_RESTART_APP
import com.celzero.bravedns.backup.BackupHelper.Companion.INTENT_TYPE_OCTET
import com.celzero.bravedns.backup.BackupHelper.Companion.INTENT_TYPE_XZIP
import com.celzero.bravedns.backup.BackupHelper.Companion.getBackupExportDir
import com.celzero.bravedns.backup.BackupHelper.Companion.getBackupFileNameFromUri
import com.celzero.bravedns.backup.BackupHelper.Companion.getFileNameFromPath
import com.celzero.bravedns.backup.RestoreAgent
import com.celzero.bravedns.backup.WgRestorePolicy
import com.celzero.bravedns.databinding.ActivityBackupRestoreBinding
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.delay
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.koin.android.ext.android.inject
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BackupRestoreBottomSheet : BaseBottomSheetDialogFragment() {
    private var _binding: ActivityBackupRestoreBinding? = null

    private val b
        get() = checkNotNull(_binding)
        { "Binding accessed outside of view lifecycle" }

    val persistentState by inject<PersistentState>()
    private lateinit var backupActivityResult: ActivityResultLauncher<Intent>
    private lateinit var restoreActivityResult: ActivityResultLauncher<Intent>
    private var includeWireGuard: Boolean = true

    override fun getTheme(): Int =
        Themes.getBottomSheetCurrentTheme(isDarkThemeOn(), persistentState.theme)

    private fun isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = ActivityBackupRestoreBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.window?.let { window ->
            Themes.applyBottomSheetSystemBarAppearance(window, isDarkThemeOn(), persistentState.theme)
        }
        result()
        init()
    }

    private fun init() {
        showVersion()
        b.brbsIncludeWgCheckbox.isChecked = includeWireGuard
        b.brbsIncludeWgCheckbox.setOnCheckedChangeListener { _, isChecked ->
            includeWireGuard = isChecked
        }
        b.brbsBackup.setOnClickListener { showBackupDialog() }

        b.brbsRestore.setOnClickListener { showRestoreDialog() }
    }

    private fun showVersion() {
        val version = getVersionName()
        b.brbsAppVersion.text =
            getString(R.string.about_version_install_source, version, getDownloadSource())
    }

    private fun getVersionName(): String {
        val pInfo: PackageInfo? =
            Utilities.getPackageMetadata(
                requireContext().packageManager,
                requireContext().packageName
            )
        return pInfo?.versionName ?: ""
    }

    private fun getDownloadSource(): String {
        if (Utilities.isWebsiteDegoogledFlavour()) return getString(R.string.build_flavor_website_degoogled)

        if (Utilities.isFdroidFlavour()) return getString(R.string.build__flavor_fdroid)

        if (Utilities.isPlayStoreFlavour()) return getString(R.string.build__flavor_play_store)

        return getString(R.string.build__flavor_website)
    }

    // filename format (Rethink_version_DATE_FORMAT.rbk)
    private fun getBackupZipFileName(): String {
        val sdf = SimpleDateFormat(BACKUP_FILE_NAME_DATETIME, Locale.ROOT)
        val version = getVersionName().replace(' ', '_')
        val bkExtension = if (Utilities.isAlphaBuild()) {
            BACKUP_FILE_EXTN_ALPHA
        } else {
            BACKUP_FILE_EXTN
        }
        return BACKUP_FILE_NAME + version + sdf.format(Date()) + bkExtension
    }

    private fun backup() {
        try {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            // have complete access to the physical location returned as part of result
            intent.addCategory(Intent.CATEGORY_OPENABLE)
            intent.type = INTENT_TYPE_OCTET
            intent.putExtra(Intent.EXTRA_TITLE, getBackupZipFileName())

            // launch is not subject to package-visibility filtering, unlike resolveActivity
            try {
                backupActivityResult.launch(intent)
            } catch (e: android.content.ActivityNotFoundException) {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "no activity for CREATE_DOCUMENT: ${e.message}")
                backupToAppFolder()
            }
        } catch (e: Exception) {
            Logger.e(LOG_TAG_BACKUP_RESTORE, "err opening file picker for backup: ${e.message}")
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.brbs_backup_dialog_failure_message),
                Toast.LENGTH_LONG
            )
        }
    }

    private fun backupToAppFolder() {
        val exportDir = getBackupExportDir(requireContext())
        if (exportDir == null) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "backup export dir unavailable, cannot fallback")
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.brbs_no_file_picker_backup),
                Toast.LENGTH_LONG
            )
            return
        }
        val destFile = File(exportDir, getBackupZipFileName())
        Logger.i(LOG_TAG_BACKUP_RESTORE, "no file picker, backup to app folder: ${destFile.path}")
        viewLifecycleOwner.lifecycleScope.launch {
            val accepted =
                startBackupProcess(backupUri = null, backupPath = destFile.absolutePath)
            if (accepted) {
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.brbs_backup_saved_app_folder_warning, exportDir.absolutePath),
                    Toast.LENGTH_LONG
                )
            }
        }
    }

    private fun observeBackupWorker(workId: java.util.UUID) {
        val workManager = WorkManager.getInstance(requireContext().applicationContext)

        // observe by id, not by tag: the tag query also returns terminal WorkInfos of
        // previous attempts and emits them immediately upon registration (pruneWork is
        // async), which would show a failure dialog / cancel work that is unrelated
        workManager.getWorkInfoByIdLiveData(workId).observe(viewLifecycleOwner) { workInfo ->
            if (workInfo == null) return@observe

            Logger.i(
                LOG_TAG_BACKUP_RESTORE,
                "WorkManager state: ${workInfo.state} for ${BackupAgent.TAG}"
            )
            when (workInfo.state) {
                WorkInfo.State.SUCCEEDED -> {
                    showBackupSuccessUi()
                    workManager.pruneWork()
                }
                WorkInfo.State.CANCELLED, WorkInfo.State.FAILED -> {
                    showBackupFailureDialog()
                    workManager.pruneWork()
                }
                else -> {
                    // no-op
                }
            }
        }
    }

    private fun observeRestoreWorker(workId: java.util.UUID) {
        val workManager = WorkManager.getInstance(requireContext().applicationContext)

        // observe by id, not by tag (see observeBackupWorker)
        workManager.getWorkInfoByIdLiveData(workId).observe(viewLifecycleOwner) { workInfo ->
            if (workInfo == null) return@observe
            Logger.i(
                LOG_TAG_BACKUP_RESTORE,
                "WorkManager state: ${workInfo.state} for ${RestoreAgent.TAG}"
            )
            when (workInfo.state) {
                WorkInfo.State.SUCCEEDED -> {
                    showRestoreSuccessUi()
                    workManager.pruneWork()
                }
                WorkInfo.State.CANCELLED, WorkInfo.State.FAILED -> {
                    showRestoreFailureDialog()
                    workManager.pruneWork()
                }
                else -> {
                    // no-op
                }
            }
        }
    }

    private fun restore() {
        // app-folder backups are only reachable via the chooser; keep the
        // picker-first flow when the folder has nothing restorable
        if (appFolderBackupFiles().isNotEmpty()) {
            showRestoreSourceDialog()
            return
        }
        launchRestorePicker()
    }

    private fun appFolderBackupFiles(): List<File> {
        val exportDir = getBackupExportDir(requireContext())
        val expectedExtension =
            if (Utilities.isAlphaBuild()) BACKUP_FILE_EXTN_ALPHA else BACKUP_FILE_EXTN
        return exportDir?.listFiles()
            ?.filter { it.isFile && it.name.endsWith(expectedExtension) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
    }

    private fun showRestoreSourceDialog() {
        MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)
            .setTitle(R.string.brbs_restore_pick_source_title)
            .setPositiveButton(getString(R.string.brbs_restore_pick_source_browse)) { _, _ ->
                launchRestorePicker()
            }
            .setNeutralButton(getString(R.string.brbs_restore_pick_source_app_folder)) { _, _ ->
                restoreFromAppFolder()
            }
            .setNegativeButton(getString(R.string.lbl_cancel)) { _, _ ->
                // no-op
            }
            .setCancelable(true)
            .create()
            .show()
    }

    private fun launchRestorePicker() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            intent.addCategory(Intent.CATEGORY_OPENABLE)
            intent.type = "*/*"
            val mimeTypes = arrayOf(INTENT_TYPE_OCTET, INTENT_TYPE_XZIP, "application/zip")
            intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)

            // launch is not subject to package-visibility filtering, unlike resolveActivity
            restoreActivityResult.launch(intent)
        } catch (e: android.content.ActivityNotFoundException) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "no activity for OPEN_DOCUMENT: ${e.message}")
            restoreFromAppFolder()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_BACKUP_RESTORE, "err opening file picker: ${e.message}")
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.brbs_no_file_picker_restore),
                Toast.LENGTH_SHORT
            )
        }
    }

    private fun restoreFromAppFolder() {
        val exportDir = getBackupExportDir(requireContext())
        val expectedExtension =
            if (Utilities.isAlphaBuild()) BACKUP_FILE_EXTN_ALPHA else BACKUP_FILE_EXTN
        val backupFiles = appFolderBackupFiles()

        if (backupFiles.isEmpty()) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "no backup files in app folder: ${exportDir?.absolutePath}"
            )
            Utilities.showToastUiCentered(
                requireContext(),
                getString(
                    R.string.brbs_restore_folder_empty,
                    expectedExtension,
                    exportDir?.absolutePath ?: ""
                ),
                Toast.LENGTH_LONG
            )
            return
        }

        val fileNames = backupFiles.map { it.name }.toTypedArray()
        MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)
            .setTitle(R.string.brbs_restore_pick_file_title)
            .setSingleChoiceItems(fileNames, -1) { dialog, which ->
                dialog.dismiss()
                startRestoreProcess(fileUri = null, filePath = backupFiles[which].absolutePath)
            }
            .setNegativeButton(getString(R.string.lbl_cancel)) { _, _ ->
                // no-op
            }
            .setCancelable(true)
            .create()
            .show()
    }

    private fun result() {
        restoreActivityResult =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                result: ActivityResult ->
                when (result.resultCode) {
                    Activity.RESULT_OK -> {
                        // result data contains the uri from the file picker
                        var fileUri: Uri? = null
                        result.data?.also { uri -> fileUri = uri.data }
                        Logger.i(
                            LOG_TAG_BACKUP_RESTORE,
                            "activity result for restore process with uri: $fileUri"
                        )
                        persistUriPermission(fileUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        startRestoreProcess(fileUri)
                    }
                    Activity.RESULT_CANCELED -> {
                        showRestoreFailureDialog()
                    }
                    else -> {
                        showRestoreFailureDialog()
                    }
                }
            }

        backupActivityResult =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                result: ActivityResult ->
                when (result.resultCode) {
                    Activity.RESULT_OK -> {
                        // get URI of file created by picker
                        var backupFileUri: Uri? = null
                        result.data?.also { uri -> backupFileUri = uri.data }
                        Logger.i(
                            LOG_TAG_BACKUP_RESTORE,
                            "activity result for backup process with uri: $backupFileUri"
                        )
                        persistUriPermission(backupFileUri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        viewLifecycleOwner.lifecycleScope.launch { startBackupProcess(backupFileUri) }
                    }
                    Activity.RESULT_CANCELED -> {
                        showBackupFailureDialog()
                    }
                    else -> {
                        showBackupFailureDialog()
                    }
                }
            }
    }

    private fun persistUriPermission(uri: Uri?, modeFlags: Int) {
        if (uri == null) return
        try {
            requireContext().contentResolver.takePersistableUriPermission(uri, modeFlags)
        } catch (e: SecurityException) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "Could not persist URI permission for $uri", e)
        }
    }

    private fun startRestoreProcess(fileUri: Uri?, filePath: String? = null) {
        if (fileUri == null && filePath == null) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "uri received from activity result is null, cancel restore process"
            )
            showRestoreFailureDialog()
            return
        }

        if (BackupHelper.isBackupRestoreActive(requireContext())) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "backup/restore already active, dropping restore")
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.brbs_backup_restore_in_progress),
                Toast.LENGTH_SHORT
            )
            return
        }

        // Validate that the selected file matches the expected extension for this build type.
        // Alpha builds require .rbka files; regular builds require .rbk files.
        val expectedExtension =
            if (Utilities.isAlphaBuild()) BACKUP_FILE_EXTN_ALPHA else BACKUP_FILE_EXTN
        val fileName =
            if (fileUri != null) {
                getBackupFileNameFromUri(requireContext(), fileUri)
            } else {
                getFileNameFromPath(filePath ?: "")
            }
        if (!fileName.endsWith(expectedExtension)) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "invalid backup file selected: $fileName, expected extension: $expectedExtension"
            )
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.brbs_restore_invalid_file, expectedExtension),
                Toast.LENGTH_LONG
            )
            return
        }

        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = requireContext().applicationContext
            val (inspection, localWgCount) = withContext(Dispatchers.IO) {
                val archiveInspection = runCatching {
                    val stream = when {
                        fileUri != null -> ctx.contentResolver.openInputStream(fileUri)
                        !filePath.isNullOrEmpty() -> FileInputStream(filePath)
                        else -> null
                    }
                    stream?.use { BackupHelper.inspectBackupArchive(it) }
                        ?: BackupArchiveInspection(wgExcluded = false, hasWgConfEntries = false, metadataFound = false)
                }.getOrElse {
                    Logger.w(LOG_TAG_BACKUP_RESTORE, "err inspecting backup archive: ${it.message}")
                    BackupArchiveInspection(wgExcluded = false, hasWgConfEntries = false, metadataFound = false)
                }
                val wgCount = runCatching { WireguardManager.getAllMappingsFromDb().size }
                    .getOrElse { WireguardManager.getAllMappings().size }
                archiveInspection to wgCount
            }

            if (!isAdded) return@launch

            if (inspection.wgExcluded) {
                if (localWgCount > 0) {
                    Utilities.showToastUiCentered(
                        requireContext(),
                        getString(R.string.brbs_wg_restore_auto_preserved),
                        Toast.LENGTH_LONG
                    )
                }
                enqueueRestoreWorker(fileUri, filePath, WgRestorePolicy.KEEP_CURRENT)
            } else if (localWgCount == 0) {
                enqueueRestoreWorker(fileUri, filePath, WgRestorePolicy.REPLACE)
            } else {
                showWgRestorePolicyDialog(fileUri, filePath)
            }
        }
    }

    private fun showWgRestorePolicyDialog(fileUri: Uri?, filePath: String?) {
        val options = arrayOf(
            getString(R.string.brbs_wg_restore_policy_replace),
            getString(R.string.brbs_wg_restore_policy_keep),
            getString(R.string.brbs_wg_restore_policy_merge)
        )
        val policies = arrayOf(
            WgRestorePolicy.REPLACE,
            WgRestorePolicy.KEEP_CURRENT,
            WgRestorePolicy.MERGE_INACTIVE
        )
        var selectedIndex = 2
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.brbs_wg_restore_policy_title)
            .setSingleChoiceItems(options, selectedIndex) { _, which ->
                selectedIndex = which
            }
            .setPositiveButton(R.string.brbs_restore_dialog_positive) { _, _ ->
                enqueueRestoreWorker(fileUri, filePath, policies[selectedIndex])
            }
            .setNegativeButton(R.string.lbl_cancel) { dialog, _ ->
                dialog.dismiss()
            }
            .show()
    }

    private fun enqueueRestoreWorker(fileUri: Uri?, filePath: String?, policy: WgRestorePolicy) {
        Logger.i(LOG_TAG_BACKUP_RESTORE, "invoke worker to initiate the restore process (policy=$policy)")
        val data = Data.Builder()
        if (fileUri != null) {
            data.putString(DATA_BUILDER_RESTORE_URI, fileUri.toString())
        } else {
            data.putString(DATA_BUILDER_RESTORE_PATH, filePath)
        }
        data.putString(DATA_BUILDER_WG_RESTORE_POLICY, policy.name)

        val importWorker =
            OneTimeWorkRequestBuilder<RestoreAgent>()
                .setInputData(data.build())
                .setBackoffCriteria(
                    BackoffPolicy.LINEAR,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS
                )
                .addTag(RestoreAgent.TAG)
                .build()
        // unique work shared with backup: a concurrent backup or restore (double-tap or
        // the other entry point) would close/copy the same database files and corrupt them
        WorkManager.getInstance(requireContext()).enqueueUniqueWork(
            BackupHelper.BACKUP_RESTORE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            importWorker
        )
        observeRestoreWorker(importWorker.id)
    }

    // returns true only when the work request was actually enqueued; callers use this
    // to decide whether to show the submission toast
    private suspend fun startBackupProcess(backupUri: Uri?, backupPath: String? = null): Boolean {
        if (backupUri == null && backupPath == null) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "uri received from activity result is null, cancel backup process"
            )
            showBackupFailureDialog()
            return false
        }

        if (BackupHelper.isBackupRestoreActive(requireContext())) {
            Logger.w(LOG_TAG_BACKUP_RESTORE, "backup/restore already active, dropping backup")
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.brbs_backup_restore_in_progress),
                Toast.LENGTH_SHORT
            )
            return false
        }

        Logger.i(LOG_TAG_BACKUP_RESTORE, "invoke worker to initiate the backup process")
        val data = Data.Builder()

        if (backupUri != null) {
            data.putString(DATA_BUILDER_BACKUP_URI, backupUri.toString())
        } else {
            data.putString(DATA_BUILDER_BACKUP_PATH, backupPath)
        }
        data.putBoolean(DATA_BUILDER_INCLUDE_WG, includeWireGuard)
        val downloadWatcher =
            OneTimeWorkRequestBuilder<BackupAgent>()
                .setInputData(data.build())
                .setBackoffCriteria(
                    BackoffPolicy.LINEAR,
                    WorkRequest.MIN_BACKOFF_MILLIS,
                    TimeUnit.MILLISECONDS
                )
                .addTag(BackupAgent.TAG)
                .build()
        // unique work shared with restore (see startRestoreProcess)
        WorkManager.getInstance(requireContext()).enqueueUniqueWork(
            BackupHelper.BACKUP_RESTORE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            downloadWatcher
        )
        // KEEP silently drops the request when unfinished unique work exists;
        // confirm this request was enqueued before reporting success
        val workManager = WorkManager.getInstance(requireContext().applicationContext)
        val accepted = try {
            withContext(Dispatchers.IO) {
                workManager.getWorkInfosForUniqueWork(BackupHelper.BACKUP_RESTORE_WORK_NAME)
                    .get()
                    .any { it.id == downloadWatcher.id }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // fail-open like BackupHelper.isBackupRestoreActive
            Logger.w(LOG_TAG_BACKUP_RESTORE, "err verifying backup enqueue: ${e.message}")
            true
        }
        if (!accepted) {
            Logger.w(
                LOG_TAG_BACKUP_RESTORE,
                "backup request kept out by existing work, reporting in-progress"
            )
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.brbs_backup_restore_in_progress),
                Toast.LENGTH_SHORT
            )
            return false
        }
        observeBackupWorker(downloadWatcher.id)
        return true
    }

    private fun showBackupFailureDialog() {
        val builder = MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.brbs_backup_dialog_failure_title)
        builder.setMessage(R.string.brbs_backup_dialog_failure_message)
        builder.setPositiveButton(getString(R.string.brbs_backup_dialog_failure_positive)) { _, _
            ->
            backup()
        }
        builder.setNegativeButton(getString(R.string.lbl_dismiss)) { _, _ ->
            // no-op
        }

        builder.setCancelable(true)
        builder.create().show()
    }

    private fun showBackupSuccessUi() {
        Utilities.showToastUiCentered(
            requireContext(),
            getString(R.string.brbs_backup_complete_toast),
            Toast.LENGTH_SHORT
        )
    }

    private fun showRestoreSuccessUi() {
        Utilities.showToastUiCentered(
            requireContext(),
            getString(R.string.brbs_restore_complete_toast),
            Toast.LENGTH_LONG
        )
        delay(TimeUnit.MILLISECONDS.toMillis(1000), lifecycleScope) { restartApp(requireContext()) }
    }

    // do a force restart of app, sometimes the database which is restored is throws exception
    // with error code 1032 (DBMOVED), trying to change the moved database to writeable state
    // is also not helping but restarting the app does solve this issue.
    // https://issuetracker.google.com/issues/37047677
    // SQLITE_READONLY_DBMOVED error code indicates that a database cannot be modified because the
    // database file has been moved since it was opened
    private fun restartApp(context: Context) {
        val packageManager: PackageManager = context.packageManager
        val intent = packageManager.getLaunchIntentForPackage(context.packageName)
        val componentName = intent!!.component
        val mainIntent = Intent.makeRestartActivityTask(componentName)
        mainIntent.putExtra(INTENT_RESTART_APP, true)
        context.startActivity(mainIntent)
        Runtime.getRuntime().exit(0)
    }

    private fun showRestoreFailureDialog() {
        val builder = MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.brbs_restore_dialog_failure_title)
        builder.setMessage(R.string.brbs_restore_dialog_failure_message)
        builder.setPositiveButton(getString(R.string.brbs_restore_dialog_failure_positive)) { _, _
            ->
            restore()
        }

        builder.setNegativeButton(getString(R.string.lbl_dismiss)) { _, _ ->
            // no-op
        }

        builder.setCancelable(true)
        builder.create().show()
    }

    private fun showRestoreDialog() {
        val builder = MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.brbs_restore_dialog_title)
        builder.setMessage(R.string.brbs_restore_dialog_message)
        builder.setPositiveButton(getString(R.string.brbs_restore_dialog_positive)) { _, _ ->
            restore()
        }

        builder.setNegativeButton(getString(R.string.lbl_cancel)) { _, _ ->
            // no-op
        }

        builder.setCancelable(true)
        builder.create().show()
    }

    private fun showBackupDialog() {
        val builder = MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.brbs_backup_dialog_title)
        builder.setMessage(R.string.brbs_backup_dialog_message)
        builder.setPositiveButton(getString(R.string.brbs_backup_dialog_positive)) { _, _ ->
            backup()
        }

        builder.setNegativeButton(getString(R.string.lbl_cancel)) { _, _ ->
            // no-op
        }

        builder.setCancelable(true)
        builder.create().show()
    }
}
