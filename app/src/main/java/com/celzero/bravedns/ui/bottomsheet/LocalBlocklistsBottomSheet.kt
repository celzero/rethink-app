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
import com.celzero.bravedns.util.Logger.LOG_TAG_DNS
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import android.content.DialogInterface
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.celzero.bravedns.ui.compose.RethinkTheme
import com.celzero.bravedns.ui.compose.blocklists.*
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.celzero.bravedns.R
import com.celzero.bravedns.customdownloader.LocalBlocklistCoordinator
import com.celzero.bravedns.download.AppDownloadManager
import com.celzero.bravedns.download.DownloadConstants
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.scheduler.WorkScheduler
import com.celzero.bravedns.ui.activity.ConfigureRethinkBasicActivity
import com.celzero.bravedns.ui.fragment.DnsSettingsFragment
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Constants.Companion.INIT_TIME_MS
import com.celzero.bravedns.util.Constants.Companion.LOCAL_BLOCKLIST_DOWNLOAD_FOLDER_NAME
import com.celzero.bravedns.util.Constants.Companion.RETHINK_SEARCH_URL
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.Themes.Companion.getBottomSheetCurrentTheme
import com.celzero.bravedns.util.UIUtils.clipboardCopy
import com.celzero.bravedns.util.UIUtils.fetchToggleBtnColors
import com.celzero.bravedns.util.UIUtils.openUrl
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.blocklistCanonicalPath
import com.celzero.bravedns.util.Utilities.convertLongToTime
import com.celzero.bravedns.util.Utilities.deleteRecursive
import com.celzero.bravedns.util.Utilities.hasLocalBlocklists
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import java.io.File

class LocalBlocklistsBottomSheet : BaseBottomSheetDialogFragment() {
    private var b = LocalBlocklistsState()
    private var viewAvailable = false

    private val persistentState by inject<PersistentState>()
    private val appDownloadManager by inject<AppDownloadManager>()
    private val appScope by inject<CoroutineScope>()

    private var dismissListener: OnBottomSheetDialogFragmentDismiss? = null

    // work observers are attached once per sheet instance, either when the sheet opens
    // with a download already running, or when the user starts one from this sheet
    private var workObserversRegistered = false

    companion object {
        // Alpha values for button states
        private const val BUTTON_ALPHA_DISABLED = 0.5f
        private const val TAG = "LocalBlocklistsBottomSheet"
    }

    override fun getTheme(): Int =
        getBottomSheetCurrentTheme(isDarkThemeOn(), persistentState.theme)

    interface OnBottomSheetDialogFragmentDismiss {
        fun onBtmSheetDismiss()
    }

    fun setDismissListener(listener: DnsSettingsFragment) {
        dismissListener = listener
    }

    private fun isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        b = LocalBlocklistsState()
        viewAvailable = true
        return ComposeView(inflater.context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { RethinkTheme { LocalBlocklistsScreen(b) } }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        viewAvailable = false
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        dismissListener?.onBtmSheetDismiss()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.window?.let { window ->
            Themes.applyBottomSheetSystemBarAppearance(window, isDarkThemeOn(), persistentState.theme)
        }
        Logger.i(LOG_TAG_DNS, "$TAG; onViewCreated")
        updateLocalBlocklistUi()
        init()
        reflectOngoingDownloadUi()
        initializeObservers()
        initializeClickListeners()
    }

    // WorkManager's getWorkInfosByTag() blocks on ListenableFuture.get(), so
    // all three lookups must run off the main thread (regression: up to three
    // blocking queries ran on Main, stalling rendering and input).
    private suspend fun isLocalDownloadActive(): Boolean =
        withContext(Dispatchers.IO) {
            val ctx = requireContext()
            WorkScheduler.isWorkScheduled(ctx, LocalBlocklistCoordinator.CUSTOM_DOWNLOAD) ||
                WorkScheduler.isWorkScheduled(ctx, DownloadConstants.DOWNLOAD_TAG) ||
                WorkScheduler.isWorkScheduled(ctx, DownloadConstants.FILE_TAG)
        }

    // If a download is already running (started from another screen or a previous
    // session), show progress and disable the action buttons instead of offering
    // stale download/redownload buttons that would fail with a misleading toast.
    private fun reflectOngoingDownloadUi() {
        viewLifecycleOwner.lifecycleScope.launch {
            if (!isLocalDownloadActive()) return@launch

            b.lbbsDownload.isEnabled = false
            b.lbbsRedownload.isEnabled = false
            b.lbbsCheckDownload.isEnabled = false
            onDownloadProgress()
            registerWorkObserversOnce()
        }
    }

    private fun registerWorkObserversOnce() {
        if (workObserversRegistered) return
        workObserversRegistered = true
        observeWorkManager()
    }

    private fun init() {
        val filesExist = hasLocalBlocklists(requireContext(), persistentState.localBlocklistTimestamp)
        if (persistentState.localBlocklistTimestamp == INIT_TIME_MS) {
            b.lbbsDownloadLl.visible = false
            showCheckUpdateUi()
            return
        }

        b.lbbsDownloadLl.visible = true
        b.lbbsVersion.text =
            getString(
                R.string.settings_local_blocklist_version,
                convertLongToTime(
                    persistentState.localBlocklistTimestamp,
                    Constants.TIME_FORMAT_2
                )
            )

        if (!filesExist) {
            // Stasis / missing files: surface download CTA instead of "Check for updates"
            showUpdateUi()
            return
        }

        if (persistentState.newestLocalBlocklistTimestamp == INIT_TIME_MS) {
            showCheckUpdateUi()
            return
        }

        if (
            persistentState.newestLocalBlocklistTimestamp > persistentState.localBlocklistTimestamp
        ) {
            showUpdateUi()
            return
        }

        showCheckUpdateUi()
    }

    private fun initializeObservers() {
        appDownloadManager.downloadRequired.observe(viewLifecycleOwner) {
            Logger.i(LOG_TAG_DNS, "$TAG; Check for blocklist update, status: $it")
            if (it == null) return@observe

            // downloadRequired is sticky: an update-check result can be delivered late
            // (eg, the check completed while this sheet was closed) right after reopen,
            // when reflectOngoingDownloadUi() has already shown the progress UI of a
            // download that is actually running. The SUCCESS/NOT_REQUIRED/FAILURE
            // handlers hide the progress indicators and re-enable buttons, which would
            // wipe that progress UI. While a download is active, swallow the stale
            // result and just clear the sticky value instead.
            viewLifecycleOwner.lifecycleScope.launch {
                val resetsProgressUi =
                    it == AppDownloadManager.DownloadManagerStatus.SUCCESS ||
                        it == AppDownloadManager.DownloadManagerStatus.NOT_REQUIRED ||
                        it == AppDownloadManager.DownloadManagerStatus.FAILURE

                if (isLocalDownloadActive()) {
                    if (resetsProgressUi) {
                        appDownloadManager.downloadRequired.postValue(
                            AppDownloadManager.DownloadManagerStatus.NOT_STARTED
                        )
                    }
                    return@launch
                }

                handleDownloadStatus(it)
            }
        }
    }

    private fun showCheckDownloadProgressUi() {
        b.lbbsCheckDownloadProgress.visible = true
        b.lbbsCheckDownloadImg.visible = false
    }

    private fun onDownloadProgress() {
        b.lbbsDownloadProgress.visible = true
        b.lbbsRedownloadProgress.visible = true
        b.lbbsDownloadImg.visible = false
        b.lbbsRedownloadImg.visible = false
    }

    private fun onDownloadSuccess() {
        b.lbbsDownload.isEnabled = true
        b.lbbsRedownload.isEnabled = true
        b.lbbsCheckDownload.isEnabled = true
        b.lbbsDownloadProgress.visible = false
        b.lbbsRedownloadProgress.visible = false
        b.lbbsDownloadImg.visible = true
        b.lbbsRedownloadImg.visible = true
        init()
        updateLocalBlocklistUi()
        Utilities.showToastUiCentered(
            requireActivity(),
            getString(R.string.download_update_dialog_message_success),
            Toast.LENGTH_SHORT
        )
    }

    private fun onDownloadFail() {
        b.lbbsDownload.isEnabled = true
        b.lbbsRedownload.isEnabled = true
        b.lbbsCheckDownload.isEnabled = true
        b.lbbsDownloadProgress.visible = false
        b.lbbsRedownloadProgress.visible = false
        b.lbbsDownloadImg.visible = true
        b.lbbsRedownloadImg.visible = true
        init()
        updateLocalBlocklistUi()
        Utilities.showToastUiCentered(
            requireActivity(),
            getString(R.string.blocklist_update_check_failure),
            Toast.LENGTH_SHORT
        )
    }

    private fun showCheckUpdateUi() {
        b.lbbsCheckDownload.visible = true
        b.lbbsDownload.visible = false
        b.lbbsRedownload.visible = false

        b.lbbsCheckDownloadImg.visible = true
        b.lbbsCheckDownloadProgress.visible = false
        b.lbbsDownloadProgress.visible = false
        b.lbbsRedownloadProgress.visible = false
    }

    private fun showUpdateUi() {
        b.lbbsCheckDownload.visible = false
        b.lbbsDownload.visible = true
        b.lbbsRedownload.visible = false

        b.lbbsDownloadImg.visible = true
        b.lbbsCheckDownloadProgress.visible = false
        b.lbbsDownloadProgress.visible = false
        b.lbbsRedownloadProgress.visible = false
    }

    private fun showRedownloadUi() {
        b.lbbsCheckDownload.visible = false
        b.lbbsDownload.visible = false
        b.lbbsRedownload.visible = true

        b.lbbsRedownloadImg.visible = true
        b.lbbsCheckDownloadProgress.visible = false
        b.lbbsDownloadProgress.visible = false
        b.lbbsRedownloadProgress.visible = false
    }

    private fun showDownloadDialog(isRedownload: Boolean) {
        b.prompt = LocalBlocklistPrompt(
            getString(if (isRedownload) R.string.local_blocklist_redownload else R.string.local_blocklist_download),
            if (isRedownload) getString(R.string.local_blocklist_redownload_desc, convertLongToTime(persistentState.localBlocklistTimestamp, Constants.TIME_FORMAT_2)) else getString(R.string.local_blocklist_download_desc),
            getString(R.string.settings_local_blocklist_dialog_positive), false,
            { downloadLocalBlocklist(isRedownload) }, {})
    }

    private fun showDeleteDialog() {
        b.prompt = LocalBlocklistPrompt(getString(R.string.lbl_delete), getString(R.string.local_blocklist_delete_desc), getString(R.string.lbl_delete), false, { deleteLocalBlocklist() }, {})
    }

    private fun downloadLocalBlocklist(isRedownload: Boolean) {
        // Check if VPN is in lockdown mode and custom download manager is disabled
        if (VpnController.isVpnLockdown() && !persistentState.useCustomDownloadManager) {
            showLockdownDownloadDialog(isRedownload)
            return
        }

        // Downloads are only allowed while the VPN is on, and while the VPN is the
        // default network the system download manager's JobScheduler jobs never dispatch
        // (downloads sit in STATUS_PENDING forever; see
        // PersistentState.useCustomDownloadManager). Fall back to the in-app downloader
        // for this attempt instead of starting a download that cannot proceed.
        if (!persistentState.useCustomDownloadManager && VpnController.hasTunnel()) {
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.download_inapp_vpn_toast),
                Toast.LENGTH_SHORT
            )
            proceedWithDownload(isRedownload, forceInApp = true)
            return
        }

        proceedWithDownload(isRedownload)
    }

    private fun showLockdownDownloadDialog(isRedownload: Boolean) {
        b.prompt = LocalBlocklistPrompt(getString(R.string.lockdown_download_enable_inapp), getString(R.string.lockdown_download_message), getString(R.string.lockdown_download_enable_inapp), true, {
            persistentState.useCustomDownloadManager = true
            downloadLocalBlocklist(isRedownload)
        }, {
            // Deliberately preserve Cancel proceeding with the Android downloader.
            proceedWithDownload(isRedownload)
        })
    }

    private fun proceedWithDownload(isRedownload: Boolean, forceInApp: Boolean = false) {
        ui {
            // a download is already in flight; do not enqueue a duplicate, just track it
            // and preserve the user's intent to enable local blocklists on completion.
            if (isLocalDownloadActive()) {
                persistentState.pendingEnableLocalBlocklistOnDownload = true
                registerWorkObserversOnce()
                onDownloadProgress()
                return@ui
            }

            b.lbbsDownload.isEnabled = false
            b.lbbsRedownload.isEnabled = false
            // optimistic progress: the update-check inside downloadLocalBlocklist is
            // network-bound and can take several seconds before the work is enqueued
            onDownloadProgress()

            val currentTs = persistentState.localBlocklistTimestamp
            // The download start (update check + work enqueue) must survive the sheet
            // being dismissed: run it in the app scope, not the view lifecycle scope,
            // otherwise a quick dismiss cancels the coroutine before any WorkManager
            // work is enqueued and the confirmed download silently never starts. A new
            // sheet instance picks the download up via reflectOngoingDownloadUi().
            appScope.launch {
                val status =
                    withContext(Dispatchers.IO) {
                        appDownloadManager.downloadLocalBlocklist(
                            currentTs,
                            isRedownload,
                            forceInApp
                        )
                    }
                withContext(Dispatchers.Main) {
                    // the sheet may have been torn down while the download was starting;
                    // its UI is then driven by the new instance's observers instead
                    if (!viewAvailable) return@withContext
                    if (status == AppDownloadManager.DownloadManagerStatus.IN_PROGRESS) {
                        // Existing download work started in the race window; observe it
                        // through completion so buttons re-enable when the worker finishes.
                        registerWorkObserversOnce()
                        onDownloadProgress()
                    } else {
                        handleDownloadStatus(status)
                    }
                }
            }
        }
    }

    private fun deleteLocalBlocklist() {
        ui {
            b.lbbsDelete.isEnabled = false
            b.lbbsDownload.isEnabled = false
            b.lbbsRedownload.isEnabled = false
            b.lbbsCheckDownload.isEnabled = false

            ioCtx {
                // delete the whole local blocklist folder
                val path =
                    blocklistCanonicalPath(requireContext(), LOCAL_BLOCKLIST_DOWNLOAD_FOLDER_NAME)
                val dir = File(path)
                deleteRecursive(dir)
                RethinkBlocklistManager.clearTagsSelectionLocal()
                persistentState.localBlocklistTimestamp = INIT_TIME_MS
                persistentState.localBlocklistStamp = ""
                persistentState.newestLocalBlocklistTimestamp = INIT_TIME_MS
                persistentState.blocklistEnabled = false
                persistentState.numberOfLocalBlocklists = 0
            }

            // defense in depth: the job runs in the view lifecycle scope, so it
            // is cancelled at the ioCtx suspension point once the view is
            // destroyed; this guard keeps the binding access safe even if the
            // scope outlives the view
            if (!viewAvailable) return@ui

            updateLocalBlocklistUi()
            showCheckUpdateUi()
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.config_add_success_toast),
                Toast.LENGTH_SHORT
            )
        }
    }

    private fun handleDownloadStatus(status: AppDownloadManager.DownloadManagerStatus) {
        when (status) {
            AppDownloadManager.DownloadManagerStatus.IN_PROGRESS -> {
                ui { showCheckDownloadProgressUi() }
            }
            AppDownloadManager.DownloadManagerStatus.STARTED -> {
                // the job of download status stops after initiating the work manager observer
                ui {
                    registerWorkObserversOnce()
                    // show progress on the visible download/redownload buttons right away;
                    // showCheckDownloadProgressUi() toggles only the check-update button's
                    // spinner, which is hidden in the download/redownload UI states
                    onDownloadProgress()
                }
            }
            AppDownloadManager.DownloadManagerStatus.NOT_STARTED -> {
                // no-op
            }
            AppDownloadManager.DownloadManagerStatus.SUCCESS -> {
                ui {
                    showUpdateUi()
                    b.lbbsCheckDownload.isEnabled = true
                }
                appDownloadManager.downloadRequired.postValue(
                    AppDownloadManager.DownloadManagerStatus.NOT_STARTED
                )
            }
            AppDownloadManager.DownloadManagerStatus.FAILURE -> {
                ui {
                    b.lbbsCheckDownload.isEnabled = true
                    Utilities.showToastUiCentered(
                        requireContext(),
                        getString(R.string.blocklist_update_check_failure),
                        Toast.LENGTH_SHORT
                    )
                }
                appDownloadManager.downloadRequired.postValue(
                    AppDownloadManager.DownloadManagerStatus.NOT_STARTED
                )
                onDownloadFail()
            }
            AppDownloadManager.DownloadManagerStatus.NOT_REQUIRED -> {
                ui {
                    showRedownloadUi()
                    b.lbbsCheckDownload.isEnabled = true
                    Utilities.showToastUiCentered(
                        requireContext(),
                        getString(R.string.blocklist_update_check_not_required),
                        Toast.LENGTH_SHORT
                    )
                }
                appDownloadManager.downloadRequired.postValue(
                    AppDownloadManager.DownloadManagerStatus.NOT_STARTED
                )
            }
            AppDownloadManager.DownloadManagerStatus.NOT_AVAILABLE -> {
                // TODO: prompt user for app update
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.blocklist_not_available_toast),
                    Toast.LENGTH_SHORT
                )
            }
        }
    }

    private fun updateLocalBlocklistUi() {
        if (Utilities.isPlayStoreFlavour()) {
            Logger.i(LOG_TAG_UI, "$TAG; play flavour, no need to proceed")
            return
        }

        val filesExist = hasLocalBlocklists(requireContext(), persistentState.localBlocklistTimestamp)
        if (persistentState.blocklistEnabled) {
            Logger.v(LOG_TAG_UI, "$TAG; blocklist enabled (filesExist=$filesExist)")
            enableBlocklistUi()
            if (!filesExist) {
                b.lbbsDownloadLl.visible = true
                showUpdateUi()
            }
            return
        }

        disableBlocklistUi()
    }

    private fun enableBlocklistUi() {
        b.lbbsEnable.text = getString(R.string.lbbs_enabled)
        b.lbbsEnable.color = fetchToggleBtnColors(requireContext(), R.color.accentGood)
        b.lbbsHeading.text =
            getString(
                R.string.settings_local_blocklist_in_use,
                persistentState.numberOfLocalBlocklists.toString()
            )
        setDrawable(R.drawable.ic_tick, b.lbbsEnable)

        b.lbbsConfigure.isEnabled = true
        b.lbbsCopy.isEnabled = true
        b.lbbsSearch.isEnabled = true

        b.lbbsConfigure.alpha = 1f
        b.lbbsCopy.alpha = 1f
        b.lbbsSearch.alpha = 1f
    }

    private fun disableBlocklistUi() {
        b.lbbsEnable.text = getString(R.string.lbl_disabled)
        b.lbbsEnable.color = fetchToggleBtnColors(requireContext(), R.color.accentBad)
        b.lbbsHeading.text = getString(R.string.lbbs_heading)
        setDrawable(R.drawable.ic_cross_accent, b.lbbsEnable)

        b.lbbsConfigure.isEnabled = false
        b.lbbsCopy.isEnabled = false
        b.lbbsSearch.isEnabled = false

        b.lbbsConfigure.alpha = BUTTON_ALPHA_DISABLED
        b.lbbsCopy.alpha = BUTTON_ALPHA_DISABLED
        b.lbbsSearch.alpha = BUTTON_ALPHA_DISABLED
    }

    private fun initializeClickListeners() {
        b.lbbsEnable.onClick = { enableBlocklist() }

        b.lbbsConfigure.onClick = { invokeRethinkActivity() }

        b.lbbsCopy.onClick = {
            val url = Constants.RETHINK_BASE_URL_MAX + persistentState.localBlocklistStamp
            val copied =
                clipboardCopy(
                    requireContext(),
                    url,
                    requireContext().getString(R.string.copy_clipboard_label)
                )
            Utilities.showToastUiCentered(
                requireContext(),
                requireContext().getString(if (copied) R.string.info_dialog_rethink_toast_msg else R.string.copy_failed_toast),
                Toast.LENGTH_SHORT
            )
        }

        b.lbbsSearch.onClick = {
            // https://rethinkdns.com/search?s=<uri-encoded-stamp>
            this.dismiss()
            val url = RETHINK_SEARCH_URL + Uri.encode(persistentState.localBlocklistStamp)
            openUrl(requireContext(), url)
        }

        b.lbbsDownload.onClick = { showDownloadDialog(isRedownload = false) }

        b.lbbsCheckDownload.onClick = {
            b.lbbsCheckDownload.isEnabled = false
            isBlocklistUpdateAvailable()
        }

        b.lbbsRedownload.onClick = { showDownloadDialog(isRedownload = true) }

        b.lbbsDelete.onClick = { showDeleteDialog() }
    }

    private fun isBlocklistUpdateAvailable() {
        io { appDownloadManager.isDownloadRequired(RethinkBlocklistManager.DownloadType.LOCAL) }
    }

    private fun enableBlocklist() {
        Logger.v(LOG_TAG_UI, "Enabling blocklists")
        if (persistentState.blocklistEnabled) {
            removeBraveDnsLocal()
            updateLocalBlocklistUi()
            return
        }

        if (!VpnController.hasTunnel()) {
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.ssv_toast_start_rethink),
                Toast.LENGTH_SHORT
            )
            return
        }

        ui {
            val blocklistsExist =
                withContext(Dispatchers.Default) {
                    Utilities.hasLocalBlocklists(
                        requireContext(),
                        persistentState.localBlocklistTimestamp
                    )
                }

            if (blocklistsExist) {
                // now, rdnslocal obj is required to get/set the stamp from blocklists
                // see RDNS#flagsToStamp, RDNS#stampToFlags
                setBraveDnsLocal() // set remote blocklist even if stamp is not available
                if (isLocalBlocklistStampAvailable()) {
                    updateLocalBlocklistUi()
                } else {
                    // stamp is not available, show user the configure screen
                    invokeRethinkActivity()
                }
            } else {
                // no local blocklists found, prompt user to download
                invokeRethinkActivity()
            }
        }
    }

    private fun invokeRethinkActivity() {
        if (!VpnController.hasTunnel()) {
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.ssv_toast_start_rethink),
                Toast.LENGTH_SHORT
            )
            return
        }

        this.dismiss()
        val intent = Intent(requireContext(), ConfigureRethinkBasicActivity::class.java)
        intent.putExtra(
            ConfigureRethinkBasicActivity.INTENT,
            ConfigureRethinkBasicActivity.FragmentLoader.LOCAL.ordinal
        )
        requireContext().startActivity(intent)
    }

    private fun isLocalBlocklistStampAvailable(): Boolean {
        return persistentState.localBlocklistStamp.isNotEmpty()
    }

    // FIXME: Verification of BraveDns object should be added in future.
    private fun setBraveDnsLocal() {
        persistentState.blocklistEnabled = true
    }

    private fun removeBraveDnsLocal() {
        persistentState.blocklistEnabled = false
    }

    private fun setDrawable(drawable: Int, txt: LocalBlocklistControl) { txt.drawable = drawable }

    private fun observeWorkManager() {
        val workManager = WorkManager.getInstance(requireContext().applicationContext)

        // observer for custom download manager worker
        workManager.getWorkInfosByTagLiveData(LocalBlocklistCoordinator.CUSTOM_DOWNLOAD).observe(
            viewLifecycleOwner
        ) { workInfoList ->
            // Finished WorkInfos linger in WorkManager until pruned and can sit at index 0,
            // shadowing a just-enqueued attempt (which would leave the download with no
            // progress cue). Prefer an in-flight info, fall back to the newest entry.
            val workInfo = workInfoList?.firstOrNull {
                it.state == WorkInfo.State.ENQUEUED ||
                        it.state == WorkInfo.State.RUNNING ||
                        it.state == WorkInfo.State.BLOCKED
            } ?: workInfoList?.lastOrNull() ?: return@observe
            Logger.i(
                Logger.LOG_TAG_DOWNLOAD,
                "WorkManager state: ${workInfo.state} for ${LocalBlocklistCoordinator.CUSTOM_DOWNLOAD}"
            )
            if (
                WorkInfo.State.ENQUEUED == workInfo.state ||
                    WorkInfo.State.RUNNING == workInfo.state
            ) {
                onDownloadProgress()
            } else if (WorkInfo.State.SUCCEEDED == workInfo.state) {
                onDownloadSuccess()
                workManager.pruneWork()
            } else if (
                WorkInfo.State.CANCELLED == workInfo.state ||
                    WorkInfo.State.FAILED == workInfo.state
            ) {
                onDownloadFail()
                workManager.pruneWork()
                workManager.cancelAllWorkByTag(LocalBlocklistCoordinator.CUSTOM_DOWNLOAD)
            } else { // state == blocked
                // no-op
            }
        }

        // observer for Androids default download manager
        workManager.getWorkInfosByTagLiveData(DownloadConstants.DOWNLOAD_TAG).observe(
            viewLifecycleOwner
        ) { workInfoList ->
            // prefer an in-flight info over lingering finished entries; see above
            val workInfo = workInfoList?.firstOrNull {
                it.state == WorkInfo.State.ENQUEUED ||
                        it.state == WorkInfo.State.RUNNING ||
                        it.state == WorkInfo.State.BLOCKED
            } ?: workInfoList?.lastOrNull() ?: return@observe
            Logger.i(
                Logger.LOG_TAG_DOWNLOAD,
                "WorkManager state: ${workInfo.state} for ${DownloadConstants.DOWNLOAD_TAG}"
            )
            if (
                WorkInfo.State.ENQUEUED == workInfo.state ||
                    WorkInfo.State.RUNNING == workInfo.state
            ) {
                onDownloadProgress()
            } else if (
                WorkInfo.State.CANCELLED == workInfo.state ||
                    WorkInfo.State.FAILED == workInfo.state
            ) {
                onDownloadFail()
                workManager.pruneWork()
                workManager.cancelAllWorkByTag(DownloadConstants.DOWNLOAD_TAG)
                workManager.cancelAllWorkByTag(DownloadConstants.FILE_TAG)
            } else { // state == blocked, succeeded
                // no-op
            }
        }

        workManager.getWorkInfosByTagLiveData(DownloadConstants.FILE_TAG).observe(
            viewLifecycleOwner
        ) { workInfoList ->
            if (workInfoList != null && workInfoList.isNotEmpty()) {
                // prefer an in-flight info over lingering finished entries; see above
                val workInfo = workInfoList.firstOrNull {
                    it.state == WorkInfo.State.ENQUEUED ||
                            it.state == WorkInfo.State.RUNNING ||
                            it.state == WorkInfo.State.BLOCKED
                } ?: workInfoList.last()
                if (workInfo.state == WorkInfo.State.SUCCEEDED) {
                    Logger.i(
                        Logger.LOG_TAG_DOWNLOAD,
                        "AppDownloadManager Work Manager completed - ${DownloadConstants.FILE_TAG}"
                    )
                    onDownloadSuccess()
                    workManager.pruneWork()
                } else if (
                    workInfo.state == WorkInfo.State.CANCELLED ||
                    workInfo.state == WorkInfo.State.FAILED
                ) {
                    onDownloadFail()
                    workManager.pruneWork()
                    workManager.cancelAllWorkByTag(DownloadConstants.FILE_TAG)
                    Logger.i(
                        Logger.LOG_TAG_DOWNLOAD,
                        "AppDownloadManager Work Manager failed - ${DownloadConstants.FILE_TAG}"
                    )
                } else {
                    Logger.i(
                        Logger.LOG_TAG_DOWNLOAD,
                        "AppDownloadManager Work Manager - ${DownloadConstants.FILE_TAG}, ${workInfo.state}"
                    )
                }
            }
        }
    }

    private fun ui(f: suspend () -> Unit) {
        // bound to the view lifecycle: the job is cancelled in onDestroyView,
        // so a coroutine suspended in ioCtx can never resume against a cleared
        // binding (regression: deleteLocalBlocklist() crashed after teardown)
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) { f() }
    }

    private suspend fun ioCtx(f: suspend () -> Unit) {
        withContext(Dispatchers.IO) { f() }
    }

    private fun io(f: suspend () -> Unit) {
        lifecycleScope.launch(Dispatchers.IO) { f() }
    }
}
