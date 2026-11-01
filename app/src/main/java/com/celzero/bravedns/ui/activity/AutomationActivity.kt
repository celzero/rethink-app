/*
 * Copyright 2026 RethinkDNS and its authors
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

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.updatePadding
import com.celzero.bravedns.R
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.databinding.ActivityAutomationBinding
import com.celzero.bravedns.receiver.VpnControlReceiver
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.NewSettingsManager
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.UIUtils.fetchColor
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import com.celzero.bravedns.util.restoreFrost
import com.google.android.material.button.MaterialButton
import org.koin.android.ext.android.inject
import java.util.Locale

/**
 * Full-screen Automation settings for external apps (Tasker, MacroDroid, Termux, etc.):
 *  1. Trusted caller package allowlist
 *  2. VPN, WireGuard, and DNS automation controls
 *  3. Interactive intent reference with one-tap copyable actions
 */
class AutomationActivity : BaseActivity() {

    private lateinit var b: ActivityAutomationBinding
    private val persistentState by inject<PersistentState>()
    private val eventLogger by inject<EventLogger>()

    private fun Context.isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        theme.applyStyle(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme), true)
        super.onCreate(savedInstanceState)
        b = ActivityAutomationBinding.inflate(layoutInflater)
        setContentView(b.root)

        handleFrostEffectIfNeeded(persistentState.theme)
        applyEdgeToEdgeInsets()

        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars =
                Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }

        setupViews()
        setupListeners()
        updateStatusIndicators()
        NewSettingsManager.markSettingSeen(NewSettingsManager.DNS_AUTOMATION_SETTING)
    }

    override fun onResume() {
        super.onResume()
        restoreFrost(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme))
        syncTogglesFromState()
        updateStatusIndicators()
    }

    private fun applyEdgeToEdgeInsets() {
        val rootLeft = b.automationRoot.paddingLeft
        val rootRight = b.automationRoot.paddingRight
        val topBarTop = b.automationTopBar.paddingTop
        val scrollBottom = b.automationScroll.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(b.automationRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            b.automationRoot.updatePadding(
                left = rootLeft + bars.left,
                right = rootRight + bars.right
            )
            b.automationTopBar.updatePadding(top = topBarTop + bars.top)
            b.automationScroll.updatePadding(bottom = scrollBottom + maxOf(bars.bottom, ime.bottom))
            insets
        }
        ViewCompat.requestApplyInsets(b.automationRoot)
    }

    private fun setupViews() {
        b.automationDnsTitle.text = getString(
            R.string.two_argument_space,
            getString(R.string.tasker_dns_automation_title),
            getString(R.string.lbl_experimental)
        )
        b.automationPackagesEt.setText(persistentState.appTriggerPackages)
        syncTogglesFromState()

        bindActionRow(b.automationActionVpnStartTv, b.automationCopyVpnStartBtn, VpnControlReceiver.ACTION_START)
        bindActionRow(b.automationActionVpnStopTv, b.automationCopyVpnStopBtn, VpnControlReceiver.ACTION_STOP)
        bindActionRow(b.automationActionWgStartTv, b.automationCopyWgStartBtn, VpnControlReceiver.ACTION_WG_START)
        bindActionRow(b.automationActionWgStopTv, b.automationCopyWgStopBtn, VpnControlReceiver.ACTION_WG_STOP)
        bindActionRow(b.automationActionWgPauseTv, b.automationCopyWgPauseBtn, VpnControlReceiver.ACTION_WG_PAUSE)
        bindActionRow(b.automationActionWgResumeTv, b.automationCopyWgResumeBtn, VpnControlReceiver.ACTION_WG_RESUME)
        bindActionRow(b.automationActionDnsSetTv, b.automationCopyDnsSetBtn, VpnControlReceiver.ACTION_DNS_SET)
        bindActionRow(b.automationActionDnsSettingsTv, b.automationCopyDnsSettingsBtn, VpnControlReceiver.ACTION_DNS_SETTINGS)

        b.automationWgPauseTitleTv.text =
            getString(R.string.wg_automation_action_pause).replaceFirstChar {
                it.titlecase(Locale.getDefault())
            }

        showReferenceCategory(b.automationRefToggleGroup.checkedButtonId)
    }

    private fun syncTogglesFromState() {
        b.automationWgSwitch.setOnCheckedChangeListener(null)
        val wgChecked = persistentState.wgTaskerAutomationEnabled
        b.automationWgSwitch.isChecked = wgChecked
        applySwitchAccessibility(b.automationWgRow, wgChecked)
        b.automationWgSwitch.setOnCheckedChangeListener { _, isChecked ->
            persistentState.wgTaskerAutomationEnabled = isChecked
            applySwitchAccessibility(b.automationWgRow, isChecked)
            Logger.i(LOG_TAG_UI, "wg tasker automation set to $isChecked")
            eventLogger.log(
                EventType.UI_SETTING_CHANGED,
                Severity.LOW,
                "WireGuard automation toggled",
                EventSource.UI,
                userAction = true,
                details = "enabled: $isChecked"
            )
        }

        b.automationDnsSwitch.setOnCheckedChangeListener(null)
        val dnsChecked = persistentState.dnsTaskerAutomationEnabled
        b.automationDnsSwitch.isChecked = dnsChecked
        applySwitchAccessibility(b.automationDnsRow, dnsChecked)
        b.automationDnsSwitch.setOnCheckedChangeListener { _, isChecked ->
            persistentState.dnsTaskerAutomationEnabled = isChecked
            applySwitchAccessibility(b.automationDnsRow, isChecked)
            Logger.i(LOG_TAG_UI, "dns tasker automation set to $isChecked")
            eventLogger.log(
                EventType.UI_SETTING_CHANGED,
                Severity.LOW,
                "DNS automation toggled",
                EventSource.UI,
                userAction = true,
                details = "enabled: $isChecked"
            )
        }
    }

    private fun applySwitchAccessibility(row: View, isChecked: Boolean) {
        ViewCompat.setAccessibilityDelegate(
            row,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Switch::class.java.name
                    info.isCheckable = true
                    info.setChecked(
                        if (isChecked) {
                            AccessibilityNodeInfoCompat.CHECKED_STATE_TRUE
                        } else {
                            AccessibilityNodeInfoCompat.CHECKED_STATE_FALSE
                        }
                    )
                }
            }
        )
    }

    private fun setupListeners() {
        b.automationBackBtn.setOnClickListener { finish() }
        b.automationPackagesSaveBtn.setOnClickListener { savePackages() }
        b.automationPackagesEt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                savePackages()
                true
            } else {
                false
            }
        }

        b.automationWgRow.setOnClickListener { b.automationWgSwitch.performClick() }
        b.automationDnsRow.setOnClickListener { b.automationDnsSwitch.performClick() }

        b.automationRefToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                showReferenceCategory(checkedId)
            }
        }
    }

    private fun bindActionRow(actionView: TextView, copyBtn: MaterialButton, action: String) {
        actionView.text = action
        copyBtn.contentDescription =
            getString(R.string.two_argument_space, getString(R.string.dns_info_neutral), action)
        copyBtn.setOnClickListener {
            val copied = UIUtils.clipboardCopy(this, action, getString(R.string.copy_clipboard_label))
            val toastMsg = if (copied) {
                getString(R.string.two_argument_colon, getString(R.string.copied_clipboard), action)
            } else {
                getString(R.string.copy_failed_toast)
            }
            Utilities.showToastUiCentered(this, toastMsg, Toast.LENGTH_SHORT)
        }
    }

    private fun showReferenceCategory(checkedId: Int) {
        b.automationRefVpnContainer.visibility =
            if (checkedId == R.id.automation_tab_vpn) View.VISIBLE else View.GONE
        b.automationRefWgContainer.visibility =
            if (checkedId == R.id.automation_tab_wg) View.VISIBLE else View.GONE
        b.automationRefDnsContainer.visibility =
            if (checkedId == R.id.automation_tab_dns) View.VISIBLE else View.GONE
    }

    private fun savePackages() {
        // blank input intentionally clears the allowlist (blocks all senders)
        val pkgNames = normalizePackages(b.automationPackagesEt.text) ?: ""
        persistentState.appTriggerPackages = pkgNames
        b.automationPackagesEt.setText(pkgNames)
        b.automationPackagesEt.setSelection(pkgNames.length)
        Logger.i(LOG_TAG_UI, "app trigger packages set to $pkgNames")
        eventLogger.log(
            EventType.UI_SETTING_CHANGED,
            Severity.LOW,
            "Automation allowed apps updated",
            EventSource.UI,
            userAction = true,
            details = "packages: $pkgNames"
        )
        updateStatusIndicators()
        val packages = parsePackages(pkgNames)
        val status = if (packages.isEmpty()) {
            getString(R.string.lbl_blocked)
        } else {
            resources.getQuantityString(R.plurals.automation_status_apps_allowed, packages.size, packages.size)
        }
        val toastMsg = getString(R.string.two_argument_colon, getString(R.string.tasker_allowed_apps_title), status)
        Utilities.showToastUiCentered(this, toastMsg, Toast.LENGTH_SHORT)
    }

    private fun updateStatusIndicators() {
        val packages = parsePackages(persistentState.appTriggerPackages)
        if (packages.isEmpty()) {
            b.automationAppsStatusChip.text = getString(R.string.lbl_blocked)
            b.automationAppsStatusChip.setTextColor(fetchColor(this, R.attr.primaryLightColorText))
            b.automationVpnStatusChip.text = getString(R.string.lbl_inactive)
            b.automationVpnStatusChip.setTextColor(fetchColor(this, R.attr.primaryLightColorText))
        } else {
            b.automationAppsStatusChip.text = resources.getQuantityString(
                R.plurals.automation_status_apps_allowed,
                packages.size,
                packages.size
            )
            b.automationAppsStatusChip.setTextColor(fetchColor(this, R.attr.accentGood))
            b.automationVpnStatusChip.text = getString(R.string.lbl_active)
            b.automationVpnStatusChip.setTextColor(fetchColor(this, R.attr.accentGood))
        }
    }

    companion object {
        /**
         * Returns the trimmed package list to persist, or null when the input is
         * blank / whitespace only (which the caller persists as an empty allowlist).
         */
        fun normalizePackages(raw: CharSequence?): String? {
            val parsed = parsePackages(raw?.toString())
            return parsed.takeIf { it.isNotEmpty() }?.joinToString(",")
        }

        fun parsePackages(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }
    }
}
