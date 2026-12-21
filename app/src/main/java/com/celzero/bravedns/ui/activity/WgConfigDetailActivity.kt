/*
 * Copyright 2023 RethinkDNS and its authors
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
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.celzero.bravedns.R
import com.celzero.bravedns.adapter.WgPeersAdapter
import com.celzero.bravedns.customdownloader.IpInfoDownloader
import com.celzero.bravedns.data.SsidItem
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.database.WgConfigFilesImmutable
import com.celzero.bravedns.databinding.ActivityWgDetailBinding
import com.celzero.bravedns.net.doh.Transaction
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager.ID_WG_BASE
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.service.WireguardManager.INVALID_CONF_ID
import com.celzero.bravedns.service.WireguardManager.WG_UPTIME_THRESHOLD
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.ui.activity.NetworkLogsActivity.Companion.RULES_SEARCH_ID_WIREGUARD
import com.celzero.bravedns.ui.activity.WgConfigDetailActivity.Companion.STATS_POLL_MS
import com.celzero.bravedns.ui.dialog.WgAddPeerDialog
import com.celzero.bravedns.ui.dialog.WgHopDialog
import com.celzero.bravedns.ui.dialog.WgSsidDialog
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_PROXY
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.SnackbarHelper
import com.celzero.bravedns.util.SsidPermissionManager
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.UIUtils.fetchColor
import com.celzero.bravedns.util.UIUtils.openAndroidAppInfo
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import com.celzero.bravedns.util.SnackbarHelper.applySystemBarEdgeInsets
import com.celzero.bravedns.viewmodel.ProxyAppsMappingViewModel
import com.celzero.bravedns.wireguard.Config
import com.celzero.bravedns.wireguard.Peer
import com.celzero.bravedns.wireguard.WgConfigExporter
import com.celzero.bravedns.wireguard.WgHopManager
import com.celzero.bravedns.wireguard.WgInterface
import com.celzero.firestack.backend.IPMetadata
import com.celzero.firestack.backend.RouterStats
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.androidbroadcast.vbpd.viewBinding
import inet.ipaddr.HostName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

class WgConfigDetailActivity : BaseActivity(R.layout.activity_wg_detail) {
    private val b by viewBinding(ActivityWgDetailBinding::bind)
    private val persistentState by inject<PersistentState>()
    private val eventLogger by inject<EventLogger>()

    private val mappingViewModel: ProxyAppsMappingViewModel by viewModel()

    private var wgPeersAdapter: WgPeersAdapter? = null
    private var layoutManager: LinearLayoutManager? = null

    private var configId: Int = INVALID_CONF_ID
    private var wgInterface: WgInterface? = null
    private val peers: MutableList<Peer> = mutableListOf()
    private var wgType: WgType = WgType.DEFAULT
    private var isRestoredFromState = false
    private var pendingSsidEditor = false
    private var waitingForLocationSettings = false

    /** Coroutine that polls VpnController every [STATS_POLL_MS] ms. */
    private var statsJob: Job? = null

    private val exportConfLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri == null) return@registerForActivityResult
            io {
                val cfg = WireguardManager.getConfigById(configId)
                if (cfg == null) {
                    uiCtx {
                        Utilities.showToastUiCentered(
                            this,
                            getString(R.string.wg_export_error_toast),
                            Toast.LENGTH_SHORT
                        )
                    }
                    return@io
                }
                val payload = WgConfigExporter.formatConfigForExport(cfg)
                val written =
                    try {
                        val stream =
                            try {
                                contentResolver.openOutputStream(uri, "wt")
                            } catch (_: Exception) {
                                null
                            } ?: contentResolver.openOutputStream(uri)
                        if (stream != null) {
                            stream.use {
                                it.write(payload.toByteArray(Charsets.UTF_8))
                                it.flush()
                            }
                            true
                        } else {
                            false
                        }
                    } catch (e: Exception) {
                        Logger.w(LOG_TAG_UI, "failed to export wg config: ${e.message}")
                        false
                    }
                uiCtx {
                    Utilities.showToastUiCentered(
                        this,
                        getString(
                            if (written) R.string.wg_export_success_toast
                            else R.string.wg_export_error_toast
                        ),
                        Toast.LENGTH_SHORT
                    )
                }
            }
        }

    // SSID permission handling
    private val ssidPermissionCallback = object : SsidPermissionManager.PermissionCallback {
        override fun onPermissionsGranted() {
            Logger.vv(LOG_TAG_UI, "ssid-callback permissions granted")
            // Check if we need background location too
            if (isAtleastQ() && !SsidPermissionManager.hasBackgroundLocationPermission(this@WgConfigDetailActivity)) {
                showLocationDisclosureDialog {
                    SsidPermissionManager.requestBackgroundLocationPermission(this@WgConfigDetailActivity)
                }
            } else {
                ui { continuePendingSsidEditor() }
            }
        }

        override fun onPermissionsDenied() {
            // Show dialog asking user to manually enable permissions in settings
            Logger.vv(LOG_TAG_UI, "ssid-callback permissions denied")
            pendingSsidEditor = false
            ui {
                showPermissionDeniedDialog()
            }
        }

        override fun onPermissionsRationale() {
            // Show explanation dialog before requesting permissions
            Logger.vv(LOG_TAG_UI, "ssid-callback permissions rationale")
            ui {
                showLocationDisclosureDialog {
                    SsidPermissionManager.requestSsidPermissions(this@WgConfigDetailActivity)
                }
            }
        }
    }

    companion object {
        private const val CLIPBOARD_PUBLIC_KEY_LBL = "Public Key"
        const val INTENT_EXTRA_WG_TYPE = "WIREGUARD_TUNNEL_TYPE"

        /** Polling interval for live stats. */
        private const val STATS_POLL_MS = 2_000L
    }

    enum class WgType(val value: Int) {
        DEFAULT(0),
        ONE_WG(1);

        fun isOneWg() = this == ONE_WG

        fun isDefault() = this == DEFAULT

        companion object {
            fun fromInt(value: Int): WgType {
                return entries.firstOrNull { it.value == value }
                    ?: throw IllegalArgumentException("Invalid WgType value: $value")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        theme.applyStyle(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme), true)
        super.onCreate(savedInstanceState)
        b.root.applySystemBarEdgeInsets()

        handleFrostEffectIfNeeded(persistentState.theme)

        isRestoredFromState = savedInstanceState != null

        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars = Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }
        configId = intent.getIntExtra(WgConfigEditorActivity.INTENT_EXTRA_WG_ID, INVALID_CONF_ID)
        wgType = WgType.fromInt(intent.getIntExtra(INTENT_EXTRA_WG_TYPE, WgType.DEFAULT.value))

        b.ssidDescTv.text = getString(R.string.wg_setting_ssid_desc, getString(R.string.lbl_ssids))
    }

    override fun onResume() {
        super.onResume()
        init()
        setupClickListeners()
        startStatsPolling(configId)
        if (waitingForLocationSettings) {
            waitingForLocationSettings = false
            if (pendingSsidEditor && SsidPermissionManager.isLocationEnabled(this)) {
                continuePendingSsidEditor()
            } else {
                pendingSsidEditor = false
                setupSsidSection(WireguardManager.getConfigFilesById(configId))
            }
        }
    }

    override fun onPause() {
        super.onPause()
        cancelStatsJob()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        Logger.vv(LOG_TAG_UI, "onRequestPermissionsResult: requestCode=$requestCode")
        // Handle SSID permission results
        SsidPermissionManager.handlePermissionResult(
            requestCode,
            permissions,
            grantResults,
            ssidPermissionCallback
        )
    }

    private fun Context.isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
    }

    private fun init() {
        b.editBtn.text = getString(R.string.rt_edit_dialog_positive).uppercase()
        b.deleteBtn.text = getString(R.string.lbl_delete).uppercase()

        b.lockdownTitleTv.text =
            getString(
                R.string.two_argument_space,
                getString(R.string.firewall_rule_global_lockdown),
                getString(R.string.symbol_lockdown)
            )

        b.catchAllTitleTv.text =
            getString(
                R.string.two_argument_space,
                getString(R.string.catch_all_wg_dialog_title),
                getString(R.string.symbol_lightening)
            )

        val mobileOnlyExperimentalTxt = getString(
            R.string.two_argument_space,
            getString(R.string.wg_setting_use_on_mobile),
            getString(R.string.lbl_experimental)
        )
        b.useMobileTitleTv.text =
            getString(
                R.string.two_argument_space,
                mobileOnlyExperimentalTxt,
                getString(R.string.symbol_mobile)
            )
        val ssidExperimentalTxt = getString(
            R.string.two_argument_space,
            getString(R.string.wg_setting_ssid_title),
            getString(R.string.lbl_experimental)
        )
        b.ssidTitleTv.text = getString(
            R.string.two_argument_space,
            ssidExperimentalTxt,
            getString(R.string.symbol_id)
        )
        if (wgType.isDefault()) {
            b.wgHeaderTv.text = getString(R.string.lbl_advanced).replaceFirstChar(Char::titlecase)
            b.lockdownRl.visibility = View.VISIBLE
            b.catchAllRl.visibility = View.VISIBLE
            b.oneWgInfoTv.visibility = View.GONE
            b.hopBtnX.visibility = View.VISIBLE
            b.mobileSsidSettingsCard.visibility = View.VISIBLE
        } else if (wgType.isOneWg()) {
            b.wgHeaderTv.text =
                getString(R.string.rt_list_simple_btn_txt).replaceFirstChar(Char::titlecase)
            b.lockdownRl.visibility = View.GONE
            b.catchAllRl.visibility = View.GONE
            b.hopBtnX.visibility = View.GONE
            b.oneWgInfoTv.visibility = View.VISIBLE
            b.applicationsBtnX.isEnabled = false
            b.applicationsBtnX.alpha = 0.5f
            b.mobileSsidSettingsCard.visibility = View.GONE
            b.appsLabel.text = getString(R.string.lbl_all_apps)
        } else {
            // invalid wireguard type, finish the activity
            finish()
            return
        }
        val config = WireguardManager.getConfigById(configId)
        val mapping = WireguardManager.getConfigFilesById(configId)

        if (config == null) {
            showInvalidConfigDialog()
            return
        }

        if (mapping != null) {
            // if catch all is enabled, disable the add apps button and lockdown
            b.catchAllCheck.isChecked = mapping.isCatchAll
            if (mapping.isCatchAll) {
                b.applicationsBtnX.isEnabled = false
                b.applicationsBtnX.alpha = 0.5f
                b.appsLabel.text = getString(R.string.lbl_all_apps)
            }
            b.lockdownCheck.isChecked = mapping.isLockdown
            b.useMobileCheck.isChecked = mapping.useOnlyOnMetered
        }

        if (shouldObserveAppsCount()) {
            handleAppsCount()
        } else {
            b.applicationsBtnX.isEnabled = false
            b.applicationsBtnX.alpha = 0.5f
            // texts are updated based on the catch all and one-wg
        }
        setupSsidSection(mapping)
        io { updateStatusUi(config.getId()) }
        io { updateFlag(configId) }
        prefillConfig(config)
        refreshHopStatus()
        if (persistentState.downloadIpInfo && mapping?.isActive == true && VpnController.hasTunnel()) {
            b.rowClientInfo.visibility = View.VISIBLE
            resolveClientIps(configId)
        } else {
            b.shimmerClientInfo.stopShimmer()
            b.shimmerClientInfo.visibility = View.GONE
            b.rowClientInfo.visibility = View.GONE
        }
        applyTaskerAutomationState()
    }

    /**
     * When wireguard automation is owned by an external app, the automation card's controls
     * are shown disabled.
     */
    private fun applyTaskerAutomationState() {
        val taskerOwned = persistentState.wgTaskerAutomationEnabled
        b.msWgTaskerManagedTv.visibility = if (taskerOwned) View.VISIBLE else View.GONE

        setAutomationRowEnabled(b.useMobileRl, b.useMobileCheck, !taskerOwned)
        setAutomationRowEnabled(b.ssidFilterRl, b.ssidCheck, !taskerOwned)

        if (taskerOwned) {
            // hide the ssid editor/display rows and any permission/location error rows
            b.ssidEditGroup.visibility = View.GONE
            b.ssidDisplayGroup.visibility = View.GONE
            b.ssidPermissionErrorLayout.visibility = View.GONE
            b.ssidLocationErrorLayout.visibility = View.GONE
        }
    }

    private fun setAutomationRowEnabled(row: View, toggle: View, enabled: Boolean) {
        row.isEnabled = enabled
        row.alpha = if (enabled) 1.0f else 0.5f
        toggle.isEnabled = enabled
        toggle.alpha = if (enabled) 1.0f else 0.5f
    }

    private suspend fun updateStatusUi(id: Int) {
        val config = WireguardManager.getConfigFilesById(id)
        val cid = ID_WG_BASE + id
        if (config?.isActive == true && VpnController.hasTunnel()) {
            val statusPair = VpnController.getProxyStatusById(cid)
            val stats = VpnController.getProxyStats(cid)
            val ps = UIUtils.ProxyStatus.entries.find { it.id == statusPair.first }
            val dnsStatusId = if (persistentState.splitDns) {
                VpnController.getDnsStatus(cid)
            } else {
                null
            }
            uiCtx {
                if (dnsStatusId != null && isDnsError(dnsStatusId) && ps != UIUtils.ProxyStatus.TPU) {
                    // check for dns failure cases and update the UI
                    b.statusText.text = getString(R.string.status_failing)
                        .replaceFirstChar(Char::titlecase)
                    b.interfaceDetailCard.strokeWidth = 2
                    b.interfaceDetailCard.strokeColor = fetchColor(this, R.attr.chipTextNegative)
                } else if (statusPair.first != null) {
                    val handshakeTime = getHandshakeTime(stats).toString()
                    val statusText = getStatusText(ps, handshakeTime, stats, statusPair.second)
                    b.statusText.text = statusText
                } else {
                    if (statusPair.second.isEmpty()) {
                        b.statusText.text =
                            getString(R.string.status_waiting).replaceFirstChar(Char::titlecase)
                    } else {
                        val txt =
                            getString(R.string.status_waiting).replaceFirstChar(Char::titlecase) + " (${statusPair.second})"
                        b.statusText.text = txt
                    }
                }
                val strokeColor = getStrokeColorForStatus(ps, stats)
                b.interfaceDetailCard.strokeWidth = 2
                b.interfaceDetailCard.strokeColor = fetchColor(this, strokeColor)
            }
        } else {
            uiCtx {
                b.interfaceDetailCard.strokeWidth = 0
                b.statusText.text =
                    getString(R.string.lbl_disabled).replaceFirstChar(Char::titlecase)
            }
        }
    }

    private fun cancelStatsJob() {
        if (statsJob?.isActive == true) statsJob?.cancel()
        statsJob = null
    }

    /**
     * Launches a coroutine that fetches and applies live stats every
     * [STATS_POLL_MS] ms. Client IPs are resolved separately by
     * [resolveClientIps]: this method only handles VpnController stats.
     */
    private fun startStatsPolling(id: Int) {
        cancelStatsJob()
        if (!VpnController.hasTunnel()) return
        val config = WireguardManager.getConfigFilesById(id)
        if (config?.isActive != true) return

        statsJob = io {
            while (true) {
                try {
                    fetchAndApplyStats(id)
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_UI, "stats poll error: ${e.message}")
                }
                delay(STATS_POLL_MS.milliseconds)
            }
        }
    }

    private suspend fun fetchAndApplyStats(id: Int) {
        updateStatusUi(id)
    }

    /**
     * Resolves client tunnel IPs (and all [IPMetadata]) on IO and applies them on the main thread.
     * Runs independently of stats polling so the table renders fast.
     */
    private fun resolveClientIps(id: Int) {
        showClientIpShimmer()
        io {
            var ip4Meta: IPMetadata? = null
            var ip6Meta: IPMetadata? = null
            try {
                val cid = ID_WG_BASE + id
                Logger.d(LOG_TAG_UI, "resolveClientIps[$id]: live fetch")
                val client = VpnController.getWgClientInfoById(cid)
                ip4Meta = client?.iP4()
                ip6Meta = client?.iP6()
                Logger.v(LOG_TAG_UI, "client ips resolved for $id: ip4: ${ip4Meta}, ip6: $ip6Meta")
            } catch (e: Exception) {
                Logger.w(LOG_TAG_UI, "failed to resolve client ips: ${e.message}")
            }
            uiCtx { applyClientIps(ip4Meta, ip6Meta) }
        }
    }

    private fun stripPort(addr: String): String {
        return IpRulesManager.splitHostPort(addr).first
    }

    private suspend fun updateFlag(id: Int) {
        val cid = ID_WG_BASE + id
        val addr = if (VpnController.hasTunnel()) VpnController.getProxyAddrById(cid) else null

        var ip: String? = addr?.split(",")?.firstOrNull()?.trim()?.let { stripPort(it) }

        if (ip.isNullOrBlank()) {
            val c = WireguardManager.getConfigById(configId)
            val host =
                c?.getPeers()
                    ?.getOrNull(0)
                    ?.getEndpoint()
                    ?.orElse(null)
                    ?.let { stripPort(it) }
            if (!host.isNullOrBlank() && HostName(host).asAddress() != null) {
                ip = host
            }
        }

        if (ip.isNullOrBlank()) {
            uiCtx { b.interfaceFlagText.visibility = View.INVISIBLE }
            return
        }

        val ipInfo = IpInfoDownloader.getIpInfo(ip)
        uiCtx {
            if (ipInfo != null && ipInfo.countryCode.isNotEmpty()) {
                b.interfaceFlagText.text = Utilities.getFlag(ipInfo.countryCode)
                b.interfaceFlagText.visibility = View.VISIBLE
            } else {
                b.interfaceFlagText.visibility = View.INVISIBLE
            }
        }
    }

    /** Show inline shimmer placeholders for client value cell. */
    private fun showClientIpShimmer() {
        b.shimmerClientInfo.visibility = View.VISIBLE
        b.shimmerClientInfo.startShimmer()
        b.valueIpv4.visibility = View.GONE
    }

    /**
     * Replaces the inline shimmer with rich IP + metadata text.
     * ASN / location / providerUrl are embedded inside
     */
    private fun applyClientIps(ip4: IPMetadata?, ip6: IPMetadata?) {
        val na = getString(R.string.lbl_not_available_short)

        // client info
        b.shimmerClientInfo.stopShimmer()
        b.shimmerClientInfo.visibility = View.GONE
        b.valueIpv4.visibility = View.VISIBLE
        b.valueIpv4.text = ip4?.takeIf { it.ip?.isNotBlank() == true }
            ?.let { buildIpDetailSpan(it) }
            ?: na
        if (ip6 == null) {
            b.valueIpv6.visibility = View.GONE
        } else {
            b.valueIpv6.text = ip6.takeIf { it.ip?.isNotBlank() == true }
                ?.let { buildIpDetailSpan(it) }
                ?: na
        }
    }

    /**
     * Builds a multi-line [SpannableStringBuilder] for a single [IPMetadata].
     *
     * ```
     * 10.0.0.1
     * ASN  AS13335 · Cloudflare Inc · net.cloudflare.com
     * LOC  Frankfurt · 50.1109°, 8.6821°
     * via  cloudflare.com
     * ```
     */
    private fun buildIpDetailSpan(meta: IPMetadata): SpannableStringBuilder {
        val sb = SpannableStringBuilder()
        val labelColor = fetchColor(this, R.attr.primaryLightColorText)

        fun styleLabel(start: Int, end: Int) {
            sb.setSpan(ForegroundColorSpan(labelColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(0.80f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        fun appendLine(label: String, value: String) {
            if (value.isBlank()) return
            sb.append("\n")
            val ls = sb.length
            sb.append(label)
            styleLabel(ls, sb.length)
            sb.append("  $value")
        }

        // ip
        val ipStart = 0
        sb.append(meta.ip ?: "")
        val ipEnd = sb.length
        sb.setSpan(TypefaceSpan("monospace"), ipStart, ipEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(1.07f),   ipStart, ipEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        // asn
        val asnParts = buildList {
            val asn = meta.asn ?: ""
            val org = meta.asnOrg ?: ""
            val dom = meta.asnDom ?: ""
            if (asn.isNotBlank()) add(asn)
            if (org.isNotBlank()) add(org)
            if (dom.isNotBlank()) add(dom)
        }
        if (asnParts.isNotEmpty()) appendLine("ASN", asnParts.joinToString("  ·  "))

        val locParts = buildList {
            val city = meta.city ?: ""
            val cc = meta.cc ?: ""
            val lat = meta.lat
            val lon = meta.lon
            if (city.isNotBlank()) add(city)
            if (cc.isNotBlank()) add(cc)
            if (lat != 0.0 || lon != 0.0) add(String.format(Locale.US, "%.4f°, %.4f°", lat, lon))
        }
        if (locParts.isNotEmpty()) appendLine("LOC", locParts.joinToString("  ·  "))

        return sb
    }

    private fun isDnsError(statusId: Int?): Boolean {
        if (statusId == null) return true

        val s = Transaction.Status.fromId(statusId)
        return s == Transaction.Status.BAD_QUERY || s == Transaction.Status.BAD_RESPONSE || s == Transaction.Status.NO_RESPONSE || s == Transaction.Status.SEND_FAIL || s == Transaction.Status.CLIENT_ERROR || s == Transaction.Status.INTERNAL_ERROR || s == Transaction.Status.TRANSPORT_ERROR
    }

    private fun getStatusText(
        status: UIUtils.ProxyStatus?,
        handshakeTime: String? = null,
        stats: RouterStats?,
        errMsg: String? = null
    ): String {
        if (status == null) {
            val txt = if (!errMsg.isNullOrEmpty()) {
                getString(R.string.status_waiting) + " ($errMsg)"
            } else {
                getString(R.string.status_waiting)
            }
            return txt.replaceFirstChar(Char::titlecase)
        }

        // no need to check for lastOk/since for paused wg
        if (status == UIUtils.ProxyStatus.TPU) {
            return getString(UIUtils.getProxyStatusStringRes(status.id))
                .replaceFirstChar(Char::titlecase)
        }

        val now = System.currentTimeMillis()
        val lastOk = stats?.lastOK ?: 0L
        val since = stats?.since ?: 0L
        if (now - since > WG_UPTIME_THRESHOLD && lastOk == 0L) {
            return getString(R.string.status_failing).replaceFirstChar(Char::titlecase)
        }

        val baseText = getString(UIUtils.getProxyStatusStringRes(status.id))
            .replaceFirstChar(Char::titlecase)

        return if (stats?.lastOK != 0L && handshakeTime != null) {
            getString(R.string.about_version_install_source, baseText, handshakeTime)
        } else {
            baseText
        }
    }

    private fun getHandshakeTime(stats: RouterStats?): CharSequence {
        if (stats == null) {
            return ""
        }
        if (stats.lastOK == 0L) {
            return ""
        }
        val now = System.currentTimeMillis()
        // returns a string describing 'time' as a time relative to 'now'
        return DateUtils.getRelativeTimeSpanString(
            stats.lastOK,
            now,
            DateUtils.SECOND_IN_MILLIS,
            DateUtils.FORMAT_ABBREV_RELATIVE
        )
    }

    private fun getStrokeColorForStatus(status: UIUtils.ProxyStatus?, stats: RouterStats?): Int {
        val now = System.currentTimeMillis()
        val lastOk = stats?.lastOK ?: 0L
        val since = stats?.since ?: 0L
        val isFailing = now - since > WG_UPTIME_THRESHOLD && lastOk == 0L
        return when (status) {
            UIUtils.ProxyStatus.TOK -> if (isFailing) R.attr.chipTextNeutral else R.attr.accentGood
            UIUtils.ProxyStatus.TUP, UIUtils.ProxyStatus.TZZ -> R.attr.chipTextNeutral
            else -> R.attr.chipTextNegative // TKO, TEND, TNT
        }
    }

    private fun showInvalidConfigDialog() {
        val builder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(getString(R.string.lbl_wireguard))
        builder.setMessage(getString(R.string.config_invalid_desc))
        builder.setCancelable(false)
        builder.setPositiveButton(getString(R.string.fapps_info_dialog_positive_btn)) { _, _ ->
            finish()
        }
        builder.setNeutralButton(getString(R.string.lbl_delete)) { _, _ ->
            io {
                WireguardManager.deleteConfig(configId)
            }
        }
        val dialog = builder.create()
        dialog.show()
    }

    private fun shouldObserveAppsCount(): Boolean {
        return !wgType.isOneWg() && !b.catchAllCheck.isChecked
    }

    private fun prefillConfig(config: Config) {
        wgInterface = config.getInterface()
        peers.clear()
        peers.addAll(config.getPeers() ?: emptyList())
        if (wgInterface == null) {
            return
        }
        b.configNameText.visibility = View.VISIBLE
        if (!isRestoredFromState) {
            b.configNameText.setText(config.getName(), TextView.BufferType.NORMAL)
        }
        b.configIdText.text =
            getString(R.string.single_argument_parenthesis, config.getId().toString())

        setPeersAdapter()
        // show dns servers if in one-wg mode
        if (wgType.isOneWg()) {
            b.dnsServersLabel.visibility = View.VISIBLE
            b.dnsServersText.visibility = View.VISIBLE
            var dns = wgInterface?.dnsServers?.joinToString { it.hostAddress ?: "" }
            val searchDomains = wgInterface?.dnsSearchDomains?.joinToString { it }
            dns =
                if (!searchDomains.isNullOrEmpty()) {
                    "$dns,$searchDomains"
                } else {
                    dns
                }
            b.dnsServersText.text = dns
        } else {
            b.publicKeyLabel.visibility = View.VISIBLE
            b.publicKeyText.visibility = View.VISIBLE
            b.publicKeyText.text = wgInterface?.getKeyPair()?.getPublicKey()?.base64()
            b.dnsServersLabel.visibility = View.GONE
            b.dnsServersText.visibility = View.GONE
        }

        // uncomment this if we want to show the public key, addresses, listen port and mtu
        /*b.publicKeyText.text = wgInterface?.getKeyPair()?.getPublicKey()?.base64()

        if (wgInterface?.getAddresses()?.isEmpty() == true) {
            b.addressesLabel.visibility = View.GONE
            b.addressesText.visibility = View.GONE
        } else {
            b.addressesText.text = wgInterface?.getAddresses()?.joinToString { it.toString() }
        }*/

        /*if (wgInterface?.dnsServers?.isEmpty() == true) {
                    b.dnsServersText.visibility = View.GONE
              b.dnsServersLabel.visibility = View.GONE
                } else {
                    b.dnsServersText.text =
                        wgInterface?.dnsServers?.joinToString { it.hostAddress?.toString() ?: "" }
                }
        if (wgInterface?.listenPort?.isPresent == true) {
            b.listenPortText.text = wgInterface?.listenPort?.get().toString()
        } else {
            b.listenPortLabel.visibility = View.GONE
            b.listenPortText.visibility = View.GONE
        }
        if (wgInterface?.mtu?.isPresent == true) {
            b.mtuText.text = wgInterface?.mtu?.get().toString()
        } else {
            b.mtuLabel.visibility = View.GONE
            b.mtuText.visibility = View.GONE
        }*/
    }

    private fun handleAppsCount() {
        val id = ID_WG_BASE + configId
        b.applicationsBtnX.isEnabled = true
        b.applicationsBtnX.alpha = 1.0f
        mappingViewModel.getAppCountById(id).observe(this) {
            // Don't override the "All apps" state when catch-all or one-wg is active
            if (b.catchAllCheck.isChecked || wgType.isOneWg()) return@observe
            if (it == 0) {
                b.appsLabel.setTextColor(fetchColor(this, R.attr.accentBad))
            } else {
                b.appsLabel.setTextColor(fetchColor(this, R.attr.accentGood))
            }
            b.appsLabel.text = getString(R.string.two_argument_parenthesis, getString(R.string.apps_info_title), it)
        }
    }

    private fun showQrCodeDialog(bitmap: android.graphics.Bitmap) {
        val density = resources.displayMetrics.density
        val padOuter = (20 * density).toInt()
        val padQr = (16 * density).toInt()
        val qrSize = (260 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(padOuter, padOuter, padOuter, padOuter / 2)
        }

        val qrView = ImageView(this).apply {
            setImageBitmap(bitmap)
            setBackgroundColor(Color.WHITE)
            setPadding(padQr, padQr, padQr, padQr)
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(qrSize, qrSize)
        }

        val warningTv = TextView(this).apply {
            text = getString(R.string.wg_qr_private_key_warning)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, padOuter, 0, 0)
        }

        container.addView(qrView)
        container.addView(warningTv)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.wg_qr_dialog_title)
            .setView(container)
            .setPositiveButton(R.string.lbl_dismiss, null)
            .create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    private fun setupClickListeners() {
        b.editBtn.setOnClickListener {
            val intent = Intent(this, WgConfigEditorActivity::class.java)
            intent.putExtra(WgConfigEditorActivity.INTENT_EXTRA_WG_ID, configId)
            intent.putExtra(INTENT_EXTRA_WG_TYPE, wgType.value)
            this.startActivity(intent)
        }

        b.addPeerFab.setOnClickListener { openAddPeerDialog() }

        b.applicationsBtnX.setOnClickListener {
            val proxyName = WireguardManager.getConfigName(configId)
            openAppsDialog(proxyName)
        }

        b.deleteBtn.setOnClickListener { showDeleteInterfaceDialog() }

        /*b.newConfLayout.setOnClickListener {
            b.newConfProgressBar.visibility = View.VISIBLE
            io { createConfigOrShowErrorLayout() }
        }*/

        b.publicKeyLabel.setOnClickListener {
            val copied = UIUtils.clipboardCopy(this, b.publicKeyText.text.toString(), CLIPBOARD_PUBLIC_KEY_LBL)
            Utilities.showToastUiCentered(
                this,
                getString(if (copied) R.string.public_key_copy_toast_msg else R.string.copy_failed_toast),
                Toast.LENGTH_SHORT
            )
        }

        b.publicKeyText.setOnClickListener {
            val copied = UIUtils.clipboardCopy(this, b.publicKeyText.text.toString(), CLIPBOARD_PUBLIC_KEY_LBL)
            Utilities.showToastUiCentered(
                this,
                getString(if (copied) R.string.public_key_copy_toast_msg else R.string.copy_failed_toast),
                Toast.LENGTH_SHORT
            )
        }

        b.lockdownRl.setOnClickListener {
            b.lockdownCheck.isChecked = !b.lockdownCheck.isChecked
            updateLockdown(b.lockdownCheck.isChecked)
        }

        b.lockdownCheck.setOnClickListener { updateLockdown(b.lockdownCheck.isChecked) }

        b.catchAllRl.setOnClickListener {
            b.catchAllCheck.isChecked = !b.catchAllCheck.isChecked
            updateCatchAll(b.catchAllCheck.isChecked)
        }

        b.catchAllCheck.setOnClickListener { updateCatchAll(b.catchAllCheck.isChecked) }

        b.useMobileRl.setOnClickListener {
            b.useMobileCheck.callOnClick()
        }

        b.useMobileCheck.setOnClickListener {
            if (persistentState.wgTaskerAutomationEnabled) {
                // wg automation is owned by an external app (tasker et al)
                return@setOnClickListener
            }
            val sid = ID_WG_BASE + configId
            if (WgHopManager.isAlreadyHop(sid)) {
                Utilities.showToastUiCentered(
                    this,
                    getString(R.string.wg_mobile_only_hop_err),
                    Toast.LENGTH_LONG
                )
                b.useMobileCheck.isChecked = !b.useMobileCheck.isChecked
                return@setOnClickListener
            }
            updateUseOnMobileNetwork(b.useMobileCheck.isChecked)
            if (b.useMobileCheck.isChecked) {
                // Enable experimental-dependent settings when experimental features are enabled
                if (persistentState.enableStabilityDependentSettings()) {
                    SnackbarHelper.showStabilityProgram(b.root, persistentState)
                }
            }
        }

        b.logsBtnX.setOnClickListener {
            startActivity(ID_WG_BASE + configId)
        }

        b.exportConfBtnX.setOnClickListener {
            val cfg = WireguardManager.getConfigById(configId) ?: run {
                Utilities.showToastUiCentered(
                    this,
                    getString(R.string.wg_export_error_toast),
                    Toast.LENGTH_SHORT
                )
                return@setOnClickListener
            }
            exportConfLauncher.launch(WgConfigExporter.sanitizeFileName(cfg.getName(), configId))
        }

        b.qrCodeBtnX.setOnClickListener {
            val cfg = WireguardManager.getConfigById(configId) ?: run {
                Utilities.showToastUiCentered(
                    this,
                    getString(R.string.wg_export_error_toast),
                    Toast.LENGTH_SHORT
                )
                return@setOnClickListener
            }
            val payload = WgConfigExporter.formatConfigForExport(cfg)
            if (!WgConfigExporter.isWithinQrLimit(payload)) {
                Utilities.showToastUiCentered(
                    this,
                    getString(R.string.wg_qr_too_large_error),
                    Toast.LENGTH_LONG
                )
                return@setOnClickListener
            }
            io {
                val bitmap = withContext(Dispatchers.Default) {
                    WgConfigExporter.generateQrBitmap(payload)
                }
                uiCtx {
                    if (bitmap == null) {
                        Utilities.showToastUiCentered(
                            this,
                            getString(R.string.wg_qr_too_large_error),
                            Toast.LENGTH_LONG
                        )
                        return@uiCtx
                    }
                    showQrCodeDialog(bitmap)
                }
            }
        }

        b.hopBtnX.setOnClickListener {
            val mapping = WireguardManager.getConfigFilesById(configId)
            if (mapping == null) {
                showInvalidConfigDialog()
                return@setOnClickListener
            }

            if (mapping.isActive || mapping.isLockdown || mapping.isCatchAll) {
                io {
                    val sid = ID_WG_BASE + configId
                    val isVia = WgHopManager.isAlreadyHop(sid)
                    if (isVia) {
                        uiCtx {
                            Utilities.showToastUiCentered(
                                this,
                                getString(
                                    R.string.hop_error_toast_msg_1,
                                    getString(R.string.lbl_hop)
                                ),
                                Toast.LENGTH_LONG
                            )
                        }
                        return@io
                    }
                    val hopId = WgHopManager.getHop(configId)
                    Logger.d(LOG_TAG_PROXY, "hop result: $hopId")
                    val iid = convertStringIdToId(hopId)
                    val hopables = WgHopManager.getHopableWgs(configId)
                    uiCtx {
                        if (hopables.isEmpty()) {
                            Utilities.showToastUiCentered(
                                this,
                                getString(R.string.hop_error_toast_msg_2),
                                Toast.LENGTH_LONG
                            )
                        } else {
                            openHopDialog(hopables, iid)
                        }
                    }
                }
            } else {
                Utilities.showToastUiCentered(
                    this,
                    getString(R.string.wireguard_no_config_msg),
                    Toast.LENGTH_SHORT
                )
            }
        }
    }

    private fun convertStringIdToId(id: String): Int {
        return try {
            val configId = id.substring(ID_WG_BASE.length)
            configId.toIntOrNull() ?: INVALID_CONF_ID
        } catch (_: Exception) {
            Logger.i(LOG_TAG_PROXY, "err converting string id to int: $id")
            INVALID_CONF_ID
        }
    }

    private fun startActivity(searchParam: String?) {
        val intent = Intent(this, NetworkLogsActivity::class.java)
        val query = RULES_SEARCH_ID_WIREGUARD + searchParam
        intent.putExtra(Constants.SEARCH_QUERY, query)
        startActivity(intent)
    }

    private fun updateUseOnMobileNetwork(enabled: Boolean) {
        io { WireguardManager.updateUseOnMobileNetworkConfig(configId, enabled) }
        logEvent(
            "WireGuard Use on Mobile Networks",
            "User ${if (enabled) "enabled" else "disabled"} use on mobile networks for WireGuard config with id $configId"
        )
    }

    private fun updateLockdown(enabled: Boolean) {
        io { WireguardManager.updateLockdownConfig(configId, enabled) }
    }

    private fun updateCatchAll(enabled: Boolean) {
        io {
            if (!VpnController.hasTunnel()) {
                uiCtx {
                    Utilities.showToastUiCentered(
                        this,
                        getString(R.string.settings_socks5_vpn_disabled_error),
                        Toast.LENGTH_LONG
                    )
                    b.catchAllCheck.isChecked = !enabled
                }
                return@io
            }

            // checks only for app mode, so show appropriate error message if not enabled
            if (!WireguardManager.canEnableProxy()) {
                Logger.i(
                    LOG_TAG_PROXY,
                    "not in DNS+Firewall mode, cannot enable WireGuard"
                )
                uiCtx {
                    // reset the check box
                    b.catchAllCheck.isChecked = false
                    Utilities.showToastUiCentered(
                        this,
                        getString(R.string.wireguard_dns_mode_conflict),
                        Toast.LENGTH_LONG
                    )
                }
                return@io
            }

            if (WireguardManager.oneWireGuardEnabled()) {
                // this should not happen, ui is disabled if one wireGuard is enabled
                Logger.w(LOG_TAG_PROXY, "one wireGuard is already enabled")
                uiCtx {
                    // reset the check box
                    b.catchAllCheck.isChecked = false
                    Utilities.showToastUiCentered(
                        this,
                        getString(R.string.wireguard_one_wg_active_conflict),
                        Toast.LENGTH_LONG
                    )
                }
                return@io
            }

            if (enabled && WireguardManager.isSocks5AllAppsOn()) {
                Logger.i(LOG_TAG_PROXY, "socks5 routes all apps, cannot enable catch-all")
                uiCtx {
                    b.catchAllCheck.isChecked = false
                    Utilities.showToastUiCentered(
                        this,
                        getString(R.string.wireguard_socks5_all_apps_conflict),
                        Toast.LENGTH_LONG
                    )
                }
                return@io
            }

            val config = WireguardManager.getConfigFilesById(configId)
            if (config == null) {
                Logger.e(LOG_TAG_PROXY, "updateCatchAll: config not found for $configId")
                uiCtx {
                    // reset the check box
                    b.catchAllCheck.isChecked = false
                    showInvalidConfigInfoDialog()
                }
                return@io
            }

            // key overlap is a warning now: the user can proceed or keep catch-all disabled
            if (enabled && !WireguardManager.canEnableProxy(configId)) {
                Logger.i(
                    LOG_TAG_PROXY,
                    "wg keys overlap with an active config, id: $configId"
                )
                uiCtx { showDuplicateKeysWarningDialog { applyCatchAll(enabled) } }
                return@io
            }

            applyCatchAll(enabled)
        }
    }

    private fun applyCatchAll(enabled: Boolean) {
        io {
            WireguardManager.updateCatchAllConfig(configId, enabled)
            logEvent(
                "WireGuard Catch All apps",
                "User ${if (enabled) "enabled" else "disabled"} catch all apps for WireGuard config with id $configId"
            )
            uiCtx {
                b.applicationsBtnX.isEnabled = !enabled
                b.applicationsBtnX.alpha = if (enabled) 0.5f else 1.0f
                if (enabled) {
                    b.appsLabel.text = getString(R.string.lbl_all_apps)
                } else {
                    handleAppsCount()
                }
            }
        }
    }

    // Warns that the config's keys are already in use by another active config.
    // Proceed enables catch-all anyway; OK keeps it disabled.
    private fun showDuplicateKeysWarningDialog(onProceed: () -> Unit) {
        if (isFinishing) return
        val builder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(getString(R.string.wireguard_duplicate_keys_warning_title))
        builder.setMessage(getString(R.string.wireguard_duplicate_keys_warning))
        builder.setCancelable(true)
        builder.setPositiveButton(getString(R.string.dns_info_positive)) { dialog, _ ->
            b.catchAllCheck.isChecked = false
            dialog.dismiss()
        }
        builder.setNeutralButton(getString(R.string.lbl_proceed)) { _, _ -> onProceed() }
        val dialog = builder.create()
        dialog.setOnCancelListener { b.catchAllCheck.isChecked = false }
        dialog.show()
    }

    private fun openAppsDialog(proxyName: String) {
        val proxyId = ID_WG_BASE + configId
        startActivity(WgIncludeAppsActivity.newIntent(this, proxyId, proxyName))
    }

    private fun refreshHopStatus() {
        io {
            val hopIdStr = WgHopManager.getHop(configId)
            val hopName: String? = if (hopIdStr.isNotEmpty()) {
                val id = convertStringIdToId(hopIdStr)
                WireguardManager.getConfigById(id)?.getName()
            } else {
                null
            }
            uiCtx { updateHopStatusLabel(hopName) }
        }
    }

    private fun updateHopStatusLabel(hopName: String?) {
        if (hopName != null) {
            b.hopBadge.visibility = View.VISIBLE
            b.hopLabel.setTextColor(fetchColor(this, R.attr.accentGood))
            b.hopIcon.alpha = 1.0f
        } else {
            b.hopBadge.visibility = View.GONE
            b.hopLabel.setTextColor(fetchColor(this, R.attr.primaryTextColor))
            b.hopIcon.alpha = 0.5f
        }
    }

    private fun openHopDialog(hopables: List<Config>, selectedId: Int) {
        val curr = WireguardManager.getConfigById(configId)
        if (curr == null) {
            Utilities.showToastUiCentered(
                this,
                getString(R.string.config_invalid_desc),
                Toast.LENGTH_SHORT
            )
            return
        }
        var themeId = Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme)
        if (Themes.isFrostTheme(themeId)) {
            themeId = R.style.App_Dialog_NoDim
        }
        val hopDialog = WgHopDialog(this, themeId, configId, hopables, selectedId)
        hopDialog.setCanceledOnTouchOutside(false)
        hopDialog.setOnDismissListener { refreshHopStatus() }
        hopDialog.show()
    }

    private fun showInvalidConfigInfoDialog() {
        if (isFinishing) return
        val builder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(getString(R.string.wireguard_invalid_config_title))
        builder.setMessage(getString(R.string.wireguard_invalid_config_message))
        builder.setCancelable(true)
        builder.setPositiveButton(getString(R.string.lbl_dismiss)) { _, _ ->
            // no-op
        }
        builder.create().show()
    }

    private fun showDeleteInterfaceDialog() {
        val builder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        val delText =
            getString(
                R.string.two_argument_space,
                getString(R.string.config_delete_dialog_title),
                getString(R.string.lbl_wireguard)
            )
        builder.setTitle(delText)
        builder.setMessage(getString(R.string.config_delete_dialog_desc))
        builder.setCancelable(true)
        builder.setPositiveButton(delText) { _, _ ->
            io {
                WireguardManager.deleteConfig(configId)
                uiCtx {
                    Utilities.showToastUiCentered(
                        this,
                        getString(R.string.config_add_success_toast),
                        Toast.LENGTH_SHORT
                    )
                    finish()
                }
                logEvent("Delete WireGuard config", "User deleted WireGuard config with id $configId")
            }
        }

        builder.setNegativeButton(this.getString(R.string.lbl_cancel)) { _, _ ->
            // no-op
        }
        val dialog = builder.create()
        dialog.show()
    }

    private fun openAddPeerDialog() {
        var themeId = Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme)
        if (Themes.isFrostTheme(themeId)) {
            themeId = R.style.App_Dialog_NoDim
        }
        val addPeerDialog = WgAddPeerDialog(this, themeId, configId, null)
        addPeerDialog.setCanceledOnTouchOutside(false)
        addPeerDialog.show()
        addPeerDialog.setOnDismissListener {
            if (wgPeersAdapter != null) {
                wgPeersAdapter?.dataChanged()
            } else {
                setPeersAdapter()
            }
        }
    }

    private fun setPeersAdapter() {
        layoutManager = LinearLayoutManager(this)
        b.peersList.layoutManager = layoutManager
        val themeId = Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme)
        wgPeersAdapter = WgPeersAdapter(this, themeId, configId, peers)
        b.peersList.adapter = wgPeersAdapter
    }

    private suspend fun uiCtx(f: suspend () -> Unit) {
        withContext(Dispatchers.Main) {
            if (!isFinishing && !isDestroyed) {
                f()
            }
        }
    }

    private fun io(f: suspend () -> Unit): Job {
        return lifecycleScope.launch(Dispatchers.IO) { f() }
    }

    private fun ui(f: suspend () -> Unit) {
        if (isFinishing || isDestroyed) return

        lifecycleScope.launch(Dispatchers.Main) { f() }
    }

    // SSID section setup
    private fun setupSsidSection(cfg: WgConfigFilesImmutable?) {
        if (persistentState.wgTaskerAutomationEnabled) {
            // tasker owns wg automation; keep the whole section inert,
            // see applyTaskerAutomationState
            applyTaskerAutomationState()
            return
        }
        val sw = b.ssidCheck
        val editGroup = b.ssidEditGroup
        val displayGroup = b.ssidDisplayGroup
        val editBtn: AppCompatImageView = b.ssidEditBtn
        val valueTv = b.ssidValueTv
        val layout = b.ssidFilterRl
        val permissionErrorLayout = b.ssidPermissionErrorLayout
        val locationErrorLayout = b.ssidLocationErrorLayout

        if (cfg == null) {
            hideSsidExtras(editGroup, displayGroup)
            hideErrorLayouts(permissionErrorLayout, locationErrorLayout)
            sw.isEnabled = false
            Logger.w(LOG_TAG_UI, "setupSsidSection: cfg is null for $configId")
            return
        }

        // Check if device supports required features
        if (!SsidPermissionManager.isDeviceSupported(this)) {
            hideSsidExtras(editGroup, displayGroup)
            hideErrorLayouts(permissionErrorLayout, locationErrorLayout)
            sw.isEnabled = false
            layout.visibility = View.GONE
            Logger.w(LOG_TAG_UI, "setupSsidSection: device not supported for SSID feature")
            return
        }

        // Always keep the switch enabled
        sw.isEnabled = true
        layout.visibility = View.VISIBLE

        // Check permissions and location services
        val hasPermissions = SsidPermissionManager.hasRequiredPermissions(this)
        val isLocationEnabled = SsidPermissionManager.isLocationEnabled(this)

        val enabled = cfg.ssidEnabled
        val ssidItems = SsidItem.parseStorageList(cfg.ssids)
        sw.isChecked = enabled

        if (enabled) {
            // Saved SSID rules can be displayed without reading the current SSID.
            if (ssidItems.isEmpty()) {
                val txt = getString(R.string.two_argument_space, getString(R.string.lbl_all), getString(R.string.lbl_ssids))
                val allTxt = getString(R.string.single_argument_parenthesis, txt)
                valueTv.text = allTxt
                showSsidDisplay(editGroup, displayGroup)
            } else {
                val displayText =
                    ssidItems.joinToString(", ") { "${it.name} (${it.type.getDisplayName(this)})" }
                valueTv.text = displayText
                showSsidDisplay(editGroup, displayGroup)
            }
        } else {
            // Hide SSID display/edit groups when disabled.
            hideSsidExtras(editGroup, displayGroup)
        }

        Logger.d(LOG_TAG_UI, "SSID permissions: $hasPermissions, Location enabled: $isLocationEnabled, checked: ${b.ssidCheck.isChecked}")
        // Show/hide error layouts based on permission and location status
        updateErrorLayouts(
            hasPermissions,
            isLocationEnabled,
            ssidItems.isNotEmpty(),
            permissionErrorLayout,
            locationErrorLayout
        )

        sw.setOnCheckedChangeListener { _, isChecked ->
            val currentLocationEnabled = SsidPermissionManager.isLocationEnabled(this)
            io { WireguardManager.updateSsidEnabled(configId, isChecked) }
            logEvent(
                "SSID feature toggled",
                "ConfigId: $configId, Enabled: $isChecked"
            )

            if (isChecked) {
                // Enable experimental-dependent settings when experimental features are enabled
                if (persistentState.enableStabilityDependentSettings()) {
                    SnackbarHelper.showStabilityProgram(b.root, persistentState)
                }

                // An empty saved list means all SSIDs and needs no location access.
                io {
                    val cur = WireguardManager.getConfigFilesById(configId)?.ssids.orEmpty()
                    val list = SsidItem.parseStorageList(cur)
                    uiCtx {
                        if (list.isEmpty()) {
                            val allTxt = getString(R.string.two_argument_space, getString(R.string.lbl_all), getString(R.string.lbl_ssids))
                            valueTv.text = allTxt
                            showSsidDisplay(editGroup, displayGroup)
                        } else {
                            val displayText =
                                list.joinToString(", ") { "${it.name} (${it.type.getDisplayName(this@WgConfigDetailActivity)})" }
                            valueTv.text = displayText
                            showSsidDisplay(editGroup, displayGroup)
                        }
                    }
                }
                Logger.i(LOG_TAG_UI, "SSID feature enabled for configId: $configId")
            } else {
                // Disabling SSID feature
                hideSsidExtras(editGroup, displayGroup)
                Logger.i(LOG_TAG_UI, "SSID feature disabled for configId: $configId")
            }

            // Update error layouts after state change with current permission status
            updateErrorLayouts(
                SsidPermissionManager.hasRequiredPermissions(this),
                currentLocationEnabled,
                ssidItems.isNotEmpty(),
                permissionErrorLayout,
                locationErrorLayout
            )
        }

        layout.setOnClickListener { sw.performClick() }

        editBtn.setOnClickListener {
            requestSsidEditor()
        }

        // Setup click listeners for error action buttons
        setupErrorActionListeners()
    }

    private fun setupErrorActionListeners() {
        // Permission error action - opens app settings
        b.ssidPermissionErrorAction.setOnClickListener {
            openAndroidAppInfo(this, this.packageName)
        }

        // Location error action - opens location settings
        b.ssidLocationErrorAction.setOnClickListener {
            SsidPermissionManager.requestLocationEnable(this)
        }
    }

    private fun hideSsidExtras(editGroup: LinearLayout, displayGroup: LinearLayout) {
        editGroup.visibility = View.GONE
        displayGroup.visibility = View.GONE
    }

    private fun showSsidDisplay(editGroup: LinearLayout, displayGroup: LinearLayout) {
        editGroup.visibility = View.GONE
        displayGroup.visibility = View.VISIBLE
    }

    private fun openSsidDialog() {
        val currentSsids = WireguardManager.getConfigFilesById(configId)?.ssids.orEmpty()
        var themeId = Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme)
        if (Themes.isFrostTheme(themeId)) {
            themeId = R.style.App_Dialog_NoDim
        }
        val ssidDialog = WgSsidDialog(this, themeId, currentSsids) { newSsids ->
            // Save callback - update the SSID configuration
            io {
                WireguardManager.updateSsids(configId, newSsids)
                // Refresh SSID section after saving
                uiCtx {
                    val cfg = WireguardManager.getConfigFilesById(configId)
                    setupSsidSection(cfg)
                }
            }
        }
        ssidDialog.setCanceledOnTouchOutside(false)
        ssidDialog.show()
        ssidDialog.setOnDismissListener {
            // Refresh SSID section after dialog dismisses
            val cfg = WireguardManager.getConfigFilesById(configId)
            setupSsidSection(cfg)
        }
    }

    private fun showLocationDisclosureDialog(onContinue: () -> Unit) {
        val builder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(getString(R.string.location_disclosure_title))
        builder.setMessage(getString(R.string.location_disclosure_message))
        builder.setCancelable(true)
        builder.setPositiveButton(getString(R.string.location_disclosure_positive)) { dialog, _ ->
            onContinue()
            dialog.dismiss()
        }
        builder.setNegativeButton(getString(R.string.location_disclosure_negative)) { _, _ ->
            pendingSsidEditor = false
        }
        builder.setOnCancelListener { pendingSsidEditor = false }
        val dialog = builder.create()
        dialog.show()
    }

    private fun showLocationEnableDialog() {
        val builder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(getString(R.string.location_disclosure_title))
        builder.setMessage(getString(R.string.location_disclosure_message))
        builder.setCancelable(true)
        builder.setPositiveButton(getString(R.string.location_disclosure_positive)) { dialog, _ ->
            waitingForLocationSettings = true
            SsidPermissionManager.requestLocationEnable(this)
            dialog.dismiss()
            Logger.vv(LOG_TAG_UI, "Prompted user to enable location services, opening settings...")
        }
        builder.setNegativeButton(getString(R.string.location_disclosure_negative)) { _, _ ->
            pendingSsidEditor = false
        }
        builder.setOnCancelListener { pendingSsidEditor = false }
        val dialog = builder.create()
        dialog.show()
    }

    private fun requestSsidEditor() {
        pendingSsidEditor = true
        when {
            !SsidPermissionManager.hasForegroundPermissions(this) ->
                showLocationDisclosureDialog {
                    SsidPermissionManager.requestSsidPermissions(this)
                }
            isAtleastQ() && !SsidPermissionManager.hasBackgroundLocationPermission(this) ->
                showLocationDisclosureDialog {
                    SsidPermissionManager.requestBackgroundLocationPermission(this)
                }
            else -> continuePendingSsidEditor()
        }
    }

    private fun continuePendingSsidEditor() {
        if (!pendingSsidEditor || isFinishing || isDestroyed) return
        if (!SsidPermissionManager.hasRequiredPermissions(this)) {
            pendingSsidEditor = false
            return
        }
        if (!SsidPermissionManager.isLocationEnabled(this)) {
            showLocationEnableDialog()
            return
        }
        pendingSsidEditor = false
        openSsidDialog()
    }

    private fun updateErrorLayouts(
        hasPermissions: Boolean,
        isLocationEnabled: Boolean,
        hasConfiguredSsids: Boolean,
        permissionErrorLayout: LinearLayout,
        locationErrorLayout: LinearLayout
    ) {
        val sw = b.ssidCheck

        // Location access is only needed when a configured SSID list must be evaluated.
        if (sw.isChecked && hasConfiguredSsids && !hasPermissions) {
            Logger.vv(LOG_TAG_UI, "Showing permission error layout")
            permissionErrorLayout.visibility = View.VISIBLE
        } else {
            permissionErrorLayout.visibility = View.GONE
        }

        if (sw.isChecked && hasConfiguredSsids && hasPermissions && !isLocationEnabled) {
            Logger.vv(LOG_TAG_UI, "Showing location error layout")
            locationErrorLayout.visibility = View.VISIBLE
        } else {
            locationErrorLayout.visibility = View.GONE
        }
    }

    private fun hideErrorLayouts(
        permissionErrorLayout: LinearLayout,
        locationErrorLayout: LinearLayout
    ) {
        Logger.vv(LOG_TAG_UI, "Hiding all SSID error layouts")
        permissionErrorLayout.visibility = View.GONE
        locationErrorLayout.visibility = View.GONE
    }

    private fun updateSsidPermissionState(hasPermissions: Boolean) {
        // This method can be used to update UI state when permissions change
        // Currently handled by setupSsidSection being called from callback
        val cfg = WireguardManager.getConfigFilesById(configId)
        setupSsidSection(cfg)
    }

    private fun showPermissionDeniedDialog() {
        val builder = MaterialAlertDialogBuilder(this, R.style.App_Dialog_NoDim)
        builder.setTitle(getString(R.string.ssid_permission_error_action))
        builder.setMessage(SsidPermissionManager.getPermissionExplanation(this))
        builder.setCancelable(true)
        builder.setPositiveButton(getString(R.string.ssid_permission_error_action)) { _, _ ->
            SsidPermissionManager.openAppSettings(this)
        }
        builder.setNegativeButton(getString(R.string.lbl_cancel), null)
        val dialog = builder.create()
        dialog.show()
    }

    private fun logEvent(msg: String, details: String) {
        eventLogger.log(EventType.PROXY_SWITCH, Severity.LOW, msg, EventSource.UI, false, details)
    }
}
