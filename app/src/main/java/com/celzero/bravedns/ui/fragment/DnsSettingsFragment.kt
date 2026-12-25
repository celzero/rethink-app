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
package com.celzero.bravedns.ui.fragment

import android.content.Intent
import android.content.SharedPreferences
import com.celzero.bravedns.ui.activity.AutomationActivity
import android.os.Bundle
import android.view.View
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.celzero.bravedns.ui.compose.RethinkTheme
import com.celzero.bravedns.ui.compose.dnssettings.*
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkManager
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.scheduler.WorkScheduler
import com.celzero.bravedns.scheduler.WorkScheduler.Companion.BLOCKLIST_UPDATE_CHECK_JOB_TAG
import com.celzero.bravedns.service.BraveVPNService
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.ui.activity.ConfigureRethinkBasicActivity
import com.celzero.bravedns.ui.activity.DnsListActivity
import com.celzero.bravedns.ui.activity.PauseActivity
import com.celzero.bravedns.ui.activity.SmartDnsListActivity
import com.celzero.bravedns.ui.bottomsheet.BlockFreeDnsModeBottomSheet
import com.celzero.bravedns.ui.bottomsheet.DnsRecordTypesBottomSheet
import com.celzero.bravedns.ui.bottomsheet.LocalBlocklistsBottomSheet
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.SnackbarHelper
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.UIUtils.fetchColor
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastR
import com.celzero.bravedns.util.Utilities.isPlayStoreFlavour
import com.celzero.firestack.backend.Backend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import java.util.concurrent.TimeUnit

class DnsSettingsFragment : Fragment(),
    LocalBlocklistsBottomSheet.OnBottomSheetDialogFragmentDismiss {
    private var b = DnsSettingsState()

    private val persistentState by inject<PersistentState>()
    private val appConfig by inject<AppConfig>()
    private val eventLogger by inject<EventLogger>()


    companion object {
        fun newInstance() = DnsSettingsFragment()

        private const val REFRESH_TIMEOUT: Long = 4000

    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        b = DnsSettingsState()
        return ComposeView(inflater.context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { RethinkTheme { DnsSettingsScreen(b,
                onRestore = { b.restorePrompt = false; restoreDefaults() },
                onCopySystemDns = { dns -> copySystemDns(dns); b.systemDns = null }) } }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBooleanArray("dns_checked_controls", b.restoreOrder.map { it.isChecked }.toBooleanArray())
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        savedInstanceState?.getBooleanArray("dns_checked_controls")?.forEachIndexed { i, value ->
            b.restoreOrder.getOrNull(i)?.isChecked = value
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        withSyncingUi { initView() }
        initObservers()
        initClickListeners()
    }

    private var isSyncingUi = false
    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            PersistentState.SPLIT_DNS,
            PersistentState.DNS_ALG,
            PersistentState.PREVENT_DNS_LEAKS,
            PersistentState.PROXY_DNS,
            PersistentState.BLOCK_FREE_DNS_MODE,
            PersistentState.DNS_TASKER_AUTOMATION_ENABLED,
            PersistentState.APP_TRIGGER_PACKAGES -> {
                if (!isAdded || view == null) return@OnSharedPreferenceChangeListener
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                    if (!isAdded || view == null) return@launch
                    syncAutomationAffectedUi()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        persistentState.sharedPreferences.registerOnSharedPreferenceChangeListener(prefChangeListener)
    }

    override fun onStop() {
        persistentState.sharedPreferences.unregisterOnSharedPreferenceChangeListener(prefChangeListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        io { handleProxyDnsUi() }
        io { handlePreventDnsLeaksUi() }
        withSyncingUi {
            b.dcAlgSwitch.isChecked = persistentState.enableDnsAlg
            showSplitDnsUi()
        }
        // update selected dns values
        updateSelectedDns()
        // update local blocklist ui
        updateLocalBlocklistUi()
        // update allowed record types ui
        updateAllowedRecordTypesUi()
        // update block-free dns ui
        updateBlockFreeDnsUi()
        // update dns automation warning banner
        updateDnsAutomationWarningUi()
    }

    private fun syncAutomationAffectedUi() {
        withSyncingUi {
            b.dcAlgSwitch.isChecked = persistentState.enableDnsAlg
            b.dcPreventDnsLeaksSwitch.isChecked = persistentState.preventDnsLeaks
            b.dcProxyDnsSwitch.isChecked = !persistentState.proxyDns
            showSplitDnsUi()
        }
        updateConnectedStatus(persistentState.connectedDnsName)
        updateBlockFreeDnsUi()
        updateDnsAutomationWarningUi()
    }

    private fun withSyncingUi(block: () -> Unit) {
        isSyncingUi = true
        try {
            block()
        } finally {
            isSyncingUi = false
        }
    }

    private fun updateDnsAutomationWarningUi() {
        if (!persistentState.dnsTaskerAutomationEnabled) {
            b.dcDnsAutomationWarningCard.visible = false
            return
        }
        val hasAllowedApps = AutomationActivity.parsePackages(persistentState.appTriggerPackages).isNotEmpty()
        val stateLabel = getString(if (hasAllowedApps) R.string.lbl_active else R.string.lbl_inactive)
        b.dcDnsAutomationWarningTitle.text = getString(
            R.string.two_argument_dot,
            getString(R.string.tasker_dns_automation_title),
            stateLabel
        )
        b.dcDnsAutomationWarningDesc.text = getString(
            if (hasAllowedApps) R.string.dns_automation_warning_desc_active
            else R.string.dns_automation_warning_desc_no_apps
        )
        b.dcDnsAutomationWarningCard.visible = true
    }


    private fun initView() {
        // display fav icon in dns logs
        b.dcFaviconSwitch.isChecked = persistentState.fetchFavIcon
        // enable per-app domain rules (dns alg)
        b.dcAlgSwitch.isChecked = persistentState.enableDnsAlg
        // periodically check for blocklist update
        b.dcCheckUpdateSwitch.isChecked = persistentState.periodicallyCheckBlocklistUpdate
        // use custom download manager
        b.dcDownloaderSwitch.isChecked = persistentState.useCustomDownloadManager
        // enable dns caching in tunnel
        b.dcEnableCacheSwitch.isChecked = persistentState.enableDnsCache
        // use system dns for undelegated domains
        b.dcUndelegatedDomainsSwitch.isChecked = persistentState.useSystemDnsForUndelegatedDomains
        // use system dns on captive portals
        b.dcCaptivePortalSwitch.isChecked = persistentState.useSystemDnsOnCaptivePortal
        b.connectedStatusTitle.text = getConnectedDnsType()
        b.dcBlockUnknownSwitch.isChecked = persistentState.blockDnsForUnknownApp
        b.dcPreventDnsLeaksSwitch.isChecked = persistentState.preventDnsLeaks
        showSplitDnsUi()
        updateAllowedRecordTypesUi()
        updateBlockFreeDnsUi()
    }

    private fun isAppBackedProxyApp(proxyAppName: String?): Boolean {
        if (proxyAppName.isNullOrBlank()) return false
        if (proxyAppName.equals("None", ignoreCase = true) ||
            proxyAppName.equals("Nobody", ignoreCase = true)
        ) {
            return false
        }
        return proxyAppName != getString(R.string.cd_custom_dns_proxy_default_app)
    }

    private suspend fun handleProxyDnsUi() {
        val prxyDtls = if (appConfig.isDnsProxyActive()) {
            appConfig.getSelectedDnsProxyDetails()
        } else {
            null
        }
        uiCtx {
            withSyncingUi { b.dcProxyDnsSwitch.isChecked = !persistentState.proxyDns }

            if (prxyDtls == null || !isAppBackedProxyApp(prxyDtls.proxyAppName)) {
                b.dcProxyDnsSwitch.isEnabled = true
                b.dcProxyDnsSwitch.isClickable = true

                b.dcProxyDnsRl.isClickable = true
                b.dcProxyDnsRl.isEnabled = true

                b.dcProxyDnsRl.alpha = 1f
            } else {
                // disable proxy dns
                b.dcProxyDnsSwitch.isEnabled = false
                b.dcProxyDnsSwitch.isClickable = false

                b.dcProxyDnsRl.isEnabled = false
                b.dcProxyDnsRl.isClickable = false

                b.dcProxyDnsRl.alpha = 0.5f
            }
        }
    }

    private suspend fun handlePreventDnsLeaksUi() {
        val prxyDtls = if (appConfig.isDnsProxyActive()) {
            appConfig.getSelectedDnsProxyDetails()
        } else {
            null
        }
        uiCtx {
            withSyncingUi { b.dcPreventDnsLeaksSwitch.isChecked = persistentState.preventDnsLeaks }

            if (prxyDtls == null || !isAppBackedProxyApp(prxyDtls.proxyAppName) || persistentState.excludeAppsInProxy) {
                b.dcPreventDnsLeaksSwitch.isEnabled = true
                b.dcPreventDnsLeaksSwitch.isClickable = true

                b.dcPreventDnsLeaksRl.isClickable = true
                b.dcPreventDnsLeaksRl.isEnabled = true

                b.dcPreventDnsLeaksRl.alpha = 1f
            } else {
                // disable prevent dns leaks
                b.dcPreventDnsLeaksSwitch.isEnabled = false
                b.dcPreventDnsLeaksSwitch.isClickable = false

                b.dcPreventDnsLeaksRl.isEnabled = false
                b.dcPreventDnsLeaksRl.isClickable = false

                b.dcPreventDnsLeaksRl.alpha = 0.5f
            }
        }
    }

    private fun updateLocalBlocklistUi() {
        if (isPlayStoreFlavour()) {
            b.dcLocalBlocklistRl.visible = false
            b.dividerLocalBlocklist.visible = false
            return
        }

        if (persistentState.blocklistEnabled) {
            b.dcLocalBlocklistCount.text = getString(R.string.dc_local_block_enabled)
            b.dcLocalBlocklistDesc.text =
                getString(
                    R.string.settings_local_blocklist_in_use,
                    persistentState.numberOfLocalBlocklists.toString()
                )
            b.dcLocalBlocklistCount.color = fetchColor(requireContext(), R.attr.secondaryTextColor)
            return
        }

        b.dcLocalBlocklistCount.color = fetchColor(requireContext(), R.attr.accentBad)
        b.dcLocalBlocklistCount.text = getString(R.string.lbl_disabled)
    }

    private fun updateAllowedRecordTypesUi() {
        val selectedTxt = if (persistentState.dnsRecordTypesAutoMode) {
            // Auto mode is enabled - show "Auto (All types)"
            getString(R.string.dns_record_types_auto_mode_status)
        } else {
            // Manual mode - show count
            val selectedCount = persistentState.getAllowedDnsRecordTypes().size
            getString(R.string.two_argument_space, selectedCount.toString(), getString(R.string.rt_filter_parent_selected).lowercase())
        }
        val txt = getString(R.string.two_argument_space, getString(R.string.cd_allowed_dns_record_types_desc), selectedTxt)
        b.dcAllowedRecordTypesDesc.text = txt
    }

    private fun initObservers() {
        VpnController.connectionStatus.observe(viewLifecycleOwner) {
            if (it == BraveVPNService.State.PAUSED) {
                val intent = Intent(requireContext(), PauseActivity::class.java)
                startActivity(intent)
            }
        }

        appConfig.getConnectedDnsObservable().observe(viewLifecycleOwner) {
            updateConnectedStatus(it)
            updateSelectedDns()
        }
    }

    private fun updateLatency(dnsType: String = b.connectedStatusTitleUrl.text.toString()) {
        io {
            var prefId = if (appConfig.isSmartDnsEnabled()) {
                Backend.Plus
            } else if (appConfig.isSystemDns()) {
                Backend.System
            } else {
                Backend.Preferred
            }
            if (persistentState.enableDnsCache) {
                prefId = Backend.CT + prefId
            }
            val p50 = VpnController.p50(prefId)
            if (p50 <= 0L) return@io

            uiCtx {
                val latency = getString(R.string.dns_query_latency, p50.toString())
                val text = getString(R.string.single_argument_parenthesis, latency)
                b.connectedStatusTitleUrl.text = getString(R.string.two_argument_space, text, dnsType)
            }
        }
    }

    private fun showSplitDnsUi() {
        if (isAtleastR()) {
            // show split dns by default only if the device is running on Android 11 or above
            enableSplitDnsUi()
            b.dcSplitDnsSwitch.isChecked = persistentState.splitDns
        } else {
            if (persistentState.enableDnsAlg) {
                enableSplitDnsUi()
                b.dcSplitDnsSwitch.isChecked = persistentState.splitDns
            } else {
                // below R without ALG: show split DNS as enabled so user can toggle it on,
                // which will auto-enable ALG as a dependency
                b.dcSplitDnsRl.visible = true
                b.dividerSplitDns.visible = true
                enableSplitDnsUi()
                b.dcSplitDnsSwitch.isChecked = persistentState.splitDns
            }
        }
    }

    private fun enableSplitDnsUi() {
        b.dcSplitDnsTxt.alpha = 1f
        b.dcSplitDnsDesc.alpha = 1f
        b.dcSplitDnsRl.isEnabled = true
        b.dcSplitDnsRl.isClickable = true
        b.dcSplitDnsSwitch.isChecked = true
        b.dcSplitDnsSwitch.isEnabled = true
        b.dcSplitDnsSwitch.isClickable = true
    }

    private fun disableSplitDnsUi() {
        b.dcSplitDnsTxt.alpha = 0.5f
        b.dcSplitDnsDesc.alpha = 0.5f
        b.dcSplitDnsIcon.alpha = 0.25f
        b.dcSplitDnsRl.isEnabled = false
        b.dcSplitDnsRl.isClickable = false
        b.dcSplitDnsSwitch.isChecked = false
        b.dcSplitDnsSwitch.isEnabled = false
        b.dcSplitDnsSwitch.isClickable = false
    }

    private fun updateSpiltDns() {
        if (isAtleastR()) {
            // no-op, no need to depend of alg when device is running on Android 11 or above
            // as split dns option is shown to user regardless of dns alg
            b.dcSplitDnsRl.visible = true
            b.dividerSplitDns.visible = true
            b.dcSplitDnsSwitch.isChecked = persistentState.splitDns
            updateConnectedStatus(persistentState.connectedDnsName)
            showSplitDnsUi()
            return
        }

        if (persistentState.enableDnsAlg) {
            persistentState.splitDns = persistentState.splitDns // no-op, added for readability
        } else {
            persistentState.splitDns = false
        }
        showSplitDnsUi()
        updateConnectedStatus(persistentState.connectedDnsName)
    }

    private fun updateConnectedStatus(connectedDns: String) {
        var dnsType = resources.getString(R.string.configure_dns_connected_dns_proxy_status)
        var dns = connectedDns
        if (persistentState.splitDns && WireguardManager.isAdvancedWgActive()) {
            dns += ", " + resources.getString(R.string.lbl_wireguard)
        }

        when (appConfig.getDnsType()) {
            AppConfig.DnsType.DOH -> {
                dnsType = resources.getString(R.string.configure_dns_connected_doh_status)
                b.connectedStatusTitleUrl.text =
                    resources.getString(R.string.configure_dns_connected_doh_status)
                b.connectedStatusTitle.text = dns
            }
            AppConfig.DnsType.DOT -> {
                dnsType = resources.getString(R.string.lbl_dot)
                b.connectedStatusTitleUrl.text = resources.getString(R.string.lbl_dot)
                b.connectedStatusTitle.text = dns
            }
            AppConfig.DnsType.DNSCRYPT -> {
                dnsType = resources.getString(R.string.configure_dns_connected_dns_crypt_status)
                b.connectedStatusTitleUrl.text =
                    resources.getString(R.string.configure_dns_connected_dns_crypt_status)
                b.connectedStatusTitle.text = dns
            }
            AppConfig.DnsType.DNS_PROXY -> {
                dnsType = resources.getString(R.string.configure_dns_connected_dns_proxy_status)
                b.connectedStatusTitleUrl.text =
                    resources.getString(R.string.configure_dns_connected_dns_proxy_status)
                b.connectedStatusTitle.text = dns
            }
            AppConfig.DnsType.RETHINK_REMOTE -> {
                dnsType = resources.getString(R.string.dc_rethink_dns)
                b.connectedStatusTitleUrl.text =
                    resources.getString(R.string.configure_dns_connected_doh_status)
                b.connectedStatusTitle.text = dns
            }
            AppConfig.DnsType.SYSTEM_DNS -> {
                dnsType = resources.getString(R.string.dc_dns_proxy)
                b.connectedStatusTitleUrl.text =
                    resources.getString(R.string.configure_dns_connected_dns_proxy_status)
                b.connectedStatusTitle.text = dns
            }
            AppConfig.DnsType.ODOH -> {
                dnsType = resources.getString(R.string.lbl_odoh)
                b.connectedStatusTitleUrl.text = resources.getString(R.string.lbl_odoh)
                b.connectedStatusTitle.text = dns
            }
            AppConfig.DnsType.SMART_DNS -> {
                dnsType = resources.getString(R.string.smart_dns)
                b.connectedStatusTitleUrl.text = resources.getString(R.string.smart_dns)
                b.connectedStatusTitle.text = dns
            }
        }
        updateLatency(dnsType)
    }

    private fun isSystemDns(): Boolean {
        return appConfig.isSystemDns()
    }

    private fun isSmartDns(): Boolean {
        return appConfig.isSmartDnsEnabled()
    }

    private fun isRethinkDns(): Boolean {
        return appConfig.isRethinkDnsConnected()
    }

    private fun updateSelectedDns() {
        if (isSmartDns()) {
            b.smartDnsRb.isChecked = true
            b.rethinkPlusDnsRb.isChecked = false
            b.customDnsRb.isChecked = false
            b.networkDnsRb.isChecked = false
            b.smartDnsRb.isChecked = true
        } else if (isSystemDns()) {
            b.networkDnsRb.isChecked = true
            b.rethinkPlusDnsRb.isChecked = false
            b.customDnsRb.isChecked = false
            b.smartDnsRb.isChecked = false
            b.networkDnsRb.isChecked = true
        } else if (isRethinkDns()) {
            b.rethinkPlusDnsRb.isChecked = true
            b.customDnsRb.isChecked = false
            b.networkDnsRb.isChecked = false
            b.smartDnsRb.isChecked = false
            b.rethinkPlusDnsRb.isChecked = true
        } else {
            // connected to custom dns, update the dns details
            b.customDnsRb.isChecked = true
            b.rethinkPlusDnsRb.isChecked = false
            b.networkDnsRb.isChecked = false
            b.smartDnsRb.isChecked = false
            b.customDnsRb.isChecked = true
        }
    }

    private fun getConnectedDnsType(): String {
        return when (appConfig.getDnsType()) {
            AppConfig.DnsType.RETHINK_REMOTE -> {
                getString(R.string.dc_rethink_dns)
            }
            AppConfig.DnsType.DOH -> {
                resources.getString(R.string.dc_doh)
            }
            AppConfig.DnsType.DNSCRYPT -> {
                resources.getString(R.string.dc_dns_crypt)
            }
            AppConfig.DnsType.DNS_PROXY -> {
                resources.getString(R.string.dc_dns_proxy)
            }
            AppConfig.DnsType.SYSTEM_DNS -> {
                resources.getString(R.string.dc_dns_proxy)
            }
            AppConfig.DnsType.SMART_DNS -> {
                // for now, the plus has multiple doh endpoints, so use the doh label
                resources.getString(R.string.dc_doh)
            }
            AppConfig.DnsType.DOT -> {
                resources.getString(R.string.lbl_dot)
            }
            AppConfig.DnsType.ODOH -> {
                resources.getString(R.string.lbl_odoh)
            }
        }
    }

    private fun initClickListeners() {

        b.dcDnsAutomationWarningCard.onClick = {
            startActivity(Intent(requireContext(), AutomationActivity::class.java))
        }
        b.dcRestoreDefaults.onClick = { showRestoreDefaultsDialog() }

        b.dcLocalBlocklistRl.onClick = { openLocalBlocklist() }

        b.dcLocalBlocklistImg.onClick = { openLocalBlocklist() }

        b.dcCheckUpdateRl.onClick = {
            b.dcCheckUpdateSwitch.isChecked = !b.dcCheckUpdateSwitch.isChecked
        }

        b.dcCheckUpdateSwitch.onCheckedChange = change@{ _: DnsControl, enabled: Boolean ->
            if (isSyncingUi) return@change
            persistentState.periodicallyCheckBlocklistUpdate = enabled
            if (enabled) {
                get<WorkScheduler>().scheduleBlocklistUpdateCheckJob()
            } else {
                Logger.i(
                    Logger.LOG_TAG_SCHEDULER,
                    "Cancel all the work related to blocklist update check"
                )
                WorkManager.getInstance(requireContext().applicationContext)
                    .cancelAllWorkByTag(BLOCKLIST_UPDATE_CHECK_JOB_TAG)
            }
            logEvent(
                "blocklist update? $enabled",
                "User changed periodic blocklist update check to $enabled"
            )
        }

        b.dcAlgSwitch.onCheckedChange = change@{ _: DnsControl, enabled: Boolean ->
            if (isSyncingUi) return@change
            enableAfterDelay(TimeUnit.SECONDS.toMillis(1), b.dcAlgSwitch)
            persistentState.enableDnsAlg = enabled
            if (enabled) {
                // Enable experimental-dependent settings when experimental features are enabled
                if (persistentState.enableStabilityDependentSettings()) {
                    SnackbarHelper.showStabilityProgram(requireView(), persistentState)
                }
            }
            updateSpiltDns()
            logEvent(
                "dns alg setting? $enabled",
                "User changed dns alg setting to $enabled"
            )
        }

        b.dcAlgRl.onClick = { b.dcAlgSwitch.isChecked = !b.dcAlgSwitch.isChecked }

        b.dcFaviconRl.onClick = {
            b.dcFaviconSwitch.isChecked = !b.dcFaviconSwitch.isChecked
        }

        b.dcFaviconSwitch.onCheckedChange = change@{ _: DnsControl, enabled: Boolean ->
            if (isSyncingUi) return@change
            enableAfterDelay(TimeUnit.SECONDS.toMillis(1), b.dcFaviconSwitch)
            persistentState.fetchFavIcon = enabled
            logEvent("fav icon? $enabled", "User changed fav icon setting to $enabled")
        }

        b.dcPreventDnsLeaksRl.onClick = {
            b.dcPreventDnsLeaksSwitch.isChecked = !b.dcPreventDnsLeaksSwitch.isChecked
        }

        b.dcPreventDnsLeaksSwitch.onCheckedChange = change@{ _: DnsControl, enabled: Boolean
            ->
            if (isSyncingUi) return@change
            enableAfterDelay(TimeUnit.SECONDS.toMillis(1), b.dcPreventDnsLeaksSwitch)
            persistentState.preventDnsLeaks = enabled
            logEvent(
                "prevent dns leaks? $enabled",
                "User changed prevent dns leaks setting to $enabled"
            )
        }

        b.rethinkPlusDnsRb.onCheckedChange = null
        b.rethinkPlusDnsRb.onClick = {
            // rethink dns plus
            invokeRethinkActivity(ConfigureRethinkBasicActivity.FragmentLoader.DB_LIST)
        }

        b.customDnsRb.onCheckedChange = null
        b.customDnsRb.onClick = {
            // custom dns
            showCustomDns()
        }

        b.networkDnsRb.onCheckedChange = null
        b.networkDnsRb.onClick = click@{
            if (isSystemDns()) {
                io {
                    val sysDns = VpnController.getSystemDns()
                    uiCtx { showSystemDnsDialog(sysDns) }
                }
                return@click
            }
            // network dns proxy
            setNetworkDns()
        }

        b.smartDnsRb.onCheckedChange = null
        b.smartDnsRb.onClick = {
            showSmartDnsList()
        }

        b.dcDownloaderRl.onClick = {
            b.dcDownloaderSwitch.isChecked = !b.dcDownloaderSwitch.isChecked
        }

        b.dcDownloaderSwitch.onCheckedChange = change@{ _: DnsControl, b: Boolean ->
            if (isSyncingUi) return@change
            persistentState.useCustomDownloadManager = b
            logEvent(
                "custom download manager? $b",
                "User changed custom dns download manager setting to $b"
            )
        }

        b.dcEnableCacheRl.onClick = {
            b.dcEnableCacheSwitch.isChecked = !b.dcEnableCacheSwitch.isChecked
        }

        b.dcEnableCacheSwitch.onCheckedChange = change@{ _, b ->
            if (isSyncingUi) return@change
            persistentState.enableDnsCache = b
            logEvent(
                "dns cache? $b",
                "User changed dns cache in tunnel setting to $b"
            )
        }

        b.dcProxyDnsSwitch.onCheckedChange = { _, checked -> if (!isSyncingUi) persistentState.proxyDns = !checked }

        b.dcProxyDnsRl.onClick = {
            b.dcProxyDnsSwitch.isChecked = !b.dcProxyDnsSwitch.isChecked
            logEvent(
                "proxy dns? ${!b.dcProxyDnsSwitch.isChecked}",
                "User changed proxy dns in tunnel setting to ${!b.dcProxyDnsSwitch.isChecked}"
            )
        }

        b.dcRefresh.onClick = {
            b.dcRefresh.isEnabled = false
            b.refreshing = true
            io { VpnController.refreshResolvers() }
            Utilities.delay(REFRESH_TIMEOUT, viewLifecycleOwner.lifecycleScope) {
                if (isAdded) {
                    b.dcRefresh.isEnabled = true
                    b.refreshing = false
                    Utilities.showToastUiCentered(
                        requireContext(),
                        getString(R.string.dc_refresh_toast),
                        Toast.LENGTH_SHORT
                    )
                }
            }
            logEvent(
                "dns refresh triggered",
                "User triggered dns refresh from dns settings screen"
            )
        }

        b.dcSplitDnsSwitch.onCheckedChange = change@{ _, isChecked ->
            if (isSyncingUi) return@change
            persistentState.splitDns = isChecked
            if (isChecked) {
                // below Android R, split DNS requires ALG; auto-enable it
                if (!isAtleastR() && !persistentState.enableDnsAlg) {
                    persistentState.enableDnsAlg = true
                    b.dcAlgSwitch.isChecked = true
                }
                // Enable experimental-dependent settings when experimental features are enabled
                if (persistentState.enableStabilityDependentSettings()) {
                    SnackbarHelper.showStabilityProgram(requireView(), persistentState)
                }
            }
            updateConnectedStatus(persistentState.connectedDnsName)
            updateBlockFreeDnsUi()
            logEvent(
                "split dns? $isChecked",
                "User changed split dns setting to $isChecked"
            )
        }

        b.dcSplitDnsRl.onClick = {
            b.dcSplitDnsSwitch.isChecked = !b.dcSplitDnsSwitch.isChecked
        }

        b.networkDnsInfo.onClick = {
            io {
                val sysDns = VpnController.getSystemDns()
                uiCtx { showSystemDnsDialog(sysDns) }
            }
        }

        b.dcUndelegatedDomainsRl.onClick = {
            b.dcUndelegatedDomainsSwitch.isChecked = !b.dcUndelegatedDomainsSwitch.isChecked
        }

        b.dcUndelegatedDomainsSwitch.onCheckedChange = change@{ _, isChecked ->
            if (isSyncingUi) return@change
            persistentState.useSystemDnsForUndelegatedDomains = isChecked
            logEvent(
                "undelegated domains? $isChecked",
                "User changed use system dns for undelegated domains setting to $isChecked"
            )
        }

        b.dcCaptivePortalRl.onClick = {
            b.dcCaptivePortalSwitch.isChecked = !b.dcCaptivePortalSwitch.isChecked
        }

        b.dcCaptivePortalSwitch.onCheckedChange = change@{ _, isChecked ->
            if (isSyncingUi) return@change
            persistentState.useSystemDnsOnCaptivePortal = isChecked
            logEvent(
                "captive portal? $isChecked",
                "User changed use system dns on captive portals setting to $isChecked"
            )
        }

        b.dcAllowedRecordTypesRl.onClick = {
            showDnsRecordTypesBottomSheet()
        }

        b.dcBlockFreeDnsRl.onClick = {
            showBlockFreeDnsModeBottomSheet()
        }

        b.dcBlockUnknownSwitch.onCheckedChange = change@{ _, isChecked ->
            if (isSyncingUi) return@change
            persistentState.blockDnsForUnknownApp = isChecked
            logEvent(
                "block unknown apps? $isChecked",
                "User changed block unknown apps setting to $isChecked"
            )
        }

        b.dcBlockHeadingRl.onClick = { b.dcBlockUnknownSwitch.isChecked = !b.dcBlockUnknownSwitch.isChecked }
    }

    private fun showRestoreDefaultsDialog() { b.restorePrompt = true }

    private fun restoreDefaults() {
        io {
            // cancel the periodic blocklist update check work if it was scheduled
            if (persistentState.periodicallyCheckBlocklistUpdate) {
                Logger.i(Logger.LOG_TAG_SCHEDULER, "Cancel all the work related to blocklist update check")
                WorkManager.getInstance(requireContext().applicationContext)
                    .cancelAllWorkByTag(BLOCKLIST_UPDATE_CHECK_JOB_TAG)
            }
            // restore all dns settings values to their defaults (flavor / android-version aware)
            persistentState.restoreDnsSettingsDefaults()
            // restore dns selection back to the default (RethinkDNS)
            appConfig.enableRethinkDnsPlus()
            logEvent(
                "restore defaults",
                "User restored dns settings to default values"
            )
            uiCtx {
                refreshUiAfterRestore()
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.restore_defaults_success_toast),
                    Toast.LENGTH_SHORT
                )
            }
        }
    }

    private fun refreshUiAfterRestore() {
        if (!isAdded) return
        // re-read all values from persistentState into the ui
        withSyncingUi { initView() }
        updateSelectedDns()
        io { handleProxyDnsUi() }
    }

    private fun showBlockFreeDnsModeBottomSheet() {
        val bottomSheet = BlockFreeDnsModeBottomSheet()
        parentFragmentManager.setFragmentResultListener(
            BlockFreeDnsModeBottomSheet.FRAGMENT_RESULT_KEY,
            viewLifecycleOwner
        ) { _, _ ->
            updateBlockFreeDnsUi()
        }
        bottomSheet.show(parentFragmentManager, bottomSheet.tag)
    }

    private fun showDnsRecordTypesBottomSheet() {
        val bottomSheet = DnsRecordTypesBottomSheet()
        // Update UI when bottom sheet is dismissed
        parentFragmentManager.setFragmentResultListener("dns_record_types_updated", viewLifecycleOwner) { _, _ ->
            updateAllowedRecordTypesUi()
        }
        bottomSheet.show(parentFragmentManager, bottomSheet.tag)
    }

    private fun showSmartDnsList() {
        val intent = Intent(requireContext(), SmartDnsListActivity::class.java)
        startActivity(intent)
    }

    private fun showSystemDnsDialog(dns: String) { b.systemDns = dns }

    private fun copySystemDns(dns: String) {
        val copied = UIUtils.clipboardCopy(requireContext(), dns, requireContext().getString(R.string.copy_clipboard_label))
        Utilities.showToastUiCentered(requireContext(), requireContext().getString(if (copied) R.string.info_dialog_url_copy_toast_msg else R.string.copy_failed_toast), Toast.LENGTH_SHORT)
    }



    // open local blocklist bottom sheet
    private fun openLocalBlocklist() {
        val bottomSheetFragment = LocalBlocklistsBottomSheet()
        bottomSheetFragment.setDismissListener(this)
        bottomSheetFragment.show(parentFragmentManager, bottomSheetFragment.tag)
    }

    private fun invokeRethinkActivity(type: ConfigureRethinkBasicActivity.FragmentLoader) {
        val intent = Intent(requireContext(), ConfigureRethinkBasicActivity::class.java)
        intent.putExtra(ConfigureRethinkBasicActivity.INTENT, type.ordinal)
        requireContext().startActivity(intent)
    }

    private fun showCustomDns() {
        val intent = Intent(requireContext(), DnsListActivity::class.java)
        startActivity(intent)
    }

    private fun updateBlockFreeDnsUi() {
        b.dcBlockFreeDnsRl.isEnabled = true
        b.dcBlockFreeDnsRl.isClickable = true
        b.dcBlockFreeDnsRl.alpha = 1f
        val blockFreeMode = if (persistentState.splitDns) {
            BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.fromMode(persistentState.blockFreeDnsMode)
        } else {
            if (isAtleastR()) {
                BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.AUTO
            } else {
                BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.FALLBACK
            }
        }
        val modeLabel = when (blockFreeMode) {
            BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.FALLBACK -> getString(R.string.bfdm_option_bootstrap_label)
            BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.GLOBAL -> getString(R.string.bfdm_option_global_label)
            BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.AUTO -> getString(R.string.bfdm_option_auto_label)
        }
        b.dcBlockFreeDnsDesc.text = if (persistentState.splitDns) {
            modeLabel
        } else {
            getString(R.string.two_argument_dot, getString(R.string.bfdm_split_dns_disabled), modeLabel)
        }
    }

    private fun setNetworkDns() {
        // Under proxy lockdown, system DNS cannot be enabled because it bypasses the
        // lockdown proxy. Block the change and revert the radio button selection.
        if (persistentState.wgGlobalLockdown) {
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.lockdown_check_setting_disabled),
                Toast.LENGTH_SHORT
            )
            updateSelectedDns()
            return
        }
        // set network dns
        io { appConfig.enableSystemDns() }
    }

    private fun enableAfterDelay(ms: Long, vararg views: DnsControl) {
        for (v in views) v.isEnabled = false

        Utilities.delay(ms, lifecycleScope) {
            if (!isAdded) return@delay

            for (v in views) v.isEnabled = true
        }
    }

    private fun logEvent(msg: String, details: String) {
        eventLogger.log(EventType.UI_SETTING_CHANGED, Severity.LOW, msg, EventSource.UI, false, details)
    }

    private fun io(f: suspend () -> Unit) {
        lifecycleScope.launch(Dispatchers.IO) { f() }
    }

    private suspend fun uiCtx(f: suspend () -> Unit) {
        withContext(Dispatchers.Main) {
            if (isAdded && view != null) {
                f()
            }
        }
    }

    override fun onBtmSheetDismiss() {
        if (!isAdded) return

        updateLocalBlocklistUi()
        // update custom download manager switch
        b.dcDownloaderSwitch.isChecked = persistentState.useCustomDownloadManager
    }
}
