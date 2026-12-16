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

import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.celzero.bravedns.R
import com.celzero.bravedns.databinding.BottomsheetRpnRemoteServiceSettingsBinding
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.net.go.RemoteServicePortPair
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.Themes
import com.google.android.material.bottomsheet.BottomSheetBehavior
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

/**
 * Per-server SOCKS5 and HTTP port settings for the remote service.
 * Authentication is shared globally via [RpnRemoteServiceAuthBottomSheet].
 * Edits are drafts until Save; dismissing discards them.
 */
class RpnRemoteServiceSettingsBottomSheet : BaseBottomSheetDialogFragment() {

    private var _binding: BottomsheetRpnRemoteServiceSettingsBinding? = null
    private val b
        get() = checkNotNull(_binding) { "Binding accessed outside of view lifecycle" }

    private val persistentState by inject<PersistentState>()

    private var serverKey: String = RemoteServiceConfig.AUTO_KEY
    private var serverTitle: String = ""
    private var socks5PortDraft: String = ""
    private var httpPortDraft: String = ""
    private var suppressTextCallbacks = false
    private var isSaving = false

    companion object {
        const val TAG = "RpnRemoteSvcSetBtmSheet"
        const val RESULT_KEY = "rpn_remote_service_settings"
        const val RESULT_SERVER_KEY = "result_server_key"

        private const val ARG_SERVER_KEY = "server_key"
        private const val ARG_SERVER_TITLE = "server_title"
        private const val STATE_SERVER_KEY = "state_server_key"
        private const val STATE_SERVER_TITLE = "state_server_title"
        private const val STATE_SOCKS5_PORT = "state_socks5_port"
        private const val STATE_HTTP_PORT = "state_http_port"

        fun newInstance(
            serverKey: String = RemoteServiceConfig.AUTO_KEY,
            serverTitle: String = ""
        ): RpnRemoteServiceSettingsBottomSheet {
            return RpnRemoteServiceSettingsBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_SERVER_KEY, RemoteServiceConfig.normalizeServerKey(serverKey))
                    putString(ARG_SERVER_TITLE, serverTitle)
                }
            }
        }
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
        _binding = BottomsheetRpnRemoteServiceSettingsBinding.inflate(inflater, container, false)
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

        val baseBottomPadding = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(
                v.paddingLeft,
                v.paddingTop,
                v.paddingRight,
                baseBottomPadding + maxOf(bars.bottom, ime.bottom)
            )
            insets
        }
        ViewCompat.requestApplyInsets(view)

        b.rmtssSocks5Port.isSaveEnabled = false
        b.rmtssHttpPort.isSaveEnabled = false

        if (savedInstanceState != null) {
            serverKey = RemoteServiceConfig.normalizeServerKey(savedInstanceState.getString(STATE_SERVER_KEY))
            serverTitle = savedInstanceState.getString(STATE_SERVER_TITLE).orEmpty()
            socks5PortDraft = savedInstanceState.getString(STATE_SOCKS5_PORT).orEmpty()
            httpPortDraft = savedInstanceState.getString(STATE_HTTP_PORT).orEmpty()
        } else {
            serverKey = RemoteServiceConfig.normalizeServerKey(arguments?.getString(ARG_SERVER_KEY))
            serverTitle = arguments?.getString(ARG_SERVER_TITLE).orEmpty()
            socks5PortDraft = portText(
                persistentState.getRemoteServicePort(serverKey, GoVpnAdapter.RemoteServiceType.SOCKS5)
            )
            httpPortDraft = portText(
                persistentState.getRemoteServicePort(serverKey, GoVpnAdapter.RemoteServiceType.HTTP)
            )
        }

        val resolvedTitle = serverTitle.ifBlank {
            if (RemoteServiceConfig.isAutoServerKey(serverKey)) {
                getString(R.string.server_settings_config_mode_auto)
            } else {
                serverKey
            }
        }
        b.rmtssTitle.text = getString(
            R.string.two_argument_dot,
            resolvedTitle,
            getString(R.string.lbl_listen_port)
        )
        val globalUser = persistentState.getRemoteServiceGlobalUser()
        b.rmtssAuthNote.text = if (globalUser.isNotBlank() && persistentState.hasRemoteServiceGlobalAuth()) {
            getString(
                R.string.two_argument_dot,
                getString(R.string.dc_global_heading),
                getString(R.string.socks5_auth_user, globalUser)
            )
        } else {
            getString(R.string.socks5_auth_none)
        }

        wireListeners()
        fillForm()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SERVER_KEY, serverKey)
        outState.putString(STATE_SERVER_TITLE, serverTitle)
        outState.putString(STATE_SOCKS5_PORT, socks5PortDraft)
        outState.putString(STATE_HTTP_PORT, httpPortDraft)
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private fun portText(port: Int): String =
        if (port == RemoteServiceConfig.AUTO_PORT) "" else port.toString()

    private fun wireListeners() {
        b.rmtssSocks5Port.doAfterTextChanged {
            if (suppressTextCallbacks) return@doAfterTextChanged
            socks5PortDraft = it?.toString().orEmpty()
            b.rmtssSocks5PortLayout.error = null
        }
        b.rmtssHttpPort.doAfterTextChanged {
            if (suppressTextCallbacks) return@doAfterTextChanged
            httpPortDraft = it?.toString().orEmpty()
            b.rmtssHttpPortLayout.error = null
        }
        b.rmtssReset.setOnClickListener {
            socks5PortDraft = ""
            httpPortDraft = ""
            clearErrors()
            fillForm()
        }
        b.rmtssSave.setOnClickListener { onSave() }
    }

    private fun fillForm() {
        suppressTextCallbacks = true
        b.rmtssSocks5Port.setText(socks5PortDraft)
        b.rmtssHttpPort.setText(httpPortDraft)
        suppressTextCallbacks = false
    }

    private fun clearErrors() {
        b.rmtssSocks5PortLayout.error = null
        b.rmtssHttpPortLayout.error = null
    }

    private fun onSave() {
        if (isSaving) return
        val socksPort = validatePortSyntax(GoVpnAdapter.RemoteServiceType.SOCKS5, socks5PortDraft) ?: return
        val httpPort = validatePortSyntax(GoVpnAdapter.RemoteServiceType.HTTP, httpPortDraft) ?: return

        if (RemoteServiceConfig.hasPortConflict(socksPort, httpPort)) {
            fail(GoVpnAdapter.RemoteServiceType.HTTP, getString(R.string.rpn_remote_service_error_same_port))
            return
        }

        isSaving = true
        b.rmtssSave.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            val autoLabel = getString(R.string.server_settings_config_mode_auto)
            val conflictInfo = withContext(Dispatchers.IO) {
                val enabledKeys = RpnProxyManager.getEnabledConfigs()
                    .map { RemoteServiceConfig.normalizeServerKey(it.key) }
                    .toSet()
                val activeServerKeys = enabledKeys + RemoteServiceConfig.AUTO_KEY + serverKey

                val configured = persistentState.getAllRemoteServicePorts()
                    .filterKeys { it in activeServerKeys }
                    .toMutableMap()
                configured[serverKey] = RemoteServicePortPair(socks5Port = socksPort, httpPort = httpPort)

                val runningPorts = linkedMapOf<GoVpnAdapter.RemoteServiceKey, Int>()
                VpnController.getActiveRemoteServices().forEach { (key, pair) ->
                    val bound = pair.second.port.toIntOrNull()
                    if (bound != null && bound in RemoteServiceConfig.MIN_PORT..RemoteServiceConfig.MAX_PORT) {
                        runningPorts[key] = bound
                    }
                }

                val candidates = listOf(
                    GoVpnAdapter.RemoteServiceType.SOCKS5 to socksPort,
                    GoVpnAdapter.RemoteServiceType.HTTP to httpPort
                )
                for ((checkType, candidatePort) in candidates) {
                    val conflict = RemoteServiceConfig.findPortConflict(
                        targetServerKey = serverKey,
                        targetType = checkType,
                        port = candidatePort,
                        configuredPorts = configured,
                        runningPorts = runningPorts
                    )
                    if (conflict != null) {
                        val conflictName = if (RemoteServiceConfig.isAutoServerKey(conflict.serverKey)) {
                            autoLabel
                        } else {
                            RpnProxyManager.getCountryConfigByKey(conflict.serverKey)
                                ?.countryName
                                ?.ifBlank { conflict.serverKey }
                                ?: conflict.serverKey
                        }
                        return@withContext Triple(checkType, conflict, conflictName)
                    }
                }
                null
            }

            if (!isAdded || isDetached || _binding == null) return@launch
            isSaving = false
            b.rmtssSave.isEnabled = true

            if (conflictInfo != null) {
                val (conflictField, conflict, conflictName) = conflictInfo
                val typeLabel = getString(
                    if (conflict.type == GoVpnAdapter.RemoteServiceType.SOCKS5) {
                        R.string.lbl_socks5
                    } else {
                        R.string.lbl_http
                    }
                )
                val msg = getString(
                    R.string.two_argument_colon,
                    getString(R.string.settings_http_proxy_error_text2),
                    getString(R.string.two_argument_parenthesis, conflictName, typeLabel)
                )
                fail(conflictField, msg)
                return@launch
            }

            persistentState.setRemoteServicePorts(serverKey, socksPort, httpPort)
            parentFragmentManager.setFragmentResult(
                RESULT_KEY,
                Bundle().apply { putString(RESULT_SERVER_KEY, serverKey) }
            )
            dismissAllowingStateLoss()
        }
    }

    private fun validatePortSyntax(type: GoVpnAdapter.RemoteServiceType, raw: String): Int? {
        val portText = raw.trim()
        val port = RemoteServiceConfig.parsePort(portText)
        if (port == null) {
            val errorRes = if (portText.toIntOrNull() == null) {
                R.string.settings_http_proxy_error_text2
            } else {
                R.string.settings_http_proxy_error_text1
            }
            fail(type, getString(errorRes))
            return null
        }
        return port
    }

    private fun fail(type: GoVpnAdapter.RemoteServiceType, message: String) {
        when (type) {
            GoVpnAdapter.RemoteServiceType.SOCKS5 -> {
                b.rmtssSocks5PortLayout.error = message
                b.rmtssSocks5Port.requestFocus()
            }
            GoVpnAdapter.RemoteServiceType.HTTP -> {
                b.rmtssHttpPortLayout.error = message
                b.rmtssHttpPort.requestFocus()
            }
        }
    }
}
