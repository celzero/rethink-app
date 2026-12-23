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

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.celzero.bravedns.R
import com.celzero.bravedns.data.BlockSource
import com.celzero.bravedns.data.DomainRuleUndoTarget
import com.celzero.bravedns.data.FIREWALL_ASSIST_INITIAL_VISIBLE_DOMAINS
import com.celzero.bravedns.data.FIREWALL_ASSIST_PRIMARY_QUICK_FIX_COUNT
import com.celzero.bravedns.data.FirewallAssistAllowedApp
import com.celzero.bravedns.data.FirewallAssistBlockedApp
import com.celzero.bravedns.data.FirewallAssistBlockedDomain
import com.celzero.bravedns.data.FirewallAssistSnapshot
import com.celzero.bravedns.data.classifyDomainUndoTarget
import com.celzero.bravedns.data.computeVisibleBlockedDomains
import com.celzero.bravedns.data.executeDomainTrustUndo
import com.celzero.bravedns.data.isDomainEffectivelyTrusted
import com.celzero.bravedns.data.loadFirewallAssistSnapshot
import com.celzero.bravedns.data.mergeSessionTrustedDomains
import com.celzero.bravedns.data.orderEnabledFirst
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
import com.celzero.bravedns.databinding.ItemAssistBlockedDomainBinding
import com.celzero.bravedns.databinding.ItemAssistQuickFixRowBinding
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.ui.activity.AppInfoActivity
import com.celzero.bravedns.ui.activity.NetworkLogsActivity
import com.celzero.bravedns.util.BackgroundAccessibilityService
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_FIREWALL
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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
 * In-app Firewall Assist sheet surfacing temporarily allowed apps, recently blocked apps and
 * domains (15-minute rolling window across firewall and DNS logs, up to 25 blocked domains with
 * inline search, expand, and Logs handoff), and the 9 Universal firewall rules exposed in
 * `UniversalFirewallSettingsActivity` in a neutral grouped list (top 4 with enabled rules
 * prioritized first, plus an expandable 5).
 */
class FirewallAssistBottomSheet : BaseBottomSheetDialogFragment() {

    private enum class BlockedTab {
        APPS,
        DOMAINS
    }

    private var _binding: BottomsheetFirewallAssistBinding? = null
    private val b
        get() = checkNotNull(_binding) { "Binding accessed outside of view lifecycle" }

    private val persistentState by inject<PersistentState>()
    private val connectionTrackerRepository by inject<ConnectionTrackerRepository>()
    private val dnsLogRepository by inject<DnsLogRepository>()
    private val appInfoRepository by inject<AppInfoRepository>()
    private val eventLogger by inject<EventLogger>()

    private lateinit var blockedAdapter: AssistBlockedAdapter
    private lateinit var blockedDomainsAdapter: AssistBlockedDomainAdapter
    private lateinit var allowedAdapter: AssistAllowedAdapter

    private val primaryFixHolders = mutableListOf<QuickFixHolder>()
    private val extraFixHolders = mutableListOf<QuickFixHolder>()
    private var primaryBottomDivider: View? = null
    private val iconCache = HashMap<Int, Drawable>()
    private val actionInFlightUids = HashSet<Int>()
    private val actionInFlightDomains = HashSet<String>()
    private val sessionTrustedDomains = LinkedHashMap<String, SessionTrustedDomain>()

    private var loadJob: Job? = null
    private var loadGen: Int = 0
    private var isExtraFixesExpanded: Boolean = false
    private var isDomainsExpanded: Boolean = false
    private var domainSearchQuery: String = ""
    private var suppressSearchListener: Boolean = false
    private var skipInitialOnResumeRefresh: Boolean = true
    private var selectedTab: BlockedTab = BlockedTab.APPS
    private var userSelectedTab: Boolean = false
    private var suppressTabListener: Boolean = false
    private var latestSnapshot: FirewallAssistSnapshot? = null
    private var latestLogsEnabled: Boolean = true
    private var dividerColor: Int = 0
    private var innerPillColor: Int = 0

    companion object {
        const val TAG = "FirewallAssistBtmSheet"
        const val RESULT_KEY = "firewall_assist_updated"
        private const val STATE_EXTRA_EXPANDED = "state_extra_fixes_expanded"
        private const val STATE_DOMAINS_EXPANDED = "state_domains_expanded"
        private const val STATE_DOMAIN_SEARCH_QUERY = "state_domain_search_query"
        private const val STATE_SELECTED_TAB = "state_selected_tab"
        private const val STATE_USER_SELECTED_TAB = "state_user_selected_tab"
        private const val FIX_GRID_COLUMNS = 2

        private fun domainActionKey(targetRuleUid: Int, domain: String): String =
            "$targetRuleUid:$domain"

        private fun formatBlockSourceLabel(ctx: Context, source: BlockSource): String {
            return when (source) {
                BlockSource.FIREWALL -> ctx.getString(R.string.firewall_mode_info_title)
                BlockSource.DNS -> ctx.getString(R.string.dns_mode_info_title)
                BlockSource.BOTH ->
                    ctx.getString(
                        R.string.two_argument_dot,
                        ctx.getString(R.string.firewall_mode_info_title),
                        ctx.getString(R.string.dns_mode_info_title)
                    )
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
        val onToggle: () -> Unit
    )

    private data class QuickFixHolder(
        val spec: QuickFixSpec,
        val binding: ItemAssistQuickFixRowBinding
    )

    private data class SessionTrustedDomain(
        val item: FirewallAssistBlockedDomain,
        val undoTarget: DomainRuleUndoTarget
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
        isDomainsExpanded = savedInstanceState?.getBoolean(STATE_DOMAINS_EXPANDED, false) ?: false
        domainSearchQuery = savedInstanceState?.getString(STATE_DOMAIN_SEARCH_QUERY, "").orEmpty()
        val savedTabName = savedInstanceState?.getString(STATE_SELECTED_TAB)
        selectedTab =
            savedTabName?.let { runCatching { BlockedTab.valueOf(it) }.getOrNull() }
                ?: BlockedTab.APPS
        userSelectedTab = savedInstanceState?.getBoolean(STATE_USER_SELECTED_TAB, false) ?: false
        dividerColor = resolveSheetCardSurfaceColors(b.root.context).second
        innerPillColor = resolveInnerPillColor(b.root.context)
        applySheetCardSurfaceTones()
        setupLists()
        setupBlockedTabs()
        setupDomainSearchAndOverflow()
        setupBannerAndHeaderActions()
        setupQuickFixes()
        skipInitialOnResumeRefresh = true
        refreshLists(showLoading = true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_EXTRA_EXPANDED, isExtraFixesExpanded)
        outState.putBoolean(STATE_DOMAINS_EXPANDED, isDomainsExpanded)
        outState.putString(STATE_DOMAIN_SEARCH_QUERY, domainSearchQuery)
        outState.putString(STATE_SELECTED_TAB, selectedTab.name)
        outState.putBoolean(STATE_USER_SELECTED_TAB, userSelectedTab)
    }

    override fun onResume() {
        super.onResume()
        val ctx = context
        if (ctx != null &&
            persistentState.getBlockAppWhenBackground() &&
            !isBackgroundAccessibilityFunctional(ctx)
        ) {
            persistentState.setBlockAppWhenBackground(false)
        }
        updateQuickFixesUi(jumpSwitchState = true)
        if (skipInitialOnResumeRefresh) {
            skipInitialOnResumeRefresh = false
            return
        }
        refreshLists(showLoading = false)
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        loadJob = null
        b.assistBsBlockedRv.adapter = null
        b.assistBsBlockedDomainsRv.adapter = null
        b.assistBsAllowedRv.adapter = null
        primaryFixHolders.clear()
        extraFixHolders.clear()
        primaryBottomDivider = null
        iconCache.clear()
        actionInFlightUids.clear()
        actionInFlightDomains.clear()
        sessionTrustedDomains.clear()
        latestSnapshot = null
        innerPillColor = 0
        _binding = null
        super.onDestroyView()
    }

    private fun setupLists() {
        blockedAdapter =
            AssistBlockedAdapter(
                scope = viewLifecycleOwner.lifecycleScope,
                iconCache = iconCache,
                dividerColor = dividerColor,
                isActionInFlight = { uid -> actionInFlightUids.contains(uid) },
                onAllowClick = { item -> allowApp(item) },
                onRowClick = { uid -> openAppDetails(uid) }
            )
        b.assistBsBlockedRv.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = blockedAdapter
            itemAnimator = null
        }

        blockedDomainsAdapter =
            AssistBlockedDomainAdapter(
                scope = viewLifecycleOwner.lifecycleScope,
                iconCache = iconCache,
                dividerColor = dividerColor,
                innerPillColor = innerPillColor,
                isActionInFlight = { item ->
                    actionInFlightDomains.contains(domainActionKey(item.targetRuleUid, item.domain))
                },
                isTrustedInSession = { item ->
                    sessionTrustedDomains.containsKey(domainActionKey(item.targetRuleUid, item.domain))
                },
                onTrustClick = { item -> trustDomain(item) },
                onUndoClick = { item -> undoTrustDomain(item) }
            )
        b.assistBsBlockedDomainsRv.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = blockedDomainsAdapter
            itemAnimator = null
        }

        allowedAdapter =
            AssistAllowedAdapter(
                scope = viewLifecycleOwner.lifecycleScope,
                iconCache = iconCache,
                dividerColor = dividerColor,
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

    private fun setupBlockedTabs() {
        syncToggleGroupSelection()
        b.assistBsBlockedToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressTabListener || !isChecked) return@addOnButtonCheckedListener
            val nextTab =
                when (checkedId) {
                    R.id.assist_bs_tab_domains -> BlockedTab.DOMAINS
                    else -> BlockedTab.APPS
                }
            userSelectedTab = true
            if (selectedTab != nextTab) {
                selectedTab = nextTab
                applySelectedTabVisibility()
            }
        }
    }

    private fun syncToggleGroupSelection() {
        val targetId =
            when (selectedTab) {
                BlockedTab.APPS -> R.id.assist_bs_tab_apps
                BlockedTab.DOMAINS -> R.id.assist_bs_tab_domains
            }
        if (b.assistBsBlockedToggleGroup.checkedButtonId != targetId) {
            suppressTabListener = true
            b.assistBsBlockedToggleGroup.check(targetId)
            suppressTabListener = false
        }
    }

    private fun setupDomainSearchAndOverflow() {
        suppressSearchListener = true
        b.assistBsDomainSearchEt.setText(domainSearchQuery)
        suppressSearchListener = false
        b.assistBsDomainSearchClear.visibility =
            if (domainSearchQuery.isNotEmpty()) View.VISIBLE else View.GONE

        b.assistBsDomainSearchEt.doAfterTextChanged { text ->
            if (suppressSearchListener) return@doAfterTextChanged
            domainSearchQuery = text?.toString().orEmpty()
            b.assistBsDomainSearchClear.visibility =
                if (domainSearchQuery.isNotEmpty()) View.VISIBLE else View.GONE
            applySelectedTabVisibility()
        }
        b.assistBsDomainSearchClear.setOnClickListener {
            b.assistBsDomainSearchEt.text?.clear()
        }
        b.assistBsDomainsExpandRow.setOnClickListener {
            isDomainsExpanded = !isDomainsExpanded
            applySelectedTabVisibility()
        }
        b.assistBsDomainsLogsRow.setOnClickListener { openDnsLogs() }
    }

    private fun setupBannerAndHeaderActions() {
        b.assistBsRefreshBtn.setOnClickListener {
            b.assistBsRefreshBtn.animate().rotationBy(360f).setDuration(350L).start()
            setupQuickFixes()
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
        val specs = orderEnabledFirst(buildQuickFixSpecs()) { it.isActive() }
        val primarySpecs = specs.take(FIREWALL_ASSIST_PRIMARY_QUICK_FIX_COUNT)
        val extraSpecs = specs.drop(FIREWALL_ASSIST_PRIMARY_QUICK_FIX_COUNT)

        primaryFixHolders.clear()
        extraFixHolders.clear()
        primaryBottomDivider = null
        b.assistBsFixesPrimaryContainer.removeAllViews()
        b.assistBsFixesExtraContainer.removeAllViews()

        populateFixRows(
            container = b.assistBsFixesPrimaryContainer,
            specs = primarySpecs,
            sink = primaryFixHolders,
            trackLastDividerAsPrimary = extraSpecs.isNotEmpty()
        )
        populateFixRows(
            container = b.assistBsFixesExtraContainer,
            specs = extraSpecs,
            sink = extraFixHolders,
            trackLastDividerAsPrimary = false
        )

        b.assistBsFixesExpandRow.setOnClickListener {
            isExtraFixesExpanded = !isExtraFixesExpanded
            applyQuickFixExpansionUi()
        }
        applyQuickFixExpansionUi()
        updateQuickFixesUi(jumpSwitchState = true)
    }

    private fun populateFixRows(
        container: LinearLayout,
        specs: List<QuickFixSpec>,
        sink: MutableList<QuickFixHolder>,
        trackLastDividerAsPrimary: Boolean
    ) {
        val ctx = b.root.context
        val inflater = LayoutInflater.from(ctx)
        val density = resources.displayMetrics.density
        val hairlinePx = (1 * density).toInt().coerceAtLeast(1)
        val vDividerInsetPx = (8 * density).toInt()
        val hDividerInsetPx = (12 * density).toInt()
        val lineColor =
            if (dividerColor != 0) dividerColor else UIUtils.fetchColor(ctx, R.attr.colorSurfaceVariant)

        for (i in specs.indices step FIX_GRID_COLUMNS) {
            val row =
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                    layoutParams =
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                }

            val leftSpec = specs[i]
            val leftBinding = ItemAssistQuickFixRowBinding.inflate(inflater, row, false)
            val leftHolder = QuickFixHolder(leftSpec, leftBinding)
            leftBinding.root.setOnClickListener { onQuickFixClicked(leftHolder.spec) }
            sink.add(leftHolder)

            if (i + 1 < specs.size) {
                row.addView(leftBinding.root)

                val vDivider =
                    View(ctx).apply {
                        layoutParams =
                            LinearLayout.LayoutParams(
                                hairlinePx,
                                LinearLayout.LayoutParams.MATCH_PARENT
                            ).apply {
                                topMargin = vDividerInsetPx
                                bottomMargin = vDividerInsetPx
                            }
                        setBackgroundColor(lineColor)
                    }
                row.addView(vDivider)

                val rightSpec = specs[i + 1]
                val rightBinding = ItemAssistQuickFixRowBinding.inflate(inflater, row, false)
                val rightHolder = QuickFixHolder(rightSpec, rightBinding)
                rightBinding.root.setOnClickListener { onQuickFixClicked(rightHolder.spec) }
                sink.add(rightHolder)
                row.addView(rightBinding.root)
            } else {
                leftBinding.root.layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                row.addView(leftBinding.root)
            }

            container.addView(row)

            val isLastRow = i + FIX_GRID_COLUMNS >= specs.size
            if (!isLastRow || trackLastDividerAsPrimary) {
                val hDivider =
                    View(ctx).apply {
                        layoutParams =
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                hairlinePx
                            ).apply {
                                marginStart = hDividerInsetPx
                                marginEnd = hDividerInsetPx
                            }
                        setBackgroundColor(lineColor)
                    }
                container.addView(hDivider)
                if (isLastRow && trackLastDividerAsPrimary) {
                    primaryBottomDivider = hDivider
                }
            }
        }
    }

    private fun resolveInnerPillColor(ctx: Context): Int {
        val onSurface = UIUtils.fetchColor(ctx, R.attr.primaryTextColor)
        return if (onSurface != 0) {
            ColorUtils.setAlphaComponent(onSurface, 22)
        } else {
            UIUtils.fetchColor(ctx, R.attr.colorSurfaceVariant)
        }
    }

    /**
     * Resolves card fill and subtle border stroke inside the Dialog's BottomSheet theme,
     * stepping up to `colorSurfaceVariant` when `colorSurfaceContainer` matches `colorSurface`
     * (e.g. TrueBlack and LightPlus) so cards stay distinct from the sheet background.
     */
    private fun resolveSheetCardSurfaceColors(ctx: Context): Pair<Int, Int> {
        val outline = UIUtils.fetchColor(ctx, R.attr.colorOutline)
        if (persistentState.theme == Themes.DARK_FROST.id) {
            val frostFill =
                UIUtils.fetchColor(ctx, androidx.cardview.R.attr.cardBackgroundColor).takeIf {
                    it != 0
                } ?: UIUtils.fetchColor(ctx, R.attr.colorSurfaceContainer)
            val frostStroke = if (outline != 0) ColorUtils.setAlphaComponent(outline, 64) else 0
            return frostFill to frostStroke
        }
        val surface =
            UIUtils.fetchColor(ctx, com.google.android.material.R.attr.colorSurface).takeIf {
                it != 0
            } ?: UIUtils.fetchColor(ctx, R.attr.bottomSheetBackground)
        val surfaceContainer = UIUtils.fetchColor(ctx, R.attr.colorSurfaceContainer)
        val surfaceVariant = UIUtils.fetchColor(ctx, R.attr.colorSurfaceVariant)
        val cardFill =
            when {
                surfaceContainer == 0 || surfaceContainer == surface ->
                    if (surfaceVariant != 0) surfaceVariant else surfaceContainer
                else -> surfaceContainer
            }
        val cardStroke =
            if (outline != 0) ColorUtils.setAlphaComponent(outline, 56) else surfaceVariant
        return cardFill to cardStroke
    }

    private fun applySheetCardSurfaceTones() {
        val (cardFill, cardStroke) = resolveSheetCardSurfaceColors(b.root.context)
        val cards =
            listOf(
                b.assistBsBannerCard,
                b.assistBsTabsCard,
                b.assistBsBlockedCard,
                b.assistBsAllowedCard,
                b.assistBsFixesCard
            )
        for (card in cards) {
            card.setCardBackgroundColor(cardFill)
            card.strokeColor = cardStroke
        }
        if (dividerColor != 0) {
            for (div in listOf(
                b.assistBsFixesExpandDivider,
                b.assistBsDomainsFooterDivider,
                b.assistBsDomainsLogsDivider
            )) {
                div.setBackgroundColor(dividerColor)
                div.alpha = 1f
            }
        }
        if (innerPillColor != 0) {
            ViewCompat.setBackgroundTintList(
                b.assistBsDomainSearchContainer,
                ColorStateList.valueOf(innerPillColor)
            )
        }
    }

    private fun onQuickFixClicked(spec: QuickFixSpec) {
        spec.onToggle()
        updateQuickFixesUi(jumpSwitchState = false)
        notifyHomeChanged()
        logUiEvent(
            "Firewall Assist quick fix toggled",
            "Toggled ${getString(spec.titleRes)}"
        )
    }

    private fun applyQuickFixExpansionUi() {
        b.assistBsFixesExtraContainer.visibility = if (isExtraFixesExpanded) View.VISIBLE else View.GONE
        primaryBottomDivider?.visibility = if (isExtraFixesExpanded) View.VISIBLE else View.GONE
        if (isExtraFixesExpanded) {
            b.assistBsFixesExpandTxt.text = getString(R.string.assist_show_less)
            b.assistBsFixesExpandIcon.setImageResource(R.drawable.ic_expand_less_24)
        } else {
            b.assistBsFixesExpandTxt.text =
                getString(R.string.assist_show_more_count, extraFixHolders.size)
            b.assistBsFixesExpandIcon.setImageResource(R.drawable.ic_expand_more_24)
        }
    }

    private fun updateQuickFixesUi(jumpSwitchState: Boolean = false) {
        if (_binding == null || !isAdded) return
        val ctx = b.root.context
        var activeCount = 0
        val allHolders = primaryFixHolders + extraFixHolders

        val activeIconTint = UIUtils.fetchColor(ctx, R.attr.primaryTextColor)
        val inactiveIconTint = UIUtils.fetchColor(ctx, R.attr.primaryLightColorText)

        for (holder in allHolders) {
            val active = holder.spec.isActive()
            if (active) activeCount++
            val title = getString(holder.spec.titleRes)
            val stateLabel = ctx.getString(if (active) R.string.lbl_on else R.string.lbl_off)

            val row = holder.binding
            row.assistFixIcon.setImageResource(holder.spec.iconRes)
            row.assistFixIcon.setColorFilter(if (active) activeIconTint else inactiveIconTint)
            row.assistFixIcon.alpha = if (active) 1.0f else 0.72f
            row.assistFixTitle.text = title
            row.assistFixSwitch.isChecked = active
            if (jumpSwitchState) {
                row.assistFixSwitch.jumpDrawablesToCurrentState()
            }

            row.root.contentDescription = "$title, $stateLabel"
            ViewCompat.setStateDescription(row.root, stateLabel)
        }

        b.assistBsFixesActiveTxt.text = getString(R.string.assist_rules_active_count, activeCount)
    }

    private fun buildQuickFixSpecs(): List<QuickFixSpec> {
        return listOf(
            QuickFixSpec(
                iconRes = R.drawable.ic_device_lock,
                titleRes = R.string.univ_firewall_rule_1,
                isActive = { persistentState.getBlockWhenDeviceLocked() },
                onToggle = {
                    persistentState.setBlockWhenDeviceLocked(
                        !persistentState.getBlockWhenDeviceLocked()
                    )
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_foreground,
                titleRes = R.string.univ_firewall_rule_2,
                isActive = { persistentState.getBlockAppWhenBackground() },
                onToggle = { toggleBlockAppWhenBackground() }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_unknown_app,
                titleRes = R.string.univ_firewall_rule_3,
                isActive = { persistentState.getBlockUnknownConnections() },
                onToggle = {
                    persistentState.setBlockUnknownConnections(
                        !persistentState.getBlockUnknownConnections()
                    )
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_udp,
                titleRes = R.string.univ_firewall_rule_4,
                isActive = { persistentState.getUdpBlocked() },
                onToggle = { persistentState.setUdpBlocked(!persistentState.getUdpBlocked()) }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_prevent_dns_leaks,
                titleRes = R.string.univ_firewall_rule_5,
                isActive = { persistentState.getDisallowDnsBypass() },
                onToggle = {
                    persistentState.setDisallowDnsBypass(!persistentState.getDisallowDnsBypass())
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_app_info,
                titleRes = R.string.univ_firewall_rule_6,
                isActive = { persistentState.getBlockNewlyInstalledApp() },
                onToggle = {
                    persistentState.setBlockNewlyInstalledApp(
                        !persistentState.getBlockNewlyInstalledApp()
                    )
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_univ_metered,
                titleRes = R.string.univ_firewall_rule_9,
                isActive = { persistentState.getBlockMeteredConnections() },
                onToggle = {
                    persistentState.setBlockMeteredConnections(
                        !persistentState.getBlockMeteredConnections()
                    )
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_http,
                titleRes = R.string.univ_firewall_rule_8,
                isActive = { persistentState.getBlockHttpConnections() },
                onToggle = {
                    persistentState.setBlockHttpConnections(
                        !persistentState.getBlockHttpConnections()
                    )
                }
            ),
            QuickFixSpec(
                iconRes = R.drawable.ic_global_lockdown,
                titleRes = R.string.univ_firewall_rule_10,
                isActive = { persistentState.getUniversalLockdown() },
                onToggle = {
                    persistentState.setUniversalLockdown(!persistentState.getUniversalLockdown())
                }
            )
        )
    }

    private fun toggleBlockAppWhenBackground() {
        if (persistentState.getBlockAppWhenBackground()) {
            persistentState.setBlockAppWhenBackground(false)
            return
        }
        val ctx = context ?: return
        if (isBackgroundAccessibilityFunctional(ctx)) {
            persistentState.setBlockAppWhenBackground(true)
            return
        }
        persistentState.setBlockAppWhenBackground(false)
        showBackgroundAccessibilityAlert(ctx)
    }

    private fun isBackgroundAccessibilityFunctional(ctx: Context): Boolean {
        val isAccessibilityServiceRunning =
            Utilities.isAccessibilityServiceEnabled(
                ctx,
                BackgroundAccessibilityService::class.java
            )
        val isAccessibilityServiceEnabled =
            Utilities.isAccessibilityServiceEnabledViaSettingsSecure(
                ctx,
                BackgroundAccessibilityService::class.java
            )
        return isAccessibilityServiceRunning && isAccessibilityServiceEnabled
    }

    private fun showBackgroundAccessibilityAlert(ctx: Context) {
        MaterialAlertDialogBuilder(ctx, R.style.App_Dialog_NoDim)
            .setTitle(R.string.alert_permission_accessibility)
            .setMessage(R.string.alert_firewall_accessibility_explanation)
            .setPositiveButton(getString(R.string.univ_accessibility_dialog_positive)) { _, _ ->
                openAccessibilitySettings(ctx)
            }
            .setNegativeButton(getString(R.string.univ_accessibility_dialog_negative)) { _, _ -> }
            .setCancelable(false)
            .create()
            .show()
    }

    private fun openAccessibilitySettings(ctx: Context) {
        try {
            ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: ActivityNotFoundException) {
            Utilities.showToastUiCentered(
                ctx,
                ctx.getString(R.string.alert_firewall_accessibility_exception),
                Toast.LENGTH_SHORT
            )
            Logger.e(LOG_TAG_FIREWALL, "Failure accessing accessibility settings: ${e.message}", e)
        }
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
            b.assistBsDomainSearchContainer.visibility = View.GONE
            b.assistBsBlockedRv.visibility = View.GONE
            b.assistBsBlockedDomainsRv.visibility = View.GONE
            b.assistBsEmptyRow.visibility = View.GONE
            b.assistBsDomainsFooterDivider.visibility = View.GONE
            b.assistBsDomainsExpandRow.visibility = View.GONE
            b.assistBsDomainsLogsDivider.visibility = View.GONE
            b.assistBsDomainsLogsRow.visibility = View.GONE
        }

        val unknownLabel = getString(R.string.lbl_unknown)
        val trackedEntries = sessionTrustedDomains.entries.map { it.key to it.value.item }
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
                    val staleKeys =
                        if (trackedEntries.isEmpty()) {
                            emptyList()
                        } else {
                            withContext(Dispatchers.IO) {
                                DomainRulesManager.ensureLoaded()
                                trackedEntries
                                    .filter { (_, item) ->
                                        !isDomainEffectivelyTrusted(
                                            item.domain,
                                            item.targetRuleUid,
                                            DomainRulesManager::status
                                        )
                                    }
                                    .map { it.first }
                            }
                        }
                    if (_binding == null || !isAdded || gen != loadGen) return@launch
                    staleKeys.forEach { sessionTrustedDomains.remove(it) }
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
        latestSnapshot = null
        b.assistBsSubtitle.text = getString(R.string.notif_channel_vpn_failure)
        b.assistBsBannerCard.visibility = View.VISIBLE
        b.assistBsBannerTxt.text = getString(R.string.settings_socks5_vpn_disabled_error)
        b.assistBsBannerActionChip.visibility = View.GONE

        b.assistBsAllowedSection.visibility = View.GONE
        b.assistBsBlockedSection.visibility = View.GONE
        b.assistBsProgress.visibility = View.GONE
        allowedAdapter.submitData(emptyList(), System.currentTimeMillis())
        blockedAdapter.submitData(emptyList(), System.currentTimeMillis())
        blockedDomainsAdapter.submitData(emptyList(), System.currentTimeMillis())
    }

    private fun renderSnapshot(snapshot: FirewallAssistSnapshot, logsEnabled: Boolean) {
        latestSnapshot = snapshot
        latestLogsEnabled = logsEnabled
        val allowed = snapshot.allowedApps
        val blockedApps = if (logsEnabled) snapshot.blockedApps else emptyList()
        val blockedDomains = if (logsEnabled) snapshot.blockedDomains else emptyList()
        val mergedDomains =
            if (logsEnabled) {
                mergeSessionTrustedDomains(
                    blockedDomains,
                    sessionTrustedDomains.values.map { it.item }
                )
            } else {
                emptyList()
            }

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
            blockedDomainsAdapter.submitData(emptyList(), snapshot.capturedAtMs)
            return
        }

        b.assistBsBannerCard.visibility = View.GONE
        b.assistBsBlockedSection.visibility = View.VISIBLE
        b.assistBsProgress.visibility = View.GONE

        val totalApps = snapshot.totalBlockedAppsCount
        val totalDomains = maxOf(snapshot.totalBlockedDomainsCount, mergedDomains.size)

        b.assistBsTabApps.text =
            if (totalApps > 0) {
                getString(
                    R.string.two_argument_parenthesis,
                    getString(R.string.apps_info_title),
                    totalApps.toString()
                )
            } else {
                getString(R.string.apps_info_title)
            }
        b.assistBsTabDomains.text =
            if (totalDomains > 0) {
                getString(
                    R.string.two_argument_parenthesis,
                    getString(R.string.ssv_filter_domains),
                    totalDomains.toString()
                )
            } else {
                getString(R.string.ssv_filter_domains)
            }

        if (!userSelectedTab) {
            selectedTab =
                if (blockedApps.isEmpty() && mergedDomains.isNotEmpty()) {
                    BlockedTab.DOMAINS
                } else {
                    BlockedTab.APPS
                }
        }
        syncToggleGroupSelection()

        b.assistBsSubtitle.text =
            if (totalApps == 0 && totalDomains == 0 && allowed.isEmpty()) {
                getString(R.string.firewall_bubble_subtitle)
            } else {
                val parts = mutableListOf<String>()
                if (totalApps > 0) {
                    val appsPart =
                        if (totalApps > blockedApps.size) {
                            getString(
                                R.string.two_argument,
                                blockedApps.size.toString(),
                                getString(R.string.assist_blocked_apps_count, totalApps)
                            )
                        } else {
                            getString(R.string.assist_blocked_apps_count, totalApps)
                        }
                    parts.add(appsPart)
                }
                if (totalDomains > 0) {
                    val domainsPart =
                        if (totalDomains > mergedDomains.size) {
                            getString(
                                R.string.two_argument,
                                mergedDomains.size.toString(),
                                getString(R.string.assist_blocked_domains_count, totalDomains)
                            )
                        } else {
                            getString(R.string.assist_blocked_domains_count, totalDomains)
                        }
                    parts.add(domainsPart)
                }
                if (allowed.isNotEmpty()) {
                    parts.add(
                        getString(
                            R.string.two_argument_space,
                            allowed.size.toString(),
                            getString(R.string.lbl_allowed).lowercase(Locale.getDefault())
                        )
                    )
                }
                parts.reduce { acc, item -> getString(R.string.two_argument_dot, acc, item) }
            }

        blockedAdapter.submitData(blockedApps, snapshot.capturedAtMs)
        applySelectedTabVisibility()
    }

    private fun applySelectedTabVisibility() {
        val snapshot = latestSnapshot
        if (!latestLogsEnabled || snapshot == null) return
        when (selectedTab) {
            BlockedTab.APPS -> {
                b.assistBsDomainSearchContainer.visibility = View.GONE
                b.assistBsBlockedDomainsRv.visibility = View.GONE
                b.assistBsDomainsFooterDivider.visibility = View.GONE
                b.assistBsDomainsExpandRow.visibility = View.GONE
                b.assistBsDomainsLogsDivider.visibility = View.GONE
                b.assistBsDomainsLogsRow.visibility = View.GONE
                if (snapshot.blockedApps.isEmpty()) {
                    b.assistBsBlockedRv.visibility = View.GONE
                    b.assistBsEmptyTxt.setText(R.string.bubble_empty_state_title)
                    b.assistBsEmptyRow.visibility = View.VISIBLE
                } else {
                    b.assistBsBlockedRv.visibility = View.VISIBLE
                    b.assistBsEmptyRow.visibility = View.GONE
                }
            }
            BlockedTab.DOMAINS -> {
                b.assistBsBlockedRv.visibility = View.GONE
                val mergedDomains =
                    mergeSessionTrustedDomains(
                        snapshot.blockedDomains,
                        sessionTrustedDomains.values.map { it.item }
                    )
                val effectiveTotalDomains = maxOf(snapshot.totalBlockedDomainsCount, mergedDomains.size)
                val state =
                    computeVisibleBlockedDomains(
                        loadedDomains = mergedDomains,
                        totalBlockedDomainsCount = effectiveTotalDomains,
                        query = domainSearchQuery,
                        isExpanded = isDomainsExpanded
                    )
                b.assistBsDomainSearchContainer.visibility =
                    if (state.showSearchBar) View.VISIBLE else View.GONE
                b.assistBsDomainSearchClear.visibility =
                    if (domainSearchQuery.isNotEmpty()) View.VISIBLE else View.GONE

                blockedDomainsAdapter.submitData(state.visibleDomains, snapshot.capturedAtMs)
                if (state.visibleDomains.isEmpty()) {
                    b.assistBsBlockedDomainsRv.visibility = View.GONE
                    b.assistBsEmptyTxt.setText(
                        if (state.isFiltered) {
                            R.string.assist_search_domains_empty
                        } else {
                            R.string.assist_blocked_domains_empty
                        }
                    )
                    b.assistBsEmptyRow.visibility = View.VISIBLE
                } else {
                    b.assistBsBlockedDomainsRv.visibility = View.VISIBLE
                    b.assistBsEmptyRow.visibility = View.GONE
                }

                val showExpandRow =
                    !state.isFiltered &&
                        (state.remainingLoadedCount > 0 ||
                            (isDomainsExpanded &&
                                mergedDomains.size > FIREWALL_ASSIST_INITIAL_VISIBLE_DOMAINS))
                if (showExpandRow) {
                    b.assistBsDomainsFooterDivider.visibility = View.VISIBLE
                    b.assistBsDomainsExpandRow.visibility = View.VISIBLE
                    if (isDomainsExpanded) {
                        b.assistBsDomainsExpandTxt.setText(R.string.assist_show_less)
                        b.assistBsDomainsExpandIcon.setImageResource(R.drawable.ic_expand_less_24)
                    } else {
                        b.assistBsDomainsExpandTxt.text =
                            getString(R.string.assist_show_more_count, state.remainingLoadedCount)
                        b.assistBsDomainsExpandIcon.setImageResource(R.drawable.ic_expand_more_24)
                    }
                } else {
                    b.assistBsDomainsFooterDivider.visibility = View.GONE
                    b.assistBsDomainsExpandRow.visibility = View.GONE
                }

                if (state.overflowBeyondCapCount > 0) {
                    b.assistBsDomainsLogsDivider.visibility = View.VISIBLE
                    b.assistBsDomainsLogsRow.visibility = View.VISIBLE
                    b.assistBsDomainsLogsTxt.text =
                        getString(R.string.assist_view_all_in_logs, effectiveTotalDomains)
                } else {
                    b.assistBsDomainsLogsDivider.visibility = View.GONE
                    b.assistBsDomainsLogsRow.visibility = View.GONE
                }
            }
        }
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

    private fun trustDomain(item: FirewallAssistBlockedDomain) {
        val actionKey = domainActionKey(item.targetRuleUid, item.domain)
        if (!actionInFlightDomains.add(actionKey)) return
        blockedDomainsAdapter.notifyDataSetChanged()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val undoTarget =
                    withContext(Dispatchers.IO) {
                        val existing = DomainRulesManager.getObj(item.targetRuleUid, item.domain)
                        val capturedUndo = classifyDomainUndoTarget(existing)
                        if (existing != null) {
                            DomainRulesManager.trust(existing)
                        } else {
                            DomainRulesManager.addDomainRule(
                                item.domain,
                                DomainRulesManager.Status.TRUST,
                                DomainRulesManager.DomainType.DOMAIN,
                                item.targetRuleUid
                            )
                        }
                        capturedUndo
                    }
                sessionTrustedDomains[actionKey] = SessionTrustedDomain(item, undoTarget)
                val scopeDesc =
                    if (item.isUniversalScope) {
                        "universal"
                    } else {
                        "${item.appName} (uid: ${item.targetRuleUid})"
                    }
                logUiEvent(
                    "Firewall Assist: domain trusted",
                    "Trusted ${item.domain} for $scopeDesc",
                    EventType.FW_RULE_MODIFIED
                )
                if (isAdded) {
                    val targetLabel =
                        if (item.otherAppsCount > 0) {
                            getString(
                                R.string.ctbs_app_other_apps,
                                item.appName,
                                item.otherAppsCount.toString()
                            )
                        } else {
                            item.appName
                        }
                    val toastMsg =
                        if (item.isUniversalScope) {
                            getString(R.string.assist_domain_trusted_universal_toast, item.domain)
                        } else {
                            getString(
                                R.string.assist_domain_trusted_app_toast,
                                item.domain,
                                targetLabel
                            )
                        }
                    Utilities.showToastUiCentered(requireContext(), toastMsg, Toast.LENGTH_SHORT)
                }
                notifyHomeChanged()
                applySelectedTabVisibility()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "$TAG: trust domain failed: ${e.message}", e)
            } finally {
                actionInFlightDomains.remove(actionKey)
                if (_binding != null && isAdded) {
                    blockedDomainsAdapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun undoTrustDomain(item: FirewallAssistBlockedDomain) {
        val actionKey = domainActionKey(item.targetRuleUid, item.domain)
        if (!actionInFlightDomains.add(actionKey)) return
        blockedDomainsAdapter.notifyDataSetChanged()
        val undoTarget = sessionTrustedDomains[actionKey]?.undoTarget ?: DomainRuleUndoTarget.Delete
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    executeDomainTrustUndo(item.targetRuleUid, item.domain, undoTarget)
                }
                sessionTrustedDomains.remove(actionKey)
                val scopeDesc =
                    if (item.isUniversalScope) {
                        "universal"
                    } else {
                        "${item.appName} (uid: ${item.targetRuleUid})"
                    }
                logUiEvent(
                    "Firewall Assist: domain trust undone",
                    "Removed trust rule for ${item.domain} ($scopeDesc)",
                    EventType.FW_RULE_MODIFIED
                )
                if (isAdded) {
                    Utilities.showToastUiCentered(
                        requireContext(),
                        getString(R.string.assist_domain_trust_undone_toast, item.domain),
                        Toast.LENGTH_SHORT
                    )
                }
                notifyHomeChanged()
                val alreadyInSnapshot =
                    latestSnapshot?.blockedDomains?.any {
                        it.targetRuleUid == item.targetRuleUid && it.domain == item.domain
                    } == true
                if (alreadyInSnapshot) {
                    loadJob?.cancel()
                    loadJob = null
                    loadGen++
                    applySelectedTabVisibility()
                } else {
                    refreshLists(showLoading = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(LOG_TAG_FIREWALL, "$TAG: undo trust domain failed: ${e.message}", e)
            } finally {
                actionInFlightDomains.remove(actionKey)
                if (_binding != null && isAdded) {
                    blockedDomainsAdapter.notifyDataSetChanged()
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

    private fun openDnsLogs() {
        if (!isAdded) return
        val intent = Intent(requireContext(), NetworkLogsActivity::class.java).apply {
            putExtra(Constants.VIEW_PAGER_SCREEN_TO_LOAD, NetworkLogsActivity.Tabs.DNS_LOGS.screen)
        }
        startActivity(intent)
        dismissAllowingStateLoss()
    }

    private fun notifyHomeChanged() {
        if (isAdded) {
            setFragmentResult(RESULT_KEY, Bundle.EMPTY)
        }
    }

    private fun logUiEvent(
        msg: String,
        details: String,
        type: EventType = EventType.UI_SETTING_CHANGED
    ) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            eventLogger.log(type, Severity.LOW, msg, EventSource.UI, true, details)
        }
    }

    private class AssistBlockedAdapter(
        private val scope: CoroutineScope,
        private val iconCache: MutableMap<Int, Drawable>,
        private val dividerColor: Int,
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
                val sourceLabel = formatBlockSourceLabel(ctx, item.source)
                val timeLabel = formatRelativeTime(ctx, item.lastBlockedMs, referenceNowMs)

                binding.assistBlockedName.text = title
                val blockedCountText = ctx.getString(R.string.bubble_blocked_count, item.blockCount)
                val sourceAndTime = ctx.getString(R.string.two_argument_dot, sourceLabel, timeLabel)
                binding.assistBlockedMeta.text =
                    ctx.getString(R.string.two_argument_dot, blockedCountText, sourceAndTime)
                if (dividerColor != 0) {
                    binding.assistRowDivider.setBackgroundColor(dividerColor)
                    binding.assistRowDivider.alpha = 1f
                }
                binding.assistRowDivider.visibility = if (isLast) View.GONE else View.VISIBLE

                val busy = isActionInFlight(item.uid)
                binding.assistBlockedAllowBtn.isEnabled = !busy
                binding.assistBlockedAllowBtn.alpha = if (busy) 0.6f else 1f
                binding.assistBlockedAllowBtn.setOnClickListener { onAllowClick(item) }
                binding.root.setOnClickListener { onRowClick(item.uid) }

                bindAssistIconAsync(scope, iconCache, binding.assistBlockedIcon, item.uid, item.packageName, item.appName)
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

    private class AssistBlockedDomainAdapter(
        private val scope: CoroutineScope,
        private val iconCache: MutableMap<Int, Drawable>,
        private val dividerColor: Int,
        private val innerPillColor: Int,
        private val isActionInFlight: (FirewallAssistBlockedDomain) -> Boolean,
        private val isTrustedInSession: (FirewallAssistBlockedDomain) -> Boolean,
        private val onTrustClick: (FirewallAssistBlockedDomain) -> Unit,
        private val onUndoClick: (FirewallAssistBlockedDomain) -> Unit
    ) : ListAdapter<FirewallAssistBlockedDomain, AssistBlockedDomainAdapter.ViewHolder>(DIFF_CALLBACK) {

        private var referenceNowMs: Long = System.currentTimeMillis()

        fun submitData(items: List<FirewallAssistBlockedDomain>, nowMs: Long) {
            referenceNowMs = nowMs
            submitList(items) { notifyDataSetChanged() }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding =
                ItemAssistBlockedDomainBinding.inflate(
                    LayoutInflater.from(parent.context),
                    parent,
                    false
                )
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(getItem(position), position == itemCount - 1)
        }

        inner class ViewHolder(private val binding: ItemAssistBlockedDomainBinding) :
            RecyclerView.ViewHolder(binding.root) {

            fun bind(item: FirewallAssistBlockedDomain, isLast: Boolean) {
                val ctx = binding.root.context
                binding.assistDomainName.text = item.domain

                val appLabel =
                    when {
                        item.isUniversalScope ->
                            ctx.getString(
                                R.string.two_argument_dot,
                                ctx.getString(R.string.lbl_unknown),
                                ctx.getString(R.string.assist_domain_universal_scope)
                            )
                        item.otherAppsCount > 0 ->
                            ctx.getString(
                                R.string.ctbs_app_other_apps,
                                item.appName,
                                item.otherAppsCount.toString()
                            )
                        else -> item.appName
                    }
                binding.assistDomainApp.text = appLabel

                val blockedCountText = ctx.getString(R.string.bubble_blocked_count, item.blockCount)
                val sourceLabel = formatBlockSourceLabel(ctx, item.source)
                val timeLabel = formatRelativeTime(ctx, item.lastBlockedMs, referenceNowMs)
                val sourceAndTime = ctx.getString(R.string.two_argument_dot, sourceLabel, timeLabel)

                if (dividerColor != 0) {
                    binding.assistDomainDivider.setBackgroundColor(dividerColor)
                    binding.assistDomainDivider.alpha = 1f
                }
                binding.assistDomainDivider.visibility = if (isLast) View.GONE else View.VISIBLE

                if (item.isUniversalScope) {
                    binding.assistDomainIcon.visibility = View.GONE
                    binding.assistDomainIcon.tag = null
                    binding.assistDomainUniversalBadge.visibility = View.VISIBLE
                    if (innerPillColor != 0) {
                        ViewCompat.setBackgroundTintList(
                            binding.assistDomainUniversalBadge,
                            ColorStateList.valueOf(innerPillColor)
                        )
                    }
                } else {
                    binding.assistDomainUniversalBadge.visibility = View.GONE
                    binding.assistDomainIcon.visibility = View.VISIBLE
                    bindAssistIconAsync(
                        scope,
                        iconCache,
                        binding.assistDomainIcon,
                        item.targetRuleUid,
                        item.packageName,
                        item.appName
                    )
                }

                val isTrusted = isTrustedInSession(item)
                val busy = isActionInFlight(item)
                binding.assistDomainTrustBtn.isEnabled = !busy
                binding.assistDomainTrustBtn.alpha = if (busy) 0.6f else 1f

                if (isTrusted) {
                    binding.assistDomainMeta.text = ctx.getString(R.string.bsdl_rule_status_trusted)
                    binding.assistDomainMeta.setTextColor(UIUtils.fetchColor(ctx, R.attr.accentGood))

                    val undoLabel = ctx.getString(R.string.assist_undo_btn)
                    val strokeColor =
                        if (dividerColor != 0) dividerColor else UIUtils.fetchColor(ctx, R.attr.colorOutline)
                    val strokePx =
                        (1 * ctx.resources.displayMetrics.density).toInt().coerceAtLeast(1)
                    binding.assistDomainTrustBtn.text = undoLabel
                    binding.assistDomainTrustBtn.backgroundTintList =
                        ColorStateList.valueOf(Color.TRANSPARENT)
                    binding.assistDomainTrustBtn.strokeWidth = strokePx
                    binding.assistDomainTrustBtn.strokeColor = ColorStateList.valueOf(strokeColor)
                    binding.assistDomainTrustBtn.setTextColor(
                        UIUtils.fetchColor(ctx, R.attr.primaryTextColor)
                    )
                    binding.assistDomainTrustBtn.contentDescription =
                        "$undoLabel, ${item.domain}, $appLabel"
                    binding.assistDomainTrustBtn.setOnClickListener { onUndoClick(item) }
                } else {
                    binding.assistDomainMeta.text =
                        ctx.getString(R.string.two_argument_dot, blockedCountText, sourceAndTime)
                    binding.assistDomainMeta.setTextColor(
                        UIUtils.fetchColor(ctx, R.attr.primaryLightColorText)
                    )

                    val btnLabel =
                        ctx.getString(
                            if (item.isUniversalScope) {
                                R.string.assist_trust_domain_universal_btn
                            } else {
                                R.string.ci_trust_rule
                            }
                        )
                    binding.assistDomainTrustBtn.text = btnLabel
                    binding.assistDomainTrustBtn.backgroundTintList =
                        ColorStateList.valueOf(UIUtils.fetchColor(ctx, R.attr.chipBgColorPositive))
                    binding.assistDomainTrustBtn.strokeWidth = 0
                    binding.assistDomainTrustBtn.strokeColor = null
                    binding.assistDomainTrustBtn.setTextColor(
                        UIUtils.fetchColor(ctx, R.attr.chipTextPositive)
                    )
                    binding.assistDomainTrustBtn.contentDescription =
                        "$btnLabel, ${item.domain}, $appLabel"
                    binding.assistDomainTrustBtn.setOnClickListener { onTrustClick(item) }
                }
            }
        }

        companion object {
            private val DIFF_CALLBACK =
                object : DiffUtil.ItemCallback<FirewallAssistBlockedDomain>() {
                    override fun areItemsTheSame(
                        oldItem: FirewallAssistBlockedDomain,
                        newItem: FirewallAssistBlockedDomain
                    ): Boolean =
                        oldItem.targetRuleUid == newItem.targetRuleUid && oldItem.domain == newItem.domain

                    override fun areContentsTheSame(
                        oldItem: FirewallAssistBlockedDomain,
                        newItem: FirewallAssistBlockedDomain
                    ): Boolean = oldItem == newItem
                }
        }
    }

    private class AssistAllowedAdapter(
        private val scope: CoroutineScope,
        private val iconCache: MutableMap<Int, Drawable>,
        private val dividerColor: Int,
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

                if (dividerColor != 0) {
                    binding.assistAllowedDivider.setBackgroundColor(dividerColor)
                    binding.assistAllowedDivider.alpha = 1f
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
