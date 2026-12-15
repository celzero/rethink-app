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

import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import com.celzero.bravedns.ui.compose.RethinkTheme
import com.celzero.bravedns.ui.compose.rpn.RemoteServiceContent
import com.celzero.bravedns.ui.compose.rpn.RemoteServiceState
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.celzero.bravedns.R
import com.celzero.bravedns.net.go.GoVpnAdapter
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

    private var presentation: RemoteServiceState? = null
    private val persistentState by inject<PersistentState>()

    private var mode: Mode = Mode.SOCKS5

    private val running = linkedMapOf<GoVpnAdapter.RemoteServiceType, Int?>()

    private val addresses = mutableMapOf<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>()

    private var hasTunnel = true
    private var isTransitioning = false
    private var isStopping = false

    private var lanIp = ""

    private var statusPollJob: Job? = null


    private val failed = mutableSetOf<GoVpnAdapter.RemoteServiceType>()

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
        val state = RemoteServiceState()
        presentation = state
        state.onMode = ::onModeClicked
        state.rmtStartStop.setOnClickListener { onStartStopClicked() }
        state.endpoints.forEach { (type, endpoint) ->
            endpoint.rmtCopy.setOnClickListener { onCopyClicked(type) }
        }
        return ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { RethinkTheme { RemoteServiceContent(state) } }
        }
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

    }

    override fun onStart() {
        super.onStart()
        if (!isTransitioning) probe()
    }

    override fun onStop() {
        stopPolling()
        super.onStop()
    }

    override fun onDestroyView() {
        stopPolling()
        presentation = null
        isTransitioning = false
        super.onDestroyView()
    }

    /**
     * Rebuilds the whole UI from live state: tunnel presence plus per-type statuses.
     */
    private fun probe() {
        viewLifecycleOwner.lifecycleScope.launch {
            val tunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
            val live = linkedMapOf<GoVpnAdapter.RemoteServiceType, Int?>()
            GoVpnAdapter.RemoteServiceType.entries.forEach { type ->
                val status = withContext(Dispatchers.IO) { VpnController.remoteServiceStatus(type) }
                if (status != null && status != GoVpnAdapter.SVC_STOPPED) live[type] = status
            }
            val infos = withContext(Dispatchers.IO) {
                live.keys.associateWith { VpnController.remoteServiceInfo(it) }
            }
            val lan = withContext(Dispatchers.IO) { Utilities.getLanIpv4() }
            if (!isAdded) return@launch
            hasTunnel = tunnel
            running.clear()
            running.putAll(live)
            Mode.entries.firstOrNull { it.types.toSet() == live.keys }?.let { mode = it }
            addresses.clear()
            infos.forEach { (type, info) -> info?.let { addresses[type] = it } }
            failed.clear()
            lanIp = lan
            Logger.v(LOG_TAG_UI, "$TAG: probed tunnel=$tunnel, running=${live.keys}")
            render()
            if (running.isNotEmpty()) pollStatus() else stopPolling()
        }
    }

    private fun onModeClicked(newMode: Mode) {
        if (isTransitioning || !hasTunnel || newMode == mode) return

        if (running.isNotEmpty()) {
            // switching type while running: stop everything, start the new mode
            restartWithMode(newMode)
        } else {
            mode = newMode
            render()
        }
    }

    private fun onStartStopClicked() {
        if (isTransitioning || !hasTunnel) return
        if (running.isNotEmpty()) {
            stopService()
        } else {
            startService()
        }
    }

    private fun startService() {
        isTransitioning = true
        isStopping = false
        render()
        viewLifecycleOwner.lifecycleScope.launch {
            val started = linkedMapOf<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>()
            for (type in mode.types) {
                val info = withContext(Dispatchers.IO) { VpnController.startRemoteService(type) }
                if (info != null) started[type] = info
            }
            if (!isAdded) return@launch
            isTransitioning = false
            hasTunnel = true
            running.clear()
            addresses.clear()
            failed.clear()
            failed.addAll(mode.types - started.keys)
            started.forEach { (type, info) ->
                running[type] = null
                addresses[type] = info
            }
            if (started.isEmpty()) {
                Logger.w(LOG_TAG_UI, "$TAG: startRemoteService failed for mode $mode")
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.rpn_remote_service_start_failure),
                    Toast.LENGTH_SHORT
                )
            }
            render()
            if (running.isNotEmpty()) pollStatus()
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
            running.clear()
            addresses.clear()
            failed.clear()
            stopPolling()
            render()
        }
    }

    private fun restartWithMode(newMode: Mode) {
        isTransitioning = true
        isStopping = false
        running.clear()
        addresses.clear()
        mode = newMode
        render()
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) { VpnController.stopAllRemoteServices() }
            val started = linkedMapOf<GoVpnAdapter.RemoteServiceType, GoVpnAdapter.RemoteServiceInfo>()
            for (type in mode.types) {
                val info = withContext(Dispatchers.IO) { VpnController.startRemoteService(type) }
                if (info != null) started[type] = info
            }
            if (!isAdded) return@launch
            isTransitioning = false
            running.clear()
            addresses.clear()
            failed.clear()
            failed.addAll(mode.types - started.keys)
            started.forEach { (type, info) ->
                running[type] = null
                addresses[type] = info
            }
            if (started.isEmpty()) {
                Utilities.showToastUiCentered(
                    requireContext(),
                    getString(R.string.rpn_remote_service_start_failure),
                    Toast.LENGTH_SHORT
                )
            }
            render()
            if (running.isNotEmpty()) pollStatus() else stopPolling()
        }
    }

    private fun pollStatus() {
        stopPolling()
        statusPollJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive && isAdded && running.isNotEmpty() && !isTransitioning) {
                val keys = running.keys.toList()
                val statuses = withContext(Dispatchers.IO) {
                    keys.associateWith { VpnController.remoteServiceStatus(it) }
                }
                if (!isAdded) return@launch
                statuses.forEach { (type, status) ->
                    if (status == GoVpnAdapter.SVC_STOPPED) {
                        // clear the adapter entry so a later start is not
                        // skipped as "already running"
                        withContext(Dispatchers.IO) { VpnController.stopRemoteService(type) }
                        running.remove(type)
                        addresses.remove(type)
                    } else {
                        running[type] = status
                    }
                }
                val allSilent = statuses.values.all {
                    it == null || it == GoVpnAdapter.SVC_STOPPED
                }
                if (allSilent) {
                    // nothing listening anywhere; re-derive the base state
                    hasTunnel = withContext(Dispatchers.IO) { VpnController.hasTunnel() }
                    if (!hasTunnel) {
                        running.clear()
                        addresses.clear()
                        failed.clear()
                        stopPolling()
                        render()
                        return@launch
                    }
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
        val state = presentation ?: return
        state.busy = isTransitioning
        state.mode = mode
        state.rmtNoTunnel.isVisible = !hasTunnel
        state.rmtStartStop.isVisible = hasTunnel
        state.rmtStartStop.text = getString(when {
            isTransitioning && isStopping -> R.string.rpn_remote_service_hero_stopping
            isTransitioning -> R.string.rpn_remote_service_hero_starting
            running.isNotEmpty() -> R.string.rpn_remote_service_stop
            else -> R.string.rpn_remote_service_start
        })
        state.endpoints.forEach { (type, endpoint) ->
            val url = displayUrl(type)
            endpoint.rmtAddrCard.isVisible = type in running || type in failed
            endpoint.rmtAddr.text = url.ifEmpty { getString(R.string.rpn_remote_service_no_addr) }
            endpoint.rmtCopy.isEnabled = url.isNotEmpty()
            endpoint.status = getString(when {
                type in failed -> R.string.rpn_remote_service_failed
                running[type] == GoVpnAdapter.SVC_OK -> R.string.rpn_remote_service_connected
                running[type] == GoVpnAdapter.SVC_NOT_OK -> R.string.rpn_remote_service_not_ok
                else -> R.string.rpn_remote_service_waiting
            })
        }
    }

    private fun displayUrl(type: GoVpnAdapter.RemoteServiceType): String {
        val info = addresses[type] ?: return ""
        if (info.addr.isEmpty() || info.port.isEmpty()) return ""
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
}
