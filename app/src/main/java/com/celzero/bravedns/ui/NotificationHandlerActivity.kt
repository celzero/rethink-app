/*
 * Copyright 2021 RethinkDNS and its authors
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

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import android.os.Bundle
import android.provider.Settings
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.net.toUri
import androidx.core.view.WindowInsetsControllerCompat
import com.celzero.bravedns.R
import com.celzero.bravedns.iab.DeviceAuthErrorNotifier
import com.celzero.bravedns.iab.DeviceNotRegisteredNotifier
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.iab.PurchaseConflictNotifier
import com.celzero.bravedns.iab.ServerApiError
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.ui.activity.AppInfoActivity
import com.celzero.bravedns.ui.activity.AppInfoActivity.Companion.INTENT_UID
import com.celzero.bravedns.ui.activity.AppListActivity
import com.celzero.bravedns.ui.activity.AppLockActivity
import com.celzero.bravedns.ui.activity.FragmentHostActivity
import com.celzero.bravedns.ui.activity.MiscSettingsActivity.BioMetricType
import com.celzero.bravedns.ui.activity.PauseActivity
import com.celzero.bravedns.ui.activity.RpnRemoteServiceActivity
import com.celzero.bravedns.ui.activity.TunnelSettingsActivity
import com.celzero.bravedns.ui.activity.WgMainActivity
import com.celzero.bravedns.ui.fragment.RethinkPlusDashboardFragment
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Constants.Companion.NOTIF_INTENT_EXTRA_IAB_CONFLICT_NAME
import com.celzero.bravedns.util.Constants.Companion.NOTIF_INTENT_EXTRA_IAB_CONFLICT_VALUE
import com.celzero.bravedns.util.Constants.Companion.NOTIF_INTENT_EXTRA_IAB_DEVICE_AUTH_ERROR_NAME
import com.celzero.bravedns.util.Constants.Companion.NOTIF_INTENT_EXTRA_IAB_DEVICE_AUTH_ERROR_VALUE
import com.celzero.bravedns.util.Constants.Companion.NOTIF_INTENT_EXTRA_IAB_DEVICE_NOT_REGISTERED_NAME
import com.celzero.bravedns.util.Constants.Companion.NOTIF_INTENT_EXTRA_IAB_DEVICE_NOT_REGISTERED_VALUE
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.Themes.Companion.getCurrentTheme
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import com.celzero.bravedns.ui.compose.wireguard.WgAlertDialogBuilder
import org.koin.android.ext.android.inject

class NotificationHandlerActivity: BaseActivity() {

    private val persistentState by inject<PersistentState>()

    companion object {
        private const val SCHEME_PACKAGE = "package"

        // Biometric authentication timeout durations (in milliseconds)
        private const val BIOMETRIC_TIMEOUT_FIVE_MIN_MS = 5L * 60L * 1000L
        private const val BIOMETRIC_TIMEOUT_FIFTEEN_MIN_MS = 15L * 60L * 1000L

        // tv compose route (e.g. "rpn/dashboard"), read by TvHomeActivity
        const val EXTRA_RPN_ROUTE = "com.celzero.bravedns.extra.RPN_ROUTE"

        // class name, not a class literal: tv source set is absent in phone variants
        private const val TV_HOME_ACTIVITY_CLASS = "com.celzero.bravedns.tv.ui.TvHomeActivity"
        private const val TV_RPN_PLUS_ROUTE = "rpn/dashboard"
        private const val TV_REMOTE_SERVICE_ROUTE = "proxy/rpn-remote-service"
        private const val TV_HOME_ROUTE = "home"
        private const val TV_WG_LIST_ROUTE = "wg/list"
        private const val TV_APPS_ROUTE = "apps"
        private const val TV_PAUSE_ROUTE = "settings/pause"
    }

    enum class TrampolineType {
        ACCESSIBILITY_SERVICE_FAILURE_DIALOG,
        NEW_APP_INSTALL_DIALOG,
        HOME_SCREEN_ACTIVITY,
        PAUSE_ACTIVITY,
        WIREGUARD_ACTIVITY,
        PURCHASE_CONFLICT,
        RPN_DEVICE_NOT_REGISTERED,
        DEVICE_AUTH_ERROR,
        REMOTE_SERVICE,
        BOOTSTRAP_DNS_UNREACHABLE,
        NONE
    }

    private fun Context.isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                UI_MODE_NIGHT_YES
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // apply theme before super.onCreate to ensure proper dialog inflation
        theme.applyStyle(getCurrentTheme(isDarkThemeOn(), persistentState.theme), true)
        super.onCreate(savedInstanceState)
        handleFrostEffectIfNeeded(persistentState.theme)

        // This is a trampoline activity that shows dialogs but no actual UI
        setContentView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {}
        })
        window.decorView.alpha = 0f // Make it invisible

        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars = Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }
        handleNotificationIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleNotificationIntent(intent)
    }

    // In two-cases (accessibility failure/new app install action), the app directly launches
    // firewall activity from notification action. Need to handle the pause state for those cases
    @Suppress("DEPRECATION")
    private fun handleNotificationIntent(intent: Intent) {
        if (isAppLocked()) {
            trampoline(TrampolineType.NONE, intent)
            return
        }

        // Billing/registration errors and remote service alerts should still route when VPN is off.
        val vpnOptionalType =
            when {
                isPurchaseConflictIntent(intent) -> TrampolineType.PURCHASE_CONFLICT
                isDeviceNotRegisteredIntent(intent) -> TrampolineType.RPN_DEVICE_NOT_REGISTERED
                isDeviceAuthErrorIntent(intent) -> TrampolineType.DEVICE_AUTH_ERROR
                isRemoteServiceIntent(intent) -> TrampolineType.REMOTE_SERVICE
                isBootstrapDnsUnreachableIntent(intent) -> TrampolineType.BOOTSTRAP_DNS_UNREACHABLE
                else -> null
            }
        if (vpnOptionalType != null) {
            trampoline(vpnOptionalType, intent)
            return
        }

        // app not started launch home screen
        if (!VpnController.isOn()) {
            trampoline(TrampolineType.NONE, intent)
            return
        }

        if (VpnController.isAppPaused()) {
            trampoline(TrampolineType.PAUSE_ACTIVITY, intent)
            return
        }

        val t =
            if (isAccessibilityIntent(intent)) {
                TrampolineType.ACCESSIBILITY_SERVICE_FAILURE_DIALOG
            } else if (isNewAppInstalledIntent(intent)) {
                TrampolineType.NEW_APP_INSTALL_DIALOG
            } else if (isWireGuardIntent(intent)) {
                TrampolineType.WIREGUARD_ACTIVITY
            } else {
                TrampolineType.NONE
            }
        trampoline(t, intent)
    }

    private fun trampoline(trampolineType: TrampolineType, intent: Intent) {
        Logger.i(LOG_TAG_UI, "act on notification, notification type: $trampolineType")
        when (trampolineType) {
            TrampolineType.ACCESSIBILITY_SERVICE_FAILURE_DIALOG -> {
                handleAccessibilitySettings()
            }
            TrampolineType.NEW_APP_INSTALL_DIALOG -> {
                // navigate to all apps screen
                launchFirewallActivityAndFinish(intent)
            }
            TrampolineType.HOME_SCREEN_ACTIVITY -> {
                launchHomeScreenAndFinish()
            }
            TrampolineType.PAUSE_ACTIVITY -> {
                showAppPauseDialog(trampolineType, intent)
            }
            TrampolineType.WIREGUARD_ACTIVITY -> {
                launchWireGuardActivityAndFinish()
            }
            TrampolineType.PURCHASE_CONFLICT -> {
                launchPurchaseConflictAndFinish(intent)
            }
            TrampolineType.RPN_DEVICE_NOT_REGISTERED -> {
                launchDeviceNotRegisteredAndFinish(intent)
            }
            TrampolineType.DEVICE_AUTH_ERROR -> {
                launchDeviceAuthErrorAndFinish(intent)
            }
            TrampolineType.REMOTE_SERVICE -> {
                launchRemoteServiceAndFinish()
            }
            TrampolineType.BOOTSTRAP_DNS_UNREACHABLE -> {
                launchBootstrapDnsSettingsAndFinish()
            }
            TrampolineType.NONE -> {
                launchHomeScreenAndFinish()
            }
        }
    }

    // rebuilds Conflict409 from extras, re-posts it, then opens the RPN dashboard
    private fun launchPurchaseConflictAndFinish(intent: Intent) {
        try {
            val operationName = intent.getStringExtra(PurchaseConflictNotifier.EXTRA_OPERATION)
                ?: ServerApiError.Operation.CANCEL.name
            val operation = try {
                ServerApiError.Operation.valueOf(operationName)
            } catch (_: IllegalArgumentException) {
                ServerApiError.Operation.CANCEL
            }

            val error = ServerApiError.Conflict409(
                endpoint = intent.getStringExtra(PurchaseConflictNotifier.EXTRA_ENDPOINT)
                                    ?: operation.endpoint,
                operation = operation,
                serverMessage = intent.getStringExtra(PurchaseConflictNotifier.EXTRA_SERVER_MSG),
                accountId = intent.getStringExtra(PurchaseConflictNotifier.EXTRA_ACCOUNT_ID) ?: "",
                purchaseToken = intent.getStringExtra(PurchaseConflictNotifier.EXTRA_PURCHASE_TOKEN) ?: "",
                sku = intent.getStringExtra(PurchaseConflictNotifier.EXTRA_SKU) ?: ""
            )

            InAppBillingHandler.serverApiErrorLiveData.value = error

            PurchaseConflictNotifier.cancel(this)

            Logger.i(LOG_TAG_UI, "launchPurchaseConflictAndFinish: re-posted conflict409, op=$operation")

            launchRpnDashboardAndFinish()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_UI, "launchPurchaseConflictAndFinish: error: ${e.message}", e)
            launchHomeScreenAndFinish()
        }
    }

    // rebuilds DeviceNotRegistered from extras, re-posts it, then opens the dashboard
    private fun launchDeviceNotRegisteredAndFinish(intent: Intent) {
        try {
            val error = ServerApiError.DeviceNotRegistered(
                entitlementCid = intent.getStringExtra(DeviceNotRegisteredNotifier.EXTRA_ENTITLEMENT_CID) ?: "",
                storedCid = intent.getStringExtra(DeviceNotRegisteredNotifier.EXTRA_STORED_CID)       ?: "",
                deviceIdPrefix = intent.getStringExtra(DeviceNotRegisteredNotifier.EXTRA_DEVICE_ID_PREFIX) ?: ""
            )

            // observer in the dashboard picks this up and shows the error UI
            InAppBillingHandler.serverApiErrorLiveData.value = error

            DeviceNotRegisteredNotifier.cancel(this)

            Logger.i(LOG_TAG_UI, "launchDeviceNotRegisteredAndFinish: re-posted DeviceNotRegistered error")

            launchRpnDashboardAndFinish()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_UI, "launchDeviceNotRegisteredAndFinish: error: ${e.message}", e)
            launchHomeScreenAndFinish()
        }
    }

    // rebuilds Unauthorized401 from extras, re-posts it, then opens the dashboard
    private fun launchDeviceAuthErrorAndFinish(intent: Intent) {
        try {
            val operationName = intent.getStringExtra(DeviceAuthErrorNotifier.EXTRA_OPERATION)
                ?: ServerApiError.Operation.DEVICE.name
            val operation = try {
                ServerApiError.Operation.valueOf(operationName)
            } catch (_: IllegalArgumentException) {
                ServerApiError.Operation.DEVICE
            }

            val error = ServerApiError.Unauthorized401(
                operation      = operation,
                accountId      = intent.getStringExtra(DeviceAuthErrorNotifier.EXTRA_ACCOUNT_ID) ?: "",
                deviceIdPrefix = intent.getStringExtra(DeviceAuthErrorNotifier.EXTRA_DEVICE_ID_PREFIX) ?: ""
            )

            // observer in the dashboard picks this up and shows the error UI
            InAppBillingHandler.serverApiErrorLiveData.value = error

            DeviceAuthErrorNotifier.cancel(this)

            Logger.i(LOG_TAG_UI, "launchDeviceAuthErrorAndFinish: re-posted Unauthorized401, op=$operation")

            launchRpnDashboardAndFinish()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_UI, "launchDeviceAuthErrorAndFinish: error: ${e.message}", e)
            launchHomeScreenAndFinish()
        }
    }

        // opens the RPN dashboard (tv routes via EXTRA_RPN_ROUTE) and finishes
        private fun launchRpnDashboardAndFinish() {
            if (Utilities.isTvFlavour()) {
                launchTvHomeAndFinish(TV_RPN_PLUS_ROUTE)
                return
            }
            val intent =
                FragmentHostActivity.createIntent(
                    context = this,
                    fragmentClass = RethinkPlusDashboardFragment::class.java,
                    args = Bundle()
                )
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            startActivity(intent)
            finish()
        }

        private fun launchRemoteServiceAndFinish() {
            if (Utilities.isTvFlavour()) {
                launchTvHomeAndFinish(TV_REMOTE_SERVICE_ROUTE)
                return
            }
            val intent = Intent(this, RpnRemoteServiceActivity::class.java)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            startActivity(intent)
            finish()
        }

        private fun launchBootstrapDnsSettingsAndFinish() {
            if (Utilities.isTvFlavour()) {
                launchTvHomeAndFinish(TV_HOME_ROUTE)
                return
            }
            val intent = Intent(this, TunnelSettingsActivity::class.java).apply {
                putExtra(TunnelSettingsActivity.EXTRA_OPEN_BOOTSTRAP_DNS, true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            startActivity(intent)
            finish()
        }

        private fun launchTvHomeAndFinish(route: String?) {
            val intent = Intent()
            intent.setClassName(packageName, TV_HOME_ACTIVITY_CLASS)
            if (!route.isNullOrEmpty()) {
                intent.putExtra(EXTRA_RPN_ROUTE, route)
            }
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            startActivity(intent)
            finish()
        }

    private fun isAppLocked(): Boolean {
        val authType = persistentState.biometricAuthType
        if (authType == BioMetricType.OFF.action) return false

        val lastAuthTime = persistentState.biometricAuthTime
        if (BioMetricType.FIVE_MIN.action == authType) {
            if (System.currentTimeMillis() - lastAuthTime < BIOMETRIC_TIMEOUT_FIVE_MIN_MS) return false
        } else if (BioMetricType.FIFTEEN_MIN.action == authType) {
            if (System.currentTimeMillis() - lastAuthTime < BIOMETRIC_TIMEOUT_FIFTEEN_MIN_MS) return false
        }

        return true
    }

        // tv builds have no touch home, proxy or app-info screens
        private fun launchHomeScreenAndFinish() {
            if (Utilities.isTvFlavour()) {
                launchTvHomeAndFinish(TV_HOME_ROUTE)
                return
            }
            // handle the app lock state then launch home screen
            val intent = Intent(this, AppLockActivity::class.java)
            intent.setPackage(this.packageName)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            startActivity(intent)
            finish()
        }

        private fun launchWireGuardActivityAndFinish() {
            if (Utilities.isTvFlavour()) {
                launchTvHomeAndFinish(TV_WG_LIST_ROUTE)
                return
            }
            val intent = Intent(this, WgMainActivity::class.java)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            startActivity(intent)
            finish()
        }

        private fun launchFirewallActivityAndFinish(recvIntent: Intent) {
            if (Utilities.isTvFlavour()) {
                val tvUid = recvIntent.getIntExtra(Constants.NOTIF_INTENT_EXTRA_APP_UID, Int.MIN_VALUE)
                launchTvHomeAndFinish(if (tvUid > 0) "$TV_APPS_ROUTE/$tvUid" else TV_APPS_ROUTE)
                return
            }
        // TODO: handle the app lock state then launch firewall activity
        val uid = recvIntent.getIntExtra(Constants.NOTIF_INTENT_EXTRA_APP_UID, Int.MIN_VALUE)
        Logger.d(LOG_TAG_VPN, "notification intent - new app installed, uid: $uid")
        if (uid > 0) {
            val intent = Intent(this, AppInfoActivity::class.java)
            intent.putExtra(INTENT_UID, uid)
            startActivity(intent)
            finish()
        } else {
            val intent = Intent(this, AppListActivity::class.java)
            startActivity(intent)
            finish()
        }
    }

    private fun handleAccessibilitySettings() {
        if (Utilities.isTvFlavour()) {
            launchTvHomeAndFinish(TV_HOME_ROUTE)
            return
        }
        val builder = WgAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.lbl_action_required)
        builder.setMessage(R.string.alert_firewall_accessibility_regrant_explanation)
        builder.setPositiveButton(getString(R.string.univ_accessibility_crash_dialog_positive)) {
            _,
            _ ->
            openRethinkAppInfo(this)
        }
        builder.setNegativeButton(getString(R.string.lbl_cancel)) { _, _ -> finish() }
        builder.setCancelable(false)
        builder.create().show()
    }

    private fun openRethinkAppInfo(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        val packageName = context.packageName
        intent.data = "$SCHEME_PACKAGE:$packageName".toUri()
        startActivity(intent)
    }

    private fun showAppPauseDialog(trampolineType: TrampolineType, intent: Intent) {
        if (Utilities.isTvFlavour()) {
            launchTvHomeAndFinish(TV_PAUSE_ROUTE)
            return
        }
        val builder = WgAlertDialogBuilder(this, R.style.App_Dialog_NoDim)

        builder.setTitle(R.string.notif_dialog_pause_dialog_title)
        builder.setMessage(R.string.notif_dialog_pause_dialog_message)

        builder.setCancelable(false)
        builder.setPositiveButton(R.string.notif_dialog_pause_dialog_positive) { _, _ ->
            VpnController.resumeApp()

            trampoline(trampolineType, intent)
        }

        builder.setNegativeButton(R.string.notif_dialog_pause_dialog_negative) { _, _ -> finish() }

        builder.setNeutralButton(R.string.notif_dialog_pause_dialog_neutral) { _, _ ->
            startActivity(Intent().setClass(this, PauseActivity::class.java))
            finish()
        }

        builder.create().show()
    }

    /* checks if its accessibility failure intent sent from notification */
    private fun isAccessibilityIntent(intent: Intent): Boolean {
        if (intent.extras == null) return false

        val what = intent.extras?.getString(Constants.NOTIF_INTENT_EXTRA_ACCESSIBILITY_NAME)
        return Constants.NOTIF_INTENT_EXTRA_ACCESSIBILITY_VALUE == what
    }

    /* checks if its a new-app-installed intent sent from notification */
    private fun isNewAppInstalledIntent(intent: Intent): Boolean {
        if (intent.extras == null) return false

        val what = intent.extras?.getString(Constants.NOTIF_INTENT_EXTRA_NEW_APP_NAME)
        return Constants.NOTIF_INTENT_EXTRA_NEW_APP_VALUE == what
    }

    private fun isWireGuardIntent(intent: Intent): Boolean {
        if (intent.extras == null) return false
        val what = intent.extras?.getString(Constants.NOTIF_WG_PERMISSION_NAME)
        return Constants.NOTIF_WG_PERMISSION_VALUE == what
    }

    /* checks if it's a purchase-conflict (HTTP 409) intent sent from notification */
    private fun isPurchaseConflictIntent(intent: Intent): Boolean {
        if (intent.extras == null) return false
        val what = intent.extras?.getString(NOTIF_INTENT_EXTRA_IAB_CONFLICT_NAME)
        return NOTIF_INTENT_EXTRA_IAB_CONFLICT_VALUE == what
    }

    /* checks if it's a device-not-registered intent sent from notification */
    private fun isDeviceNotRegisteredIntent(intent: Intent): Boolean {
        if (intent.extras == null) return false
        val what = intent.extras?.getString(NOTIF_INTENT_EXTRA_IAB_DEVICE_NOT_REGISTERED_NAME)
        return NOTIF_INTENT_EXTRA_IAB_DEVICE_NOT_REGISTERED_VALUE == what
    }

    /* checks if it's a device-auth-error (HTTP 401) intent sent from notification */
    private fun isDeviceAuthErrorIntent(intent: Intent): Boolean {
        if (intent.extras == null) return false
        val what = intent.extras?.getString(NOTIF_INTENT_EXTRA_IAB_DEVICE_AUTH_ERROR_NAME)
        return NOTIF_INTENT_EXTRA_IAB_DEVICE_AUTH_ERROR_VALUE == what
    }

    private fun isRemoteServiceIntent(intent: Intent): Boolean {
        if (intent.extras == null) return false
        val what = intent.extras?.getString(Constants.NOTIF_INTENT_EXTRA_REMOTE_SERVICE_NAME)
        return Constants.NOTIF_INTENT_EXTRA_REMOTE_SERVICE_VALUE == what
    }

    private fun isBootstrapDnsUnreachableIntent(intent: Intent): Boolean {
        if (intent.extras == null) return false
        val what = intent.extras?.getString(Constants.NOTIF_INTENT_EXTRA_BOOTSTRAP_DNS_NAME)
        return Constants.NOTIF_INTENT_EXTRA_BOOTSTRAP_DNS_VALUE == what
    }
}
