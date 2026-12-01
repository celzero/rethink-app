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
import com.celzero.bravedns.databinding.BottomsheetRpnRemoteServiceBinding
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import com.google.android.material.bottomsheet.BottomSheetBehavior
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

    private var mode: GoVpnAdapter.RemoteServiceType = GoVpnAdapter.RemoteServiceType.SOCKS5

    private var runningType: GoVpnAdapter.RemoteServiceType? = null
    private var runningStatus: Int? = null
    private var runningInfo: GoVpnAdapter.RemoteServiceInfo? = null

    private var hasTunnel = true
    private var isTransitioning = false
    private var isStopping = false

    private var lanIp = ""

    private var statusPollJob: Job? = null

    private var suppressChipCallback = false

    private var failedType: GoVpnAdapter.RemoteServiceType? = null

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
     * Rebuilds the whole UI from live state: tunnel presence plus active service status.
     */
    private fun probe() {
        viewLifecycleOwner.lifecycleScope.launch {
            val tunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
            var activeType: GoVpnAdapter.RemoteServiceType? = null
            var activeStatus: Int? = null
            for (type in GoVpnAdapter.RemoteServiceType.entries) {
                val status = withContext(Dispatchers.IO) { VpnController.remoteServiceStatus(type) }
                if (status != null && !GoVpnAdapter.isRemoteServiceStopped(status)) {
                    activeType = type
                    activeStatus = status
                    break
                }
            }
            val info = activeType?.let { type ->
                withContext(Dispatchers.IO) { VpnController.remoteServiceInfo(type) }
            }
            val lan = withContext(Dispatchers.IO) { Utilities.getLanIpv4() }
            if (!isAdded) return@launch
            hasTunnel = tunnel
            runningType = activeType
            runningStatus = activeStatus
            runningInfo = info
            if (activeType != null) {
                mode = activeType
            }
            failedType = null
            lanIp = lan
            Logger.v(LOG_TAG_UI, "$TAG: probed tunnel=$tunnel, running=$activeType")
            render()
            if (runningType != null) pollStatus() else stopPolling()
        }
    }

    private fun modeFor(chipId: Int): GoVpnAdapter.RemoteServiceType {
        return when (chipId) {
            R.id.rmt_chip_http -> GoVpnAdapter.RemoteServiceType.HTTP
            else -> GoVpnAdapter.RemoteServiceType.SOCKS5
        }
    }

    private fun captionResFor(type: GoVpnAdapter.RemoteServiceType): Int {
        return when (type) {
            GoVpnAdapter.RemoteServiceType.SOCKS5 -> R.string.rpn_remote_service_caption_socks5
            GoVpnAdapter.RemoteServiceType.HTTP -> R.string.rpn_remote_service_caption_http
        }
    }

    private fun onModeClicked(newMode: GoVpnAdapter.RemoteServiceType) {
        if (isTransitioning || !hasTunnel || newMode == mode) {
            renderModeChips()
            return
        }

        if (runningType != null) {
            // switching type while running: stop current, start the new type
            restartWithMode(newMode)
        } else {
            mode = newMode
            render()
        }
    }

    private fun onSettingsClicked() {
        if (!hasTunnel || isTransitioning || runningType != null) return
        if (parentFragmentManager.findFragmentByTag(RpnRemoteServiceSettingsBottomSheet.TAG) != null) return
        RpnRemoteServiceSettingsBottomSheet.newInstance(mode)
            .show(parentFragmentManager, RpnRemoteServiceSettingsBottomSheet.TAG)
    }

    private fun onStartStopClicked() {
        if (isTransitioning || !hasTunnel) return
        if (runningType != null) {
            stopService()
        } else {
            startService()
        }
    }

    private fun startService() {
        val target = mode
        val config = configFor(target)
        if (config == null) {
            Logger.w(LOG_TAG_UI, "$TAG: invalid persisted config for $target")
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.rpn_remote_service_start_failure),
                Toast.LENGTH_SHORT
            )
            return
        }
        isTransitioning = true
        isStopping = false
        render()
        viewLifecycleOwner.lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) { VpnController.startRemoteService(target, config) }
            if (!isAdded) return@launch
            isTransitioning = false
            hasTunnel = true
            if (info != null) {
                runningType = target
                runningStatus = null
                runningInfo = info
                failedType = null
            } else {
                runningType = null
                runningStatus = null
                runningInfo = null
                failedType = target
                Logger.w(LOG_TAG_UI, "$TAG: startRemoteService failed for $target")
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.rpn_remote_service_start_failure),
                    Toast.LENGTH_SHORT
                )
            }
            render()
            notifyStateChanged()
            if (runningType != null) pollStatus()
        }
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
            runningType = null
            runningStatus = null
            runningInfo = null
            failedType = null
            stopPolling()
            render()
            notifyStateChanged()
        }
    }

    private fun restartWithMode(newMode: GoVpnAdapter.RemoteServiceType) {
        // validate first so a bad config never takes a running service down
        val config = configFor(newMode)
        if (config == null) {
            Logger.w(LOG_TAG_UI, "$TAG: invalid persisted config for $newMode")
            renderModeChips()
            Utilities.showToastUiCentered(
                requireContext(),
                getString(R.string.rpn_remote_service_start_failure),
                Toast.LENGTH_SHORT
            )
            return
        }
        isTransitioning = true
        isStopping = false
        runningType = null
        runningStatus = null
        runningInfo = null
        failedType = null
        mode = newMode
        render()
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) { VpnController.stopAllRemoteServices() }
            val info = withContext(Dispatchers.IO) { VpnController.startRemoteService(newMode, config) }
            if (!isAdded) return@launch
            isTransitioning = false
            if (info != null) {
                runningType = newMode
                runningStatus = null
                runningInfo = info
                failedType = null
            } else {
                runningType = null
                runningStatus = null
                runningInfo = null
                failedType = newMode
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.rpn_remote_service_start_failure),
                    Toast.LENGTH_SHORT
                )
            }
            render()
            notifyStateChanged()
            if (runningType != null) pollStatus() else stopPolling()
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
            while (isActive && isAdded && runningType != null && !isTransitioning) {
                val activeType = runningType ?: break
                val status = withContext(Dispatchers.IO) { VpnController.remoteServiceStatus(activeType) }
                if (!isAdded) return@launch
                if (status == null || GoVpnAdapter.isRemoteServiceStopped(status)) {
                    if (GoVpnAdapter.isRemoteServiceStopped(status)) {
                        withContext(Dispatchers.IO) { VpnController.stopRemoteService(activeType) }
                    }
                    runningType = null
                    runningStatus = null
                    runningInfo = null
                    hasTunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
                    if (!hasTunnel) {
                        failedType = null
                    }
                    stopPolling()
                    render()
                    notifyStateChanged()
                    return@launch
                }
                runningStatus = status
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
        val activeType = runningType
        val anyRunning = activeType != null

        renderHero(anyRunning)

        b.rmtProgress.isVisible = isTransitioning

        renderModeChips()
        renderSettingsRow()

        renderEndpoint(GoVpnAdapter.RemoteServiceType.SOCKS5)
        renderEndpoint(GoVpnAdapter.RemoteServiceType.HTTP)

        val hint = when (activeType) {
            GoVpnAdapter.RemoteServiceType.SOCKS5 ->
                getString(R.string.rpn_remote_service_hint_socks5, displayUrl(activeType))
            GoVpnAdapter.RemoteServiceType.HTTP ->
                getString(R.string.rpn_remote_service_hint_http, displayUrl(activeType))
            null -> ""
        }
        b.rmtUsageHint.isVisible = hint.isNotEmpty()
        b.rmtHintText.text = hint

        // action button: start (idle) / stop (running); hidden without a tunnel
        b.rmtStartStop.isVisible = hasTunnel
        b.rmtStartStop.isEnabled = !isTransitioning
        b.rmtStartStop.alpha = if (isTransitioning) 0.5f else 1f
        if (anyRunning) {
            b.rmtStartStop.text = getString(R.string.rpn_remote_service_stop)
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
                b.rmtHeroTitle.text = getString(R.string.rpn_remote_service_no_tunnel)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_hero_stopped_hint)
            }
            isTransitioning && !isStopping -> {
                dotRes = R.drawable.dot_yellow
                b.rmtHeroTitle.text = getString(R.string.rpn_remote_service_hero_starting)
                b.rmtHeroHint.text = ""
            }
            isTransitioning && isStopping -> {
                dotRes = R.drawable.dot_yellow
                b.rmtHeroTitle.text = getString(R.string.rpn_remote_service_hero_stopping)
                b.rmtHeroHint.text = ""
            }
            anyRunning -> {
                dotRes = R.drawable.dot_green
                b.rmtHeroTitle.text = getString(R.string.rpn_remote_service_hero_listening)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_hero_listening_hint)
            }
            else -> {
                dotRes = R.drawable.dot_yellow
                b.rmtHeroTitle.text = getString(R.string.rpn_remote_service_hero_stopped)
                b.rmtHeroHint.text = getString(R.string.rpn_remote_service_hero_stopped_hint)
            }
        }
        b.rmtHeroDot.setBackgroundResource(dotRes)
    }

    /** Selected mode chip is kept in sync with [mode]; chips are inert without a tunnel. */
    private fun renderModeChips() {
        val enabled = hasTunnel && !isTransitioning
        b.rmtModeChips.alpha = if (enabled) 1f else 0.5f
        b.rmtChipSocks5.isEnabled = enabled
        b.rmtChipHttp.isEnabled = enabled
        suppressChipCallback = true
        val target = when (mode) {
            GoVpnAdapter.RemoteServiceType.SOCKS5 -> b.rmtChipSocks5
            GoVpnAdapter.RemoteServiceType.HTTP -> b.rmtChipHttp
        }
        target.isChecked = true
        suppressChipCallback = false
        b.rmtModeCaption.text = getString(captionResFor(mode))
    }

    // settings only apply on the next start, so the row is locked while anything runs
    private fun renderSettingsRow() {
        val editable = hasTunnel && !isTransitioning && runningType == null
        b.rmtSettings.isClickable = editable
        b.rmtSettings.isEnabled = editable
        b.rmtSettings.alpha = if (editable) 1f else 0.5f
        b.rmtSettingsChevron.isVisible = editable
        b.rmtSettingsLock.isVisible = !editable
        b.rmtSettingsSummary.text = if (editable) settingsSummary() else lockedSummary()
    }

    private fun lockedSummary(): String {
        return if (!hasTunnel) {
            getString(R.string.rpn_remote_service_no_tunnel)
        } else {
            getString(R.string.rpn_remote_service_settings_locked_hint)
        }
    }

    private fun settingsSummary(): String = typeSummary(mode)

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

        val isRunning = runningType == type
        val isFailed = failedType == type
        val isVisible = isRunning || isFailed
        card.isVisible = isVisible
        if (!isVisible) return

        copyBtn.isVisible = !isFailed
        addrView.text = when {
            isFailed -> "—"
            else -> displayUrl(type).ifEmpty { getString(R.string.rpn_remote_service_no_addr) }
        }

        val status = if (isRunning) runningStatus else null
        when {
            isFailed -> {
                dot.setBackgroundResource(R.drawable.dot_red)
                statusText.text = getString(R.string.rpn_remote_service_failed)
            }
            status == GoVpnAdapter.SVC_OK -> {
                dot.setBackgroundResource(R.drawable.dot_green)
                statusText.text = getString(R.string.rpn_remote_service_connected)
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

    /** Display/copy string: scheme://<lan-ip>:<port>, falling back to the raw addr. */
    private fun displayUrl(type: GoVpnAdapter.RemoteServiceType): String {
        val info = if (runningType == type) runningInfo else null
        if (info == null || info.addr.isEmpty() || info.port.isEmpty()) return ""
        val scheme = when (type) {
            GoVpnAdapter.RemoteServiceType.SOCKS5 -> "socks5"
            GoVpnAdapter.RemoteServiceType.HTTP -> "http"
        }
        // go may report a bind address ("0.0.0.0:port" / ":port"); prefer the lan ip
        val bindHost = info.addr.substringBeforeLast(':', missingDelimiterValue = "")
        val host = when {
            lanIp.isNotEmpty() -> lanIp
            bindHost.isNotEmpty() && bindHost != "0.0.0.0" -> bindHost
            else -> ""
        }
        return if (host.isNotEmpty()) "$scheme://$host:${info.port}" else ""
    }

    private fun onCopyClicked(type: GoVpnAdapter.RemoteServiceType) {
        viewLifecycleOwner.lifecycleScope.launch {
            val url = withContext(Dispatchers.IO) {
                if (lanIp.isEmpty()) {
                    val lan = Utilities.getLanIpv4()
                    if (lan.isNotEmpty() && isAdded) lanIp = lan
                }
                displayUrl(type)
            }
            if (!isAdded || url.isEmpty()) return@launch
            val copied = UIUtils.clipboardCopy(requireContext(), url, url)
            val toastRes = if (copied) {
                when (type) {
                    GoVpnAdapter.RemoteServiceType.SOCKS5 -> R.string.rpn_remote_service_copied_socks5
                    GoVpnAdapter.RemoteServiceType.HTTP -> R.string.rpn_remote_service_copied_http
                }
            } else {
                R.string.copy_failed_toast
            }
            Utilities.showToastUiCentered(requireContext(), getString(toastRes), Toast.LENGTH_SHORT)
        }
    }

    private fun resolveAttrColor(attr: Int): Int {
        val typedValue = TypedValue()
        requireContext().theme.resolveAttribute(attr, typedValue, true)
        return typedValue.data
    }
}
