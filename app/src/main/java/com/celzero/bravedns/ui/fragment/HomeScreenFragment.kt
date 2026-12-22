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
package com.celzero.bravedns.ui.fragment

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.icu.text.CompactDecimalFormat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.RelativeSizeSpan
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.distinctUntilChanged
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.data.FIREWALL_ASSIST_HOME_ICON_LIMIT
import com.celzero.bravedns.data.FirewallAssistSnapshot
import com.celzero.bravedns.data.loadFirewallAssistSnapshot
import com.celzero.bravedns.database.AppInfo
import com.celzero.bravedns.database.AppInfoRepository
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.DnsLogRepository
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.databinding.FragmentHomeScreenBinding
import com.celzero.bravedns.databinding.ItemHomeFirewallRulesPageBinding
import com.celzero.bravedns.databinding.ViewHomeLogsActivityBinding
import com.celzero.bravedns.databinding.ViewHomeLogsAppsBinding
import com.celzero.bravedns.databinding.ViewHomeLogsTrafficBinding
import com.celzero.bravedns.net.doh.Transaction
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.rpnproxy.RpnProxyManager.AUTO_SERVER_ID
import com.celzero.bravedns.scheduler.WorkScheduler
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.service.LogActivityAggregator
import com.celzero.bravedns.service.LogActivityState
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.TrafficPulseState
import com.celzero.bravedns.service.TrafficStatsAggregator
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.service.WireguardManager.WG_UPTIME_THRESHOLD
import com.celzero.bravedns.ui.activity.AlertsActivity
import com.celzero.bravedns.ui.activity.AppInfoActivity
import com.celzero.bravedns.ui.activity.AppListActivity
import com.celzero.bravedns.ui.activity.ConfigureRethinkBasicActivity
import com.celzero.bravedns.ui.activity.ConfigureRethinkBasicActivity.Companion.RETHINK_BLOCKLIST_NAME
import com.celzero.bravedns.ui.activity.ConfigureRethinkBasicActivity.Companion.RETHINK_BLOCKLIST_URL
import com.celzero.bravedns.ui.activity.CustomRulesActivity
import com.celzero.bravedns.ui.activity.DnsDetailActivity
import com.celzero.bravedns.ui.activity.FirewallActivity
import com.celzero.bravedns.ui.activity.FragmentHostActivity
import com.celzero.bravedns.ui.activity.NetworkLogsActivity
import com.celzero.bravedns.ui.activity.PauseActivity
import com.celzero.bravedns.ui.activity.ProxySettingsActivity
import com.celzero.bravedns.ui.activity.UniversalFirewallSettingsActivity
import com.celzero.bravedns.ui.activity.WgMainActivity
import com.celzero.bravedns.ui.bottomsheet.FirewallAssistBottomSheet
import com.celzero.bravedns.ui.bottomsheet.HomeScreenSettingBottomSheet
import com.celzero.bravedns.ui.bottomsheet.LogActivityIntervalBottomSheet
import com.celzero.bravedns.ui.custom.ACTIVITY_HEATMAP_SLOTS
import com.celzero.bravedns.ui.custom.AppHistogramView
import com.celzero.bravedns.ui.custom.TrafficSplineView
import com.celzero.bravedns.ui.custom.computeActivityIntensityLevel
import com.celzero.bravedns.ui.custom.formatCompactRate
import com.celzero.bravedns.ui.custom.formatCompactRateRange
import com.celzero.bravedns.ui.custom.summarizeQuantileRates
import com.celzero.bravedns.ui.tour.GuidedTourManager
import com.celzero.bravedns.ui.tour.TourOverlayController
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Constants.Companion.INIT_TIME_MS
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.NotificationActionType
import com.celzero.bravedns.util.RotatingBorderDrawable
import com.celzero.bravedns.util.SnackbarHelper.capitalizeWords
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.UIUtils.htmlToSpannedText
import com.celzero.bravedns.util.UIUtils.openAppInfo
import com.celzero.bravedns.util.UIUtils.openNetworkSettings
import com.celzero.bravedns.util.UIUtils.openVpnProfile
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.convertLongToTime
import com.celzero.bravedns.util.Utilities.delay
import com.celzero.bravedns.util.Utilities.getPrivateDnsMode
import com.celzero.bravedns.util.Utilities.isAtleast37
import com.celzero.bravedns.util.Utilities.isAtleastN
import com.celzero.bravedns.util.Utilities.isAtleastP
import com.celzero.bravedns.util.Utilities.isAtleastR
import com.celzero.bravedns.util.Utilities.isOtherVpnHasAlwaysOn
import com.celzero.bravedns.util.Utilities.isPrivateDnsActive
import com.celzero.bravedns.util.Utilities.showToastUiCentered
import com.celzero.firestack.backend.Backend
import com.facebook.shimmer.Shimmer
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.waseemsabir.betterypermissionhelper.BatteryPermissionHelper
import dev.androidbroadcast.vbpd.viewBinding
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import java.util.Locale
import java.util.Locale.getDefault
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

class HomeScreenFragment : Fragment(R.layout.fragment_home_screen) {
    private val b by viewBinding(FragmentHomeScreenBinding::bind)

    private val persistentState by inject<PersistentState>()
    private val appConfig by inject<AppConfig>()
    private val workScheduler by inject<WorkScheduler>()
    private val eventLogger by inject<EventLogger>()
    private val activityAggregator by inject<LogActivityAggregator>()
    private val trafficStatsAggregator by inject<TrafficStatsAggregator>()
    private val connectionTrackerRepository by inject<ConnectionTrackerRepository>()
    private val dnsLogRepository by inject<DnsLogRepository>()
    private val appInfoRepository by inject<AppInfoRepository>()

    private var isVpnActivated: Boolean = false

    // Rotating gradient border on the start button; runs only while the VPN
    // is stopped to draw attention to the call-to-action. Cleared in
    // onPause() and onDestroyView().
    private var rotationAnimator: ValueAnimator? = null

    // Active-state presentation captured once per view (in px / drawable)
    // before any state-dependent styling runs, so low-emphasis inactive
    // styling can be restored exactly on re-activation.
    private var appsHeadlineSizePx: Float = 0f

    // presentation state for the blocked/allowed activity grid; toggling this
    // only re-renders from the cached aggregate, it never queries the database
    private var displayMode: ActivityDisplayMode = ActivityDisplayMode.ALLOWED
    // last state emitted by LogActivityAggregator; kept so the toggle can
    // re-render without waiting for a new emission
    private var lastActivityState: LogActivityState? = null
    // intensity levels of the last rendered activity wall, and the display
    // mode it was rendered for; used to skip submitting identical snapshots
    // to the heatmap view
    private var lastGridSignature: IntArray? = null
    private var lastGridSignatureMode: ActivityDisplayMode? = null

    // pre-inflated pages of the logs card pager; created once per view,
    // (re)attached by LogsPagesAdapter on bind, and cleared in onDestroyView()
    private var _logsPage: ViewHomeLogsActivityBinding? = null
    private var _topAppsPage: ViewHomeLogsAppsBinding? = null
    private var _trafficPage: ViewHomeLogsTrafficBinding? = null
    private val logsPage get() = _logsPage!!
    private val topAppsPage get() = _topAppsPage!!
    private val trafficPage get() = _trafficPage!!

    private fun isLogsPagerInitialized(): Boolean =
        _logsPage != null && _topAppsPage != null && _trafficPage != null

    // top-apps histogram state: blocked mode re-ranks by blocked attempts
    // (dns-log + connection-tracker rows), allowed mode by total data usage
    // (connection-tracker rows only)
    private var topAppsBlockedMode = false
    private var topAppsEntries: List<AppHistogramView.Entry> = emptyList()
    private var topAppsRequestGen = 0
    private var lastTopAppsFetchAt = 0L

    // page-change callback kept so it can be unregistered in onDestroyView()
    private var logsPagerCallback: ViewPager2.OnPageChangeCallback? = null

    // scheduled fade-out of the logs-card page dots; cancelled/restarted on
    // every page selection and in onDestroyView()
    private var logsDotsHideJob: Job? = null

    // page-change callback for the swipeable rules card; unregistered in
    // onDestroyView() for the same reason as [logsPagerCallback]
    private var rulesPagerCallback: ViewPager2.OnPageChangeCallback? = null

    // whether the logs card is showing its live content (VPN on + logging
    // on); drives the dots visibility alongside the brave mode
    private var logsCardActive = false

    // pending revert of the header back to window totals after a bar tap
    private var topAppsHeaderRevertJob: Job? = null

    // latest published traffic snapshot + pending revert after a wave tap
    private var lastTrafficPulseState: TrafficPulseState? = null
    private var trafficInspectRevertJob: Job? = null
    private var trafficLiveRefreshJob: Job? = null
    private var trafficLiveRefreshForVpn = false

    // swipeable rules card: one page per universal rule type (firewall, IP,
    // domain); counts are pushed in by the rule-count LiveData observers
    private val rulesPagesAdapter by lazy {
        FirewallRulesPagesAdapter(
            listOf(
                getString(R.string.hsf_rules_univ_label),
                getString(R.string.hsf_rules_ip_label),
                getString(R.string.hsf_rules_dom_label)
            )
        )
    }

    private lateinit var themeNames: Array<String>
    private lateinit var startForResult: ActivityResultLauncher<Intent>
    private lateinit var notificationPermissionResult: ActivityResultLauncher<String>
    private lateinit var localNetworkPermissionResult: ActivityResultLauncher<String>

    private val batteryPermissionHelper = BatteryPermissionHelper.getInstance()

    private val appRulesMutex = Mutex()
    private val rethinkUid = android.os.Process.myUid()
    @Volatile
    private var canRethinkBlockItself: Boolean = false

    companion object {
        private const val TAG = "HSFragment"
        private const val MAX_RULE_BADGE_CHARS = 3

        // swipeable rules card page indices
        private const val RULES_PAGE_UNIVERSAL = 0
        private const val RULES_PAGE_IP = 1
        private const val RULES_PAGE_DOMAIN = 2

        // animated border ring around the start button (VPN-off call-to-action)
        private const val BORDER_STROKE_WIDTH_DP = 2.5f
        // duration of one full 360° sweep of the rainbow hue wheel
        private const val BORDER_HUE_CYCLE_MS = 3000L
        // duration of one full ring turn; rotation runs at this constant pace
        // for the lifetime of the animation (no fast/slow phases)
        private const val BORDER_ROTATION_MS = 4000L

        // UI interaction delays (milliseconds)
        private const val UI_DELAY_MS = 500L

        // Proxy / dns resolver status polling delays (milliseconds).
        // The next poll is delayed by however long the previous status check took, clamped
        // to this range. If the library is slow (e.g. 6 s for a far-away server) we back
        // off to the same duration so we never have overlapping in-flight requests, but we
        // cap at MAX so the card never goes stale for too long.
        private const val MIN_POLL_DELAY_MS = 5000L
        private const val MAX_PROXY_POLL_DELAY_MS = 10_000L
        private const val TEXT_FADE_DURATION_MS = 150L
        private const val UPTIME_REFRESH_INTERVAL_MS = 60_000L
        private const val ASSIST_WIDGET_REFRESH_MIN_INTERVAL_MS = 5_000L

        // Byte conversion constants (KB, MB, GB, TB)
        private const val BYTES_PER_KB = 1024.0
        private const val BYTES_PER_MB = 1024.0 * 1024.0
        private const val BYTES_PER_GB = 1024.0 * 1024.0 * 1024.0
        private const val BYTES_PER_TB = 1024.0 * 1024.0 * 1024.0 * 1024.0

        // Byte conversion thresholds (Long)
        private const val KB_THRESHOLD = 1024L
        private const val MB_THRESHOLD = 1024L * 1024L
        private const val GB_THRESHOLD = 1024L * 1024L * 1024L
        private const val TB_THRESHOLD = 1024L * 1024L * 1024L * 1024L

        // Shimmer animation constants
        private const val SHIMMER_DURATION_MS = 2000L
        private const val SHIMMER_BASE_ALPHA = 0.85f
        private const val SHIMMER_DROP_OFF = 1f
        private const val SHIMMER_HIGHLIGHT_ALPHA = 0.35f

        // Inactive-state emphasis: card headlines shrink and dim when their
        // feature is off, so "off" hints never compete with live status values
        private const val INACTIVE_TEXT_SCALE = 0.6f
        private const val INACTIVE_ELEMENT_ALPHA = 0.45f

        // Monochrome proxy-health scheme (non-RPN proxies): one neutral hue
        // with stepped alpha per state — active stays fully opaque, idle and
        // failing fade out so visual weight tracks importance.
        private const val MONO_IDLE_ALPHA = 153    // 0.6
        private const val MONO_FAILING_ALPHA = 89  // 0.35

        // The "Stopped" slot always renders as a dimmed neutral (it is not a
        // health signal — it only flags that the RPN itself is not routing)
        private const val STOPPED_ALPHA = 89       // 0.35

        // Blocklist-count suffix on the DNS card: rendered smaller and lighter
        // than the resolver name so it never competes with it
        private const val BLOCKLIST_COUNT_SUFFIX_SCALE = 0.8f
        private const val BLOCKLIST_COUNT_SUFFIX_ALPHA = 153  // 0.6

        // alpha of the unselected allowed/blocked header block; the block
        // matching the active toggle mode renders at full opacity
        private const val LOGS_HEADER_UNSELECTED_ALPHA = 0.58f

        // top-apps histogram page of the logs card
        private const val TOP_APPS_COUNT = 20
        // re-querying on every swipe-to-page would hammer the log databases;
        // this throttle keeps page switches cheap while the data stays fresh
        private const val TOP_APPS_REFRESH_MIN_INTERVAL_MS = 15_000L

        // page-dot indicator: unselected dots render dimmed; the selected dot
        // fills to full opacity
        private const val DOT_UNSELECTED_ALPHA = 0.35f

        // how long the logs-card page dots stay visible before auto-hiding;
        // every page selection restarts the dwell
        private const val LOGS_DOTS_VISIBLE_MS = 3000L

        // how long a tapped app's values stay in the header before reverting
        // to the window totals
        private const val TOP_APPS_HEADER_REVERT_MS = 5_000L
        private const val LEGEND_ICON_SIZE_RATIO = 1.05f
        private const val TRAFFIC_BUCKET_TIME_TEMPLATE = "HH:mm"

        // in-memory logs-card view state: survives fragment/view recreation
        // (navigation, tab switches, config changes) until the process is
        // killed; deliberately not persisted to disk
        private var savedLogsPagePosition = 0
        private var savedTopAppsBlockedMode = false
        private var savedLogsDisplayMode = ActivityDisplayMode.ALLOWED
    }

    enum class ScreenType {
        DNS,
        FIREWALL,
        LOGS,
        RULES,
        PROXY,
        ALERTS,
        RETHINK,
        PROXY_WIREGUARD
    }

    // which counter drives the activity grid's cell intensity
    enum class ActivityDisplayMode {
        BLOCKED,
        ALLOWED
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        registerForActivityResult()
    }

    @SuppressLint("ClickableViewAccessibility") // requires for grid coordinates touch
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        Logger.v(LOG_TAG_UI, "$TAG: init view in home screen fragment")
        initializeValues()
        setupLogsPager()
        initializeClickListeners()
        isVpnActivated = VpnController.state().activationRequested
        captureActiveEmphasis()
        updateMainButtonUi()
        updateCardsUi()
        updateLogsToggleUi(savedLogsDisplayMode == ActivityDisplayMode.BLOCKED)
        observeLogActivity()
        observeTrafficPulse()
        parentFragmentManager.setFragmentResultListener(
            FirewallAssistBottomSheet.RESULT_KEY,
            viewLifecycleOwner
        ) { _, _ ->
            if (!isAdded || view == null) return@setFragmentResultListener
            syncDnsStatus()
            enableLogsCardIfNeeded()
            refreshFirewallAssistWidget(force = true)
        }
        // the activity wall is reconciled with the databases when
        // BraveVPNService is created, not on every home-screen resume
        syncDnsStatus()
        observeVpnState()
        //observeSponsorState()
        scheduleTourIfNeeded()
    }

    private fun initializeValues() {
        if (Utilities.isAlphaBuild()) {
            b.fhsTitleRethink.setText(R.string.app_name_alpha)
            b.fhsTitleRethink.isAllCaps = false
        }
        themeNames =
            arrayOf(
                getString(R.string.settings_theme_dialog_themes_1),
                getString(R.string.settings_theme_dialog_themes_2),
                getString(R.string.settings_theme_dialog_themes_3),
                getString(R.string.settings_theme_dialog_themes_4)
            )

        appConfig.getBraveModeObservable().postValue(appConfig.getBraveMode().mode)
    }

    /**
     * Schedules the guided tour to start 100 ms after the layout settles.
     *
     * The short delay lets the home screen render its cards fully before the
     * overlay attaches, preventing any visual flash. If the tour has already
     * been completed at the current version, this is a no-op.
     */
    private fun scheduleTourIfNeeded() {
        if (!GuidedTourManager.shouldShowTour(persistentState)) return
        if (view == null) return
        delay(100L, viewLifecycleOwner.lifecycleScope) {
            val host = activity ?: return@delay
            if (
                !isAdded ||
                isDetached ||
                view == null ||
                !viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) {
                return@delay
            }
            try {
                TourOverlayController(
                    activity   = host,
                    steps      = GuidedTourManager.homeScreenSteps(),
                    onComplete = {
                        GuidedTourManager.markCompleted(persistentState)
                        Logger.v(LOG_TAG_UI, "$TAG: guided tour completed")
                    },
                ).start()
            } catch (e: Exception) {
                Logger.e(LOG_TAG_UI, "$TAG: failed to start guided tour: ${e.message}", e)
            }
        }
    }

    private fun initializeClickListeners() {
        setupFirewallRulesCard()

        b.fhsCardAppsCv.setOnClickListener {
            Logger.v(LOG_TAG_UI, "$TAG: click event on apps card")
            startAppsActivity()
            logEvent(
                EventType.UI_NAVIGATION,
                "HomeScreen: Apps card clicked",
                "Navigating to AppListActivity from HomeScreenFragment"
            )
        }

        b.fhsCardDnsLl.setOnClickListener {
            Logger.v(LOG_TAG_UI, "$TAG: click event on dns card")
            startDnsActivity(DnsDetailActivity.Tabs.CONFIGURE.screen)
            logEvent(
                EventType.UI_NAVIGATION,
                "HomeScreen: DNS card clicked",
                "Navigating to DnsDetailActivity from HomeScreenFragment"
            )
        }

        b.fhsCardAssistLl.setOnClickListener {
            Logger.v(LOG_TAG_UI, "$TAG: click event on firewall assist card")
            b.fhsCardAssistLl.isEnabled = false
            openFirewallAssistBottomSheet()
            delay(TimeUnit.MILLISECONDS.toMillis(UI_DELAY_MS), viewLifecycleOwner.lifecycleScope) {
                if (isAdded && view != null) {
                    b.fhsCardAssistLl.isEnabled = true
                }
            }
            logEvent(
                EventType.UI_NAVIGATION,
                "HomeScreen: Firewall Assist card clicked",
                "Opening FirewallAssistBottomSheet from HomeScreenFragment"
            )
        }

        b.homeFragmentBottomSheetIcon.setOnClickListener {
            Logger.v(LOG_TAG_UI, "$TAG: click event on bottom sheet icon")
            b.homeFragmentBottomSheetIcon.isEnabled = false
            openBottomSheet()
            delay(TimeUnit.MILLISECONDS.toMillis(UI_DELAY_MS), viewLifecycleOwner.lifecycleScope) {
                b.homeFragmentBottomSheetIcon.isEnabled = true
            }
            logEvent(
                EventType.UI_NAVIGATION,
                "HomeScreen: Bottom sheet icon clicked",
                "Opening HomeScreen settings bottom sheet from HomeScreenFragment"
            )
        }

        b.homeFragmentPauseIcon.setOnClickListener {
            Logger.v(LOG_TAG_UI, "$TAG: click event on pause icon")
            handlePause()
            logEvent(
                EventType.UI_NAVIGATION,
                "HomeScreen: Pause icon clicked",
                "Opening PauseActivity from HomeScreenFragment"
            )
        }

        b.fhsDnsOnOffBtn.setOnClickListener {
            Logger.v(LOG_TAG_UI, "$TAG: click event on main button")
            handleMainScreenBtnClickEvent()
            delay(TimeUnit.MILLISECONDS.toMillis(UI_DELAY_MS), viewLifecycleOwner.lifecycleScope) {
                if (isAdded) {
                    b.homeFragmentBottomSheetIcon.isEnabled = true
                }
            }
            logEvent(
                EventType.UI_TOGGLE,
                "HomeScreen: Main DNS On/Off button clicked",
                "Toggling VPN state from HomeScreenFragment"
            )
        }

        appConfig.getBraveModeObservable().observe(viewLifecycleOwner) {
            Logger.v(LOG_TAG_UI, "$TAG: brave mode changed to $it")
            updateCardsUi()
            syncDnsStatus()
            // the top-apps page is firewall-only; rebuild the pager pages so
            // DNS-only mode shows a single (activity wall) page
            refreshLogsPagerMode()
            refreshFirewallAssistWidget(force = true)
        }

        b.fhsCardLogsLl.setOnClickListener { openNetworkLogs() }

        logsPage.fhsLogsToggleGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val isBlocked = checkedIds.contains(R.id.fhs_logs_blocked_chip)
            toggleLogsView(if (isBlocked) ActivityDisplayMode.BLOCKED else ActivityDisplayMode.ALLOWED)
        }

        b.fhsLogsEnableChip.setOnClickListener {
            Logger.v(LOG_TAG_UI, "$TAG: enable logs chip clicked")
            persistentState.logsEnabled = true
            if (isVpnActivated) {
                // preference stored and vpn running: bring the full card back
                observeLogsCount()
            } else {
                // vpn is off: the preference is stored, but the card stays in
                // its disabled state, now without the enable chip
                disableLogsCard()
            }
            refreshFirewallAssistWidget(force = true)
        }

        b.fhsCardProxyLl.setOnClickListener {
            Logger.v(LOG_TAG_UI, "$TAG: click event on proxy card")
            // RPN-owned cards (active or stopped-but-purchased) land on RPN
            // server selection unless another proxy is also active, in which
            // case the tap opens the combined proxy settings screen.
            val isRpnOwned = RpnProxyManager.isRpnActive() ||
                RpnProxyManager.hasValidSubscription() ||
                RpnProxyManager.hasExpiredSubscription()
            val isOtherProxyOn =
                appConfig.isCustomSocks5Enabled() ||
                    appConfig.isCustomHttpProxyEnabled() ||
                    appConfig.isOrbotProxyEnabled()
            when {
                isRpnOwned && (appConfig.isWireGuardEnabled() || isOtherProxyOn) ->
                    startActivity(ScreenType.PROXY)
                isRpnOwned -> openRpnServerSelection()
                // with only WireGuard on, jump straight to WireGuard; otherwise open combined screen
                appConfig.isWireGuardEnabled() && !isOtherProxyOn ->
                    startActivity(ScreenType.PROXY_WIREGUARD)
                else -> startActivity(ScreenType.PROXY)
            }
            logEvent(
                EventType.UI_NAVIGATION,
                "HomeScreen: Proxy card clicked",
                "Navigating to rpn: ${RpnProxyManager.isRpnActive()}, wg: ${appConfig.isWireGuardEnabled()}  from HomeScreenFragment"
            )
        }

        b.fhsProtectionLevelTxt.setOnClickListener {
            openRethinkAppInfoIfNeeded()
        }

        // comment out the below code to disable the alerts card (v0.5.5b)
        // b.fhsCardAlertsLl.setOnClickListener { startActivity(ScreenType.ALERTS) }
    }

    private fun openRethinkAppInfoIfNeeded() {
        if (canRethinkBlockItself) {
            val intent = Intent(context, AppInfoActivity::class.java)
            intent.putExtra(AppInfoActivity.INTENT_UID, rethinkUid)
            startActivity(intent)
        } else {
            // no-op
        }
    }

    private fun openRpnDashboardScreen() {
        val args = Bundle().apply { putString("ARG_KEY", "Launch_Rethink_Support_Dashboard") }
        startActivity(
            FragmentHostActivity.createIntent(
                context = requireContext(),
                fragmentClass = RethinkPlusDashboardFragment::class.java,
                args = args
            )
        )
    }

    /**
     * Opens the RPN server-selection screen directly, bypassing
     * [ProxySettingsActivity]. Used when the proxy card is tapped while RPN
     * is active.
     */
    private fun openRpnServerSelection() {
        startActivity(
            FragmentHostActivity.createIntent(
                context = requireContext(),
                fragmentClass = ServerSelectionFragment::class.java
            )
        )
    }

    private fun logEvent(type: EventType, msg: String, details: String) {
        io {
            eventLogger.log(type, Severity.LOW, msg, EventSource.UI, true, details)
        }
    }

    private fun handlePause() {
        if (!VpnController.hasTunnel()) {
            showToastUiCentered(
                requireContext(),
                requireContext().getString(R.string.hsf_pause_vpn_failure),
                Toast.LENGTH_SHORT
            )
            return
        }

        VpnController.pauseApp()
        persistentState.notificationActionType = NotificationActionType.PAUSE_STOP.action
        openPauseActivity()
    }

    private fun openPauseActivity() {
        val intent = Intent()
        intent.setClass(requireContext(), PauseActivity::class.java)
        startActivity(intent)
        requireActivity().finish()
    }

    private fun updateCardsUi() {
        if (isVpnActivated) {
            showActiveCards()
        } else {
            showDisabledCards()
        }
    }

    private fun observeVpnState() {
        persistentState.vpnEnabledLiveData.observe(viewLifecycleOwner) {
            isVpnActivated = it
            updateMainButtonUi()
            updateCardsUi()
            syncDnsStatus()
            handleRethinkAppStatus()
            handleShimmer()
            startUptimeRefresh()
            syncTrafficLiveRefresh()
            refreshFirewallAssistWidget(force = true)
        }

        VpnController.connectionStatus.observe(viewLifecycleOwner) {
            // No need to handle states in Home screen fragment for pause state
            if (VpnController.isAppPaused()) return@observe

            syncDnsStatus()
            handleShimmer()
        }
    }

    /**
     * Captures active-state typography and the button's Material background
     * once per view, before any state-dependent styling is applied.
     */
    private fun captureActiveEmphasis() {
        appsHeadlineSizePx = b.fhsCardAllowedApps.textSize
    }

    /**
     * Reflects the VPN running/stopped state on the start/stop button.
     *
     * Uses MaterialButton's native tint + stroke (instead of swapping the
     * background drawable) so the button never enters MaterialButton's
     * "background overwritten" state — which would otherwise drop the tint and
     * desync the visible state from [isVpnActivated]. The started (running)
     * look (surface fill + outline border) matches [R.drawable.rectangle_border_background];
     * the stopped state uses the accent color for a high-visibility call-to-action.
     */
    private fun updateMainButtonUi() {
        val ctx = context ?: return
        val btn = b.fhsDnsOnOffBtn
        if (isVpnActivated) {
            // Running: quiet surface tone with an outline border; both colors
            // come from the active theme so light/dark variants stay legible
            // uppercased here: textAllCaps from XML is not reliably applied to
            // programmatically-set MaterialButton text
            btn.text = getString(R.string.hsf_stop_btn_state).uppercase()
            btn.strokeWidth = (1f * resources.displayMetrics.density).toInt()
            btn.strokeColor = ColorStateList.valueOf(UIUtils.fetchColor(ctx, R.attr.colorOutline))
            btn.backgroundTintList =
                ColorStateList.valueOf(UIUtils.fetchColor(ctx, R.attr.background))
            btn.setTextColor(UIUtils.fetchColor(ctx, R.attr.primaryTextColor))
            stopBorderAnimation()
        } else {
            // Stopped: accent-filled, high-visibility call-to-action
            btn.text = getString(R.string.hsf_start_btn_state).uppercase()
            btn.strokeWidth = 0
            // resolve accentGood from the theme attribute (not the fixed color)
            // so the accent tracks the active theme
            btn.backgroundTintList =
                ColorStateList.valueOf(UIUtils.fetchColor(ctx, R.attr.accentGood))
            btn.setTextColor(UIUtils.fetchColor(ctx, R.attr.invertedPrimaryTextColor))
            startBorderAnimation()
        }
    }

    /**
     * Animates a thin ring around the start button. Runs only while the VPN is
     * stopped to draw attention to the call-to-action. The ring is a stroke-only
     * pill drawable whose sweep-gradient highlight rotates via its shader
     * matrix, so only the border moves — never the shape.
     *
     * The highlight traverses the entire hue wheel at a constant rate,
     * producing a rainbow cycle; it starts from the hue opposite the button's
     * fill color (accentGood) so the first frame always contrasts. The ring
     * itself rotates at one fixed speed for the animation's lifetime — there
     * are no fast or slow phases.
     */
    private fun startBorderAnimation() {
        val ctx = context ?: return
        val root = view
        if (root == null || !root.isShown) return
        val borderView = b.fhsAnimatedBorderView
        borderView.isVisible = true

        val drawable =
            borderView.background as? RotatingBorderDrawable
                ?: RotatingBorderDrawable().also {
                    it.configure(
                        UIUtils.fetchColor(ctx, R.attr.invertedPrimaryTextColor),
                        BORDER_STROKE_WIDTH_DP * resources.displayMetrics.density,
                        rainbow = true
                    )
                    borderView.background = it
                }

        if (rotationAnimator?.isRunning == true) return
        // rainbow starts opposite the fill color so the first frame contrasts
        val hsv = FloatArray(3)
        Color.colorToHSV(UIUtils.fetchColor(ctx, R.attr.accentGood), hsv)
        val contrastHue = (hsv[0] + 180f) % 360f
        val startElapsedMs = SystemClock.elapsedRealtime()
        // the animator itself is only a frame tick; hue and rotation are both
        // derived from elapsed time so they stay in sync without drift
        rotationAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = BORDER_HUE_CYCLE_MS
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val elapsed = SystemClock.elapsedRealtime() - startElapsedMs
                // linear sweep across the full hue wheel per cycle
                val frac =
                    (elapsed % BORDER_HUE_CYCLE_MS).toFloat() / BORDER_HUE_CYCLE_MS
                // single combined update: one color-table/shader rebuild and
                // one invalidation per frame instead of one per property
                // (negated so the highlight travels counterclockwise)
                drawable.setHighlightHueAndRotation(
                    contrastHue + frac * 360f,
                    -borderRotationFor(elapsed)
                )
            }
            start()
        }
        Logger.v(LOG_TAG_UI, "$TAG: start button border animation started")
    }

    /**
     * Ring rotation for a given elapsed time: one turn per [BORDER_ROTATION_MS],
     * at a constant pace for the animation's lifetime.
     */
    private fun borderRotationFor(elapsedMs: Long): Float =
        (elapsedMs.toFloat() / BORDER_ROTATION_MS) * 360f

    private fun stopBorderAnimation() {
        rotationAnimator?.cancel()
        rotationAnimator = null
        b.fhsAnimatedBorderView.isVisible = false
    }

    private fun showDisabledCards() {
        disableFirewallCard()
        disabledDnsCard()
        disableAppsCard()
        disableProxyCard()
        disableLogsCard(animateTransition = false)
    }

    private fun showActiveCards() {
        enableFirewallCardIfNeeded()
        enableDnsCardIfNeeded()
        enableAppsCardIfNeeded()
        enableProxyCardIfNeeded()
        enableLogsCardIfNeeded()
        // comment out the below code to disable the alerts card (v0.5.5b)
        // enableAlertsCardIfNeeded()
    }

    private fun enableFirewallCardIfNeeded() {
        if (appConfig.getBraveMode().isFirewallActive()) {
            b.fhsFirewallBadgesRow.alpha = 1f
            observeUniversalStates()
            observeCustomRulesCount()
        } else {
            disableFirewallCard()
            unobserveUniversalStates()
            unObserveCustomRulesCount()
        }
    }

    private fun enableAppsCardIfNeeded() {
        // apps screen can be accessible on all app modes.
        if (isVpnActivated) {
            observeAppStates()
        } else {
            disableAppsCard()
            unobserveAppStates()
        }
    }

    private fun enableDnsCardIfNeeded() {
        if (appConfig.getBraveMode().isDnsActive()) {
            observeDnsStates()
        } else {
            disabledDnsCard()
            unobserveDnsStates()
        }
    }

    private fun enableProxyCardIfNeeded() {
        Logger.vv(LOG_TAG_UI, "$TAG enableProxyCardIfNeeded")
        if (isVpnActivated && !appConfig.getBraveMode().isDnsMode()) {
            Logger.vv(LOG_TAG_UI, "$TAG enableProxyCardIfNeeded: isVpnActivated")
            // A purchased (but currently stopped) RPN keeps the card alive so
            // the health row can render the "Stopped" state instead of
            // collapsing the card to "proxy inactive".
            val isAnyProxyEnabled =
                appConfig.isProxyEnabled() ||
                    RpnProxyManager.isRpnActive() ||
                    RpnProxyManager.hasValidSubscription() ||
                    RpnProxyManager.hasExpiredSubscription()
            Logger.vv(LOG_TAG_UI, "$TAG enableProxyCardIfNeeded: isAnyProxyEnabled=$isAnyProxyEnabled")
            if (isAnyProxyEnabled) {
                showProxyActiveIndicator()
                observeProxyStates()
            } else {
                unobserveProxyStates()
                disableProxyCard()
            }
        } else {
            Logger.vv(LOG_TAG_UI, "$TAG enableProxyCardIfNeeded: isVpnActivated=$isVpnActivated")
            unobserveProxyStates()
            disableProxyCard()
        }
    }

    private fun enableLogsCardIfNeeded() {
        if (isVpnActivated && persistentState.logsEnabled) {
            observeLogsCount(animateTransition = false)
        } else {
            disableLogsCard(animateTransition = false)
        }
    }

    // comment out the below code to disable the alerts card (v0.5.5b)
    /* private fun enableAlertsCardIfNeeded() {
        if (isVpnActivated) {
            observeAlertsCount()
        } else {
            disableAlertsCard()
            unObserveAlertsCount()
        }
    }

    private fun disableAlertsCard() {
        b.fhsCardAlertsApps.text = getString(R.string.firewall_card_text_inactive)
        b.fhsCardAlertsApps.isSelected = true
    }

    private fun unObserveAlertsCount() {
        alertsViewModel.getBlockedAppsLogList().removeObservers(viewLifecycleOwner)
    }

    private fun observeAlertsCount() {
        alertsViewModel.getBlockedAppsLogList().observe(viewLifecycleOwner) {
            var message = ""
            it.forEach { apps ->
                if (it.indexOf(apps) > 2) return@forEach
                message += apps.appOrDnsName + ", "
            }
            if (message.isEmpty()) {
                b.fhsCardAlertsApps.text = "No alerts"
                b.fhsCardAlertsApps.isSelected = true
                return@observe
            }
            message = message.dropLastWhile { i -> i == ' ' }
            message = message.dropLastWhile { i -> i == ',' }
            b.fhsCardAlertsApps.text = "$message recently blocked"
            b.fhsCardAlertsApps.isSelected = true
        }
    } */
    private var proxyStateListenerJob: Job? = null
    private var dnsStateListenerJob: Job? = null
    // last sampled p50 latency (ms) of the active resolver, used by
    // renderDnsHeadline() whenever either latency or region updates
    private var lastDnsP50: Long? = null
    // last known DNS status
    private var lastDnsStatus: Int? = null
    // bumped on every updateUiWithDnsStates() invocation; on going blocklist
    // lookups compare against it so only the latest DNS selection result is
    // applied to fhsCardDnsConnectedDns
    @Volatile
    private var dnsBlocklistGeneration: Int = 0
    // Cache the distinctUntilChanged() LiveData so the same observer instance is reused and
    // unobserveProxyStates() can actually remove it. Without this, every call to
    // observeProxyStates() creates a NEW MediatorLiveData wrapper and registers a brand-new
    // observer – they accumulate silently and all fire together on the next state change.
    private var proxyStatusLiveData: androidx.lifecycle.LiveData<Int>? = null

    // Guard flag: prevents observeDnsStates() from registering duplicate observers on
    // connectedDns / regionLiveData across the multiple updateCardsUi() call sites within a
    // single view-lifecycle.  Reset in unobserveDnsStates() and onDestroyView().
    private var dnsObserverActive: Boolean = false

    private fun observeProxyStates() {
        Logger.vv(LOG_TAG_UI, "$TAG observeProxyStates")
            if (proxyStatusLiveData != null) {
            // Restart the job here if it is no longer active so the card stays live.
            if (proxyStateListenerJob?.isActive != true) {
                val lastStatus = proxyStatusLiveData!!.value
                Logger.vv(LOG_TAG_UI, "$TAG proxy state changed to $lastStatus")
                if (lastStatus != null) {
                    startProxyPollingForStatus(lastStatus)
                }
            }
            return
        } else {
            Logger.vv(LOG_TAG_UI, "$TAG observeProxyStates: first time")
        }
        proxyStatusLiveData = persistentState.getProxyStatus()
        Logger.vv(LOG_TAG_UI, "$TAG proxy state changed to ${proxyStatusLiveData?.value}")
        proxyStatusLiveData?.distinctUntilChanged()?.observe(viewLifecycleOwner) { resId ->
            Logger.vv(LOG_TAG_UI, "$TAG proxy state changed to $resId")
            startProxyPollingForStatus(resId)
        }
    }

    /**
     * Starts the health-row poll for the given persisted proxy status.
     * A status of `-1` means no proxy provider is configured; that still
     * shows a poll when RPN is purchased (but stopped) so the card can
     * render the RPN "Stopped" state, and only collapses to the compact
     * "proxy inactive" indicator when there is no RPN purchase.
     */
    private fun startProxyPollingForStatus(resId: Int) {
        if (resId != -1) {
            startProxyStatePolling(resId)
        } else if (view != null && isAdded) {
            if (RpnProxyManager.hasValidSubscription() || RpnProxyManager.hasExpiredSubscription()) {
                startProxyStatePolling(R.string.rpn_title)
            } else {
                showProxyInactive()
            }
        }
    }

    private fun startDnsStatePolling() {
        if (dnsStateListenerJob?.isActive == true) {
            Logger.vv(LOG_TAG_UI, "$TAG cancel prev dns state listener job")
            dnsStateListenerJob?.cancel()
            dnsStateListenerJob = null
        }
        dnsStateListenerJob = ui("dnsStates") {
            while (isAdded && view != null) {
                val checkStart = SystemClock.elapsedRealtime()
                updateUiWithDnsStatusPolled()
                if (!isAdded || view == null) break
                syncDnsStatus()
                val elapsed = SystemClock.elapsedRealtime() - checkStart
                val nextDelay = elapsed.coerceIn(MIN_POLL_DELAY_MS, MAX_PROXY_POLL_DELAY_MS)
                Logger.v(LOG_TAG_UI, "$TAG dns poll: check took ${elapsed}ms, next delay ${nextDelay}ms")
                kotlinx.coroutines.delay(nextDelay.milliseconds)
            }
            dnsStateListenerJob?.cancel()
        }
    }

    private suspend fun updateUiWithDnsStatusPolled() {
        if (view == null || !isAdded) {
            dnsStateListenerJob?.cancel()
            return
        }

        if (!isVpnActivated) {
            dnsStateListenerJob?.cancel()
            return
        }

        val id = getConnectedDnsId()
        val status = withContext(Dispatchers.IO) {
            VpnController.getDnsStatus(id)
        }
        // re-sample latency every poll; the one-shot sample taken in
        // observeDnsStates() usually runs before the tunnel is ready (-1) and
        // would otherwise keep the headline stuck on the fallback value
        val p50 = withContext(Dispatchers.IO) {
            VpnController.p50(id)
        }

        uiCtx {
            // keep the last valid sample; -1 just means "no data yet"
            if (p50 >= 0) {
                lastDnsP50 = p50
            }
            updateUiWithDnsStates(status)
        }
    }

    private fun getConnectedDnsId(): String {
        val preferredId = if (appConfig.isSystemDns()) {
            Backend.System
        } else if (appConfig.isSmartDnsEnabled()) {
            Backend.Plus
        } else {
            Backend.Preferred
        }

        return if (WireguardManager.oneWireGuardEnabled()) {
            val id = WireguardManager.getOneWireGuardProxyId()
            if (id == null) {
                preferredId
            } else {
                "${ProxyManager.ID_WG_BASE}${id}"
            }
        } else {
            preferredId
        }
    }

    /**
     * Cancels any in-flight polling job and starts a fresh one for the given [resId].
     * Extracted so both the LiveData observer and the resume-restart path share identical
     * logic and there is a single place to read/cancel/assign [proxyStateListenerJob].
     */
    private fun startProxyStatePolling(resId: Int) {
        if (proxyStateListenerJob?.isActive == true) {
            Logger.vv(LOG_TAG_UI, "$TAG cancel prev proxy state listener job")
            proxyStateListenerJob?.cancel()
            proxyStateListenerJob = null
        }
        proxyStateListenerJob = ui("proxyStates") {
            while (isAdded && view != null) {
                // updateUiWithProxyStates is now suspend: the while-loop awaits its
                // completion before the next delay, so no overlapping IO coroutines.
                val checkStart = SystemClock.elapsedRealtime()
                updateUiWithProxyStates(resId)
                val elapsed = SystemClock.elapsedRealtime() - checkStart
                // Adaptive delay: if the library status call was slow (e.g. 6 s for a
                // distant server), wait at least that long before the next check.
                // This prevents back-to-back in-flight requests while still staying
                // responsive when the service is fast. Capped at MAX_PROXY_POLL_DELAY_MS
                // so the card never goes stale for too long.
                val nextDelay = elapsed.coerceIn(MIN_POLL_DELAY_MS, MAX_PROXY_POLL_DELAY_MS)
                Logger.v(LOG_TAG_UI, "$TAG proxy poll: check took ${elapsed}ms, next delay ${nextDelay}ms")
                kotlinx.coroutines.delay(nextDelay.milliseconds)
            }
            proxyStateListenerJob?.cancel()
        }
    }

    // suspend so the while-loop in observeProxyStates awaits completion before the next delay,
    // and so withContext(IO) is a structured child of proxyStateListenerJob (cancellable).
    private suspend fun updateUiWithProxyStates(resId: Int) {
        // These checks run on the Main thread (called from ui("proxyStates") coroutine).
        if (view == null || !isAdded) {
            proxyStateListenerJob?.cancel()
            return
        }

        if (
            !viewLifecycleOwner
                .lifecycle
                .currentState
                .isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        ) {
            return
        }

        if (!isVpnActivated) {
            proxyStateListenerJob?.cancel()
            disableProxyCard()
            return
        }

        val isWg = appConfig.isWireGuardEnabled()
        val isSocks5 = appConfig.isCustomSocks5Enabled()
        val isHttp = appConfig.isCustomHttpProxyEnabled()
        val isOrbot = appConfig.isOrbotProxyEnabled()
        if (isWg || RpnProxyManager.isRpnActive() || isSocks5 || isHttp || isOrbot) {
            withContext(Dispatchers.IO) {
                if (view == null || !isAdded) return@withContext

                val proxies = if (isWg) WireguardManager.getActiveConfigs() else emptyList()
                val rpnProxies = if (RpnProxyManager.isRpnActive()) RpnProxyManager.getEnabledConfigs() else emptyList()
                var active = 0
                var failing = 0
                var idle = 0
                val now = System.currentTimeMillis()
                Logger.v(LOG_TAG_UI, "$TAG active proxies; wg: ${proxies.size}, rpn: ${rpnProxies.size}, s5: $isSocks5, http: $isHttp, orbot: $isOrbot")

                // If no proxies are configured yet while WireGuard/RPN is initializing, show checking
                if (proxies.isEmpty() && rpnProxies.isEmpty() && !isSocks5 && !isHttp && !isOrbot) {
                    val stoppedCount =
                        (if (isRpnStoppedEarly()) RpnProxyManager.getEnabledConfigs().size else 0) +
                            getStoppedWgCount()
                    uiCtx {
                        showProxyCardHeader()
                        b.fhsCardOtherProxyCount.setTextAnimated(getString(R.string.lbl_checking))
                        updateStoppedSlot(isStoppedSlotVisible())
                        b.fhsProxyStoppedCount.text = stoppedCount.toString()
                    }
                    return@withContext
                }

                proxies.forEach {
                    val proxyId = "${ProxyManager.ID_WG_BASE}${it.getId()}"
                    val triple = getProxyStatus(proxyId, now, active, failing, idle)
                    active = triple.first
                    failing = triple.second
                    idle = triple.third
                    Logger.v(LOG_TAG_UI, "$TAG wg proxy status: act: $active, fail: $failing, idle: $idle")
                }
                rpnProxies.forEach {
                    val proxyId = if (it.key.equals(AUTO_SERVER_ID, true)) Backend.RpnWin else Backend.RpnWin + it.key
                    val triple = getProxyStatus(proxyId, now, active, failing, idle)
                    active = triple.first
                    failing = triple.second
                    idle = triple.third
                    Logger.v(LOG_TAG_UI, "$TAG rpn proxy status: act: $active, fail: $failing, idle: $idle")
                }
                if (isSocks5) {
                    val triple = getProxyStatus(ProxyManager.ID_S5_BASE, now, active, failing, idle)
                    active = triple.first
                    failing = triple.second
                    idle = triple.third
                    Logger.v(LOG_TAG_UI, "$TAG socks5 proxy status: act: $active, fail: $failing, idle: $idle")
                }
                if (isHttp) {
                    val triple = getProxyStatus(ProxyManager.ID_HTTP_BASE, now, active, failing, idle)
                    active = triple.first
                    failing = triple.second
                    idle = triple.third
                    Logger.v(LOG_TAG_UI, "$TAG http proxy status: act: $active, fail: $failing, idle: $idle")
                }
                if (isOrbot) {
                    val triple = getProxyStatus(ProxyManager.ID_ORBOT_BASE, now, active, failing, idle)
                    active = triple.first
                    failing = triple.second
                    idle = triple.third
                    if (AppConfig.ProxyType.of(appConfig.getOrbotProxyType()).isProxyTypeHttpSocks5()) {
                        val dual = getProxyStatus(ProxyManager.ID_ORBOT_HTTP, now, active, failing, idle)
                        active = dual.first
                        failing = dual.second
                        idle = dual.third
                    }
                    Logger.v(LOG_TAG_UI, "$TAG orbot proxy status: act: $active, fail: $failing, idle: $idle")
                }

                // headline lists every kind of proxy that is on, e.g. "WireGuard / SOCKS5 / HTTP"
                val headlines = buildList {
                    if (rpnProxies.isNotEmpty()) add(getString(R.string.rpn_title))
                    if (proxies.isNotEmpty()) add(getString(R.string.lbl_wireguard))
                    if (isSocks5) add(getString(R.string.lbl_socks5))
                    if (isHttp) add(getString(R.string.lbl_http))
                    if (isOrbot) add(getString(R.string.orbot))
                }

                val isRpnStopped =
                    (RpnProxyManager.hasValidSubscription() || RpnProxyManager.hasExpiredSubscription()) &&
                        !RpnProxyManager.isRpnActive()
                val rpnStoppedCount = if (isRpnStopped) RpnProxyManager.getEnabledConfigs().size else 0
                val stoppedCount = getStoppedWgCount() + rpnStoppedCount

                uiCtx {
                    showProxyCardHeader()
                    // Colored scheme is reserved for RPN (also when RPN and
                    // other proxies are active together); non-RPN proxies render monochrome.
                    updateProxyHealthCounts(
                        active,
                        idle,
                        failing,
                        colored = rpnProxies.isNotEmpty(),
                        stopped = stoppedCount,
                        showStopped = isStoppedSlotVisible()
                    )
                    Logger.v(LOG_TAG_UI, "$TAG overall proxy status; wg: ${proxies.size}, active: $active, failing: $failing, idle: $idle")

                    if (active == 0 && idle == 0 && failing == 0 && (proxies.isNotEmpty() || rpnProxies.isNotEmpty())) {
                        Logger.w(LOG_TAG_UI, "$TAG proxy status empty but proxies exist, health row shows no state")
                    }

                    when {
                        headlines.size > 1 -> {
                            b.fhsCardOtherProxyCount.isSelected = true
                            b.fhsCardOtherProxyCount.setTextAnimated(headlines.joinToString(" / "))
                        }
                        headlines.size == 1 -> {
                            b.fhsCardOtherProxyCount.setTextAnimated(headlines.first())
                        }
                        resId != -1 -> {
                            b.fhsCardOtherProxyCount.setTextAnimated(getString(resId))
                        }
                    }
                }
            }
        } else {
            // For non-WireGuard proxies, show active if any proxy is enabled
            if (view == null || !isAdded) return

            if (appConfig.isProxyEnabled() || RpnProxyManager.isRpnActive()) {
                showProxyActiveIndicator()
            } else if (RpnProxyManager.hasValidSubscription() || RpnProxyManager.hasExpiredSubscription()) {
                // RPN purchased (or expired non-revoked) and not routing: render the RPN
                // "Stopped"/"Expired" state instead of collapsing the card to "proxy inactive"
                showRpnStopped()
                return
            } else {
                showProxyInactive()
                return
            }
            showProxyCardHeader()
            val headline =
                if (RpnProxyManager.isRpnActive() && !appConfig.isProxyEnabled()) {
                    getString(R.string.rpn_title)
                } else {
                    getString(resId)
                }
            b.fhsCardOtherProxyCount.setTextAnimated(headline)
        }
    }

    /**
     * Renders the RPN "Stopped" state on the proxy card: the headline reads
     * "RPN" and every selected RPN server is counted in the "Stopped" slot
     * while the live/idle/failing counts stay zero. Only reachable when a
     * valid RPN subscription exists but RPN is not routing.
     * Must be called off the Main thread (it fetches the selected servers).
     */
    private suspend fun showRpnStopped() {
        val isExpired = RpnProxyManager.hasExpiredSubscription()
        val stopped = withContext(Dispatchers.IO) {
            if (view == null || !isAdded) return@withContext 0
            RpnProxyManager.getEnabledConfigs().size
        }
        val headline = if (isExpired) {
            getString(
                R.string.two_argument_dot,
                getString(R.string.rpn_title),
                getString(R.string.lbl_expired)
            )
        } else {
            getString(R.string.rpn_title)
        }
        uiCtx {
            if (view == null || !isAdded) return@uiCtx

            showProxyCardHeader()
            b.fhsCardOtherProxyCount.alpha = 1f
            b.fhsCardOtherProxyCount.isSelected = true
            b.fhsCardOtherProxyCount.setTextAnimated(headline)
            updateProxyHealthCounts(
                active = 0,
                idle = 0,
                failing = 0,
                colored = true,
                stopped = stopped,
                showStopped = true
            )
        }
    }

    private suspend fun getProxyStatus(proxyId: String, now: Long, a: Int, f: Int, i: Int): Triple<Int, Int, Int> {
        var active = a
        var failing = f
        var idle = i
        Logger.vv(LOG_TAG_UI, "$TAG init stats check for $proxyId")

        // socks5, http, and orbot have neither per-proxy dns nor a wireguard handshake, so they
        // are judged by their status enum the same way rpn is
        val isRpn =
            proxyId.startsWith(Backend.RpnWin) ||
                proxyId == ProxyManager.ID_S5_BASE ||
                proxyId == ProxyManager.ID_HTTP_BASE ||
                proxyId == ProxyManager.ID_ORBOT_BASE ||
                proxyId == ProxyManager.ID_ORBOT_HTTP

        val stats = VpnController.getProxyStats(proxyId)
        val statusPair = VpnController.getProxyStatusById(proxyId)

        val status = UIUtils.ProxyStatus.entries.find { s -> s.id == statusPair.first }

        val dnsStats = if (!isRpn && isSplitDns()) {
            VpnController.getDnsStatus(proxyId)
        } else {
            null
        }

        // Handle paused state as idle (TPU is the pause status)
        if (status == UIUtils.ProxyStatus.TPU) {
            idle++
            return Triple(active, failing, idle)
        }

        // DNS error check (WireGuard only – dnsStats is null for RPN)
        if (dnsStats != null && isDnsError(dnsStats)) {
            failing++
            return Triple(active, failing, idle)
        }

        // Null stats: for WireGuard this is a genuine failure signal.
        // For RPN, the proxy entry might not yet be registered; treat as idle/waiting.
        if (stats == null) {
            if (isRpn) idle++ else failing++
            return Triple(active, failing, idle)
        }

        val lastOk = stats.lastOK
        val since = stats.since

        // since/lastOK uptime heuristic: only applied to WireGuard.
        // For RPN the status enum owns the failure decision.
        if (!isRpn && now - since > WG_UPTIME_THRESHOLD && lastOk == 0L) {
            failing++
            return Triple(active, failing, idle)
        }

        if (status != null) {
            when (status) {
                UIUtils.ProxyStatus.TOK -> {
                    if (isRpn || lastOk > 0L || now - since < WG_UPTIME_THRESHOLD) {
                        active++
                    } else {
                        failing++
                    }
                }
                UIUtils.ProxyStatus.TUP -> {
                    // Starting / connecting – count as active
                    active++
                }
                UIUtils.ProxyStatus.TZZ -> {
                    // Idle state.  For RPN, idle is a normal operational state; count it.
                    // For WireGuard, only count as idle if it ever had a successful handshake.
                    if (isRpn || lastOk > 0L || now - since < WG_UPTIME_THRESHOLD) {
                        idle++
                    } else {
                        failing++
                    }
                }
                // UIUtils.ProxyStatus.TPU handled above
                else -> {
                    // Explicitly bad states (TKO, END, TNT, unknown)
                    failing++
                }
            }
        } else {
            idle++
        }
        return Triple(active, failing, idle)
    }

    private fun isSplitDns(): Boolean {
        // by default, the split dns is enabled for android R and above, as we know the app
        // which sends dns queries
        if (isAtleastR()) return true

        return persistentState.splitDns
    }

    private fun isDnsError(statusId: Int?): Boolean {
        if (statusId == null) return true

        val s = Transaction.Status.fromId(statusId)
        return s == Transaction.Status.BAD_QUERY || s == Transaction.Status.BAD_RESPONSE || s == Transaction.Status.NO_RESPONSE || s == Transaction.Status.SEND_FAIL || s == Transaction.Status.CLIENT_ERROR || s == Transaction.Status.INTERNAL_ERROR || s == Transaction.Status.TRANSPORT_ERROR
    }


    private fun unobserveProxyStates() {
        // Must remove from the distinctUntilChanged() wrapper we registered on, not from the
        // raw getProxyStatus() LiveData. Previously this called removeObservers() on the wrong
        // LiveData instance, leaving ghost observers that accumulated across calls.
        proxyStatusLiveData?.removeObservers(viewLifecycleOwner)
        proxyStatusLiveData = null
        proxyStateListenerJob?.cancel()
        proxyStateListenerJob = null
    }

    private fun disableLogsCard(animateTransition: Boolean = true) {
        if (view == null || !isAdded || !isLogsPagerInitialized()) return

        stopTrafficLiveRefresh()

        logsPage.fhsCardAllowedLogsCount.visibility = View.GONE
        logsPage.fhsCardAllowedLogsLabel.text = getString(R.string.lbl_disabled)
        logsPage.fhsCardBlockedLogsCount.visibility = View.GONE
        logsPage.fhsCardBlockedLogsLabel.visibility = View.GONE
        logsPage.fhsLogsAllowedDot.visibility = View.GONE
        logsPage.fhsLogsBlockedDot.visibility = View.GONE
        // heatmap (grid + its hour axis) carries no data when logging is off
        logsPage.fhsLogsHourAxis.visibility = View.GONE
        logsPage.fhsLogsGrid.visibility = View.GONE
        // allowed/blocked chips only make sense on an active card; when the
        // logging preference is off they give way to an inline enable chip
        logsPage.fhsLogsToggleGroup.visibility = View.GONE
        // collapse the pager, but keep a hint so the card never reads as
        // empty; the transition animates the collapse smoothly
        animateLogsCardTransition(animateTransition)
        logsCardActive = false
        b.fhsLogsPager.visibility = View.GONE
        updateLogsDotsVisibility()
        val showDisabledPrompt = isVpnActivated && !persistentState.logsEnabled
        b.fhsCardLogsLl.visibility = if (showDisabledPrompt) View.VISIBLE else View.GONE
        b.fhsLogsDisabledRow.visibility = if (showDisabledPrompt) View.VISIBLE else View.GONE
        if (showDisabledPrompt) {
            b.fhsLogsDisabledTxt.text = getString(R.string.logs_card_disabled_logs_hint)
        }
        b.fhsLogsEnableChip.visibility =
            if (showDisabledPrompt) View.VISIBLE else View.GONE
    }

    /**
     * Renders the compact, non-intrusive "proxy inactive" indicator: dimmed
     * headline, dimmed proxy icon, and the health legend hidden while no
     * proxy is running.
     */
    private fun showProxyInactive() {
        if (view == null || !isAdded) return

        Logger.w(LOG_TAG_UI, "$TAG proxy inactive, showing compact indicator")
        b.fhsCardOtherProxyCount.visibility = View.GONE
        b.fhsProxyHeaderSpace.visibility = View.GONE
        b.fhsProxyInactiveTxt.visibility = View.VISIBLE
        b.fhsProxyHealthContainer.isVisible = false
    }

    private fun showProxyCardHeader() {
        b.fhsProxyInactiveTxt.visibility = View.GONE
        b.fhsCardOtherProxyCount.visibility = View.VISIBLE
        b.fhsProxyHeaderSpace.visibility = View.VISIBLE
    }

    /** Restores the proxy card to full emphasis for a running proxy. */
    private fun showProxyActiveIndicator() {
        if (view == null || !isAdded) return

        showProxyCardHeader()
        b.fhsProxyHealthContainer.isVisible = true
        b.fhsCardOtherProxyCount.alpha = 1f
        // Provisional scheme until the proxy poll computes the exact one:
        // colored only when RPN is active, monochrome otherwise. The stopped
        // slot (RPN-only) shows with a provisional 0; the poll corrects both.
        val isRpnActive = RpnProxyManager.isRpnActive()
        applyProxyHealthColorScheme(isRpnActive)
        updateStoppedSlot(isStoppedSlotVisible())
        b.fhsProxyStoppedCount.text = "0"
    }

    /**
     * Applies the proxy-health row color scheme. RPN users get the semantic
     * accent colors (good/warning/bad); everyone else (WireGuard-only, plain
     * SOCKS5/HTTP proxies) gets a monochrome scheme where a single neutral
     * hue fades with importance: active is fully opaque, idle is dimmer, and
     * failing is the dimmest. When RPN and WireGuard are both active, the
     * colored scheme wins.
     * Must be called on Main.
     */
    private fun applyProxyHealthColorScheme(colored: Boolean) {
        if (view == null || !isAdded) return

        val ctx = requireContext()
        // The stopped slot tracks the RPN alone and carries no health
        // semantics, so it stays a dimmed neutral in both schemes.
        val stopped = ColorUtils.setAlphaComponent(
            UIUtils.fetchColor(ctx, R.attr.primaryLightColorText),
            STOPPED_ALPHA
        )
        b.fhsProxyBarStopped.setBackgroundColor(stopped)
        b.fhsProxyDotStopped.backgroundTintList = ColorStateList.valueOf(stopped)
        b.fhsProxyStoppedCount.setTextColor(stopped)
        if (colored) {
            val good = UIUtils.fetchColor(ctx, R.attr.accentGood)
            val warning = UIUtils.fetchColor(ctx, R.attr.accentWarning)
            val bad = UIUtils.fetchColor(ctx, R.attr.accentBad)
            b.fhsProxyBarActive.setBackgroundColor(good)
            b.fhsProxyBarIdle.setBackgroundColor(warning)
            b.fhsProxyBarFailing.setBackgroundColor(bad)
            b.fhsProxyDotActive.backgroundTintList = ColorStateList.valueOf(good)
            b.fhsProxyDotIdle.backgroundTintList = ColorStateList.valueOf(warning)
            b.fhsProxyDotFailing.backgroundTintList = ColorStateList.valueOf(bad)
            b.fhsProxyLiveCount.setTextColor(good)
            b.fhsProxyIdleCount.setTextColor(warning)
            b.fhsProxyFailingCount.setTextColor(bad)
        } else {
            // Monochrome: one neutral hue with stepped alpha so the row stays
            // readable without carrying good/warning/bad semantics. Active is
            // fully opaque; idle and failing fade out progressively.
            val hue = UIUtils.fetchColor(ctx, R.attr.primaryLightColorText)
            val active = hue
            val idle = ColorUtils.setAlphaComponent(hue, MONO_IDLE_ALPHA)
            val failing = ColorUtils.setAlphaComponent(hue, MONO_FAILING_ALPHA)
            b.fhsProxyBarActive.setBackgroundColor(active)
            b.fhsProxyBarIdle.setBackgroundColor(idle)
            b.fhsProxyBarFailing.setBackgroundColor(failing)
            b.fhsProxyDotActive.backgroundTintList = ColorStateList.valueOf(active)
            b.fhsProxyDotIdle.backgroundTintList = ColorStateList.valueOf(idle)
            b.fhsProxyDotFailing.backgroundTintList = ColorStateList.valueOf(failing)
            b.fhsProxyLiveCount.setTextColor(active)
            b.fhsProxyIdleCount.setTextColor(idle)
            b.fhsProxyFailingCount.setTextColor(failing)
        }
    }

    /**
     * Renders the per-state proxy counts (Live / Idle / Failing) in the health
     * row at the bottom of the proxy card. [colored] selects the accent-color
     * scheme (RPN) versus the monochrome scheme (all other proxies).
     * [stopped] is the count shown in the RPN-only "Stopped" slot (1 when the
     * RPN is not routing), and [showStopped] controls that slot's visibility.
     * Must be called on Main.
     */
    private fun updateProxyHealthCounts(
        active: Int,
        idle: Int,
        failing: Int,
        colored: Boolean,
        stopped: Int = 0,
        showStopped: Boolean = false
    ) {
        if (view == null || !isAdded) return

        b.fhsProxyLiveCount.text = active.toString()
        b.fhsProxyIdleCount.text = idle.toString()
        b.fhsProxyFailingCount.text = failing.toString()
        b.fhsProxyStoppedCount.text = stopped.toString()
        updateStoppedSlot(showStopped)
        applyProxyHealthColorScheme(colored)
    }

    /**
     * Shows/hides the "Stopped" slot (legend column + bar segment).
     * Both views toggle together so the remaining bars keep equal widths.
     */
    private fun updateStoppedSlot(show: Boolean) {
        if (view == null || !isAdded) return

        b.fhsProxyBarStopped.isVisible = show
        b.fhsProxyStoppedColumn.isVisible = show
    }

    private fun getStoppedWgCount(): Int {
        if (WireguardManager.getActiveWgCount() == 0) return 0
        val stopped = WireguardManager.getNumberOfMappings() - WireguardManager.getActiveWgCount()
        return stopped.coerceAtLeast(0)
    }

    private fun isStoppedSlotVisible(): Boolean {
        return RpnProxyManager.isRpnActive() ||
            RpnProxyManager.hasValidSubscription() ||
            RpnProxyManager.hasExpiredSubscription() ||
            getStoppedWgCount() > 0
    }

    /** True when a valid or expired non-revoked RPN subscription exists but RPN is not routing. */
    private fun isRpnStoppedEarly(): Boolean {
        return !RpnProxyManager.isRpnActive() &&
            (RpnProxyManager.hasValidSubscription() || RpnProxyManager.hasExpiredSubscription())
    }

    private fun toggleLogsView(mode: ActivityDisplayMode) {
        if (displayMode == mode) return
        displayMode = mode
        savedLogsDisplayMode = mode
        updateLogsHeaderEmphasis(mode == ActivityDisplayMode.BLOCKED)

        // re-render from the cached aggregate only; the toggle must not
        // trigger another database query
        lastActivityState?.let { buildLogsHeatmap(it, mode, force = true) }
    }

    /**
     * Styles the Allowed (blue) and Blocked (red) header badges and toggle chips
     * from the heatmap's WCAG-verified palette so active/inactive emphasis stays
     * cohesive across all six phone themes. Idempotent; safe to call on every
     * toggle and re-render.
     */
    private fun updateLogsHeaderEmphasis(blocked: Boolean) {
        if (view == null || !isAdded || _logsPage == null) return
        val ctx = context ?: return

        val grid = logsPage.fhsLogsGrid
        val onSurface = UIUtils.fetchColor(ctx, R.attr.colorOnSurface)
        val onSurfaceVariant = UIUtils.fetchColor(ctx, R.attr.colorOnSurfaceVariant)
        val neutralChipBg = UIUtils.fetchColor(ctx, R.attr.homeScreenBtnBackground)

        logsPage.fhsLogsAllowedDot.backgroundTintList =
            ColorStateList.valueOf(grid.allowedDotAccentColor())
        logsPage.fhsLogsBlockedDot.backgroundTintList =
            ColorStateList.valueOf(grid.blockedDotAccentColor())

        logsPage.fhsLogsAllowedHeader.alpha =
            if (blocked) LOGS_HEADER_UNSELECTED_ALPHA else 1f
        logsPage.fhsLogsBlockedHeader.alpha =
            if (blocked) 1f else LOGS_HEADER_UNSELECTED_ALPHA

        logsPage.fhsCardAllowedLogsCount.setTextColor(if (blocked) onSurfaceVariant else onSurface)
        logsPage.fhsCardAllowedLogsLabel.setTextColor(
            if (blocked) onSurfaceVariant else grid.allowedTextAccentColor()
        )
        logsPage.fhsCardBlockedLogsCount.setTextColor(if (blocked) onSurface else onSurfaceVariant)
        logsPage.fhsCardBlockedLogsLabel.setTextColor(
            if (blocked) grid.blockedTextAccentColor() else onSurfaceVariant
        )

        styleLogsModeChip(
            chip = logsPage.fhsLogsAllowedChip,
            selected = !blocked,
            selectedFill = grid.allowedChipFillColor(),
            selectedStroke = grid.allowedChipStrokeColor(),
            selectedText = grid.allowedTextAccentColor(),
            neutralBg = neutralChipBg,
            unselectedText = onSurfaceVariant
        )
        styleLogsModeChip(
            chip = logsPage.fhsLogsBlockedChip,
            selected = blocked,
            selectedFill = grid.blockedChipFillColor(),
            selectedStroke = grid.blockedChipStrokeColor(),
            selectedText = grid.blockedTextAccentColor(),
            neutralBg = neutralChipBg,
            unselectedText = onSurfaceVariant
        )
    }

    private fun styleLogsModeChip(
        chip: com.google.android.material.chip.Chip,
        selected: Boolean,
        selectedFill: Int,
        selectedStroke: Int,
        selectedText: Int,
        neutralBg: Int,
        unselectedText: Int
    ) {
        chip.chipBackgroundColor = ColorStateList.valueOf(if (selected) selectedFill else neutralBg)
        chip.chipStrokeColor = ColorStateList.valueOf(if (selected) selectedStroke else Color.TRANSPARENT)
        chip.setTextColor(if (selected) selectedText else unselectedText)
    }

    private fun updateLogsToggleUi(blocked: Boolean) {
        if (view == null || !isAdded || _logsPage == null) return
        displayMode = if (blocked) ActivityDisplayMode.BLOCKED else ActivityDisplayMode.ALLOWED
        if (blocked) {
            logsPage.fhsLogsBlockedChip.isChecked = true
        } else {
            logsPage.fhsLogsAllowedChip.isChecked = true
        }
        updateLogsHeaderEmphasis(blocked)
    }

    /**
     * Builds the two-page swipeable logs card. Page 1 is the activity wall
     * with the heatmap grid (the card's default view); the top-apps
     * histogram sits on page 2, one swipe to the right. The histogram page
     * exists only when the active brave mode enforces the firewall —
     * DNS-only mode shows a single page (the activity wall) with no page
     * dots.
     */
    private fun setupLogsPager() {
        _logsPage = ViewHomeLogsActivityBinding.inflate(layoutInflater)
        _topAppsPage = ViewHomeLogsAppsBinding.inflate(layoutInflater)
        _trafficPage = ViewHomeLogsTrafficBinding.inflate(layoutInflater)

        // restore the histogram chip selection before wiring listeners so the
        // initial check state matches without triggering a redundant reload
        topAppsBlockedMode = savedTopAppsBlockedMode
        if (topAppsBlockedMode) topAppsPage.fhsTopAppsBlockedChip.isChecked = true

        b.fhsLogsPager.adapter = LogsPagesAdapter(pageViews())
        b.fhsLogsPager.getChildAt(0).overScrollMode = View.OVER_SCROLL_NEVER

        b.fhsLogsDots.visibility =
            if (pagerPageCount() > 1) View.VISIBLE else View.GONE
        updatePagerDots(0)
        b.fhsLogsDot0.setOnClickListener { b.fhsLogsPager.setCurrentItem(0, true) }
        b.fhsLogsDot1.setOnClickListener { b.fhsLogsPager.setCurrentItem(1, true) }
        b.fhsLogsDot2.setOnClickListener { b.fhsLogsPager.setCurrentItem(2, true) }

        logsPagerCallback = object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                updatePagerDots(position)
                // a swipe (or dot tap) re-reveals the dots for another dwell
                showLogsDotsTemporarily()
                savedLogsPagePosition = position
                // load/refresh pages lazily: the histogram sits at position 1
                // and the traffic chart trails last (DNS-only mode has no
                // histogram page, so its last page is the chart at position 1)
                if (position == 1 && pagerPageCount() > 2) refreshTopAppsHistogram()
                syncTrafficLiveRefresh()
            }
        }
        b.fhsLogsPager.registerOnPageChangeCallback(logsPagerCallback!!)

        // restore the page the user last viewed (in-memory until the
        // process dies); the callback above syncs the dots for the jump
        if (savedLogsPagePosition in 1 until pagerPageCount()) {
            b.fhsLogsPager.setCurrentItem(savedLogsPagePosition, false)
        }
        updateLogsDotsVisibility()

        // the pager pages consume touches, so the card-level click listener
        // never fires over them; delegate the same navigation from each
        // page's open areas (the heatmap grid and histogram bars keep their
        // own interactions)
        logsPage.root.setOnClickListener { openNetworkLogs() }
        topAppsPage.root.setOnClickListener { openNetworkLogs() }
        trafficPage.root.setOnClickListener { openNetworkLogs() }

        logsPage.fhsLogsGrid.setLightTheme(isLightTheme())
        logsPage.fhsLogsGrid.onSlotSelected = { slotIndex -> openIntervalDetails(slotIndex) }
        logsPage.fhsLogsAllowedHeader.setOnClickListener {
            logsPage.fhsLogsAllowedChip.isChecked = true
        }
        logsPage.fhsLogsBlockedHeader.setOnClickListener {
            logsPage.fhsLogsBlockedChip.isChecked = true
        }

        topAppsPage.fhsTopAppsHistogram.setLightTheme(isLightTheme())
        topAppsPage.fhsTopAppsHistogram.onEntrySelected = { entry ->
            showTopAppsEntry(entry)
        }

        trafficPage.fhsTrafficChart.setLightTheme(isLightTheme())
        trafficPage.fhsTrafficChart.onSlotSelected = { index ->
            showTrafficSlotInspection(index)
        }
        trafficPage.fhsTrafficChart.onPlotStartInsetChanged = { insetPx ->
            _trafficPage?.fhsTrafficHourAxis?.let { axis ->
                if (axis.paddingLeft != insetPx) {
                    axis.setPadding(insetPx, axis.paddingTop, axis.paddingRight, axis.paddingBottom)
                }
            }
        }

        topAppsPage.fhsTopAppsToggleGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val blocked = checkedIds.contains(R.id.fhs_top_apps_blocked_chip)
            if (blocked == topAppsBlockedMode) return@setOnCheckedStateChangeListener
            topAppsBlockedMode = blocked
            savedTopAppsBlockedMode = blocked
            // re-rank from the database; a cached re-render would show the
            // wrong ordering for the newly selected mode
            refreshTopAppsHistogram(force = true)
        }

        renderTopAppsHeader(null)
        // the histogram is the card's trailing page; prime it so it is ready
        // on the first swipe
        refreshTopAppsHistogram()
    }

    /** Re-applies the page rule after a brave-mode change. */
    private fun refreshLogsPagerMode() {
        if (!isLogsPagerInitialized()) return
        // re-assigning the adapter rebuilds the page list; position 0 is the
        // activity wall (heatmap) in both layouts, the histogram trails at
        // position 1 in the three-page layout, the traffic chart trails last.
        // The user's last page is restored when it still exists.
        val maxPos = pagerPageCount() - 1
        if (savedLogsPagePosition > maxPos) {
            savedLogsPagePosition = maxPos
        }
        b.fhsLogsPager.adapter = LogsPagesAdapter(pageViews())
        updateLogsDotsVisibility()
        if (savedLogsPagePosition in 1 until pagerPageCount()) {
            b.fhsLogsPager.setCurrentItem(savedLogsPagePosition, false)
        }
        updatePagerDots(b.fhsLogsPager.currentItem)
        syncTrafficLiveRefresh()
    }

    /**
     * The dots exist only when the card is showing content AND the two-page
     * layout applies — and even then only transiently: they show for a short
     * dwell, then auto-hide until the next page change. Centralized here so
     * a brave-mode change running after disableLogsCard() cannot re-show the
     * dots on a collapsed card.
     */
    private fun updateLogsDotsVisibility() {
        if (view == null || !isAdded) return

        if (logsCardActive && pagerPageCount() > 1) {
            showLogsDotsTemporarily()
        } else {
            logsDotsHideJob?.cancel()
            logsDotsHideJob = null
            b.fhsLogsDots.visibility = View.GONE
        }
    }

    /**
     * Reveals the page dots and schedules them to hide after a short dwell
     * so they never permanently occupy the card. Every page selection
     * restarts the timer; the job is scoped to the view lifecycle so it
     * cannot fire against a destroyed view.
     */
    private fun showLogsDotsTemporarily() {
        if (view == null || !isAdded) return

        b.fhsLogsDots.visibility = View.VISIBLE
        logsDotsHideJob?.cancel()
        logsDotsHideJob = viewLifecycleOwner.lifecycleScope.launch {
            kotlinx.coroutines.delay(LOGS_DOTS_VISIBLE_MS)
            if (isAdded && view != null) b.fhsLogsDots.visibility = View.GONE
        }
    }

    private fun pagerPageCount(): Int {
        return if (appConfig.getBraveMode().isFirewallActive()) 3 else 2
    }

    private fun pageViews(): List<View> {
        return if (pagerPageCount() > 2) {
            // heatmap (activity wall) first, histogram one swipe right, the
            // traffic chart trails last
            listOf(logsPage.root, topAppsPage.root, trafficPage.root)
        } else {
            // DNS-only mode has no histogram; the chart is page 2
            listOf(logsPage.root, trafficPage.root)
        }
    }

    private fun updatePagerDots(position: Int) {
        if (view == null || !isAdded) return

        b.fhsLogsDot2.isVisible = pagerPageCount() > 2
        // the dot keeps its circular shape at all times; selection is shown
        // purely by filling the color (full opacity vs dimmed)
        listOf(b.fhsLogsDot0, b.fhsLogsDot1, b.fhsLogsDot2).forEachIndexed { index, dot ->
            dot.alpha = if (index == position) 1f else DOT_UNSELECTED_ALPHA
        }
    }

    /** Opens the network logs screen; shared by the card and its pages. */
    private fun openNetworkLogs() {
        Logger.v(LOG_TAG_UI, "$TAG: click event on logs card")
        startActivity(ScreenType.LOGS, NetworkLogsActivity.Tabs.NETWORK_LOGS.screen)
        logEvent(
            EventType.UI_NAVIGATION,
            "HomeScreen: Logs card clicked",
            "Navigating to NetworkLogsActivity from HomeScreenFragment"
        )
    }

    /**
     * Fetches the top-apps histogram data for the trailing 24-hour window.
     * Allowed mode ranks by total bytes (connection-tracker only); blocked
     * mode ranks by blocked-attempt count summed across connection-tracker
     * and dns-log rows — the two tables hold distinct event kinds, and the
     * merge key (uid, appName) collapses them into a single entry per app so
     * nothing is listed or counted twice. Unknown apps are excluded in both
     * modes. Membership in the top-20 is rank-based, but the returned order
     * is by most recent activity so the bar layout shifts as apps connect.
     */
    private fun refreshTopAppsHistogram(force: Boolean = false) {
        if (!appConfig.getBraveMode().isFirewallActive()) return

        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastTopAppsFetchAt < TOP_APPS_REFRESH_MIN_INTERVAL_MS) return
        lastTopAppsFetchAt = now

        val gen = ++topAppsRequestGen
        val blocked = topAppsBlockedMode
        io {
            val entries = loadTopAppsEntries(blocked)
            uiCtx {
                if (view == null || !isAdded || gen != topAppsRequestGen) return@uiCtx
                val page = _topAppsPage ?: return@uiCtx
                topAppsEntries = entries
                // a data refresh invalidates any tapped-app header swap
                topAppsHeaderRevertJob?.cancel()
                topAppsHeaderRevertJob = null
                page.fhsTopAppsHistogram.submit(entries, blocked)
                page.fhsTopAppsEmpty.isVisible = entries.isEmpty()
                page.fhsTopAppsHistogram.isVisible = entries.isNotEmpty()
                renderTopAppsHeader(null)
            }
        }
    }

    private suspend fun loadTopAppsEntries(blocked: Boolean): List<AppHistogramView.Entry> {
        val ctx = context ?: return emptyList()
        val end = System.currentTimeMillis()
        val start = end - LogActivityAggregator.HOURS_IN_WINDOW * LogActivityAggregator.HOUR_MS
        return try {
            if (blocked) {
                val conn = connectionTrackerRepository.getTopBlockedApps(start, end, TOP_APPS_COUNT)
                val dns = dnsLogRepository.getTopBlockedApps(start, end, TOP_APPS_COUNT)
                // value = (blocked count, most recent activity); the count
                // picks the top-20 members, the timestamp orders their display
                val merged = LinkedHashMap<Pair<Int, String>, Pair<Long, Long>>()
                for (row in conn + dns) {
                    if (isUnknownAppName(row.appName)) continue
                    val key = row.uid to row.appName
                    val prev = merged[key]
                    merged[key] =
                        (prev?.first ?: 0L) + row.blocked to maxOf(prev?.second ?: 0L, row.lastSeen)
                }
                merged.entries
                    .sortedByDescending { it.value.first }
                    .take(TOP_APPS_COUNT)
                    // stable sort: apps last active in the same millisecond
                    // keep their blocked-count rank as the tie-breaker
                    .sortedByDescending { it.value.second }
                    .map {
                        AppHistogramView.Entry(
                            uid = it.key.first,
                            appName = it.key.second,
                            unmeteredUploadBytes = 0L,
                            meteredUploadBytes = 0L,
                            unmeteredDownloadBytes = 0L,
                            meteredDownloadBytes = 0L,
                            blockedCount = it.value.first,
                            icon = iconForUid(ctx, it.key.first)
                        )
                    }
            } else {
                // the query still picks the top-20 by bytes; display order is
                // by last activity, with rank as the tie-breaker (stable sort)
                connectionTrackerRepository.getTopAppsByUsage(start, end, TOP_APPS_COUNT)
                    .filter { !isUnknownAppName(it.appName) }
                    .sortedByDescending { it.lastSeen }
                    .map {
                        AppHistogramView.Entry(
                            uid = it.uid,
                            appName = it.appName,
                            unmeteredUploadBytes = it.unmeteredUploadBytes,
                            meteredUploadBytes = it.meteredUploadBytes,
                            unmeteredDownloadBytes = it.unmeteredDownloadBytes,
                            meteredDownloadBytes = it.meteredDownloadBytes,
                            blockedCount = 0L,
                            icon = iconForUid(ctx, it.uid)
                        )
                    }
            }
        } catch (e: Exception) {
            Logger.e(LOG_TAG_UI, "$TAG: failed to load top apps: ${e.message}", e)
            emptyList()
        }
    }

    // the "Unknown" entry is a catch-all for uids that carry no resolvable
    // app; it is noise in a per-app ranking, so it is dropped
    private fun isUnknownAppName(appName: String): Boolean {
        return appName.isBlank() ||
                appName == Constants.UNKNOWN_APP ||
                appName == getString(R.string.network_log_app_name_unknown)
    }

    private fun iconForUid(ctx: Context, uid: Int): Drawable? {
        return try {
            ctx.packageManager.getPackagesForUid(uid)?.firstOrNull()?.let {
                Utilities.getIcon(ctx, it)
            } ?: Utilities.getDefaultIcon(ctx)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Updates the header blocks above the histogram: Upload (↑) and Download (↓)
     * rows with totals and Wi-Fi / Mobile swatches in allowed mode, or a single
     * red-accented total stack in blocked mode. With no selection the values
     * are the window totals; a tapped slot temporarily swaps in that app's
     * values and names it in the window caption.
     */
    private fun renderTopAppsHeader(entry: AppHistogramView.Entry?) {
        if (view == null || !isAdded || _topAppsPage == null) return

        val windowCaption = topAppsPage.fhsTopAppsWindow
        if (entry == null) {
            windowCaption.text = ""
            windowCaption.visibility = View.INVISIBLE
        } else {
            windowCaption.text = entry.appName
            windowCaption.setTextColor(
                UIUtils.fetchColor(requireContext(), R.attr.colorOnSurface)
            )
            windowCaption.visibility = View.VISIBLE
        }

        val histogram = topAppsPage.fhsTopAppsHistogram

        if (topAppsBlockedMode) {
            topAppsPage.fhsTopAppsAllowedHeader.isVisible = false
            topAppsPage.fhsTopAppsBlockedHeader.isVisible = true
            val blockedTotal = entry?.blockedCount ?: topAppsEntries.sumOf { it.blockedCount }
            topAppsPage.fhsTopAppsBlockedValue.text = formatDecimal(blockedTotal)
            topAppsPage.fhsTopAppsBlockedLabel.setTextColor(histogram.blockedTextAccentColor())
            histogram.contentDescription = getString(
                R.string.logs_card_apps_chart_blocked_desc,
                formatDecimal(blockedTotal)
            )
            return
        }

        topAppsPage.fhsTopAppsAllowedHeader.isVisible = true
        topAppsPage.fhsTopAppsBlockedHeader.isVisible = false

        val upWifi = entry?.unmeteredUploadBytes ?: topAppsEntries.sumOf { it.unmeteredUploadBytes }
        val upMob = entry?.meteredUploadBytes ?: topAppsEntries.sumOf { it.meteredUploadBytes }
        val downWifi = entry?.unmeteredDownloadBytes ?: topAppsEntries.sumOf { it.unmeteredDownloadBytes }
        val downMob = entry?.meteredDownloadBytes ?: topAppsEntries.sumOf { it.meteredDownloadBytes }

        val upTotalFormatted = formatBytesCompact(upWifi + upMob)
        topAppsPage.fhsTopAppsUploadArrow.setTextColor(histogram.uploadTextAccentColor())
        topAppsPage.fhsTopAppsUploadValue.text = upTotalFormatted
        topAppsPage.fhsTopAppsUploadValue.contentDescription = getString(
            R.string.two_argument_space,
            getString(R.string.ada_insights_uploaded),
            upTotalFormatted
        )
        topAppsPage.fhsTopAppsUploadDetail.text = buildSplitBreakdownSpan(
            topAppsPage.fhsTopAppsUploadDetail,
            upWifi,
            upMob,
            histogram.uploadUnmeteredColor(),
            histogram.uploadMeteredColor()
        )
        topAppsPage.fhsTopAppsUploadDetail.contentDescription = getString(
            R.string.logs_card_apps_totals,
            formatBytesCompact(upWifi),
            formatBytesCompact(upMob)
        )

        val downTotalFormatted = formatBytesCompact(downWifi + downMob)
        topAppsPage.fhsTopAppsDownloadArrow.setTextColor(histogram.downloadTextAccentColor())
        topAppsPage.fhsTopAppsDownloadValue.text = downTotalFormatted
        topAppsPage.fhsTopAppsDownloadValue.contentDescription = getString(
            R.string.two_argument_space,
            getString(R.string.ada_insights_downloaded),
            downTotalFormatted
        )
        topAppsPage.fhsTopAppsDownloadDetail.text = buildSplitBreakdownSpan(
            topAppsPage.fhsTopAppsDownloadDetail,
            downWifi,
            downMob,
            histogram.downloadUnmeteredColor(),
            histogram.downloadMeteredColor()
        )
        topAppsPage.fhsTopAppsDownloadDetail.contentDescription = getString(
            R.string.logs_card_apps_totals,
            formatBytesCompact(downWifi),
            formatBytesCompact(downMob)
        )

        histogram.contentDescription =
            if (topAppsEntries.isNotEmpty()) {
                getString(
                    R.string.logs_card_apps_chart_summary_desc,
                    formatBytesCompact(upWifi + upMob),
                    getString(
                        R.string.logs_card_apps_totals,
                        formatBytesCompact(upWifi),
                        formatBytesCompact(upMob)
                    ),
                    formatBytesCompact(downWifi + downMob),
                    getString(
                        R.string.logs_card_apps_totals,
                        formatBytesCompact(downWifi),
                        formatBytesCompact(downMob)
                    )
                )
            } else {
                getString(R.string.logs_card_apps_chart_desc)
            }
    }

    private fun buildSplitBreakdownSpan(
        textView: TextView,
        wifiBytes: Long,
        mobileBytes: Long,
        wifiColor: Int,
        mobileColor: Int
    ): CharSequence {
        val ssb = SpannableStringBuilder()
        appendLegendPart(
            ssb = ssb,
            textView = textView,
            bytes = wifiBytes,
            dotColor = wifiColor,
            iconResId = R.drawable.ic_firewall_wifi_on,
            fallbackLabelResId = R.string.logs_card_apps_legend_wifi
        )
        ssb.append("  ")
        appendLegendPart(
            ssb = ssb,
            textView = textView,
            bytes = mobileBytes,
            dotColor = mobileColor,
            iconResId = R.drawable.ic_firewall_data_on,
            fallbackLabelResId = R.string.logs_card_apps_legend_mobile
        )
        return ssb
    }

    private fun appendLegendPart(
        ssb: SpannableStringBuilder,
        textView: TextView,
        bytes: Long,
        dotColor: Int,
        @DrawableRes iconResId: Int,
        fallbackLabelResId: Int
    ) {
        val dotStart = ssb.length
        ssb.append("●")
        ssb.setSpan(
            ForegroundColorSpan(dotColor),
            dotStart,
            ssb.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        ssb.append(" ")
        val drawable = createInlineLegendDrawable(textView, iconResId)
        if (drawable != null) {
            val iconStart = ssb.length
            ssb.append("\uFFFC")
            ssb.setSpan(
                CenteredImageSpan(drawable),
                iconStart,
                ssb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        } else {
            ssb.append(getString(fallbackLabelResId))
        }
        ssb.append(" ")
        ssb.append(formatBytesCompact(bytes))
    }

    private fun createInlineLegendDrawable(
        textView: TextView,
        @DrawableRes resId: Int
    ): Drawable? {
        val raw = ContextCompat.getDrawable(textView.context, resId) ?: return null
        val sizePx = (textView.textSize * LEGEND_ICON_SIZE_RATIO).roundToInt().coerceAtLeast(1)
        val wrapped = DrawableCompat.wrap(raw.mutate())
        DrawableCompat.setTint(wrapped, textView.currentTextColor)
        wrapped.setBounds(0, 0, sizePx, sizePx)
        return wrapped
    }

    private class CenteredImageSpan(drawable: Drawable) : ImageSpan(drawable) {
        override fun draw(
            canvas: Canvas,
            text: CharSequence,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint
        ) {
            val d = drawable
            val fm = paint.fontMetricsInt
            val lineCenter = y + (fm.ascent + fm.descent) / 2
            val transY = lineCenter - d.bounds.height() / 2
            canvas.save()
            canvas.translate(x, transY.toFloat())
            d.draw(canvas)
            canvas.restore()
        }
    }

    /**
     * Tapping a bar swaps the header totals for that app's values for a few
     * seconds, then reverts; tapping the selected bar again reverts at once.
     * The header blocks themselves stay in place — only the numbers (and the
     * window caption, naming the app) change, so nothing jumps.
     */
    private fun showTopAppsEntry(entry: AppHistogramView.Entry?) {
        if (view == null || !isAdded) return

        topAppsHeaderRevertJob?.cancel()
        topAppsHeaderRevertJob = null
        renderTopAppsHeader(entry)
        if (entry == null) return

        topAppsHeaderRevertJob = viewLifecycleOwner.lifecycleScope.launch {
            kotlinx.coroutines.delay(TOP_APPS_HEADER_REVERT_MS.milliseconds)
            if (isAdded && view != null) {
                topAppsPage.fhsTopAppsHistogram.clearSelection()
                renderTopAppsHeader(null)
            }
        }
    }

    // compact data label for the histogram header: whole numbers below GB
    // ("234 MB"), a single decimal from GB up ("1.5 GB")
    private fun formatBytesCompact(bytes: Long): String {
        val unit = getCommonUnit(bytes, 0)
        val v = when (unit) {
            "TB" -> bytes / BYTES_PER_TB
            "GB" -> bytes / BYTES_PER_GB
            "MB" -> bytes / BYTES_PER_MB
            "KB" -> bytes / BYTES_PER_KB
            else -> bytes.toDouble()
        }
        val text =
            if (unit == "GB" || unit == "TB") String.format(Locale.ROOT, "%.1f", v)
            else String.format(Locale.ROOT, "%.0f", v)
        return getString(R.string.two_argument_no_space, text, unit)
    }

    /**
     * Pager adapter over pre-inflated page views. RecyclerView detaches and
     * re-attaches pages as the user swipes, so each bind re-parents the page
     * into the holder's container.
     */
    private inner class LogsPageViewHolder(val container: FrameLayout) :
        RecyclerView.ViewHolder(container)

    private inner class LogsPagesAdapter(private val pages: List<View>) :
        RecyclerView.Adapter<LogsPageViewHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LogsPageViewHolder {
            val container = FrameLayout(parent.context)
            container.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            return LogsPageViewHolder(container)
        }

        override fun getItemCount(): Int = pages.size

        override fun onBindViewHolder(holder: LogsPageViewHolder, position: Int) {
            val page = pages[position]
            (page.parent as? ViewGroup)?.removeView(page)
            holder.container.addView(
                page,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
    }

    private inner class FirewallRulesPageViewHolder(
        val itemBinding: ItemHomeFirewallRulesPageBinding
    ) : RecyclerView.ViewHolder(itemBinding.root)

    /**
     * Pages for the swipeable rules card. Each page pairs a live count with a
     * human-readable rule-type label so the card explains itself; the count is
     * re-published by the rule-count observers via [updateCount].
     */
    private inner class FirewallRulesPagesAdapter(private val labels: List<String>) :
        RecyclerView.Adapter<FirewallRulesPageViewHolder>() {

        private val counts = mutableListOf("0", "0", "0")
        var onRulePageTapped: ((Int) -> Unit)? = null

        fun updateCount(page: Int, count: String) {
            if (counts[page] == count) return
            counts[page] = count
            notifyItemChanged(page)
        }

        override fun onCreateViewHolder(
            parent: ViewGroup,
            viewType: Int
        ): FirewallRulesPageViewHolder {
            val itemBinding = ItemHomeFirewallRulesPageBinding.inflate(
                LayoutInflater.from(parent.context), parent, false
            )
            return FirewallRulesPageViewHolder(itemBinding)
        }

        override fun getItemCount(): Int = labels.size

        override fun onBindViewHolder(holder: FirewallRulesPageViewHolder, position: Int) {
            holder.itemBinding.itemRulesPageCount.text = counts[position]
            holder.itemBinding.itemRulesPageLabel.text =
                labels[position].replaceFirstChar { if (it.isLowerCase()) it.titlecase(getDefault()) else it.toString() }
            holder.itemBinding.root.setOnClickListener { onRulePageTapped?.invoke(position) }
        }
    }

    /**
     * Collects [LogActivityAggregator.activity] (a map of epoch-day to
     * [LogActivityState]); the fragment never queries the log databases for the
     * grid nor maintains any counters itself. It renders the trailing
     * 24-hour window split into 10-minute buckets.
     */
    private fun observeLogActivity() {
        viewLifecycleOwner.lifecycleScope.launch {
            // RESUMED (not STARTED): each published snapshot rebuilds the
            // heatmap grid, which must not happen while another screen covers
            // this fragment but has not stopped it. The StateFlow replays the
            // latest snapshot on resume, so nothing is lost.
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                activityAggregator.activity.collect { state ->
                    lastActivityState = state
                    buildLogsHeatmap(state, displayMode)
                    refreshFirewallAssistWidget(force = false)
                }
            }
        }
    }

    /**
     * Collects [TrafficStatsAggregator.pulse] for background/off-page updates,
     * and drives live Go-backed snapshots via [syncTrafficLiveRefresh] strictly
     * while the traffic chart page is visible to the user.
     */
    private fun observeTrafficPulse() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                syncTrafficLiveRefresh()
                launch {
                    trafficStatsAggregator.reanchor()
                }
                trafficStatsAggregator.pulse.collect { state ->
                    if (!isTrafficPageVisible() || !isVpnActivated) {
                        renderTrafficPulse(state)
                    }
                }
            }
        }
    }

    private fun isTrafficPageVisible(): Boolean {
        if (view == null || !isAdded || isHidden || !logsCardActive || _trafficPage == null) {
            return false
        }
        if (!viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            return false
        }
        return b.fhsLogsPager.currentItem == pagerPageCount() - 1
    }

    private fun startTrafficLiveRefresh() {
        val vpnActive = isVpnActivated
        if (trafficLiveRefreshJob?.isActive == true && trafficLiveRefreshForVpn == vpnActive) return
        if (!isTrafficPageVisible()) return

        trafficLiveRefreshJob?.cancel()
        trafficLiveRefreshForVpn = vpnActive
        if (!vpnActive) {
            trafficStatsAggregator.setLiveViewing(false)
            trafficLiveRefreshJob = viewLifecycleOwner.lifecycleScope.launch {
                val snapshot = trafficStatsAggregator.liveSnapshot()
                if (isTrafficPageVisible()) {
                    renderTrafficPulse(snapshot)
                }
            }
            return
        }

        trafficStatsAggregator.setLiveViewing(true)
        trafficLiveRefreshJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                trafficStatsAggregator.liveTick.collect {
                    if (!isTrafficPageVisible()) return@collect
                    val snapshot = trafficStatsAggregator.liveSnapshot()
                    if (!isTrafficPageVisible()) return@collect
                    renderTrafficPulse(snapshot)
                }
            } finally {
                trafficStatsAggregator.setLiveViewing(false)
            }
        }
    }

    private fun stopTrafficLiveRefresh() {
        trafficLiveRefreshJob?.cancel()
        trafficLiveRefreshJob = null
        trafficLiveRefreshForVpn = false
        trafficStatsAggregator.setLiveViewing(false)
    }

    private fun syncTrafficLiveRefresh() {
        if (!isTrafficPageVisible()) {
            stopTrafficLiveRefresh()
            return
        }
        if (!isVpnActivated) {
            // VPN off: ensure no periodic ticker lingers, but still render a one-shot snapshot.
            stopTrafficLiveRefresh()
            startTrafficLiveRefresh()
            return
        }
        startTrafficLiveRefresh()
    }

    /**
     * Renders the traffic chart page: split TX (top) and RX (bottom) quantile
     * waves with embedded totals & min/avg/max readouts, static relative
     * hour-axis labels (24h–now), tap-to-inspect support, and empty state.
     */
    private fun renderTrafficPulse(state: TrafficPulseState) {
        if (view == null || !isAdded || _trafficPage == null) return

        lastTrafficPulseState = state

        val slots = state.slots.map { slot ->
            TrafficSplineView.Slot(
                startMs = slot.startMs,
                txBytes = slot.txBytes,
                rxBytes = slot.rxBytes,
                txP25 = slot.txP25.toFloat(),
                txP50 = slot.txP50.toFloat(),
                txP75 = slot.txP75.toFloat(),
                txP99 = slot.txP99.toFloat(),
                rxP25 = slot.rxP25.toFloat(),
                rxP50 = slot.rxP50.toFloat(),
                rxP75 = slot.rxP75.toFloat(),
                rxP99 = slot.rxP99.toFloat(),
                sampled = slot.sampleCount > 0
            )
        }
        val chart = trafficPage.fhsTrafficChart
        chart.submit(slots)

        val anySampled = state.slots.any { it.sampleCount > 0 }
        trafficPage.fhsTrafficEmpty.isVisible = !anySampled
        chart.visibility = if (anySampled) View.VISIBLE else View.INVISIBLE
        if (!anySampled) {
            trafficInspectRevertJob?.cancel()
            trafficInspectRevertJob = null
            chart.clearSelection()
        }

        renderTrafficHud(state, chart.selectedSlotIndex())
    }

    private fun showTrafficSlotInspection(index: Int?) {
        if (view == null || !isAdded) return

        trafficInspectRevertJob?.cancel()
        trafficInspectRevertJob = null
        val state = lastTrafficPulseState ?: return
        renderTrafficHud(state, index)
        if (index == null) return

        trafficInspectRevertJob = viewLifecycleOwner.lifecycleScope.launch {
            kotlinx.coroutines.delay(TOP_APPS_HEADER_REVERT_MS.milliseconds)
            if (isAdded && view != null) {
                trafficPage.fhsTrafficChart.clearSelection()
                lastTrafficPulseState?.let { renderTrafficHud(it, null) }
            }
        }
    }

    private fun renderTrafficHud(state: TrafficPulseState, selectedIndex: Int?) {
        if (view == null || !isAdded || _trafficPage == null) return

        val selectedSlot = selectedIndex?.let { state.slots.getOrNull(it) }
        val inspectedWindow: String?
        val rxHud: TrafficSplineView.LaneHud
        val txHud: TrafficSplineView.LaneHud
        if (selectedSlot != null) {
            val startLabel = convertLongToTime(selectedSlot.startMs, TRAFFIC_BUCKET_TIME_TEMPLATE)
            val endLabel = convertLongToTime(
                selectedSlot.startMs + TrafficStatsAggregator.BUCKET_MS,
                TRAFFIC_BUCKET_TIME_TEMPLATE
            )
            inspectedWindow = "$startLabel–$endLabel"

            rxHud = TrafficSplineView.LaneHud(
                totalLabel = formatBytesCompact(selectedSlot.rxBytes),
                p25 = selectedSlot.rxP25,
                p50 = selectedSlot.rxP50,
                p75 = selectedSlot.rxP75,
                p99 = selectedSlot.rxP99
            )
            txHud = TrafficSplineView.LaneHud(
                totalLabel = formatBytesCompact(selectedSlot.txBytes),
                p25 = selectedSlot.txP25,
                p50 = selectedSlot.txP50,
                p75 = selectedSlot.txP75,
                p99 = selectedSlot.txP99
            )
        } else {
            inspectedWindow = null

            val n = state.slots.size
            val rxP25 = LongArray(n)
            val rxP50 = LongArray(n)
            val rxP75 = LongArray(n)
            val rxP99 = LongArray(n)
            val txP25 = LongArray(n)
            val txP50 = LongArray(n)
            val txP75 = LongArray(n)
            val txP99 = LongArray(n)
            val sampled = BooleanArray(n)
            var txTotal = 0L
            var rxTotal = 0L
            for (i in 0 until n) {
                val slot = state.slots[i]
                txTotal += slot.txBytes
                rxTotal += slot.rxBytes
                rxP25[i] = slot.rxP25
                rxP50[i] = slot.rxP50
                rxP75[i] = slot.rxP75
                rxP99[i] = slot.rxP99
                txP25[i] = slot.txP25
                txP50[i] = slot.txP50
                txP75[i] = slot.txP75
                txP99[i] = slot.txP99
                sampled[i] = slot.sampleCount > 0
            }
            val rxSummary = summarizeQuantileRates(rxP25, rxP50, rxP75, rxP99, sampled)
            val txSummary = summarizeQuantileRates(txP25, txP50, txP75, txP99, sampled)

            rxHud = TrafficSplineView.LaneHud(
                totalLabel = formatBytesCompact(rxTotal),
                p25 = rxSummary.p25,
                p50 = rxSummary.p50,
                p75 = rxSummary.p75,
                p99 = rxSummary.p99,
                liveRate = if (isVpnActivated) state.liveRxBytesPerSec else null
            )
            txHud = TrafficSplineView.LaneHud(
                totalLabel = formatBytesCompact(txTotal),
                p25 = txSummary.p25,
                p50 = txSummary.p50,
                p75 = txSummary.p75,
                p99 = txSummary.p99,
                liveRate = if (isVpnActivated) state.liveTxBytesPerSec else null
            )
        }

        val chart = trafficPage.fhsTrafficChart
        chart.setLaneHuds(rxHud, txHud, inspectedWindow)
        chart.contentDescription =
            if (state.slots.any { it.sampleCount > 0 }) {
                getString(
                    R.string.logs_card_traffic_chart_summary_desc,
                    txHud.totalLabel,
                    formatCompactRate(txHud.p25),
                    formatCompactRateRange(txHud.p50, txHud.p75),
                    formatCompactRate(txHud.p99),
                    rxHud.totalLabel,
                    formatCompactRate(rxHud.p25),
                    formatCompactRateRange(rxHud.p50, rxHud.p75),
                    formatCompactRate(rxHud.p99)
                )
            } else {
                getString(R.string.logs_card_traffic_chart_desc)
            }
    }

    /**
     * Renders the blocked/allowed activity wall: 24 columns (one per hour
     * over the trailing 24 hours, oldest left, latest right) x 6 rows (one
     * per 10-minute bucket within each hour, :00 at top, :50 at bottom). The
     * newest bucket (now) is the bottom-right cell. Cell intensity is a
     * deterministic logarithmic level of the real aggregated count rendered by
     * [com.celzero.bravedns.ui.custom.ActivityDotHeatmapView] in theme-aware
     * Allowed blue or Blocked red. Tapping a dot opens the detail sheet on
     * that exact 10-minute interval.
     */
    private fun buildLogsHeatmap(
        state: LogActivityState,
        mode: ActivityDisplayMode = displayMode,
        force: Boolean = false
    ) {
        if (_logsPage == null) return

        // the aggregator publishes an immutable snapshot even when the
        // rendered wall is unchanged (counts may shift within a log level);
        // skip submitting to the heatmap view when nothing changed and only
        // refresh the header counts
        val signature = gridSignature(state, mode)
        if (!force && mode == lastGridSignatureMode && signature.contentEquals(lastGridSignature)) {
            renderLogsHeaderCount(state)
            return
        }
        lastGridSignature = signature
        lastGridSignatureMode = mode

        val blockedMode = mode == ActivityDisplayMode.BLOCKED
        val grid = logsPage.fhsLogsGrid
        grid.submit(signature, blockedMode)
        ViewCompat.setStateDescription(
            grid,
            getString(if (blockedMode) R.string.lbl_blocked else R.string.lbl_allowed)
        )

        renderLogsHeaderCount(state)
    }

    private fun renderLogsHeaderCount(state: LogActivityState) {
        if (view == null || !isAdded) return
        if (!isVpnActivated) return

        var allowed = 0L
        var blocked = 0L
        for (interval in state.intervals) {
            allowed += interval.allowed
            blocked += interval.blocked
        }
        logsPage.fhsCardAllowedLogsCount.text = formatDecimal(allowed)
        logsPage.fhsCardAllowedLogsCount.isSelected = true
        logsPage.fhsCardBlockedLogsCount.text = formatDecimal(blocked)
        logsPage.fhsCardBlockedLogsCount.isSelected = true
    }

    /**
     * Opens the activity detail sheet without waiting on any aggregation or
     * loading state. When [slotIndex] resolves to a bucket, the sheet opens
     * on that exact 10-minute window; otherwise it builds its own default
     * (latest) window and renders its data asynchronously.
     */
    private fun openIntervalDetails(slotIndex: Int?) {
        val interval = slotIndex?.let { lastActivityState?.intervals?.getOrNull(it) }
        val sheet =
            if (interval != null) {
                LogActivityIntervalBottomSheet.newInstance(
                    interval.startTimestamp,
                    interval.startTimestamp + LogActivityAggregator.BUCKET_MS
                )
            } else {
                LogActivityIntervalBottomSheet.newInstance()
            }
        if (!isAdded || parentFragmentManager.isStateSaved) return
        sheet.show(parentFragmentManager, LogActivityIntervalBottomSheet.TAG)
    }

    // rendered-output fingerprint of the wall for [mode]: the log intensity
    // level of every bucket; two states with the same signature draw the
    // exact same grid
    private fun gridSignature(state: LogActivityState, mode: ActivityDisplayMode): IntArray {
        val blockedMode = mode == ActivityDisplayMode.BLOCKED
        val count = minOf(state.intervals.size, ACTIVITY_HEATMAP_SLOTS)
        return IntArray(ACTIVITY_HEATMAP_SLOTS) { i ->
            if (i < count) {
                val interval = state.intervals[i]
                computeActivityIntensityLevel(if (blockedMode) interval.blocked else interval.allowed)
            } else {
                0
            }
        }
    }

    private fun disableProxyCard() {
        proxyStateListenerJob?.cancel()
        showProxyInactive()
    }

    private fun disableFirewallCard() {
        if (view == null || !isAdded) return

        updateRulesPageCounts(RULES_PAGE_UNIVERSAL, 0)
        updateRulesPageCounts(RULES_PAGE_IP, 0)
        updateRulesPageCounts(RULES_PAGE_DOMAIN, 0)
        b.fhsFirewallBadgesRow.alpha = INACTIVE_ELEMENT_ALPHA
    }

    private fun disabledDnsCard() {
        if (view == null || !isAdded) return

        // subtle, low-emphasis hint instead of the oversized legacy label
        b.fhsCardDnsConnectedDns.text = getString(R.string.hsf_dns_mode_off_indicator)
        b.fhsCardDnsConnectedDns.alpha = 0.75f
        b.fhsCardDnsLatency.visibility = View.GONE
    }

    private fun disableAppsCard() {
        if (view == null || !isAdded) return

        b.fhsCardAllowedApps.text = getString(R.string.hsf_firewall_mode_off_indicator)
        b.fhsCardAllowedApps.applyLowEmphasis(appsHeadlineSizePx)
        b.fhsCardAppsAllApps.text = ""
        b.fhsAppsLabel.visibility = View.GONE
    }

    /**
     * The observers are for the DNS cards, when the mode is set to DNS/DNS+Firewall. The observers
     * are register to update the UI in the home screen
     */
    private fun observeDnsStates() {
        // The latency check is a one-shot IO call that refreshes the displayed latency every time
        // this function is called (e.g. on each brave-mode observer or onResume() cycle).
        io {
            var dnsId = if (WireguardManager.oneWireGuardEnabled()) {
                val id = WireguardManager.getOneWireGuardProxyId()
                if (id == null) {
                    if (appConfig.isSmartDnsEnabled()) {
                        Backend.Plus
                    } else {
                        Backend.Preferred
                    }
                } else {
                    "${ProxyManager.ID_WG_BASE}${id}"
                }
            } else {
                if (appConfig.isSmartDnsEnabled()) {
                    Backend.Plus
                } else {
                    Backend.Preferred
                }
            }
            if (persistentState.enableDnsCache) {
                dnsId = Backend.CT + dnsId
            }
            val p50 = VpnController.p50(dnsId)
            uiCtx {
                lastDnsP50 = p50
                renderDnsHeadline()
                b.fhsCardDnsLatency.visibility = View.VISIBLE
                b.fhsCardDnsLatency.isSelected = true
                startDnsStatePolling()
            }
        }

        // Guard: only register the LiveData observers once per view-lifecycle.  Without this,
        // every call to updateCardsUi() → enableDnsCardIfNeeded() → observeDnsStates() adds a
        // NEW lambda observer to connectedDns, causing duplicate updateUiWithDnsStates() calls and
        // accumulating IO coroutines. The latency block above still runs on every call so the
        // displayed latency is always fresh. Reset in unobserveDnsStates() / onDestroyView().
        if (dnsObserverActive) {
            Logger.v(LOG_TAG_UI, "$TAG dns observer already registered")
            return
        }
        dnsObserverActive = true

        VpnController.getRegionLiveData().distinctUntilChanged().observe(viewLifecycleOwner) {
            Logger.vv(LOG_TAG_UI, "$TAG region changed to $it")
            if (isAdded && view != null) {
                renderDnsHeadline()
            }
        }
    }

    /**
     * Renders the DNS card's second line as "<status> · <region>(<p50>)"
     * (e.g. "Connected · BLR(45 ms)"). Latency is formatted via
     * UIUtils.formatLatency(): "45 ms" below one second, "1.5 s" / "15 s"
     * above it. Falls back to the latency alone when the resolver region is
     * unknown and shows the region alone until a latency sample is available.
     * When no sample exists at all, shows the status (or "Inactive").
     */
    private fun renderDnsHeadline(dnsStatus: Int? = null) {
        if (view == null || !isAdded) return
        if (dnsStatus != null) lastDnsStatus = dnsStatus

        val status =
            lastDnsStatus?.let {
                getString(UIUtils.getDnsStatusStringRes(it)).lowercase().capitalizeWords()
            }
        val region = VpnController.getRegionLiveData().value
        val p50 = lastDnsP50

        val latency =
            when {
                p50 != null && p50 >= 0L && !region.isNullOrEmpty() ->
                    getString(R.string.two_argument_parenthesis, region, UIUtils.formatLatency(p50))
                p50 != null && p50 >= 0L ->
                    UIUtils.formatLatency(p50)
                !region.isNullOrEmpty() -> region
                else -> null
            }

        val parts = listOfNotNull(status, latency)
        b.fhsCardDnsLatency.visibility = View.VISIBLE
        b.fhsCardDnsLatency.text =
            if (parts.isEmpty()) b.fhsCardDnsLatency.context.getString(R.string.lbl_inactive)
            else parts.joinToString(" · ")
        b.fhsCardDnsLatency.isSelected = true
    }

    private fun updateUiWithDnsStates(dnsStatus: Int? = null) {
        // Check if view is available before accessing binding
        if (view == null || !isAdded) return

        // show the resolver name alongside its connection status
        val dnsName = appConfig.getConnectedDnsObservable().value
        b.fhsCardDnsConnectedDns.alpha = 1f
        b.fhsCardDnsConnectedDns.text = dnsName
        b.fhsCardDnsConnectedDns.isSelected = true

        val generation = ++dnsBlocklistGeneration

        // for RethinkDNS Plus, append the number of blocklists in-use,
        // rendered smaller and lighter than the resolver name, mirroring
        // RethinkEndpointAdapter.updateDnsStatus()
        if (appConfig.isRethinkDnsConnected()) {
            io {
                val count = appConfig.getRemoteRethinkEndpoint()?.blocklistCount ?: 0
                if (count > 0) {
                    uiCtx {
                        if (generation != dnsBlocklistGeneration) return@uiCtx
                        val countLabel =
                            getString(R.string.blocklist_count_home_screen, count.toString())
                        b.fhsCardDnsConnectedDns.text =
                            withBlocklistCountSuffix(dnsName, countLabel)
                    }
                }
            }
        }

        renderDnsHeadline(dnsStatus)
    }

    /**
     * Appends [suffix] to [text] with a " · " separator, styling the suffix smaller and
     * lighter than the main text so the resolver name stays prominent.
     */
    private fun withBlocklistCountSuffix(text: String?, suffix: String): CharSequence {
        if (text.isNullOrEmpty()) return suffix
        val separator = " · "
        val sb = SpannableStringBuilder(text).append(separator).append(suffix)
        val start = text.length + separator.length
        val base =
            UIUtils.fetchColor(b.fhsCardDnsConnectedDns.context, R.attr.primaryLightColorText)
        val fadedColor = ColorUtils.setAlphaComponent(base, BLOCKLIST_COUNT_SUFFIX_ALPHA)
        sb.setSpan(
            RelativeSizeSpan(BLOCKLIST_COUNT_SUFFIX_SCALE),
            start,
            sb.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.setSpan(
            ForegroundColorSpan(fadedColor),
            start,
            sb.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return sb
    }

    /**
     * Prepares the logs card header for rendering. The cumulative
     * allowed/blocked counts are derived from the [LogActivityAggregator]
     * state (the same source as the heatmap) inside [buildLogsHeatmap];
     * nothing is observed from the log databases here.
     */
    private fun observeLogsCount(animateTransition: Boolean = true) {
        b.fhsCardLogsLl.visibility = View.VISIBLE
        logsPage.fhsCardAllowedLogsLabel.text = getString(R.string.lbl_allowed)
        logsPage.fhsCardAllowedLogsLabel.visibility = View.VISIBLE
        logsPage.fhsCardAllowedLogsCount.visibility = View.VISIBLE
        logsPage.fhsCardBlockedLogsCount.visibility = View.VISIBLE
        logsPage.fhsCardBlockedLogsLabel.visibility = View.VISIBLE
        logsPage.fhsLogsAllowedDot.visibility = View.VISIBLE
        logsPage.fhsLogsBlockedDot.visibility = View.VISIBLE
        logsPage.fhsLogsGrid.visibility = View.VISIBLE
        logsPage.fhsLogsHourAxis.visibility = View.VISIBLE
        logsPage.fhsLogsToggleGroup.visibility = View.VISIBLE
        // expand the pager back; the transition grows the card smoothly so
        animateLogsCardTransition(animateTransition)
        logsCardActive = true
        b.fhsLogsPager.visibility = View.VISIBLE
        updateLogsDotsVisibility()
        b.fhsLogsDisabledRow.visibility = View.GONE
        b.fhsLogsEnableChip.visibility = View.GONE

        // render immediately from the cached aggregate so the header counts
        // are not blank until the next aggregator emission; force is needed
        // because the grid was torn down with the card and must be rebuilt
        // even if the rendered output is unchanged
        lastActivityState?.let { buildLogsHeatmap(it, displayMode, force = true) }
        syncTrafficLiveRefresh()
    }

    /**
     * Wraps the card's enable/disable visibility changes in a transition so
     * the collapse/expand of the pager animates instead of snapping the card
     * and everything below it into a new size.
     */
    private fun animateLogsCardTransition(animate: Boolean = true) {
        if (!animate) return
        (b.fhsCardLogsLl.parent as? ViewGroup)?.let { parent ->
            TransitionManager.beginDelayedTransition(parent)
        }
    }

    private fun formatDecimal(i: Long?): String {
        return if (isAtleastN()) {
            CompactDecimalFormat.getInstance(Locale.US, CompactDecimalFormat.CompactStyle.SHORT)
                .format(i)
        } else {
            i.toString()
        }
    }

    // unregister all dns related observers
    private fun unobserveDnsStates() {
        dnsObserverActive = false
        dnsStateListenerJob?.cancel()
        lastDnsP50 = null
        lastDnsStatus = null
        appConfig.getConnectedDnsObservable().removeObservers(viewLifecycleOwner)
        VpnController.getRegionLiveData().removeObservers(viewLifecycleOwner)
    }

    private fun observeUniversalStates() {
        persistentState.universalRulesCount.observe(viewLifecycleOwner) {
            updateTotalRuleCount()
        }
    }

    private fun observeCustomRulesCount() {
        // observer for ips count
        IpRulesManager.getCustomIpsLiveData().observe(viewLifecycleOwner) {
            updateTotalRuleCount()
        }

        DomainRulesManager.getUniversalCustomDomainCount().observe(viewLifecycleOwner) {
            updateTotalRuleCount()
        }
    }

    private fun updateTotalRuleCount() {
        val univ = persistentState.getUniversalRulesCount()
        val ips = IpRulesManager.getCustomIpsLiveData().value ?: 0
        val doms = DomainRulesManager.getUniversalCustomDomainCount().value ?: 0
        updateRulesPageCounts(RULES_PAGE_UNIVERSAL, univ)
        updateRulesPageCounts(RULES_PAGE_IP, ips)
        updateRulesPageCounts(RULES_PAGE_DOMAIN, doms)
    }

    /**
     * Wires the swipeable rules card: pages carry the per-type rule counts as
     * plain text ("24 · universal IP rules") so a new user can tell what the
     * numbers mean at a glance, and a tap on the visible page opens the
     * matching rules screen. Swiping moves between the three rule types; the
     * dots below the pager mirror the selected page.
     */
    private fun setupFirewallRulesCard() {
        rulesPagesAdapter.onRulePageTapped = { position -> openRulesScreen(position) }
        b.fhsFirewallRulesPager.adapter = rulesPagesAdapter
        b.fhsFirewallRulesPager.getChildAt(0).overScrollMode = View.OVER_SCROLL_NEVER
        rulesPagerCallback = object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                updateRulesDots(position)
            }
        }
        b.fhsFirewallRulesPager.registerOnPageChangeCallback(rulesPagerCallback!!)
        updateRulesDots(b.fhsFirewallRulesPager.currentItem)
    }

    private fun updateRulesPageCounts(page: Int, count: Int) {
        rulesPagesAdapter.updateCount(page, compactRuleCount(count))
    }

    /** Dims the inactive dots; the selected dot stays fully opaque. */
    private fun updateRulesDots(position: Int) {
        if (view == null || !isAdded) return

        listOf(b.fhsRulesDot0, b.fhsRulesDot1, b.fhsRulesDot2).forEachIndexed { index, dot ->
            dot.alpha = if (index == position) 1f else DOT_UNSELECTED_ALPHA
        }
    }

    /** Opens the rules screen that matches the page the user tapped. */
    private fun openRulesScreen(position: Int) {
        when (position) {
            RULES_PAGE_UNIVERSAL -> {
                Logger.v(LOG_TAG_UI, "$TAG: tap on universal firewall rules page")
                startActivity(Intent(requireContext(), UniversalFirewallSettingsActivity::class.java))
                logEvent(
                    EventType.UI_NAVIGATION,
                    "HomeScreen: Universal firewall page tapped",
                    "Navigating to UniversalFirewallSettingsActivity from HomeScreenFragment"
                )
            }
            RULES_PAGE_IP -> {
                Logger.v(LOG_TAG_UI, "$TAG: tap on universal IP rules page")
                val intent = Intent(requireContext(), CustomRulesActivity::class.java)
                intent.putExtra(Constants.VIEW_PAGER_SCREEN_TO_LOAD, CustomRulesActivity.Tabs.IP_RULES.screen)
                intent.putExtra(CustomRulesActivity.INTENT_RULES, CustomRulesActivity.RULES.APP_SPECIFIC_RULES.type)
                intent.putExtra(Constants.INTENT_UID, Constants.UID_EVERYBODY)
                startActivity(intent)
                logEvent(
                    EventType.UI_NAVIGATION,
                    "HomeScreen: IP rules page tapped",
                    "Navigating to CustomRulesActivity (IP tab) from HomeScreenFragment"
                )
            }
            RULES_PAGE_DOMAIN -> {
                Logger.v(LOG_TAG_UI, "$TAG: tap on universal domain rules page")
                val intent = Intent(requireContext(), CustomRulesActivity::class.java)
                intent.putExtra(Constants.VIEW_PAGER_SCREEN_TO_LOAD, CustomRulesActivity.Tabs.DOMAIN_RULES.screen)
                intent.putExtra(CustomRulesActivity.INTENT_RULES, CustomRulesActivity.RULES.APP_SPECIFIC_RULES.type)
                intent.putExtra(Constants.INTENT_UID, Constants.UID_EVERYBODY)
                startActivity(intent)
                logEvent(
                    EventType.UI_NAVIGATION,
                    "HomeScreen: Domain rules page tapped",
                    "Navigating to CustomRulesActivity (domain tab) from HomeScreenFragment"
                )
            }
        }
    }

    private fun compactRuleCount(count: Int): String {
        if (count <= 0) return "0"
        if (count < 1000) return count.toString()
        val units = charArrayOf('K', 'M', 'B')
        var value = count
        var unit = -1
        while (value >= 1000 && unit < units.lastIndex) {
            value /= 1000
            unit++
        }
        var label = "$value${units[unit]}"
        if (label.length > MAX_RULE_BADGE_CHARS) {
            label = "${value / 10}${units[unit]}"
        }
        return label
    }

    private fun unObserveCustomRulesCount() {
        DomainRulesManager.getUniversalCustomDomainCount().removeObservers(viewLifecycleOwner)
        IpRulesManager.getCustomIpsLiveData().removeObservers(viewLifecycleOwner)
    }

    // remove firewall card related observers
    private fun unobserveUniversalStates() {
        persistentState.universalRulesCount.removeObservers(viewLifecycleOwner)
    }

    /**
     * The observers for the firewall card in the home screen, will be calling this method when the
     * VPN is active and the mode is set to either Firewall or DNS+Firewall.
     */
    private fun observeAppStates() {
        FirewallManager.getApplistObserver().observe(viewLifecycleOwner) {
            io {
                try {
                    val copy: Collection<AppInfo>
                    appRulesMutex.withLock {
                        copy = mutableListOf<AppInfo>().apply { addAll(it) }.toList()
                    }
                    val blockedCount =
                        copy.count { a ->
                            a.connectionStatus != FirewallManager.ConnectionStatus.ALLOW.id
                        }
                    val bypassCount =
                        copy.count { a ->
                            a.firewallStatus == FirewallManager.FirewallStatus.BYPASS_UNIVERSAL.id ||
                                    a.firewallStatus ==
                                    FirewallManager.FirewallStatus.BYPASS_DNS_FIREWALL.id
                        }
                    val excludedCount =
                        copy.count { a ->
                            a.firewallStatus == FirewallManager.FirewallStatus.EXCLUDE.id
                        }
                    val isolatedCount =
                        copy.count { a ->
                            a.firewallStatus == FirewallManager.FirewallStatus.ISOLATE.id
                        }
                    val allApps = copy.count()
                    val allowedApps =
                        allApps - (blockedCount + bypassCount + excludedCount + isolatedCount)
                    uiCtx {
                        b.fhsCardAllowedApps.restoreFullEmphasis(appsHeadlineSizePx)
                        b.fhsCardAllowedApps.text = allowedApps.toString()
                        b.fhsCardAllowedApps.isSelected = true
                        b.fhsAppsLabel.visibility = View.VISIBLE
                        b.fhsCardAppsAllApps.text = getString(R.string.two_argument_no_space, getString(R.string.symbol_slash), allApps.toString())
                        b.fhsCardAppsBlockedCount.text = getString(R.string.two_argument_space, blockedCount.toString(), getString(R.string.lbl_blocked).lowercase())
                        b.fhsCardAppsBlockedCount.isSelected = true
                        b.fhsCardAppsIsolatedCount.text = getString(R.string.two_argument_space, isolatedCount.toString(), getString(R.string.fapps_firewall_filter_isolate).lowercase())
                        b.fhsCardAppsIsolatedCount.isSelected = true
                        b.fhsCardAppsBypassedCount.text = getString(R.string.two_argument_space, bypassCount.toString(), getString(R.string.fapps_firewall_filter_bypass_universal).lowercase())
                        b.fhsCardAppsBypassedCount.isSelected = true
                        b.fhsCardAppsExcludedCount.text = getString(R.string.two_argument_space, excludedCount.toString(), getString(R.string.fapps_firewall_filter_excluded).lowercase())
                        b.fhsCardAppsExcludedCount.isSelected = true
                    }
                } catch (e: Exception) { // NoSuchElementException, ConcurrentModification
                    Logger.e(
                        LOG_TAG_VPN,
                        "error retrieving value from appInfos observer ${e.message}",
                        e
                    )
                }
            }
        }
    }

    // unregister all firewall related observers
    private fun unobserveAppStates() {
        FirewallManager.getApplistObserver().removeObservers(viewLifecycleOwner)
    }

    private fun handleMainScreenBtnClickEvent() {
        b.fhsDnsOnOffBtn.isEnabled = false
        delay(TimeUnit.MILLISECONDS.toMillis(UI_DELAY_MS), viewLifecycleOwner.lifecycleScope) {
            if (isAdded) {
                b.fhsDnsOnOffBtn.isEnabled = true
            }
        }

        // prompt user to disable battery optimization and restrict background data
        // disabled the battery optimization check as it's confusing for users
        if (isRestrictBackgroundActive(requireContext()) && batteryOptimizationActive(requireContext()) && !isVpnActivated) {
            showBatteryOptimizationDialog()
        }

        handleVpnActivation()
    }

    private fun handleVpnActivation() {
        if (handleAlwaysOnVpn()) return

        if (isVpnActivated) {
            stopVpnService()
        } else {
            prepareAndStartVpn()
        }
    }

    private fun batteryOptimizationActive(context: Context): Boolean {
        // check whether or not Battery Permission is Available for Device
        val bph = batteryPermissionHelper.isBatterySaverPermissionAvailable(context = context, onlyIfSupported = true)
        Logger.d(LOG_TAG_UI, "battery optimization available: $bph")
        return bph
    }

    private fun showBatteryOptimizationDialog() {
        if (!isAtleastN()) return

        val builder = MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)
        val title =
            getString(
                R.string.battery_optimization_dialog_heading,
                getString(R.string.lbl_battery_optimization)
            )
        val msg =
            getString(
                R.string.restrict_dialog_message,
                getString(R.string.lbl_battery_optimization)
            )
        builder.setTitle(title)
        builder.setMessage(msg)
        builder.setCancelable(false)
        builder.setPositiveButton(R.string.lbl_proceed) { _, _ ->
            Logger.v(LOG_TAG_UI, "launch battery optimization settings")
            batteryPermissionHelper.getPermission(requireContext(), open = true, newTask = true)
        }

        builder.setNegativeButton(R.string.lbl_dismiss) { _, _ ->
            // no-op
        }
        val dialog = builder.create()
        dialog.show()
        UIUtils.capDialogWidth(dialog)
    }

    private fun isRestrictBackgroundActive(context: Context): Boolean {
        if (!isAtleastN()) return false

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val isBackgroundRestricted = cm.restrictBackgroundStatus
        Logger.d(LOG_TAG_UI, "restrict background status: $isBackgroundRestricted")

        return if (isAtleastP()) {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            Logger.d(LOG_TAG_UI, "above P, background restricted: ${am.isBackgroundRestricted}")
            am.isBackgroundRestricted ||
                    isBackgroundRestricted == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        } else {
            isBackgroundRestricted == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        }
    }

    private fun showAlwaysOnStopDialog() {
        val builder = MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)

        builder.setTitle(R.string.always_on_dialog_stop_heading)
        if (VpnController.isVpnLockdown()) {
            builder.setMessage(
                htmlToSpannedText(getString(R.string.always_on_dialog_lockdown_stop_message))
            )
        } else {
            builder.setMessage(R.string.always_on_dialog_stop_message)
        }

        builder.setCancelable(false)
        builder.setPositiveButton(R.string.always_on_dialog_positive) { _, _ -> stopVpnService() }

        builder.setNegativeButton(R.string.lbl_cancel) { _, _ ->
            // no-op
        }

        builder.setNeutralButton(R.string.always_on_dialog_neutral) { _, _ ->
            openVpnProfile(requireContext())
        }

        val dialog = builder.create()
        dialog.show()
        UIUtils.capDialogWidth(dialog)
    }

    private fun openBottomSheet() {
        if (!isAdded || parentFragmentManager.isStateSaved) return
        val bottomSheetFragment = HomeScreenSettingBottomSheet()
        bottomSheetFragment.show(parentFragmentManager, bottomSheetFragment.tag)
    }

    private fun openFirewallAssistBottomSheet() {
        val fm = parentFragmentManager
        if (fm.isStateSaved || fm.findFragmentByTag(FirewallAssistBottomSheet.TAG) != null) {
            return
        }
        FirewallAssistBottomSheet().show(fm, FirewallAssistBottomSheet.TAG)
    }

    private fun handleAlwaysOnVpn(): Boolean {
        if (isOtherVpnHasAlwaysOn(requireContext())) {
            showAlwaysOnDisableDialog()
            return true
        }

        // if always-on is enabled and vpn is activated, show the dialog to stop the vpn #799
        if (VpnController.isAlwaysOn(requireContext()) && isVpnActivated) {
            showAlwaysOnStopDialog()
            return true
        }

        return false
    }

    private fun showAlwaysOnDisableDialog() {
        val builder = MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.always_on_dialog_heading)
        builder.setMessage(R.string.always_on_dialog)
        builder.setCancelable(false)
        builder.setPositiveButton(R.string.always_on_dialog_positive_btn) { _, _ ->
            openVpnProfile(requireContext())
        }

        builder.setNegativeButton(R.string.lbl_cancel) { _, _ ->
            // no-op
        }

        val dialog = builder.create()
        dialog.show()
        UIUtils.capDialogWidth(dialog)
    }

    override fun onResume() {
        super.onResume()
        isVpnActivated = VpnController.state().activationRequested
        updateMainButtonUi()
        handleShimmer()
        maybeAutoStartVpn()
        updateCardsUi()
        refreshTopAppsHistogram(force = true)
        syncDnsStatus()
        handleLockdownModeIfNeeded()
        startUptimeRefresh()
        syncTrafficLiveRefresh()
        refreshFirewallAssistWidget(force = true)
        //maybeShowGracePeriodDialog()
        handleRethinkAppStatus()
    }

    private fun handleRethinkAppStatus() {
        Logger.vv(LOG_TAG_UI, "handleRethinkAppStatus")
        io {
            if (isVpnActivated && shouldShowRethinkWarning()) {
                canRethinkBlockItself = true
                Logger.d(LOG_TAG_UI, "canRethinkBlockItself = true, showing warning")
                uiCtx {
                    val color = ColorUtils.setAlphaComponent(
                        UIUtils.fetchColor(requireContext(), R.attr.accentBad),
                        128 // 0-255 (128 = 50% opacity)
                    )
                    b.fhsCardAppsCv.strokeColor = color
                    b.fhsCardAppsCv.strokeWidth = (2f * requireContext().resources.displayMetrics.density).toInt()
                    //b.fhsCardAppsRethinkWarningTv?.visibility = View.VISIBLE
                    //b.fhsCardAppsRethinkWarningTv?.setTextColor(color)
                }
            } else {
                canRethinkBlockItself = false
                Logger.d(LOG_TAG_UI, "$TAG canRethinkBlockItself = false, hiding warning")
                uiCtx {
                    // cards are borderless; fully drop the warning stroke
                    b.fhsCardAppsCv.strokeWidth = 0
                    //b.fhsCardAppsRethinkWarningTv?.visibility = View.GONE
                }
            }
        }
    }

    private var uptimeRefreshJob: Job? = null
    private var assistWidgetJob: Job? = null
    private var assistWidgetRequestGen: Int = 0
    private var lastAssistFetchAt: Long = 0L

    private fun startUptimeRefresh() {
        stopUptimeRefresh()
        if (!isVpnActivated) {
            updateActiveSinceUi()
            return
        }
        uptimeRefreshJob =
            viewLifecycleOwner.lifecycleScope.launch {
                while (isActive && isAdded && view != null && isVpnActivated) {
                    updateActiveSinceUi()
                    kotlinx.coroutines.delay(UPTIME_REFRESH_INTERVAL_MS.milliseconds)
                }
            }
    }

    private fun stopUptimeRefresh() {
        uptimeRefreshJob?.cancel()
        uptimeRefreshJob = null
    }

    private fun stopAssistWidgetRefresh() {
        assistWidgetJob?.cancel()
        assistWidgetJob = null
    }

    private fun refreshFirewallAssistWidget(force: Boolean = false) {
        if (view == null || !isAdded) return
        if (!isVpnActivated) {
            stopAssistWidgetRefresh()
            assistWidgetRequestGen++
            lastAssistFetchAt = 0L
            renderAssistWidgetVpnOff()
            return
        }
        if (!persistentState.logsEnabled) {
            stopAssistWidgetRefresh()
            assistWidgetRequestGen++
            lastAssistFetchAt = 0L
            renderAssistWidgetLogsOff()
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (!force && (assistWidgetJob?.isActive == true || now - lastAssistFetchAt < ASSIST_WIDGET_REFRESH_MIN_INTERVAL_MS)) {
            return
        }
        lastAssistFetchAt = now
        val gen = ++assistWidgetRequestGen
        val ctx = requireContext()
        val unknownLabel = getString(R.string.lbl_unknown)

        assistWidgetJob?.cancel()
        assistWidgetJob =
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val snapshot =
                        loadFirewallAssistSnapshot(
                            connectionTrackerRepository = connectionTrackerRepository,
                            dnsLogRepository = dnsLogRepository,
                            appInfoRepository = appInfoRepository,
                            unknownAppLabel = unknownLabel
                        )
                    val previewPairs =
                        if (snapshot.blockedApps.isNotEmpty()) {
                            snapshot.blockedApps
                                .take(FIREWALL_ASSIST_HOME_ICON_LIMIT)
                                .map { it.packageName to it.appName }
                        } else {
                            snapshot.allowedApps
                                .take(FIREWALL_ASSIST_HOME_ICON_LIMIT)
                                .map { it.packageName to it.appName }
                        }
                    val previewDrawables =
                        withContext(Dispatchers.IO) {
                            previewPairs.map { (pkg, appName) ->
                                Utilities.getIcon(ctx, pkg, appName) ?: Utilities.getDefaultIcon(ctx)
                            }
                        }
                    if (view == null || !isAdded || gen != assistWidgetRequestGen) return@launch
                    renderAssistWidgetSnapshot(snapshot, previewDrawables)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_UI, "$TAG: err refreshing assist widget: ${e.message}")
                }
            }
    }

    private fun renderAssistWidgetVpnOff() {
        val ctx = context ?: return
        val mutedAlpha = if (isLightTheme()) 0.7f else INACTIVE_ELEMENT_ALPHA
        val mutedColor = UIUtils.fetchColor(ctx, R.attr.primaryLightColorText)
        b.fhsAssistIconStack.visibility = View.GONE
        b.fhsAssistFallbackIcon.visibility = View.VISIBLE
        b.fhsAssistFallbackIcon.setColorFilter(mutedColor)
        b.fhsAssistFallbackIcon.alpha = mutedAlpha
        b.fhsAssistLabelTxt.text = getString(R.string.firewall_mode_info_title)
        b.fhsAssistLabelTxt.setTextColor(mutedColor)
        b.fhsAssistLabelTxt.alpha = mutedAlpha
        b.fhsCardAssistLl.contentDescription =
            getString(
                R.string.two_argument_comma,
                getString(R.string.firewall_bubble_title),
                getString(R.string.lbl_inactive)
            )
    }

    private fun renderAssistWidgetLogsOff() {
        val ctx = context ?: return
        val mutedColor = UIUtils.fetchColor(ctx, R.attr.primaryLightColorText)
        b.fhsAssistIconStack.visibility = View.GONE
        b.fhsAssistFallbackIcon.visibility = View.VISIBLE
        b.fhsAssistFallbackIcon.setColorFilter(mutedColor)
        b.fhsAssistFallbackIcon.alpha = 0.85f
        b.fhsAssistLabelTxt.text = getString(R.string.firewall_mode_info_title)
        b.fhsAssistLabelTxt.setTextColor(mutedColor)
        b.fhsAssistLabelTxt.alpha = 0.85f
        b.fhsCardAssistLl.contentDescription =
            getString(
                R.string.two_argument_comma,
                getString(R.string.firewall_bubble_title),
                getString(R.string.logs_card_disabled_logs_hint)
            )
    }

    private fun renderAssistWidgetSnapshot(
        snapshot: FirewallAssistSnapshot,
        previewIcons: List<Drawable?>
    ) {
        val ctx = context ?: return
        val totalBlockedApps = snapshot.totalBlockedAppsCount
        val totalBlockedDomains = snapshot.totalBlockedDomainsCount
        val allowedCount = snapshot.allowedApps.size

        if (totalBlockedApps == 0 && totalBlockedDomains == 0 && allowedCount == 0) {
            b.fhsAssistIconStack.visibility = View.GONE
            b.fhsAssistFallbackIcon.visibility = View.VISIBLE
            b.fhsAssistFallbackIcon.setColorFilter(UIUtils.fetchColor(ctx, R.attr.accentGood))
            b.fhsAssistFallbackIcon.alpha = 1f
            b.fhsAssistLabelTxt.text = getString(R.string.firewall_mode_info_title)
            b.fhsAssistLabelTxt.setTextColor(UIUtils.fetchColor(ctx, R.attr.primaryLightColorText))
            b.fhsAssistLabelTxt.alpha = 1f
            b.fhsCardAssistLl.contentDescription =
                getString(
                    R.string.two_argument_comma,
                    getString(R.string.firewall_bubble_title),
                    getString(R.string.bubble_empty_state_title)
                )
            return
        }

        val descParts = mutableListOf<String>()
        if (totalBlockedApps > 0) {
            descParts.add(getString(R.string.assist_blocked_apps_count, totalBlockedApps))
        }
        if (totalBlockedDomains > 0) {
            descParts.add(getString(R.string.assist_blocked_domains_count, totalBlockedDomains))
        }
        if (allowedCount > 0) {
            descParts.add(
                getString(
                    R.string.two_argument_space,
                    allowedCount.toString(),
                    getString(R.string.lbl_allowed).lowercase(Locale.getDefault())
                )
            )
        }
        val summaryDesc = descParts.reduce { acc, item -> getString(R.string.two_argument_comma, acc, item) }

        if (totalBlockedApps == 0 && totalBlockedDomains > 0) {
            b.fhsAssistIconStack.visibility = View.GONE
            b.fhsAssistFallbackIcon.visibility = View.VISIBLE
            b.fhsAssistFallbackIcon.setColorFilter(UIUtils.fetchColor(ctx, R.attr.accentBad))
            b.fhsAssistFallbackIcon.alpha = 1f
            b.fhsAssistLabelTxt.text = getString(R.string.lbl_blocked)
            b.fhsAssistLabelTxt.setTextColor(UIUtils.fetchColor(ctx, R.attr.accentBad))
            b.fhsAssistLabelTxt.alpha = 1f
            b.fhsCardAssistLl.contentDescription =
                getString(
                    R.string.two_argument_comma,
                    getString(R.string.firewall_bubble_title),
                    summaryDesc
                )
            return
        }

        b.fhsAssistFallbackIcon.visibility = View.GONE
        b.fhsAssistIconStack.visibility = View.VISIBLE

        val iconViews = arrayOf(b.fhsAssistIcon0, b.fhsAssistIcon1, b.fhsAssistIcon2)
        for (i in iconViews.indices) {
            if (i < previewIcons.size) {
                iconViews[i].visibility = View.VISIBLE
                iconViews[i].setImageDrawable(previewIcons[i] ?: Utilities.getDefaultIcon(ctx))
            } else {
                iconViews[i].visibility = View.GONE
            }
        }

        val stackTotal = if (totalBlockedApps > 0) totalBlockedApps else allowedCount
        val overflow = stackTotal - FIREWALL_ASSIST_HOME_ICON_LIMIT
        if (overflow > 0) {
            b.fhsAssistOverflowTxt.visibility = View.VISIBLE
            b.fhsAssistOverflowTxt.text =
                getString(R.string.two_argument_no_space, "+", overflow.toString())
        } else {
            b.fhsAssistOverflowTxt.visibility = View.GONE
        }

        if (totalBlockedApps > 0) {
            b.fhsAssistLabelTxt.text = getString(R.string.lbl_blocked)
            b.fhsAssistLabelTxt.setTextColor(UIUtils.fetchColor(ctx, R.attr.accentBad))
        } else {
            b.fhsAssistLabelTxt.text = getString(R.string.lbl_allowed)
            b.fhsAssistLabelTxt.setTextColor(UIUtils.fetchColor(ctx, R.attr.accentGood))
        }
        b.fhsAssistLabelTxt.alpha = 1f
        b.fhsCardAssistLl.contentDescription =
            getString(
                R.string.two_argument_comma,
                getString(R.string.firewall_bubble_title),
                summaryDesc
            )
    }

    /**
     * Shows how long the VPN has been up on the protection bar using the same
     * relative-time presentation as HomeScreenSettingBottomSheet.updateUptime().
     * The label is hidden when the VPN is not running.
     */
    private fun updateActiveSinceUi() {
        if (view == null || !isAdded) return
        val uptimeMs = VpnController.uptimeMs()
        if (!isVpnActivated || uptimeMs < INIT_TIME_MS) {
            b.fhsActiveSinceTxt.visibility = View.GONE
            return
        }

        val now = System.currentTimeMillis()
        // returns a string describing 'time' as a time relative to 'now'
        val t =
            DateUtils.getRelativeTimeSpanString(
                now - uptimeMs,
                now,
                DateUtils.MINUTE_IN_MILLIS,
                DateUtils.FORMAT_ABBREV_RELATIVE
            )
        b.fhsActiveSinceTxt.visibility = View.VISIBLE
        b.fhsActiveSinceTxt.text = t
    }

    // TODO: Move this to a common utility class
    private fun getCommonUnit(bytes1: Long, bytes2: Long): String {
        val maxBytes = maxOf(bytes1, bytes2)
        return when {
            maxBytes >= TB_THRESHOLD -> "TB"
            maxBytes >= GB_THRESHOLD -> "GB"
            maxBytes >= MB_THRESHOLD -> "MB"
            maxBytes >= KB_THRESHOLD -> "KB"
            else -> "B"
        }
    }

    /**
     * Issue fix - https://github.com/celzero/rethink-app/issues/57 When the application
     * crashes/updates it goes into red waiting state. This causes confusion to the users also
     * requires click of START button twice to start the app. FIX : The check for the controller
     * state. If persistence state has vpn enabled and the VPN is not connected then the start will
     * be initiated.
     */
    @Suppress("DEPRECATION")
    private fun maybeAutoStartVpn() {
        if (isVpnActivated && !VpnController.isOn()) {
            // On API 37+, the local network permission is mandatory. Do not auto-start
            // (which is invoked from onResume and would otherwise re-prompt for the
            // permission on every resume, causing a dialog loop) when the permission is
            // missing. The user must explicitly start the VPN from the home screen button,
            // which requests the permission exactly once.
            if (isAtleast37() && !hasLocalNetworkPermission()) {
                Logger.i(LOG_TAG_VPN, "skip auto-start: local network permission missing")
                // Reset the VPN controller and persisted activation state so the
                // home-screen button reflects that the VPN is off. Without this,
                // isVpnActivated stays true (the persisted flag was set before the
                // VPN died) and the button shows STOP — but VpnController.isOn()
                // is false, so the first user tap tries to stop an already-stopped
                // VPN and the button never flips to START.
                VpnController.stop("auto-start-permission-missing", requireContext())
                persistentState.setVpnEnabled(false)
                return
            }
            // this case will happen when the app is updated or crashed
            // generate the bug report and start the vpn
            triggerBugReport()
            Logger.i(LOG_TAG_VPN, "start VPN (previous state)")
            prepareAndStartVpn()
        }
    }

    private fun triggerBugReport() {
        if (WorkScheduler.isWorkRunning(requireContext(), WorkScheduler.APP_EXIT_INFO_JOB_TAG)) {
            Logger.v(LOG_TAG_VPN, "bug report already triggered")
            return
        }

        Logger.v(LOG_TAG_VPN, "trigger bug report")
        workScheduler.scheduleOneTimeWorkForAppExitInfo()
    }

    // set the app mode to dns+firewall mode when vpn in lockdown state
    private fun handleLockdownModeIfNeeded() {
        if (VpnController.isVpnLockdown() && !appConfig.getBraveMode().isDnsFirewallMode()) {
            io { appConfig.changeBraveMode(AppConfig.BraveMode.DNS_FIREWALL.mode) }
        }
    }

    private fun handleShimmer() {
        if (!isVpnActivated) {
            startShimmer()
            return
        }

        if (VpnController.hasTunnel()) {
            stopShimmer()
        }
    }

    override fun onPause() {
        super.onPause()
        stopBorderAnimation()
        stopShimmer()
        stopUptimeRefresh()
        stopAssistWidgetRefresh()
        stopTrafficLiveRefresh()
        proxyStateListenerJob?.cancel()
        dnsStateListenerJob?.cancel()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            stopBorderAnimation()
            stopUptimeRefresh()
            stopAssistWidgetRefresh()
            stopTrafficLiveRefresh()
        } else {
            updateMainButtonUi()
            startUptimeRefresh()
            syncTrafficLiveRefresh()
            refreshFirewallAssistWidget(force = true)
        }
    }

    override fun onDestroyView() {
        stopUptimeRefresh()
        stopAssistWidgetRefresh()
        stopTrafficLiveRefresh()
        // Cancel any running jobs before the view is destroyed
        proxyStateListenerJob?.cancel()
        proxyStateListenerJob = null
        dnsStateListenerJob?.cancel()
        dnsStateListenerJob = null
        proxyStatusLiveData = null
        dnsObserverActive = false
        stopBorderAnimation()
        lastGridSignature = null
        lastGridSignatureMode = null
        // ViewPager2 keeps a global reference to its callback; unregistering
        // here prevents it from outliving the (recreated) view
        logsPagerCallback?.let { b.fhsLogsPager.unregisterOnPageChangeCallback(it) }
        logsPagerCallback = null
        logsDotsHideJob?.cancel()
        logsDotsHideJob = null
        topAppsHeaderRevertJob?.cancel()
        topAppsHeaderRevertJob = null
        trafficInspectRevertJob?.cancel()
        trafficInspectRevertJob = null
        lastTrafficPulseState = null
        rulesPagerCallback?.let { b.fhsFirewallRulesPager.unregisterOnPageChangeCallback(it) }
        rulesPagerCallback = null
        // RecyclerView unregisters its AdapterDataObserver only on adapter
        // swap; the lazy rulesPagesAdapter outlives the view, so detach it
        b.fhsFirewallRulesPager.adapter = null
        b.fhsLogsPager.adapter = null
        _logsPage?.apply {
            root.setOnClickListener(null)
            fhsLogsGrid.onSlotSelected = null
            fhsLogsAllowedHeader.setOnClickListener(null)
            fhsLogsBlockedHeader.setOnClickListener(null)
            fhsLogsToggleGroup.setOnCheckedStateChangeListener(null)
        }
        _topAppsPage?.apply {
            root.setOnClickListener(null)
            fhsTopAppsHistogram.onEntrySelected = null
            fhsTopAppsToggleGroup.setOnCheckedStateChangeListener(null)
        }
        _trafficPage?.apply {
            root.setOnClickListener(null)
            fhsTrafficChart.onSlotSelected = null
            fhsTrafficChart.onPlotStartInsetChanged = null
        }
        _logsPage = null
        _topAppsPage = null
        _trafficPage = null
        super.onDestroyView()
    }

    private fun startDnsActivity(screenToLoad: Int) {
        if (isPrivateDnsActive(requireContext())) {
            showPrivateDnsDialog()
            return
        }

        if (canStartRethinkActivity()) {
            // no need to pass value in intent, as default load to Rethink remote
            startActivity(ScreenType.RETHINK, screenToLoad)
            return
        }

        startActivity(ScreenType.DNS, screenToLoad)
        return
    }

    private fun canStartRethinkActivity(): Boolean {
        val dns = appConfig.getDnsType()
        return dns.isRethinkRemote() && !WireguardManager.oneWireGuardEnabled()
    }

    private fun showPrivateDnsDialog() {
        val builder = MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.private_dns_dialog_heading)
        builder.setMessage(R.string.private_dns_dialog_desc)
        builder.setCancelable(false)
        builder.setPositiveButton(R.string.private_dns_dialog_positive) { _, _ ->
            openNetworkSettings(requireContext(), Settings.ACTION_WIRELESS_SETTINGS)
        }

        builder.setNegativeButton(R.string.lbl_dismiss) { _, _ ->
            // no-op
        }
        val dialog = builder.create()
        dialog.show()
        UIUtils.capDialogWidth(dialog)
    }

    private fun startAppsActivity() {
        Logger.d(LOG_TAG_VPN, "Status : $isVpnActivated , BraveMode: ${appConfig.getBraveMode()}")

        // no need to check for app modes to open this activity
        // one use case: https://github.com/celzero/rethink-app/issues/611
        val intent = Intent(requireContext(), AppListActivity::class.java)
        startActivity(intent)
    }

    private fun startActivity(type: ScreenType, screenToLoad: Int = 0) {
        val intent =
            when (type) {
                ScreenType.DNS -> Intent(requireContext(), DnsDetailActivity::class.java)
                ScreenType.FIREWALL -> Intent(requireContext(), FirewallActivity::class.java)
                ScreenType.LOGS -> Intent(requireContext(), NetworkLogsActivity::class.java)
                ScreenType.RULES -> Intent(requireContext(), CustomRulesActivity::class.java)
                ScreenType.PROXY -> Intent(requireContext(), ProxySettingsActivity::class.java)
                ScreenType.ALERTS -> Intent(requireContext(), AlertsActivity::class.java)
                ScreenType.RETHINK ->
                    Intent(requireContext(), ConfigureRethinkBasicActivity::class.java)

                ScreenType.PROXY_WIREGUARD -> Intent(requireContext(), WgMainActivity::class.java)
            }
        if (type == ScreenType.RETHINK) {
            io {
                val endpoint = appConfig.getRemoteRethinkEndpoint()
                val url = endpoint?.url
                val name = endpoint?.name
                intent.putExtra(RETHINK_BLOCKLIST_NAME, name)
                intent.putExtra(RETHINK_BLOCKLIST_URL, url)
                uiCtx { startActivity(intent) }
            }
        } else {
            intent.putExtra(Constants.VIEW_PAGER_SCREEN_TO_LOAD, screenToLoad)
            startActivity(intent)
        }
    }

    private fun prepareAndStartVpn() {
        // On Android 16 (SDK 37)+ the local network access permission is mandatory for the
        // VPN tunnel to function. Request it *before* establishing the VPN; if the user denies
        // it, the VPN is not started. The flow resumes from proceedWithVpnStart() once the
        // permission result is delivered.
        if (isAtleast37() && !hasLocalNetworkPermission()) {
            requestLocalNetworkPermission()
            return
        }
        proceedWithVpnStart()
    }

    // Resumes the VPN start flow (VpnService.prepare + start) once the local network
    // permission requirement has been satisfied (or is not required).
    private fun proceedWithVpnStart() {
        if (prepareVpnService()) {
            startVpnService()
        }
    }

    private fun stopShimmer() {
        //if (!b.shimmerViewContainer1.isShimmerStarted) return

        //b.shimmerViewContainer1.stopShimmer()
    }

    private fun startShimmer() {
        val builder = Shimmer.AlphaHighlightBuilder()
        builder.setDuration(SHIMMER_DURATION_MS)
        builder.setBaseAlpha(SHIMMER_BASE_ALPHA)
        builder.setDropoff(SHIMMER_DROP_OFF)
        builder.setHighlightAlpha(SHIMMER_HIGHLIGHT_ALPHA)
        //b.shimmerViewContainer1.setShimmer(builder.build())
        //b.shimmerViewContainer1.startShimmer()
    }

    private fun stopVpnService() {
        VpnController.stop("home", requireContext())
    }

    private fun startVpnService() {
        // Hard gate: never start the VPN service without the mandatory local network
        // permission on API 37+. This is the single choke point that invokes
        // VpnController.start(), so guarding here makes the denial final regardless of
        // which caller (button, auto-start, or VPN-consent result) reached us.
        if (isAtleast37() && !hasLocalNetworkPermission()) {
            Logger.w(LOG_TAG_VPN, "startVpnService aborted: local network permission missing")
            handleLocalNetworkPermissionDenied()
            return
        }
        // runtime permission for notification (Android 13)
        getNotificationPermissionIfNeeded()
        // Use the interactive path so a stale running service can receive a
        // recovery intent when its tunnel is absent.
        VpnController.start(requireContext())
    }

    private fun getNotificationPermissionIfNeeded() {
        if (!Utilities.isAtleastT()) {
            // notification permission is needed for version 13 or above
            return
        }

        if (
            ContextCompat.checkSelfPermission(
                requireContext(),
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            // notification permission is granted to the app, do nothing
            return
        }

        if (!persistentState.shouldRequestNotificationPermission) {
            // user rejected notification permission
            Logger.w(LOG_TAG_VPN, "User rejected notification permission for the app")
            return
        }

        notificationPermissionResult.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private suspend fun shouldShowRethinkWarning(): Boolean {
        val tag = "rethink_app_status"
        // show the warning in below cases:
        // 1. Rethink is excluded from proxy, and proxy lockdown is enabled (loopback mode)
        // 2. Rethink is either blocked/isolated
        // 3. Rethink is not bypassed(Universal), and universal firewall enabled

        val loopback = persistentState.routeRethinkInRethink
        if (!loopback) {
            Logger.d(LOG_TAG_UI, "$tag not in loopback mode")
            return false
        }

        val appInfo = FirewallManager.getAppInfoByUid(rethinkUid) ?: return false

        val isProxyExcluded = appInfo.isProxyExcluded
        val isProxyLockdown = persistentState.wgGlobalLockdown
        // TODO: check if rethink is part of any active proxies, if not then we need to show
        // the warning (in case of Proxy lockdown) regardless of proxyExcluded.
        // val isAnyProxyActive = appConfig.isProxyEnabled() || RpnProxyManager.isRpnActive()
        if (isProxyExcluded && isProxyLockdown) {
            Logger.d(LOG_TAG_UI, "$tag rethink is exempted from proxy but in proxy lockdown mode")
            return true
        }
        val firewallStatus = FirewallManager.FirewallStatus.getStatus(appInfo.firewallStatus)
        val connStatus = FirewallManager.ConnectionStatus.getStatus(appInfo.connectionStatus)
        val isRethinkBlockedOrIsolated = firewallStatus.isIsolate() || !connStatus.allow()
        if (isRethinkBlockedOrIsolated) {
            Logger.d(LOG_TAG_UI, "$tag rethink is blocked or isolated")
            return true
        }
        val isAppBypass = firewallStatus.bypassUniversal() || firewallStatus.bypassDnsFirewall()
        val count =  persistentState.universalRulesCount.value
        val isAnyUnivRulesEnabled = count != null && count > 0
        if (!isAppBypass && isAnyUnivRulesEnabled) {
            Logger.d(LOG_TAG_UI, "$tag rethink is not bypassed, and universal firewall is enabled")
            return true
        }

        Logger.d(LOG_TAG_UI, "$tag rethink app, no warning needed, proxyExcluded? $isProxyExcluded, proxyLockdown? $isProxyLockdown, isAppBypass? $isAppBypass, isAnyUnivRulesEnabled? $isAnyUnivRulesEnabled")
        return false
    }

    @Throws(ActivityNotFoundException::class)
    private fun prepareVpnService(): Boolean {
        val ctx = context ?: return false
        val prepareVpnIntent: Intent? =
            try {
                // In some cases, the intent used to register the VPN service does not open the
                // application (from Android settings). This happens in some of the Android
                // versions.
                // VpnService.prepare() is now registered with requireContext() instead of context.
                // Issue #469
                Logger.i(LOG_TAG_VPN, "Preparing VPN service")
                VpnService.prepare(ctx)
            } catch (e: NullPointerException) {
                // This exception is not mentioned in the documentation, but it has been encountered
                // users and also by other developers, e.g.
                // https://stackoverflow.com/questions/45470113.
                Logger.e(LOG_TAG_VPN, "Device does not support system-wide VPN mode.", e)
                return false
            } catch (e: IllegalStateException) {
                // VpnService.prepare() throws IllegalStateException("Unavailable in lockdown
                // mode") when another VPN app is set as Always-on VPN with "Block connections
                // without VPN" enabled. See ConnectivityService.throwIfLockdownEnabled().
                Logger.e(LOG_TAG_VPN, "VPN is in lockdown mode, cannot prepare VPN service.", e)
                showToastUiCentered(
                    ctx,
                    getString(R.string.hsf_vpn_lockdown_prepare_failure),
                    Toast.LENGTH_LONG
                )
                return false
            } catch (e: SecurityException) {
                // On some OEM multi-user / cloned-app environments, VpnManagerService rejects
                // prepareVpn() with SecurityException ("<pkg> does not belong to uid <uid>").
                Logger.e(LOG_TAG_VPN, "SecurityException preparing VPN service: ${e.message}", e)
                showToastUiCentered(
                    ctx,
                    getString(R.string.hsf_vpn_prepare_failure),
                    Toast.LENGTH_LONG
                )
                return false
            }
        // If the VPN.prepare() is not null, then the first time VPN dialog is shown, Show info
        // dialog before that.
        if (prepareVpnIntent != null) {
            Logger.i(LOG_TAG_VPN, "VPN service is prepared")
            showFirstTimeVpnDialog(prepareVpnIntent)
            return false
        }
        Logger.i(LOG_TAG_VPN, "VPN service is prepared, starting VPN service")
        return true
    }

    private fun showFirstTimeVpnDialog(prepareVpnIntent: Intent) {
        val builder = MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.hsf_vpn_dialog_header)
        builder.setMessage(R.string.hsf_vpn_dialog_message)
        builder.setCancelable(false)
        builder.setPositiveButton(R.string.lbl_proceed) { _, _ ->
            try {
                startForResult.launch(prepareVpnIntent)
            } catch (e: ActivityNotFoundException) {
                Logger.e(LOG_TAG_VPN, "Activity not found to start VPN service", e)
                showToastUiCentered(
                    requireContext(),
                    getString(R.string.hsf_vpn_prepare_failure),
                    Toast.LENGTH_LONG
                )
            }
        }

        builder.setNegativeButton(R.string.lbl_cancel) { _, _ ->
            // no-op
        }
        val dialog = builder.create()
        dialog.show()
        UIUtils.capDialogWidth(dialog)
    }

    private fun registerForActivityResult() {
        startForResult =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result: ActivityResult ->
                when (result.resultCode) {
                    Activity.RESULT_OK -> {
                        startVpnService()
                    }
                    Activity.RESULT_CANCELED -> {
                        showToastUiCentered(
                            requireContext(),
                            getString(R.string.hsf_vpn_prepare_failure),
                            Toast.LENGTH_LONG
                        )
                    }
                    else -> {
                        stopVpnService()
                    }
                }
            }

        // Sets up permissions request launcher.
        notificationPermissionResult =
            registerForActivityResult(ActivityResultContracts.RequestPermission()) {
                persistentState.shouldRequestNotificationPermission = it
                if (it) {
                    Logger.i(LOG_TAG_UI, "User accepted notification permission")
                } else {
                    Logger.w(LOG_TAG_UI, "User rejected notification permission")
                    Snackbar.make(
                        requireActivity().findViewById<View>(android.R.id.content).rootView,
                        getString(R.string.hsf_notification_permission_failure),
                        Snackbar.LENGTH_LONG
                    )
                        .show()
                }
            }

        localNetworkPermissionResult =
            registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                if (granted) {
                    Logger.i(LOG_TAG_UI, "User accepted local network permission")
                    // Permission granted; resume the VPN start flow that was deferred in
                    // prepareAndStartVpn().
                    proceedWithVpnStart()
                } else {
                    Logger.w(LOG_TAG_UI, "User rejected local network permission")
                    handleLocalNetworkPermissionDenied()
                }
            }
    }

    @RequiresApi(Build.VERSION_CODES.CINNAMON_BUN)
    private fun hasLocalNetworkPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.ACCESS_LOCAL_NETWORK
        ) == PackageManager.PERMISSION_GRANTED
    }

    @RequiresApi(Build.VERSION_CODES.CINNAMON_BUN)
    private fun requestLocalNetworkPermission() {
        Logger.i(LOG_TAG_UI, "Requesting local network permission before starting VPN")
        localNetworkPermissionResult.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    /**
     * Handles the case where the mandatory local network access permission (API 37+) has been
     * denied. The VPN cannot function without it, so this:
     *  1. Disables the VPN itself - stopping the service if running and resetting the persistent
     *     activation flag so the UI reflects the actual (disabled) state and auto-start does not
     *     loop on the next resume.
     *  2. Shows an explanatory dialog offering to open the app's permission settings, since once
     *     the user has selected "Don't ask again" the system permission prompt can no longer be
     *     shown and granting must happen from Settings.
     */
    private fun handleLocalNetworkPermissionDenied() {
        Logger.w(LOG_TAG_VPN, "Local network permission denied; disabling VPN")
        // Disable the VPN itself: stop the service if it is running and reset the persistent
        // activation flag. setVpnEnabled(false) posts to vpnEnabledLiveData, which observeVpnState
        // consumes to set isVpnActivated = false (button flips back to START) and prevents
        // maybeAutoStartVpn() from re-driving the permission prompt on the next onResume.
        VpnController.stop("local-network-permission-denied", requireContext())
        persistentState.setVpnEnabled(false)
        showLocalNetworkPermissionDialog()
    }

    private fun showLocalNetworkPermissionDialog() {
        val builder = MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)
        builder.setTitle(R.string.hsf_local_network_permission_dialog_heading)
        val appName = if (Utilities.isAlphaBuild()) getString(R.string.app_name_alpha) else getString(R.string.app_name)
        builder.setMessage(
            getString(
                R.string.hsf_local_network_permission_dialog_message,
                appName
            )
        )
        builder.setCancelable(false)
        builder.setPositiveButton(R.string.lbl_proceed) { _, _ ->
            // Route the user to the app's permission settings page so they can grant the
            // permission; the in-app system prompt may no longer be shown if "Don't ask again"
            // was selected.
            openAppInfo(requireContext())
        }
        builder.setNegativeButton(R.string.lbl_dismiss) { _, _ ->
            // no-op; the VPN remains disabled until the user grants the permission and starts it.
        }
        val dialog = builder.create()
        dialog.show()
        UIUtils.capDialogWidth(dialog)
    }

    // Sets the UI DNS status on/off.
    private fun syncDnsStatus() {
        if (view == null || !isAdded) return
        val ctx = context ?: return
        if (canRethinkBlockItself) {
            b.fhsProtectionLevelTxt.text = getString(R.string.rethink_home_screen_warning).capitalizeWords()
            return
        }
        val vpnState = VpnController.state()
        // Change status and explanation text
        var statusId: Int
        val privateDnsMode: Utilities.PrivateDnsMode = getPrivateDnsMode(ctx)

        if (vpnState.on) {
            statusId = if (appConfig.getBraveMode().isFirewallMode()) {
                UIUtils.getDnsStatusStringRes(Transaction.Status.COMPLETE.id)
            } else {
                R.string.status_protected
            }
        } else if (isVpnActivated) {
            statusId = R.string.status_waiting
        } else if (isAnotherVpnActive()) {
            statusId = R.string.status_exposed
        } else {
            statusId =
                when (privateDnsMode) {
                    Utilities.PrivateDnsMode.STRICT -> R.string.status_strict
                    else -> R.string.status_exposed
                }
        }

        if (statusId == R.string.status_protected) {
            val activeProxyCount =
                (if (appConfig.isWireGuardEnabled()) 1 else 0) +
                    (if (appConfig.isOrbotProxyEnabled()) 1 else 0) +
                    (if (appConfig.isCustomHttpProxyEnabled()) 1 else 0) +
                    (if (appConfig.isCustomSocks5Enabled()) 1 else 0)
            val privateDnsActive = isPrivateDnsActive(ctx)
            statusId = when {
                RpnProxyManager.isRpnActive() -> R.string.status_protected_with_rpn
                appConfig.getBraveMode().isDnsMode() && privateDnsActive ->
                    R.string.status_protected_with_private_dns
                appConfig.getBraveMode().isDnsMode() -> R.string.status_protected
                activeProxyCount >= 2 && privateDnsActive ->
                    R.string.status_protected_with_proxy_private_dns
                activeProxyCount >= 2 -> R.string.status_protected_with_proxy
                appConfig.isOrbotProxyEnabled() && privateDnsActive ->
                    R.string.status_protected_with_tor_private_dns
                appConfig.isOrbotProxyEnabled() -> R.string.status_protected_with_tor
                appConfig.isCustomSocks5Enabled() && privateDnsActive ->
                    R.string.status_protected_with_socks5_private_dns
                appConfig.isCustomHttpProxyEnabled() && privateDnsActive ->
                    R.string.status_protected_with_http_private_dns
                appConfig.isWireGuardEnabled() && privateDnsActive ->
                    R.string.status_protected_with_wg_private_dns
                appConfig.isWireGuardEnabled() -> R.string.status_protected_with_wg
                appConfig.isCustomHttpProxyEnabled() -> R.string.status_protected_with_http
                appConfig.isCustomSocks5Enabled() -> R.string.status_protected_with_socks5
                privateDnsActive -> R.string.status_protected_with_private_dns
                else -> R.string.status_protected
            }
        }

        if (persistentState.wgGlobalLockdown) {
            val stat = getString(statusId).lowercase()
            val s  = stat.replaceFirst(getString(R.string.status_protected), getString(R.string.firewall_rule_global_lockdown), true).capitalizeWords()
            b.fhsProtectionLevelTxt.text = s
        } else {
            val s = getString(statusId).capitalizeWords()
            b.fhsProtectionLevelTxt.text = s
        }
        val isUnderlyingVpnNwEmpty = VpnController.isUnderlyingVpnNetworkEmpty()
        if (isUnderlyingVpnNwEmpty) {
            b.fhsProtectionLevelTxt.text = getString(R.string.status_no_network).capitalizeWords()
        }
        updateActiveSinceUi()
    }

    private fun isAnotherVpnActive(): Boolean {
        val ctx = context ?: return false
        return try {
            val connectivityManager =
                ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val activeNetwork = connectivityManager.activeNetwork ?: return false
            val capabilities =
                connectivityManager.getNetworkCapabilities(activeNetwork)
                    ?: // It's not clear when this can happen, but it has occurred for at least one
                    // user.
                    return false
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } catch (e: SecurityException) {
            // Fix: Handle SecurityException that can occur when calling getNetworkCapabilities()
            // on certain devices/Android versions or when app lacks proper permissions
            Logger.e(LOG_TAG_VPN, "SecurityException checking VPN status: ${e.message}", e)
            false
        } catch (e: Exception) {
            // Catch any other unexpected exceptions
            Logger.e(LOG_TAG_VPN, "err checking VPN status: ${e.message}", e)
            false
        }
    }

    /**
     * Updates the [android.widget.TextView] text with a smooth crossfade so the transition
     * from the old value to [newText] is never a jarring snap.  If the text is already equal
     * the view is left untouched to avoid unnecessary animation work.
     */
    private fun android.widget.TextView.setTextAnimated(newText: String) {
        if (text?.toString() == newText) return
        animate()
            .alpha(0f)
            .setDuration(TEXT_FADE_DURATION_MS)
            .withEndAction {
                text = newText
                animate()
                    .alpha(1f)
                    .setDuration(TEXT_FADE_DURATION_MS)
                    .start()
            }
            .start()
    }

    /**
     * Shrinks and dims a card headline for its feature's inactive state so the
     * "off" hint reads as a subtle status indicator rather than a headline.
     */
    private fun android.widget.TextView.applyLowEmphasis(activeSizePx: Float) {
        if (activeSizePx <= 0f) return
        setTextSize(TypedValue.COMPLEX_UNIT_PX, activeSizePx * INACTIVE_TEXT_SCALE)
        // higher alpha in light mode for readability
        alpha = if (isLightTheme()) 0.7f else INACTIVE_ELEMENT_ALPHA
    }

    private fun isLightTheme(): Boolean {
        return Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
    }

    private fun isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
    }

    /** Restores a card headline to its captured active-state emphasis. */
    private fun android.widget.TextView.restoreFullEmphasis(activeSizePx: Float) {
        if (activeSizePx <= 0f) return
        setTextSize(TypedValue.COMPLEX_UNIT_PX, activeSizePx)
        alpha = 1f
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

    private fun ui(n: String, f: suspend () -> Unit): Job {
        val mainCtx = CoroutineName(n) + Dispatchers.Main
        return lifecycleScope.launch(mainCtx) {
            if (isAdded && view != null) { f() }
        }
    }
}
