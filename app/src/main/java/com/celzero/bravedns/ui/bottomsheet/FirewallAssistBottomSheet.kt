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
package com.celzero.bravedns.ui.bottomsheet

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.celzero.bravedns.R
import com.celzero.bravedns.data.BlockSource
import com.celzero.bravedns.data.FirewallAssistAllowedApp
import com.celzero.bravedns.data.FirewallAssistBlockedApp
import com.celzero.bravedns.data.FirewallAssistSnapshot
import com.celzero.bravedns.data.loadFirewallAssistSnapshot
import com.celzero.bravedns.data.nextInternetProtocolId
import com.celzero.bravedns.data.remainingTempAllowMinutes
import com.celzero.bravedns.database.AppInfoRepository
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.DnsLogRepository
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.databinding.BottomsheetFirewallAssistBinding
import com.celzero.bravedns.databinding.ItemAssistAllowedAppBinding
import com.celzero.bravedns.databinding.ItemAssistBlockedAppBinding
import com.celzero.bravedns.databinding.ItemAssistQuickFixTileBinding
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.ui.activity.AppInfoActivity
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_FIREWALL
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * In-app Firewall Assist sheet surfacing temporarily allowed apps, recently blocked apps
 * (15-minute rolling window across firewall and DNS logs), and 12 labeled Quick Fixes.
 */
class FirewallAssistBottomSheet : BaseBottomSheetDialogFragment() {

    private var _binding: BottomsheetFirewallAssistBinding? = null
    private val b
        get() = checkNotNull(_binding) { "Binding accessed outside of view lifecycle" }

    private val persistentState by inject<PersistentState>()
    private val connectionTrackerRepository by inject<ConnectionTrackerRepository>()
    private val dnsLogRepository by inject<DnsLogRepository>()
    private val appInfoRepository by inject<AppInfoRepository>()
    private val eventLogger by inject<EventLogger>()

    private lateinit var blockedAdapter: AssistBlockedAdapter
    private lateinit var allowedAdapter: AssistAllowedAdapter

    private val primaryFixHolders = mutableListOf<QuickFixHolder>()
    private val extraFixHolders = mutableListOf<QuickFixHolder>()
    private val iconCache = HashMap<Int, Drawable>()
    private val actionInFlightUids = HashSet<Int>()

    private var loadJob: Job? = null
    private var loadGen: Int = 0
    private var isExtraFixesExpanded: Boolean = false

    companion object {
        const val TAG = "FirewallAssistBtmSheet"
        const val RESULT_KEY = "firewall_assist_updated"
        private const val STATE_EXTRA_EXPANDED = "state_extra_fixes_expanded"
        private const val TILE_PAIR_STEP = 2
        private const val TILE_HALF_GAP_DP = 4
        private const val TILE_ROW_BOTTOM_MARGIN_DP = 4
        private const val EXTRA_FIX_COUNT = 6

        private fun bindAssistIconAsync(
            scope: CoroutineScope,
            iconCache: MutableMap<Int, Drawable>,
            imageView: ImageView,
            uid: Int,
            packageName: String,
            appName: String
        ) {
            imageView.tag = uid
            val cached = iconCache[uid]
            if (cached != null) {
                imageView.setImageDrawable(cached)
                return
            }
            val ctx = imageView.context
            imageView.setImageDrawable(Utilities.getDefaultIcon(ctx))
            scope.launch {
                val drawable =
                    withContext(Dispatchers.IO) {
                        Utilities.getIcon(ctx, packageName, appName) ?: Utilities.getDefaultIcon(ctx)
                    }
                if (drawable != null) {
                    iconCache[uid] = drawable
                    if (imageView.tag == uid) {
                        imageView.setImageDrawable(drawable)
                    }
                }
            }
        }
    }

    private data class QuickFixSpec(
        @DrawableRes val iconRes: Int,
        @StringRes val titleRes: Int,
        val isActive: () -> Boolean,
        val stateText: (Context) -> String,
        val onToggle: () -> Unit
    )

    private data class QuickFixHolder(
        val spec: QuickFixSpec,
        val binding: ItemAssistQuickFixTileBinding
    )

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
        _binding = BottomsheetFirewallAssistBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.window?.let { window ->
            Themes.applyBottomSheetSystemBarAppearance(window, isDarkThemeOn(), persistentState.theme)
        }
        isExtraFixesExpanded = savedInstanceState?.getBoolean(STATE_EXTRA_EXPANDED, false) ?: false
        setupLists()
        setupBannerAndHeaderActions()
        setupQuickFixes()
        refreshLists(showLoading = true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_EXTRA_EXPANDED, isExtraFixesExpanded)
    }

    override fun onResume() {
        super.onResume()
        updateQuickFixesUi()
        refreshLists(showLoading = false)
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        loadJob = null
        b.assistBsBlockedRv.adapter = null
        b.assistBsAllowedRv.adapter = null
        primaryFixHolders.clear()
        extraFixHolders.clear()
        iconCache.clear()
        actionInFlightUids.clear()
        _binding = null
        super.onDestroyView()
    }

    private fun setupLists() {
        blockedAdapter =
            AssistBlockedAdapter(
                scope = viewLifecycleOwner.lifecycleScope,
                iconCache = iconCache,
                isActionInFlight = { uid -> actionInFlightUids.contains(uid) },
                onAllowClick = { item -> allowApp(item) },
                onRowClick = { uid -> openAppDetails(uid) }
            )
        b.assistBsBlockedRv.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = blockedAdapter
            itemAnimator = null
        }

        allowedAdapter =
            AssistAllowedAdapter(
                scope = viewLifecycleOwner.lifecycleScope,
                iconCache = iconCache,
                isActionInFlight = { uid -> actionInFlightUids.contains(uid) },
                onRevokeClick = { item -> revokeApp(item) },
                onRowClick = { uid -> openAppDetails(uid) }
            )
        b.assistBsAllowedRv.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = allowedAdapter
            itemAnimator = null
        }
    }

    private fun setupBannerAndHeaderActions() {
        b.assistBsRefreshBtn.setOnClickListener {
            b.assistBsRefreshBtn.animate().rotationBy(360f).setDuration(350L).start()
            refreshLists(showLoading = false)
        }
        b.assistBsBannerActionChip.setOnClickListener {
            persistentState.logsEnabled = true
            notifyHomeChanged()
            logUiEvent("Firewall Assist: logs enabled", "Enabled logs from Firewall Assist sheet")
            refreshLists(showLoading = true)
        }
    }

    private fun setupQuickFixes() {
        val specs = buildQuickFixSpecs()
        val primarySpecs = specs.take(EXTRA_FIX_COUNT)
        val extraSpecs = specs.drop(EXTRA_FIX_COUNT)

        primaryFixHolders.clear()
        extraFixHolders.clear()
        b.assistBsFixesPrimaryContainer.removeAllViews()
        b.assistBsFixesExtraContainer.removeAllViews()

        populateFixRows(b.assistBsFixesPrimaryContainer, primarySpecs, primaryFixHolders)
        populateFixRows(b.assistBsFixesExtraContainer, extraSpecs, extraFixHolders)

        b.assistBsFixesExpandBtn.setOnClickListener {
            isExtraFixesExpanded = !isExtraFixesExpanded
            applyQuickFixExpansionUi()
        }
        applyQuickFixExpansionUi()
        updateQuickFixesUi()
    }

    private fun populateFixRows(
        container: LinearLayout,
        specs: List<QuickFixSpec>,
        sink: MutableList<QuickFixHolder>
    ) {
        val inflater = LayoutInflater.from(requireContext())
        val density = resources.displayMetrics.density
        val halfGapPx = (TILE_HALF_GAP_DP * density).toInt()
        val rowBottomPx = (TILE_ROW_BOTTOM_MARGIN_DP * density).toInt()

        for (i in specs.indices step TILE_PAIR_STEP) {
            val row =
                LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                    layoutParams =
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            bottomMargin = rowBottomPx
                        }
                }

            val leftSpec = specs[i]
            val leftBinding = ItemAssistQuickFixTileBinding.inflate(inflater, row, false)
            (leftBinding.root.layoutParams as LinearLayout.LayoutParams).marginEnd = halfGapPx
            row.addView(leftBinding.root)
            val leftHolder = QuickFixHolder(leftSpec, leftBinding)
            leftBinding.root.setOnClickListener { onQuickFixClicked(leftHolder.spec) }
            sink.add(leftHolder)

            if (i + 1 < specs.size) {
                val rightSpec = specs[i + 1]
                val rightBinding = ItemAssistQuickFixTileBinding.inflate(inflater, row, false)
                (rightBinding.root.layoutParams as LinearLayout.LayoutParams).marginStart = halfGapPx
                row.addView(rightBinding.root)
                val rightHolder = QuickFixHolder(rightSpec, rightBinding)
                rightBinding.root.setOnClickListener { onQuickFixClicked(rightHolder.spec) }
                sink.add(rightHolder)
            } else {
                val spacer =
                    View(requireContext()).apply {
                        layoutParams =
                            LinearLayout.LayoutParams(0, 0, 1f).apply { marginStart = halfGapPx }
                    }
                row.addView(spacer)
            }

            container.addView(row)
        }
    }

    private fun onQuickFixClicked(spec: QuickFixSpec) {
        spec.onToggle()
        updateQuickFixesUi()
        notifyHomeChanged()
        logUiEvent(
            "Firewall Assist quick fix toggled",
            "Toggled ${getString(spec.titleRes)}"
        )
    }

    private fun applyQuickFixExpansionUi() {
        b.assistBsFixesExtraContainer.visibility = if (isExtraFixesExpanded) View.VISIBLE else View.GONE
        if (isExtraFixesExpanded) {
            b.assistBsFixesExpandBtn.text = getString(R.string.close)
            b.assistBsFixesExpandBtn.setIconResource(R.drawable.ic_expand_less_24)
        } else {
            b.assistBsFixesExpandBtn.text =
                getString(
                    R.string.two_argument_parenthesis,
                    getString(R.string.ssv_see_more),
                    getString(R.string.two_argument_no_space, "+", extraFixHolders.size.toString())
                )
            b.assistBsFixesExpandBtn.setIconResource(R.drawable.ic_expand_more_24)
        }
    }

    private fun updateQuickFixesUi() {
        if (_binding == null || !isAdded) return
        val ctx = requireContext()
        var activeCount = 0
        val allHolders = primaryFixHolders + extraFixHolders

        val activeBg = UIUtils.fetchColor(ctx, R.attr.chipBgColorPositive)
        val activeStroke = UIUtils.fetchColor(ctx, R.attr.accentGood)
        val activeStateColor = UIUtils.fetchColor(ctx, R.attr.chipTextPositive)
        val inactiveBg =
            UIUtils.fetchColor(ctx, androidx.cardview.R.attr.cardBackgroundColor).takeIf { it != 0 }
                ?: UIUtils.fetchColor(ctx, R.attr.colorSurfaceContainer)
        val inactiveStroke =
            UIUtils.fetchColor(ctx, R.attr.border).takeIf { it != 0 }
                ?: UIUtils.fetchColor(ctx, R.attr.colorOutline)
        val inactiveTextColor = UIUtils.fetchColor(ctx, R.attr.primaryLightColorText)

        for (holder in allHolders) {
            val active = holder.spec.isActive()
            if (active) activeCount++
            val title = getString(holder.spec.titleRes)
            val stateLabel = holder.spec.stateText(ctx)

            val tile = holder.binding
            tile.assistFixIcon.setImageResource(holder.spec.iconRes)
            tile.assistFixTitle.text = title
            tile.assistFixState.text = stateLabel

            if (active) {
                tile.root.setCardBackgroundColor(activeBg)
                tile.root.strokeColor = activeStroke
                tile.assistFixIcon.setColorFilter(activeStroke)
                tile.assistFixIcon.alpha = 1.0f
                tile.assistFixState.setTextColor(activeStateColor)
            } else {
                tile.root.setCardBackgroundColor(inactiveBg)
                tile.root.strokeColor = inactiveStroke
                tile.assistFixIcon.setColorFilter(inactiveTextColor)
                tile.assistFixIcon.alpha = 0.7f
                tile.assistFixState.setTextColor(inactiveTextColor)
            }

            tile.root.contentDescription = "$title, $stateLabel"
            ViewCompat.setStateDescription(tile.root, stateLabel)
        }

        b.assistBsFixesActiveTxt.text =
            getString(
                R.string.two_argument_space,
                activeCount.toString(),
                getString(R.string.lbl_active).lowercase(Locale.getDefault())
            )
    }

    private fun buildQuickFixSpecs(): List<QuickFixSpec> {
        fun onOffState(ctx: Context, isActive: Boolean): String {
            return ctx.getString(if (isActive) R.string.lbl_on else R.string.lbl_off)
                .uppercase(Locale.getDefault())
        }

        return listOf(
            QuickFixSpec(
                iconRes = R.drawable.ic_global_lockdown,
                titleRes = R.string.bubble_fix_lockdown,
                isActive = { persistentState.getUniversalLockdown() },
                stateText = { ctx -> onOffState(ctx, persistentState.getUniversalLockdown()) },
                onToggle = {
                    persistentState.setUniversalLockdown(!persistentState.getUniversalLockdown())
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_udp,
                titleRes = R.string.bubble_fix_udp,
                isActive = { persistentState.getUdpBlocked() },
                stateText = { ctx -> onOffState(ctx, persistentState.getUdpBlocked()) },
                onToggle = { persistentState.setUdpBlocked(!persistentState.getUdpBlocked()) }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_firewall_lockdown_on,
                titleRes = R.string.bubble_fix_proxy_lockdown,
                isActive = { persistentState.wgGlobalLockdown },
                stateText = { ctx -> onOffState(ctx, persistentState.wgGlobalLockdown) },
                onToggle = { persistentState.wgGlobalLockdown = !persistentState.wgGlobalLockdown }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_unknown_app,
                titleRes = R.string.bubble_fix_unknown_app,
                isActive = { persistentState.getBlockUnknownConnections() },
                stateText = { ctx -> onOffState(ctx, persistentState.getBlockUnknownConnections()) },
                onToggle = {
                    persistentState.setBlockUnknownConnections(
                        !persistentState.getBlockUnknownConnections()
                    )
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_univ_metered,
                titleRes = R.string.bubble_fix_metered,
                isActive = { persistentState.getBlockMeteredConnections() },
                stateText = { ctx -> onOffState(ctx, persistentState.getBlockMeteredConnections()) },
                onToggle = {
                    persistentState.setBlockMeteredConnections(
                        !persistentState.getBlockMeteredConnections()
                    )
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_adv_dns_filter,
                titleRes = R.string.bubble_fix_adv_dns,
                isActive = { persistentState.enableDnsAlg },
                stateText = { ctx -> onOffState(ctx, persistentState.enableDnsAlg) },
                onToggle = { persistentState.enableDnsAlg = !persistentState.enableDnsAlg }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_loopback,
                titleRes = R.string.bubble_fix_loopback,
                isActive = { persistentState.routeRethinkInRethink },
                stateText = { ctx -> onOffState(ctx, persistentState.routeRethinkInRethink) },
                onToggle = {
                    persistentState.routeRethinkInRethink = !persistentState.routeRethinkInRethink
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_loopback_proxy,
                titleRes = R.string.bubble_fix_loopback_proxy,
                isActive = { !persistentState.excludeAppsInProxy },
                stateText = { ctx -> onOffState(ctx, !persistentState.excludeAppsInProxy) },
                onToggle = {
                    persistentState.excludeAppsInProxy = !persistentState.excludeAppsInProxy
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_tun_nw_policy,
                titleRes = R.string.bubble_fix_custom_ips,
                isActive = { persistentState.customLanIpMode },
                stateText = { ctx -> onOffState(ctx, persistentState.customLanIpMode) },
                onToggle = { persistentState.customLanIpMode = !persistentState.customLanIpMode }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_ip_network,
                titleRes = R.string.bubble_fix_ip_version,
                isActive = { persistentState.internetProtocolType != InternetProtocol.IPv4.id },
                stateText = { ctx ->
                    when (InternetProtocol.getInternetProtocol(persistentState.internetProtocolType)) {
                        InternetProtocol.IPv4 -> ctx.getString(R.string.settings_ip_text_ipv4)
                        InternetProtocol.IPv6 -> ctx.getString(R.string.settings_ip_text_ipv6)
                        InternetProtocol.IPv46, InternetProtocol.ALWAYSv46 ->
                            ctx.getString(R.string.settings_ip_text_ipv46)
                    }
                },
                onToggle = {
                    persistentState.internetProtocolType =
                        nextInternetProtocolId(persistentState.internetProtocolType)
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_block_unknown_dns,
                titleRes = R.string.bubble_fix_unknown_dns,
                isActive = { persistentState.blockDnsForUnknownApp },
                stateText = { ctx -> onOffState(ctx, persistentState.blockDnsForUnknownApp) },
                onToggle = {
                    persistentState.blockDnsForUnknownApp = !persistentState.blockDnsForUnknownApp
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_bypass_dns_firewall_on,
                titleRes = R.string.bubble_fix_dns_bypass,
                isActive = { persistentState.getDisallowDnsBypass() },
                stateText = { ctx -> onOffState(ctx, persistentState.getDisallowDnsBypass()) },
                onToggle = {
                    persistentState.setDisallowDnsBypass(!persistentState.getDisallowDnsBypass())
                }
            )
        )
    }

    private fun refreshLists(showLoading: Boolean) {
        if (_binding == null || !isAdded) return
        val isVpnActive = VpnController.state().activationRequested || VpnController.hasTunnel()
        val logsEnabled = persistentState.logsEnabled

        if (!isVpnActive) {
            loadJob?.cancel()
            renderVpnOffState()
            return
        }

        val gen = ++loadGen
        if (showLoading) {
            b.assistBsProgress.visibility = View.VISIBLE
            b.assistBsBlockedRv.visibility = View.GONE
            b.assistBsEmptyRow.visibility = View.GONE
        }

        val unknownLabel = getString(R.string.lbl_unknown)
        loadJob?.cancel()
        loadJob =
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val snapshot =
                        loadFirewallAssistSnapshot(
                            connectionTrackerRepository = connectionTrackerRepository,
                            dnsLogRepository = dnsLogRepository,
                            appInfoRepository = appInfoRepository,
                            unknownAppLabel = unknownLabel
                        )
                    if (_binding == null || !isAdded || gen != loadGen) return@launch
                    renderSnapshot(snapshot, logsEnabled)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_FIREWALL, "$TAG: failed loading assist snapshot: ${e.message}", e)
                    if (_binding != null && isAdded && gen == loadGen) {
                        renderSnapshot(
                            FirewallAssistSnapshot(
                                blockedApps = emptyList(),
                                allowedApps = emptyList(),
                                capturedAtMs = System.currentTimeMillis()
                            ),
                            logsEnabled = logsEnabled
                        )
                    }
                }
            }
    }

    private fun renderVpnOffState() {
        b.assistBsSubtitle.text = getString(R.string.notif_channel_vpn_failure)
        b.assistBsBannerCard.visibility = View.VISIBLE
        b.assistBsBannerTxt.text = getString(R.string.settings_socks5_vpn_disabled_error)
        b.assistBsBannerActionChip.visibility = View.GONE

        b.assistBsAllowedSection.visibility = View.GONE
        b.assistBsBlockedSection.visibility = View.GONE
        b.assistBsProgress.visibility = View.GONE
        allowedAdapter.submitData(emptyList(), System.currentTimeMillis())
        blockedAdapter.submitData(emptyList(), System.currentTimeMillis())
    }

    private fun renderSnapshot(snapshot: FirewallAssistSnapshot, logsEnabled: Boolean) {
        val allowed = snapshot.allowedApps
        val blocked = if (logsEnabled) snapshot.blockedApps else emptyList()

        if (allowed.isEmpty()) {
            b.assistBsAllowedSection.visibility = View.GONE
        } else {
            b.assistBsAllowedSection.visibility = View.VISIBLE
            b.assistBsAllowedCount.text = allowed.size.toString()
        }
        allowedAdapter.submitData(allowed, snapshot.capturedAtMs)

        if (!logsEnabled) {
            b.assistBsSubtitle.text =
                getString(
                    R.string.two_argument_colon,
                    getString(R.string.lbl_logs),
                    getString(R.string.lbl_disabled)
                )
            b.assistBsBannerCard.visibility = View.VISIBLE
            b.assistBsBannerTxt.text = getString(R.string.logs_card_disabled_logs_hint)
            b.assistBsBannerActionChip.visibility = View.VISIBLE
            b.assistBsBlockedSection.visibility = View.GONE
            b.assistBsProgress.visibility = View.GONE
            blockedAdapter.submitData(emptyList(), snapshot.capturedAtMs)
            return
        }

        b.assistBsBannerCard.visibility = View.GONE
        b.assistBsBlockedSection.visibility = View.VISIBLE
        b.assistBsProgress.visibility = View.GONE

        val totalBlocked = snapshot.totalBlockedAppsCount
        b.assistBsSubtitle.text =
            if (totalBlocked == 0 && allowed.isEmpty()) {
                getString(R.string.firewall_bubble_subtitle)
            } else {
                val blockedPart =
                    when {
                        totalBlocked <= 0 -> null
                        totalBlocked > blocked.size ->
                            getString(
                                R.string.two_argument,
                                blocked.size.toString(),
                                getString(R.string.bubble_blocked_count, totalBlocked)
                            )
                        else -> getString(R.string.bubble_blocked_count, totalBlocked)
                    }
                val allowedPart =
                    if (allowed.isNotEmpty()) {
                        getString(
                            R.string.two_argument_space,
                            allowed.size.toString(),
                            getString(R.string.lbl_allowed).lowercase(Locale.getDefault())
                        )
                    } else {
                        null
                    }
                when {
                    blockedPart != null && allowedPart != null ->
                        getString(R.string.two_argument_dot, blockedPart, allowedPart)
                    blockedPart != null -> blockedPart
                    else -> allowedPart.orEmpty()
                }
            }

        if (blocked.isEmpty()) {
            b.assistBsBlockedRv.visibility = View.GONE
            b.assistBsEmptyRow.visibility = View.VISIBLE
        } else {
            b.assistBsBlockedRv.visibility = View.VISIBLE
            b.assistBsEmptyRow.visibility = View.GONE
        }
        blockedAdapter.submitData(blocked, snapshot.capturedAtMs)
    }

    private fun allowApp(item: FirewallAssistBlockedApp) {
        if (!actionInFlightUids.add(item.uid)) return
        blockedAdapter.notifyDataSetChanged()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { FirewallManager.updateTempAllow(item.uid, true) }
                logUiEvent(
                    "Firewall Assist: temp allow granted",
                    "Temporarily allowed ${item.appName} (uid: ${item.uid}) for 15 minutes"
                )
                notifyHomeChanged()
                refreshLists(showLoading = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "$TAG: temp allow failed: ${e.message}", e)
            } finally {
                actionInFlightUids.remove(item.uid)
                if (_binding != null && isAdded) {
                    blockedAdapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun revokeApp(item: FirewallAssistAllowedApp) {
        if (!actionInFlightUids.add(item.uid)) return
        allowedAdapter.notifyDataSetChanged()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { FirewallManager.updateTempAllow(item.uid, false) }
                logUiEvent(
                    "Firewall Assist: temp allow revoked",
                    "Revoked temporary allow for ${item.appName} (uid: ${item.uid})"
                )
                notifyHomeChanged()
                refreshLists(showLoading = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "$TAG: revoke temp allow failed: ${e.message}", e)
            } finally {
                actionInFlightUids.remove(item.uid)
                if (_binding != null && isAdded) {
                    allowedAdapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun openAppDetails(uid: Int) {
        if (uid < 0 || !isAdded) return
        val intent = Intent(requireContext(), AppInfoActivity::class.java).apply {
            putExtra(AppInfoActivity.INTENT_UID, uid)
        }
        startActivity(intent)
        dismissAllowingStateLoss()
    }

    private fun notifyHomeChanged() {
        if (isAdded) {
            setFragmentResult(RESULT_KEY, Bundle.EMPTY)
        }
    }

    private fun logUiEvent(msg: String, details: String) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            eventLogger.log(EventType.UI_SETTING_CHANGED, Severity.LOW, msg, EventSource.UI, false, details)
        }
    }

    private class AssistBlockedAdapter(
        private val scope: CoroutineScope,
        private val iconCache: MutableMap<Int, Drawable>,
        private val isActionInFlight: (Int) -> Boolean,
        private val onAllowClick: (FirewallAssistBlockedApp) -> Unit,
        private val onRowClick: (Int) -> Unit
    ) : ListAdapter<FirewallAssistBlockedApp, AssistBlockedAdapter.ViewHolder>(DIFF_CALLBACK) {

        private var referenceNowMs: Long = System.currentTimeMillis()

        fun submitData(items: List<FirewallAssistBlockedApp>, nowMs: Long) {
            referenceNowMs = nowMs
            submitList(items) { notifyDataSetChanged() }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding =
                ItemAssistBlockedAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(getItem(position), position == itemCount - 1)
        }

        inner class ViewHolder(private val binding: ItemAssistBlockedAppBinding) :
            RecyclerView.ViewHolder(binding.root) {

            fun bind(item: FirewallAssistBlockedApp, isLast: Boolean) {
                val ctx = binding.root.context
                val title =
                    if (item.otherAppsCount > 0) {
                        ctx.getString(
                            R.string.ctbs_app_other_apps,
                            item.appName,
                            item.otherAppsCount.toString()
                        )
                    } else {
                        item.appName
                    }
                val sourceLabel =
                    when (item.source) {
                        BlockSource.FIREWALL -> ctx.getString(R.string.firewall_mode_info_title)
                        BlockSource.DNS -> ctx.getString(R.string.dns_mode_info_title)
                        BlockSource.BOTH ->
                            ctx.getString(
                                R.string.two_argument_dot,
                                ctx.getString(R.string.firewall_mode_info_title),
                                ctx.getString(R.string.dns_mode_info_title)
                            )
                    }
                val timeLabel = formatRelativeTime(ctx, item.lastBlockedMs, referenceNowMs)

                binding.assistBlockedName.text = title
                val blockedCountText = ctx.getString(R.string.bubble_blocked_count, item.blockCount)
                val sourceAndTime = ctx.getString(R.string.two_argument_dot, sourceLabel, timeLabel)
                binding.assistBlockedMeta.text =
                    ctx.getString(R.string.two_argument_dot, blockedCountText, sourceAndTime)
                binding.assistRowDivider.visibility = if (isLast) View.GONE else View.VISIBLE

                val busy = isActionInFlight(item.uid)
                binding.assistBlockedAllowBtn.isEnabled = !busy
                binding.assistBlockedAllowBtn.alpha = if (busy) 0.6f else 1f
                binding.assistBlockedAllowBtn.setOnClickListener { onAllowClick(item) }
                binding.root.setOnClickListener { onRowClick(item.uid) }

                bindAssistIconAsync(scope, iconCache, binding.assistBlockedIcon, item.uid, item.packageName, item.appName)
            }
        }

        private fun formatRelativeTime(ctx: Context, timestampMs: Long, nowMs: Long): String {
            val diff = (nowMs - timestampMs).coerceAtLeast(0L)
            return when {
                diff < TimeUnit.MINUTES.toMillis(1) -> ctx.getString(R.string.bubble_time_just_now)
                diff < TimeUnit.HOURS.toMillis(1) ->
                    ctx.getString(
                        R.string.bubble_time_minutes_ago,
                        TimeUnit.MILLISECONDS.toMinutes(diff).toInt().coerceAtLeast(1)
                    )
                else -> SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestampMs))
            }
        }

        companion object {
            private val DIFF_CALLBACK =
                object : DiffUtil.ItemCallback<FirewallAssistBlockedApp>() {
                    override fun areItemsTheSame(
                        oldItem: FirewallAssistBlockedApp,
                        newItem: FirewallAssistBlockedApp
                    ): Boolean = oldItem.uid == newItem.uid

                    override fun areContentsTheSame(
                        oldItem: FirewallAssistBlockedApp,
                        newItem: FirewallAssistBlockedApp
                    ): Boolean = oldItem == newItem
                }
        }
    }

    private class AssistAllowedAdapter(
        private val scope: CoroutineScope,
        private val iconCache: MutableMap<Int, Drawable>,
        private val isActionInFlight: (Int) -> Boolean,
        private val onRevokeClick: (FirewallAssistAllowedApp) -> Unit,
        private val onRowClick: (Int) -> Unit
    ) : ListAdapter<FirewallAssistAllowedApp, AssistAllowedAdapter.ViewHolder>(DIFF_CALLBACK) {

        private var referenceNowMs: Long = System.currentTimeMillis()

        fun submitData(items: List<FirewallAssistAllowedApp>, nowMs: Long) {
            referenceNowMs = nowMs
            submitList(items) { notifyDataSetChanged() }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding =
                ItemAssistAllowedAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(getItem(position), position == itemCount - 1)
        }

        inner class ViewHolder(private val binding: ItemAssistAllowedAppBinding) :
            RecyclerView.ViewHolder(binding.root) {

            fun bind(item: FirewallAssistAllowedApp, isLast: Boolean) {
                val ctx = binding.root.context
                val title =
                    if (item.otherAppsCount > 0) {
                        ctx.getString(
                            R.string.ctbs_app_other_apps,
                            item.appName,
                            item.otherAppsCount.toString()
                        )
                    } else {
                        item.appName
                    }
                binding.assistAllowedName.text = title
                val minsLeft = remainingTempAllowMinutes(item.expiryTimeMs, referenceNowMs)
                if (minsLeft > 0) {
                    val expiryClock = DateFormat.getTimeFormat(ctx).format(Date(item.expiryTimeMs))
                    binding.assistAllowedRemaining.text =
                        ctx.getString(R.string.temp_allow_active, expiryClock)
                    binding.assistAllowedRemaining.setTextColor(UIUtils.fetchColor(ctx, R.attr.accentGood))
                } else {
                    binding.assistAllowedRemaining.text = ctx.getString(R.string.lbl_expired)
                    binding.assistAllowedRemaining.setTextColor(UIUtils.fetchColor(ctx, R.attr.accentBad))
                }

                binding.assistAllowedDivider.visibility = if (isLast) View.GONE else View.VISIBLE

                val busy = isActionInFlight(item.uid)
                binding.assistAllowedRevokeBtn.isEnabled = !busy
                binding.assistAllowedRevokeBtn.alpha = if (busy) 0.6f else 1f
                binding.assistAllowedRevokeBtn.setOnClickListener { onRevokeClick(item) }
                binding.root.setOnClickListener { onRowClick(item.uid) }

                bindAssistIconAsync(scope, iconCache, binding.assistAllowedIcon, item.uid, item.packageName, item.appName)
            }
        }

        companion object {
            private val DIFF_CALLBACK =
                object : DiffUtil.ItemCallback<FirewallAssistAllowedApp>() {
                    override fun areItemsTheSame(
                        oldItem: FirewallAssistAllowedApp,
                        newItem: FirewallAssistAllowedApp
                    ): Boolean = oldItem.uid == newItem.uid

                    override fun areContentsTheSame(
                        oldItem: FirewallAssistAllowedApp,
                        newItem: FirewallAssistAllowedApp
                    ): Boolean = oldItem == newItem
                }
        }
    }
}
