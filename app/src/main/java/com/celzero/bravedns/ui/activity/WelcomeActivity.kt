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

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.celzero.bravedns.R
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.ui.HomeScreenActivity
import com.celzero.bravedns.util.InstalledAppsPermission
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleast37
import com.celzero.bravedns.util.Utilities.isAtleastO
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.Utilities.isAtleastT
import com.celzero.bravedns.util.Utilities.isOtherVpnHasAlwaysOn
import com.celzero.bravedns.util.Utilities.showToastUiCentered
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.android.ext.android.getKoin
import org.koin.android.ext.android.inject

import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.celzero.bravedns.ui.compose.RethinkTheme
import com.celzero.bravedns.ui.compose.utilities.WelcomeScreen
import com.celzero.bravedns.ui.compose.utilities.WelcomeUiState
import com.celzero.bravedns.ui.compose.utilities.WelcomePermission
import com.celzero.bravedns.ui.compose.wireguard.WgAlertDialogBuilder

class WelcomeActivity : BaseActivity() {
    private lateinit var presentation: WelcomeUiState
    private val persistentState by inject<PersistentState>()
    private var pendingAutoStartAfterGrant: Boolean = false
    private var openedSettingsForInstalledAppsPerm: Boolean = false
    private var notifPromptedInOnboarding: Boolean = false
    private var installedAppsPromptedInOnboarding: Boolean = false
    private var localNetPromptedInOnboarding: Boolean = false

    private val vpnPrepareLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            refreshPermissionCardsUi()
            if (
                result.resultCode == RESULT_OK &&
                    isVpnPermissionGranted() &&
                    pendingAutoStartAfterGrant
            ) {
                continueAutoStartFlow()
            } else {
                pendingAutoStartAfterGrant = false
            }
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            notifPromptedInOnboarding = true
            persistentState.shouldRequestNotificationPermission = granted
            Logger.i(LOG_TAG_UI, "Welcome notification permission granted? $granted")
            refreshPermissionCardsUi()
            if (pendingAutoStartAfterGrant) {
                continueAutoStartFlow()
            }
        }

    private val localNetworkPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            localNetPromptedInOnboarding = true
            Logger.i(LOG_TAG_UI, "Welcome local network permission granted? $granted")
            refreshPermissionCardsUi()
            if (granted && pendingAutoStartAfterGrant) {
                continueAutoStartFlow()
            } else {
                pendingAutoStartAfterGrant = false
            }
        }

    private val installedAppsPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            installedAppsPromptedInOnboarding = true
            if (granted) {
                refreshInstalledAppsDatabase()
            }
            refreshPermissionCardsUi()
            if (pendingAutoStartAfterGrant) {
                continueAutoStartFlow()
            } else if (!granted) {
                showInstalledAppsSettingsDialog(continueAutoStartOnClose = false)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        val resolvedTheme = Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme)
        theme.applyStyle(resolvedTheme, true)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        presentation = WelcomeUiState(savedInstanceState?.getInt("welcome.page") ?: 0)

        savedInstanceState?.let {
            pendingAutoStartAfterGrant = it.getBoolean(KEY_PENDING_AUTO_START, false)
            openedSettingsForInstalledAppsPerm =
                it.getBoolean(KEY_OPENED_SETTINGS_INSTALLED_APPS, false)
            notifPromptedInOnboarding = it.getBoolean(KEY_NOTIF_PROMPTED, false)
            installedAppsPromptedInOnboarding = it.getBoolean(KEY_INSTALLED_APPS_PROMPTED, false)
            localNetPromptedInOnboarding = it.getBoolean(KEY_LOCAL_NET_PROMPTED, false)
        }

        handleFrostEffectIfNeeded(persistentState.theme)

        if (isAtleastQ()) {
            val isLight = Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightNavigationBars =
                isLight
            window.isNavigationBarContrastEnforced = false
        }

        setContent {
            RethinkTheme { WelcomeScreen(presentation, ::handleSkipAction, ::handleFinalSlidePrimaryAction) }
        }
        onBackPressedDispatcher.addCallback(this) {
            if (presentation.currentItem > 0) presentation.goTo(presentation.currentItem - 1)
            else launchHomeScreen()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("welcome.page", presentation.currentItem)
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PENDING_AUTO_START, pendingAutoStartAfterGrant)
        outState.putBoolean(KEY_OPENED_SETTINGS_INSTALLED_APPS, openedSettingsForInstalledAppsPerm)
        outState.putBoolean(KEY_NOTIF_PROMPTED, notifPromptedInOnboarding)
        outState.putBoolean(KEY_INSTALLED_APPS_PROMPTED, installedAppsPromptedInOnboarding)
        outState.putBoolean(KEY_LOCAL_NET_PROMPTED, localNetPromptedInOnboarding)
    }

    override fun onResume() {
        super.onResume()
        val resumeAutoStartFromSettings =
            openedSettingsForInstalledAppsPerm && pendingAutoStartAfterGrant
        if (openedSettingsForInstalledAppsPerm) {
            openedSettingsForInstalledAppsPerm = false
            if (InstalledAppsPermission.isPermissionGranted(this)) {
                refreshInstalledAppsDatabase()
            }
        }
        refreshPermissionCardsUi()

        if (resumeAutoStartFromSettings) {
            continueAutoStartFlow()
        }
    }

    private fun handleSkipAction() {
        when (resolveSkipAction(presentation.currentItem, SLIDE_COUNT)) {
            SkipAction.JUMP_TO_FINAL_SLIDE -> {
                presentation.goTo(SLIDE_COUNT - 1)
            }
            SkipAction.LAUNCH_HOME_SCREEN -> {
                launchHomeScreen(autoStartVpn = false)
            }
        }
    }

    private fun handleFinalSlidePrimaryAction() {
        pendingAutoStartAfterGrant = true
        continueAutoStartFlow()
    }

    private fun continueAutoStartFlow() {
        if (!pendingAutoStartAfterGrant) return

        val step = resolveNextOnboardingStep(
            otherVpnAlwaysOn = isOtherVpnHasAlwaysOn(this),
            localNetworkGranted = hasLocalNetworkPermission(),
            vpnGranted = isVpnPermissionGranted(),
            needsNotificationPrompt = shouldPromptNotificationsInAutoStart(),
            needsInstalledAppsPrompt = shouldPromptInstalledAppsInAutoStart()
        )

        when (step) {
            OnboardingActionStep.SHOW_ALWAYS_ON_CONFLICT -> {
                pendingAutoStartAfterGrant = false
                showAlwaysOnVpnConflictDialog()
            }
            OnboardingActionStep.REQUEST_LOCAL_NETWORK -> {
                if (isAtleast37()) {
                    requestLocalNetworkPermission(autoStartAfterGrant = true)
                } else {
                    pendingAutoStartAfterGrant = false
                }
            }
            OnboardingActionStep.REQUEST_VPN_CONSENT -> {
                requestVpnConsent(autoStartAfterGrant = true)
            }
            OnboardingActionStep.REQUEST_NOTIFICATIONS -> {
                requestNotificationPermission(autoStartAfterGrant = true)
            }
            OnboardingActionStep.REQUEST_INSTALLED_APPS -> {
                requestInstalledAppsPermission(autoStartAfterGrant = true)
            }
            OnboardingActionStep.LAUNCH_AND_START_VPN -> {
                pendingAutoStartAfterGrant = false
                launchHomeScreen(autoStartVpn = true)
            }
        }
    }

    private fun requestVpnConsent(autoStartAfterGrant: Boolean) {
        if (isOtherVpnHasAlwaysOn(this)) {
            pendingAutoStartAfterGrant = false
            showAlwaysOnVpnConflictDialog()
            return
        }

        val prepareVpnIntent: Intent? = try {
            VpnService.prepare(this)
        } catch (e: NullPointerException) {
            Logger.e(LOG_TAG_VPN, "Device does not support system-wide VPN mode", e)
            pendingAutoStartAfterGrant = false
            if (autoStartAfterGrant) {
                launchHomeScreen(autoStartVpn = false)
            }
            return
        } catch (e: IllegalStateException) {
            Logger.e(LOG_TAG_VPN, "VPN is in lockdown mode, cannot prepare VPN service", e)
            pendingAutoStartAfterGrant = false
            showToastUiCentered(
                this,
                getString(R.string.hsf_vpn_lockdown_prepare_failure),
                Toast.LENGTH_LONG
            )
            return
        } catch (e: SecurityException) {
            Logger.e(LOG_TAG_VPN, "SecurityException preparing VPN service: ${e.message}", e)
            pendingAutoStartAfterGrant = false
            showToastUiCentered(
                this,
                getString(R.string.hsf_vpn_prepare_failure),
                Toast.LENGTH_LONG
            )
            if (autoStartAfterGrant) {
                launchHomeScreen(autoStartVpn = false)
            }
            return
        }

        if (prepareVpnIntent == null) {
            refreshPermissionCardsUi()
            if (autoStartAfterGrant) {
                pendingAutoStartAfterGrant = true
                continueAutoStartFlow()
            }
            return
        }

        pendingAutoStartAfterGrant = autoStartAfterGrant
        try {
            vpnPrepareLauncher.launch(prepareVpnIntent)
        } catch (e: ActivityNotFoundException) {
            Logger.e(LOG_TAG_VPN, "Activity not found to prepare VPN service", e)
            pendingAutoStartAfterGrant = false
            showToastUiCentered(
                this,
                getString(R.string.hsf_vpn_prepare_failure),
                Toast.LENGTH_LONG
            )
            if (autoStartAfterGrant) {
                launchHomeScreen(autoStartVpn = false)
            }
        }
    }

    @SuppressLint("InlinedApi")
    private fun requestNotificationPermission(autoStartAfterGrant: Boolean) {
        if (!isAtleastT()) {
            if (autoStartAfterGrant) continueAutoStartFlow()
            return
        }
        if (hasNotificationPermission()) {
            refreshPermissionCardsUi()
            if (autoStartAfterGrant) continueAutoStartFlow()
            return
        }
        if (
            !autoStartAfterGrant &&
                notifPromptedInOnboarding &&
                !ActivityCompat.shouldShowRequestPermissionRationale(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                )
        ) {
            openNotificationSettings()
            return
        }
        notifPromptedInOnboarding = true
        pendingAutoStartAfterGrant = autoStartAfterGrant
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    @RequiresApi(Build.VERSION_CODES.CINNAMON_BUN)
    private fun requestLocalNetworkPermission(autoStartAfterGrant: Boolean) {
        if (hasLocalNetworkPermission()) {
            refreshPermissionCardsUi()
            if (autoStartAfterGrant) {
                pendingAutoStartAfterGrant = true
                continueAutoStartFlow()
            }
            return
        }
        if (
            localNetPromptedInOnboarding &&
                !ActivityCompat.shouldShowRequestPermissionRationale(
                    this,
                    Manifest.permission.ACCESS_LOCAL_NETWORK
                )
        ) {
            pendingAutoStartAfterGrant = false
            showLocalNetworkSettingsDialog()
            return
        }
        localNetPromptedInOnboarding = true
        pendingAutoStartAfterGrant = autoStartAfterGrant
        localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    private fun requestInstalledAppsPermission(autoStartAfterGrant: Boolean) {
        if (!InstalledAppsPermission.isOemPermissionSupported(this)) {
            if (autoStartAfterGrant) continueAutoStartFlow()
            return
        }
        if (InstalledAppsPermission.isPermissionGranted(this)) {
            refreshPermissionCardsUi()
            if (autoStartAfterGrant) continueAutoStartFlow()
            return
        }
        installedAppsPromptedInOnboarding = true
        pendingAutoStartAfterGrant = autoStartAfterGrant
        when (InstalledAppsPermission.resolveGrantAction(this)) {
            InstalledAppsPermission.GrantAction.REQUEST_RUNTIME_PERMISSION -> {
                installedAppsPermissionLauncher.launch(
                    InstalledAppsPermission.PERMISSION_GET_INSTALLED_APPS
                )
            }
            InstalledAppsPermission.GrantAction.OPEN_SETTINGS_DIALOG -> {
                showInstalledAppsSettingsDialog(continueAutoStartOnClose = autoStartAfterGrant)
            }
        }
    }

    private fun showAlwaysOnVpnConflictDialog() {
        if (isFinishing || isDestroyed) return
        val builder = WgAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.always_on_dialog_heading)
        builder.setMessage(R.string.always_on_dialog)
        builder.setPositiveButton(R.string.always_on_dialog_positive_btn) { _, _ ->
            UIUtils.openVpnProfile(this)
        }
        builder.setNegativeButton(R.string.lbl_cancel, null)
        val dialog = builder.create()
        dialog.show()
    }

    private fun showLocalNetworkSettingsDialog() {
        if (isFinishing || isDestroyed) return
        val appName =
            if (Utilities.isAlphaBuild()) getString(R.string.app_name_alpha)
            else getString(R.string.app_name)
        val builder = WgAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.hsf_local_network_permission_dialog_heading)
        builder.setMessage(getString(R.string.hsf_local_network_permission_dialog_message, appName))
        builder.setPositiveButton(R.string.lbl_proceed) { _, _ ->
            UIUtils.openAppInfo(this)
        }
        builder.setNegativeButton(R.string.lbl_dismiss, null)
        val dialog = builder.create()
        dialog.show()
    }

    private fun openNotificationSettings() {
        try {
            if (isAtleastO()) {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                }
                startActivity(intent)
            } else {
                UIUtils.openAppInfo(this)
            }
        } catch (e: ActivityNotFoundException) {
            Logger.w(LOG_TAG_UI, "err opening notification settings: ${e.message}", e)
            UIUtils.openAppInfo(this)
        }
    }

    private fun showInstalledAppsSettingsDialog(continueAutoStartOnClose: Boolean) {
        if (isFinishing || isDestroyed) return
        val appName =
            if (Utilities.isAlphaBuild()) getString(R.string.app_name_alpha)
            else getString(R.string.app_name)
        val builder = WgAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.category_name_installed)
        builder.setMessage(getString(R.string.fapps_installed_apps_perm_dialog_msg, appName))
        builder.setPositiveButton(R.string.always_on_dialog_positive_btn) { _, _ ->
            openedSettingsForInstalledAppsPerm = true
            pendingAutoStartAfterGrant = continueAutoStartOnClose
            UIUtils.openAppInfo(this)
        }
        builder.setNegativeButton(R.string.lbl_dismiss) { _, _ ->
            if (continueAutoStartOnClose && pendingAutoStartAfterGrant) {
                continueAutoStartFlow()
            }
        }
        builder.setOnCancelListener {
            if (continueAutoStartOnClose && pendingAutoStartAfterGrant) {
                continueAutoStartFlow()
            }
        }
        val dialog = builder.create()
        dialog.show()
    }

    private fun refreshInstalledAppsDatabase() {
        val refreshDb = getKoin().getOrNull<RefreshDatabase>() ?: return
        val appScope = getKoin().getOrNull<CoroutineScope>()
        (appScope ?: lifecycleScope).launch(Dispatchers.IO) {
            refreshDb.refresh(RefreshDatabase.ACTION_REFRESH_FORCE)
        }
    }

    private fun shouldPromptNotificationsInAutoStart(): Boolean {
        return shouldPromptNotifications(
            isAtLeastT = isAtleastT(),
            notificationGranted = hasNotificationPermission(),
            alreadyPromptedInOnboarding = notifPromptedInOnboarding,
            shouldRequestPref = persistentState.shouldRequestNotificationPermission
        )
    }

    private fun shouldPromptInstalledAppsInAutoStart(): Boolean {
        return shouldPromptInstalledApps(
            oemSupported = InstalledAppsPermission.isOemPermissionSupported(this),
            permissionGranted = InstalledAppsPermission.isPermissionGranted(this),
            alreadyPromptedInOnboarding = installedAppsPromptedInOnboarding
        )
    }

    private fun isVpnPermissionGranted(): Boolean {
        return try {
            VpnService.prepare(this) == null
        } catch (_: Exception) {
            false
        }
    }

    private fun hasNotificationPermission(): Boolean {
        return !isAtleastT() ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("InlinedApi")
    private fun hasLocalNetworkPermission(): Boolean {
        return !isAtleast37() ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_LOCAL_NETWORK
            ) == PackageManager.PERMISSION_GRANTED
    }

    private fun isReadyToAutoStartVpn(): Boolean {
        return isReadyToAutoStart(
            vpnGranted = isVpnPermissionGranted(),
            localNetworkGranted = hasLocalNetworkPermission(),
            otherVpnAlwaysOn = isOtherVpnHasAlwaysOn(this)
        )
    }

    private fun refreshPermissionCardsUi() {
        presentation.ready = isReadyToAutoStartVpn()
        presentation.permissions = buildList {
            add(WelcomePermission(R.string.hsf_vpn_dialog_header, R.string.fs_configure_network_desc,
                isVpnPermissionGranted()) { requestVpnConsent(false) })
            if (isAtleast37()) {
                add(WelcomePermission(R.string.hsf_local_network_permission_dialog_heading,
                    R.string.welcome_perm_local_net_desc, hasLocalNetworkPermission()) {
                    requestLocalNetworkPermission(false)
                })
            }
            if (isAtleastT()) {
                add(WelcomePermission(R.string.lbl_notification, R.string.notif_channel_desc_vpn_notification,
                    hasNotificationPermission()) { requestNotificationPermission(false) })
            }
            if (InstalledAppsPermission.isOemPermissionSupported(this@WelcomeActivity)) {
                add(WelcomePermission(R.string.category_name_installed, R.string.fs_configure_apps_desc,
                    InstalledAppsPermission.isPermissionGranted(this@WelcomeActivity), optional = true) {
                    requestInstalledAppsPermission(false)
                })
            }
        }
    }

    private fun isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    }

    @JvmOverloads
    internal fun launchHomeScreen(autoStartVpn: Boolean = false) {
        persistentState.firstTimeLaunch = false
        val homeIntent = buildHomeScreenIntent(
            packageName = this.packageName,
            sourceIntent = this.intent,
            targetClass = HomeScreenActivity::class.java,
            autoStartVpn = autoStartVpn
        )
        startActivity(homeIntent)
        finish()
    }

    internal enum class OnboardingActionStep {
        SHOW_ALWAYS_ON_CONFLICT,
        REQUEST_LOCAL_NETWORK,
        REQUEST_VPN_CONSENT,
        REQUEST_NOTIFICATIONS,
        REQUEST_INSTALLED_APPS,
        LAUNCH_AND_START_VPN
    }

    internal enum class SkipAction {
        JUMP_TO_FINAL_SLIDE,
        LAUNCH_HOME_SCREEN
    }

    internal data class NavigationControlState(
        val nextTextRes: Int,
        val skipVisibility: Int
    )

    companion object {
        const val SLIDE_COUNT = 5
        private const val KEY_PENDING_AUTO_START = "pending_auto_start_after_grant"
        private const val KEY_OPENED_SETTINGS_INSTALLED_APPS = "opened_settings_installed_apps"
        private const val KEY_NOTIF_PROMPTED = "notif_prompted_in_onboarding"
        private const val KEY_INSTALLED_APPS_PROMPTED = "installed_apps_prompted_in_onboarding"
        private const val KEY_LOCAL_NET_PROMPTED = "local_net_prompted_in_onboarding"

        internal fun resolveNextOnboardingStep(
            otherVpnAlwaysOn: Boolean,
            localNetworkGranted: Boolean,
            vpnGranted: Boolean,
            needsNotificationPrompt: Boolean,
            needsInstalledAppsPrompt: Boolean
        ): OnboardingActionStep {
            return when {
                otherVpnAlwaysOn -> OnboardingActionStep.SHOW_ALWAYS_ON_CONFLICT
                !localNetworkGranted -> OnboardingActionStep.REQUEST_LOCAL_NETWORK
                !vpnGranted -> OnboardingActionStep.REQUEST_VPN_CONSENT
                needsNotificationPrompt -> OnboardingActionStep.REQUEST_NOTIFICATIONS
                needsInstalledAppsPrompt -> OnboardingActionStep.REQUEST_INSTALLED_APPS
                else -> OnboardingActionStep.LAUNCH_AND_START_VPN
            }
        }

        internal fun resolveSkipAction(
            position: Int,
            slideCount: Int
        ): SkipAction {
            return if (position < slideCount - 1) {
                SkipAction.JUMP_TO_FINAL_SLIDE
            } else {
                SkipAction.LAUNCH_HOME_SCREEN
            }
        }

        internal fun resolveNavigationState(
            position: Int,
            slideCount: Int,
            readyToAutoStartVpn: Boolean
        ): NavigationControlState {
            return if (position >= slideCount - 1) {
                if (readyToAutoStartVpn) {
                    NavigationControlState(
                        nextTextRes = R.string.hsf_start_dialog_positive,
                        skipVisibility = View.INVISIBLE
                    )
                } else {
                    NavigationControlState(
                        nextTextRes = R.string.welcome_grant_and_start,
                        skipVisibility = View.VISIBLE
                    )
                }
            } else {
                NavigationControlState(
                    nextTextRes = R.string.next,
                    skipVisibility = View.VISIBLE
                )
            }
        }

        internal fun isReadyToAutoStart(
            vpnGranted: Boolean,
            localNetworkGranted: Boolean,
            otherVpnAlwaysOn: Boolean
        ): Boolean {
            return vpnGranted && localNetworkGranted && !otherVpnAlwaysOn
        }

        internal fun shouldPromptNotifications(
            isAtLeastT: Boolean,
            notificationGranted: Boolean,
            alreadyPromptedInOnboarding: Boolean,
            shouldRequestPref: Boolean
        ): Boolean {
            return isAtLeastT &&
                !notificationGranted &&
                !alreadyPromptedInOnboarding &&
                shouldRequestPref
        }

        internal fun shouldPromptInstalledApps(
            oemSupported: Boolean,
            permissionGranted: Boolean,
            alreadyPromptedInOnboarding: Boolean
        ): Boolean {
            return oemSupported && !permissionGranted && !alreadyPromptedInOnboarding
        }

        internal fun shouldShowOptionalSection(showInstalledApps: Boolean): Boolean {
            return showInstalledApps
        }

        internal fun shouldShowComingSoonForRpn(
            isFdroid: Boolean,
            isAlpha: Boolean
        ): Boolean {
            return isFdroid || isAlpha
        }

        internal fun buildHomeScreenIntent(
            packageName: String,
            sourceIntent: Intent?,
            targetClass: Class<*>,
            autoStartVpn: Boolean
        ): Intent {
            val homeIntent = Intent().apply {
                setClassName(packageName, targetClass.name)
                setPackage(packageName)
            }
            sourceIntent?.data?.let { uri ->
                homeIntent.setDataAndType(uri, sourceIntent.type)
                homeIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            sourceIntent?.extras?.let { homeIntent.putExtras(it) }
            if (autoStartVpn) {
                homeIntent.putExtra(HomeScreenActivity.EXTRA_AUTO_START_VPN, true)
            } else {
                homeIntent.removeExtra(HomeScreenActivity.EXTRA_AUTO_START_VPN)
            }
            return homeIntent
        }
    }
}
