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
package com.celzero.bravedns.ui.activity

import androidx.activity.compose.setContent
import com.celzero.bravedns.ui.compose.RethinkTheme
import com.celzero.bravedns.ui.compose.networksettings.*
import com.celzero.bravedns.ui.compose.wireguard.WgControlState

import android.Manifest
import android.app.LocaleManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.provider.Settings
import android.text.format.Formatter
import android.view.View
import com.celzero.bravedns.ui.compose.wireguard.WgControlState as CompoundButton
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatDelegate
import androidx.biometric.BiometricManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.celzero.bravedns.BuildConfig
import com.celzero.bravedns.R
import com.celzero.bravedns.RethinkDnsApplication.Companion.DEBUG
import com.celzero.bravedns.backup.BackupHelper
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.scheduler.BugReportZipper
import com.celzero.bravedns.scheduler.VpnAutoRestartManager
import com.celzero.bravedns.scheduler.WorkScheduler
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.ui.LauncherSwitcher
import com.celzero.bravedns.ui.activity.AppLockActivity.Companion.APP_LOCK_ALIAS
import com.celzero.bravedns.ui.activity.AppLockActivity.Companion.HOME_ALIAS
import com.celzero.bravedns.ui.activity.ConnectionCheckActivity
import com.celzero.bravedns.ui.bottomsheet.BackupRestoreBottomSheet
import com.celzero.bravedns.ui.bottomsheet.PcapFilesBottomSheet
import com.celzero.bravedns.util.BubbleHelper
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.FirebaseErrorReporting
import com.celzero.bravedns.util.FirebaseErrorReporting.TOKEN_LENGTH
import com.celzero.bravedns.util.FirebaseErrorReporting.TOKEN_REGENERATION_PERIOD_DAYS
import com.celzero.bravedns.util.FlightRecorder
import com.celzero.bravedns.util.LogLifespan
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.Logger.updateConfigLevel
import com.celzero.bravedns.util.NewSettingsManager
import com.celzero.bravedns.util.NotificationActionType
import com.celzero.bravedns.util.PcapMode
import com.celzero.bravedns.util.SnackbarHelper
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.Themes.Companion.getCurrentTheme
import com.celzero.bravedns.util.UIUtils.openUrl
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.delay
import com.celzero.bravedns.util.Utilities.getRandomString
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.Utilities.isAtleastS
import com.celzero.bravedns.util.Utilities.isAtleastT
import com.celzero.bravedns.util.Utilities.isFdroidFlavour
import com.celzero.bravedns.util.Utilities.isPlayStoreFlavour
import com.celzero.bravedns.util.Utilities.showToastUiCentered
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import com.celzero.bravedns.ui.compose.networksettings.NetworkAlertDialogBuilder as MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MiscSettingsActivity : BaseActivity(), PcapFilesBottomSheet.PcapModeSelectListener {
    private val b by lazy { MiscSettingsState(this) }

    private val persistentState by inject<PersistentState>()
    private val appConfig by inject<AppConfig>()
    private val rdb by inject<RefreshDatabase>()
    private val eventLogger by inject<EventLogger>()
    private val workScheduler by inject<WorkScheduler>()

    private var isThemeChanged: Boolean = false
    private var isHandlingBubbleToggle: Boolean = false
    private var flightRecorderSummaryJob: Job? = null
    private lateinit var notificationPermissionResult: ActivityResultLauncher<String>
    private lateinit var bubbleNotificationPermissionResult: ActivityResultLauncher<String>

    enum class BioMetricType(val action: Int, val mins: Long) {
        OFF(BIOMETRIC_ACTION_OFF, BIOMETRIC_MINS_OFF),
        IMMEDIATE(BIOMETRIC_ACTION_IMMEDIATE, BIOMETRIC_MINS_IMMEDIATE),
        FIVE_MIN(BIOMETRIC_ACTION_FIVE_MIN, BIOMETRIC_MINS_FIVE),
        FIFTEEN_MIN(BIOMETRIC_ACTION_FIFTEEN_MIN, BIOMETRIC_MINS_FIFTEEN);

        companion object {
            fun fromValue(action: Int): BioMetricType {
                return entries.firstOrNull { it.action == action } ?: OFF
            }
        }

        fun enabled(): Boolean {
            return this != OFF
        }
    }

    companion object {
        private const val SCHEME_PACKAGE = "package"
        const val THEME_CHANGED_RESULT = 24
        private const val KEY_THEME_CHANGE = "key_theme_change"
        private const val CLICK_DELAY_SHORT_MS = 500L
        private const val GO_LOG_LEVEL_EXTREME = 7
        private const val GO_LOG_LEVEL_EXTREME_DISPLAY = 8

        // Biometric type constants
        private const val BIOMETRIC_ACTION_OFF = 0
        private const val BIOMETRIC_ACTION_IMMEDIATE = 1
        private const val BIOMETRIC_ACTION_FIVE_MIN = 2
        private const val BIOMETRIC_ACTION_FIFTEEN_MIN = 3
        private const val BIOMETRIC_MINS_OFF = -1L
        private const val BIOMETRIC_MINS_IMMEDIATE = 0L
        private const val BIOMETRIC_MINS_FIVE = 5L
        private const val BIOMETRIC_MINS_FIFTEEN = 15L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        theme.applyStyle(getCurrentTheme(isDarkThemeOn(), persistentState.theme), true)
        super.onCreate(savedInstanceState)
        setContent { RethinkTheme { NetworkSettingsScreen(b.layout) } }
        if (savedInstanceState != null) {
            isThemeChanged = savedInstanceState.getBoolean(KEY_THEME_CHANGE, false)
        }

        handleFrostEffectIfNeeded(persistentState.theme)

        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars = Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }

        registerForActivityResult()
        initView()
        setupClickListeners()
        setupOnBackPressed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        b.saveChecks(outState)
        outState.putBoolean(KEY_THEME_CHANGE, isThemeChanged)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        b.restoreChecks(savedInstanceState)
    }

    private fun setupOnBackPressed() {
        val callback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isThemeChanged) {
                    setResult(THEME_CHANGED_RESULT)
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
        onBackPressedDispatcher.addCallback(this, callback)
    }

    private fun initView() {

        // connection check is a debug-only diagnostic; hide it in production builds
        if (DEBUG) {
            b.settingsConnectionCheckRl.visibility = View.VISIBLE
            b.dividerConnectionCheck.visibility = View.VISIBLE
        } else {
            b.settingsConnectionCheckRl.visibility = View.GONE
            b.dividerConnectionCheck.visibility = View.GONE
        }

        // Firebase error reporting is available in the play flavour only.
        if (isPlayStoreFlavour()) {
            b.settingsFirebaseErrorReportingRl.visibility = View.VISIBLE
            b.dividerAutoStart.visibility = View.VISIBLE
            b.settingsFirebaseErrorReportingSwitch.isChecked = persistentState.firebaseErrorReportingEnabled
        } else {
            // Hide Firebase error reporting for website and F-Droid variants
            b.settingsFirebaseErrorReportingRl.visibility = View.GONE
            b.dividerAutoStart.visibility = View.GONE
        }

        if (isFdroidFlavour()) {
            b.settingsActivityCheckUpdateRl.visibility = View.GONE
            b.dividerCheckUpdate.visibility = View.GONE
        } else {
            b.settingsActivityCheckUpdateRl.visibility = View.VISIBLE
            b.dividerCheckUpdate.visibility = View.VISIBLE
            // check for app updates
            b.settingsActivityCheckUpdateSwitch.isChecked = persistentState.checkForAppUpdate
        }

        // add ipInfo inc to the desc
        b.genSettingsIpInfoDesc.text =
            getString(R.string.download_ip_info_desc, getString(R.string.lbl_ipinfo_inc))

        // enable logs
        b.settingsActivityEnableLogsSwitch.isChecked = persistentState.logsEnabled
        // set log level name in the  description; usr is never shown, it is
        // displayed as none (same mapping as the log level dialog)
        val goLogLevel = persistentState.goLoggerLevel.toInt()
        val goLogLevelDisplay =
            if (goLogLevel == GO_LOG_LEVEL_EXTREME) GO_LOG_LEVEL_EXTREME_DISPLAY else goLogLevel
        b.genSettingsGoLogDesc.text =
            Logger.LoggerLevel.fromId(goLogLevelDisplay)?.name?.lowercase()
                ?.replaceFirstChar(Char::titlecase)?.replace("_", " ").orEmpty()
        // set log lifespan name in the description
        b.genSettingsLogLifespanDesc.text = LogLifespan.getLifespanString(persistentState.logLifespan, this)
        updateAutomationSummary()

        // Flight recorder settings are debug-only; keep XML rows gone in production builds.
        if (BuildConfig.ENABLE_FLIGHT_RECORDER) {
            b.dividerFlightRecorder.visibility = View.VISIBLE
            b.settingsFlightRecorderRl.visibility = View.VISIBLE
            b.dividerFlightRecorderFiles.visibility = View.VISIBLE
            b.settingsFlightRecorderFilesRl.visibility = View.VISIBLE
            b.settingsFlightRecorderSwitch.isChecked = persistentState.flightRecorderEnabled
            updateFlightRecorderSummary()
        }

        // for app locale (default system/user selected locale)
        if (isAtleastT()) {
            try {
                val localeManager = getSystemService(LocaleManager::class.java)
                val currentAppLocales: LocaleList = localeManager?.applicationLocales ?: LocaleList.getEmptyLocaleList()
                b.settingsLocaleDesc.text =
                    if (currentAppLocales.isEmpty) {
                        getString(R.string.settings_locale_desc)
                    } else {
                        currentAppLocales[0]?.displayName ?: getString(R.string.settings_locale_desc)
                    }
            } catch (e: Exception) {
                Logger.e(LOG_TAG_UI, "error getting app locales for Android T+", e)
                b.settingsLocaleDesc.text = getString(R.string.settings_locale_desc)
            }
        } else {
            val appLocales = AppCompatDelegate.getApplicationLocales()
            b.settingsLocaleDesc.text =
                if (appLocales.isEmpty) {
                    getString(R.string.settings_locale_desc)
                } else {
                    appLocales.get(0)?.displayName ?: getString(R.string.settings_locale_desc)
                }
        }
        // biometric authentication
        if (
            BiometricManager.from(this)
                .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
            BiometricManager.BIOMETRIC_SUCCESS
        ) {
            val bioMetricType = BioMetricType.fromValue(persistentState.biometricAuthType)
            when (bioMetricType) {
                BioMetricType.OFF -> {
                    val txt = getString(
                        R.string.two_argument_colon, getString(R.string.settings_biometric_desc),
                        getString(R.string.settings_biometric_dialog_option_0)
                    )
                    b.settingsBiometricDesc.text = txt
                }

                BioMetricType.IMMEDIATE -> {
                    val txt = getString(
                        R.string.two_argument_colon, getString(R.string.settings_biometric_desc),
                        getString(R.string.settings_biometric_dialog_option_1)
                    )
                    b.settingsBiometricDesc.text = txt
                }

                BioMetricType.FIVE_MIN -> {
                    val txt = getString(
                        R.string.two_argument_colon, getString(R.string.settings_biometric_desc),
                        getString(R.string.settings_biometric_dialog_option_2)
                    )
                    b.settingsBiometricDesc.text = txt
                }

                BioMetricType.FIFTEEN_MIN -> {
                    val txt = getString(
                        R.string.two_argument_colon, getString(R.string.settings_biometric_desc),
                        getString(R.string.settings_biometric_dialog_option_3)
                    )
                    b.settingsBiometricDesc.text = txt
                }
            }
        } else {
            b.settingsBiometricRl.visibility = View.GONE
            b.dividerBiometric.visibility = View.GONE
        }

        if (isAtleastQ()) {
            b.settingsFirewallBubbleRl.visibility = View.VISIBLE
            b.dividerFirewallBubble.visibility = View.VISIBLE
        } else {
            b.settingsFirewallBubbleRl.visibility = View.GONE
            b.dividerFirewallBubble.visibility = View.GONE
        }

        // Auto start app after reboot
        b.settingsActivityAutoStartSwitch.isChecked = persistentState.prefAutoStartBootUp
        b.dvIpInfoSwitch.isChecked = persistentState.downloadIpInfo

        b.tombstoneAppSwitch.isChecked = persistentState.tombstoneApps

        b.settingsFirewallBubbleSwitch.isChecked = persistentState.firewallBubbleEnabled
        b.settingsActivityNotificationStatsSwitch.isChecked =
            persistentState.showNotificationTrafficStats

        displayPcapUi()
        displayAppThemeUi()
        displayNotificationActionUi()
        updateAutoRestartUi()
        setupTokenUi()
    }

    private fun displayNotificationActionUi() {
        b.settingsActivityNotificationRl.isEnabled = true
        when (
            NotificationActionType.getNotificationActionType(persistentState.notificationActionType)
        ) {
            NotificationActionType.PAUSE_STOP -> {
                b.genSettingsNotificationDesc.text =
                    getString(
                        R.string.settings_notification_desc,
                        getString(R.string.settings_notification_desc1)
                    )
            }

            NotificationActionType.DNS_FIREWALL -> {
                b.genSettingsNotificationDesc.text =
                    getString(
                        R.string.settings_notification_desc,
                        getString(R.string.settings_notification_desc2)
                    )
            }

            NotificationActionType.NONE -> {
                b.genSettingsNotificationDesc.text =
                    getString(
                        R.string.settings_notification_desc,
                        getString(R.string.settings_notification_desc3)
                    )
            }
        }
    }

    private fun showFileCreationErrorToast() {
        showToastUiCentered(this, getString(R.string.pcap_failure_toast), Toast.LENGTH_SHORT)
        // reset the pcap mode to NONE
        persistentState.pcapMode = PcapMode.NONE.id
        displayPcapUi()
    }

    private fun makePcapFile(): File? {
        return try {
            val sdf = SimpleDateFormat(BackupHelper.BACKUP_FILE_NAME_DATETIME, Locale.ROOT)

            // Use app-specific external storage (no permissions required)
            val baseDir = getExternalFilesDir(null)
            if (baseDir == null) {
                Logger.e(LOG_TAG_VPN, "External storage not available for PCAP file")
                return null
            }

            // Check if external storage is mounted and writable
            val state = android.os.Environment.getExternalStorageState(baseDir)
            if (state != android.os.Environment.MEDIA_MOUNTED) {
                Logger.e(LOG_TAG_VPN, "External storage not mounted, state: $state")
                return null
            }

            val dir = File(baseDir, Constants.PCAP_FOLDER_NAME)

            // ensure directory exists
            if (!dir.exists()) {
                val created = dir.mkdirs()
                if (!created) {
                    Logger.e(LOG_TAG_VPN, "failed to create pcap directory: ${dir.absolutePath}")
                    return null
                }
            }

            // verify directory is writable
            if (!dir.canWrite()) {
                Logger.e(LOG_TAG_VPN, "pcap directory not writable: ${dir.absolutePath}")
                return null
            }

            // filename format (rethink_pcap_<DATE_FORMAT>.pcap)
            val pcapFileName: String =
                Constants.PCAP_FILE_NAME_PART + sdf.format(Date()) + Constants.PCAP_FILE_EXTENSION
            val file = File(dir, pcapFileName)

            // create the file if it doesn't exist
            if (!file.exists()) {
                val created = file.createNewFile()
                if (!created) {
                    Logger.e(LOG_TAG_VPN, "failed to create pcap file: ${file.absolutePath}")
                    return null
                }
            }

            Logger.i(LOG_TAG_VPN, "pcap file created at: ${file.absolutePath}")
            file
        } catch (e: Exception) {
            Logger.e(LOG_TAG_VPN, "error creating pcap file ${e.message}", e)
            null
        }
    }

    private fun createAndSetPcapFile() {
        // No storage permissions needed for app-specific external storage
        Logger.i(LOG_TAG_VPN, "creating pcap file in app-specific storage")
        try {
            val file = makePcapFile()
            if (file == null) {
                showFileCreationErrorToast()
                return
            }

            // verify file was created successfully and is writable
            if (!file.exists() || !file.canWrite()) {
                Logger.e(LOG_TAG_VPN, "pcap file not writable: ${file.absolutePath}")
                showFileCreationErrorToast()
                return
            }

            Logger.i(LOG_TAG_VPN, "pcap file created successfully: ${file.absolutePath}")
            // set the file descriptor instead of fd, need to close the file descriptor
            // after tunnel creation
            appConfig.setPcap(PcapMode.EXTERNAL_FILE.id, file.absolutePath)
            displayPcapUi()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_VPN, "error in createAndSetPcapFile: ${e.message}", e)
            showFileCreationErrorToast()
        }
    }

    private fun showPcapOptionsDialog() {
        if (isFinishing || isDestroyed || supportFragmentManager.isStateSaved) return
        val tag = PcapFilesBottomSheet::class.java.simpleName
        if (supportFragmentManager.findFragmentByTag(tag) != null) return
        val sheet = PcapFilesBottomSheet()
        sheet.modeSelectListener = this
        // Add synchronously so another callback cannot enqueue a second sheet before
        // FragmentManager processes the first, or after the row's debounce expires.
        sheet.showNow(supportFragmentManager, tag)
    }

    override fun onPcapModeSelected(mode: PcapMode) {
        when (mode) {
            PcapMode.NONE -> {
                appConfig.setPcap(PcapMode.NONE.id)
            }

            PcapMode.LOGCAT -> {
                appConfig.setPcap(PcapMode.LOGCAT.id, PcapMode.ENABLE_PCAP_LOGCAT)
            }

            PcapMode.EXTERNAL_FILE -> {
                createAndSetPcapFile()
            }
        }
        logEvent("PCAP mode set to $mode")
        displayPcapUi()
    }

    private fun displayAppThemeUi() {
        b.settingsActivityThemeRl.isEnabled = true
        when (persistentState.theme) {
            Themes.SYSTEM_DEFAULT.id -> {
                b.genSettingsThemeDesc.text =
                    getString(
                        R.string.settings_selected_theme,
                        getString(R.string.settings_theme_dialog_themes_1)
                    )
            }

            Themes.LIGHT.id -> {
                b.genSettingsThemeDesc.text =
                    getString(
                        R.string.settings_selected_theme,
                        getString(R.string.settings_theme_dialog_themes_2)
                    )
            }

            Themes.DARK.id -> {
                b.genSettingsThemeDesc.text =
                    getString(
                        R.string.settings_selected_theme,
                        getString(R.string.settings_theme_dialog_themes_3)
                    )
            }

            Themes.TRUE_BLACK.id -> {
                b.genSettingsThemeDesc.text =
                    getString(
                        R.string.settings_selected_theme,
                        getString(R.string.settings_theme_dialog_themes_4)
                    )
            }

            Themes.LIGHT_PLUS.id -> {
                b.genSettingsThemeDesc.text =
                    getString(
                        R.string.settings_selected_theme,
                        getString(R.string.settings_theme_dialog_themes_5)
                    )
            }

            Themes.DARK_PLUS.id -> {
                b.genSettingsThemeDesc.text =
                    getString(
                        R.string.settings_selected_theme,
                        getString(R.string.settings_theme_dialog_themes_6)
                    )
            }

            Themes.DARK_FROST.id -> {
                b.genSettingsThemeDesc.text =
                    getString(
                        R.string.settings_selected_theme,
                        getString(R.string.settings_theme_dialog_themes_7)
                    )
            }

            else -> {
                b.genSettingsThemeDesc.text =
                    getString(
                        R.string.settings_selected_theme,
                        getString(R.string.settings_theme_dialog_themes_4)
                    )
            }
        }
    }

    private fun displayPcapUi() {
        b.settingsActivityPcapRl.isEnabled = true
        when (PcapMode.getPcapType(persistentState.pcapMode)) {
            PcapMode.NONE -> {
                b.settingsActivityPcapDesc.text = getString(R.string.settings_pcap_dialog_option_1)
            }

            PcapMode.LOGCAT -> {
                b.settingsActivityPcapDesc.text = getString(R.string.settings_pcap_dialog_option_2)
            }

            PcapMode.EXTERNAL_FILE -> {
                b.settingsActivityPcapDesc.text = getString(R.string.settings_pcap_dialog_option_3)
            }
        }
    }

    private fun setupClickListeners() {
        b.settingsActivityEnableLogsRl.setOnClickListener {
            b.settingsActivityEnableLogsSwitch.isChecked =
                !b.settingsActivityEnableLogsSwitch.isChecked
        }

        b.settingsActivityEnableLogsSwitch.setOnCheckedChangeListener { _: CompoundButton,
                                                                        b: Boolean ->
            persistentState.logsEnabled = b
            logEvent("Logs enabled set to $b")
        }

        b.settingsActivityCheckUpdateRl.setOnClickListener {
            b.settingsActivityCheckUpdateSwitch.isChecked =
                !b.settingsActivityCheckUpdateSwitch.isChecked
        }

        b.settingsActivityCheckUpdateSwitch.setOnCheckedChangeListener { _: CompoundButton,
                                                                         b: Boolean ->
            persistentState.checkForAppUpdate = b
            logEvent("Check for app update set to $b")
        }

        b.settingsLogLifespanRl.setOnClickListener {
            enableAfterDelay(CLICK_DELAY_SHORT_MS, b.settingsLogLifespanRl)
            showLogLifespanDialog()
        }

        if (BuildConfig.ENABLE_FLIGHT_RECORDER) {
            b.settingsFlightRecorderRl.setOnClickListener {
                b.settingsFlightRecorderSwitch.isChecked =
                    !b.settingsFlightRecorderSwitch.isChecked
            }

            b.settingsFlightRecorderSwitch.setOnCheckedChangeListener { _: CompoundButton,
                                                                      isChecked: Boolean ->
                persistentState.flightRecorderEnabled = isChecked
                FlightRecorder.setAutoCaptureEnabled(isChecked)
                logEvent("Flight recorder auto-capture set to $isChecked")
            }

            b.settingsFlightRecorderFilesRl.setOnClickListener {
                enableAfterDelay(CLICK_DELAY_SHORT_MS, b.settingsFlightRecorderFilesRl)
                showFlightRecorderLogsDialog()
            }
        }

        b.settingsGoLogRl.setOnClickListener {
            enableAfterDelay(CLICK_DELAY_SHORT_MS, b.settingsGoLogRl)
            showGoLoggerDialog()
        }


        b.settingsActivityPcapRl.setOnClickListener {
            enableAfterDelay(TimeUnit.SECONDS.toMillis(1L), b.settingsActivityPcapRl)
            showPcapOptionsDialog()
        }


        b.settingsActivityThemeRl.setOnClickListener {
            enableAfterDelay(CLICK_DELAY_SHORT_MS, b.settingsActivityThemeRl)
            showThemeDialog()
        }

        // Ideally this property should be part of VPN category / section.
        // As of now the VPN section will be disabled when the
        // VPN is in lockdown mode.
        // TODO - Find a way to place this property to place in correct section.
        b.settingsActivityNotificationRl.setOnClickListener {
            enableAfterDelay(TimeUnit.SECONDS.toMillis(1L), b.settingsActivityNotificationRl)
            showNotificationActionDialog()
        }

        b.settingsActivityNotificationStatsRl.setOnClickListener {
            NewSettingsManager.markSettingSeen(
                NewSettingsManager.NOTIFICATION_ACTIVITY_SUMMARY_SETTING
            )
            b.genSettingsNotificationStatsTxt.setBadgeDotVisible(false)
            b.settingsActivityNotificationStatsSwitch.isChecked =
                !b.settingsActivityNotificationStatsSwitch.isChecked
        }

        b.settingsActivityNotificationStatsSwitch.setOnCheckedChangeListener { _: CompoundButton,
                                                                               isChecked: Boolean ->
            NewSettingsManager.markSettingSeen(
                NewSettingsManager.NOTIFICATION_ACTIVITY_SUMMARY_SETTING
            )
            b.genSettingsNotificationStatsTxt.setBadgeDotVisible(false)
            persistentState.showNotificationTrafficStats = isChecked
            logEvent("Notification activity summary set to $isChecked")
        }

        b.settingsActivityAppNotificationPersistentRl.setOnClickListener {
            b.settingsActivityAppNotificationPersistentSwitch.isChecked =
                !b.settingsActivityAppNotificationPersistentSwitch.isChecked
        }

        b.settingsActivityAppNotificationPersistentSwitch.setOnCheckedChangeListener { _: CompoundButton,
                                                                                       b: Boolean ->
            persistentState.persistentNotification = b
            logEvent("Persistent notification set to $b")
        }

        b.settingsActivityImportExportRl.setOnClickListener { invokeImportExport() }

        b.settingsActivityAppNotificationSwitch.setOnClickListener {
            b.settingsActivityAppNotificationSwitch.isChecked =
                !b.settingsActivityAppNotificationSwitch.isChecked
            invokeNotificationPermission()
        }

        b.settingsLocaleRl.setOnClickListener { invokeChangeLocaleDialog() }

        b.settingsBiometricRl.setOnClickListener {
            showBiometricDialog()
        }

        b.settingsBiometricImg.setOnClickListener {
            showBiometricDialog()
        }

        b.settingsConsoleLogRl.setOnClickListener { openConsoleLogActivity() }

        b.settingsConnectionCheckRl.setOnClickListener {
            startActivity(Intent(this, ConnectionCheckActivity::class.java))
        }

        b.settingsActivityAutoStartRl.setOnClickListener {
            b.settingsActivityAutoStartSwitch.isChecked =
                !b.settingsActivityAutoStartSwitch.isChecked
        }

        b.settingsActivityAutoRestartRl.setOnClickListener {
            enableAfterDelay(CLICK_DELAY_SHORT_MS, b.settingsActivityAutoRestartRl)
            showAutoRestartDialog()
        }

        b.settingsActivityAutoStartSwitch.setOnCheckedChangeListener { _: CompoundButton, isChecked: Boolean
            ->
            persistentState.prefAutoStartBootUp = isChecked
            if (isChecked) {
                // Enable experimental-dependent settings when experimental features are enabled
                if (persistentState.enableStabilityDependentSettings()) {
                    SnackbarHelper.showStabilityProgram(window.decorView, persistentState)
                }
            }
            logEvent("Auto start on boot set to $b")
        }

        b.settingsTaskerRl.setOnClickListener {
            NewSettingsManager.markSettingSeen(NewSettingsManager.DNS_AUTOMATION_SETTING)
            b.genSettingsTaskerTxt.setBadgeDotVisible(false)
            openAutomationActivity()
        }

        b.settingsIpInfoRl.setOnClickListener {
            b.dvIpInfoSwitch.isChecked = !b.dvIpInfoSwitch.isChecked
        }

        b.dvIpInfoSwitch.setOnCheckedChangeListener { _, isChecked ->
            persistentState.downloadIpInfo = isChecked
            logEvent("Download ipinfo inc set to $isChecked")
        }

        // Firebase error reporting toggle
        b.settingsFirebaseErrorReportingRl.setOnClickListener {
            b.settingsFirebaseErrorReportingSwitch.isChecked =
                !b.settingsFirebaseErrorReportingSwitch.isChecked
        }

        b.settingsFirebaseErrorReportingSwitch.setOnCheckedChangeListener { _: CompoundButton, isChecked: Boolean ->
            handleFirebaseErrorReportingToggle(isChecked)
        }

        b.tombstoneAppRl.setOnClickListener {
            b.tombstoneAppSwitch.isChecked = !b.tombstoneAppSwitch.isChecked
        }

        b.tombstoneAppSwitch.setOnCheckedChangeListener { _, isChecked ->
            persistentState.tombstoneApps = isChecked
            io { rdb.refresh(RefreshDatabase.ACTION_REFRESH_FORCE) }
            logEvent("Tombstone apps set to $isChecked")
        }

        b.settingsFirewallBubbleRl.setOnClickListener {
            enableAfterDelay(CLICK_DELAY_SHORT_MS, b.settingsFirewallBubbleRl)
            b.settingsFirewallBubbleSwitch.isChecked = !b.settingsFirewallBubbleSwitch.isChecked
        }

        b.settingsFirewallBubbleSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isAtleastQ()) {
                handleFirewallBubbleToggle(isChecked)
            }
        }

    }

    private fun handleFirebaseErrorReportingToggle(isChecked: Boolean) {
        if (isChecked) {
            // enable firebase error reporting
            FirebaseErrorReporting.setEnabled(true)
            b.settingsFirebaseErrorReportingSwitch.isChecked = true
            persistentState.firebaseErrorReportingEnabled = true
            setFirebaseUserId(persistentState.firebaseUserToken)
        } else {
            // disable firebase error reporting
            FirebaseErrorReporting.setEnabled(false)
            b.settingsFirebaseErrorReportingSwitch.isChecked = false
            persistentState.firebaseErrorReportingEnabled = false
        }
        logEvent("Firebase error reporting enabled set to $isChecked")
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun handleFirewallBubbleToggle(isChecked: Boolean) {
        if (isHandlingBubbleToggle) return
        isHandlingBubbleToggle = true

        if (isChecked) {
            enableFirewallBubble()
        } else {
            disableFirewallBubble()
        }

        isHandlingBubbleToggle = false
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun enableFirewallBubble() {
        // Persist the user's intent first; the switch already reflects it.
        persistentState.firewallBubbleEnabled = true

        // Android 13+ requires a notification permission to show any notification, including
        // bubbles. Request it if missing.
        if (isAtleastT() && !isNotificationPermissionGranted()) {
            try {
                bubbleNotificationPermissionResult.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (e: ActivityNotFoundException) {
                Logger.e(LOG_TAG_UI, "ActivityNotFoundException requesting notification permission: ${e.message}", e)
                invokeAndroidNotificationSetting()
            } catch (e: Exception) {
                Logger.e(LOG_TAG_UI, "err requesting notification permission: ${e.message}", e)
            }
            showToastUiCentered(
                this,
                getString(R.string.firewall_bubble_notification_permission_toast),
                Toast.LENGTH_LONG
            )
            logEvent("Firewall bubble notification permission requested")
            return
        }

        // Show the bubble now if the VPN is running. If bubbles are not allowed by the
        // system, showBubble() posts a fallback notification with an "Enable bubbles" action.
        if (VpnController.hasTunnel()) {
            BubbleHelper.showBubble(this, persistentState)
        } else {
            showToastUiCentered(
                this,
                getString(R.string.firewall_bubble_vpn_off_toast),
                Toast.LENGTH_SHORT
            )
        }
        logEvent("Firewall bubble enabled")
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun disableFirewallBubble() {
        persistentState.firewallBubbleEnabled = false
        BubbleHelper.resetBubbleState(this)
        logEvent("Firewall bubble disabled")
    }

    private fun updateAutoRestartUi() {
        b.genSettingsAutoRestartDesc.text =
            getString(
                R.string.two_argument_colon,
                getString(R.string.settings_auto_restart_desc),
                getAutoRestartDurationLabel(persistentState.vpnAutoRestartMinutes)
            )
    }

    private fun getAutoRestartDurationLabel(minutes: Int): String {
        return when (minutes) {
            15 -> getString(R.string.settings_auto_restart_option_15m)
            30 -> getString(R.string.settings_auto_restart_option_30m)
            60 -> getString(R.string.settings_auto_restart_option_1h)
            120 -> getString(R.string.settings_auto_restart_option_2h)
            240 -> getString(R.string.settings_auto_restart_option_4h)
            480 -> getString(R.string.settings_auto_restart_option_8h)
            else -> getString(R.string.settings_auto_restart_option_off)
        }
    }

    private fun showAutoRestartDialog() {
        val options = VpnAutoRestartManager.DURATION_OPTIONS_MINUTES
        val items = options.map { getAutoRestartDurationLabel(it) }.toTypedArray()
        val currentIndex = options.indexOf(persistentState.vpnAutoRestartMinutes).coerceAtLeast(0)

        val alertBuilder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        alertBuilder.setTitle(getString(R.string.settings_auto_restart_dialog_title))
        alertBuilder.setSingleChoiceItems(items, currentIndex) { dialog, which ->
            dialog.dismiss()
            if (currentIndex == which) {
                return@setSingleChoiceItems
            }
            val selectedMinutes = options[which]
            VpnAutoRestartManager.onSettingChanged(
                this,
                persistentState,
                selectedMinutes,
                VpnController.hasTunnel()
            )
            updateAutoRestartUi()
            logEvent("VPN auto-restart set to ${items[which]} ($selectedMinutes min)")
        }
        alertBuilder.create().show()
    }

    private fun showLogLifespanDialog() {
        val alertBuilder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        alertBuilder.setTitle(getString(R.string.settings_log_lifespan_heading))
        val items = LogLifespan.getLifespanStrings(this)
        val checkedItem = persistentState.logLifespan.toInt()
        alertBuilder.setSingleChoiceItems(items, checkedItem) { dialog, which ->
            dialog.dismiss()
            if (checkedItem == which) {
                return@setSingleChoiceItems
            }

            persistentState.logLifespan = which.toLong()
            workScheduler.schedulePurgeConnectionsLog()
            val selectedItem = items[which]
            b.genSettingsLogLifespanDesc.text = selectedItem
            logEvent("Log lifespan set to $selectedItem")

        }

        alertBuilder.create().show()
    }

    private fun showGoLoggerDialog() {
        // show dialog with logger options, change log level in GoVpnAdapter based on selection
        val alertBuilder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        alertBuilder.setTitle(getString(R.string.settings_go_log_heading))
        val items =
            arrayOf(
                getString(R.string.settings_gologger_dialog_option_0),
                getString(R.string.settings_gologger_dialog_option_1),
                getString(R.string.settings_gologger_dialog_option_2),
                getString(R.string.settings_gologger_dialog_option_3),
                getString(R.string.settings_gologger_dialog_option_4),
                getString(R.string.settings_gologger_dialog_option_5),
                getString(R.string.settings_gologger_dialog_option_6),
                getString(R.string.settings_gologger_dialog_option_7),
            )
        val checkedItem = persistentState.goLoggerLevel.toInt()
        alertBuilder.setSingleChoiceItems(items, checkedItem) { dialog, which ->
            dialog.dismiss()
            if (checkedItem == which) {
                return@setSingleChoiceItems
            }

            persistentState.goLoggerLevel = which.toLong()
            Logger.uiLogLevel = which.toLong()
            GoVpnAdapter.setLogLevel(persistentState.goLoggerLevel.toInt(), Logger.uiLogLevel.toInt(), persistentState.includeFileTrace)
            updateConfigLevel(persistentState.goLoggerLevel)
            val logLevel = if (persistentState.goLoggerLevel.toInt() == GO_LOG_LEVEL_EXTREME) GO_LOG_LEVEL_EXTREME_DISPLAY else persistentState.goLoggerLevel.toInt()
            b.genSettingsGoLogDesc.text = Logger.LoggerLevel.fromId(logLevel)?.name?.lowercase()
                    ?.replaceFirstChar(Char::titlecase)?.replace("_", " ").orEmpty()
            logEvent("Go log level set to ${Logger.LoggerLevel.fromId(logLevel)?.name}")
        }

        val cb = WgControlState(this, checkable = true)
        cb.text = getString(R.string.console_log_include_file_trace)
        cb.isChecked = persistentState.includeFileTrace
        cb.setOnCheckedChangeListener { _, isChecked ->
            persistentState.includeFileTrace = isChecked
            GoVpnAdapter.setLogLevel(
                persistentState.goLoggerLevel.toInt(),
                includeFileTrace = persistentState.includeFileTrace
            )
            logEvent("File trace set to $isChecked")
        }
        alertBuilder.setContent { NetworkCheckRow(cb) }

        alertBuilder.create().show()
    }


    private fun showBiometricDialog() {
        val alertBuilder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        alertBuilder.setTitle(getString(R.string.settings_biometric_dialog_heading))
        // show an list of options disable, enable immediate, ask after 5 min, ask after 15 min
        val item0 = getString(R.string.settings_biometric_dialog_option_0)
        val item1 = getString(R.string.settings_biometric_dialog_option_1)
        val item2 = getString(R.string.settings_biometric_dialog_option_2)
        val item3 = getString(R.string.settings_biometric_dialog_option_3)
        val items = arrayOf(item0, item1, item2, item3)

        val checkedItem = persistentState.biometricAuthType
        alertBuilder.setSingleChoiceItems(items, checkedItem) { dialog, which ->
            dialog.dismiss()
            if (persistentState.biometricAuthType == which) {
                return@setSingleChoiceItems
            }
            val bioMetricType = BioMetricType.fromValue(which)
            when (bioMetricType) {
                BioMetricType.OFF -> {
                    val txt = getString(R.string.two_argument_colon, getString(R.string.settings_biometric_desc),
                        getString(R.string.settings_biometric_dialog_option_0))
                    b.settingsBiometricDesc.text = txt
                    persistentState.biometricAuthType = BioMetricType.OFF.action
                    persistentState.biometricAuthTime = Constants.INIT_TIME_MS
                }

                BioMetricType.IMMEDIATE -> {
                    val txt = getString(R.string.two_argument_colon, getString(R.string.settings_biometric_desc),
                        getString(R.string.settings_biometric_dialog_option_1))
                    b.settingsBiometricDesc.text = txt
                    persistentState.biometricAuthType = BioMetricType.IMMEDIATE.action
                    persistentState.biometricAuthTime = Constants.INIT_TIME_MS
                }

                BioMetricType.FIVE_MIN -> {
                    val txt = getString(R.string.two_argument_colon, getString(R.string.settings_biometric_desc),
                        getString(R.string.settings_biometric_dialog_option_2))
                    b.settingsBiometricDesc.text = txt
                    persistentState.biometricAuthType = BioMetricType.FIVE_MIN.action
                    persistentState.biometricAuthTime = System.currentTimeMillis()
                }

                BioMetricType.FIFTEEN_MIN -> {
                    val txt = getString(R.string.two_argument_colon, getString(R.string.settings_biometric_desc),
                        getString(R.string.settings_biometric_dialog_option_3))
                    b.settingsBiometricDesc.text = txt
                    persistentState.biometricAuthType = BioMetricType.FIFTEEN_MIN.action
                    persistentState.biometricAuthTime = System.currentTimeMillis()
                }
            }
            if (bioMetricType.enabled()) {
                Logger.i(LOG_TAG_UI, "biometric auth enabled, switching to app lock alias")
                LauncherSwitcher.switchLauncherAlias(applicationContext, APP_LOCK_ALIAS, HOME_ALIAS)
                logEvent("biometric auth enabled with type: $bioMetricType")
            } else {
                Logger.i(LOG_TAG_UI, "biometric auth disabled, switching to home alias")
                LauncherSwitcher.switchLauncherAlias(applicationContext, HOME_ALIAS, APP_LOCK_ALIAS)
                logEvent("biometric auth disabled")
            }
        }
        alertBuilder.create().show()
    }

    private fun invokeChangeLocaleDialog() {
        val alertBuilder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        alertBuilder.setMaxHeightFraction(0.6f)
        alertBuilder.setTitle(getString(R.string.settings_locale_dialog_title))
        val languages = getLocaleEntries()
        val items = languages.keys.toTypedArray()
        val selectedKey = AppCompatDelegate.getApplicationLocales()
            .takeIf { !it.isEmpty }
            ?.get(0)
            ?.toLanguageTag()
        var checkedItem = 0
        languages.values.forEachIndexed { index, s ->
            if (s == selectedKey) {
                checkedItem = index
            }
        }
        alertBuilder.setSingleChoiceItems(items, checkedItem) { dialog, which ->
            dialog.dismiss()
            val item = items[which]
            val tag = languages[item].orEmpty()
            if (tag.isBlank()) {
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
            } else {
                // https://developer.android.com/guide/topics/resources/app-languages#app-language-settings
                val locale = Locale.forLanguageTag(languages.getOrDefault(item, "en-US"))
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.create(locale))
            }
            logEvent("App locale changed to $tag")
        }
        alertBuilder.setNeutralButton(getString(R.string.settings_locale_dialog_neutral)) { dialog, _ ->
            dialog.dismiss()
            openUrl(this, getString(R.string.about_translate_link))
        }
        alertBuilder.create().show()
    }

    // read the list of supported languages from locale_config.xml
    private fun getLocalesFromLocaleConfig(): LocaleListCompat {
        val tagsList = mutableListOf<CharSequence>()
        try {
            val xpp: XmlPullParser = resources.getXml(R.xml.locale_config)
            while (xpp.eventType != XmlPullParser.END_DOCUMENT) {
                if (xpp.eventType == XmlPullParser.START_TAG) {
                    if (xpp.name == "locale") {
                        tagsList.add(xpp.getAttributeValue(0))
                      }
                  }
                  xpp.next()
              }
          } catch (e: XmlPullParserException) {
              Logger.e(LOG_TAG_UI, "error parsing locale_config.xml", e)
          } catch (e: IOException) {
              Logger.e(LOG_TAG_UI, "error parsing locale_config.xml", e)
          }

          return LocaleListCompat.forLanguageTags(tagsList.joinToString(","))
      }

      private fun getLocaleEntries(): Map<String, String> {
          val localeList = getLocalesFromLocaleConfig()
          val map = mutableMapOf<String, String>()

          // Add default/system locale option first
          map[getString(R.string.settings_locale_dialog_default)] = ""
          
          // Add all available locales from locale_config.xml
          for (i in 0 until localeList.size()) {
              localeList[i]?.let { locale ->
                  map[locale.displayName] = locale.toLanguageTag()
              }
          }
          return map
      }

      private fun invokeImportExport() {
          if (this.isFinishing || this.isDestroyed) {
              Logger.w(LOG_TAG_UI, "err opening bkup btmsheet, activity is destroyed")
              return
          }

          val bottomSheetFragment = BackupRestoreBottomSheet()
          bottomSheetFragment.show(this.supportFragmentManager, bottomSheetFragment.tag)
      }

      private fun openAutomationActivity() {
          if (this.isFinishing || this.isDestroyed) {
              Logger.w(LOG_TAG_UI, "err opening automation activity, activity is destroyed")
              return
          }

          startActivity(Intent(this, AutomationActivity::class.java))
          logEvent("Automation settings opened")
      }

      private fun updateAutomationSummary() {
          val packages = AutomationActivity.parsePackages(persistentState.appTriggerPackages)
          if (packages.isEmpty()) {
              b.genSettingsTaskerDesc.text = getString(R.string.adv_taster_desc)
              return
          }
          val modules = buildList {
              add(getString(R.string.app_mode_wireguard))
              if (persistentState.wgTaskerAutomationEnabled) add(getString(R.string.lbl_wireguard))
              if (persistentState.dnsTaskerAutomationEnabled) add(getString(R.string.dns_mode_info_title))
          }
          val countText = resources.getQuantityString(
              R.plurals.automation_status_apps_allowed,
              packages.size,
              packages.size
          )
          b.genSettingsTaskerDesc.text = getString(
              R.string.two_argument_dot,
              countText,
              modules.joinToString(", ")
          )
      }

      private fun openConsoleLogActivity() {
          try {
              val intent = Intent(this, ConsoleLogActivity::class.java)
              startActivity(intent)
          } catch (e: Exception) {
              Logger.e(LOG_TAG_UI, "err opening console log activity ${e.message}", e)
          }
      }

    private fun Context.isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
    }

    private fun showThemeDialog() {
        val alertBuilder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        alertBuilder.setTitle(getString(R.string.settings_theme_dialog_title))
        val items = if (isAtleastS()) {
            arrayOf(
                getString(R.string.settings_theme_dialog_themes_1),
                getString(R.string.settings_theme_dialog_themes_2),
                getString(R.string.settings_theme_dialog_themes_3),
                getString(R.string.settings_theme_dialog_themes_4),
                getString(R.string.settings_theme_dialog_themes_5),
                getString(R.string.settings_theme_dialog_themes_6),
                getString(R.string.settings_theme_dialog_themes_7)
            )
        } else {
            arrayOf(
                getString(R.string.settings_theme_dialog_themes_1),
                getString(R.string.settings_theme_dialog_themes_2),
                getString(R.string.settings_theme_dialog_themes_3),
                getString(R.string.settings_theme_dialog_themes_4),
                getString(R.string.settings_theme_dialog_themes_5),
                getString(R.string.settings_theme_dialog_themes_6)
            )
        }
        val checkedItem = persistentState.theme
        alertBuilder.setSingleChoiceItems(items, checkedItem) { dialog, which ->
            dialog.dismiss()
            if (persistentState.theme == which) {
                return@setSingleChoiceItems
            }

            persistentState.theme = which
            isThemeChanged = true
            logEvent("App theme changed, theme id: $theme")
            when (which) {
                Themes.SYSTEM_DEFAULT.id -> {
                    if (isDarkThemeOn()) {
                        setThemeRecreate(R.style.AppTheme)
                    } else {
                        setThemeRecreate(R.style.AppThemeWhite)
                    }
                }
                Themes.LIGHT.id -> {
                    setThemeRecreate(R.style.AppThemeWhite)
                }
                Themes.DARK.id -> {
                    setThemeRecreate(R.style.AppTheme)
                }
                Themes.TRUE_BLACK.id -> {
                    setThemeRecreate(R.style.AppThemeTrueBlack)
                }
                Themes.LIGHT_PLUS.id -> {
                    setThemeRecreate(R.style.AppThemeWhitePlus)
                }
                Themes.DARK_PLUS.id -> {
                    setThemeRecreate(R.style.AppThemeTrueBlackPlus)
                }
                Themes.DARK_FROST.id -> {
                    setThemeRecreate(R.style.AppThemeTrueBlackFrost)
                }
            }
        }
        alertBuilder.create().show()
    }

    private fun setThemeRecreate(theme: Int) {
        setTheme(theme)
        recreate()
    }

    private fun showNotificationActionDialog() {
        val alertBuilder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        alertBuilder.setTitle(getString(R.string.settings_notification_dialog_title))
        val items =
            arrayOf(
                getString(R.string.settings_notification_dialog_option_1),
                getString(R.string.settings_notification_dialog_option_2),
                getString(R.string.settings_notification_dialog_option_3)
            )
        val checkedItem = persistentState.notificationActionType
        alertBuilder.setSingleChoiceItems(items, checkedItem) { dialog, which ->
            dialog.dismiss()
            if (persistentState.notificationActionType == which) {
                return@setSingleChoiceItems
            }

            when (NotificationActionType.getNotificationActionType(which)) {
                NotificationActionType.PAUSE_STOP -> {
                    b.genSettingsNotificationDesc.text =
                        getString(
                            R.string.settings_notification_desc,
                            getString(R.string.settings_notification_desc1)
                        )
                    persistentState.notificationActionType =
                        NotificationActionType.PAUSE_STOP.action
                }

                NotificationActionType.DNS_FIREWALL -> {
                    b.genSettingsNotificationDesc.text =
                        getString(
                            R.string.settings_notification_desc,
                            getString(R.string.settings_notification_desc2)
                        )
                    persistentState.notificationActionType =
                        NotificationActionType.DNS_FIREWALL.action
                }

                NotificationActionType.NONE -> {
                    b.genSettingsNotificationDesc.text =
                        getString(
                            R.string.settings_notification_desc,
                            getString(R.string.settings_notification_desc3)
                        )
                    persistentState.notificationActionType = NotificationActionType.NONE.action
                }
            }
            logEvent("Notification action type set to ${NotificationActionType.getNotificationActionType(which)}")
        }
        alertBuilder.create().show()
    }

    fun setFirebaseUserId(token: String) {
        try {
            FirebaseErrorReporting.setUserId(token)
        } catch (_: Exception) {
        }
    }

    private fun setupTokenUi() {
        val now = System.currentTimeMillis()
        val fortyFiveDaysMs = TimeUnit.DAYS.toMillis(TOKEN_REGENERATION_PERIOD_DAYS)

        var token = persistentState.firebaseUserToken
        var ts = persistentState.firebaseUserTokenTimestamp
        if (token.isBlank() || now - ts > fortyFiveDaysMs) {
            token = getRandomString(TOKEN_LENGTH)
            ts = now
            persistentState.firebaseUserToken = token
            persistentState.firebaseUserTokenTimestamp = ts
        }
    }

    override fun onResume() {
        super.onResume()
        updateAutomationSummary()
        showNewBadgeIfNeeded()
        // app notification permission android 13
        showEnableNotificationSettingIfNeeded()

        // Keep the bubble switch in sync with the persisted intent. This matters when
        // the bubble is dismissed via the notification (which flips the persisted flag
        // from a BroadcastReceiver) or when the user returns from system settings.
        if (isAtleastQ()) {
            b.settingsFirewallBubbleSwitch.isChecked = persistentState.firewallBubbleEnabled

            // If the user enabled bubbles in system settings while away, make sure the
            // bubble is actually shown (or the fallback is upgraded to a real bubble).
            if (persistentState.firewallBubbleEnabled && BubbleHelper.isBubbleEligible(this)) {
                if (VpnController.hasTunnel()) {
                    BubbleHelper.showBubble(this, persistentState)
                }
            }
        }

        if (BuildConfig.ENABLE_FLIGHT_RECORDER) {
            updateFlightRecorderSummary()
        }
    }

    /** Refreshes the archive count and total-size summary line on the flight recorder logs row. */
    private fun updateFlightRecorderSummary() {
        flightRecorderSummaryJob?.cancel()
        flightRecorderSummaryJob =
            lifecycleScope.launch {
                val (count, totalBytes) =
                    withContext(Dispatchers.IO) {
                        val archives = FlightRecorder.listArchives()
                        archives.size to archives.sumOf { it.length() }
                    }
                if (isFinishing || isDestroyed) return@launch
                b.settingsFlightRecorderFilesDesc.text =
                    if (count == 0) {
                        getString(R.string.settings_flight_recorder_logs_empty)
                    } else {
                        getString(
                            R.string.settings_flight_recorder_logs_summary,
                            count,
                            Formatter.formatFileSize(this@MiscSettingsActivity, totalBytes)
                        )
                    }
            }
    }

    /** Loads flight recorder archives off the main thread and opens the browser/actions dialog. */
    private fun showFlightRecorderLogsDialog() {
        lifecycleScope.launch {
            val archives = withContext(Dispatchers.IO) { FlightRecorder.listArchives() }
            if (isFinishing || isDestroyed) return@launch

            val builder =
                MaterialAlertDialogBuilder(this@MiscSettingsActivity)
                    .setTitle(R.string.settings_flight_recorder_dialog_title)
                    .setPositiveButton(R.string.settings_flight_recorder_save_now) { _, _ ->
                        saveFlightRecorderNow()
                    }
                    .setNegativeButton(R.string.close, null)

            if (archives.isEmpty()) {
                builder.setMessage(R.string.settings_flight_recorder_logs_empty)
            } else {
                val labels =
                    archives
                        .map { file ->
                            val sizeText =
                                Formatter.formatFileSize(this@MiscSettingsActivity, file.length())
                            "${file.name} ($sizeText)"
                        }
                        .toTypedArray()
                builder.setItems(labels) { _, which ->
                    showFlightRecorderArchiveActionsDialog(archives[which])
                }
                builder.setNeutralButton(R.string.settings_flight_recorder_clear_all) { _, _ ->
                    clearAllFlightRecorderArchives()
                }
            }
            builder.show()
        }
    }

    /** Presents Share / Open / Delete actions for a single flight recorder archive. */
    private fun showFlightRecorderArchiveActionsDialog(file: File) {
        val actions =
            arrayOf(
                getString(R.string.settings_flight_recorder_action_share),
                getString(R.string.settings_flight_recorder_action_open),
                getString(R.string.settings_flight_recorder_action_delete)
            )
        MaterialAlertDialogBuilder(this)
            .setTitle(file.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> shareFlightRecorderArchive(file)
                    1 -> openFlightRecorderArchive(file)
                    2 -> {
                        lifecycleScope.launch {
                            val deleteFailed =
                                withContext(Dispatchers.IO) {
                                    !FlightRecorder.deleteArchive(this@MiscSettingsActivity, file)
                                }
                            if (isFinishing || isDestroyed) return@launch
                            if (deleteFailed) {
                                showToastUiCentered(
                                    this@MiscSettingsActivity,
                                    getString(R.string.bug_report_delete_failed, file.name),
                                    Toast.LENGTH_SHORT
                                )
                            } else {
                                updateFlightRecorderSummary()
                            }
                        }
                    }
                }
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun shareFlightRecorderArchive(file: File) {
        lifecycleScope.launch {
            try {
                val uri =
                    withContext(Dispatchers.IO) {
                        FlightRecorder.resolveShareableUri(this@MiscSettingsActivity, file)
                    }
                if (isFinishing || isDestroyed) return@launch
                val sendIntent =
                    Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                startActivity(
                    Intent.createChooser(
                        sendIntent,
                        getString(R.string.about_save_logs_share_title)
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                if (isFinishing || isDestroyed) return@launch
                Logger.w(
                    LOG_TAG_UI,
                    "err sharing flight recorder archive: ${err.message}",
                    err
                )
                showToastUiCentered(
                    this@MiscSettingsActivity,
                    getString(R.string.about_save_logs_failed),
                    Toast.LENGTH_SHORT
                )
            }
        }
    }

    private fun openFlightRecorderArchive(file: File) {
        lifecycleScope.launch {
            try {
                val uri =
                    withContext(Dispatchers.IO) {
                        FlightRecorder.resolveShareableUri(this@MiscSettingsActivity, file)
                    }
                if (isFinishing || isDestroyed) return@launch
                val viewIntent =
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/zip")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                startActivity(viewIntent)
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                if (isFinishing || isDestroyed) return@launch
                Logger.w(
                    LOG_TAG_UI,
                    "err opening flight recorder archive: ${err.message}",
                    err
                )
                showToastUiCentered(
                    this@MiscSettingsActivity,
                    getString(R.string.bug_report_error_opening_file),
                    Toast.LENGTH_SHORT
                )
            }
        }
    }

    private fun saveFlightRecorderNow() {
        lifecycleScope.launch {
            val saved =
                withContext(Dispatchers.IO) {
                    FlightRecorder.snapshotNow(
                        FlightRecorder.TriggerReason.MANUAL,
                        detail = "settings_button"
                    )
                }
            if (isFinishing || isDestroyed) return@launch
            if (saved != null && saved.exists()) {
                showToastUiCentered(
                    this@MiscSettingsActivity,
                    getString(R.string.about_save_logs_success, saved.name),
                    Toast.LENGTH_SHORT
                )
            } else {
                showToastUiCentered(
                    this@MiscSettingsActivity,
                    getString(R.string.about_save_logs_failed),
                    Toast.LENGTH_SHORT
                )
            }
            updateFlightRecorderSummary()
        }
    }

    private fun clearAllFlightRecorderArchives() {
        lifecycleScope.launch {
            val deleted = withContext(Dispatchers.IO) { FlightRecorder.clearArchives() }
            if (isFinishing || isDestroyed) return@launch
            showToastUiCentered(
                this@MiscSettingsActivity,
                getString(R.string.settings_flight_recorder_cleared, deleted),
                Toast.LENGTH_SHORT
            )
            updateFlightRecorderSummary()
        }
    }

    private fun showNewBadgeIfNeeded() {
        b.genSettingsTaskerTxt.setBadgeDotVisible(
            NewSettingsManager.shouldShowBadge(NewSettingsManager.DNS_AUTOMATION_SETTING)
        )
        b.genSettingsNotificationStatsTxt.setBadgeDotVisible(
            NewSettingsManager.shouldShowBadge(
                NewSettingsManager.NOTIFICATION_ACTIVITY_SUMMARY_SETTING
            )
        )
    }

    private fun registerForActivityResult() {
        // Sets up permissions request launcher for the generic app-notification switch.
        notificationPermissionResult =
            registerForActivityResult(ActivityResultContracts.RequestPermission()) {
                persistentState.shouldRequestNotificationPermission = it
                if (it) {
                    Logger.i(LOG_TAG_VPN, "User allowed notification permission for the app")
                    b.settingsActivityAppNotificationRl.visibility = View.VISIBLE
                    b.settingsActivityAppNotificationSwitch.isChecked = true
                } else {
                    Logger.w(LOG_TAG_VPN, "User rejected notification permission for the app")
                    b.settingsActivityAppNotificationRl.visibility = View.VISIBLE
                    b.settingsActivityAppNotificationSwitch.isChecked = false
                    invokeAndroidNotificationSetting()
                }
                logEvent("Notification permission granted: $it")
            }

        // Permission request launcher used exclusively by the firewall bubble toggle.
        bubbleNotificationPermissionResult =
            registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                if (granted) {
                    Logger.i(LOG_TAG_UI, "Notification permission granted for bubble")
                    persistentState.firewallBubbleEnabled = true
                    if (isAtleastQ()) {
                        if (VpnController.hasTunnel()) {
                            BubbleHelper.showBubble(this, persistentState)
                        } else {
                            showToastUiCentered(
                                this,
                                getString(R.string.firewall_bubble_vpn_off_toast),
                                Toast.LENGTH_SHORT
                            )
                        }
                    }
                    logEvent("Firewall bubble notification permission granted")
                } else {
                    Logger.w(LOG_TAG_UI, "Notification permission denied for bubble")
                    persistentState.firewallBubbleEnabled = false
                    b.settingsFirewallBubbleSwitch.isChecked = false
                    showToastUiCentered(
                        this,
                        getString(R.string.firewall_bubble_notification_permission_toast),
                        Toast.LENGTH_LONG
                    )
                    logEvent("Firewall bubble notification permission denied")
                }
            }

    }

    private fun invokeNotificationPermission() {
        if (!isAtleastT()) {
            // notification permission is needed for version 13 or above
            return
        }

        if (isNotificationPermissionGranted()) {
            // notification already granted
            invokeAndroidNotificationSetting()
            return
        }

        try {
            notificationPermissionResult.launch(Manifest.permission.POST_NOTIFICATIONS)
        } catch (e: ActivityNotFoundException) {
            Logger.e(
                LOG_TAG_VPN,
                "ActivityNotFoundException while requesting notification permission: ${e.message}",
                e
            )
            showToastUiCentered(
                this,
                getString(R.string.blocklist_update_check_failure),
                Toast.LENGTH_SHORT
            )
            // Fallback: try opening notification settings directly
            invokeAndroidNotificationSetting()
        } catch (e: Exception) {
            Logger.e(
                LOG_TAG_VPN,
                "err while requesting notification permission: ${e.message}",
                e
            )
            showToastUiCentered(
                this,
                getString(R.string.blocklist_update_check_failure),
                Toast.LENGTH_SHORT
            )
        }
    }

    private fun invokeAndroidNotificationSetting() {
        val packageName = this.packageName
        try {
            val intent = Intent()
            if (Utilities.isAtleastO()) {
                intent.action = Settings.ACTION_APP_NOTIFICATION_SETTINGS
                intent.putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            } else {
                intent.action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                intent.addCategory(Intent.CATEGORY_DEFAULT)
                intent.data = "$SCHEME_PACKAGE:$packageName".toUri()
            }
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            showToastUiCentered(
                this,
                getString(R.string.notification_screen_error),
                Toast.LENGTH_SHORT
            )
            Logger.w(LOG_TAG_UI, "activity not found ${e.message}", e)
        }
    }

    private fun showEnableNotificationSettingIfNeeded() {
        if (!isAtleastT()) {
            // notification permission and persistent is only needed for version 13 or above
            b.settingsActivityAppNotificationRl.visibility = View.GONE
            b.dividerNotification.visibility = View.GONE
            b.settingsActivityAppNotificationPersistentRl.visibility = View.GONE
            b.dividerAppNotification.visibility = View.GONE
            return
        }

        if (isNotificationPermissionGranted()) {
            // notification permission is granted to the app, enable switch
            b.settingsActivityAppNotificationRl.visibility = View.VISIBLE
            b.dividerNotification.visibility = View.VISIBLE
            b.settingsActivityAppNotificationSwitch.isChecked = true
            if (!persistentState.shouldRequestNotificationPermission) {
                // if the user has already granted the permission, set the flag to true
                persistentState.shouldRequestNotificationPermission = true
            }
        } else {
            b.settingsActivityAppNotificationRl.visibility = View.VISIBLE
            b.dividerNotification.visibility = View.VISIBLE
            b.settingsActivityAppNotificationSwitch.isChecked = false
            persistentState.shouldRequestNotificationPermission = false
        }
        b.settingsActivityAppNotificationPersistentRl.visibility = View.VISIBLE
        b.dividerAppNotification.visibility = View.VISIBLE
        b.settingsActivityAppNotificationPersistentSwitch.isChecked =
            persistentState.persistentNotification
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun isNotificationPermissionGranted(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
    }

    private fun enableAfterDelay(ms: Long, vararg views: WgControlState) {
        for (v in views) v.isEnabled = false

        delay(ms, lifecycleScope) { for (v in views) v.isEnabled = true }
    }

    private fun logEvent(details: String) {
        eventLogger.log(EventType.UI_TOGGLE, Severity.LOW, "Misc settings", EventSource.UI, true, details)
    }

    private fun io(f: suspend () -> Unit) = lifecycleScope.launch(Dispatchers.IO) { f() }
}
