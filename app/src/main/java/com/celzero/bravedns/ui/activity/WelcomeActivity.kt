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
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.celzero.bravedns.R
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.databinding.ActivityWelcomeBinding
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.ui.HomeScreenActivity
import com.celzero.bravedns.ui.custom.WelcomeIllustrationView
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
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.androidbroadcast.vbpd.viewBinding
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.android.ext.android.getKoin
import org.koin.android.ext.android.inject

class WelcomeActivity : BaseActivity(R.layout.activity_welcome) {

    private val b by viewBinding(ActivityWelcomeBinding::bind)
    private val layouts: IntArray = SLIDE_LAYOUTS
    private val persistentState by inject<PersistentState>()
    private lateinit var dots: Array<View>

    private var slide5View: View? = null
    private var pendingAutoStartAfterGrant: Boolean = false
    private var openedSettingsForInstalledAppsPerm: Boolean = false
    private var notifPromptedInOnboarding: Boolean = false
    private var installedAppsPromptedInOnboarding: Boolean = false
    private var localNetPromptedInOnboarding: Boolean = false

    private val vpnPrepareLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            refreshPermissionCardsUi()
            updateNavigationControls(b.viewPager.currentItem)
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
            updateNavigationControls(b.viewPager.currentItem)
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

        ViewCompat.setOnApplyWindowInsetsListener(b.welcomeRoot) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(left = bars.left, right = bars.right)
            b.topBar.updatePadding(top = bars.top + dpToPx(12))
            b.bottomBar.updatePadding(bottom = bars.bottom + dpToPx(20))
            insets
        }
        ViewCompat.requestApplyInsets(b.welcomeRoot)

        b.viewPager.adapter = WelcomePagerAdapter(layouts)
        b.viewPager.setPageTransformer { page, position ->
            val absPos = abs(position).coerceIn(0f, 1f)
            page.alpha = 1f - (absPos * 0.55f)
            val scale = 0.96f + ((1f - absPos) * 0.04f)
            page.scaleX = scale
            page.scaleY = scale
        }
        setupDots()
        updateNavigationControls(0)

        b.viewPager.registerOnPageChangeCallback(
            object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    super.onPageSelected(position)
                    updateDots(position)
                    updateNavigationControls(position)
                    if (position == layouts.lastIndex) {
                        refreshPermissionCardsUi()
                    }
                }
            }
        )

        b.btnSkip.setOnClickListener { handleSkipAction() }
        b.btnNext.setOnClickListener {
            val currentItem = b.viewPager.currentItem
            if (currentItem + 1 < layouts.size) {
                b.viewPager.currentItem = currentItem + 1
            } else {
                handleFinalSlidePrimaryAction()
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(enabled = true) {
                override fun handleOnBackPressed() {
                    val currentItem = b.viewPager.currentItem
                    if (currentItem > 0) {
                        b.viewPager.currentItem = currentItem - 1
                    } else {
                        launchHomeScreen(autoStartVpn = false)
                    }
                }
            }
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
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
        if (::dots.isInitialized) {
            updateDots(b.viewPager.currentItem)
            updateNavigationControls(b.viewPager.currentItem)
        }
        if (resumeAutoStartFromSettings) {
            continueAutoStartFlow()
        }
    }

    private fun handleSkipAction() {
        when (resolveSkipAction(b.viewPager.currentItem, layouts.size)) {
            SkipAction.JUMP_TO_FINAL_SLIDE -> {
                b.viewPager.setCurrentItem(layouts.lastIndex, false)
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
            updateNavigationControls(b.viewPager.currentItem)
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
            updateNavigationControls(b.viewPager.currentItem)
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
        val builder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.always_on_dialog_heading)
        builder.setMessage(R.string.always_on_dialog)
        builder.setPositiveButton(R.string.always_on_dialog_positive_btn) { _, _ ->
            UIUtils.openVpnProfile(this)
        }
        builder.setNegativeButton(R.string.lbl_cancel, null)
        val dialog = builder.create()
        dialog.show()
        UIUtils.capDialogWidth(dialog)
    }

    private fun showLocalNetworkSettingsDialog() {
        if (isFinishing || isDestroyed) return
        val appName =
            if (Utilities.isAlphaBuild()) getString(R.string.app_name_alpha)
            else getString(R.string.app_name)
        val builder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.hsf_local_network_permission_dialog_heading)
        builder.setMessage(getString(R.string.hsf_local_network_permission_dialog_message, appName))
        builder.setPositiveButton(R.string.lbl_proceed) { _, _ ->
            UIUtils.openAppInfo(this)
        }
        builder.setNegativeButton(R.string.lbl_dismiss, null)
        val dialog = builder.create()
        dialog.show()
        UIUtils.capDialogWidth(dialog)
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
        val builder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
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
        UIUtils.capDialogWidth(dialog)
    }

    private fun refreshInstalledAppsDatabase() {
        val refreshDb = getKoin().getOrNull<RefreshDatabase>() ?: return
        lifecycleScope.launch(Dispatchers.IO) {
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

    private fun bindSlide1(root: View) {
        root.findViewById<WelcomeIllustrationView>(R.id.illustration_s1)?.mode =
            WelcomeIllustrationView.Mode.HERO_SHIELD
        val isLight = Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
        val accent = resolveAttrColor(R.attr.accentGood)
        root.findViewById<MaterialCardView>(R.id.card_logo_medallion)?.strokeColor =
            ColorUtils.setAlphaComponent(accent, if (isLight) 68 else 90)
    }

    private fun bindSlide2(root: View) {
        root.findViewById<WelcomeIllustrationView>(R.id.illustration_s2)?.mode =
            WelcomeIllustrationView.Mode.DNS_FILTER
        root.findViewById<TextView>(R.id.tv_s2_pill_1)?.text =
            getString(
                R.string.two_argument_dot,
                getString(R.string.other_dns_list_tab1),
                getString(R.string.lbl_dot)
            )
    }

    private fun bindSlide3(root: View) {
        root.findViewById<WelcomeIllustrationView>(R.id.illustration_s3)?.mode =
            WelcomeIllustrationView.Mode.FIREWALL_APPS
    }

    private fun bindSlide4(root: View) {
        root.findViewById<WelcomeIllustrationView>(R.id.illustration_s4)?.mode =
            WelcomeIllustrationView.Mode.RPN_ROUTE

        val isLight = Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
        val accent = resolveAttrColor(R.attr.accentGood)
        root.findViewById<View>(R.id.chip_rpn_status)?.background =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(100).toFloat()
                setColor(ColorUtils.setAlphaComponent(accent, if (isLight) 26 else 36))
                setStroke(
                    dpToPx(1),
                    ColorUtils.setAlphaComponent(accent, if (isLight) 84 else 110)
                )
            }

        val rpnBadgeText = root.findViewById<TextView>(R.id.tv_rpn_badge_text) ?: return
        if (
            shouldShowComingSoonForRpn(
                isFdroid = Utilities.isFdroidFlavour(),
                isAlpha = Utilities.isAlphaBuild()
            )
        ) {
            rpnBadgeText.text = getString(R.string.coming_soon_toast).uppercase()
        } else {
            rpnBadgeText.text = getString(R.string.rpn_title)
        }
    }

    private fun bindSlide5(root: View) {
        slide5View = root
        root.findViewById<WelcomeIllustrationView>(R.id.illustration_s5)?.mode =
            WelcomeIllustrationView.Mode.SETUP_HALO
        val appName =
            if (Utilities.isAlphaBuild()) getString(R.string.app_name_alpha)
            else getString(R.string.app_name)
        root.findViewById<TextView>(R.id.tv_title)?.text =
            getString(R.string.hsf_start_dialog_header, appName)
        root.findViewById<TextView>(R.id.tv_location_ssid_note)?.text =
            getString(R.string.ssid_permission_explanation, getString(R.string.lbl_ssid))

        val vpnCard = root.findViewById<MaterialCardView>(R.id.card_perm_vpn)
        val vpnBtn = root.findViewById<MaterialButton>(R.id.btn_perm_vpn)
        val vpnClickListener = View.OnClickListener {
            if (!isVpnPermissionGranted()) {
                requestVpnConsent(autoStartAfterGrant = false)
            }
        }
        vpnCard?.setOnClickListener(vpnClickListener)
        vpnBtn?.setOnClickListener(vpnClickListener)

        val localNetCard = root.findViewById<MaterialCardView>(R.id.card_perm_local_net)
        val localNetBtn = root.findViewById<MaterialButton>(R.id.btn_perm_local_net)
        if (isAtleast37()) {
            localNetCard?.visibility = View.VISIBLE
            val localNetClickListener = View.OnClickListener {
                if (!hasLocalNetworkPermission()) {
                    requestLocalNetworkPermission(autoStartAfterGrant = false)
                }
            }
            localNetCard?.setOnClickListener(localNetClickListener)
            localNetBtn?.setOnClickListener(localNetClickListener)
        } else {
            localNetCard?.visibility = View.GONE
        }

        val notifCard = root.findViewById<MaterialCardView>(R.id.card_perm_notif)
        val notifBtn = root.findViewById<MaterialButton>(R.id.btn_perm_notif)
        val showNotif = isAtleastT()
        if (showNotif) {
            notifCard?.visibility = View.VISIBLE
            val notifClickListener = View.OnClickListener {
                if (!hasNotificationPermission()) {
                    requestNotificationPermission(autoStartAfterGrant = false)
                }
            }
            notifCard?.setOnClickListener(notifClickListener)
            notifBtn?.setOnClickListener(notifClickListener)
        } else {
            notifCard?.visibility = View.GONE
        }

        val appsCard = root.findViewById<MaterialCardView>(R.id.card_perm_installed_apps)
        val appsBtn = root.findViewById<MaterialButton>(R.id.btn_perm_apps)
        val showInstalledApps = InstalledAppsPermission.isOemPermissionSupported(this)
        if (showInstalledApps) {
            appsCard?.visibility = View.VISIBLE
            val appsClickListener = View.OnClickListener {
                if (!InstalledAppsPermission.isPermissionGranted(this)) {
                    requestInstalledAppsPermission(autoStartAfterGrant = false)
                }
            }
            appsCard?.setOnClickListener(appsClickListener)
            appsBtn?.setOnClickListener(appsClickListener)
        } else {
            appsCard?.visibility = View.GONE
        }

        root.findViewById<TextView>(R.id.tv_section_optional)?.apply {
            text = getString(R.string.lbl_optional).trim('(', ')', '（', '）')
            visibility = if (shouldShowOptionalSection(showInstalledApps)) View.VISIBLE else View.GONE
        }

        refreshPermissionCardsUi()
    }

    private fun refreshPermissionCardsUi() {
        val root = slide5View ?: return

        root.findViewById<WelcomeIllustrationView>(R.id.illustration_s5)?.isReadyState =
            isReadyToAutoStartVpn()

        applyPermissionRowState(
            card = root.findViewById(R.id.card_perm_vpn),
            iconWell = root.findViewById(R.id.icon_well_vpn),
            iconView = root.findViewById(R.id.iv_perm_vpn),
            button = root.findViewById(R.id.btn_perm_vpn),
            granted = isVpnPermissionGranted()
        )

        if (isAtleast37()) {
            applyPermissionRowState(
                card = root.findViewById(R.id.card_perm_local_net),
                iconWell = root.findViewById(R.id.icon_well_local_net),
                iconView = root.findViewById(R.id.iv_perm_local_net),
                button = root.findViewById(R.id.btn_perm_local_net),
                granted = hasLocalNetworkPermission()
            )
        }

        if (isAtleastT()) {
            applyPermissionRowState(
                card = root.findViewById(R.id.card_perm_notif),
                iconWell = root.findViewById(R.id.icon_well_notif),
                iconView = root.findViewById(R.id.iv_perm_notif),
                button = root.findViewById(R.id.btn_perm_notif),
                granted = hasNotificationPermission()
            )
        }

        if (InstalledAppsPermission.isOemPermissionSupported(this)) {
            applyPermissionRowState(
                card = root.findViewById(R.id.card_perm_installed_apps),
                iconWell = root.findViewById(R.id.icon_well_apps),
                iconView = root.findViewById(R.id.iv_perm_apps),
                button = root.findViewById(R.id.btn_perm_apps),
                granted = InstalledAppsPermission.isPermissionGranted(this)
            )
        }
    }

    private fun applyPermissionRowState(
        card: MaterialCardView?,
        iconWell: View?,
        iconView: ImageView?,
        button: MaterialButton?,
        granted: Boolean
    ) {
        val isLight = Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
        val positiveColor = resolveAttrColor(R.attr.chipTextPositive)
        val accentColor = resolveAttrColor(R.attr.accentGood)
        val dividerColor = resolveAttrColor(R.attr.divider)
        val tone = if (granted) positiveColor else accentColor

        iconWell?.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(12).toFloat()
            setColor(ColorUtils.setAlphaComponent(tone, if (isLight) 26 else 36))
        }
        iconView?.imageTintList = ColorStateList.valueOf(tone)

        card?.apply {
            isClickable = !granted
            strokeColor = if (granted) {
                ColorUtils.setAlphaComponent(positiveColor, if (isLight) 96 else 112)
            } else {
                dividerColor
            }
        }

        button?.apply {
            alpha = 1f
            if (granted) {
                isEnabled = false
                isClickable = false
                text = getString(R.string.lbl_allowed)
                setIconResource(R.drawable.ic_tick)
                iconTint = ColorStateList.valueOf(positiveColor)
                setTextColor(positiveColor)
                backgroundTintList = ColorStateList.valueOf(
                    ColorUtils.setAlphaComponent(positiveColor, if (isLight) 28 else 38)
                )
            } else {
                isEnabled = true
                isClickable = true
                text = getString(R.string.allow)
                icon = null
                setTextColor(accentColor)
                backgroundTintList = ColorStateList.valueOf(
                    ColorUtils.setAlphaComponent(accentColor, if (isLight) 30 else 42)
                )
            }
        }
    }

    private fun updateNavigationControls(position: Int) {
        val (nextTextRes, skipVisibility) = resolveNavigationState(
            position = position,
            slideCount = layouts.size,
            readyToAutoStartVpn = isReadyToAutoStartVpn()
        )
        b.btnNext.text = getString(nextTextRes)
        b.btnSkip.visibility = skipVisibility
    }

    private fun setupDots() {
        b.layoutDots.removeAllViews()
        dots = Array(layouts.size) { index ->
            View(this).also { segment ->
                val params = LinearLayout.LayoutParams(0, dpToPx(4), 1f).apply {
                    marginEnd = if (index < layouts.lastIndex) dpToPx(6) else 0
                }
                segment.layoutParams = params
                segment.background = progressSegmentDrawable(completedOrActive = index == 0)
                b.layoutDots.addView(segment)
            }
        }
    }

    private fun updateDots(selectedIndex: Int) {
        dots.forEachIndexed { index, segment ->
            segment.background = progressSegmentDrawable(completedOrActive = index <= selectedIndex)
        }
    }

    private fun progressSegmentDrawable(completedOrActive: Boolean): GradientDrawable {
        val isLight = Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
        val activeColor = resolveAttrColor(R.attr.accentGood)
        val inactiveBase = resolveAttrColor(R.attr.primaryTextColor)
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(2).toFloat()
            setColor(
                if (completedOrActive) {
                    activeColor
                } else {
                    ColorUtils.setAlphaComponent(inactiveBase, if (isLight) 32 else 42)
                }
            )
        }
    }

    private fun resolveAttrColor(attrRes: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attrRes, tv, true)) {
            if (tv.resourceId != 0) {
                ContextCompat.getColor(this, tv.resourceId)
            } else {
                tv.data
            }
        } else {
            0
        }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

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

    private inner class WelcomePagerAdapter(private val layouts: IntArray) :
        RecyclerView.Adapter<WelcomePagerAdapter.ViewHolder>() {

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(viewType, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            when (layouts[position]) {
                R.layout.welcome_slide1 -> bindSlide1(holder.itemView)
                R.layout.welcome_slide2 -> bindSlide2(holder.itemView)
                R.layout.welcome_slide3 -> bindSlide3(holder.itemView)
                R.layout.welcome_slide4 -> bindSlide4(holder.itemView)
                R.layout.welcome_slide5 -> bindSlide5(holder.itemView)
            }
        }

        override fun onViewRecycled(holder: ViewHolder) {
            super.onViewRecycled(holder)
            if (holder.itemView === slide5View) {
                slide5View = null
            }
        }

        override fun getItemCount(): Int = layouts.size

        override fun getItemViewType(position: Int): Int = layouts[position]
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
        private const val KEY_PENDING_AUTO_START = "pending_auto_start_after_grant"
        private const val KEY_OPENED_SETTINGS_INSTALLED_APPS = "opened_settings_installed_apps"
        private const val KEY_NOTIF_PROMPTED = "notif_prompted_in_onboarding"
        private const val KEY_INSTALLED_APPS_PROMPTED = "installed_apps_prompted_in_onboarding"
        private const val KEY_LOCAL_NET_PROMPTED = "local_net_prompted_in_onboarding"

        internal val SLIDE_LAYOUTS: IntArray = intArrayOf(
            R.layout.welcome_slide1,
            R.layout.welcome_slide2,
            R.layout.welcome_slide3,
            R.layout.welcome_slide4,
            R.layout.welcome_slide5
        )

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
