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

import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.celzero.bravedns.R
import com.celzero.bravedns.database.RemoteServiceLogRepository
import com.celzero.bravedns.databinding.BottomsheetRpnRemoteServiceBinding
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.net.go.RemoteServiceStartResult
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.ui.activity.RemoteServiceLogsActivity
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import kotlin.time.Duration.Companion.milliseconds

class RpnRemoteServiceBottomSheet : BaseBottomSheetDialogFragment() {

    private var _binding: BottomsheetRpnRemoteServiceBinding? = null
    private val b
        get() = checkNotNull(_binding) { "Binding accessed outside of view lifecycle" }

    private val persistentState by inject<PersistentState>()
    private val remoteServiceLogRepository by inject<RemoteServiceLogRepository>()

    private var mode: Mode = Mode.SOCKS5

    private val running = linkedMapOf<GoVpnAdapter.RemoteServiceType, Int?>()
    private val addresses = mutableMapOf<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>()
    private val failed = mutableSetOf<GoVpnAdapter.RemoteServiceType>()

    private var hasTunnel = true
    private var isRpnActive = true
    private var isTransitioning = false
    private var isStopping = false

    private var lanIp = ""

    private var statusPollJob: Job? = null

    private var suppressChipCallback = false

    enum class Mode(val types: List<GoVpnAdapter.RemoteServiceType>, val captionRes: Int) {
        SOCKS5(
            listOf(GoVpnAdapter.RemoteServiceType.SOCKS5),
            R.string.rpn_remote_service_caption_socks5
        ),
        HTTP(
            listOf(GoVpnAdapter.RemoteServiceType.HTTP),
            R.string.rpn_remote_service_caption_http
        ),
        BOTH(
            listOf(GoVpnAdapter.RemoteServiceType.SOCKS5, GoVpnAdapter.RemoteServiceType.HTTP),
            R.string.rpn_remote_service_caption_both
        )
    }

    companion object {
        const val TAG = "RpnRemoteSvcBtmSheet"

        const val RESULT_KEY = "rpn_remote_service_state_changed"

        private const val STATUS_POLL_INTERVAL_MS = 1_500L

        fun newInstance(): RpnRemoteServiceBottomSheet = RpnRemoteServiceBottomSheet()
    }

    private fun isDarkThemeOn(): Boolean =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES

    override fun getTheme(): Int =
        Themes.getBottomSheetCurrentTheme(isDarkThemeOn(), persistentState.theme)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomsheetRpnRemoteServiceBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        dialog?.window?.let { window ->
            Themes.applyBottomSheetSystemBarAppearance(window, isDarkThemeOn(), persistentState.theme)
        }

        dialog?.setOnShowListener {
            val sheet = dialog?.findViewById<View>(
                com.google.android.material.R.id.design_bottom_sheet
            ) ?: return@setOnShowListener
            BottomSheetBehavior.from(sheet).state = BottomSheetBehavior.STATE_EXPANDED
        }

        b.rmtModeChips.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressChipCallback) return@setOnCheckedStateChangeListener
            val checked = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            onModeClicked(modeFor(checked))
        }
        b.rmtSocks5Copy.setOnClickListener { onCopyClicked(GoVpnAdapter.RemoteServiceType.SOCKS5) }
        b.rmtHttpCopy.setOnClickListener { onCopyClicked(GoVpnAdapter.RemoteServiceType.HTTP) }
        b.rmtStartStop.setOnClickListener { onStartStopClicked() }
        b.rmtSettings.setOnClickListener { onSettingsClicked() }
        b.rmtLogs.setOnClickListener { openRemoteServiceLogs() }
        b.rmtInfo.setOnClickListener { showInfoDialog() }

        remoteServiceLogRepository.activeCount().observe(viewLifecycleOwner) { activeCount ->
            b.rmtLogsSummary.text = if (activeCount > 0) {
                getString(R.string.rpn_remote_service_logs_active_subtitle, activeCount)
            } else {
                getString(R.string.rpn_remote_service_logs_subtitle)
            }
        }

        parentFragmentManager.setFragmentResultListener(
            RpnRemoteServiceSettingsBottomSheet.RESULT_KEY,
            viewLifecycleOwner
        ) { _, _ -> render() }

        probe()
    }

    override fun onDismiss(dialog: DialogInterface) {
        notifyStateChanged()
        super.onDismiss(dialog)
    }

    override fun onStop() {
        stopPolling()
        super.onStop()
    }

    override fun onDestroyView() {
        stopPolling()
        _binding = null
        super.onDestroyView()
    }

    /** Tells the host fragment to re-read live service state (e.g. the quick-settings tile). */
    private fun notifyStateChanged() {
        if (!isAdded) return
        parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle())
    }

    /**
     * Rebuilds the whole UI from live state: tunnel presence plus per-type service status.
     */
    private fun probe() {
        viewLifecycleOwner.lifecycleScope.launch {
            val tunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
            val rpnActive = withContext(Dispatchers.IO) { RpnProxyManager.isRpnActive() }
            val live = linkedMapOf<GoVpnAdapter.RemoteServiceType, Int?>()
            for (type in GoVpnAdapter.RemoteServiceType.entries) {
                val status = withContext(Dispatchers.IO) { VpnController.remoteServiceStatus(type) }
                if (status != null && !GoVpnAdapter.isRemoteServiceStopped(status)) {
                    live[type] = status
                }
            }
            val infos = withContext(Dispatchers.IO) {
                live.keys.associateWith { VpnController.remoteServiceInfo(it) }
            }
            val lan = withContext(Dispatchers.IO) { VpnController.getRemoteServiceLanIp().orEmpty() }
            if (!isAdded) return@launch
            hasTunnel = tunnel
            isRpnActive = rpnActive
            running.clear()
            running.putAll(live)
            addresses.clear()
            infos.forEach { (type, info) -> info?.let { addresses[type] = it } }
            when {
                running.containsKey(GoVpnAdapter.RemoteServiceType.SOCKS5) &&
                    running.containsKey(GoVpnAdapter.RemoteServiceType.HTTP) -> mode = Mode.BOTH
                running.containsKey(GoVpnAdapter.RemoteServiceType.HTTP) -> mode = Mode.HTTP
                running.containsKey(GoVpnAdapter.RemoteServiceType.SOCKS5) -> mode = Mode.SOCKS5
            }
            failed.clear()
            lanIp = lan
            Logger.v(LOG_TAG_UI, "$TAG: probed tunnel=$tunnel, rpn=$rpnActive, running=${live.keys}, lan=$lan")
            render()
            if (running.isNotEmpty()) pollStatus() else stopPolling()
        }
    }

    private fun modeFor(chipId: Int): Mode {
        return when (chipId) {
            R.id.rmt_chip_http -> Mode.HTTP
            R.id.rmt_chip_both -> Mode.BOTH
            else -> Mode.SOCKS5
        }
    }

    private fun onModeClicked(newMode: Mode) {
        if (isTransitioning || !hasTunnel || !isRpnActive || newMode == mode) {
            renderModeChips()
            return
        }

        if (running.isNotEmpty()) {
            restartWithMode(newMode)
        } else {
            mode = newMode
            render()
        }
    }

    private fun onSettingsClicked() {
        if (!hasTunnel || !isRpnActive || isTransitioning || running.isNotEmpty()) return
        if (parentFragmentManager.findFragmentByTag(RpnRemoteServiceSettingsBottomSheet.TAG) != null) return
        RpnRemoteServiceSettingsBottomSheet.newInstance(mode.types.first())
            .show(parentFragmentManager, RpnRemoteServiceSettingsBottomSheet.TAG)
    }

    private fun openRemoteServiceLogs() {
        startActivity(Intent(requireContext(), RemoteServiceLogsActivity::class.java))
    }

    private fun showInfoDialog() {
        MaterialAlertDialogBuilder(requireContext(), R.style.App_Dialog_NoDim)
            .setTitle(R.string.rpn_remote_service_info_title)
            .setMessage(R.string.rpn_remote_service_info_body)
            .setPositiveButton(R.string.lbl_dismiss, null)
            .show()
    }

    private fun onStartStopClicked() {
        if (isTransitioning || !hasTunnel || !isRpnActive) return
        if (running.isNotEmpty()) {
            stopService()
        } else {
            if (lanIp.isBlank()) {
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.rpn_remote_service_no_wifi),
                    Toast.LENGTH_SHORT
                )
                return
            }
            startService()
        }
    }

    private fun startService() {
        val targetMode = mode
        val configs = validateConfigsFor(targetMode) ?: return
        launchStart(targetMode, configs, stopFirst = false)
    }

    private fun stopService() {
        isTransitioning = true
        isStopping = true
        render()
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) { VpnController.stopAllRemoteServices() }
            if (!isAdded) return@launch
            isTransitioning = false
            isStopping = false
            running.clear()
            addresses.clear()
            failed.clear()
            stopPolling()
            render()
            notifyStateChanged()
        }
    }

    private fun restartWithMode(newMode: Mode) {
        val configs = validateConfigsFor(newMode)
        if (configs == null) {
            renderModeChips()
            return
        }
        launchStart(newMode, configs, stopFirst = true)
    }

    private fun validateConfigsFor(
        targetMode: Mode
    ): Map<GoVpnAdapter.RemoteServiceType, RemoteServiceConfig>? {
        val resolved = linkedMapOf<GoVpnAdapter.RemoteServiceType, RemoteServiceConfig>()
        for (type in targetMode.types) {
            val config = configFor(type)
            if (config == null) {
                Logger.w(LOG_TAG_UI, "$TAG: invalid persisted config for $type")
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.rpn_remote_service_failed),
                    Toast.LENGTH_SHORT
                )
                return null
            }
            resolved[type] = config
        }
        if (targetMode == Mode.BOTH) {
            val socks = resolved.getValue(GoVpnAdapter.RemoteServiceType.SOCKS5)
            val http = resolved.getValue(GoVpnAdapter.RemoteServiceType.HTTP)
            if (RemoteServiceConfig.hasPortConflict(socks.port, http.port)) {
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.rpn_remote_service_error_same_port),
                    Toast.LENGTH_SHORT
                )
                return null
            }
        }
        return resolved
    }

    private fun launchStart(
        targetMode: Mode,
        configs: Map<GoVpnAdapter.RemoteServiceType, RemoteServiceConfig>,
        stopFirst: Boolean
    ) {
        isTransitioning = true
        isStopping = false
        if (stopFirst) {
            running.clear()
            addresses.clear()
            failed.clear()
            mode = targetMode
        }
        render()
        viewLifecycleOwner.lifecycleScope.launch {
            if (stopFirst) {
                withContext(Dispatchers.IO) { VpnController.stopAllRemoteServices() }
            }
            val started = linkedMapOf<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>()
            val failedTypes = linkedSetOf<GoVpnAdapter.RemoteServiceType>()
            var abortResult: RemoteServiceStartResult? = null
            var verifiedLan = ""
            for (type in targetMode.types) {
                val res = withContext(Dispatchers.IO) {
                    VpnController.startRemoteService(type, configs.getValue(type))
                }
                when (res) {
                    is RemoteServiceStartResult.Started -> {
                        started[type] = res.info
                        verifiedLan = res.lanIp
                    }
                    RemoteServiceStartResult.Failed -> failedTypes.add(type)
                    RemoteServiceStartResult.NoTunnel,
                    RemoteServiceStartResult.RpnInactive,
                    RemoteServiceStartResult.NoWifi -> {
                        abortResult = res
                        break
                    }
                }
            }
            if (abortResult != null) {
                withContext(Dispatchers.IO) { VpnController.stopAllRemoteServices() }
            }
            if (!isAdded) return@launch
            isTransitioning = false
            if (abortResult != null) {
                applyAbortResult(abortResult)
            } else {
                hasTunnel = true
                isRpnActive = true
                if (verifiedLan.isNotEmpty()) {
                    lanIp = verifiedLan
                }
                running.clear()
                addresses.clear()
                failed.clear()
                started.forEach { (type, info) ->
                    running[type] = null
                    addresses[type] = info
                }
                failed.addAll(failedTypes)
                if (failedTypes.isNotEmpty()) {
                    Logger.w(LOG_TAG_UI, "$TAG: startRemoteService failed for $failedTypes (mode=$targetMode)")
                    Utilities.showToastUiCentered(
                        requireContext(),
                        getString(R.string.rpn_remote_service_failed),
                        Toast.LENGTH_SHORT
                    )
                }
            }
            render()
            notifyStateChanged()
            if (running.isNotEmpty()) pollStatus() else stopPolling()
        }
    }

    private fun applyAbortResult(res: RemoteServiceStartResult) {
        running.clear()
        addresses.clear()
        failed.clear()
        when (res) {
            RemoteServiceStartResult.NoTunnel -> {
                hasTunnel = false
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.settings_socks5_vpn_disabled_error),
                    Toast.LENGTH_SHORT
                )
            }
            RemoteServiceStartResult.RpnInactive -> {
                isRpnActive = false
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.rpn_remote_service_no_rpn),
                    Toast.LENGTH_SHORT
                )
            }
            RemoteServiceStartResult.NoWifi -> {
                lanIp = ""
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.rpn_remote_service_no_wifi),
                    Toast.LENGTH_SHORT
                )
            }
            is RemoteServiceStartResult.Started,
            RemoteServiceStartResult.Failed -> Unit
        }
    }

    /** Builds the config the given type will start with from the persisted settings. */
    private fun configFor(target: GoVpnAdapter.RemoteServiceType): RemoteServiceConfig? {
        val isSocks5 = target == GoVpnAdapter.RemoteServiceType.SOCKS5
        val config = RemoteServiceConfig(
            port = if (isSocks5) persistentState.remoteSvcSocks5Port else persistentState.remoteSvcHttpPort,
            userName = (if (isSocks5) persistentState.remoteSvcSocks5User else persistentState.remoteSvcHttpUser).trim(),
            password = if (isSocks5) persistentState.remoteSvcSocks5Password else persistentState.remoteSvcHttpPassword
        )
        return if (config.isValid) config else null
    }

    private fun pollStatus() {
        stopPolling()
        statusPollJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive && isAdded && running.isNotEmpty() && !isTransitioning) {
                val keys = running.keys.toList()
                val (currentLan, polled) = withContext(Dispatchers.IO) {
                    val ip = VpnController.getRemoteServiceLanIp().orEmpty()
                    val states = keys.associateWith { type ->
                        VpnController.remoteServiceStatus(type) to VpnController.remoteServiceInfo(type)
                    }
                    ip to states
                }
                if (!isAdded) return@launch
                lanIp = currentLan
                if (currentLan.isEmpty()) {
                    withContext(Dispatchers.IO) { VpnController.stopAllRemoteServices() }
                    running.clear()
                    addresses.clear()
                    failed.clear()
                    hasTunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
                    isRpnActive = withContext(Dispatchers.IO) { RpnProxyManager.isRpnActive() }
                    stopPolling()
                    render()
                    notifyStateChanged()
                    return@launch
                }
                var removedAny = false
                polled.forEach { (type, pair) ->
                    val (status, info) = pair
                    if (status == null || GoVpnAdapter.isRemoteServiceStopped(status)) {
                        if (GoVpnAdapter.isRemoteServiceStopped(status)) {
                            withContext(Dispatchers.IO) { VpnController.stopRemoteService(type) }
                        }
                        running.remove(type)
                        addresses.remove(type)
                        removedAny = true
                    } else {
                        running[type] = status
                        if (info != null) {
                            addresses[type] = info
                        }
                    }
                }
                if (running.isEmpty()) {
                    hasTunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
                    isRpnActive = withContext(Dispatchers.IO) { RpnProxyManager.isRpnActive() }
                    if (!hasTunnel || !isRpnActive) {
                        failed.clear()
                    }
                    stopPolling()
                    render()
                    notifyStateChanged()
                    return@launch
                }
                if (removedAny) {
                    notifyStateChanged()
                }
                render()
                delay(STATUS_POLL_INTERVAL_MS.milliseconds)
            }
        }
    }

    private fun stopPolling() {
        statusPollJob?.cancel()
        statusPollJob = null
    }

    /** Single render entry point; UI is a pure function of the fields above. */
    private fun render() {
        val anyRunning = running.isNotEmpty()

        renderHero(anyRunning)

        b.rmtProgress.isVisible = isTransitioning

        renderModeChips()
        renderSettingsRow()

        renderEndpoint(GoVpnAdapter.RemoteServiceType.SOCKS5)
        renderEndpoint(GoVpnAdapter.RemoteServiceType.HTTP)

        val hints = buildList {
            if (running.containsKey(GoVpnAdapter.RemoteServiceType.SOCKS5)) {
                val url = displayUrl(GoVpnAdapter.RemoteServiceType.SOCKS5)
                if (url.isNotEmpty()) {
                    add(getString(R.string.rpn_remote_service_hint_socks5, url))
                }
            }
            if (running.containsKey(GoVpnAdapter.RemoteServiceType.HTTP)) {
                val url = displayUrl(GoVpnAdapter.RemoteServiceType.HTTP)
                if (url.isNotEmpty()) {
                    add(getString(R.string.rpn_remote_service_hint_http, url))
                }
            }
        }
        b.rmtUsageHint.isVisible = hints.isNotEmpty()
        b.rmtHintText.text = hints.joinToString("\n")

        val readyToUse = hasTunnel && isRpnActive
        val canStart = readyToUse && lanIp.isNotEmpty()
        val actionEnabled = !isTransitioning && (anyRunning || canStart)
        b.rmtStartStop.isVisible = readyToUse
        b.rmtStartStop.isEnabled = actionEnabled
        b.rmtStartStop.alpha = if (actionEnabled) 1f else 0.5f
        if (anyRunning) {
            b.rmtStartStop.text = getString(R.string.always_on_dialog_positive)
            b.rmtStartStop.backgroundTintList = ColorStateList.valueOf(resolveAttrColor(R.attr.accentBad))
        } else {
            b.rmtStartStop.text = getString(R.string.rpn_remote_service_start)
            b.rmtStartStop.backgroundTintList = ColorStateList.valueOf(resolveAttrColor(R.attr.accentGood))
        }
    }

    /** Hero card: status dot + title + hint; the dot is the only colour on the card. */
    private fun renderHero(anyRunning: Boolean) {
        val dotRes: Int
        when {
            !hasTunnel -> {
                dotRes = R.drawable.dot_red
                b.rmtHeroTitle.text = getString(R.string.settings_socks5_vpn_disabled_error)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_no_tunnel_hint)
                b.rmtHeroHint.isVisible = true
            }
            !isRpnActive -> {
                dotRes = R.drawable.dot_red
                b.rmtHeroTitle.text = getString(R.string.rpn_remote_service_no_rpn)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_no_rpn_hint)
                b.rmtHeroHint.isVisible = true
            }
            isTransitioning && !isStopping -> {
                dotRes = R.drawable.dot_yellow
                b.rmtHeroTitle.text = getString(R.string.rpn_remote_service_hero_starting)
                b.rmtHeroHint.isVisible = false
            }
            isTransitioning && isStopping -> {
                dotRes = R.drawable.dot_yellow
                b.rmtHeroTitle.text = getString(R.string.rpn_remote_service_hero_stopping)
                b.rmtHeroHint.isVisible = false
            }
            anyRunning -> {
                dotRes = R.drawable.dot_green
                b.rmtHeroTitle.text = getString(R.string.rpn_remote_service_hero_listening)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_hero_listening_hint)
                b.rmtHeroHint.isVisible = true
            }
            lanIp.isBlank() -> {
                dotRes = R.drawable.dot_red
                b.rmtHeroTitle.text = getString(R.string.rpn_remote_service_no_wifi)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_no_wifi_hint)
                b.rmtHeroHint.isVisible = true
            }
            else -> {
                dotRes = R.drawable.dot_yellow
                b.rmtHeroTitle.text = getString(R.string.rpn_remote_service_hero_stopped)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_hero_stopped_hint)
                b.rmtHeroHint.isVisible = true
            }
        }
        b.rmtHeroDot.setBackgroundResource(dotRes)
    }

    /** Selected mode chip is kept in sync with [mode]; chips are inert without a tunnel. */
    private fun renderModeChips() {
        val enabled = hasTunnel && isRpnActive && !isTransitioning
        b.rmtModeChips.alpha = if (enabled) 1f else 0.5f
        b.rmtChipSocks5.isEnabled = enabled
        b.rmtChipHttp.isEnabled = enabled
        b.rmtChipBoth.isEnabled = enabled
        suppressChipCallback = true
        val target = when (mode) {
            Mode.SOCKS5 -> b.rmtChipSocks5
            Mode.HTTP -> b.rmtChipHttp
            Mode.BOTH -> b.rmtChipBoth
        }
        target.isChecked = true
        suppressChipCallback = false
        b.rmtModeCaption.text = getString(mode.captionRes)
    }

    // settings only apply on the next start, so the row is locked while anything runs
    private fun renderSettingsRow() {
        val editable = hasTunnel && isRpnActive && !isTransitioning && running.isEmpty()
        b.rmtSettings.isClickable = editable
        b.rmtSettings.isEnabled = editable
        b.rmtSettings.alpha = if (editable) 1f else 0.5f
        b.rmtSettingsChevron.isVisible = editable
        b.rmtSettingsLock.isVisible = !editable
        b.rmtSettingsSummary.text = if (editable) settingsSummary() else lockedSummary()
    }

    private fun lockedSummary(): String {
        return when {
            !hasTunnel -> getString(R.string.settings_socks5_vpn_disabled_error)
            !isRpnActive -> getString(R.string.rpn_remote_service_no_rpn)
            else -> getString(R.string.rpn_remote_service_settings_locked_hint)
        }
    }

    private fun settingsSummary(): String {
        return when (mode) {
            Mode.SOCKS5 -> typeSummary(GoVpnAdapter.RemoteServiceType.SOCKS5)
            Mode.HTTP -> typeSummary(GoVpnAdapter.RemoteServiceType.HTTP)
            Mode.BOTH -> {
                val socksSummary = getString(
                    R.string.two_argument_colon,
                    getString(R.string.lbl_socks5),
                    portSummary(persistentState.remoteSvcSocks5Port)
                )
                val httpSummary = getString(
                    R.string.two_argument_colon,
                    getString(R.string.lbl_http),
                    portSummary(persistentState.remoteSvcHttpPort)
                )
                getString(R.string.two_argument_dot, socksSummary, httpSummary)
            }
        }
    }

    private fun typeSummary(type: GoVpnAdapter.RemoteServiceType): String {
        val isSocks5 = type == GoVpnAdapter.RemoteServiceType.SOCKS5
        val port = if (isSocks5) persistentState.remoteSvcSocks5Port else persistentState.remoteSvcHttpPort
        val user = if (isSocks5) persistentState.remoteSvcSocks5User else persistentState.remoteSvcHttpUser
        val pass = if (isSocks5) persistentState.remoteSvcSocks5Password else persistentState.remoteSvcHttpPassword
        val auth = if (user.isNotBlank() && pass.isNotBlank()) {
            getString(R.string.socks5_auth_user, user)
        } else {
            getString(R.string.socks5_auth_none)
        }
        return getString(R.string.two_argument_dot, portSummary(port), auth)
    }

    private fun portSummary(port: Int): String {
        return if (port == RemoteServiceConfig.AUTO_PORT) {
            getString(
                R.string.two_argument_space,
                getString(R.string.settings_socks5_dialog_hint_port),
                getString(R.string.lbl_auto)
            )
        } else {
            getString(
                R.string.two_argument_colon,
                getString(R.string.settings_socks5_dialog_hint_port),
                port.toString()
            )
        }
    }

    private fun renderEndpoint(type: GoVpnAdapter.RemoteServiceType) {
        val isSocks5 = type == GoVpnAdapter.RemoteServiceType.SOCKS5
        val card = if (isSocks5) b.rmtEndpointSocks5 else b.rmtEndpointHttp
        val addrView = if (isSocks5) b.rmtSocks5Addr else b.rmtHttpAddr
        val dot = if (isSocks5) b.rmtSocks5Dot else b.rmtHttpDot
        val statusText = if (isSocks5) b.rmtSocks5Status else b.rmtHttpStatus
        val copyBtn = if (isSocks5) b.rmtSocks5Copy else b.rmtHttpCopy

        val isRunning = running.containsKey(type)
        val isFailed = type in failed
        val isVisible = isRunning || isFailed
        card.isVisible = isVisible
        if (!isVisible) return

        copyBtn.isVisible = !isFailed
        addrView.text = when {
            isFailed -> "—"
            else -> displayUrl(type).ifEmpty { getString(R.string.rpn_remote_service_no_addr) }
        }

        val status = running[type]
        when {
            isFailed -> {
                dot.setBackgroundResource(R.drawable.dot_red)
                statusText.text = getString(R.string.rpn_remote_service_failed)
            }
            status == GoVpnAdapter.SVC_OK -> {
                dot.setBackgroundResource(R.drawable.dot_green)
                statusText.text = getString(R.string.dns_connected)
            }
            status == GoVpnAdapter.SVC_NOT_OK -> {
                dot.setBackgroundResource(R.drawable.dot_red)
                statusText.text = getString(R.string.rpn_remote_service_not_ok)
            }
            else -> {
                // not listening yet (transient after start, or go lost the listener)
                dot.setBackgroundResource(R.drawable.dot_yellow)
                statusText.text = getString(R.string.rpn_remote_service_waiting)
            }
        }
    }

    /** Display/copy string: scheme://<wifi-ip>:<port> when Wi-Fi is active; empty otherwise. */
    private fun displayUrl(type: GoVpnAdapter.RemoteServiceType): String {
        val info = addresses[type] ?: return ""
        if (info.port.isEmpty() || lanIp.isBlank()) return ""
        val scheme = when (type) {
            GoVpnAdapter.RemoteServiceType.SOCKS5 -> "socks5"
            GoVpnAdapter.RemoteServiceType.HTTP -> "http"
        }
        return RemoteServiceConfig.displayUrl(scheme, info.addr, info.port, lanIp)
    }

    private fun onCopyClicked(type: GoVpnAdapter.RemoteServiceType) {
        viewLifecycleOwner.lifecycleScope.launch {
            val url = withContext(Dispatchers.IO) {
                val lan = VpnController.getRemoteServiceLanIp().orEmpty()
                if (isAdded) lanIp = lan
                displayUrl(type)
            }
            if (!isAdded || url.isEmpty()) return@launch
            val copied = UIUtils.clipboardCopy(requireContext(), url, url)
            val toastRes = if (copied) R.string.copied_clipboard else R.string.copy_failed_toast
            Utilities.showToastUiCentered(requireContext(), getString(toastRes), Toast.LENGTH_SHORT)
        }
    }

    private fun resolveAttrColor(attr: Int): Int {
        val typedValue = TypedValue()
        requireContext().theme.resolveAttribute(attr, typedValue, true)
        return typedValue.data
    }
}
