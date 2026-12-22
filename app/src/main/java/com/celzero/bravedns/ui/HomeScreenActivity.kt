/*
 * Copyright 2020 RethinkDNS and its authors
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
package com.celzero.bravedns.ui

import android.app.Activity
import android.app.UiModeManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavOptions
import androidx.navigation.fragment.NavHostFragment
import androidx.preference.PreferenceManager
import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkRequest
import com.celzero.bravedns.BuildConfig
import com.celzero.bravedns.NonStoreAppUpdater
import com.celzero.bravedns.R
import com.celzero.bravedns.backup.BackupHelper
import com.celzero.bravedns.backup.BackupHelper.Companion.BACKUP_FILE_EXTN
import com.celzero.bravedns.backup.BackupHelper.Companion.BACKUP_FILE_EXTN_ALPHA
import com.celzero.bravedns.backup.BackupHelper.Companion.INTENT_RESTART_APP
import com.celzero.bravedns.backup.BackupHelper.Companion.INTENT_SCHEME
import com.celzero.bravedns.backup.RestoreAgent
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.AppDatabase
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.database.SmartDnsEndpoint
import com.celzero.bravedns.database.SmartDnsEndpointRepository
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.AppUpdater
import com.celzero.bravedns.service.BraveVPNService
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.InAppMessageProvider
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.ui.activity.PauseActivity
import com.celzero.bravedns.ui.activity.WelcomeActivity
import com.celzero.bravedns.util.AndroidUidConfig
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Constants.Companion.ALPHA_UPDATE_CHECK_URL
import com.celzero.bravedns.util.Constants.Companion.MAX_ENDPOINT
import com.celzero.bravedns.util.Constants.Companion.PKG_NAME_PLAY_STORE
import com.celzero.bravedns.util.FirebaseErrorReporting
import com.celzero.bravedns.util.FirebaseErrorReporting.TOKEN_LENGTH
import com.celzero.bravedns.util.FirebaseErrorReporting.TOKEN_REGENERATION_PERIOD_DAYS
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_APP_UPDATE
import com.celzero.bravedns.util.Logger.LOG_TAG_BACKUP_RESTORE
import com.celzero.bravedns.util.Logger.LOG_TAG_DOWNLOAD
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.NewSettingsManager
import com.celzero.bravedns.util.RemoteFileTagUtil
import com.celzero.bravedns.util.SnackbarHelper.applyTopInsetOnly
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.Themes.Companion.getCurrentTheme
import com.celzero.bravedns.util.UIUtils.openUrl
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.getRandomString
import com.celzero.bravedns.util.Utilities.isAtleastO_MR1
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.Utilities.isPlayStoreFlavour
import com.celzero.bravedns.util.Utilities.isWebsiteFlavour
import com.celzero.bravedns.util.Utilities.showToastUiCentered
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.Manifest
import android.annotation.SuppressLint
import android.net.VpnService
import com.celzero.bravedns.util.Utilities.isAtleast37
import com.celzero.bravedns.util.Utilities.isOtherVpnHasAlwaysOn
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import java.util.Calendar
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

class HomeScreenActivity : BaseActivity(R.layout.activity_home_screen) {
    private val persistentState by inject<PersistentState>()
    private val appUpdateManager by inject<AppUpdater>()
    private val inAppMessageProvider by inject<InAppMessageProvider>()
    private val rdb by inject<RefreshDatabase>()
    private val appConfig by inject<AppConfig>()
    private val smartDnsEndpointRepository by inject<SmartDnsEndpointRepository>()

    // two launchers encode check interactivity at registration; the framework
    // redelivers flow results across recreation/process death
    private val interactiveUpdateFlowLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                Logger.i(LOG_TAG_APP_UPDATE, "update flow accepted")
            } else {
                Logger.w(LOG_TAG_APP_UPDATE, "update flow not completed, opening store page")
                Utilities.openPlayStorePage(this)
            }
        }

    private val silentUpdateFlowLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                Logger.i(LOG_TAG_APP_UPDATE, "auto update flow accepted")
            } else {
                Logger.i(LOG_TAG_APP_UPDATE, "auto update flow not completed, code: ${result.resultCode}")
            }
        }

    // TODO: see if this can be replaced with a more robust solution
    // keep track of when app went to background
    private var appInBackground = false
    private var restoreRestartScheduled: Boolean = false

    // TODO - #324 - Usage of isDarkTheme() in all activities.
    private fun Context.isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                UI_MODE_NIGHT_YES
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        theme.applyStyle(getCurrentTheme(isDarkThemeOn(), persistentState.theme), true)
        super.onCreate(savedInstanceState)

        if (isAtleastO_MR1()) {
            Logger.vv(LOG_TAG_UI, "Setting up window insets for Android 27+")
            val navView = findViewById<View>(R.id.nav_view)
            ViewCompat.setOnApplyWindowInsetsListener(navView) { view, insets ->
                val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                view.updatePadding(bottom = systemBars.bottom) // Add bottom padding to keep icons visible
                WindowInsetsCompat.CONSUMED
            }
            // some OEMs skip the initial inset dispatch on attach
            ViewCompat.requestApplyInsets(navView)
        }

        // hosted fragments apply no top insets of their own
        findViewById<View>(R.id.fragment_container).applyTopInsetOnly()

        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars = Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }

        // do not launch on board activity when app is running on TV
        if (persistentState.firstTimeLaunch && !isAppRunningOnTv()) {
            launchOnboardActivity()
            return
        }

        handleFrostEffectIfNeeded(persistentState.theme)

        val autoStartFromOnboarding =
            intent?.getBooleanExtra(EXTRA_AUTO_START_VPN, false) == true
        intent?.removeExtra(EXTRA_AUTO_START_VPN)

        val freshInstallSetupJob = updateNewVersion()

        setupNavigationItemSelectedListener()

        val isBackupRestore = isBackupOrRestoreIntent()

        // handle intent receiver for backup/restore
        handleIntent()

        if (autoStartFromOnboarding && !isBackupRestore) {
            maybeAutoStartVpnAfterOnboarding(freshInstallSetupJob)
        }

        initUpdateCheck()

        if (!Utilities.isFdroidFlavour()) {
            io {
                if (!InAppBillingHandler.isBillingClientSetup()) {
                    runCatching { InAppBillingHandler.initiate(applicationContext) }
                }
            }
        }

        observeAppState()

        handleOnBackPressed()

        NewSettingsManager.handleNewSettings()

        regenerateFirebaseTokenIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent()
    }

    override fun onResume() {
        super.onResume()
        // if app is coming from background, don't reset the activity stack
        if (appInBackground) {
            appInBackground = false
            Logger.d(LOG_TAG_UI, "app restored from background, maintaining activity stack")
        }
        // Show any pending Play Billing in-app messages (payment recovery, grace-period
        // notices, etc.).  This is a no-op on non-Play flavors.
        inAppMessageProvider.showMessages(this)
    }

    override fun onPendingRestoreRestart() {
        triggerRestoreRestart()
    }

    // check if app running on TV
    private fun isAppRunningOnTv(): Boolean {
        return try {
            val uiModeManager: UiModeManager = getSystemService(UI_MODE_SERVICE) as UiModeManager
            uiModeManager.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        } catch (_: Exception) {
            false
        }
    }

    private fun isInForeground(): Boolean {
        return !this.isFinishing && !this.isDestroyed
    }

    private fun isPostRestorePendingOrRestart(targetIntent: Intent? = this.intent): Boolean {
        if (targetIntent?.getBooleanExtra(INTENT_RESTART_APP, false) == true) return true
        return PreferenceManager.getDefaultSharedPreferences(this)
            .getBoolean(BackupHelper.PREF_PENDING_POST_RESTORE, false)
    }

    private fun isBackupFileUri(uri: Uri?): Boolean {
        if (uri == null) return false
        val name = BackupHelper.getBackupFileNameFromUri(this, uri)
        if (name.endsWith(BACKUP_FILE_EXTN, ignoreCase = true) ||
            name.endsWith(BACKUP_FILE_EXTN_ALPHA, ignoreCase = true)
        ) {
            return true
        }
        val path = uri.path.orEmpty()
        return path.endsWith(BACKUP_FILE_EXTN, ignoreCase = true) ||
            path.endsWith(BACKUP_FILE_EXTN_ALPHA, ignoreCase = true)
    }

    private fun handleIntent() {
        val currentIntent = this.intent ?: return
        val scheme = currentIntent.scheme
        val isSupportedFileScheme =
            scheme.equals(INTENT_SCHEME, ignoreCase = true) ||
                scheme.equals("file", ignoreCase = true)

        if (isSupportedFileScheme && currentIntent.data != null) {
            val uri = currentIntent.data
            currentIntent.data = null
            if (isBackupFileUri(uri)) {
                Logger.i(LOG_TAG_UI, "handleIntent: backup intent")
                handleRestoreProcess(uri)
            } else {
                Logger.i(LOG_TAG_UI, "handleIntent: non-backup uri intent ($uri)")
                val expectedExtension =
                    if (Utilities.isAlphaBuild()) BACKUP_FILE_EXTN_ALPHA else BACKUP_FILE_EXTN
                showToastUiCentered(
                    this,
                    getString(R.string.brbs_restore_invalid_file, expectedExtension),
                    Toast.LENGTH_LONG
                )
            }
        } else if (isSupportedFileScheme) {
            Logger.i(LOG_TAG_UI, "handleIntent: restore intent with null data")
            showToastUiCentered(
                this,
                getString(R.string.brbs_restore_no_uri_toast),
                Toast.LENGTH_SHORT
            )
        }

        if (isPostRestorePendingOrRestart(currentIntent)) {
            currentIntent.removeExtra(INTENT_RESTART_APP)
            Logger.i(LOG_TAG_UI, "Restart from restore, so refreshing app database...")
            io {
                // post-restore DB work must run here (fresh Room connections, post
                // process restart): the restore worker's close()/reopen() cycle
                // permanently poisons the previous process' RoomDatabase instances
                if (
                    !Utilities.hasRemoteBlocklists(
                        applicationContext,
                        persistentState.remoteBlocklistTimestamp
                    )
                ) {
                    RemoteFileTagUtil.moveFileToLocalDir(applicationContext, persistentState)
                } else {
                    RethinkBlocklistManager.readJson(
                        applicationContext,
                        RethinkBlocklistManager.DownloadType.REMOTE,
                        persistentState.remoteBlocklistTimestamp
                    )
                }

                if (
                    persistentState.localBlocklistTimestamp > Constants.INIT_TIME_MS &&
                        !Utilities.hasLocalBlocklists(
                            applicationContext,
                            persistentState.localBlocklistTimestamp
                        )
                ) {
                    Logger.i(
                        LOG_TAG_UI,
                        "Local blocklist files missing after restore (ts=${persistentState.localBlocklistTimestamp}); disabling local blocklist until re-downloaded"
                    )
                    persistentState.localBlocklistTimestamp = Constants.INIT_TIME_MS
                    persistentState.blocklistEnabled = false
                }

                RestoreAgent.reconcileSubscriptionEntries(get<AppDatabase>())
                rdb.refresh(RefreshDatabase.ACTION_REFRESH_RESTORE) {
                    PreferenceManager.getDefaultSharedPreferences(applicationContext)
                        .edit(commit = true) {
                            putBoolean(BackupHelper.PREF_PENDING_POST_RESTORE, false)
                        }
                }
            }
        }
    }

    private fun handleRestoreProcess(uri: Uri?) {
        if (uri == null) {
            showToastUiCentered(
                this,
                getString(R.string.brbs_restore_no_uri_toast),
                Toast.LENGTH_SHORT
            )
            return
        }

        // alpha builds accept only .rbka backups, other builds only .rbk
        val expectedExtension =
            if (Utilities.isAlphaBuild()) BACKUP_FILE_EXTN_ALPHA else BACKUP_FILE_EXTN
        val fileName =
            BackupHelper.getBackupFileNameFromUri(this, uri).ifBlank {
                uri.path?.substringAfterLast('/').orEmpty()
            }
        if (fileName.isNotBlank() && !fileName.endsWith(expectedExtension, ignoreCase = true)) {
            Logger.w(
                LOG_TAG_UI,
                "invalid backup file selected: $fileName, expected extension: $expectedExtension"
            )
            showToastUiCentered(
                this,
                getString(R.string.brbs_restore_invalid_file, expectedExtension),
                Toast.LENGTH_LONG
            )
            return
        }

        showRestoreDialog(uri)
    }

    private fun regenerateFirebaseTokenIfNeeded() {
        if (Utilities.isFdroidFlavour()) return
        if (!persistentState.firebaseErrorReportingEnabled) return

        val now = System.currentTimeMillis()
        val fortyFiveDaysMs = TimeUnit.DAYS.toMillis(TOKEN_REGENERATION_PERIOD_DAYS)

        var token = persistentState.firebaseUserToken
        var ts = persistentState.firebaseUserTokenTimestamp
        if (token.isBlank() || now - ts > fortyFiveDaysMs) {
            token = getRandomString(TOKEN_LENGTH)
            ts = now
            persistentState.firebaseUserToken = token
            persistentState.firebaseUserTokenTimestamp = ts
            FirebaseErrorReporting.setUserId(token)
        }
    }

    private fun showRestoreDialog(uri: Uri) {
        if (!isInForeground()) return

        val builder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.brbs_restore_dialog_title)
        builder.setMessage(R.string.brbs_restore_dialog_message)
        builder.setPositiveButton(getString(R.string.brbs_restore_dialog_positive)) { _, _ ->
            startAndObserveRestore(uri)
        }

        builder.setNegativeButton(getString(R.string.lbl_cancel)) { _, _ ->
            // no-op
        }

        builder.setCancelable(true)
        val dialog = builder.create()
        dialog.show()
    }

    private fun startAndObserveRestore(fileUri: Uri) {
        lifecycleScope.launch {
            val active = withContext(Dispatchers.IO) {
                BackupHelper.isBackupRestoreActive(this@HomeScreenActivity)
            }
            if (active) {
                Logger.w(LOG_TAG_BACKUP_RESTORE, "backup/restore already active, dropping restore")
                showToastUiCentered(
                    this@HomeScreenActivity,
                    getString(R.string.brbs_backup_restore_in_progress),
                    Toast.LENGTH_SHORT
                )
                return@launch
            }
            try {
                contentResolver.takePersistableUriPermission(
                    fileUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Non-persistable URI grants still remain valid for the active process/worker
            }
            Logger.i(LOG_TAG_BACKUP_RESTORE, "invoke worker to initiate the restore process")
            val data = Data.Builder()
            data.putString(BackupHelper.DATA_BUILDER_RESTORE_URI, fileUri.toString())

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
            // unique work shared with backup: a concurrent backup or restore would
            // close/copy the same database files and corrupt them
            val workManager = WorkManager.getInstance(applicationContext)
            workManager.enqueueUniqueWork(
                BackupHelper.BACKUP_RESTORE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                importWorker
            )
            val accepted = try {
                withContext(Dispatchers.IO) {
                    workManager.getWorkInfosForUniqueWork(BackupHelper.BACKUP_RESTORE_WORK_NAME)
                        .get()
                        .any { it.id == importWorker.id }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                true
            }
            if (!accepted) {
                showToastUiCentered(
                    this@HomeScreenActivity,
                    getString(R.string.brbs_backup_restore_in_progress),
                    Toast.LENGTH_SHORT
                )
                return@launch
            }
            observeRestoreWorker(importWorker.id)
        }
    }

    private fun observeRestoreWorker(workId: java.util.UUID?) {
        if (workId == null) return
        val workManager = WorkManager.getInstance(this.applicationContext)

        // observe by id, not by tag: the tag query also returns terminal WorkInfos of
        // previous restore attempts and emits them immediately upon registration
        // (pruneWork is async). Reacting to a stale FAILED/CANCELLED info here cancelled
        // the just-started, running restore (JobCancellationException inside the worker).
        workManager.getWorkInfoByIdLiveData(workId).observe(this) { workInfo ->
            if (workInfo == null) return@observe
            Logger.i(
                LOG_TAG_BACKUP_RESTORE,
                "WorkManager state: ${workInfo.state} for ${RestoreAgent.TAG}"
            )
            if (WorkInfo.State.SUCCEEDED == workInfo.state) {
                val logsSkipped = workInfo.outputData.getBoolean(BackupHelper.DATA_LOGS_SKIPPED, false)
                triggerRestoreRestart(logsSkipped)
            } else if (
                WorkInfo.State.CANCELLED == workInfo.state ||
                WorkInfo.State.FAILED == workInfo.state
            ) {
                val reason = workInfo.outputData.getString(BackupHelper.DATA_ERROR_REASON)
                val msgRes = BackupHelper.resolveRestoreErrorMessageRes(reason)
                showToastUiCentered(
                    this,
                    getString(msgRes),
                    Toast.LENGTH_LONG
                )
                // no cancelAllWorkByTag here: the observed work is already terminal and
                // a tag-scoped cancel would only kill a different, running restore
                workManager.pruneWork()
                if (
                    BackupHelper.isRestoreRestartPending &&
                    !BackupHelper.isRestoreRestartScheduled &&
                    !restoreRestartScheduled
                ) {
                    restoreRestartScheduled = true
                    BackupHelper.scheduleAppRestart(applicationContext)
                }
            } else { // state == enqueued, running, blocked
                // no-op
            }
        }
    }

    private fun triggerRestoreRestart(logsSkipped: Boolean = false) {
        if (BackupHelper.isRestoreRestartScheduled || restoreRestartScheduled) return
        restoreRestartScheduled = true
        val toastRes =
            if (logsSkipped) R.string.brbs_restore_complete_logs_skipped_toast
            else R.string.brbs_restore_complete_toast
        showToastUiCentered(
            this,
            getString(toastRes),
            Toast.LENGTH_LONG
        )
        WorkManager.getInstance(applicationContext).pruneWork()
        // restart the app so that Room gets fresh SQLite connections
        BackupHelper.scheduleAppRestart(applicationContext)
    }

    private fun observeAppState() {
        VpnController.connectionStatus.observe(this) {
            if (it == BraveVPNService.State.PAUSED) {
                startActivity(Intent().setClass(this, PauseActivity::class.java))
                finish()
            }
        }
    }

    private fun removeThisMethod() {
        persistentState.goMaxMemory = -1L

        // change the persistent state for defaultDnsUrl, if its google.com (only for v055d)
        // TODO: remove this post v054.
        // this is to fix the default dns url, as the default dns url is changed from
        // dns.google.com to dns.google. In servers.xml default ips available for dns.google
        // so changing the default dns url to dns.google
        if (persistentState.defaultDnsUrl.contains("dns.google.com")) {
            persistentState.defaultDnsUrl = Constants.DEFAULT_DNS_LIST[2].url
        }
        if (!isPostRestorePendingOrRestart(this.intent)) {
            moveRemoteBlocklistFileFromAsset()
        }

        try {
            io {
                rdb.addNewApp(AndroidUidConfig.ANDROID.uid)
                rdb.addNewApp(AndroidUidConfig.SYSTEM.uid)
                rdb.addNewApp(AndroidUidConfig.RADIO.uid)
                rdb.addNewApp(AndroidUidConfig.MEDIA.uid)
                rdb.addNewApp(AndroidUidConfig.MDNSR.uid)
                rdb.addNewApp(AndroidUidConfig.GPS.uid)
                rdb.addNewApp(AndroidUidConfig.DNS.uid)
            }
        } catch (e: Exception) {
            Logger.w(LOG_TAG_UI, "err adding new app: ${e.message}", e)
        }

        // reset the local blocklist download from android download manager to custom in v055o
        persistentState.useCustomDownloadManager = true

        // migrate smart dns users to the "No Filter" option, remove this post v057.
        io { migrateSmartDnsSelectionIfNeeded() }

        // delete residue wgs from database, remove this post v055o
        io { WireguardManager.deleteResidueWgs() }
        // reset the plus url to empty if it is set as /rec
        io {
            val rpe = appConfig.getRethinkPlusEndpoint()
            val url = rpe?.url ?: return@io
            if (url == "https://max.rethinkdns.com/rec" || url == "https://rplus.rethinkdns.com/rec") {
                val newUrl = if (rpe.url.contains(MAX_ENDPOINT)) {
                    Constants.RETHINK_BASE_URL_MAX
                } else {
                    Constants.RETHINK_BASE_URL_SKY
                }
                appConfig.updateRethinkEndpoint(Constants.RETHINK_DNS_PLUS, newUrl, 0)
            }
        }
    }

    // v057: previously smart dns was a single selection stored only in persistent state
    // with no per-option record. now the options live in the SmartDnsEndpoint table
    private suspend fun migrateSmartDnsSelectionIfNeeded() {
        try {
            // user did not use smart dns previously, nothing to migrate
            if (!appConfig.isSmartDnsEnabled()) return

            val endpoints = smartDnsEndpointRepository.getSmartDnsEndpoints()

            val target = endpoints.firstOrNull { SmartDnsEndpoint.isPrivacyMode(it.dnsMode) } ?: return

            val selected = appConfig.getSelectedSmartDnsEndpoint()
            if (selected != null &&
                (!isPlayStoreFlavour() || !SmartDnsEndpoint.isNoFilterMode(selected.dnsMode))
            ) return

            Logger.i(LOG_TAG_UI, "migrating smart dns selection (id: ${target.id})")
            appConfig.enableSmartDns(target.id)
        } catch (e: Exception) {
            Logger.w(LOG_TAG_UI, "err migrating smart dns selection: ${e.message}", e)
        }
    }

    private suspend fun setDefaultSmartDnsPrivacyForNewInstalls() {
        try {
            if (!appConfig.isRethinkDnsConnected()) return

            val privacy = smartDnsEndpointRepository.getSmartDnsEndpoints()
                .firstOrNull { SmartDnsEndpoint.isPrivacyMode(it.dnsMode) } ?: return

            Logger.i(LOG_TAG_UI, "defaulting new install to smart dns privacy (id: ${privacy.id})")
            appConfig.enableSmartDns(privacy.id)
        } catch (e: Exception) {
            Logger.w(LOG_TAG_UI, "err setting default smart dns: ${e.message}", e)
        }
    }

    // fixme: find a cleaner way to implement this, move this to some other place
    private fun moveRemoteBlocklistFileFromAsset() {
        io {
            // already there is a remote blocklist file available
            if (
                persistentState.remoteBlocklistTimestamp >
                Constants.PACKAGED_REMOTE_FILETAG_TIMESTAMP &&
                Utilities.hasRemoteBlocklists(
                    this@HomeScreenActivity,
                    persistentState.remoteBlocklistTimestamp
                )
            ) {
                RethinkBlocklistManager.readJson(
                    this,
                    RethinkBlocklistManager.DownloadType.REMOTE,
                    persistentState.remoteBlocklistTimestamp
                )
                return@io
            }

            RemoteFileTagUtil.moveFileToLocalDir(this.applicationContext, persistentState)
        }
    }

    private fun launchOnboardActivity() {
        val onboardIntent = Intent(this, WelcomeActivity::class.java)
        intent?.data?.let { uri ->
            onboardIntent.setDataAndType(uri, intent?.type)
            onboardIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        intent?.extras?.let { onboardIntent.putExtras(it) }
        startActivity(onboardIntent)
        finish()
    }

    private fun isBackupOrRestoreIntent(): Boolean {
        val currentIntent = this.intent ?: return false
        return currentIntent.scheme?.equals(INTENT_SCHEME, ignoreCase = true) == true ||
            currentIntent.scheme?.equals("file", ignoreCase = true) == true ||
            isPostRestorePendingOrRestart(currentIntent)
    }

    @SuppressLint("InlinedApi")
    private fun maybeAutoStartVpnAfterOnboarding(setupJob: Job?) {
        lifecycleScope.launch(Dispatchers.IO) {
            setupJob?.join()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (VpnController.state().activationRequested) return@withContext
                if (isOtherVpnHasAlwaysOn(this@HomeScreenActivity)) return@withContext
                if (
                    isAtleast37() &&
                    ContextCompat.checkSelfPermission(
                        this@HomeScreenActivity,
                        Manifest.permission.ACCESS_LOCAL_NETWORK
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    return@withContext
                }
                val canStart = try {
                    VpnService.prepare(this@HomeScreenActivity) == null
                } catch (_: Exception) {
                    false
                }
                if (canStart) {
                    Logger.i(LOG_TAG_UI, "Auto-starting VPN after onboarding completion")
                    VpnController.start(this@HomeScreenActivity)
                }
            }
        }
    }

    private fun updateNewVersion(): Job? {
        if (!isNewVersion()) return null

        val prevVersion = persistentState.appVersion
        // no need to show new settings on first time launch
        if (persistentState.appVersion != 0) {
            // if app version is not 0, then it means the app is updated
            NewSettingsManager.initializeNewSettings()
            Logger.i(LOG_TAG_UI, "app version already set, so its update, showing new settings")
        }
        val version = getLatestVersion()
        Logger.i(LOG_TAG_UI, "new version detected, updating the app version, version: $version")
        persistentState.appVersion = version
        persistentState.showWhatsNewChip = true
        persistentState.appUpdateTimeTs = System.currentTimeMillis()

        val setupJob = if (prevVersion <= 53) {
            val rethinkUid = android.os.Process.myUid()
            val needsSmartDnsDefault = prevVersion == 0 && isPlayStoreFlavour()
            lifecycleScope.launch(Dispatchers.IO) {
                // 53-v055u, exempt rethink as the firewall rules is now stricter compared to prev versions.
                // remove this if we have a proper ui to communicate those to users.
                FirewallManager.exemptRethinkApp(rethinkUid)
                if (needsSmartDnsDefault) {
                    setDefaultSmartDnsPrivacyForNewInstalls()
                }
            }
        } else {
            null
        }

        // FIXME: remove this post v054
        removeThisMethod()
        return setupJob
    }

    private fun isNewVersion(): Boolean {
        val versionStored = persistentState.appVersion
        val version = getLatestVersion()
        return (version != 0 && version != versionStored)
    }

    private fun getLatestVersion(): Int {
        Logger.i(LOG_TAG_UI, "base version code: ${BuildConfig.BASE_VERSION_CODE}")
        return BuildConfig.BASE_VERSION_CODE
    }

    // FIXME - Move it to Android's built-in WorkManager
    private fun initUpdateCheck() {
        if (!isUpdateRequired()) return

        val diff = System.currentTimeMillis() - persistentState.lastAppUpdateCheck

        val daysElapsed = TimeUnit.MILLISECONDS.toDays(diff)
        Logger.i(LOG_TAG_UI, "App update check initiated, number of days: $daysElapsed")
        if (daysElapsed <= 1L) return

        checkForUpdate()
    }

    private fun isUpdateRequired(): Boolean {
        val calendar: Calendar = Calendar.getInstance()
        val day: Int = calendar.get(Calendar.DAY_OF_WEEK)
        return (day == Calendar.FRIDAY || day == Calendar.SATURDAY) &&
                persistentState.checkForAppUpdate
    }

    fun checkForUpdate(
        isInteractive: AppUpdater.UserPresent = AppUpdater.UserPresent.NONINTERACTIVE
    ) {
        // do not check for debug builds
        if (BuildConfig.DEBUG) return

        //  alpha testers get updates via direct distribution, take to the url
        if (Utilities.isAlphaBuild()) {
            if (isInteractive == AppUpdater.UserPresent.INTERACTIVE) {
                Logger.i(LOG_TAG_APP_UPDATE, "update check skipped for alpha build")
                openUrl(this, ALPHA_UPDATE_CHECK_URL)
                return
            } else {
                Logger.i(LOG_TAG_APP_UPDATE, "non interactive update check skipped for alpha build")
                return
            }
        }

        // Check updates only for play store / website version. Not fDroid.
        if (!isPlayStoreFlavour() && !isWebsiteFlavour()) {
            Logger.i(LOG_TAG_APP_UPDATE, "update check not for ${BuildConfig.FLAVOR}")
            return
        }

        val launcher =
            if (isInteractive == AppUpdater.UserPresent.INTERACTIVE) interactiveUpdateFlowLauncher
            else silentUpdateFlowLauncher
        val startFlow: (IntentSender) -> Unit = { sender ->
            launcher.launch(IntentSenderRequest.Builder(sender).build())
        }

        if (isGooglePlayServicesAvailable() && isPlayStoreFlavour()) {
            try {
                appUpdateManager.checkForAppUpdate(
                    isInteractive,
                    this,
                    installStateUpdatedListener,
                    startFlow
                )
            } catch (e: Exception) {
                Logger.crash(LOG_TAG_APP_UPDATE, "err in app update check: ${e.message}", e)
                runOnUiThread {
                    showDownloadDialog(UpdateDialogType.CHECK_FAILED)
                }
            }
        } else {
            try {
                get<NonStoreAppUpdater>()
                    .checkForAppUpdate(
                        isInteractive,
                        this,
                        installStateUpdatedListener,
                        startFlow
                    ) // Always web updater
            } catch (e: Exception) {
                Logger.e(LOG_TAG_APP_UPDATE, "Error in app (web) update check: ${e.message}", e)
                runOnUiThread {
                    showDownloadDialog(UpdateDialogType.CHECK_FAILED)
                }
            }
        }
    }

    private fun isGooglePlayServicesAvailable(): Boolean {
        // applicationInfo.enabled - When false, indicates that all components within
        // this application are considered disabled, regardless of their individually set enabled
        // status.
        // TODO: prompt dialog to user that Playservice is disabled, so switch to update
        // check for website
        return Utilities.getApplicationInfo(this, PKG_NAME_PLAY_STORE)?.enabled == true
    }

    private val installStateUpdatedListener =
        object : AppUpdater.InstallStateListener {
            override fun onStateUpdate(state: AppUpdater.InstallState) {
                Logger.i(LOG_TAG_APP_UPDATE, "InstallStateUpdatedListener: state: " + state.status)
                when (state.status) {
                    AppUpdater.InstallStatus.DOWNLOADED -> {
                        showUpdateCompleteSnackbar()
                    }
                    AppUpdater.InstallStatus.INSTALLED -> {
                        Logger.i(LOG_TAG_APP_UPDATE, "InstallStateUpdatedListener: Update installed")
                        appUpdateManager.unregisterListener(this)
                    }
                    AppUpdater.InstallStatus.FAILED -> {
                        Logger.e(LOG_TAG_APP_UPDATE, "InstallStateUpdatedListener: Update failed")
                        appUpdateManager.unregisterListener(this)
                    }
                    AppUpdater.InstallStatus.CANCELED -> {
                        Logger.i(LOG_TAG_APP_UPDATE, "InstallStateUpdatedListener: Update canceled")
                        appUpdateManager.unregisterListener(this)
                    }
                    AppUpdater.InstallStatus.DOWNLOADING -> {
                        Logger.i(LOG_TAG_APP_UPDATE, "InstallStateUpdatedListener: Downloading...")
                    }
                    AppUpdater.InstallStatus.INSTALLING -> {
                        Logger.i(LOG_TAG_APP_UPDATE, "InstallStateUpdatedListener: Installing...")
                    }
                    AppUpdater.InstallStatus.PENDING -> {
                        Logger.i(LOG_TAG_APP_UPDATE, "InstallStateUpdatedListener: Pending...")
                    }
                    else -> {
                        Logger.i(LOG_TAG_APP_UPDATE, "InstallStateUpdatedListener: Unknown state: ${state.status}")
                    }
                }
            }

            override fun onUpdateCheckFailed(
                installSource: AppUpdater.InstallSource,
                isInteractive: AppUpdater.UserPresent
            ) {
                runOnUiThread {
                    if (isInteractive == AppUpdater.UserPresent.INTERACTIVE) {
                        showDownloadDialog(UpdateDialogType.CHECK_FAILED)
                    }
                }
            }

            override fun onUpToDate(
                installSource: AppUpdater.InstallSource,
                isInteractive: AppUpdater.UserPresent
            ) {
                runOnUiThread {
                    if (isInteractive == AppUpdater.UserPresent.INTERACTIVE) {
                        showDownloadDialog(UpdateDialogType.UP_TO_DATE)
                    }
                }
            }

            override fun onUpdateAvailable(installSource: AppUpdater.InstallSource) {
                runOnUiThread {
                    if (installSource == AppUpdater.InstallSource.STORE) {
                        showDownloadDialog(UpdateDialogType.UPDATE_AVAILABLE_STORE)
                    } else {
                        showDownloadDialog(UpdateDialogType.UPDATE_AVAILABLE_OTHER)
                    }
                }
            }

            override fun onUpdateQuotaExceeded(installSource: AppUpdater.InstallSource) {
                runOnUiThread {
                    showDownloadDialog(UpdateDialogType.QUOTA_EXCEEDED)
                }
            }
        }

    private fun showUpdateCompleteSnackbar() {
        try {
            val container: View = findViewById(R.id.container)
            val snack =
                Snackbar.make(
                    container,
                    getString(R.string.update_complete_snack_message),
                    Snackbar.LENGTH_INDEFINITE
                )
            snack.setAction(getString(R.string.update_complete_action_snack)) {
                appUpdateManager.completeUpdate()
            }
            snack.show()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_UI, "err showing update complete snackbar: ${e.message}", e)
        }
    }

    private enum class UpdateDialogType {
        UPDATE_AVAILABLE_STORE,
        UPDATE_AVAILABLE_OTHER,
        UP_TO_DATE,
        CHECK_FAILED,
        QUOTA_EXCEEDED
    }

    private fun showDownloadDialog(type: UpdateDialogType) {
        if (!isInForeground()) return

        val builder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)

        when (type) {
            UpdateDialogType.UPDATE_AVAILABLE_STORE -> {
                builder.setTitle(R.string.download_update_dialog_title)
                builder.setMessage(R.string.download_update_dialog_message_play)
                // modal: user must pick update-now or remind-later
                builder.setCancelable(false)
                builder.setPositiveButton(getString(R.string.hs_download_positive_play_store)) { dialogInterface, _ ->
                    Utilities.openPlayStorePage(this)
                    dialogInterface.dismiss()
                }
                builder.setNegativeButton(getString(R.string.hs_download_negative_default)) { dialogInterface, _ ->
                    persistentState.lastAppUpdateCheck = System.currentTimeMillis()
                    dialogInterface.dismiss()
                }
            }
            UpdateDialogType.UPDATE_AVAILABLE_OTHER -> {
                builder.setTitle(R.string.download_update_dialog_title)
                builder.setMessage(R.string.download_update_dialog_message)
                builder.setCancelable(false)
                builder.setPositiveButton(getString(R.string.hs_download_positive_website)) { dialogInterface, _ ->
                    initiateDownload()
                    dialogInterface.dismiss()
                }
                builder.setNegativeButton(getString(R.string.hs_download_negative_default)) { dialogInterface, _ ->
                    persistentState.lastAppUpdateCheck = System.currentTimeMillis()
                    dialogInterface.dismiss()
                }
            }
            UpdateDialogType.UP_TO_DATE -> {
                builder.setTitle(R.string.download_update_dialog_message_ok_title)
                builder.setMessage(R.string.download_update_dialog_message_ok)
                builder.setCancelable(true)
                builder.setPositiveButton(getString(R.string.hs_download_positive_default)) { dialogInterface, _ ->
                    dialogInterface.dismiss()
                }
            }
            UpdateDialogType.CHECK_FAILED -> {
                builder.setTitle(R.string.download_update_dialog_failure_title)
                builder.setMessage(R.string.download_update_dialog_failure_message)
                builder.setCancelable(true)
                builder.setPositiveButton(getString(R.string.hs_download_positive_default)) { dialogInterface, _ ->
                    dialogInterface.dismiss()
                }
            }
            UpdateDialogType.QUOTA_EXCEEDED -> {
                builder.setTitle(R.string.download_update_dialog_trylater_title)
                builder.setMessage(R.string.download_update_dialog_trylater_message)
                builder.setCancelable(true)
                builder.setPositiveButton(getString(R.string.hs_download_positive_default)) { dialogInterface, _ ->
                    dialogInterface.dismiss()
                }
            }
        }

        try {
            val dialog = builder.create()
            dialog.show()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_UI, "err showing download dialog: ${e.message}", e)
        }
    }

    private fun initiateDownload() {
        try {
            val url = Constants.RETHINK_APP_DOWNLOAD_LINK
            val uri = url.toUri()
            val intent = Intent(Intent.ACTION_VIEW)
            intent.data = uri
            intent.addCategory(Intent.CATEGORY_BROWSABLE)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            showToastUiCentered(this, getString(R.string.no_browser_error), Toast.LENGTH_SHORT)
            Logger.w(Logger.LOG_TAG_VPN, "err opening rethink download link: ${e.message}", e)
        }
    }

    override fun onStop() {
        super.onStop()
        try {
            appUpdateManager.unregisterListener(installStateUpdatedListener)
        } catch (e: IllegalArgumentException) {
            Logger.w(LOG_TAG_DOWNLOAD, "Unregister receiver exception")
        }
        // mark that app is going to background
        appInBackground = true
        Logger.v(LOG_TAG_UI, "home screen activity is stopped, app going to background")
    }

    private fun handleOnBackPressed() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val currentId =
                        (supportFragmentManager.findFragmentById(R.id.fragment_container) as? NavHostFragment)
                            ?.navController?.currentDestination?.id
                    val homeId = R.id.homeScreenFragment

                    when {
                        currentId == homeId -> {
                            finish()
                        }
                        else -> {
                            // Navigate home via the item-selected listener; an
                            // extra navigate here would replace the fragment twice.
                            val btmNavView = findViewById<BottomNavigationView>(R.id.nav_view)
                            btmNavView.selectedItemId = homeId
                        }
                    }
                }
            }
        )
    }


    private fun bottomNavNavOptions(popUpTo: Int, inclusive: Boolean): NavOptions =
        NavOptions.Builder()
            .setPopUpTo(popUpTo, inclusive)
            .build()

    /**
     * Cached subscription state; routes valid and expired non-revoked users to
     * `R.id.rethinkPlusDashboardFragment` (`ServerSelectionFragment`), where expired users
     * see the locked recovery/resubscribe dashboard. `NoPurchase` and `Revoked` still route
     * to `R.id.rethinkPlus` (`RethinkPlusFragment`).
     */
    private fun isRpnEntitled(): Boolean =
        try {
            RpnProxyManager.hasValidSubscription() || RpnProxyManager.hasExpiredSubscription()
        } catch (e: Exception) {
            Logger.w(LOG_TAG_UI, "isRpnEntitled: subscription check failed: ${e.message}", e)
            false
        }

    private fun setupNavigationItemSelectedListener() {
        val btmNavView = findViewById<BottomNavigationView>(R.id.nav_view) ?: run {
            Logger.w(LOG_TAG_UI, "setupNavigationItemSelectedListener: BottomNavigationView not found")
            return
        }

        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.fragment_container) as? NavHostFragment
        val navController = navHostFragment?.navController ?: run {
            Logger.w(LOG_TAG_UI, "setupNavigationItemSelectedListener: NavController not found")
            return
        }

        val homeId = R.id.homeScreenFragment

        // Keep the rethinkPlus bottom-nav item highlighted whenever the user is on the
        // dashboard (a child destination of rethinkPlus that is not itself a menu item).
        navController.addOnDestinationChangedListener { _, destination, _ ->
            when (destination.id) {
                R.id.rethinkPlusDashboardFragment -> {
                    // Dashboard is a child of the rethinkPlus flow keep rethinkPlus checked.
                    btmNavView.menu.findItem(R.id.rethinkPlus)?.isChecked = true
                }
                R.id.rethinkPlus,
                R.id.homeScreenFragment,
                R.id.summaryStatisticsFragment,
                R.id.configureFragment,
                R.id.aboutFragment -> {
                    // These are direct menu items: BottomNavigationView updates isChecked
                    // automatically when selectedItemId is set; nothing extra needed here.
                }
                else -> { /* other destinations: no bottom-nav highlight change */ }
            }
        }

        btmNavView.setOnItemSelectedListener { item ->
            val currentId = navController.currentDestination?.id

            // Prevent re-navigating if we are already on this destination (or its child).
            // For rethinkPlus this also covers rethinkPlusDashboardFragment.
            val alreadyThere = when (item.itemId) {
                R.id.rethinkPlus ->
                    currentId == R.id.rethinkPlus || currentId == R.id.rethinkPlusDashboardFragment
                else -> currentId == item.itemId
            }
            if (alreadyThere) return@setOnItemSelectedListener false

            // Defer so the selector animation renders before fragment inflation.
            btmNavView.post {
                when (item.itemId) {
                    R.id.rethinkPlus -> {
                        // RPN is not available in alpha builds; show a "coming soon"
                        // toast and stay on the current destination.
                        if (Utilities.isAlphaBuild()) {
                            showToastUiCentered(
                                this,
                                getString(R.string.coming_soon_toast),
                                Toast.LENGTH_SHORT
                            )
                            return@post
                        }
                        // Entitled users skip the purchase screen entirely.
                        if (isRpnEntitled()) {
                            navController.navigate(
                                R.id.rethinkPlusDashboardFragment,
                                null,
                                bottomNavNavOptions(homeId, false)
                            )
                        } else {
                            navController.navigate(
                                R.id.rethinkPlus,
                                null,
                                bottomNavNavOptions(homeId, false)
                            )
                        }
                    }

                    homeId -> {
                        navController.navigate(
                            homeId,
                            null,
                            bottomNavNavOptions(homeId, true)
                        )
                    }

                    else -> {
                        navController.navigate(
                            item.itemId,
                            null,
                            bottomNavNavOptions(homeId, false)
                        )
                    }
                }
            }
            true
        }

        // Tapping an already-selected tab is a no-op (don't re-navigate or recreate).
        btmNavView.setOnItemReselectedListener { /* intentional no-op */ }
    }

    private fun io(f: suspend () -> Unit) {
        lifecycleScope.launch(Dispatchers.IO) { f() }
    }

    companion object {
        const val EXTRA_AUTO_START_VPN = "extra_auto_start_vpn"
    }
}
